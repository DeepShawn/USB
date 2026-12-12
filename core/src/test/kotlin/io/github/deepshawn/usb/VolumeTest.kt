package io.github.deepshawn.usb

import io.github.deepshawn.usb.block.BlockDevice
import io.github.deepshawn.usb.block.InvalidMedia
import io.github.deepshawn.usb.vfs.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.util.concurrent.CancellationException

class VolumeTest {
    @Test fun rejectAmbiguousOrEscapingPaths() {
        for (bad in listOf("../", "/..", "/a/../b", "//a", "/.", "/x/.", "/x ", "/a:b", "/a\u0000b",
            "/x\\y", "/a/", "/\u202ex", "/x\n", "/" + "x".repeat(256), "/x".repeat(65))) {
            assertThrows(bad, InvalidMedia::class.java) { VolumePath.parse(bad) }
        }
        val path = VolumePath.parse("/资料/文件.txt")
        assertEquals("/资料", path.parent.value)
        assertTrue(path.parent.parent.isRoot)
        assertEquals("文件.txt", path.name)
    }

    @Test fun failClosedOnBadBootSectors() {
        val boot = ByteArray(512)
        val device = object : BlockDevice(100000, 512) {
            override fun readExact(lba: Long, count: Int) = boot.copyOf(count * 512)
        }
        boot[510] = 0x55
        boot[511] = 0xaa.toByte()
        "FAT32   ".toByteArray().copyInto(boot, 82)
        assertThrows(InvalidMedia::class.java) { FatVolume.open(device) }
        "EXFAT   ".toByteArray().copyInto(boot, 3)
        boot[108] = 41
        assertThrows(InvalidMedia::class.java) { FatVolume.open(device) }
    }

    @Test fun streamsOrRejectsShortFiles() {
        var short = false
        val volume = object : ReadVolume {
            override val format = "test"
            override fun list(path: VolumePath) = emptyList<Entry>()
            override fun read(entry: Entry, offset: Long, length: Int) = ByteArray(if (short) length - 1 else length)
        }
        val file = Entry(VolumePath.parse("/x"), false, 3)
        val output = ByteArrayOutputStream()
        assertEquals("709e80c88487a2411e1ee4dfb9f22a861492d20c4765150c0c794abd70f8147c",
            volume.transfer(file, output))
        assertEquals(3, output.size())
        assertThrows(CancellationException::class.java) {
            volume.transfer(file.copy(size = 5L shl 30)) {
                if (it == BlockDevice.MAX_TRANSFER.toLong()) throw CancellationException()
            }
        }
        short = true
        assertThrows(EOFException::class.java) { volume.transfer(file) }
    }
}
