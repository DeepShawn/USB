package io.github.deepshawn.usb.vfs

import io.github.deepshawn.usb.block.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

private val crcTable = IntArray(256) { start ->
    var v = start
    repeat(8) { v = (v ushr 1) xor (if (v and 1 != 0) 0x82f63b78.toInt() else 0) }
    v
}

// ext4 CRC32C stores the running state, without the final XOR.
private fun crc(seed: Int, bytes: ByteArray, length: Int = bytes.size): Int {
    var value = seed
    for (i in 0 until length) value = (value ushr 8) xor crcTable[(value xor bytes.u8(i)) and 255]
    return value
}

private fun crcNumber(seed: Int, value: Long) =
    crc(seed, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array())

/** Clean, conventional Ext2/3 and extent-based Ext4. No replay, links or special files. */
class ExtVolume(private val disk: BlockDevice) : ReadVolume {
    private fun valid(ok: Boolean) = verify(ok, "Ext 元数据损坏或包含不支持的特性")

    private val sb = disk.readBytes(1024, 1024)
    private val compat = sb.u32(92)
    private val incompat = sb.u32(96)
    private val readOnly = sb.u32(100)
    private val checksums = readOnly and 0x400L != 0L
    private val wide = incompat and 0x80L != 0L
    private val blockSize: Int
    private val inodeSize: Int
    private val descriptorSize: Int
    private val blocks: Long
    private val inodesPerGroup = sb.u32(40)
    private val seed: Int
    override val format: String

    init {
        valid(sb.u16(56) == 0xef53 && sb.u32(76) == 1L && sb.u32(24) <= 2)
        verify(sb.u16(58) == 1 && sb.u32(232) == 0L && incompat and 4L == 0L, "Ext 卷需恢复或检查")
        valid((incompat and 0x22c2L) == incompat && (incompat and 2L) != 0L &&
            (readOnly and 0x46bL) == readOnly && (compat and 0x103cL) == compat)
        format = when {
            incompat and 0x40L != 0L -> "Ext4"
            compat and 4L != 0L -> "Ext3"
            else -> "Ext2"
        }
        blockSize = 1024 shl sb.u32(24).toInt()
        blocks = sb.u32(4) + (if (wide) sb.u32(336) shl 32 else 0)
        inodeSize = sb.u16(88)
        descriptorSize = if (wide) sb.u16(254) else 32
        valid(blocks in 3..disk.size / blockSize && sb.u32(20) == (if (blockSize == 1024) 1L else 0L))
        valid(inodeSize in 128..blockSize && inodeSize.countOneBits() == 1 &&
            descriptorSize == (if (wide) 64 else 32) && inodesPerGroup in 1..blockSize * 8L)
        val perGroup = sb.u32(32)
        valid(perGroup in 1..blockSize * 8L && sb.u32(0) >= 2 && (sb.u32(0) - 1) / inodesPerGroup <= (blocks - 1) / perGroup)
        if (checksums) {
            valid(sb.u8(373) == 1 && sb.u32(1020).toInt() == crc(-1, sb, 1020))
        }
        seed = if (incompat and 0x2000L != 0L) sb.u32(624).toInt() else crc(-1, sb.copyOfRange(104, 120))
    }

    private fun metadata(offset: Long, length: Int): ByteArray {
        valid(offset in 0..blocks * blockSize - length)
        return disk.readBytes(offset, length)
    }

    private fun block(number: Long): ByteArray {
        valid(number in 1 until blocks)
        return metadata(number * blockSize, blockSize)
    }

