package io.github.deepshawn.usb.block

import java.io.OutputStream
import java.security.MessageDigest

/** One-way image export and a bounded, sequential read benchmark. */
class DiskTools(private val disk: BlockDevice) {
    val size get() = disk.size
    val sampleSize get() = minOf(size, 16L * 1024 * 1024)

    private fun scan(bytes: Long, progress: (Long) -> Unit, consume: (ByteArray) -> Unit) {
        var done = 0L
        progress(done)
        while (done < bytes) {
            val count = minOf(bytes - done, BlockDevice.MAX_TRANSFER.toLong()).toInt() / disk.sectorSize
            val data = disk.read(done / disk.sectorSize, count)
            consume(data)
            done += data.size
            progress(done)
        }
    }

    fun backup(out: OutputStream, progress: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        scan(size, progress) {
            out.write(it)
            digest.update(it)
        }
        out.flush()
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun benchmark(progress: (Long) -> Unit): Double {
        val start = System.nanoTime()
        scan(sampleSize, progress) {}
        val elapsed = (System.nanoTime() - start).coerceAtLeast(1)
        return sampleSize / 1048576.0 * 1e9 / elapsed
    }
}
