package com.mountfs.app.storage

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor

/** Metadata for one file or directory inside a backend. */
data class DocInfo(
    /** Opaque id, unique within the backend. Must not contain ':'. */
    val id: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long,
    val canWrite: Boolean,
)

/**
 * A mountable storage volume: either an SMB network share or a USB
 * mass-storage device. Implementations translate between backend-native
 * handles and the opaque document ids used by [com.mountfs.app.MountProvider].
 */
interface StorageBackend {
    /** Stable key used as the first segment of every document id, e.g. "smb:3f2a". */
    val backendKey: String
    val displayName: String

    fun rootDoc(): DocInfo
    fun getDoc(id: String): DocInfo?
    fun listChildren(dirId: String): List<DocInfo>

    /** Stream a file's content to the caller (mode "r"). */
    fun openRead(id: String, signal: CancellationSignal?): ParcelFileDescriptor

    /** Accept a file's content from the caller (mode "w"). Truncates existing content. */
    fun openWrite(id: String, signal: CancellationSignal?): ParcelFileDescriptor

    fun createFile(parentId: String, name: String): DocInfo
    fun createDir(parentId: String, name: String): DocInfo
    fun delete(id: String)
    fun rename(id: String, newName: String): DocInfo

    fun close()
}
