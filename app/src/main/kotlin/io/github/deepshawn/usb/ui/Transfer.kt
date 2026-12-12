package io.github.deepshawn.usb.ui

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.AndroidViewModel
import io.github.deepshawn.usb.MainActivity
import io.github.deepshawn.usb.R
import io.github.deepshawn.usb.block.DiskTools
import io.github.deepshawn.usb.provider.SharedVolumes
import io.github.deepshawn.usb.vfs.Entry
import io.github.deepshawn.usb.vfs.ReadVolume
import io.github.deepshawn.usb.vfs.transfer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

internal class CreateLocalCopy : ActivityResultContracts.CreateDocument("application/octet-stream") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

internal data class Task(
    val name: String,
    val total: Long,
    val done: Long = 0,
    val verifying: Boolean = false,
    val result: String? = null,
)

private class Work(
    val initial: Task,
    val action: (OutputStream?, (Long) -> Unit) -> String,
    val benchmark: Boolean = false,
    val destination: Uri? = null,
) {
    fun save(uri: Uri) = Work(initial, action, destination = uri)
}

// A single, user-started operation. Neither file names nor handles are sent in intents.
private object Queue {
    val state = MutableStateFlow<Task?>(null)
    var pending: Work? = null
    var job: Job? = null
    fun cancel() {
        pending = null
        job?.cancel()
        if (job == null) state.value = null
    }
}

internal class Transfer(private val app: Application) : AndroidViewModel(app) {
    val state = Queue.state
    private var awaitingTarget: Work? = null

    private fun fileWork(volume: ReadVolume, file: Entry) = Work(
        Task(file.name, file.size), { output, progress -> volume.transfer(file, output, progress) },
    )

    fun prepare(volume: ReadVolume, file: Entry) { awaitingTarget = fileWork(volume, file) }
    fun start(volume: ReadVolume, file: Entry) = launch(fileWork(volume, file))
    fun prepareImage(tools: DiskTools) {
        awaitingTarget = Work(Task("整盘镜像", tools.size), { out, progress -> tools.backup(requireNotNull(out), progress) })
    }

    fun benchmark(tools: DiskTools) = launch(Work(Task("顺序读取", tools.sampleSize), { _, progress ->
        "顺序读取 %.2f MiB/s\n结果包含系统缓存和传输开销。".format(tools.benchmark(progress))
    }, benchmark = true))

    fun save(uri: Uri?) {
        val operation = awaitingTarget ?: return
        awaitingTarget = null
        if (uri != null) launch(operation.save(uri))
    }

    private fun launch(work: Work) {
        if (Queue.state.value != null) return
        Queue.pending = work
        Queue.state.value = work.initial
        try {
            app.startForegroundService(Intent(app, TransferService::class.java))
        } catch (_: RuntimeException) {
            Queue.pending = null
            Queue.state.value = work.initial.copy(result = "系统不允许启动传输服务")
        }
    }

    fun close() {
        if (Queue.state.value?.result == null) Queue.cancel() else Queue.state.value = null
    }
}

class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            Queue.cancel()
            if (Queue.job == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val work = Queue.pending
        Queue.pending = null
        if (work == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            startForeground(1, notification())
        } catch (_: RuntimeException) {
            Queue.state.value = work.initial.copy(result = "系统拒绝前台传输")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Queue.job = scope.launch {
            val warning = if (work.destination != null) "，目标可能留有不完整的文件" else ""
            try {
                val message = withContext(Dispatchers.IO) { execute(work) }
                Queue.state.value = work.initial.copy(done = work.initial.total, result = message)
            } catch (_: CancellationException) {
                Queue.state.value = work.initial.copy(result = "已取消或设备已断开$warning")
            } catch (_: Exception) {
                Queue.state.value = work.initial.copy(result = "读取、导出或校验失败$warning")
            } catch (_: LinkageError) {
                Queue.state.value = work.initial.copy(result = "驱动不可用$warning")
            } finally {
                Queue.job = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun execute(work: Work): String {
        val job = currentCoroutineContext().job
        val progress: (Long) -> Unit = {
            job.ensureActive()
            Queue.state.value = work.initial.copy(done = it)
        }
        val uri = work.destination
        if (uri == null) {
            val result = work.action(null, progress)
            return if (work.benchmark) result else "SHA-256\n$result"
        }
        require(uri.scheme == "content" && uri.authority != SharedVolumes.AUTHORITY)
        val output = contentResolver.openOutputStream(uri, "w") ?: throw IOException()
        val hash = output.use { work.action(it, progress) }
        val sha = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val buffer = ByteArray(256 * 1024)
        val input = contentResolver.openInputStream(uri) ?: throw IOException()
        input.use {
            while (true) {
                job.ensureActive()
                val n = it.read(buffer)
                if (n < 0) break
                if (n == 0 || total > work.initial.total - n) throw IOException()
                total += n
                sha.update(buffer, 0, n)
                Queue.state.value = work.initial.copy(done = total, verifying = true)
            }
        }
        val readBack = sha.digest().joinToString("") { "%02x".format(it) }
        if (work.initial.total != total || hash != readBack) throw IOException()
        return "已导出，回读校验一致 · SHA-256\n$hash"
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "传输任务", NotificationManager.IMPORTANCE_LOW))
        val cancel = PendingIntent.getService(this, 0, Intent(this, TransferService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.usb_icon).setOngoing(true).setContentIntent(open)
            .setContentTitle("USB 正在读取或校验文件").setProgress(0, 0, true)
            .addAction(Notification.Action.Builder(null, "取消", cancel).build()).build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Queue.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "usb.transfer"
        const val CANCEL = "io.github.deepshawn.usb.CANCEL"
    }
}
