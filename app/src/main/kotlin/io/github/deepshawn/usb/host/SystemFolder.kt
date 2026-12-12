package io.github.deepshawn.usb.host

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.storage.StorageManager
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document as Doc
import android.provider.OpenableColumns
import android.system.Os
import io.github.deepshawn.usb.block.InvalidMedia
import io.github.deepshawn.usb.provider.SharedVolumes
import io.github.deepshawn.usb.vfs.*
import java.io.FileNotFoundException
import java.io.IOException
import java.text.Normalizer
import java.util.UUID

internal class FolderError(reason: String) : IOException(reason)

internal data class SourceFile(val uri: Uri, val name: String, val bytes: Long?) {
    companion object {
        fun inspect(resolver: ContentResolver, uri: Uri): SourceFile {
            if (uri.scheme != "content" || uri.authority == SharedVolumes.AUTHORITY) {
                throw FolderError("请从手机本地选择文件")
            }
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            return resolver.query(uri, columns, null, null, null)?.use {
                if (!it.moveToFirst()) throw FolderError("无法读取所选文件")
                SourceFile(uri, it.getString(0).orEmpty(), it.optionalLong(1))
            } ?: throw IOException()
        }
    }
}

private fun Cursor.optionalLong(index: Int) = if (isNull(index)) null else getLong(index).takeIf { it >= 0 }

internal data class DocumentItem(
    val uri: Uri, val name: String, val directory: Boolean, val bytes: Long?,
    val modified: Long?, val flags: Int,
) {
    val canCreate get() = directory && flags and Doc.FLAG_DIR_SUPPORTS_CREATE != 0
    val canRename get() = flags and Doc.FLAG_SUPPORTS_RENAME != 0
    // SAF deleteDocument can recursively delete trees. Do not offer it for folders.
    val canDelete get() = !directory && flags and Doc.FLAG_SUPPORTS_DELETE != 0
}

private const val MAX_ENTRIES = 8192

internal class Listing(val storage: String, val folder: DocumentItem, val children: List<DocumentItem>) {
    private val names = children.mapTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) {
        Normalizer.normalize(it.name, Normalizer.Form.NFC)
    }

    fun nameProblem(name: String): String? {
        try {
            VolumePath.ROOT.child(name)
        } catch (_: InvalidMedia) {
            return "名称含无效字符或过长"
        }
        if (name.isBlank() || name.toByteArray().size > 255) return "名称为空或过长"
        if (Normalizer.normalize(name, Normalizer.Form.NFC) in names) return "已有同名项目，请换一个名称"
        return null
    }

    fun renamed(item: DocumentItem, name: String, result: Uri?): Uri {
        val target = children.singleOrNull { it.name == name }
        if (target == null || target.directory != item.directory || children.any { it.name == item.name } ||
            result != null && result != target.uri || !item.directory && target.bytes != item.bytes) {
            throw FolderError("无法确认重命名结果，请刷新检查目录")
        }
        if (result == null && !item.directory && target.modified != item.modified) {
            throw FolderError("文件已变化，请刷新检查")
        }
        return target.uri
    }
}

