package io.github.deepshawn.usb.scsi

import io.github.deepshawn.usb.block.*
import io.github.deepshawn.usb.partition.Partition
import io.github.deepshawn.usb.partition.inspect
import io.github.deepshawn.usb.vfs.*
import java.nio.ByteBuffer

class ScsiDisk private constructor(
    private val bot: Bot,
    val lun: Int,
    val model: String,
    sectors: Long,
    sectorSize: Int,
    val physicalSectorSize: Int?,
) : BlockDevice(sectors, sectorSize) {
    override fun readExact(lba: Long, count: Int): ByteArray {
        val cdb = if (lba + count - 1 <= 0xffffffffL) {
            ByteBuffer.allocate(10).put(0x28).put(0).putInt(lba.toInt()).put(0).putShort(count.toShort())
        } else {
            ByteBuffer.allocate(16).put(0x88.toByte()).put(0).putLong(lba).putInt(count)
        }
        return bot.command(lun, cdb.array(), count * sectorSize)
    }

    private fun checkWritable() {
        bot.command(lun, ByteArray(6)) // Don't clear UNIT ATTENTION on a write path.
        val protected = try {
            val mode = bot.command(lun, byteArrayOf(0x1a, 8, 0x3f, 0, 4, 0), 4)
            verify(mode.u8(0) >= 3, "无法确认写保护状态")
            mode.u8(2) and 128 != 0
        } catch (e: SenseError) {
            if (e.key != 5) throw e
            val mode = bot.command(lun, byteArrayOf(0x5a, 8, 0x3f, 0, 0, 0, 0, 0, 8, 0), 8)
            verify(mode.u8(0) != 0 || mode.u8(1) >= 6, "无法确认写保护状态")
            mode.u8(3) and 128 != 0
        }
        verify(!protected, "介质有写保护")
    }

    private fun syncCache() {
        bot.command(lun, ByteArray(10).apply { this[0] = 0x35 })
    }

    internal fun writeBlocks(lba: Long, data: ByteArray) {
        require(data.size in sectorSize..MAX_TRANSFER && data.size % sectorSize == 0)
        val count = data.size / sectorSize
        require(lba in 0..sectors - count)
        val cdb = if (lba + count - 1 <= 0xffffffffL) {
            ByteBuffer.allocate(10).put(0x2a).put(0).putInt(lba.toInt()).put(0).putShort(count.toShort())
        } else {
            ByteBuffer.allocate(16).put(0x8a.toByte()).put(0).putLong(lba).putInt(count)
        }
        bot.command(lun, cdb.array(), data.size, data)
    }

    /** Only available for a previously inspected partition on this claimed USB transport. */
    fun importExFat(
        part: Partition, expectedBoot: ByteArray, source: TreeSource, plan: TreePlan,
        move: Boolean, progress: (Long, TreePhase) -> Unit,
    ) = bot.exclusive {
        verify(part.allowsExFatCreate && part in inspect(this).partitions, "分区已变化或不支持写入")
        val view = part.open(this)
        val identity = view.read(0)
        verify(identity.has(3, "EXFAT   ") && identity.u64(64) in listOf(0L, part.start) &&
            expectedBoot.size == sectorSize && identity.indices.all { it == 112 || identity[it] == expectedBoot[it] },
            "已更换介质或卷状态已变化")
        checkWritable()
        val sectors = identity.u64(72)
        verify(sectors in 24..part.sectors, "分区边界异常")
        val target = ExFatCreate(view.slice(0, sectors), identity, { lba, data ->
            require(lba in 0..sectors - data.size / sectorSize)
            writeBlocks(part.start + lba, data)
        }, ::syncCache)
        transferTree(plan, source, target, move, progress)
    }

    companion object {
        internal fun probe(bot: Bot, lun: Int): ScsiDisk {
            val inquiry = bot.command(lun, byteArrayOf(0x12, 0, 0, 0, 36, 0), 36)
            verify(inquiry[0].toInt() == 0, "仅支持直接访问存储设备")
            val model = String(inquiry, 8, 24, Charsets.US_ASCII).filter { it in ' '..'~' }.trim()
            try {
                bot.command(lun, ByteArray(6)) // TEST UNIT READY
            } catch (e: SenseError) {
                if (e.key != 6) throw e
                bot.command(lun, ByteArray(6)) // Clear an initial UNIT ATTENTION once.
            }
            val short = ByteBuffer.wrap(bot.command(lun, ByteArray(10).apply { this[0] = 0x25 }, 8))
            var last = short.int.toLong() and 0xffffffffL
            var block = short.int
            var physical: Int? = null
            if (last == 0xffffffffL) {
                val cdb = ByteBuffer.allocate(16).put(0x9e.toByte()).put(0x10).putLong(0).putInt(32)
                val full = ByteBuffer.wrap(bot.command(lun, cdb.array(), 32))
                last = full.long
                block = full.int
                verify(full.get(12).toInt() and 1 == 0, "不支持带保护信息的扇区")
                val shift = full.get(13).toInt() and 15
                physical = block shl shift
            }
            verify(block in 512..4096 && block.countOneBits() == 1, "不支持的逻辑扇区大小")
            verify(last >= 0 && last < Long.MAX_VALUE / block, "容量溢出")
            return ScsiDisk(bot, lun, model, last + 1, block, physical)
        }
    }
}
