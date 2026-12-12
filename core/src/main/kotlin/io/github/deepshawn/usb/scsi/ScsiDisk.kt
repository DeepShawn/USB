package io.github.deepshawn.usb.scsi

import io.github.deepshawn.usb.block.BlockDevice
import io.github.deepshawn.usb.block.verify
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
