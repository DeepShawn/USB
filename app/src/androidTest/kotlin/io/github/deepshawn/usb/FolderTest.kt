package io.github.deepshawn.usb

import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.platform.app.InstrumentationRegistry
import io.github.deepshawn.usb.host.*
import io.github.deepshawn.usb.provider.SharedVolumes
import org.junit.Assert.*
import org.junit.Test

/** No disk access or storage permission is needed for these checks. */
class FolderTest {
    private val root = DocumentItem(Uri.parse("content://fixture/root"), "root", true, null, 0L,
        Document.FLAG_DIR_SUPPORTS_CREATE or Document.FLAG_SUPPORTS_DELETE)
    private val item = DocumentItem(Uri.parse("content://fixture/old"), "old", false, 9L, 20L,
        Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME)
    private val renamed = item.copy(uri = Uri.parse("content://fixture/new"), name = "new")
    private fun listing(vararg items: DocumentItem) = Listing("test", root, items.toList())

    @Test fun directoryNeverAdvertisesRecursiveDeletion() {
        assertTrue(root.canCreate)
        assertFalse(root.canDelete)
        assertTrue(item.canDelete && item.canRename)
        assertFalse(item.copy(flags = 0).canDelete)
        assertFalse(item.copy(flags = 0).canRename)
    }

    @Test fun refusesCollisionsAndUnsafeNames() {
        val entries = listing(item.copy(name = "café.txt"))
        for (name in listOf("CAFÉ.txt", "cafe\u0301.txt", "../x", "", "x ", ".", "中".repeat(86))) {
            assertNotNull(name, entries.nameProblem(name))
        }
        assertNull(entries.nameProblem("你好 USB.txt"))
    }

    @Test fun missingOldPathIsOnlyRecoverableForAnUnambiguousRename() {
        assertEquals(renamed.uri, listing(renamed).renamed(item, "new", null))
        assertEquals(renamed.uri, listing(renamed).renamed(item, "new", renamed.uri))
        for (bad in listOf(listing(), listing(item, renamed), listing(renamed, renamed),
            listing(renamed.copy(directory = true)), listing(renamed.copy(modified = 15)),
            listing(renamed.copy(bytes = 0)))) {
            assertThrows(FolderError::class.java) { bad.renamed(item, "new", null) }
        }
        assertThrows(FolderError::class.java) { listing(renamed).renamed(item, "new", item.uri) }
    }

    @Test fun rejectsUngrantableTargetsBeforeAnyMutation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (authority in listOf(SharedVolumes.AUTHORITY, "com.android.externalstorage.documents", "fixture")) {
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "no-grant:fixture")
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            assertThrows(FolderError::class.java) { SystemFolder(context, tree, root).list() }
        }
    }
}
