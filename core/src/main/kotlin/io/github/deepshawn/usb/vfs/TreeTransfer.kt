package io.github.deepshawn.usb.vfs

import io.github.deepshawn.usb.block.InvalidMedia
import io.github.deepshawn.usb.block.verify
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

/** Paths include exactly one selected root. No storage URI is interpreted as a path. */
data class TreeItem(val path: String, val directory: Boolean, val bytes: Long, val modified: Long? = null) {
    val name get() = path.substringAfterLast('/')
    val parent get() = path.substringBeforeLast('/')
}

fun portableKey(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC).uppercase(Locale.ROOT)

class TreePlan(entries: List<TreeItem>) {
    val items = entries.sortedBy { it.path }
    val root get() = items.first()
    val bytes: Long
    val files = items.count { !it.directory }

    init {
        verify(items.size in 1..8192, "一次最多传输 8192 个文件和目录")
        val dirs = hashSetOf<String>()
        val names = hashSetOf<String>()
        var sum = 0L
        for (item in items) {
            val path = VolumePath.parse(item.path)
            verify(!path.isRoot && (if (item === root) item.parent.isEmpty() else item.parent in dirs),
                "目录结构无效")
            verify(item.name.isNotBlank() && item.name.none { it in "<>\"?*|" } &&
                item.name.toByteArray().toString(Charsets.UTF_8) == item.name, "存在无法移植的文件名")
            verify(names.add(portableKey(item.path)), "存在大小写或规范化后同名的项目")
            verify(item.bytes in 0..Long.MAX_VALUE - sum && (!item.directory || item.bytes == 0L),
                "无法确认源文件大小")
            sum += item.bytes
            if (item.directory) dirs.add(item.path)
        }
        bytes = sum
    }
}

interface TreeSource {
    fun snapshot(check: () -> Unit): TreePlan
    fun open(item: TreeItem): InputStream
    /** Revalidate identity immediately before removal. A directory must be empty. */
    fun remove(item: TreeItem)
}

interface TreeDestination {
    fun prepare(plan: TreePlan, check: () -> Unit)
    fun create(item: TreeItem, input: InputStream, progress: (Long) -> Unit): CopyReceipt
    fun publish(check: () -> Unit)
    /** Reopen the final paths, check the entire layout including empty directories. */
    fun verifyContents(plan: TreePlan, receipts: Map<String, CopyReceipt>, progress: (Long) -> Unit)
    fun checkConnected()
}

enum class TreePhase { COPYING, VERIFYING, CHECKING_SOURCE, REMOVING }

/** No delete calls before publication, target readback and source revalidation have all succeeded. */
fun transferTree(
    plan: TreePlan, source: TreeSource, target: TreeDestination, move: Boolean,
    progress: (Long, TreePhase) -> Unit = { _, _ -> },
) {
    var done = 0L
    fun checkSource(phase: TreePhase) {
        val current = source.snapshot { progress(done, phase) }
        verify(current.items == plan.items, "手机文件夹已变化，已停止操作")
    }
    checkSource(TreePhase.COPYING)
    target.prepare(plan) { progress(0, TreePhase.COPYING) }
    val receipts = mutableMapOf<String, CopyReceipt>()
    for (item in plan.items) {
        if (item.directory) continue
        progress(done, TreePhase.COPYING)
        val receipt = source.open(item).use { input ->
            target.create(item, input) { progress(done + it, TreePhase.COPYING) }
        }
        verify(item.bytes == receipt.bytes, "文件长度已变化")
        receipts[item.path] = receipt
        done += item.bytes
    }
    target.publish { progress(done, TreePhase.COPYING) }
    target.verifyContents(plan, receipts) { progress(it, TreePhase.VERIFYING) }
    target.checkConnected()
    if (!move) return

    done = 0L
    checkSource(TreePhase.CHECKING_SOURCE)
    for (item in plan.items) {
        if (item.directory) continue
        source.open(item).use { input ->
            receipts.getValue(item.path).verify(input) { progress(done + it, TreePhase.CHECKING_SOURCE) }
        }
        done += item.bytes
    }
    checkSource(TreePhase.CHECKING_SOURCE)
    // Never delete the selected tree recursively. Remove only verified entries, children first.
    var removed = 0
    try {
        for (item in plan.items.asReversed()) {
            progress(done, TreePhase.REMOVING)
            target.checkConnected()
            source.remove(item)
            removed++
        }
        target.checkConnected()
    } catch (e: Exception) {
        throw InvalidMedia("副本已校验，清理手机原件时中断。已移除 $removed 项，请检查两端").apply { initCause(e) }
    }
}
