package io.github.deepshawn.usb.host

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.deepshawn.usb.provider.SharedVolumes
import io.github.deepshawn.usb.vfs.ReadVolume
import kotlinx.coroutines.*
import java.util.UUID

internal enum class Phase { IDLE, WAITING, DENIED, READING, READY, CLOSING, FAILED, UNSUPPORTED, DETACHED }

internal data class Source(
    val id: String,
    val name: String,
    val detail: String,
    val phase: Phase,
    val usb: UsbDevice? = null,
    val message: String? = null,
    val report: Report? = null,
)

internal class Devices(private val app: Application) : AndroidViewModel(app) {
    private val manager = app.getSystemService(UsbManager::class.java)
    val host = app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) && manager != null
    val sources = mutableStateMapOf<String, Source>()
    val shared = mutableStateMapOf<ReadVolume, String>()
    private val action = "${app.packageName}.PERMISSION"
    private val requests = mutableMapOf<String, String>()
    private val sessions = mutableMapOf<String, Session>()
    private val scans = mutableMapOf<String, Job>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == action) {
                // The immutable PendingIntent carries our own token. Re-check with UsbManager.
                val token = intent.getStringExtra("request") ?: return
                val id = requests.remove(token) ?: return
                val source = sources[id] ?: return
                val usb = manager?.deviceList?.get(id)
                if (usb == null || usb.deviceId != source.usb?.deviceId) {
                    detach(source)
                } else if (!manager.hasPermission(usb)) {
                    sources[id] = source.copy(phase = Phase.DENIED)
                } else startUsb(source, usb)
                return
            }
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (device != null) sources[device.deviceName]?.let { detach(it) }
            }
            refresh()
        }
    }

    init {
        if (host) {
            val filter = IntentFilter(action).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            refresh()
        }
    }

    fun refresh() {
        if (!host || manager == null) return
        val devices = manager.deviceList
        sources.values.toList().filter { it.usb != null && it.id !in devices && it.phase != Phase.DETACHED }
            .forEach { detach(it) }
        for ((key, usb) in devices) {
            val interfaces = usb.storageInterfaces
            if (interfaces.isEmpty()) continue
            val prior = sources[key]
            if (prior != null && prior.phase != Phase.DETACHED && prior.usb?.deviceId == usb.deviceId) continue
            if (prior != null && prior.phase != Phase.DETACHED) detach(prior)
            val title = usb.productName?.filter { it in ' '..'~' }?.trim()?.take(56)
            sources[key] = Source(
                key, title?.takeIf { it.isNotEmpty() } ?: "USB 存储设备",
                "USB #%d  ·  VID %04X  ·  PID %04X".format(usb.deviceId, usb.vendorId, usb.productId),
                if (interfaces.any { it.isBot }) Phase.IDLE else Phase.UNSUPPORTED, usb,
            )
        }
    }

    fun request(id: String) {
        val source = sources[id] ?: return
        val device = source.usb ?: return
        if (manager == null || source.phase !in listOf(Phase.IDLE, Phase.DENIED, Phase.FAILED)) return
        if (manager.hasPermission(device)) return startUsb(source, device)
        val token = UUID.randomUUID().toString()
        requests[token] = id
        sources[id] = source.copy(phase = Phase.WAITING, message = null)
        val intent = Intent(action).setPackage(app.packageName).putExtra("request", token)
        val callback = PendingIntent.getBroadcast(app, device.deviceId, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT)
        try {
            manager.requestPermission(device, callback)
        } catch (e: RuntimeException) {
            requests.remove(token)
            callback.cancel()
            sources[id] = source.copy(phase = Phase.FAILED, message = "系统无法发起 USB 授权")
        }
    }

    private fun startUsb(source: Source, usb: UsbDevice) {
        scan(source) { usb(requireNotNull(manager), usb) }
    }

    fun openImage(uri: Uri, sectorSize: Int) {
        val id = UUID.randomUUID().toString()
        scan(Source(id, "本地镜像", "只读文件  ·  $sectorSize B / 扇区", Phase.IDLE)) {
            image(app.contentResolver, uri, sectorSize)
        }
    }

    private fun scan(source: Source, work: Session.() -> Report) {
        val id = source.id
        if (sessions.containsKey(id)) return
        val session = Session()
        sessions[id] = session
        sources[id] = source.copy(phase = Phase.READING, message = null)
        scans[id] = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { session.work() }
                session.checkActive()
                if (sessions[id] === session) sources[id] = source.copy(phase = Phase.READY, report = result, message = null)
            } catch (e: Exception) {
                if (sessions[id] !== session || e is CancellationException) return@launch
                sources[id] = source.copy(phase = Phase.FAILED, message = e.userMessage())
                sessions.remove(id)
                withContext(NonCancellable + Dispatchers.IO) { runCatching { session.close() } }
            } finally {
                if (scans[id] === coroutineContext.job) scans.remove(id)
            }
        }
    }

    private fun detach(source: Source) {
        requests.entries.removeAll { it.value == source.id }
        sources[source.id] = source.copy(phase = Phase.DETACHED, report = null, message = null)
        release(source.id)
    }

    fun close(id: String) {
        val source = sources[id] ?: return
        if (source.phase == Phase.DETACHED || source.usb == null && id !in sessions) {
            sources.remove(id)
            return
        }
        val closing = source.copy(phase = Phase.CLOSING, report = null)
        sources[id] = closing
        release(id) { ok ->
            if (sources[id] !== closing) return@release
            if (source.usb == null) sources.remove(id)
            else sources[id] = closing.copy(phase = if (ok) Phase.IDLE else Phase.FAILED,
                message = if (ok) null else "接口释放失败，设备可能已断开")
        }
    }

    fun toggleSharing(source: Source, volume: ReadVolume) {
        if (sources[source.id] !== source || source.phase != Phase.READY) return
        val token = shared.remove(volume)
        if (token == null) shared[volume] = SharedVolumes.publish(app, source.id, volume)
        else SharedVolumes.revoke(app, token)
    }

    private fun release(id: String, finished: (Boolean) -> Unit = {}) {
        SharedVolumes.roots().filter { it.owner == id }.forEach {
            shared.remove(it.volume)
            SharedVolumes.revoke(app, it.id)
        }
        val session = sessions.remove(id) ?: return finished(true)
        session.invalidate()
        val scan = scans.remove(id)
        scan?.cancel()
        // Closing a USB connection while bulkTransfer is running is unsafe. Drain first.
        viewModelScope.launch(NonCancellable + Dispatchers.IO) {
            scan?.join()
            val ok = runCatching { session.close() }.isSuccess
            withContext(Dispatchers.Main) { finished(ok) }
        }
    }

    override fun onCleared() {
        if (host) app.unregisterReceiver(receiver)
        sessions.keys.toList().forEach { release(it) }
    }
}
