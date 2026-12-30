package com.mountfs.app

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Base64
import android.webkit.MimeTypeMap
import com.mountfs.app.storage.DocInfo
import com.mountfs.app.storage.ShareStore
import com.mountfs.app.storage.SmbBackend
import com.mountfs.app.storage.StorageBackend
import com.mountfs.app.storage.UsbBackend
import java.io.FileNotFoundException

/**
 * The heart of MountFS: a Storage Access Framework DocumentsProvider that
 * surfaces USB mass-storage devices and SMB network shares as roots in the
 * system Files app and in every app's file picker.
 *
 * Document id format: "<backendKey>:<backendDocId>"
 *   backendKey = "smb:<shareUuid>" or "usb:<vid>-<pid>-<serial>"
 *   backendDocId = base64url of the '/'-joined relative path ("" = root)
 */
class MountProvider : DocumentsProvider() {

    private val backends = mutableMapOf<String, StorageBackend>()
    private val lock = Any()

    // -- backend management --------------------------------------------------

    private fun backendForKey(key: String): StorageBackend = synchronized(lock) {
        backends.getOrPut(key) { createBackend(key) }
    }

    private fun createBackend(key: String): StorageBackend {
        val ctx = context!!
        return when {
            key.startsWith("smb:") -> {
                val share = ShareStore(ctx).find(key.removePrefix("smb:"))
                    ?: throw FileNotFoundException("Unknown share: $key")
                SmbBackend(share)
            }
            key.startsWith("usb:") -> {
                UsbBackend.open(ctx, key.removePrefix("usb:"))
                    ?: throw FileNotFoundException("USB device gone: $key")
            }
            else -> throw FileNotFoundException("Unknown backend: $key")
        }
    }

    private fun evict(key: String) = synchronized(lock) {
        backends.remove(key)?.let { runCatching { it.close() } }
    }

    /** Split "usb:devkey:b64" / "smb:uuid:b64" into (backendKey, docId). */
    private fun parse(documentId: String): Pair<String, String> {
        val parts = documentId.split(':', limit = 3)
        if (parts.size < 2) throw FileNotFoundException("Bad id: $documentId")
        val key = "${parts[0]}:${parts[1]}"
        val docId = if (parts.size == 3) parts[2] else ""
        return key to docId
    }

    private fun <T> withBackend(documentId: String, block: (StorageBackend, String) -> T): T {
        val (key, docId) = parse(documentId)
        return try {
            block(backendForKey(key), docId)
        } catch (e: Exception) {
            // A dead connection/USB pull should not poison the cache.
            if (e !is FileNotFoundException) evict(key)
            throw e
        }
    }

    // -- roots ----------------------------------------------------------------

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val ctx = context!!

        // SMB shares configured in the app.
        for (share in ShareStore(ctx).all()) {
            val key = "smb:${share.id}"
            // Build manually to respect the requested projection:
            result.newRow().apply {
                add(Root.COLUMN_ROOT_ID, key)
                add(Root.COLUMN_FLAGS, 0)
                add(Root.COLUMN_TITLE, share.name)
                add(Root.COLUMN_SUMMARY, "Network folder · ${share.host}")
                add(Root.COLUMN_DOCUMENT_ID, "$key:")
                add(Root.COLUMN_MIME_TYPES, "")
            }
        }

