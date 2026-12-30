package com.mountfs.app.storage

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.util.Base64
import me.jahnen.libaums.core.UsbMassStorageDevice
import me.jahnen.libaums.core.fs.FileSystem
import me.jahnen.libaums.core.fs.UsbFile
import me.jahnen.libaums.core.fs.UsbFileInputStream
import me.jahnen.libaums.core.fs.UsbFileOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors

/**
 * A USB mass-storage device (flash drive, external SSD/HDD, card reader)
 * accessed through the Android USB Host API + libaums. FAT32 is supported;
 * exFAT/NTFS are not (the device is skipped with a clear error).
 *
 * Document ids are base64url of the '/'-joined relative path ("" = root),
 * exactly like [SmbBackend].
 */
class UsbBackend private constructor(
    private val appContext: Context,
    private val devKey: String,
    private val device: UsbMassStorageDevice,
    private val fs: FileSystem,
) : StorageBackend {

    override val backendKey: String = "usb:$devKey"
    override val displayName: String =
        fs.volumeLabel.ifBlank { device.usbDevice.productName ?: "USB storage" }

    private val ioPool = Executors.newCachedThreadPool()

    // -- id mapping ----------------------------------------------------------

    private fun encodeId(relativePath: String): String =
        if (relativePath.isEmpty()) ""
        else Base64.encodeToString(relativePath.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun decodeId(id: String): String =
        if (id.isEmpty()) ""
        else String(Base64.decode(id, Base64.URL_SAFE), Charsets.UTF_8)

    private fun resolve(id: String): UsbFile {
        val rel = decodeId(id)
        if (rel.isEmpty()) return fs.rootDirectory
        return fs.rootDirectory.search(rel) ?: throw FileNotFoundException(rel)
    }

    private fun childId(parentRel: String, name: String): String {
        val rel = if (parentRel.isEmpty()) name else "$parentRel/$name"
        return encodeId(rel)
    }

    private fun toDoc(f: UsbFile, id: String): DocInfo = DocInfo(
        id = id,
        name = if (f.isRoot) displayName else f.name,
        isDir = f.isDirectory,
        size = if (f.isDirectory) 0 else f.length,
        lastModified = f.lastModified(),
        canWrite = true,
    )

    // -- StorageBackend ------------------------------------------------------

    override fun rootDoc(): DocInfo = toDoc(fs.rootDirectory, "")

    override fun getDoc(id: String): DocInfo? = try {
        toDoc(resolve(id), id)
    } catch (_: Exception) {
        null
    }

    override fun listChildren(dirId: String): List<DocInfo> {
        val dir = resolve(dirId)
        if (!dir.isDirectory) throw FileNotFoundException(dirId)
        val parentRel = decodeId(dirId)
        return dir.listFiles()
            .map { child -> toDoc(child, childId(parentRel, child.name)) }
            .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    override fun openRead(id: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = resolve(id)
        if (f.isDirectory) throw FileNotFoundException("is directory: $id")
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        ioPool.execute {
            try {
                UsbFileInputStream(f).use { input ->
                    ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                        copy(input, out, signal)
                    }
                }
            } catch (_: Exception) {
                try { writeEnd.close() } catch (_: IOException) { }
            } finally {
                runCatching { f.close() }
            }
        }
        return readEnd
    }

    override fun openWrite(id: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = resolve(id)
        if (f.isDirectory) throw FileNotFoundException("is directory: $id")
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        ioPool.execute {
            try {
                ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                    UsbFileOutputStream(f).use { out ->
                        copy(input, out, signal)
                    }
                    f.flush()
                }
            } catch (_: Exception) {
                try { readEnd.close() } catch (_: IOException) { }
            } finally {
                runCatching { f.close() }
            }
        }
        return writeEnd
    }

    override fun createFile(parentId: String, name: String): DocInfo {
        val parent = resolve(parentId)
        val f = parent.createFile(sanitize(name))
        return toDoc(f, childId(decodeId(parentId), f.name))
    }

    override fun createDir(parentId: String, name: String): DocInfo {
        val parent = resolve(parentId)
        val f = parent.createDirectory(sanitize(name))
        return toDoc(f, childId(decodeId(parentId), f.name))
    }

    override fun delete(id: String) {
        if (decodeId(id).isEmpty()) throw IOException("Cannot delete the volume root")
        resolve(id).delete()
    }

    override fun rename(id: String, newName: String): DocInfo {
        val f = resolve(id)
        f.name = sanitize(newName) // libaums rename = name setter
        val rel = decodeId(id)
        val parentRel = rel.substringBeforeLast('/', "")
        return toDoc(f, childId(parentRel, f.name))
    }

    override fun close() {
        ioPool.shutdownNow()
        runCatching { device.close() }
    }

    // -- helpers ---------------------------------------------------------------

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

    companion object {
        /** Stable key for a UsbDevice: "vid-pid-serial". */
        fun deviceKey(device: UsbDevice): String {
            val serial = try {
                device.serialNumber ?: "noserial"
            } catch (_: SecurityException) {
                "noperm"
            }
            return "${device.vendorId}-${device.productId}-$serial"
        }

        /**
         * USB mass-storage devices currently attached AND permission-granted,
         * as (backendKey, label) pairs for [com.mountfs.app.MountProvider.queryRoots].
         */
        fun attachedDevices(context: Context): List<Pair<String, String>> {
            val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
            return UsbMassStorageDevice.getMassStorageDevices(context)
                .filter { manager.hasPermission(it.usbDevice) }
                .map { dev ->
                    val key = "usb:${deviceKey(dev.usbDevice)}"
                    val label = dev.usbDevice.productName ?: "USB storage"
                    key to label
                }
        }

        /** Open the device matching [devKey], or null if it's gone. */
        fun open(context: Context, devKey: String): UsbBackend? {
            val dev = UsbMassStorageDevice.getMassStorageDevices(context)
                .firstOrNull { deviceKey(it.usbDevice) == devKey }
                ?: return null
            dev.init()
            val partition = dev.partitions.firstOrNull()
                ?: throw IOException("No partitions found on USB device")
            val fs = try {
                partition.fileSystem
            } catch (e: Exception) {
                dev.close()
                throw IOException(
                    "Unsupported filesystem (need FAT32; exFAT/NTFS are not supported yet)", e)
            }
            return UsbBackend(context.applicationContext, devKey, dev, fs)
        }
    }
}
