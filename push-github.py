#!/usr/bin/env python3
"""Publish local commits to GitHub iteratively via the Git Data API.

SSH/HTTPS git push is unavailable in this sandbox, so this recreates each
local commit on GitHub in order (blobs -> tree -> commit -> ref update after
every commit), preserving author, committer, dates, message and parents.
Because git object hashes are deterministic, recreated trees/commits normally
keep their local SHAs, which makes later runs incremental: only commits after
the remote head are sent.

Auth goes through the custom.github-pat connector helper (Secure Vault
surrogate); no token ever appears here. Refuses to publish tracked paths that
look like secrets or build artifacts.
"""
from __future__ import annotations

import base64
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path.home() / "workspace/custom-connectors/custom.github-pat/bin"))
from github_api import api_call  # noqa: E402

REPO = "mountainsaxena/saf-mount-app"
BRANCH = "main"
ROOT = Path(__file__).resolve().parent
FORBIDDEN = ("RelayConfig", ".relay-secret", ".keystore", ".apk")


def git(*args: str) -> bytes:
    return subprocess.run(["git", "-C", str(ROOT), *args],
                          check=True, capture_output=True).stdout


def api(method: str, path: str, payload=None) -> dict:
    for attempt in range(5):
        res = api_call(path, method=method, payload=payload)
        status = int(res.get("status", 500))
        if status < 400:
            return res
        if status in (403, 429) or status >= 500:
            time.sleep(2 ** attempt)
            continue
        raise SystemExit(f"{method} {path} -> {status}: {res.get('message')}")
    raise SystemExit(f"{method} {path} failed after retries: {res.get('message')}")


def remote_head() -> str | None:
    res = api_call(f"/repos/{REPO}/git/ref/heads/{BRANCH}")
    if int(res.get("status", 500)) in (404, 409):  # 409 = empty repo
        return None
    if int(res.get("status", 500)) >= 400:
        raise SystemExit(f"reading remote ref failed: {res}")
    return res["object"]["sha"]


def tree_entries(commit: str) -> list[dict]:
    out = git("ls-tree", "-r", "-z", commit).decode()
    entries = []
    for line in out.split("\0"):
        if not line:
            continue
        meta, path = line.split("\t", 1)
        mode, _type, sha = meta.split()
        if any(path.endswith(f) if f.startswith(".") else f in path for f in FORBIDDEN):
            raise SystemExit(f"refusing to publish forbidden tracked path: {path}")
        entries.append({"path": path, "mode": mode, "type": "blob", "sha": sha})
    return entries


def upload_blob(sha: str) -> str:
    content = git("cat-file", "blob", sha)
    res = api("POST", f"/repos/{REPO}/git/blobs",
              {"content": base64.b64encode(content).decode(), "encoding": "base64"})
    if res["sha"] != sha:
        raise SystemExit(f"blob sha mismatch: local {sha} remote {res['sha']}")
    return sha


def main() -> int:
    head = remote_head()
    if head:
        known = subprocess.run(["git", "-C", str(ROOT), "merge-base",
                                "--is-ancestor", head, "HEAD"])
        if known.returncode != 0:
            # Allow replacing a lone bootstrap placeholder commit.
            commits = api_call(f"/repos/{REPO}/commits?sha={BRANCH}&per_page=2")
            body = commits.get("body") or []
            if len(body) == 1 and "bootstrap placeholder" in body[0]["commit"]["message"]:
                head = None
            else:
                raise SystemExit(f"remote head {head} is not in local history; refusing")
        revs = git("rev-list", "--reverse", f"{head}..HEAD").decode().split() if head else git("rev-list", "--reverse", "HEAD").decode().split()
    else:
        revs = git("rev-list", "--reverse", "HEAD").decode().split()
    if not revs:
        print(f"up to date: {REPO} {BRANCH} at {head}")
        return 0
    print(f"publishing {len(revs)} commit(s) to {REPO} {BRANCH}")

    ref_exists = True  # bootstrap/default ref may exist; PATCH force handles first
    if head is None:
        # GitHub rejects blob creation in a completely empty repo (409).
        # Bootstrap a placeholder commit on the default branch so objects can
        # be created; master is then created pointing at the real history and
        # the placeholder branch is deleted at the end if it differs.
        refs = api_call(f"/repos/{REPO}/git/refs")
        if int(refs.get("status", 500)) >= 400 or not refs.get("body"):
            api("PUT", f"/repos/{REPO}/contents/.bootstrap",
                {"message": "bootstrap placeholder (replaced by real history)",
                 "content": base64.b64encode(b"bootstrap\n").decode()})
    trees = {c: tree_entries(c) for c in revs}
    blobs = sorted({e["sha"] for t in trees.values() for e in t})
    # Blobs already reachable from the remote head need no re-upload.
    if head:
        have = {e["sha"] for e in tree_entries(head)}
        blobs = [b for b in blobs if b not in have]
    print(f"uploading {len(blobs)} blob(s)")
    with ThreadPoolExecutor(max_workers=8) as pool:
        for i, _ in enumerate(pool.map(upload_blob, blobs), 1):
            if i % 50 == 0 or i == len(blobs):
                print(f"  blobs {i}/{len(blobs)}")

    parent = head
    for commit in revs:
        local_tree = git("rev-parse", f"{commit}^{{tree}}").decode().strip()
        tree = api("POST", f"/repos/{REPO}/git/trees", {"tree": trees[commit]})
        if tree["sha"] != local_tree:
            print(f"  warning: tree sha differs local {local_tree} remote {tree['sha']}")
        fmt = "%an%x00%ae%x00%aI%x00%cn%x00%ce%x00%cI%x00%B"
        raw = git("show", "-s", f"--format={fmt}", commit).decode()
        an, ae, ad, cn, ce, cd, message = raw.split("\0", 6)
        payload = {
            "message": message,
            "tree": tree["sha"],
            "parents": [parent] if parent else [],
            "author": {"name": an, "email": ae, "date": ad},
            "committer": {"name": cn, "email": ce, "date": cd},
        }
        created = api("POST", f"/repos/{REPO}/git/commits", payload)
        sha = created["sha"]
        if not ref_exists:
            api("POST", f"/repos/{REPO}/git/refs",
                {"ref": f"refs/heads/{BRANCH}", "sha": sha})
            ref_exists = True
        else:
            # force only for the first commit replacing the bootstrap
            api("PATCH", f"/repos/{REPO}/git/refs/heads/{BRANCH}",
                {"sha": sha, "force": parent is None})
        print(f"  {commit[:7]} -> {sha[:7]} {message.splitlines()[0][:70]}")
        parent = sha
    if BRANCH != "main":
        main_ref = api_call(f"/repos/{REPO}/git/ref/heads/main")
        if int(main_ref.get("status", 500)) < 400:
            # Only delete main if it is the single placeholder commit.
            commits = api_call(f"/repos/{REPO}/commits?sha=main&per_page=2")
            body = commits.get("body") or []
            if len(body) == 1 and "bootstrap placeholder" in body[0]["commit"]["message"]:
                api("PATCH", f"/repos/{REPO}", {"default_branch": BRANCH})
                api("DELETE", f"/repos/{REPO}/git/refs/heads/main")
                print("removed bootstrap main branch; default branch is", BRANCH)
    print(f"done: https://github.com/{REPO} {BRANCH} at {parent}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
