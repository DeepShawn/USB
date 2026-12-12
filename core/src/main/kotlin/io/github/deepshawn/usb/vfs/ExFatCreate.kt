package io.github.deepshawn.usb.vfs

import io.github.deepshawn.usb.block.*
import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest
import java.time.LocalDateTime

/**
 * Append one new root entry. All new streams use exFAT's NoFatChain allocation.
 * No unlink, overwrite, FAT modification, existing directory growth or repair.
 * The only live metadata updated are VolumeFlags/PercentInUse, bitmap and unused root slots.
 */
internal class ExFatCreate(
    private val disk: BlockDevice,
    private val identity: ByteArray,
    private val write: (Long, ByteArray) -> Unit,
    private val flush: () -> Unit,
) : TreeDestination {
    private val sector = disk.sectorSize
    private lateinit var layout: ExFatLayout
    private data class Allocation(val first: Int, val length: Long)
    private val allocations = mutableMapOf<String, Allocation>()
    private lateinit var children: Map<String, List<TreeItem>>
    private lateinit var directories: List<TreeItem>
    private lateinit var root: TreeItem
    private var published: ByteArray? = null

    override fun prepare(plan: TreePlan, check: () -> Unit) {
        verify(disk.read(0).contentEquals(identity) && identity.has(3, "EXFAT   "), "设备或引导区已变化，请重新识别")
        val existing = FatVolume.open(disk)
        verify(existing.format == "exFAT", "仅支持 exFAT 写入")
        layout = ExFatLayout(disk, identity, check)
        layout.audit()
        root = plan.root
        layout.checkRoot(root.name, recordSize(root))
        // Require the independent reader to understand the existing root before any write.
        verify(existing.list(VolumePath.ROOT).none { portableKey(it.name) == portableKey(root.name) }, "已有同名项目")
        directories = plan.items.filter { it.directory }
        children = plan.items.groupBy { it.parent }
        val sizes = plan.items.associateWith { item ->
            if (!item.directory) item.bytes else {
                val list = children[item.path].orEmpty()
                verify(list.map { layout.fold(it.name) }.toSet().size == list.size, "在此卷上存在同名文件")
                val needed = list.sumOf(::recordSize) + 32L
                layout.clusters(needed).toLong() * layout.clusterBytes
            }
        }
        // Largest-first reduces fragmentation failures. Reserve the whole tree before sending data.
        for ((item, length) in sizes.entries.sortedByDescending { it.value }) {
            check()
            allocations[item.path] = Allocation(layout.reserve(layout.clusters(length)), length)
        }
        flush() // Reject devices unable to complete SYNCHRONIZE CACHE before the first WRITE.
    }

    private fun recordSize(item: TreeItem) = (2 + (item.name.length + 14) / 15) * 32

    private fun entry(item: TreeItem): ByteArray {
        val name = item.name
        val size = recordSize(item)
        val allocation = allocations.getValue(item.path)
        val now = LocalDateTime.now()
        val time = ((now.year.coerceIn(1980, 2107) - 1980) shl 25) or (now.monthValue shl 21) or
            (now.dayOfMonth shl 16) or (now.hour shl 11) or (now.minute shl 5) or (now.second / 2)
        val record = ByteBuffer.allocate(size).order(LITTLE_ENDIAN)
        record.put(0, 0x85.toByte()).put(1, (size / 32 - 1).toByte()).put(4, if (item.directory) 16 else 32)
        record.putInt(8, time).putInt(12, time).putInt(16, time)
        record.put(32, 0xc0.toByte()).put(33, if (allocation.length == 0L) 1 else 3)
        record.put(35, name.length.toByte())
        var hash = 0
        for (byte in layout.fold(name).toByteArray(Charsets.UTF_16LE)) {
            hash = (((hash ushr 1) or (hash shl 15)) + (byte.toInt() and 255)) and 65535
        }
        record.putShort(36, hash.toShort()).putLong(40, allocation.length)
        record.putInt(52, allocation.first).putLong(56, allocation.length)
        for (i in name.indices) {
            val at = 64 + i / 15 * 32
            if (i % 15 == 0) record.put(at, 0xc1.toByte())
            record.putChar(at + 2 + i % 15 * 2, name[i])
        }
        record.putShort(2, entryChecksum(record.array(), 0, size).toShort())
        return record.array()
    }

    override fun create(item: TreeItem, input: InputStream, progress: (Long) -> Unit): CopyReceipt {
        val allocation = allocations.getValue(item.path)
        val sha = MessageDigest.getInstance("SHA-256")
        val stream = DataInputStream(input)
        var done = 0L
        while (done < allocation.length) {
            progress(done)
            val bytes = minOf(256L * 1024, allocation.length - done).toInt()
            val data = ByteArray((bytes + sector - 1) / sector * sector)
            stream.readFully(data, 0, bytes)
            sha.update(data, 0, bytes)
            write(layout.sectorOf(allocation.first) + done / sector, data)
            done += bytes
        }
        verify(stream.read() == -1, "源文件长度已变化")
        progress(done)
        return CopyReceipt(done, sha.digest().joinToString("") { "%02x".format(it) })
    }

    private fun syncAndCompare(blocks: Map<Long, ByteArray>) {
        flush()
        for ((at, expected) in blocks) {
            verify(disk.read(at, expected.size / sector).contentEquals(expected), "exFAT 写入后扇区校验失败")
        }
    }

    override fun publish(check: () -> Unit) {
        // New directories are not reachable from the root yet. Zero all unused directory slots.
        for (dir in directories) {
            val path = dir.path
            val allocation = allocations.getValue(path)
            val records = children[path].orEmpty()
            val data = ByteArray(allocation.length.toInt())
            var pos = 0
            for (child in records) {
                val record = entry(child)
                record.copyInto(data, pos)
                pos += record.size
            }
            for (offset in data.indices step BlockDevice.MAX_TRANSFER) {
                check()
                val block = data.copyOfRange(offset, minOf(offset + BlockDevice.MAX_TRANSFER, data.size))
                write(layout.sectorOf(allocation.first) + offset / sector, block)
            }
        }
        flush()
        val bitmap = layout.bitmapUpdates()
        val rootBlocks = layout.rootUpdates(entry(root))
        verify(disk.read(0).contentEquals(identity), "设备已更换或卷状态已变化")
        check()
        // No cooperative cancellation between dirty and clean. Never clear dirty on an I/O error.
        // A power failure can still require filesystem recovery. The phone tree is retained.
        val dirty = identity.copyOf().apply { this[106] = 2 }
        try {
            write(0, dirty)
            syncAndCompare(mapOf(0L to dirty))
            for ((sector, bytes) in bitmap) write(sector, bytes)
            syncAndCompare(bitmap)
            // Write any secondary sectors first, then the primary entry.
            for ((sector, bytes) in rootBlocks.entries.reversed()) write(sector, bytes)
            syncAndCompare(rootBlocks)
            val clean = identity.copyOf().apply { this[112] = 0xff.toByte() } // PercentInUse unknown
            write(0, clean)
            syncAndCompare(mapOf(0L to clean))
            published = clean
        } catch (e: Exception) {
            throw InvalidMedia("提交目录时中断，手机原件未删除。请停止写入，用电脑备份并检查 U 盘").apply { initCause(e) }
        }
    }

    override fun verifyContents(plan: TreePlan, receipts: Map<String, CopyReceipt>, progress: (Long) -> Unit) {
        // Reopen via the separately compiled read-only FatFs driver, never via the allocation plan.
        val volume = FatVolume.open(disk)
        val rootEntry = volume.stat(VolumePath.parse(root.path))
        verify(rootEntry.directory == root.directory && rootEntry.size == root.bytes, "目标根项目校验失败")
        var done = 0L
        for (item in plan.items) {
            progress(done)
            val path = VolumePath.parse(item.path)
            if (item.directory) {
                val listed = volume.list(path).associateBy { it.name }
                val expected = children[item.path].orEmpty()
                verify(listed.size == expected.size && expected.all { expectedItem ->
                    listed[expectedItem.name]?.let { it.directory == expectedItem.directory && it.size == expectedItem.bytes } == true
                }, "目标文件夹结构校验失败")
            } else {
                val hash = volume.transfer(Entry(path, false, item.bytes)) { progress(done + it) }
                verify(CopyReceipt(item.bytes, hash) == receipts[item.path], "目标文件内容校验失败")
                done += item.bytes
            }
        }
    }

    override fun checkConnected() {
        val expected = published
        verify(expected != null && disk.read(0).contentEquals(expected), "目标已断开或卷状态已改变")
    }
}
