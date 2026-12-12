package io.github.deepshawn.usb.vfs

import io.github.deepshawn.usb.block.*
import java.util.BitSet

internal fun entryChecksum(bytes: ByteArray, start: Int, end: Int): Int {
    var value = 0
    for (i in start until end) {
        if (i != start + 2 && i != start + 3) value = (((value ushr 1) or (value shl 15)) + bytes.u8(i)) and 65535
    }
    return value
}

/**
 * Extra checks for create-only access, after FatVolume.open has validated the main boot region.
 * Account for every allocated cluster independently of the bitmap. Don't allocate on a mismatch,
 * cross-link, unrecognized allocation type or unsupported layout. Never edit the FAT.
 */
internal class ExFatLayout(val disk: BlockDevice, val boot: ByteArray, private val check: () -> Unit) {
    val sector = disk.sectorSize
    private val perCluster = 1 shl boot.u8(109)
    val clusterBytes = sector * perCluster
    private val heap = boot.u32(88)
    private val count = boot.u32(92).toInt()
    private val occupied = BitSet()
    private val rootClusters = mutableListOf<Int>()
    private val pending = ArrayDeque<Stream>()
    private data class Stream(val start: Int, val length: Long, val contiguous: Boolean)
    private var fatPage = -1
    private var fat = ByteArray(0)
    private var pages = 0
    private var directoryBytes = 0L
    private var records = 0
    private var bitmapAt = 0L
    private var bitmap = ByteArray(0)
    private val upper = CharArray(65536) { it.toChar() }
    private var hasUpper = false
    private var end = -1
    private val rootNames = mutableListOf<String>()

    fun sectorOf(cluster: Int) = heap + (cluster - 2L) * perCluster
    fun clusters(length: Long): Int {
        verify(length in 0..count.toLong() * clusterBytes, "exFAT 数据长度越界或空间不足")
        return if (length == 0L) 0 else ((length - 1) / clusterBytes + 1).toInt()
    }

    fun audit() {
        verify(count in 1..33_554_432 && boot.u8(106) == 0 && boot.u8(107) == 0,
            "卷状态或簇数量不支持直连写入")
        val primary = disk.read(0, 12)
        val backup = disk.read(12, 12)
        for (i in intArrayOf(106, 107, 112)) backup[i] = primary[i]
        verify(primary.contentEquals(backup) && boot.contentEquals(primary.copyOf(sector)), "exFAT 主备引导区不一致")
        verify(next(0) == 0xfffffff8L && next(1) == 0xffffffffL, "exFAT 保留 FAT 项异常")
        walk(boot.u32(96).toInt(), null, false) {
            verify(rootClusters.size.toLong() * clusterBytes < MAX_DIR, "根目录过大")
            rootClusters += it
        }
        directory(rootClusters, true)
        verify(hasUpper && bitmap.isNotEmpty(), "缺少大写表或分配位图")
        while (pending.isNotEmpty()) {
            val dir = pending.removeFirst()
            val chain = mutableListOf<Int>()
            walk(dir.start, clusters(dir.length), dir.contiguous) { chain += it }
            directory(chain, false)
        }
        val used = BitSet.valueOf(bitmap)
        if (used.length() > count) used.clear(count, used.length())
        verify(used == occupied, "exFAT 分配位图与文件记录不一致，已拒绝写入")
    }

    private fun next(cluster: Int): Long {
        val page = cluster / (65536 / 4)
        if (page != fatPage) {
            check()
            verify(++pages <= 32768, "FAT 链过于零散")
            val offset = page * (65536 / sector)
            val n = minOf(65536L / sector, boot.u32(84) - offset)
            verify(n > 0, "FAT 位置越界")
            fat = disk.read(boot.u32(80) + offset, n.toInt())
            fatPage = page
        }
        return fat.u32(cluster * 4 % 65536)
    }

    private fun walk(start: Int, length: Int?, contiguous: Boolean, visit: ((Int) -> Unit)? = null) {
        if (length == 0) {
            verify(start == 0, "空文件簇号异常")
            return
        }
        verify(start in 2..count + 1, "exFAT 首簇越界")
        if (contiguous) {
            val at = start - 2
            val stop = at + requireNotNull(length)
            val overlap = occupied.nextSetBit(at)
            verify(stop <= count && (overlap == -1 || overlap >= stop), "exFAT 连续簇重叠或越界")
            occupied.set(at, stop)
            if (visit != null) for (i in 0 until length) visit(start + i)
            return
        }
        var cluster = start
        var seen = 0
        while (true) {
            verify(cluster in 2..count + 1 && !occupied[cluster - 2], "exFAT 簇链交叉或越界")
            occupied.set(cluster - 2)
            visit?.invoke(cluster)
            val link = next(cluster)
            seen++
            if (link == 0xffffffffL) break
            verify(link in 2L..count + 1L && (length == null || seen < length), "exFAT 簇链无效")
            cluster = link.toInt()
        }
        verify(length == null || seen == length, "exFAT 簇链长度不符")
    }

