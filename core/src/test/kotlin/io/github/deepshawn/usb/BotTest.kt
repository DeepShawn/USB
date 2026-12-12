package io.github.deepshawn.usb

import io.github.deepshawn.usb.scsi.*
import io.github.deepshawn.usb.partition.Table
import io.github.deepshawn.usb.partition.inspect
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

class BotTest {
    private enum class Fault { NONE, SHORT_CBW, TIMEOUT, SHORT_DATA, BAD_TAG, SHORT_CSW, BAD_SIG, RESIDUE, PHASE, SENSE }

    private class Fake(val large: Boolean = false) : BulkPipe {
        var fault = Fault.NONE
        var resets = 0
        var closes = 0
        var failReset = false
        var max = 1
        var afterData: () -> Unit = {}
        val commands = mutableListOf<Int>()
        var lastRead = -1L
        var requested = 0
        var shortWrite = false
        var writeCalls = 0
        var lun = 0
        private var tag = 0
        private var op = 0
        private var data = ByteArray(0)
        private var sent = 0

        override fun maxLun() = max

        override fun sendCommand(wrapper: ByteArray): Int {
            val cbw = ByteBuffer.wrap(wrapper).order(LITTLE_ENDIAN)
            assertEquals(31, wrapper.size)
            assertEquals(0x43425355, cbw.int)
            assertEquals(++tag, cbw.int)
            requested = cbw.int
            val direction = cbw.get().toInt() and 255
            lun = cbw.get().toInt()
            val cdbLength = cbw.get().toInt()
            op = cbw.get().toInt() and 255
            assertEquals(if (op in listOf(0x2a, 0x8a, 0x35)) 0 else 128, direction)
            commands += op
            val cdb = ByteBuffer.wrap(wrapper)
            data = ByteArray(requested)
            val response = ByteBuffer.wrap(data)
            sent = 0
            when (op) {
                0 -> assertEquals(0, requested)
                0x12 -> "USB TEST".toByteArray().copyInto(data, 8)
                0x25 -> response.putInt(if (large) -1 else 4095).putInt(512)
                0x9e -> {
                    assertEquals(0x10, cdb[16].toInt())
                    assertEquals(32, cdb.getInt(25))
                    response.putLong(0x100001fffL).putInt(512).put(13, 3)
                }
                0x2a, 0x8a -> {
                    val short = op == 0x2a
                    assertEquals(if (short) 10 else 16, cdbLength)
                    lastRead = if (short) cdb.getInt(17).toLong() and 0xffffffffL else cdb.getLong(17)
                    assertEquals(requested, (if (short) cdb.getShort(22).toInt() else cdb.getInt(25)) * 512)
                }
                0x28, 0x88 -> {
                    assertEquals(if (op == 0x28) 10 else 16, cdbLength)
                    lastRead = if (op == 0x28) cdb.getInt(17).toLong() and 0xffffffffL else cdb.getLong(17)
                    val count = if (op == 0x28) cdb.getShort(22).toInt() else cdb.getInt(25)
                    assertEquals(count * 512, requested)
                    if (lastRead == 0L) {
                        response.order(LITTLE_ENDIAN).put(450, 7).putInt(454, 10).putInt(458, 100)
                            .putShort(510, 0xaa55.toShort())
                    }
                }
                3 -> response.put(0x70).put(2, 2).put(7, 10).put(12, 0x3a)
                else -> fail("unexpected opcode $op")
            }
            return if (fault == Fault.SHORT_CBW) 30 else 31
        }

        override fun send(bytes: ByteArray, offset: Int, length: Int): Int {
            assertTrue(op == 0x2a || op == 0x8a)
            assertEquals(offset, sent)
            assertTrue(length in 1..16384)
            assertEquals(42.toByte(), bytes[offset])
            writeCalls++
            sent += length
            return if (shortWrite) length - 1 else length
        }

        override fun receive(bytes: ByteArray, offset: Int, length: Int): Int {
            if (fault == Fault.TIMEOUT) return -1
            if (sent < data.size && length != 13) {
                assertTrue(length <= 16384)
                val n = when (fault) {
                    Fault.SHORT_DATA -> length - 1
                    Fault.SENSE -> if (op == 3) length else 0
                    else -> length
                }
                data.copyInto(bytes, offset, sent, sent + n)
                sent += n
                afterData()
                return n
            }
            assertEquals(13, length)
            val failed = fault == Fault.SENSE && op != 3
            ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
                .putInt(if (fault == Fault.BAD_SIG) 0 else 0x53425355)
                .putInt(if (fault == Fault.BAD_TAG) tag - 1 else tag)
                .putInt(if (fault == Fault.RESIDUE) 1 else requested - sent)
                .put(when { failed -> 1; fault == Fault.PHASE -> 2; else -> 0 }.toByte())
            return if (fault == Fault.SHORT_CSW) 12 else 13
        }

