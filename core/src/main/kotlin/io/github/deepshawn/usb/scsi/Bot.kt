package io.github.deepshawn.usb.scsi

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

/** One claimed Mass Storage / SCSI transparent / Bulk-Only interface. */
interface BulkPipe : Closeable {
    fun maxLun(): Int
    fun sendCommand(wrapper: ByteArray): Int
    fun send(bytes: ByteArray, offset: Int, length: Int): Int
    fun receive(bytes: ByteArray, offset: Int, length: Int): Int
    fun resetRecovery()
}

class TransportError(message: String) : IOException(message)
class SenseError(val key: Int, val asc: Int, val ascq: Int) : IOException(
    when {
        asc == 0x3a -> "没有存储介质"
        key == 2 -> "介质尚未就绪"
        key == 3 -> "介质读写错误"
        key == 7 -> "介质有写保护"
        key == 6 -> "介质已更换，请重新识别"
        else -> "SCSI 命令失败"
    } + " (sense %02x/%02x/%02x)".format(key, asc, ascq),
)

private fun expect(condition: Boolean, message: String) {
    if (!condition) throw TransportError(message)
}

private data class Result(val success: Boolean, val data: ByteArray)

/** All LUNs on one interface share the same endpoints and tag sequence. */
class Bot(private val pipe: BulkPipe, private val checkActive: () -> Unit = {}) : Closeable {
    private var tag = 0
    private var closed = false
    private var usable = true
    private var owner: Thread? = null

    // Reject other clients instead of holding the BOT monitor across native reads.
    internal fun <T> exclusive(block: () -> T): T {
        synchronized(this) {
            active()
            expect(owner == null, "设备正在写入")
            owner = Thread.currentThread()
        }
        try {
            return block()
        } finally {
            synchronized(this) { owner = null }
        }
    }

    val maxLun by lazy {
        active()
        pipe.maxLun().also { expect(it in 0..15, "无效的最大 LUN") }
    }

    private fun active() {
        checkActive()
        expect(owner == null || owner === Thread.currentThread(), "设备正在独占写入")
        if (closed || !usable) throw TransportError("设备会话已结束")
    }

    @Synchronized
    fun open(lun: Int): ScsiDisk {
        active()
        require(lun in 0..maxLun)
        return ScsiDisk.probe(this, lun)
    }

    @Synchronized
    internal fun command(lun: Int, cdb: ByteArray, size: Int = 0, output: ByteArray? = null): ByteArray {
        if (output != null || cdb[0].toInt() == 0x35) {
            expect(owner === Thread.currentThread(), "写入需要独占会话")
            require(output == null || output.size == size)
        }
        active()
        try {
            val result = transfer(lun, cdb, size, output)
            if (result.success) {
                expect(result.data.size == size, "数据阶段短传输")
                return result.data
            }
            val sense = transfer(lun, byteArrayOf(3, 0, 0, 0, 18, 0), 18)
            val bytes = sense.data
            expect(sense.success && bytes.size >= 4, "无法读取 SCSI sense")
            fun byte(i: Int) = bytes[i].toInt() and 0xff
            throw when (byte(0) and 0x7f) {
                0x70, 0x71 -> {
                    expect(bytes.size >= 14 && byte(7) >= 6, "无效的固定格式 sense")
                    SenseError(byte(2) and 15, byte(12), byte(13))
                }
                0x72, 0x73 -> SenseError(byte(1) and 15, byte(2), byte(3))
                else -> TransportError("未知的 SCSI sense 格式")
            }
        } catch (failure: SenseError) {
            throw failure // The command failed, but the transport is still in sync.
        } catch (failure: IOException) {
            checkActive()
            try {
                pipe.resetRecovery()
            } catch (reset: IOException) {
                usable = false
                failure.addSuppressed(reset)
            }
            throw failure // Never replay a partial command.
        }
    }

    private fun transfer(lun: Int, cdb: ByteArray, size: Int, output: ByteArray? = null): Result {
        active()
        val id = ++tag
        val cbw = ByteBuffer.allocate(31).order(LITTLE_ENDIAN)
            .putInt(0x43425355).putInt(id).putInt(size).put(if (output != null || cdb[0].toInt() == 0x35) 0 else 0x80.toByte())
            .put(lun.toByte()).put(cdb.size.toByte()).put(cdb).array()
        expect(pipe.sendCommand(cbw) == 31, "CBW 超时或短传输")

        val data = output ?: ByteArray(size)
        var offset = 0
        while (offset < size) {
            active()
            // Android 8 limits bulkTransfer to 16 KiB.
            val request = minOf(size - offset, 16384)
            val actual = if (output == null) pipe.receive(data, offset, request)
                else pipe.send(data, offset, request)
            if (output != null) expect(actual == request, "USB 写入超时、短传输或断开")
            expect(actual in 0..request, "数据读取超时、STALL 或断开")
            offset += actual
            if (actual < request) break
        }
        active()
        val csw = ByteBuffer.allocate(13).order(LITTLE_ENDIAN)
        expect(pipe.receive(csw.array(), 0, 13) == 13, "CSW 超时或短传输")
        active()
        expect(csw.int == 0x53425355 && csw.int == id, "CSW 签名或标签不匹配")
        val residue = csw.int.toLong() and 0xffffffffL
        val status = csw.get().toInt()
        expect(status in 0..1, "BOT 阶段错误")
        expect(residue in (size - offset).toLong()..size.toLong(), "无效的 CSW 剩余长度")
        expect(status != 0 || residue == (size - offset).toLong(), "CSW 长度不一致")
        return Result(status == 0, if (offset == size) data else data.copyOf(offset))
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            pipe.close()
        }
    }
}