        // Attached USB mass-storage devices the user granted access to.
        for ((key, label) in UsbBackend.attachedDevices(ctx)) {
            result.newRow().apply {
                add(Root.COLUMN_ROOT_ID, key)
                add(Root.COLUMN_FLAGS, 0)
                add(Root.COLUMN_TITLE, label)
                add(Root.COLUMN_SUMMARY, "USB storage")
                add(Root.COLUMN_DOCUMENT_ID, "$key:")
                add(Root.COLUMN_MIME_TYPES, "")
            }
        }
        return result
    }

    // -- documents --------------------------------------------------------------

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        withBackend(documentId) { backend, docId ->
            val doc = backend.getDoc(docId) ?: throw FileNotFoundException(documentId)
            includeDoc(result, documentId, doc)
        }
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        withBackend(parentDocumentId) { backend, docId ->
            for (child in backend.listChildren(docId)) {
                includeDoc(result, "${parse(parentDocumentId).first}:${child.id}", child)
            }
        }
        return result
    }

    private fun includeDoc(result: MatrixCursor, documentId: String, doc: DocInfo) {
        val flags = buildList {
            if (doc.isDir) add(Document.FLAG_DIR_SUPPORTS_CREATE)
            if (!doc.isDir) add(Document.FLAG_SUPPORTS_WRITE)
            add(Document.FLAG_SUPPORTS_DELETE)
            add(Document.FLAG_SUPPORTS_RENAME)
            add(Document.FLAG_SUPPORTS_COPY)
        }.fold(0) { acc, f -> acc or f }

        result.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, documentId)
            add(Document.COLUMN_DISPLAY_NAME, doc.name)
            add(Document.COLUMN_MIME_TYPE, mimeTypeOf(doc))
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_SIZE, doc.size)
            add(Document.COLUMN_LAST_MODIFIED, doc.lastModified)
        }
    }

    private fun mimeTypeOf(doc: DocInfo): String {
        if (doc.isDir) return Document.MIME_TYPE_DIR
        val ext = doc.name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    // -- read / write -------------------------------------------------------------

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor = withBackend(documentId) { backend, docId ->
        when (mode) {
            "r" -> backend.openRead(docId, signal)
            "w", "wt" -> backend.openWrite(docId, signal)
            else -> throw UnsupportedOperationException("Mode $mode not supported")
        }
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String?,
        displayName: String?,
    ): String {
        val name = displayName?.ifBlank { null } ?: throw IllegalArgumentException("name required")
        return withBackend(parentDocumentId) { backend, docId ->
            val (key, _) = parse(parentDocumentId)
            val created = if (mimeType == Document.MIME_TYPE_DIR) {
                backend.createDir(docId, name)
            } else {
                backend.createFile(docId, name)
            }
            notifyChanged(parentDocumentId)
            "$key:${created.id}"
        }
    }

    override fun deleteDocument(documentId: String) {
        withBackend(documentId) { backend, docId ->
            backend.delete(docId)
            notifyChanged(parentOf(documentId))
        }
    }

    override fun renameDocument(documentId: String, displayName: String?): String {
        val name = displayName?.ifBlank { null } ?: throw IllegalArgumentException("name required")
        return withBackend(documentId) { backend, docId ->
            val (key, _) = parse(documentId)
            val renamed = backend.rename(docId, name)
            notifyChanged(parentOf(documentId))
            "$key:${renamed.id}"
        }
    }

    override fun getDocumentType(documentId: String): String =
        withBackend(documentId) { backend, docId ->
            val doc = backend.getDoc(docId) ?: throw FileNotFoundException(documentId)
            mimeTypeOf(doc)
        }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val (pKey, pDoc) = parse(parentDocumentId)
        val (cKey, cDoc) = parse(documentId)
        if (pKey != cKey) return false
        val pPath = relPath(pDoc)
        val cPath = relPath(cDoc)
        return cPath == pPath || cPath.startsWith("$pPath/") || pPath.isEmpty()
    }

    // -- helpers ------------------------------------------------------------------

    private fun relPath(docId: String): String =
        if (docId.isEmpty()) ""
        else String(Base64.decode(docId, Base64.URL_SAFE), Charsets.UTF_8)

    private fun parentOf(documentId: String): String {
        val (key, docId) = parse(documentId)
        val rel = relPath(docId)
        val parentRel = rel.substringBeforeLast('/', "")
        val parentId = if (parentRel.isEmpty()) "" else
            Base64.encodeToString(parentRel.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return "$key:$parentId"
    }

    private fun notifyChanged(documentId: String) {
        val uri = DocumentsContract.buildDocumentUri(AUTHORITY, documentId)
        context?.contentResolver?.notifyChange(uri, null)
    }

    override fun onCreate(): Boolean = true

    companion object {
        const val AUTHORITY = "com.mountfs.app.documents"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_MIME_TYPES,
        )
        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )

        /** Call when USB topology changes so Files refreshes the root list. */
        fun notifyRootsChanged(context: android.content.Context) {
            context.contentResolver.notifyChange(
                DocumentsContract.buildRootsUri(AUTHORITY), null)
        }
    }
}
