package io.github.deepshawn.usb

import io.github.deepshawn.usb.block.*
import io.github.deepshawn.usb.partition.*
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32
import kotlin.random.Random

private class Sparse(val blocks: Long = 512, val bytes: Int = 512) : BlockDevice(blocks, bytes) {
    private val contents = hashMapOf<Long, ByteArray>()
    fun at(index: Long) = contents.getOrPut(index) { ByteArray(bytes) }
    override fun readExact(lba: Long, count: Int) = ByteArray(bytes * count).also { result ->
        repeat(count) { contents[lba + it]?.copyInto(result, it * bytes) }
    }

    fun record(lba: Long, index: Int, type: Int, start: Int, count: Int) {
        val sector = ByteBuffer.wrap(at(lba)).order(LITTLE_ENDIAN)
        val pos = 446 + index * 16
        sector.putShort(510, 0xaa55.toShort()).put(pos + 4, type.toByte())
            .putInt(pos + 8, start).putInt(pos + 12, count)
    }
}

private fun crc(bytes: ByteArray, count: Int) = CRC32().apply { update(bytes, 0, count) }.value.toInt()

private fun gpt(bytes: Int = 512, start: Long = 64, end: Long = 100): Sparse {
    val disk = Sparse(0x100010000, bytes)
    disk.record(0, 0, 0xee, 1, -1)
    val last = disk.blocks - 1
    val length = 16384 / bytes
    val entries = ByteBuffer.allocate(16384).order(LITTLE_ENDIAN)
    entries.putInt(0, 42).putInt(16, 7).putLong(32, start).putLong(40, end)
    "卷一".toByteArray(Charsets.UTF_16LE).copyInto(entries.array(), 56)
    for ((index, mirror, table) in listOf(Triple(1L, last, 2L), Triple(last, 1L, last - length))) {
        val head = ByteBuffer.wrap(disk.at(index)).order(LITTLE_ENDIAN)
        head.put("EFI PART".toByteArray()).putInt(0x10000).putInt(92).putLong(0)
            .putLong(index).putLong(mirror).putLong(34).putLong(last - 33)
            .putLong(2).putLong(3).putLong(table).putInt(128).putInt(128)
            .putInt(crc(entries.array(), 16384))
        head.putInt(16, crc(head.array(), 92))
        entries.array().copyInto(disk.at(table), endIndex = bytes)
    }
    return disk
}

class PartitionTest {
    @Test fun restrictedViewAndOverflow() {
        val image = Sparse()
        image.at(22)[23] = 99
        val view = image.slice(20, 4)
        assertEquals(99, view.read(2)[23].toInt())
        assertEquals(99, view.readBytes(1023, 25).last().toInt())
        for (lba in listOf(-1L, 4, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { view.read(lba) }
        }
        assertThrows(IllegalArgumentException::class.java) { view.read(3, 2) }
        assertThrows(IllegalArgumentException::class.java) { view.read(0, Int.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { image.slice(1, Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { Sparse(Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { Sparse(bytes = 513) }
    }

    @Test fun imageAlignmentTruncationAndLargeOffsets() {
        val file = File.createTempFile("usb", ".img")
        try {
            file.writeBytes(byteArrayOf(0))
            assertThrows(IllegalArgumentException::class.java) { DiskImage.open(file) }
            RandomAccessFile(file, "rw").use { raw ->
                val offset = 5L shl 30
                raw.setLength(offset + 4096)
                raw.seek(offset)
                raw.write(123)
                DiskImage.open(file, 4096).use { img ->
                    assertEquals(123, img.read(img.sectors - 1)[0].toInt())
                    raw.setLength(1)
                    assertThrows(EOFException::class.java) { img.read(0) }
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test fun directVolumeAndUnknown() {
        val disk = Sparse()
        assertEquals(Table.RAW, inspect(disk).table)
        assertNull(signature(disk))
        val boot = disk.at(0)
        boot[0] = 0xeb.toByte()
        "EXFAT   ".toByteArray().copyInto(boot, 3)
        boot[446] = 9
        boot[510] = 0x55
        boot[511] = 0xaa.toByte()
        assertEquals(Table.RAW, inspect(disk).table)
        assertEquals("exFAT", signature(disk))
    }

    @Test fun primaryAndLogicalPartitions() {
        val disk = Sparse()
        disk.record(0, 0, 0x0c, 10, 20)
        disk.record(0, 1, 0x0f, 40, 120)
        disk.record(40, 0, 7, 2, 16)
        disk.record(40, 1, 5, 30, 90)
        disk.record(70, 0, 7, 5, 8)
        assertEquals(listOf(10L, 42L, 75L), inspect(disk).partitions.map { it.start })
        disk.record(70, 1, 5, 30, 90)
        assertThrows(InvalidMedia::class.java) { inspect(disk) }
    }

    @Test fun invalidMbrRanges() {
        for ((start, size) in listOf(12 to 3, 511 to 2, 4 to -1, 0 to 4, 31 to 0)) {
            val disk = Sparse()
            disk.record(0, 0, 7, 10, 10)
            disk.record(0, 1, 7, start, size)
            assertThrows(InvalidMedia::class.java) { inspect(disk) }
        }
    }

    @Test fun gptSupports4KnAndLargeLba() {
        for (bytes in listOf(512, 4096)) {
            val disk = gpt(bytes, 0x100000010L, 0x100000020L)
            val layout = inspect(disk)
            assertEquals(Table.GPT, layout.table)
            assertEquals(17L, layout.partitions.single().sectors)
            assertEquals("卷一", layout.partitions.single().name)
        }
    }

    @Test fun rejectBothBadCopiesAndHybridTables() {
        for (at in listOf(1L, 2L, 0x10000ffffL, 0x10000ffffL - 32)) {
            val disk = gpt()
            disk.at(at)[62] = 1
            assertThrows(InvalidMedia::class.java) { inspect(disk) }
        }
        val disk = gpt()
        disk.record(0, 1, 7, 64, 16)
        assertThrows(InvalidMedia::class.java) { inspect(disk) }
    }

    @Test fun rejectOutOfRangeDespiteValidCrc() {
        for (disk in listOf(gpt(start = 2), gpt(start = -1), gpt(end = Long.MAX_VALUE), gpt(end = 63))) {
            assertThrows(InvalidMedia::class.java) { inspect(disk) }
        }
        val disk = gpt()
        val head = disk.at(1)
        val b = ByteBuffer.wrap(head).order(LITTLE_ENDIAN)
        b.putInt(16, 0).putInt(80, Int.MAX_VALUE)
        b.putInt(16, crc(head, 92))
        assertThrows(InvalidMedia::class.java) { inspect(disk) }
    }

    @Test fun seededCorruptMetadataHasBoundedFailures() {
        val random = Random(773)
        repeat(600) { i ->
            val disk = gpt()
            val data = disk.at((i % 3).toLong())
            random.nextBytes(data, 0, random.nextInt(512))
            try {
                inspect(disk).partitions.forEach { it.open(disk).read(0) }
            } catch (_: InvalidMedia) {
                // Rejection is expected. Other exceptions indicate a parser bug.
            }
        }
    }
}
