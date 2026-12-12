package io.github.deepshawn.usb.host

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document as Doc
import android.system.Os
import io.github.deepshawn.usb.vfs.*
import java.io.IOException
import java.io.InputStream
import java.util.UUID

private const val LOCAL = "com.android.externalstorage.documents"

private fun requireFolder(ok: Boolean, problem: String) {
    if (!ok) throw FolderError(problem)
}

internal fun isPhoneTree(tree: Uri) = tree.authority == LOCAL &&
    Documents.getTreeDocumentId(tree).substringBefore(':').equals("primary", true)

/** Restrict moves to one explicitly granted, non-root local phone directory. */
internal class PhoneTree(private val context: Context, private val tree: Uri) : TreeSource {
    private val resolver = context.contentResolver
    private val id = Documents.getTreeDocumentId(tree)
    private val root = Documents.buildDocumentUriUsingTree(tree, id)
    private val access = SystemFolder(context, tree, root)
    private val documents = mutableMapOf<String, DocumentItem>()
    val canMove get() = documents.values.all { it.flags and Doc.FLAG_SUPPORTS_DELETE != 0 &&
        (it.directory || it.modified != null) }

    init {
        val path = id.substringAfter(':', "")
        requireFolder(isPhoneTree(tree) && path.isNotBlank() && path.split('/').none { it in listOf("", ".", "..") } &&
            !path.substringBefore('/').equals("Android", true), "请选择手机内部存储中的普通子文件夹")
    }

    override fun snapshot(check: () -> Unit): TreePlan {
        val found = mutableMapOf<String, DocumentItem>()
        val items = mutableListOf<TreeItem>()
        fun add(path: VolumePath, document: DocumentItem, expected: String) {
            check()
            requireFolder(Documents.getDocumentId(document.uri) == expected && path.name == document.name &&
                document.flags and Doc.FLAG_VIRTUAL_DOCUMENT == 0, "目录包含链接、虚拟文件或路径异常的项目")
            requireFolder(found.size < 8192 && found.put(path.value, document) == null, "项目过多或路径重复")
            val bytes = if (document.directory) 0L else document.bytes ?: throw FolderError("无法确认源文件大小")
            items += TreeItem(path.value, document.directory, bytes, document.modified)
        }
        val rootPath = VolumePath.ROOT.child(id.substringAfterLast('/').substringAfter(':'))
        val pending = ArrayDeque<Pair<VolumePath, Uri>>()
        pending.add(rootPath to root)
        while (pending.isNotEmpty()) {
            check()
            val (path, uri) = pending.removeFirst()
            val listing = SystemFolder(context, tree, uri).list()
            if (uri == root) add(path, listing.folder, id)
            else requireFolder(found[path.value] == listing.folder, "扫描时目录已变化，请重试")
            for (child in listing.children) {
                val childPath = path.child(child.name)
                add(childPath, child, Documents.getDocumentId(uri) + "/" + child.name)
                if (child.directory) pending.add(childPath to child.uri)
            }
        }
        if (documents.isEmpty()) documents.putAll(found)
        else requireFolder(found == documents, "所选文件夹内容或权限已变化，保留手机原件")
        return TreePlan(items)
    }

    override fun open(item: TreeItem): InputStream {
        val file = documents.getValue(item.path)
        requireFolder(!file.directory && access.stat(file.uri) == file, "手机文件已变化")
        return resolver.openInputStream(file.uri) ?: throw IOException()
    }

    override fun remove(item: TreeItem) {
        val document = documents.getValue(item.path)
        requireFolder(item.directory || document.modified != null, "无法核对原件修改时间")
        val current = access.stat(document.uri)
        requireFolder(current.flags and Doc.FLAG_SUPPORTS_DELETE != 0 && current.name == document.name &&
            current.directory == item.directory, "手机文件已变化或未获删除权限")
        if (item.directory) {
            // A SAF provider may implement recursive deletion. Only submit a freshly listed empty directory.
            val listing = SystemFolder(context, tree, current.uri).list()
            requireFolder(listing.children.isEmpty() && listing.folder == current, "文件夹非空，已停止清理")
        } else requireFolder(document == current, "源文件已变化，保留原件")
        requireFolder(Documents.deleteDocument(resolver, current.uri), "无法移除手机原件")
    }
}

