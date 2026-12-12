package io.github.deepshawn.usb

import io.github.deepshawn.usb.vfs.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.concurrent.CancellationException

class VerifiedCopyTest {
    private val bytes = ByteArray(700_001) { (it * 7).toByte() }

    @Test fun streamsUnknownLengthAndVerifiesEmptyFiles() {
        val target = ByteArrayOutputStream()
        val chunks = mutableListOf<Long>()
        val receipt = copyAndHash(bytes.inputStream(), target, null, bytes.size.toLong(), chunks::add)
        assertArrayEquals(bytes, target.toByteArray())
        assertEquals(bytes.size.toLong(), receipt.bytes)
        assertTrue(chunks.size > 2)
        receipt.verify(target.toByteArray().inputStream())
        val empty = copyAndHash(ByteArray(0).inputStream(), target, 0, 0)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", empty.sha256)
        empty.verify(ByteArray(0).inputStream())
    }

    @Test fun rejectsChangedLengthCorruptionAndZeroReads() {
        val receipt = copyAndHash(bytes.inputStream(), null, bytes.size.toLong())
        for (size in listOf(bytes.size - 1, bytes.size + 1)) {
            assertThrows(EOFException::class.java) { receipt.verify(bytes.copyOf(size).inputStream()) }
        }
        bytes[0]++
        assertThrows(IOException::class.java) { receipt.verify(bytes.inputStream()) }
        val stalled = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = 0
        }
        assertThrows(EOFException::class.java) { copyAndHash(stalled, null, null) }
    }

    @Test fun rejectsFullDiskBeforeWritingAndStopsAtLimitForUnknownLength() {
        val target = ByteArrayOutputStream()
        assertThrows(InsufficientSpace::class.java) {
            copyAndHash(bytes.inputStream(), target, bytes.size.toLong(), 300_000)
        }
        assertEquals(0, target.size())
        assertThrows(InsufficientSpace::class.java) {
            copyAndHash(bytes.inputStream(), target, null, 300_000)
        }
        assertTrue(target.size() in 1..300_000)
    }

    @Test fun cancellationAndDisconnectNeverReturnAReceipt() {
        val target = ByteArrayOutputStream()
        assertThrows(CancellationException::class.java) {
            copyAndHash(bytes.inputStream(), target, null) { if (it > 0) throw CancellationException() }
        }
        assertTrue(target.size() in 1 until bytes.size)
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw IOException("detach")
        }
        assertThrows(IOException::class.java) { copyAndHash(bytes.inputStream(), failing, null) }
    }
}
