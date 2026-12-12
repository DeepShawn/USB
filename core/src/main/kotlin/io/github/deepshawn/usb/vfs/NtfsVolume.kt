package io.github.deepshawn.usb.vfs

import io.github.deepshawn.usb.block.*

/**
 * NTFS 3.1 read-only subset. Only follow live $I30 references. No MFT scanning,
 * journal replay, reparse targets, EFS, sparse/compressed or alternate streams.
 */
class NtfsVolume(private val disk: BlockDevice) : ReadVolume {
    override val format = "NTFS"
    private val cluster: Int
    private val recordSize: Int
    private val indexSize: Int
    private val mft: Stream
    private val volumeSize: Long

    init {
        val boot = disk.read(0)
        valid(boot.has(3, "NTFS    ") && boot.u16(510) == 0xaa55 && boot.u16(11) == disk.sectorSize)
        val sectors = boot.u64(40)
        val ratio = boot.u8(13)
        valid(sectors in 1..disk.sectors && ratio.countOneBits() == 1)
        volumeSize = sectors * disk.sectorSize
        cluster = disk.sectorSize * ratio
        valid(cluster <= 65536)
        fun unit(at: Int): Int {
            val code = boot[at].toInt()
            val length = when (code) {
                in -16..-9 -> 1 shl -code
                in 1..128 -> code * cluster
                else -> 0
            }
            valid(length in 512..65536 && length.countOneBits() == 1)
            return length
        }
        recordSize = unit(64)
        indexSize = unit(68)
        val position = boot.u64(48)
        valid(position in 1 until sectors / ratio && position * cluster <= volumeSize - recordSize)
        val first = fix(disk.readBytes(position * cluster, recordSize), "FILE")
        mft = Record(first).stream(0x80)
        valid(mft.read(0, recordSize).contentEquals(disk.readBytes(position * cluster, recordSize)))
        val info = record(3).stream(0x70).read(0, 12)
        verify(info.u16(8) == 0x0103 && info.u16(10) == 0, "只支持状态正常的 NTFS 3.1 卷")
    }

    private fun valid(ok: Boolean) = verify(ok, "NTFS 元数据损坏或包含不支持的特性")

    private fun fix(bytes: ByteArray, signature: String): ByteArray {
        val at = bytes.u16(4)
        val count = bytes.u16(6)
        valid(bytes.has(0, signature) && count == bytes.size / 512 + 1 && at >= 8 && at + count * 2 <= 510)
        for (i in 1 until count) {
            val tail = i * 512 - 2
            valid(bytes.u16(tail) == bytes.u16(at))
            bytes.copyInto(bytes, tail, at + 2 * i, at + 2 * i + 2)
        }
        return bytes
    }

    private data class Run(val start: Long, val length: Long, val diskOffset: Long)
    private inner class Stream(val size: Long, private val bytes: ByteArray?, private val runs: List<Run>) {
        fun read(offset: Long, count: Int): ByteArray {
            valid(count in 0..BlockDevice.MAX_TRANSFER && offset in 0..size - count)
            if (bytes != null) return bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
            val result = ByteArray(count)
            var done = 0
            for (run in runs) {
                val skip = offset + done - run.start
                if (skip !in 0 until run.length) continue
                val take = minOf(run.length - skip, (count - done).toLong()).toInt()
                disk.readBytes(run.diskOffset + skip, take).copyInto(result, done)
                done += take
                if (done == count) break
            }
            valid(done == count)
            return result
        }
    }

    private fun nonresident(a: ByteArray): Stream {
        valid(a.size >= 64 && a.u64(16) == 0L && a.u16(34) == 0)
        val size = a.u64(48)
        valid(size == a.u64(56) && size <= volumeSize)
        val runs = mutableListOf<Run>()
        var offset = a.u16(32)
        var lcn = 0L
        var logical = 0L
        valid(offset >= 64)
        fun integer(length: Int, signed: Boolean): Long {
            valid(length in 1..8 && offset <= a.size - length)
            var n = if (signed && a[offset + length - 1] < 0) -1L else 0L
            for (i in length - 1 downTo 0) n = (n shl 8) or a.u8(offset + i).toLong()
            offset += length
            return n
        }
        while (offset < a.size && a.u8(offset) != 0) {
            val head = a.u8(offset++)
            val count = integer(head and 15, false)
            val delta = integer(head ushr 4, true)
            valid(delta in -lcn..disk.sectors - lcn && runs.size < 4096)
            lcn += delta
            valid(lcn > 0 && count in 1..volumeSize / cluster - lcn && count <= (volumeSize - logical) / cluster)
            runs += Run(logical, count * cluster, lcn * cluster)
            logical += count * cluster
        }
        valid(offset < a.size && logical >= size && logical == a.u64(40) && a.u64(24) == logical / cluster - 1)
        return Stream(size, null, runs)
    }

