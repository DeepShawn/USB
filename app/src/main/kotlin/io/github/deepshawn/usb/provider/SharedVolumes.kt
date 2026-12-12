package io.github.deepshawn.usb.provider

import android.content.Context
import android.provider.DocumentsContract
import io.github.deepshawn.usb.vfs.ReadVolume
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Explicit opt-in only. A new session never reuses a URI grant from another disk. */
internal object SharedVolumes {
    const val AUTHORITY = "io.github.deepshawn.usb.documents"
    val rootsUri = DocumentsContract.buildRootsUri(AUTHORITY)
    data class Root(val id: String, val owner: String, val volume: ReadVolume) {
        val name get() = "USB · ${volume.format} · ${id.take(6)}"
        fun check() {
            if (lookup(id) !== this) throw FileNotFoundException()
        }
    }

    private val active = ConcurrentHashMap<String, Root>()
    fun roots() = active.values.toList()
    fun lookup(id: String): Root = active[id] ?: throw FileNotFoundException("会话已失效")

    fun publish(context: Context, owner: String, volume: ReadVolume): String {
        val id = UUID.randomUUID().toString()
        active[id] = Root(id, owner, volume)
        context.contentResolver.notifyChange(rootsUri, null)
        return id
    }

    fun revoke(context: Context, id: String) {
        val root = active.remove(id) ?: return
        val resolver = context.contentResolver
        resolver.notifyChange(DocumentsContract.buildDocumentUri(AUTHORITY, "${root.id}:/"), null)
        resolver.notifyChange(rootsUri, null)
    }
}
