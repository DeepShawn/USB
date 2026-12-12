package io.github.deepshawn.usb

import io.github.deepshawn.usb.block.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class DiskToolsTest {
    private val device = object : BlockDevice(8193, 512) {
        var reads = 0
        override fun readExact(lba: Long, count: Int): ByteArray {
            reads++
            return ByteArray(count * sectorSize) { (it / sectorSize + lba).toByte() }
        }
    }

    @Test fun backupIncludesLastSector() {
        val out = ByteArrayOutputStream()
        val progress = mutableListOf<Long>()
        val digest = DiskTools(device).backup(out) { progress += it }
        assertEquals(device.size, out.size().toLong())
        assertEquals(0L, progress.first())
        assertEquals(device.size, progress.last())
        val data = out.toByteArray()
        assertEquals(0, data.last().toInt())
        assertEquals(-1, data[data.size - 513].toInt())
        assertEquals(digest, MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) })
    }

    @Test fun cancellationStopsBeforeNextRead() {
        assertThrows(CancellationException::class.java) {
            DiskTools(device).backup(ByteArrayOutputStream()) { if (it > 0) throw CancellationException() }
        }
        assertEquals(1, device.reads)
    }

    @Test fun missingMediaCannotProduceSuccessfulBackup() {
        val failed = object : BlockDevice(4000, 512) {
            override fun readExact(lba: Long, count: Int): ByteArray {
                if (lba != 0L) throw IOException("removed")
                return ByteArray(count * 512)
            }
        }
        assertThrows(IOException::class.java) { DiskTools(failed).backup(ByteArrayOutputStream()) {} }
    }
}