/** Only the platform's local filesystem provider. No persisted grant or raw USB handle. */
internal class SystemFolder(private val context: Context, private val tree: Uri, val folder: Uri) {
    private val resolver = context.contentResolver
    private val columns = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE,
        Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED, Doc.COLUMN_FLAGS)

    private fun checkGrant() {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (tree.scheme != "content" || tree.authority != "com.android.externalstorage.documents" ||
            !Documents.isTreeUri(tree) || folder.authority != tree.authority ||
            Documents.getTreeDocumentId(tree) != Documents.getTreeDocumentId(folder)) {
            throw FolderError("请在系统文件选择器中选择 U 盘或本地存储的文件夹")
        }
        if (context.checkUriPermission(folder, Process.myPid(), Process.myUid(), flags) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) throw FolderError("缺少读写权限，请重新选择文件夹并允许访问")
    }

    private fun query(uri: Uri): List<DocumentItem> {
        val entries = mutableListOf<DocumentItem>()
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException()
        cursor.use {
            if (it.extras.getBoolean(Documents.EXTRA_LOADING) || it.extras.containsKey(Documents.EXTRA_ERROR)) {
                throw FolderError("无法完整列出目录，请刷新后重试")
            }
            while (it.moveToNext()) {
                if (entries.size >= MAX_ENTRIES) throw FolderError("此目录项目过多，请选择较小的文件夹")
                val item = Documents.buildDocumentUriUsingTree(tree, it.getString(0))
                entries += DocumentItem(item, it.getString(1), it.getString(2) == Doc.MIME_TYPE_DIR,
                    it.optionalLong(3), it.optionalLong(4), it.getInt(5))
            }
        }
        return entries
    }

    internal fun stat(uri: Uri) = query(uri).singleOrNull()?.takeIf { it.uri == uri }
        ?: throw FolderError("项目已变化或设备已断开，请刷新")

    fun list(): Listing {
        checkGrant()
        val parent = stat(folder)
        if (!parent.directory) throw FolderError("请选择文件夹")
        val children = query(Documents.buildChildDocumentsUriUsingTree(tree, Documents.getDocumentId(folder)))
        val id = Documents.getTreeDocumentId(tree).substringBefore(':')
        val storage = if (id.equals("primary", true)) "手机内部存储" else {
            val manager = context.getSystemService(StorageManager::class.java)
            val volume = manager.storageVolumes.firstOrNull { it.uuid.equals(id, true) }
            listOfNotNull(volume?.getDescription(context), id).joinToString(" · ")
        }
        return Listing(storage, parent, children.sortedWith(
            compareByDescending<DocumentItem> { it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }))
    }

    internal fun checkTarget(name: String, original: DocumentItem? = null) {
        val current = list()
        if (!current.folder.canCreate) throw FolderError("该目录不允许写入")
        if (original == null && current.children.size >= MAX_ENTRIES) throw FolderError("该目录项目已达到上限")
        if (original != null && (original !in current.children || !original.canRename)) {
            throw FolderError("项目已变化或无法重命名，请刷新")
        }
        current.nameProblem(name)?.let { throw FolderError(it) }
    }

    fun createDirectory(name: String): DocumentItem {
        checkTarget(name)
        val uri = Documents.createDocument(resolver, folder, Doc.MIME_TYPE_DIR, name) ?: throw IOException()
        val created = stat(uri)
        if (created.name != name || !created.directory) throw FolderError("系统更改了新建项目，请刷新确认")
        return created
    }

    fun rename(item: DocumentItem, name: String) {
        checkTarget(name, item)
        commitRename(item, name) {}
    }

    private fun commitRename(item: DocumentItem, name: String, verifyRecovered: (Uri) -> Unit) {
        // Android 9 may look up the old path after a successful filesystem rename.
        // Never repeat a mutation based on that error. Reconcile the directory instead.
        val result = try {
            Documents.renameDocument(resolver, item.uri, name)
        } catch (_: FileNotFoundException) {
            null
        }
        val destination = list().renamed(item, name, result)
        if (result == null) verifyRecovered(destination)
    }

    fun deleteFile(item: DocumentItem) {
        val current = list()
        if (!current.folder.canCreate || !item.canDelete || item !in current.children) {
            throw FolderError("文件已变化或不允许删除，请刷新")
        }
        try {
            Documents.deleteDocument(resolver, item.uri)
        } catch (_: FileNotFoundException) {
            // As with rename, require a fresh, successful listing before reporting absence.
        }
        if (list().children.any { it.uri == item.uri || it.name == item.name }) {
            throw FolderError("无法确认文件已删除，请刷新检查")
        }
    }

    /** Never open an existing destination for writing, even when the user changes the name. */
    fun importFile(source: SourceFile, name: String, progress: (Long, Boolean) -> Unit): CopyReceipt {
        checkTarget(name)
        val temporary = "usb-" + UUID.randomUUID() + ".part"
        val uri = Documents.createDocument(resolver, folder, "application/octet-stream", temporary)
            ?: throw FolderError("无法新建临时文件，请检查空间和写入权限")
        var committed = false
        try {
            val item = stat(uri)
            if (item.name != temporary || item.bytes != 0L || !item.canRename || !item.canDelete ||
                item.flags and Doc.FLAG_SUPPORTS_WRITE == 0) {
                throw FolderError("目标不支持临时文件写入和重命名")
            }
            val input = resolver.openInputStream(source.uri) ?: throw IOException()
            val receipt = input.use { stream ->
                val descriptor = resolver.openFileDescriptor(uri, "w") ?: throw IOException()
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                    val space = Os.fstatvfs(output.fd)
                    val bytes = space.f_bavail.takeIf { it >= 0 && space.f_frsize > 0 &&
                        it <= Long.MAX_VALUE / space.f_frsize }?.times(space.f_frsize)
                    val written = copyAndHash(stream, output, source.bytes, bytes) { progress(it, false) }
                    output.fd.sync()
                    written
                }
            }
            val saved = resolver.openInputStream(uri) ?: throw IOException()
            saved.use { receipt.verify(it) { done -> progress(done, true) } }
            val verified = stat(uri)
            if (verified.name != temporary || verified.bytes != receipt.bytes) throw IOException()
            checkTarget(name, verified)
            progress(receipt.bytes, true) // Last cancellation check before committing the name.
            commitRename(verified, name) { finalUri ->
                val final = resolver.openInputStream(finalUri) ?: throw IOException()
                final.use { receipt.verify(it) { done -> progress(done, true) } }
            }
            committed = true
            return receipt
        } finally {
            if (!committed) {
                // Never delete the requested final name or another existing document.
                runCatching {
                    val partial = stat(uri)
                    if (partial.name == temporary && partial.canDelete) Documents.deleteDocument(resolver, uri)
                }
            }
        }
    }
}

internal fun Exception.folderMessage(): String = when (this) {
    is FolderError, is InvalidMedia, is InsufficientSpace ->
        message ?: "无法写入"
    is io.github.deepshawn.usb.scsi.SenseError, is io.github.deepshawn.usb.scsi.TransportError -> userMessage()
    is SecurityException -> "访问权限已失效，请重新选择目标文件夹"
    else -> "操作未完成，请检查设备连接、可用空间和文件夹权限"
}
