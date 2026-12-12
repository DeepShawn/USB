package io.github.deepshawn.usb.vfs

import io.github.deepshawn.usb.block.BlockDevice
import io.github.deepshawn.usb.block.InvalidMedia
import io.github.deepshawn.usb.block.verify
import java.io.EOFException
import java.io.OutputStream
import java.security.MessageDigest

/** Always absolute, canonical and rooted in a single volume. */
class VolumePath private constructor(val value: String) {
    val isRoot get() = value == "/"
    val name get() = value.substringAfterLast('/')
    val parent get() = parse(value.substringBeforeLast('/').ifEmpty { "/" })

    fun child(name: String): VolumePath {
        verify(name.isNotEmpty() && name.length <= 255 && name != "." && name != ".." &&
            name.last() !in " ." && name.none {
                it in "/\\:*?\"<>|" || it.isISOControl() || it.category == CharCategory.FORMAT
            }, "文件名包含不安全字符")
        val path = (if (isRoot) "/" else "$value/") + name
        verify(path.length <= 2048 && path.count { it == '/' } <= 64, "目录层级或路径过长")
        return VolumePath(path)
    }

    companion object {
        val ROOT = VolumePath("/")
        fun parse(value: String): VolumePath {
            if (value == "/") return ROOT
            verify(value.startsWith("/") && value.length <= 2048, "无效的卷内路径")
            return value.substring(1).split('/').fold(ROOT) { parent, name -> parent.child(name) }
        }
    }
}

data class Entry(val path: VolumePath, val directory: Boolean, val size: Long) {
    val name get() = path.name
}

interface ReadVolume {
    val format: String
    fun list(path: VolumePath): List<Entry>
    fun read(entry: Entry, offset: Long, length: Int): ByteArray
}

fun ReadVolume.stat(path: VolumePath): Entry {
    if (path.isRoot) return Entry(path, true, 0)
    return list(path.parent).singleOrNull { it.name == path.name }
        ?: throw InvalidMedia("找不到唯一文件")
}

/** Neither operation owns the output stream. Never report a digest for partial output. */
fun ReadVolume.transfer(
    entry: Entry,
    output: OutputStream? = null,
    progress: (Long) -> Unit = {},
): String {
    require(!entry.directory && entry.size >= 0)
    val sha = MessageDigest.getInstance("SHA-256")
    var offset = 0L
    progress(0)
    while (offset < entry.size) {
        val length = minOf(entry.size - offset, BlockDevice.MAX_TRANSFER.toLong()).toInt()
        val data = read(entry, offset, length)
        if (data.size != length) throw EOFException("文件读取不完整")
        output?.write(data)
        sha.update(data)
        offset += length
        progress(offset)
    }
    output?.flush()
    return sha.digest().joinToString("") { "%02x".format(it) }
}

fun openVolume(view: BlockDevice, signature: String?): ReadVolume? = when (signature) {
    "FAT32", "exFAT" -> FatVolume.open(view)
    "NTFS" -> NtfsVolume(view)
    "Ext" -> ExtVolume(view)
    else -> null
}