    private inner class Record(val bytes: ByteArray) {
        val directory = bytes.u16(22) and 2 != 0
        private val attrs = mutableListOf<ByteArray>()

        init {
            valid(bytes.u16(22) and 1 != 0 && bytes.u64(32) == 0L)
            var pos = bytes.u16(20)
            val used = bytes.u32(24)
            valid(pos >= 42 && used <= bytes.size)
            while (true) {
                valid(pos + 4 <= used)
                val type = bytes.u32(pos)
                if (type == 0xffffffffL) break
                valid(type != 0x20L && type != 0xc0L && pos + 24 <= used)
                val length = bytes.u32(pos + 4)
                valid(length in 24..used - pos && length % 8 == 0L)
                attrs += bytes.copyOfRange(pos, pos + length.toInt())
                pos += length.toInt()
            }
        }

        fun stream(type: Int, name: String = ""): Stream {
            val a = attrs.singleOrNull {
                val n = it.u8(9) * 2
                val start = it.u16(10)
                it.u32(0) == type.toLong() && n == name.length * 2 &&
                    (n == 0 || start <= it.size - n && String(it, start, n, Charsets.UTF_16LE) == name)
            } ?: throw InvalidMedia("NTFS 缺少唯一的数据属性")
            valid(a.u16(12) == 0)
            if (a.u8(8) == 1) return nonresident(a)
            valid(a.u8(8) == 0)
            val size = a.u32(16)
            val start = a.u16(20)
            valid(start >= 24 && size <= a.size - start)
            return Stream(size, a.copyOfRange(start, start + size.toInt()), emptyList())
        }
    }

    private fun record(number: Long): Record {
        valid(number in 0 until mft.size / recordSize)
        return Record(fix(mft.read(number * recordSize, recordSize), "FILE"))
    }

    private data class Ref(val number: Long, val sequence: Int, val entry: Entry)

    private fun children(record: Record, path: VolumePath): List<Ref> {
        valid(record.directory)
        val name = "\$I30"
        val root = record.stream(0x90, name)
        valid(root.size in 32..65536)
        val data = root.read(0, root.size.toInt())
        valid(data.u32(0) == 0x30L && data.u32(8) == indexSize.toLong())
        val allocation by lazy { record.stream(0xa0, name) }
        val bitmap by lazy { record.stream(0xb0, name) }
        val visited = mutableSetOf<Long>()
        val entries = linkedMapOf<String, Ref>()
        fun visit(block: ByteArray, header: Int, depth: Int) {
            val end = header + block.u32(header + 4)
            var offset = header + block.u32(header)
            valid(depth <= 12 && offset >= header + 16 && end <= block.size)
            while (true) {
                valid(offset + 16 <= end)
                val pos = offset.toInt()
                val length = block.u16(pos + 8)
                val key = block.u16(pos + 10)
                val flags = block.u16(pos + 12)
                val branch = flags and 1 != 0
                valid(flags <= 3 && length % 8 == 0 && length >= 16 + key + (if (branch) 8 else 0) &&
                    offset + length <= end)
                if (branch) {
                    val vcn = block.u64(pos + length - 8)
                    val unit = if (cluster > indexSize) disk.sectorSize else cluster
                    valid(depth < 12 && vcn <= allocation.size / unit && visited.size < 256 && visited.add(vcn))
                    val address = vcn * unit
                    val bit = address / indexSize
                    valid(address % indexSize == 0L &&
                        bitmap.read(bit / 8, 1).u8(0) and (1 shl (bit % 8).toInt()) != 0)
                    val next = fix(allocation.read(address, indexSize), "INDX")
                    valid(next.u64(16) == vcn)
                    visit(next, 24, depth + 1)
                }
                if (flags and 2 != 0) break
                val number = block.u32(pos) or (block.u16(pos + 4).toLong() shl 32)
                val k = pos + 16
                valid(key >= 66 && block.u8(k + 64) * 2 == key - 66)
                val attributes = block.u32(k + 56)
                // Skip DOS aliases, system records, sparse, compressed, reparse and encrypted entries.
                if (number >= 16 && block.u8(k + 65) != 2 && (attributes and 0x4e00) == 0L) {
                    val item = String(block, k + 66, key - 66, Charsets.UTF_16LE)
                    val directory = attributes and 0x10000000 != 0L
                    val size = if (directory) 0 else block.u64(k + 48)
                    valid(entries.size < 8192 && item !in entries && size <= volumeSize)
                    entries[item] = Ref(number, block.u16(pos + 6), Entry(path.child(item), directory, size))
                }
                offset += length
            }
        }
        visit(data, 16, 0)
        return entries.values.toList()
    }

    private fun locate(path: VolumePath): Record {
        var current = record(5)
        var parent = VolumePath.ROOT
        val visited = mutableSetOf(5L)
        if (!path.isRoot) for (part in path.value.drop(1).split('/')) {
            val ref = children(current, parent).singleOrNull { it.entry.name == part }
                ?: throw InvalidMedia("NTFS 文件不可用")
            valid(visited.add(ref.number))
            current = record(ref.number)
            valid(current.bytes.u16(16) == ref.sequence && current.directory == ref.entry.directory)
            parent = ref.entry.path
        }
        return current
    }

    override fun list(path: VolumePath) = children(locate(path), path).map { it.entry }

    override fun read(entry: Entry, offset: Long, length: Int): ByteArray {
        val file = locate(entry.path)
        valid(!entry.directory && !file.directory)
        val stream = file.stream(0x80)
        valid(stream.size == entry.size)
        return stream.read(offset, length)
    }
}