    private inner class Reader {
        private val tables = mutableMapOf<Long, Long>()
        private val pointers = mutableMapOf<Long, ByteArray>()

        fun inode(number: Long): Inode {
            valid(number in 1..sb.u32(0))
            val group = (number - 1) / inodesPerGroup
            val table = tables.getOrPut(group) {
                val at = (sb.u32(20) + 1) * blockSize + group * descriptorSize
                val desc = metadata(at, descriptorSize)
                if (checksums) {
                    val stored = desc.u16(30)
                    desc.fill(0, 30, 32)
                    valid(stored == crc(crcNumber(seed, group), desc) and 65535)
                }
                val start = desc.u32(8) + (if (wide) desc.u32(40) shl 32 else 0)
                valid(start in 1 until blocks && (blocks - start) * blockSize >= inodeSize * inodesPerGroup)
                start * blockSize
            }
            val raw = metadata(table + (number - 1) % inodesPerGroup * inodeSize, inodeSize)
            val inodeSeed = crcNumber(crcNumber(seed, number), raw.u32(100))
            if (checksums) {
                val low = raw.u16(124)
                raw.fill(0, 124, 126)
                val high = if (inodeSize >= 132 && raw.u16(128) >= 4) raw.u16(130) else null
                if (high != null) raw.fill(0, 130, 132)
                val sum = crc(inodeSeed, raw)
                valid((sum and 65535) == low && (high == null || high == sum ushr 16))
            }
            return Inode(raw, inodeSeed)
        }

        fun pointer(number: Long): ByteArray {
            if (pointers.size >= 128) pointers.clear()
            return pointers.getOrPut(number) { block(number) }
        }

        fun physical(file: Inode, logical: Long): Long {
            if (file.flags and 0x80000L != 0L) {
                var tree = file.raw.copyOfRange(40, 100)
                var level = tree.u16(6)
                valid(level <= 5)
                while (true) {
                    val n = tree.u16(2)
                    val limit = tree.u16(4)
                    valid(tree.u16(0) == 0xf30a && n in 1..limit && limit <= (tree.size - 12) / 12 &&
                        tree.u16(6) == level)
                    if (checksums && tree.size > 60) {
                        val end = 12 + limit * 12
                        valid(end <= tree.size - 4 && tree.u32(end).toInt() == crc(file.seed, tree, end))
                    }
                    var pos = 12
                    for (i in 1 until n) {
                        val next = 12 + i * 12
                        valid(tree.u32(next) > tree.u32(pos))
                        if (tree.u32(next) > logical) break
                        pos = next
                    }
                    val delta = logical - tree.u32(pos)
                    valid(delta >= 0)
                    if (level == 0) {
                        val count = tree.u16(pos + 4)
                        val start = tree.u32(pos + 8) or (tree.u16(pos + 6).toLong() shl 32)
                        valid(count in 1..32768 && delta < count && start in 1..blocks - count)
                        return start + delta
                    }
                    val child = tree.u32(pos + 4) or (tree.u16(pos + 8).toLong() shl 32)
                    tree = pointer(child)
                    level--
                }
            }
            if (logical < 12) return file.raw.u32(40 + logical.toInt() * 4)
            val slots = blockSize / 4L
            var index = logical - 12
            var span = slots
            for (depth in 1..3) {
                if (index < span) {
                    var number = file.raw.u32(40 + (11 + depth) * 4)
                    repeat(depth) {
                        span /= slots
                        number = pointer(number).u32((index / span).toInt() * 4)
                        index %= span
                    }
                    return number
                }
                index -= span
                span *= slots
            }
            throw InvalidMedia("Ext 块索引超出范围")
        }

        fun children(dir: Inode): Map<String, Long> {
            valid(dir.directory && dir.size in blockSize.toLong()..8388608 && dir.size % blockSize == 0L)
            val result = linkedMapOf<String, Long>()
            for (i in 0 until dir.size / blockSize) {
                val bytes = block(physical(dir, i))
                val end = if (checksums) blockSize - 12 else blockSize
                if (checksums) valid(bytes.u8(end + 7) == 0xde && bytes.u32(end + 8).toInt() == crc(dir.seed, bytes, end))
                var pos = 0
                while (pos < end) {
                    valid(pos + 8 <= end)
                    val number = bytes.u32(pos)
                    val length = bytes.u16(pos + 4)
                    val n = bytes.u8(pos + 6)
                    valid(length >= 8 + n && length % 4 == 0 && length <= end - pos)
                    if (number != 0L && bytes.u8(pos + 7) in 1..2) {
                        val name = bytes.decodeToString(pos + 8, pos + 8 + n, throwOnInvalidSequence = true)
                        if (name != "." && name != "..") {
                            valid(number >= sb.u32(84) && result.size < 8192 && result.put(name, number) == null)
                        }
                    }
                    pos += length
                }
            }
            return result
        }

        fun locate(path: VolumePath): Inode {
            val seen = mutableSetOf(2L)
            var item = inode(2)
            if (!path.isRoot) for (part in path.value.drop(1).split('/')) {
                val number = children(item)[part] ?: throw InvalidMedia("Ext 文件不可用")
                valid(seen.add(number))
                item = inode(number)
            }
            return item
        }
    }

    private inner class Inode(val raw: ByteArray, val seed: Int) {
        val flags = raw.u32(32)
        val directory = raw.u16(0) and 0xf000 == 0x4000
        val size = raw.u32(4) + (raw.u32(108) shl 32)

        init {
            valid(directory || raw.u16(0) and 0xf000 == 0x8000)
            valid(raw.u32(20) == 0L && raw.u16(26) > 0 && size in 0..disk.size)
            // No compression, encrypted names, inline data, htree or verity.
            valid(flags and 0x800f0L == flags)
        }
    }

    override fun list(path: VolumePath): List<Entry> = Reader().run {
        children(locate(path)).map { (name, number) ->
            val child = inode(number)
            Entry(path.child(name), child.directory, if (child.directory) 0 else child.size)
        }
    }

    override fun read(entry: Entry, offset: Long, length: Int) = Reader().run {
        val file = locate(entry.path)
        valid(!file.directory && file.size == entry.size && length in 0..BlockDevice.MAX_TRANSFER &&
            offset in 0..file.size - length)
        val result = ByteArray(length)
        var done = 0
        while (done < length) {
            val position = offset + done
            val index = position / blockSize
            val skip = (position % blockSize).toInt()
            val first = physical(file, index)
            valid(first in 1 until blocks)
            var count = 1
            while (count * blockSize - skip < length - done && physical(file, index + count) == first + count) count++
            val take = minOf(count * blockSize - skip, length - done)
            metadata(first * blockSize + skip, take).copyInto(result, done)
            done += take
        }
        result
    }
}