    private fun directory(chain: List<Int>, root: Boolean) {
        val length = chain.size.toLong() * clusterBytes
        directoryBytes += length
        verify(length in 1..MAX_DIR && directoryBytes <= 256L * 1024 * 1024, "目录超出直连检查上限")
        val data = ByteArray(length.toInt())
        for ((index, cluster) in chain.withIndex()) {
            check()
            var offset = 0
            while (offset < perCluster) {
                val n = minOf(BlockDevice.MAX_TRANSFER / sector, perCluster - offset)
                disk.read(sectorOf(cluster) + offset, n).copyInto(data, index * clusterBytes + offset * sector)
                offset += n
            }
        }
        var pos = 0
        while (pos < data.size) {
            val type = data.u8(pos)
            if (type == 0) {
                if (root) end = pos
                verify((pos until data.size step 32).all { data.u8(it) == 0 }, "目录结束标志后有异常记录")
                break
            }
            if (type == 0x85) {
                val stop = pos + (data.u8(pos + 1) + 1) * 32
                verify(++records <= 262144 && stop <= data.size && stop - pos in 96..608 &&
                    data.u8(pos + 32) == 0xc0 && entryChecksum(data, pos, stop) == data.u16(pos + 2),
                    "exFAT 目录记录校验失败")
                val chars = data.u8(pos + 35)
                verify(chars in 1..255 && stop - pos == (2 + (chars + 14) / 15) * 32 &&
                    (pos + 64 until stop step 32).all { data.u8(it) == 0xc1 }, "不支持的扩展目录记录")
                if (root) rootNames += String(CharArray(chars) { i ->
                    data.u16(pos + 66 + (i / 15) * 32 + (i % 15) * 2).toChar()
                })
                val flags = data.u8(pos + 33)
                val valid = data.u64(pos + 40)
                val stream = Stream(data.u32(pos + 52).toInt(), data.u64(pos + 56), flags == 3)
                verify(flags in 1..3 && flags != 2 && valid <= stream.length, "不支持的文件分配标记或长度")
                if (data.u8(pos + 4) and 16 != 0) {
                    verify(valid == stream.length && valid in 1..MAX_DIR && valid % clusterBytes == 0L,
                        "exFAT 目录长度异常")
                    pending += stream
                } else walk(stream.start, clusters(stream.length), stream.contiguous)
                pos = stop
                continue
            }
            if (type >= 128) {
                verify(root && type in 0x81..0x83, "存在不支持的 exFAT 特殊条目")
                if (type != 0x83) systemStream(data, pos, type == 0x81)
            }
            pos += 32
        }
    }

    private fun systemStream(data: ByteArray, pos: Int, isBitmap: Boolean) {
        val start = data.u32(pos + 20).toInt()
        val length = data.u64(pos + 24)
        verify(if (isBitmap) bitmap.isEmpty() && data.u8(pos + 1) == 0 && length == (count + 7L) / 8
            else !hasUpper && length in 2..131072 && length % 2 == 0L, "系统文件大小异常")
        var expected = start
        walk(start, clusters(length), false) { verify(it == expected++, "不支持碎片化系统文件") }
        val bytes = ByteArray(length.toInt())
        for (offset in bytes.indices step BlockDevice.MAX_TRANSFER) {
            val n = minOf(bytes.size - offset, BlockDevice.MAX_TRANSFER)
            disk.readBytes(sectorOf(start) * sector + offset, n).copyInto(bytes, offset)
        }
        if (isBitmap) {
            bitmapAt = sectorOf(start)
            bitmap = bytes
        } else {
            var checksum = 0
            for (byte in bytes) checksum = Integer.rotateRight(checksum, 1) + (byte.toInt() and 255)
            verify(checksum == data.u32(pos + 4).toInt(), "exFAT 大写表校验失败")
            var index = 0
            var i = 0
            while (i < bytes.size) {
                val code = bytes.u16(i)
                i += 2
                verify(index < upper.size, "大写表越界")
                if (code == 65535 && index != 65535) {
                    verify(i < bytes.size && bytes.u16(i) > 0, "大写表编码异常")
                    index += bytes.u16(i)
                    i += 2
                } else upper[index++] = code.toChar()
            }
            verify(index == upper.size, "大写表不完整")
            hasUpper = true
        }
    }

    fun fold(name: String) = String(CharArray(name.length) { upper[name[it].code] })

    fun checkRoot(name: String, bytes: Int) {
        verify(rootNames.size < 8192 && rootNames.none { fold(it) == fold(name) || portableKey(it) == portableKey(name) },
            "根目录已满或存在同名项目")
        verify(end >= 0 && end + bytes <= rootClusters.size.toLong() * clusterBytes, "根目录没有足够的空目录项")
    }

    private var freeHint = 0
    fun reserve(n: Int): Int {
        if (n == 0) return 0
        var start = occupied.nextClearBit(freeHint)
        while (start <= count - n) {
            val next = occupied.nextSetBit(start)
            if (next < 0 || next >= start + n) {
                occupied.set(start, start + n)
                freeHint = occupied.nextClearBit(freeHint)
                return start + 2
            }
            start = occupied.nextClearBit(next)
        }
        throw InvalidMedia("剩余连续空间不足，未写入目录")
    }

    fun bitmapUpdates(): Map<Long, ByteArray> {
        val updated = occupied.toByteArray().copyOf(bitmap.size)
        val result = mutableMapOf<Long, ByteArray>()
        for (i in bitmap.indices) {
            val delta = updated.u8(i) and bitmap.u8(i).inv()
            if (delta == 0) continue
            val lba = bitmapAt + i / sector
            val block = result.getOrPut(lba) { disk.read(lba) }
            verify(block[i % sector] == bitmap[i], "位图发生变化")
            block[i % sector] = (bitmap.u8(i) or delta).toByte()
        }
        return result
    }

    fun rootUpdates(entry: ByteArray): Map<Long, ByteArray> {
        val result = mutableMapOf<Long, ByteArray>()
        for (i in entry.indices step 32) {
            val pos = end + i
            val lba = sectorOf(rootClusters[pos / clusterBytes]) + (pos % clusterBytes) / sector
            val block = result.getOrPut(lba) { disk.read(lba) }
            verify(block[pos % sector].toInt() == 0, "目标目录已变化")
            entry.copyInto(block, pos % sector, i, i + 32)
        }
        return result
    }

    private companion object { const val MAX_DIR = 8L * 1024 * 1024 }
}
