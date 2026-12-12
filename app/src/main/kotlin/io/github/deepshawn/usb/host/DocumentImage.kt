package io.github.deepshawn.usb.host

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.deepshawn.usb.block.BlockDevice
import java.io.Closeable
import java.io.EOFException
import java.io.IOException

/** Only a seekable, regular document selected by the user. Never open a raw device path. */
internal class DocumentImage private constructor(
    private val descriptor: ParcelFileDescriptor,
    size: Long,
    sectorSize: Int,
) : BlockDevice(size / sectorSize, sectorSize), Closeable {
    @Synchronized
    override fun readExact(lba: Long, count: Int): ByteArray {
        val bytes = ByteArray(count * sectorSize)
        var offset = 0
        while (offset < bytes.size) {
            val n = Os.pread(descriptor.fileDescriptor, bytes, offset, bytes.size - offset, lba * sectorSize + offset)
            if (n <= 0) throw EOFException("镜像读取不完整")
            offset += n
        }
        return bytes
    }

    @Synchronized
    override fun close() = descriptor.close()

    companion object {
        fun open(resolver: ContentResolver, uri: Uri, sectorSize: Int): DocumentImage {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority != io.github.deepshawn.usb.provider.SharedVolumes.AUTHORITY)
            val fd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("无法打开镜像")
            try {
                val stat = Os.fstat(fd.fileDescriptor)
                require(OsConstants.S_ISREG(stat.st_mode) && stat.st_size > 0 && stat.st_size % sectorSize == 0L) {
                    "请选择可随机读取且按扇区对齐的本地镜像"
                }
                return DocumentImage(fd, stat.st_size, sectorSize)
            } catch (error: Throwable) {
                fd.close()
                throw error
            }
        }
    }
}