        override fun resetRecovery() {
            resets++
            if (failReset) throw IOException("reset failed")
        }

        override fun close() { closes++ }
    }

    @Test fun writesRequireExclusivityAndNeverRetry() {
        val pipe = Fake(large = true)
        Bot(pipe).use { bot ->
            val disk = bot.open(0)
            val data = ByteArray(32768) { 42 }
            assertThrows(TransportError::class.java) { disk.writeBlocks(0, data) }
            bot.exclusive {
                assertThrows(IllegalArgumentException::class.java) { disk.writeBlocks(disk.sectors - 1, data) }
                assertThrows(IllegalArgumentException::class.java) { disk.writeBlocks(0, ByteArray(1)) }
                for (lba in listOf(256L, 0xffffffffL, 0x100000000L)) {
                    disk.writeBlocks(lba, data)
                    assertEquals(lba, pipe.lastRead)
                }
                assertEquals(listOf(0x2a, 0x8a, 0x8a), pipe.commands.takeLast(3))
                assertEquals(6, pipe.writeCalls)
                pipe.shortWrite = true
                assertThrows(TransportError::class.java) { disk.writeBlocks(128, data) }
                assertEquals(7, pipe.writeCalls)
                assertEquals(1, pipe.resets)
            }
            assertThrows(TransportError::class.java) { disk.writeBlocks(0, data) }
        }
    }

    @Test fun probeToMbrAndBoundedReads() {
        val fake = Fake()
        val bot = Bot(fake)
        val disk = bot.open(1)
        assertEquals("USB TEST", disk.model)
        assertEquals(4096L, disk.sectors)
        val layout = inspect(disk)
        assertEquals(Table.MBR, layout.table)
        assertEquals(32768, layout.partitions.single().open(disk).read(0, 64).size)
        assertEquals(10L, fake.lastRead)
        assertEquals(1, fake.lun)
        assertThrows(IllegalArgumentException::class.java) { bot.open(2) }
        bot.close()
        bot.close()
        assertEquals(1, fake.closes)
        assertThrows(TransportError::class.java) { disk.read(0) }
    }

    @Test fun capacity16And512e() {
        val fake = Fake(true)
        Bot(fake).use {
            val disk = it.open(0)
            assertEquals(4096, disk.physicalSectorSize)
            assertEquals(0x100002000L, disk.sectors)
            disk.read(0x100000000, 2)
            assertEquals(0x100000000, fake.lastRead)
            assertEquals(listOf(0x12, 0, 0x25, 0x9e, 0x88), fake.commands)
        }
    }

    @Test fun unsuccessfulTransfersNeverReturnData() {
        for (fault in Fault.entries - Fault.NONE - Fault.SENSE) {
            val fake = Fake()
            Bot(fake).use {
                val disk = it.open(0)
                fake.fault = fault
                assertThrows(fault.name, TransportError::class.java) { disk.read(1) }
                assertEquals(1, fake.resets)
                fake.fault = Fault.NONE
                assertEquals(512, disk.read(1).size)
            }
        }
    }

    @Test fun failedRecoveryInvalidatesInterface() {
        val fake = Fake()
        Bot(fake).use {
            val disk = it.open(0)
            fake.failReset = true
            fake.fault = Fault.TIMEOUT
            assertThrows(TransportError::class.java) { disk.read(2) }
            fake.fault = Fault.NONE
            assertThrows(TransportError::class.java) { disk.read(2) }
        }
    }

    @Test fun senseIsReportedWithoutReset() {
        val fake = Fake()
        Bot(fake).use {
            val disk = it.open(0)
            fake.fault = Fault.SENSE
            val error = assertThrows(SenseError::class.java) { disk.read(1) }
            assertEquals(0x3a, error.asc)
            assertEquals(0, fake.resets)
            assertEquals(3, fake.commands.last())
        }
    }

    @Test fun unplugCancelsEvenWhenDataWasReceived() {
        val fake = Fake()
        var cancelled = false
        Bot(fake) { if (cancelled) throw CancellationException() }.use {
            val disk = it.open(1)
            fake.afterData = { cancelled = true }
            assertThrows(CancellationException::class.java) { disk.read(1) }
            assertEquals(0, fake.resets)
        }
        assertEquals(1, fake.closes)
    }

    @Test fun simultaneousLunsShareOneCommandStream() {
        val fake = Fake()
        val pool = Executors.newFixedThreadPool(4)
        try {
            Bot(fake).use { bot ->
                val disks = listOf(bot.open(0), bot.open(1))
                val reads = List(80) { n -> pool.submit<Int> { disks[n % 2].read(n.toLong()).size } }
                reads.forEach { assertEquals(512, it.get()) }
                assertEquals(86, fake.commands.size)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
