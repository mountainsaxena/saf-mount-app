package com.mountfs.app.storage

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.util.Base64
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import jcifs.smb.SmbFileInputStream
import jcifs.smb.SmbFileOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Properties
import java.util.concurrent.Executors

/**
 * An SMB2/SMB3 network share (Windows share, Samba on a Pi/NAS, router USB share...)
 * exposed through jcifs-ng. Document ids are base64url of the '/'-joined,
 * decoded relative path; the root is the empty string.
 */
class SmbBackend(val share: SmbShare) : StorageBackend {

    override val backendKey: String = "smb:${share.id}"
    override val displayName: String = share.name

    private val context: CIFSContext
    private val root: SmbFile
    private val ioPool = Executors.newCachedThreadPool()

    init {
        val props = Properties()
        props.setProperty("jcifs.smb.client.minVersion", "SMB202")
        props.setProperty("jcifs.smb.client.maxVersion", "SMB311")
        props.setProperty("jcifs.smb.client.responseTimeout", "15000")
        val config = PropertyConfiguration(props)
        val base = BaseContext(config)
        val auth = if (share.username.isBlank()) {
            // Guest access
            NtlmPasswordAuthenticator(null, "JCIFSGUEST", "")
        } else {
            NtlmPasswordAuthenticator(
                share.domain.ifBlank { null },
                share.username,
                share.password,
            )
        }
        context = base.withCredentials(auth)
        root = SmbFile("smb://${share.host}/${share.shareName}/", context)
    }

    // -- id mapping ----------------------------------------------------------

    private fun encodeId(relativePath: String): String =
        if (relativePath.isEmpty()) ""
        else Base64.encodeToString(relativePath.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun decodeId(id: String): String =
        if (id.isEmpty()) ""
        else String(Base64.decode(id, Base64.URL_SAFE), Charsets.UTF_8)

    /** Walk from the share root; SmbFile(parent, child) handles URL-escaping. */
    private fun resolve(id: String): SmbFile {
        var f = root
        val rel = decodeId(id)
        if (rel.isNotEmpty()) {
            for (seg in rel.split('/')) {
                if (seg.isNotEmpty()) f = SmbFile(f, seg)
            }
        }
        return f
    }

    private fun childId(parentRel: String, name: String): String {
        val clean = name.trimEnd('/')
        val rel = if (parentRel.isEmpty()) clean else "$parentRel/$clean"
        return encodeId(rel)
    }

    private fun toDoc(f: SmbFile, id: String): DocInfo {
        val dir = f.isDirectory
        return DocInfo(
            id = id,
            name = f.name.trimEnd('/'),
            isDir = dir,
            size = if (dir) 0 else f.length(),
            lastModified = f.lastModified(),
            canWrite = f.canWrite(),
        )
    }

    // -- StorageBackend ------------------------------------------------------

    override fun rootDoc(): DocInfo = toDoc(root, "")

    override fun getDoc(id: String): DocInfo? = try {
        val f = resolve(id)
        if (!f.exists()) null else toDoc(f, id)
    } catch (_: Exception) {
        null
    }

    override fun listChildren(dirId: String): List<DocInfo> {
        val dir = resolve(dirId)
        if (!dir.exists() || !dir.isDirectory) throw FileNotFoundException(dirId)
        val parentRel = decodeId(dirId)
        return dir.listFiles()?.map { child ->
            toDoc(child, childId(parentRel, child.name))
        }?.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
            ?: emptyList()
    }

    override fun openRead(id: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = resolve(id)
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        ioPool.execute {
            try {
                SmbFileInputStream(f).use { input ->
                    ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                        copy(input, out, signal)
                    }
                }
            } catch (_: Exception) {
                try { writeEnd.close() } catch (_: IOException) { }
            }
        }
        return readEnd
    }

    override fun openWrite(id: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = resolve(id)
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        ioPool.execute {
            try {
                ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                    SmbFileOutputStream(f).use { out ->
                        copy(input, out, signal)
                    }
                }
            } catch (_: Exception) {
                try { readEnd.close() } catch (_: IOException) { }
            }
        }
        return writeEnd
    }

    override fun createFile(parentId: String, name: String): DocInfo {
        val parent = resolve(parentId)
        val f = SmbFile(parent, sanitize(name))
        f.createNewFile()
        return toDoc(f, childId(decodeId(parentId), f.name))
    }

    override fun createDir(parentId: String, name: String): DocInfo {
        val parent = resolve(parentId)
        val f = SmbFile(parent, sanitize(name))
        f.mkdir()
        return toDoc(f, childId(decodeId(parentId), f.name))
    }

    override fun delete(id: String) {
        resolve(id).delete()
    }

    override fun rename(id: String, newName: String): DocInfo {
        val f = resolve(id)
        val rel = decodeId(id)
        val parentRel = rel.substringBeforeLast('/', "")
        val parent = resolve(encodeId(parentRel))
        val dest = SmbFile(parent, sanitize(newName))
        f.renameTo(dest)
        return toDoc(dest, childId(parentRel, dest.name))
    }

    override fun close() {
        ioPool.shutdownNow()
        try { context.close() } catch (_: Exception) { }
    }

    // -- helpers -------------------------------------------------------------

    private fun sanitize(name: String): String =
        name.replace('/', '_').trim().ifEmpty { "unnamed" }

    private fun copy(
        input: java.io.InputStream,
        out: java.io.OutputStream,
        signal: CancellationSignal?,
    ) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            if (signal?.isCanceled == true) throw IOException("cancelled")
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        out.flush()
    }
}
