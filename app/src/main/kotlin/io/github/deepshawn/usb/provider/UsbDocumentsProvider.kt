package io.github.deepshawn.usb.provider

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import io.github.deepshawn.usb.R
import io.github.deepshawn.usb.vfs.Entry
import io.github.deepshawn.usb.vfs.VolumePath
import io.github.deepshawn.usb.vfs.stat
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicBoolean

private val rootColumns = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
    Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES)
private val documentColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
    Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS)

class UsbDocumentsProvider : DocumentsProvider() {
    private val resolver get() = requireNotNull(context).contentResolver
    private val io by lazy {
        Handler(HandlerThread("USB file descriptors").also { it.start() }.looper)
    }

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: rootColumns)
        for (root in SharedVolumes.roots()) {
            cursor.newRow()
                .add(Root.COLUMN_ROOT_ID, root.id)
                .add(Root.COLUMN_DOCUMENT_ID, "${root.id}:/")
                .add(Root.COLUMN_TITLE, root.name)
                .add(Root.COLUMN_ICON, R.drawable.usb_icon)
                .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_MIME_TYPES, "*/*")
        }
        cursor.setNotificationUri(resolver, SharedVolumes.rootsUri)
        return cursor
    }

    private fun resolve(id: String): Pair<SharedVolumes.Root, VolumePath> {
        if (id.length !in 38..2085 || id[36] != ':') throw FileNotFoundException()
        val root = SharedVolumes.lookup(id.substring(0, 36))
        return root to VolumePath.parse(id.substring(37))
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        return try {
            val (root, parent) = resolve(parentDocumentId)
            val (other, child) = resolve(documentId)
            root === other && child.value.startsWith(parent.value.trimEnd('/') + "/") &&
                parent.value != child.value
        } catch (_: Exception) { false }
    }

    private fun query(id: String, projection: Array<out String>?, children: Boolean): Cursor = checked {
        val (root, path) = resolve(id)
        val cursor = MatrixCursor(projection ?: documentColumns)
        val entries = if (children) root.volume.list(path) else listOf(root.volume.stat(path))
        for (entry in entries) {
            val mime = if (entry.directory) Document.MIME_TYPE_DIR else MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(entry.name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            cursor.newRow()
                .add(Document.COLUMN_DOCUMENT_ID, "${root.id}:${entry.path.value}")
                .add(Document.COLUMN_DISPLAY_NAME, if (entry.path.isRoot) root.name else entry.name)
                .add(Document.COLUMN_MIME_TYPE, mime)
                .add(Document.COLUMN_FLAGS, 0)
                .add(Document.COLUMN_SIZE, if (entry.directory) null else entry.size)
        }
        root.check()
        cursor.setNotificationUri(resolver, SharedVolumes.rootsUri)
        cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?) =
        query(documentId, projection, false)

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?) =
        query(parentDocumentId, projection, true)

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("仅支持只读")
        signal?.throwIfCanceled()
        return checked {
            val (root, path) = resolve(documentId)
            val file = root.volume.stat(path)
            if (file.directory) throw FileNotFoundException()
            root.check()
            val storage = requireNotNull(context?.getSystemService(StorageManager::class.java))
            storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, Proxy(root, file, signal), io)
        }
    }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        throw FileNotFoundException("文件或会话不可用")
    } catch (_: LinkageError) {
        throw FileNotFoundException("驱动不可用")
    }

    private class Proxy(
        private val root: SharedVolumes.Root,
        private val file: Entry,
        private val signal: CancellationSignal?,
    ) : ProxyFileDescriptorCallback() {
        private val closed = AtomicBoolean(false)

        private fun checkOpen() {
            if (closed.get() || signal?.isCanceled == true) throw ErrnoException("read", OsConstants.EBADF)
            try { root.check() } catch (_: FileNotFoundException) { throw ErrnoException("read", OsConstants.ENODEV) }
        }

        override fun onGetSize(): Long {
            checkOpen()
            return file.size
        }

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            checkOpen()
            if (offset < 0 || size !in 0..data.size) throw ErrnoException("read", OsConstants.EINVAL)
            if (offset >= file.size) return 0
            val count = minOf(size.toLong(), file.size - offset).toInt()
            val bytes = try {
                root.volume.read(file, offset, count)
            } catch (_: Exception) {
                throw ErrnoException("read", OsConstants.EIO)
            }
            checkOpen()
            bytes.copyInto(data)
            return count
        }

        override fun onRelease() { closed.set(true) }
    }
}