/** A new private staging directory is renamed within the granted target, then fully reopened. */
internal class SystemTreeTarget(
    private val context: Context, private val tree: Uri, private val destination: Uri,
) : TreeDestination {
    private val resolver = context.contentResolver
    private val base = SystemFolder(context, tree, destination)
    private val directories = mutableMapOf<String, Uri>()
    private lateinit var stage: DocumentItem
    private lateinit var name: String
    private lateinit var finalRoot: DocumentItem
    private var remaining = 0L

    override fun prepare(plan: TreePlan, check: () -> Unit) {
        val volumeId = Documents.getTreeDocumentId(tree).substringBefore(':')
        val manager = context.getSystemService(StorageManager::class.java)
        requireFolder(!isPhoneTree(tree) && plan.root.directory &&
            manager.storageVolumes.any { !it.isPrimary && it.uuid.equals(volumeId, true) },
            "请选择 U 盘上的文件夹，不能移动到手机本身")
        name = plan.root.name
        remaining = plan.bytes
        base.checkTarget(name)
        check()
        stage = base.createDirectory("usb-" + UUID.randomUUID() + ".part")
        requireFolder(stage.canRename && stage.canCreate, "目标目录不支持新建和改名")
        directories[plan.root.path] = stage.uri
        for (item in plan.items.drop(1)) {
            if (!item.directory) continue
            check()
            val parent = SystemFolder(context, tree, directories.getValue(item.parent))
            directories[item.path] = parent.createDirectory(item.name).uri
        }
    }

    override fun create(item: TreeItem, input: InputStream, progress: (Long) -> Unit): CopyReceipt {
        val parent = SystemFolder(context, tree, directories.getValue(item.parent))
        val uri = Documents.createDocument(resolver, parent.folder, "application/octet-stream", item.name)
            ?: throw FolderError("无法在临时目录中新建文件")
        val newFile = parent.stat(uri)
        requireFolder(newFile.name == item.name && !newFile.directory && newFile.bytes == 0L &&
            Documents.getDocumentId(uri) == Documents.getDocumentId(parent.folder) + "/" + item.name,
            "系统更改了文件名或位置，请检查目标文件夹")
        val fd = resolver.openFileDescriptor(uri, "w") ?: throw IOException()
        return ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
            val space = Os.fstatvfs(output.fd)
            if (remaining > 0 && space.f_frsize > 0 && space.f_bavail >= 0 &&
                space.f_bavail < (remaining - 1) / space.f_frsize + 1) throw InsufficientSpace()
            val result = copyAndHash(input, output, item.bytes, progress = progress)
            output.fd.sync()
            remaining -= result.bytes
            result
        }
    }

    override fun publish(check: () -> Unit) {
        check()
        val current = base.stat(stage.uri)
        requireFolder(current.name == stage.name && current.directory, "临时目录已变化")
        base.rename(current, name)
        finalRoot = base.list().children.singleOrNull { it.directory && it.name == name }
            ?: throw FolderError("无法确认最终文件夹")
    }

    override fun verifyContents(plan: TreePlan, receipts: Map<String, CopyReceipt>, progress: (Long) -> Unit) {
        val children = plan.items.groupBy { it.parent }
        val found = mutableMapOf(plan.root.path to finalRoot)
        var done = 0L
        for (item in plan.items) {
            progress(done)
            val document = found.getValue(item.path)
            if (item.directory) {
                val list = SystemFolder(context, tree, document.uri).list().children
                val expected = children[item.path].orEmpty()
                val byName = list.associateBy { it.name }
                requireFolder(list.size == expected.size && byName.size == list.size, "目录数量校验失败")
                for (child in expected) {
                    val actual = byName[child.name] ?: throw FolderError("目录名称校验失败")
                    requireFolder(child.directory == actual.directory && (child.directory || actual.bytes == child.bytes),
                        "文件类型或长度校验失败")
                    found[child.path] = actual
                }
            } else {
                val stream = resolver.openInputStream(document.uri) ?: throw IOException()
                stream.use { input -> receipts.getValue(item.path).verify(input) { progress(done + it) } }
                done += item.bytes
            }
        }
    }

    override fun checkConnected() {
        requireFolder(base.stat(finalRoot.uri) == finalRoot, "目标文件夹已断开或变化")
    }
}

internal class PhoneFile(private val context: Context, private val uri: Uri) : TreeSource {
    override fun snapshot(check: () -> Unit): TreePlan {
        check()
        val file = SourceFile.inspect(context.contentResolver, uri)
        val size = file.bytes ?: throw FolderError("需要大小已知的本地文件")
        return TreePlan(listOf(TreeItem(VolumePath.ROOT.child(file.name).value, false, size)))
    }

    override fun open(item: TreeItem) = context.contentResolver.openInputStream(uri) ?: throw IOException()
    override fun remove(item: TreeItem): Nothing = throw FolderError("单文件导入保留原件")
}

internal sealed interface TreeRoute {
    class Mounted(val tree: Uri, val folder: Uri) : TreeRoute
    class Direct(
        val disk: io.github.deepshawn.usb.scsi.ScsiDisk,
        val part: io.github.deepshawn.usb.partition.Partition,
        val boot: ByteArray,
    ) : TreeRoute
}
