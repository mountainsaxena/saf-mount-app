# MountFS — USB & network folders as local storage

An Android app that makes an attached USB drive or an SMB network folder
behave like local phone storage — via the Storage Access Framework.
Configured volumes appear as roots in the system **Files** app and in every
app's file picker. Files stream on demand; nothing is copied unless an app
saves a copy itself.

## What it does

- **USB storage**: plug in a flash drive / SSD / card reader via OTG, tap
  "Grant access" in the app, and the drive appears in Files. FAT32 only in v1
  (exFAT/NTFS are detected and reported as unsupported).
- **Network folders (SMB)**: add any SMB2/SMB3 share — a Samba share on a
  Raspberry Pi, a NAS, a Windows share, a router USB share — with optional
  username/password (blank = guest). It shows up in Files like a mapped drive.

## What it can't do (Android limits, no root)

- Volumes appear in Files and file pickers, **not** as `/sdcard/...` paths.
  Apps that only browse raw local paths (some camera/gallery apps) won't see
  them. True filesystem mounts need root.

## Building

Requires JDK 17 and the Android SDK (compileSdk 34).

```bash
export ANDROID_HOME=~/android-sdk ANDROID_SDK_ROOT=~/android-sdk
cd saf-mount-app
gradle :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Or open the folder in Android Studio and press Run.

Dependencies (from Maven Central): `eu.agno3.jcifs:jcifs-ng:2.1.9`
(SMB2/3 client), `me.jahnen.libaums:core:0.10.0` (USB mass storage over the
Android USB Host API), AndroidX + Material.

## Installing on the phone

1. Copy `app-debug.apk` to the phone and install (allow "install unknown apps"
   for the installer once).
2. Open **MountFS**:
   - *Network folders* → "Add network folder" → host (IP/name), share name,
     credentials if needed.
   - *USB storage* → plug in the drive → "Grant access".
3. Open the system **Files** app (or the in-app "Open Files app" button) —
   the volumes are listed alongside Downloads.
4. In any other app, use its file picker / share sheet: MountFS volumes are
   browsable there too, and files open and save back directly.

## Project layout

```
app/src/main/java/com/mountfs/app/
  MountProvider.kt        # SAF DocumentsProvider — the "mount" itself
  MainActivity.kt         # setup UI: add shares, USB permission
  UsbEventReceiver.kt     # refreshes Files on USB plug/unplug
  storage/
    StorageBackend.kt     # volume abstraction (ids, streaming, CRUD)
    SmbBackend.kt         # jcifs-ng SMB2/3 backend
    UsbBackend.kt         # libaums USB mass-storage backend (FAT32)
    ShareStore.kt         # persisted SMB share configs
```

## Roadmap ideas

- exFAT support for USB (needs a different filesystem driver)
- SFTP/WebDAV backends (same provider, new `StorageBackend`)
- Optional two-way sync for offline use
