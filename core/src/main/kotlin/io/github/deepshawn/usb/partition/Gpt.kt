package io.github.deepshawn.usb.partition

import io.github.deepshawn.usb.block.BlockDevice
import io.github.deepshawn.usb.block.has
import io.github.deepshawn.usb.block.u32
import io.github.deepshawn.usb.block.u64
import io.github.deepshawn.usb.block.verify
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

private fun ByteArray.crc(length: Int = size) = CRC32().apply { update(this@crc, 0, length) }.value

private fun ByteArray.guid(offset: Int): UUID {
    val b = ByteBuffer.wrap(this, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
    val msb = (b.int.toLong() shl 32) or ((b.short.toLong() and 65535) shl 16) or (b.short.toLong() and 65535)
    return UUID(msb, b.order(ByteOrder.BIG_ENDIAN).long)
}

private data class Header(
    val first: Long, val last: Long, val id: UUID,
    val count: Int, val stride: Int, val entriesCrc: Long,
)

private val zero = UUID(0, 0)

private fun BlockDevice.gptCopy(primary: Boolean): Pair<Header, ByteArray> {
    val at = if (primary) 1 else sectors - 1
    val bytes = read(at)
    verify(bytes.has(0, "EFI PART") && bytes.u32(8) == 0x10000L, "GPT 签名或版本无效")
    val length = bytes.u32(12)
    verify(length in 92..sectorSize.toLong() && bytes.u32(20) == 0L, "GPT 头大小或保留字段无效")
    val crc = bytes.u32(16)
    bytes.fill(0, 16, 20)
    verify(bytes.crc(length.toInt()) == crc, "GPT 头 CRC 错误")
    verify(bytes.u64(24) == at && bytes.u64(32) == (if (primary) sectors - 1 else 1L), "GPT 头位置无效")
    val first = bytes.u64(40)
    val last = bytes.u64(48)
    val id = bytes.guid(56)
    val start = bytes.u64(72)
    val count = bytes.u32(80)
    val stride = bytes.u32(84)
    verify(id != zero && count in 1..4096 && stride in 128..4096 && stride.countOneBits() == 1,
        "GPT 磁盘标识或条目规格无效")
    val size = count * stride
    verify(size <= BlockDevice.MAX_TRANSFER, "GPT 分区表超过安全读取上限")
    val blocks = (size + sectorSize - 1) / sectorSize
    verify(first >= 2 + blocks && last >= first && last < sectors - 1 - blocks, "GPT 可用范围无效")
    verify(if (primary) start in 2..first - blocks else start in last + 1..sectors - 1 - blocks,
        "GPT 分区表位置越界")
    val data = read(start, blocks.toInt()).copyOf(size.toInt())
    verify(data.crc() == bytes.u32(88), "GPT 条目 CRC 错误")
    return Header(first, last, id, count.toInt(), stride.toInt(), bytes.u32(88)) to data
}

internal fun readGpt(disk: BlockDevice): Layout {
    verify(disk.sectors >= 6, "GPT 设备过小")
    val (header, data) = disk.gptCopy(true)
    val (backup, mirror) = disk.gptCopy(false)
    verify(header == backup && data.contentEquals(mirror), "GPT 主备副本不一致")
    val ids = mutableSetOf<UUID>()
    val partitions = buildList {
        repeat(header.count) { index ->
            val pos = index * header.stride
            val type = data.guid(pos)
            if (type == zero) return@repeat
            val id = data.guid(pos + 16)
            verify(id != zero && ids.add(id), "GPT 分区标识为空或重复")
            val start = data.u64(pos + 32)
            val end = data.u64(pos + 40)
            verify(start in header.first..header.last && end in start..header.last, "GPT 分区越界")
            val name = String(data, pos + 56, 72, Charsets.UTF_16LE).substringBefore('\u0000')
                .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
            add(Partition(start, end - start + 1, type.toString(), name, ByteBuffer.wrap(data, pos + 48, 8).order(ByteOrder.LITTLE_ENDIAN).long))
        }
    }
    checkRanges(partitions, header.first, header.last + 1)
    return Layout(Table.GPT, partitions)
}
