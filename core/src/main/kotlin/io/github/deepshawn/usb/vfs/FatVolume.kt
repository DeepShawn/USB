package io.github.deepshawn.usb.vfs

import io.github.deepshawn.usb.block.*

private fun validateExFat(disk: BlockDevice, boot: ByteArray): Long {
    val shift = boot.u8(108)
    val clusterShift = boot.u8(109)
    verify(shift in 9..12 && 1 shl shift == disk.sectorSize && clusterShift <= 25 - shift &&
        clusterShift <= 15, "不支持的 exFAT 扇区或簇大小")
    verify(boot.u16(104) == 0x100, "仅支持 exFAT 1.0")
    val flags = boot.u16(106)
    verify(flags and 0x04 == 0, "exFAT 已标记介质故障，请先在电脑上备份重要文件")
    verify(flags and 0x02 == 0, "exFAT 卷标记为未正常卸载，已停止浏览。请先用电脑备份文件")
    verify(boot.u8(110) == 1, "目前仅支持单份 FAT 表的 exFAT 卷")
    verify(flags == 0, "不支持的 exFAT 卷状态（0x${flags.toString(16)}）")
    val sectors = boot.u64(72)
    val table = boot.u32(80)
    val length = boot.u32(84)
    val heap = boot.u32(88)
    val clusters = boot.u32(92)
    verify(sectors in 24..disk.sectors && table >= 24 && table + length <= heap &&
        clusters in 1..0x7ffffffdL && boot.u32(96) in 2..clusters + 1 &&
        length * disk.sectorSize >= 4 * (clusters + 2) &&
        heap + (clusters shl clusterShift) <= sectors, "exFAT 卷边界无效")
    val region = disk.read(0, 12)
    verify(boot.contentEquals(region.copyOf(disk.sectorSize)), "引导扇区在读取时变化")
    var sum = 0
    val bytes = 11 * disk.sectorSize
    for (i in 0 until bytes) {
        if (i != 106 && i != 107 && i != 112) sum = Integer.rotateRight(sum, 1) + region.u8(i)
    }
    for (i in bytes until region.size step 4) {
        verify(region.u32(i).toInt() == sum, "exFAT 引导区校验失败")
    }
    return sectors
}

private fun validateFat32(disk: BlockDevice, boot: ByteArray): Long {
    val cluster = boot.u8(13)
    val reserved = boot.u16(14)
    val count = boot.u8(16)
    val length = boot.u32(36)
    val sectors = boot.u32(32)
    val heap = reserved + count * length
    verify(boot.u16(11) == disk.sectorSize && cluster.countOneBits() == 1 &&
        reserved > 0 && count in 1..2 && boot.u16(17) == 0 && boot.u16(19) == 0 &&
        boot.u16(22) == 0 && boot.u16(40) == 0 && boot.u16(42) == 0 &&
        sectors in heap + 1..disk.sectors, "FAT32 版本或布局无效")
    val clusters = (sectors - heap) / cluster
    verify(clusters in 65525..0x0ffffff5L && boot.u32(44) in 2..clusters + 1 &&
        length * disk.sectorSize >= (clusters + 2) * 4, "FAT32 簇范围无效")
    repeat(count) { fat ->
        val status = disk.read(reserved + fat * length).u32(4)
        verify((status and 0x0c000000L) == 0x0c000000L, "FAT32 卷未正常卸载或存在 I/O 错误")
    }
    return sectors
}

class FatVolume private constructor(private val disk: BlockDevice, override val format: String) : ReadVolume {
    override fun list(path: VolumePath): List<Entry> {
        val sink = DirectorySink(path, disk.size)
        FatBridge.list(disk, disk.sectorSize, path.value, sink)
        return sink.entries
    }

    override fun read(entry: Entry, offset: Long, length: Int): ByteArray {
        require(!entry.directory && entry.size in 0..disk.size && offset in 0..entry.size &&
            length in 0..BlockDevice.MAX_TRANSFER && length <= entry.size - offset)
        val data = ByteArray(length)
        if (length != 0) FatBridge.read(disk, disk.sectorSize, entry.path.value, entry.size, offset, data)
        return data
    }

    companion object {
        fun open(view: BlockDevice): FatVolume {
            val boot = view.read(0)
            verify(boot.u16(510) == 0xaa55, "引导扇区签名无效")
            val exfat = boot.has(3, "EXFAT   ")
            verify(if (exfat) boot.has(0, "\u00ebv\u0090") else
                (boot.u8(0) == 0xeb || boot.u8(0) == 0xe9) && boot.has(82, "FAT32   "), "卷引导标志无效")
            val size = if (exfat) validateExFat(view, boot) else validateFat32(view, boot)
            // Pin validated geometry through every native mount, even if media changes.
            val bounded = object : BlockDevice(size, view.sectorSize) {
                override fun readExact(lba: Long, count: Int): ByteArray {
                    if (lba != 0L) return view.read(lba, count)
                    return if (count == 1) boot.copyOf() else boot + view.read(1, count - 1)
                }
            }
            return FatVolume(bounded, if (exfat) "exFAT" else "FAT32")
        }
    }
}

private class DirectorySink(private val parent: VolumePath, private val capacity: Long) {
    val entries = mutableListOf<Entry>()
    private val names = hashSetOf<String>()

    @Suppress("unused") // JNI callback
    fun add(name: String, directory: Boolean, size: Long) {
        verify(names.add(name.lowercase()) && entries.size < 8192, "文件名冲突或目录超出安全上限")
        verify(size in 0..capacity, "文件大小无效")
        entries += Entry(parent.child(name), directory, if (directory) 0 else size)
    }
}

private object FatBridge {
    init { System.loadLibrary("usb_fat") }

    external fun list(disk: BlockDevice, sectorSize: Int, path: String, sink: DirectorySink)
    external fun read(disk: BlockDevice, sectorSize: Int, path: String, size: Long, offset: Long, out: ByteArray)
}
