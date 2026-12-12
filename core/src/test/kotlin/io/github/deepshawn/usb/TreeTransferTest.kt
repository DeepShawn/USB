package io.github.deepshawn.usb

import io.github.deepshawn.usb.block.InvalidMedia
import io.github.deepshawn.usb.vfs.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

class TreeTransferTest {
    private val root = TreeItem("/Dir", true, 0)
    private val first = TreeItem("/Dir/a", false, 3)
    private val second = TreeItem("/Dir/z", false, 3)
    private val plan = TreePlan(listOf(second, root, first, TreeItem("/Dir/empty", true, 0)))
    private val removed = mutableListOf<String>()
    private var changed = false
    private var readBack = false
    private var detached = false
    private val source = object : TreeSource {
        override fun snapshot(check: () -> Unit) = plan
        override fun open(item: TreeItem) =
            (if (changed && item == second) "new" else "old").byteInputStream()
        override fun remove(item: TreeItem) {
            assertTrue(readBack)
            removed += item.path
        }
    }
    private val target = object : TreeDestination {
        override fun prepare(plan: TreePlan, check: () -> Unit) = Unit
        override fun create(item: TreeItem, input: InputStream, progress: (Long) -> Unit) =
            copyAndHash(input, null, item.bytes, progress = progress)
        override fun publish(check: () -> Unit) = check()
        override fun verifyContents(plan: TreePlan, receipts: Map<String, CopyReceipt>, progress: (Long) -> Unit) {
            assertEquals(2, receipts.size)
            progress(plan.bytes)
            readBack = true
        }
        override fun checkConnected() { if (detached) throw IOException() }
    }

    @Test fun rejectsEscapesCollisionsAndImpossibleTrees() {
        for (bad in listOf("/Other", "/Dir/../a", "/Dir/A", "/Dir/a/b", "/Dir/x?", "/Dir/any/missing")) {
            assertThrows(InvalidMedia::class.java) { TreePlan(listOf(root, first, first.copy(path = bad))) }
        }
        assertThrows(InvalidMedia::class.java) {
            TreePlan(listOf(root, first, second.copy(bytes = Long.MAX_VALUE)))
        }
    }

    @Test fun copyRetainsEverythingAndMoveDeletesBottomUp() {
        transferTree(plan, source, target, false)
        assertTrue(readBack)
        assertTrue(removed.isEmpty())
        transferTree(plan, source, target, true)
        assertEquals(plan.items.map { it.path }.reversed(), removed)
    }

    @Test fun sameLengthSourceChangeAfterCopyPreventsAllRemoval() {
        assertThrows(IOException::class.java) {
            transferTree(plan, source, target, true) { _, phase -> if (phase == TreePhase.VERIFYING) changed = true }
        }
        assertTrue(removed.isEmpty())
    }

    @Test fun cancelDuringVerificationKeepsEntireSource() {
        assertThrows(CancellationException::class.java) {
            transferTree(plan, source, target, true) { _, phase ->
                if (phase == TreePhase.CHECKING_SOURCE) throw CancellationException()
            }
        }
        assertTrue(removed.isEmpty())
    }

    @Test fun detachDuringRemovalStopsAndReportsPartialCleanup() {
        val error = assertThrows(InvalidMedia::class.java) {
            transferTree(plan, source, target, true) { _, phase ->
                if (phase == TreePhase.REMOVING && removed.isNotEmpty()) detached = true
            }
        }
        assertTrue(error.message.orEmpty().contains("已移除 1 项"))
        assertEquals(listOf(second.path), removed)
    }
}
