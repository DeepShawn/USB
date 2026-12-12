package io.github.deepshawn.usb.vfs

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** A local document may have an unknown size. Always count the actual bytes. */
data class CopyReceipt(val bytes: Long, val sha256: String) {
    fun verify(input: InputStream, progress: (Long) -> Unit = {}) {
        if (copyAndHash(input, null, bytes, progress = progress) != this) {
            throw IOException("回读校验不一致")
        }
    }
}

class InsufficientSpace : IOException("目标空间不足")

/** Callers own both streams and must sync and close the output before reopening it. */
fun copyAndHash(
    input: InputStream,
    output: OutputStream?,
    expected: Long?,
    available: Long? = null,
    progress: (Long) -> Unit = {},
): CopyReceipt {
    require(expected == null || expected >= 0)
    require(available == null || available >= 0)
    if (available != null && expected != null && expected > available) throw InsufficientSpace()
    val sha = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(256 * 1024)
    var done = 0L
    progress(done)
    while (true) {
        val n = input.read(buffer)
        if (n == -1) break
        if (n !in 1..buffer.size || done > (expected ?: Long.MAX_VALUE) - n) throw EOFException()
        if (available != null && done > available - n) throw InsufficientSpace()
        output?.write(buffer, 0, n)
        sha.update(buffer, 0, n)
        done += n
        progress(done)
    }
    if (expected != null && done != expected) throw EOFException()
    output?.flush()
    return CopyReceipt(done, sha.digest().joinToString("") { "%02x".format(it) })
}
