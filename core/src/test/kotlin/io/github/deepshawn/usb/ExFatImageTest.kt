package io.github.deepshawn.usb

import io.github.deepshawn.usb.block.InvalidMedia
import io.github.deepshawn.usb.partition.inspect
import io.github.deepshawn.usb.scsi.*
import io.github.deepshawn.usb.vfs.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.util.concurrent.CancellationException

/** Temporary file only. The fake USB device wraps the image in a synthetic MBR and guards both ends. */
class ExFatImageTest {
    private class Media(val image: File) : BulkPipe {
        val file = RandomAccessFile(image, "rw")
        val blocks = (file.length() / 512).toInt()
        var protected = false
        var writes = 0
        var flushes = 0
        var failFlush = 0
        var failWrite = 0
        var corrupt = false
        private var id = 0
        private var response = ByteArray(0)
        private var at = 0
        private var writing = false

        override fun maxLun() = 0
        override fun close() = file.close()
        override fun resetRecovery() = Unit

        override fun sendCommand(wrapper: ByteArray): Int {
            val cbw = ByteBuffer.wrap(wrapper).order(LITTLE_ENDIAN)
            id = cbw.getInt(4)
            val cdb = ByteBuffer.wrap(wrapper)
            val op = cdb.get(15).toInt()
            writing = op == 0x2a
            assertEquals(if (writing || op == 0x35) 0 else 128, cbw.get(12).toInt() and 255)
            at = 0
            response = ByteArray(cbw.getInt(8))
            val out = ByteBuffer.wrap(response)
            when (op) {
                0, 0x12 -> Unit
                0x25 -> out.putInt(blocks + 4095).putInt(512)
                0x1a -> out.put(0, 3).put(2, if (protected) 0x80.toByte() else 0)
                0x35 -> {
                    if (++flushes == failFlush) throw IOException("injected flush failure")
                    file.fd.sync()
                }
                0x28, 0x2a -> {
                    val lba = cdb.getInt(17)
                    if (lba < 2048) {
                        assertFalse(writing)
                        if (lba == 0) out.order(LITTLE_ENDIAN).put(450, 7).putInt(454, 2048)
                            .putInt(458, blocks).putShort(510, 0xaa55.toShort())
                    } else {
                        assertTrue(lba - 2048 + response.size / 512 <= blocks)
                        file.seek((lba - 2048L) * 512)
                        if (!writing) file.readFully(response)
                        else if (++writes == failWrite) throw IOException("injected detach")
                    }
                }
                else -> fail("unexpected opcode $op")
            }
            return 31
        }

        override fun receive(bytes: ByteArray, offset: Int, length: Int): Int {
            if (at == response.size) {
                assertEquals(13, length)
                ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).putInt(0x53425355).putInt(id)
            } else {
                response.copyInto(bytes, offset, at, at + length)
                at += length
            }
            return length
        }

