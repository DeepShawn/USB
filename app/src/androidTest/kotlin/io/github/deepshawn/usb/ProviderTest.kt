package io.github.deepshawn.usb

import android.provider.DocumentsContract
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import io.github.deepshawn.usb.provider.SharedVolumes
import io.github.deepshawn.usb.vfs.Entry
import io.github.deepshawn.usb.vfs.ReadVolume
import io.github.deepshawn.usb.vfs.VolumePath
import org.junit.Assert.*
import org.junit.Test

class ProviderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val fixture = object : ReadVolume {
        override val format = "fixture"
        override fun list(path: VolumePath) = listOf(Entry(path.child("资料.bin"), false, 5L shl 30))
        override fun read(entry: Entry, offset: Long, length: Int) = ByteArray(length) { (offset + it).toByte() }
    }

    @Test fun scopeSeekAndRevocation() {
        val token = SharedVolumes.publish(context, "test", fixture)
        fun uri(path: String) = DocumentsContract.buildDocumentUri(SharedVolumes.AUTHORITY, "$token:$path")
        val file = uri("/资料.bin")
        try {
            val listing = DocumentsContract.buildChildDocumentsUri(SharedVolumes.AUTHORITY, "$token:/")
            requireNotNull(resolver.query(listing, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null)).use {
                assertTrue(it.moveToFirst())
                assertEquals("资料.bin", it.getString(0))
            }
            fun denied(path: android.net.Uri, mode: String) = runCatching {
                resolver.openFileDescriptor(path, mode)?.use { true } ?: false
            }.getOrDefault(false).not()
            assertTrue(denied(file, "rw"))
            assertTrue(denied(uri("/../资料.bin"), "r"))
            requireNotNull(resolver.openFileDescriptor(file, "r")).use {
                val data = ByteArray(4)
                assertEquals(4, Os.pread(it.fileDescriptor, data, 0, 4, (4L shl 30) + 7))
                assertArrayEquals(byteArrayOf(7, 8, 9, 10), data)
                SharedVolumes.revoke(context, token)
                assertTrue(runCatching { Os.pread(it.fileDescriptor, data, 0, 4, 0) }.isFailure)
            }
            assertTrue(denied(file, "r"))
        } finally {
            SharedVolumes.revoke(context, token)
        }
    }
}
