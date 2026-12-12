package io.github.deepshawn.usb.partition

import io.github.deepshawn.usb.block.BlockDevice
import io.github.deepshawn.usb.block.has
import io.github.deepshawn.usb.block.u8
import io.github.deepshawn.usb.block.u16
import io.github.deepshawn.usb.block.u32
import io.github.deepshawn.usb.block.verify

enum class Table { MBR, GPT, RAW }

data class Partition(val start: Long, val sectors: Long, val type: String, val name: String = "", val attributes: Long = 0) {
    val allowsExFatCreate get() = attributes == 0L && (type == "RAW" || type == "0x07" ||
        type == "ebd0a0a2-b9e5-4433-87c0-68b6b72699c7")
    fun open(disk: BlockDevice) = disk.slice(start, sectors)
}

data class Layout(val table: Table, val partitions: List<Partition>)

private data class Entry(val type: Int, val start: Long, val length: Long) {
    val extended get() = type == 0x05 || type == 0x0f || type == 0x85
    fun partition(base: Long = 0) = Partition(start + base, length, "0x" + type.toString(16).padStart(2, '0'))
}

private fun entries(bytes: ByteArray): List<Entry> {
    verify(bytes.u16(510) == 0xaa55, "缺少 MBR/EBR 签名")
    return List(4) {
        val pos = 446 + it * 16
        val entry = Entry(bytes.u8(pos + 4), bytes.u32(pos + 8), bytes.u32(pos + 12))
        verify(bytes.u8(pos) in listOf(0, 128), "分区引导标志无效")
        verify(
            if (entry.type == 0) entry.start == 0L && entry.length == 0L
            else entry.start > 0 && entry.length > 0,
            "分区条目无效",
        )
        entry
    }
}

internal fun checkRanges(parts: List<Partition>, first: Long, end: Long) {
    var next = first
    for (part in parts.sortedBy { it.start }) {
        verify(part.sectors > 0 && part.start >= next && part.start <= end - part.sectors, "分区重叠或越界")
        next = part.start + part.sectors
    }
}

private fun logicalPartitions(disk: BlockDevice, container: Entry): List<Partition> {
    val end = container.start + container.length
    var lba = container.start
    val visited = mutableSetOf<Long>()
    val logical = mutableListOf<Partition>()
    while (true) {
        verify(visited.size < 128 && visited.add(lba), "扩展分区链过长或存在循环")
        val records = entries(disk.read(lba))
        val volume = records[0]
        val link = records[1]
        verify(records.drop(2).all { it.type == 0 }, "EBR 条目过多")
        verify(volume.type != 0 && !volume.extended && volume.type != 0xee, "逻辑分区类型无效")
        logical += volume.partition(lba)
        if (link.type == 0) break
        lba = container.start + link.start
        verify(link.extended && lba <= end - link.length, "扩展分区链接越界")
    }
    checkRanges(logical + visited.map { Partition(it, 1, "EBR") }, container.start, end)
    return logical
}

fun inspect(disk: BlockDevice): Layout {
    val boot = disk.read(0)
    val raw = Layout(Table.RAW, listOf(Partition(0, disk.sectors, "RAW")))
    // A superfloppy's boot code can occupy the MBR entry area.
    if (boot.u16(510) != 0xaa55) {
        verify(disk.sectors == 1L || !disk.read(1).has(0, "EFI PART"), "GPT 保护分区缺失")
        return raw
    }
    val protective = (0..3).any { boot.u8(450 + it * 16) == 0xee }
    if (!protective && (boot.u8(0) == 0xeb || boot.u8(0) == 0xe9) &&
        (boot.has(3, "EXFAT   ") || boot.u16(11) == disk.sectorSize && boot.u8(13).countOneBits() == 1)
    ) return raw

    val entries = entries(boot).filter { it.type != 0 }
    if (protective) {
        verify(entries.size == 1 && entries.single().start == 1L &&
            entries.single().length == minOf(0xffffffffL, disk.sectors - 1), "无效或混合保护 MBR")
        return readGpt(disk)
    }
    verify(disk.sectors == 1L || !disk.read(1).has(0, "EFI PART"), "GPT 保护分区缺失")
    if (entries.isEmpty()) return raw
    verify(entries.count { it.extended } <= 1, "多个扩展分区")
    checkRanges(entries.map { it.partition() }, 1, disk.sectors)
    return Layout(Table.MBR, entries.flatMap {
        if (it.extended) logicalPartitions(disk, it) else listOf(it.partition())
    })
}

/** Signature hints only. A filesystem driver still has to validate the volume. */
fun signature(volume: BlockDevice): String? {
    val boot = volume.read(0)
    if (boot.u16(510) == 0xaa55) {
        when {
            boot.has(3, "EXFAT   ") -> return "exFAT"
            boot.has(3, "NTFS    ") -> return "NTFS"
            boot.has(3, "-FVE-FS-") -> return "BitLocker"
            boot.has(82, "FAT32   ") -> return "FAT32"
            boot.has(54, "FAT16   ") -> return "FAT16"
            boot.has(54, "FAT12   ") -> return "FAT12"
        }
    }
    if (volume.size >= 2048) {
        val sb = volume.read(1024L / volume.sectorSize)
        if (sb.u16(1024 % volume.sectorSize + 56) == 0xef53) return "Ext"
    }
    return null
}