        override fun send(bytes: ByteArray, offset: Int, length: Int): Int {
            assertTrue(writing)
            if (corrupt && writes == 1 && offset == 0) bytes[0] = (bytes[0].toInt() xor 1).toByte()
            file.write(bytes, offset, length)
            at += length
            return length
        }
    }

    private class Phone : TreeSource {
        val content = ByteArray(1048803) { (it % 251).toByte() }
        val plan = TreePlan(listOf(TreeItem("/相册", true, 0), TreeItem("/相册/空目录", true, 0),
            TreeItem("/相册/照片", true, 0), TreeItem("/相册/照片/空.txt", false, 0),
            TreeItem("/相册/照片/旅行 2026-12-12 示例长文件名.bin", false, content.size.toLong())))
        val removed = mutableListOf<TreeItem>()
        override fun snapshot(check: () -> Unit) = plan
        override fun open(item: TreeItem) = (if (item.bytes == 0L) byteArrayOf() else content).inputStream()
        override fun remove(item: TreeItem) { removed += item }
    }

    private fun command(vararg args: String) {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.waitFor())
    }

    private fun fixture(block: (Media, ScsiDisk, Phone) -> Unit) {
        val dir = Files.createTempDirectory("usb-exfat-").toFile()
        try {
            val image = File(dir, "device.img")
            assertTrue(image.createNewFile())
            RandomAccessFile(image, "rw").use { it.setLength(96L shl 20) }
            command("mkfs.exfat", "-c", "4096", image.path)
            command("python3", "-c", """
                from FATtools import Volume
                import sys
                v = Volume.vopen(sys.argv[1], 'r+b')
                f = v.create('existing.txt')
                f.write(bytearray(b'keep me'))
                f.close()
                Volume.vclose(v)
            """.trimIndent(), image.path)
            val media = Media(image)
            Bot(media).use { block(media, it.open(0), Phone()) }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun runTree(disk: ScsiDisk, source: Phone, check: (Long, TreePhase) -> Unit = { _, _ -> }) {
        val part = inspect(disk).partitions.single()
        disk.importExFat(part, part.open(disk).read(0), source, source.plan, true, check)
    }

    @Test fun newTreeIsIndependentlyReadableAndNeverReplaced() = fixture { media, disk, source ->
        runTree(disk, source)
        assertEquals(source.plan.items.reversed(), source.removed)
        assertTrue(media.flushes >= 6)
        command("fsck.exfat", "-n", media.image.path)
        command("python3", "-c", """
            from FATtools import Volume
            import sys
            v = Volume.vopen(sys.argv[1], 'rb')
            assert v.open('existing.txt').read(7) == b'keep me'
            root = v.opendir('相册')
            assert not root.opendir('空目录').listdir()
            d = root.opendir('照片')
            assert '空.txt' in d.listdir()
            assert d.open('旅行 2026-12-12 示例长文件名.bin').read(1048803) == bytes(i%251 for i in range(1048803))
            Volume.vclose(v)
        """.trimIndent(), media.image.path)
        val writes = media.writes
        assertThrows(InvalidMedia::class.java) { runTree(disk, Phone()) }
        assertEquals(writes, media.writes)
    }

    @Test fun largeDirectoryAndFollowUpSingleFileCopy() = fixture { media, disk, phone ->
        val part = inspect(disk).partitions.single()
        val boot = disk.read(part.start)
        fun copy(items: List<TreeItem>) {
            val plan = TreePlan(items)
            val source = object : TreeSource by phone { override fun snapshot(check: () -> Unit) = plan }
            disk.importExFat(part, boot, source, plan, false) { _, _ -> }
        }
        copy(listOf(TreeItem("/New", true, 0)) + (0..60).map { TreeItem("/New/$it.txt", false, 0) })
        copy(listOf(TreeItem("/中文.bin", false, phone.content.size.toLong())))
        val volume = FatVolume.open(part.open(disk))
        assertEquals(61, volume.list(VolumePath.parse("/New")).size)
        assertTrue(phone.removed.isEmpty())
        command("fsck.exfat", "-n", media.image.path)
    }

    @Test fun rejectsInconsistentBitmapAndReplacedMedia() = fixture { media, disk, phone ->
        val part = inspect(disk).partitions.single()
        val boot = disk.read(part.start)
        val replaced = boot.copyOf().apply { this[100] = (this[100].toInt() xor 1).toByte() }
        assertThrows(InvalidMedia::class.java) {
            disk.importExFat(part, replaced, phone, phone.plan, true) { _, _ -> }
        }
        val heap = ByteBuffer.wrap(boot).order(LITTLE_ENDIAN).getInt(88)
        // In this mkfs.exfat fixture the bitmap starts at cluster 2. Hide an allocation.
        media.file.seek(heap * 512L)
        val old = media.file.readUnsignedByte()
        assertTrue(old and 1 != 0)
        media.file.seek(heap * 512L)
        media.file.write(old and 254)
        assertThrows(InvalidMedia::class.java) { runTree(disk, phone) }
        assertEquals(0, media.writes)
        assertTrue(phone.removed.isEmpty())
    }

    @Test fun refusesWriteProtectionAndUnsupportedSyncBeforeFirstWrite() = fixture { media, disk, phone ->
        media.protected = true
        assertThrows(InvalidMedia::class.java) { runTree(disk, phone) }
        media.protected = false
        media.failFlush = 1
        assertThrows(IOException::class.java) { runTree(disk, phone) }
        assertEquals(0, media.writes)
        assertTrue(phone.removed.isEmpty())
    }

    @Test fun interruptedDataPhaseDoesNotPublishOrDelete() = fixture { media, disk, phone ->
        media.failWrite = 2
        assertThrows(IOException::class.java) { runTree(disk, phone) }
        assertTrue(phone.removed.isEmpty())
        command("fsck.exfat", "-n", media.image.path)
        val volume = FatVolume.open(inspect(disk).partitions.single().open(disk))
        assertEquals(listOf("existing.txt"), volume.list(VolumePath.ROOT).map { it.name })
    }

    @Test fun failedCommitLeavesDirtyFlagAndSource() = fixture { media, disk, phone ->
        media.failFlush = 4
        assertThrows(InvalidMedia::class.java) { runTree(disk, phone) }
        assertTrue(phone.removed.isEmpty())
        assertEquals(2.toByte(), disk.read(2048)[106])
        val writes = media.writes
        assertThrows(InvalidMedia::class.java) { runTree(disk, phone) }
        assertEquals(writes, media.writes)
    }

    @Test fun readBackMismatchRetainsEveryOriginal() = fixture { media, disk, phone ->
        media.corrupt = true
        assertThrows(InvalidMedia::class.java) { runTree(disk, phone) }
        assertTrue(phone.removed.isEmpty())
    }

    @Test fun cancellationAndSpaceCheck() = fixture { media, disk, phone ->
        val part = inspect(disk).partitions.single()
        val tooLarge = TreePlan(listOf(TreeItem("/big", false, 96L shl 20)))
        val fake = object : TreeSource by phone { override fun snapshot(check: () -> Unit) = tooLarge }
        assertThrows(InvalidMedia::class.java) {
            disk.importExFat(part, disk.read(part.start), fake, tooLarge, true) { _, _ -> }
        }
        assertEquals(0, media.writes)
        assertThrows(CancellationException::class.java) {
            runTree(disk, phone) { n, _ -> if (n > 0) throw CancellationException() }
        }
        assertTrue(phone.removed.isEmpty())
        command("fsck.exfat", "-n", media.image.path)
    }
}
