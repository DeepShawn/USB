package io.github.deepshawn.usb.block

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Read-only, sector aligned, exact transfers. The owner closes the backing session. */
abstract class BlockDevice(val sectors: Long, val sectorSize: Int) {
    init {
        require(sectorSize in 512..4096 && sectorSize.countOneBits() == 1)
        require(sectors in 1..Long.MAX_VALUE / sectorSize)
    }

    val size: Long get() = sectors * sectorSize

    fun read(lba: Long, count: Int = 1): ByteArray {
        require(count in 1..MAX_TRANSFER / sectorSize)
        require(lba >= 0 && lba <= sectors - count) { "读取超出设备范围" }
        return readExact(lba, count).also {
            if (it.size != count * sectorSize) throw EOFException("块读取不完整")
        }
    }

    protected abstract fun readExact(lba: Long, count: Int): ByteArray

    /** A view cannot address a neighbouring partition, even on overflow. */
    fun slice(start: Long, length: Long): BlockDevice {
        require(length in 1..sectors && start in 0..sectors - length)
        return object : BlockDevice(length, sectorSize) {
            override fun readExact(lba: Long, count: Int) = this@BlockDevice.read(start + lba, count)
        }
    }

    companion object {
        const val MAX_TRANSFER = 1024 * 1024
    }
}

class DiskImage private constructor(
    private val file: RandomAccessFile,
    length: Long,
    sectorSize: Int,
) : BlockDevice(length / sectorSize, sectorSize), Closeable {
    @Synchronized
    override fun readExact(lba: Long, count: Int): ByteArray {
        file.seek(lba * sectorSize)
        return ByteArray(count * sectorSize).also { file.readFully(it) }
    }

    @Synchronized
    override fun close() = file.close()

    companion object {
        fun open(path: File, sectorSize: Int = 512): DiskImage {
            require(path.isFile) { "仅支持普通镜像文件" }
            val file = RandomAccessFile(path, "r")
            try {
                val size = file.length()
                require(sectorSize > 0 && size > 0 && size % sectorSize == 0L) { "镜像未按扇区对齐" }
                return DiskImage(file, size, sectorSize)
            } catch (failure: Throwable) {
                file.close()
                throw failure
            }
        }
    }
}

/** Arbitrary byte ranges for volume metadata, still bounded by the current view. */
fun BlockDevice.readBytes(offset: Long, length: Int): ByteArray {
    require(length in 0..BlockDevice.MAX_TRANSFER && offset in 0..size - length)
    if (length == 0) return ByteArray(0)
    val first = offset / sectorSize
    val skip = (offset % sectorSize).toInt()
    val blocks = (skip + length + sectorSize - 1) / sectorSize
    if (blocks > BlockDevice.MAX_TRANSFER / sectorSize) {
        val head = sectorSize - skip
        return readBytes(offset, head) + readBytes(offset + head, length - head)
    }
    val data = read(first, blocks)
    return if (data.size == length) data else data.copyOfRange(skip, skip + length)
}

class InvalidMedia(reason: String) : IOException(reason)

internal fun verify(valid: Boolean, reason: String) {
    if (!valid) throw InvalidMedia(reason)
}

internal fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff
internal fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
internal fun ByteArray.u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
internal fun ByteArray.u64(at: Int): Long {
    val high = u32(at + 4)
    verify(high < 0x80000000, "64 位数值超出范围")
    return u32(at) or (high shl 32)
}
internal fun ByteArray.has(at: Int, value: String) =
    at >= 0 && at <= size - value.length && value.indices.all { u8(at + it) == value[it].code }
