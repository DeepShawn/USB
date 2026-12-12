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
import io.github.deepshawn.usb.host.SourceFile
import io.github.deepshawn.usb.host.TreeRoute
import io.github.deepshawn.usb.host.SystemTreeTarget
import io.github.deepshawn.usb.vfs.TreeSource
import io.github.deepshawn.usb.vfs.TreePlan
import io.github.deepshawn.usb.vfs.TreePhase
import io.github.deepshawn.usb.vfs.transferTree
import io.github.deepshawn.usb.host.SystemFolder
import io.github.deepshawn.usb.host.folderMessage
import io.github.deepshawn.usb.provider.SharedVolumes
import io.github.deepshawn.usb.vfs.CopyReceipt
import io.github.deepshawn.usb.vfs.Entry
import io.github.deepshawn.usb.vfs.ReadVolume
import io.github.deepshawn.usb.vfs.transfer
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal class CreateLocalCopy : ActivityResultContracts.CreateDocument("application/octet-stream") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

internal data class Task(
    val name: String,
    val total: Long,
    val done: Long = 0,
    val verifying: Boolean = false,
    val phase: TreePhase? = null,
    val result: String? = null,
)

private class Progress(private val task: Task, private val job: Job) {
    operator fun invoke(done: Long, verifying: Boolean) {
        job.ensureActive()
        Queue.state.value = task.copy(done = done, verifying = verifying)
    }

    fun tree(done: Long, phase: TreePhase) {
        job.ensureActive()
        Queue.state.value = task.copy(done = done, phase = phase)
    }
}

private class Work(
    val initial: Task,
    val warning: String = "",
    val action: (Progress) -> String,
)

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
    private var awaitingTarget: ((Uri) -> Work)? = null

    fun prepare(volume: ReadVolume, file: Entry) {
        prepareExport(Task(file.name, file.size)) { out, progress -> volume.transfer(file, out, progress) }
    }

    fun start(volume: ReadVolume, file: Entry) = launch(Work(Task(file.name, file.size)) { progress ->
        val hash = volume.transfer(file) { progress(it, false) }
        "SHA-256\n$hash"
    })

    fun prepareImage(tools: DiskTools) {
        prepareExport(Task("整盘镜像", tools.size), tools::backup)
    }

    fun benchmark(tools: DiskTools) = launch(Work(Task("顺序读取", tools.sampleSize)) { progress ->
        val speed = tools.benchmark { progress(it, false) }
        "顺序读取 %.2f MiB/s\n结果包含系统缓存和传输开销。".format(speed)
    })

    fun importFile(folder: SystemFolder, source: SourceFile, name: String) {
        launch(Work(Task(name, source.bytes ?: -1L), "，请检查目标文件和临时文件") { progress ->
            val receipt = folder.importFile(source, name, progress::invoke)
            "已写入并回读校验 · SHA-256\n" + receipt.sha256
        })
    }

    fun importTree(route: TreeRoute, source: TreeSource, plan: TreePlan, move: Boolean) {
        val warning = if (route is TreeRoute.Direct) "。请检查两端，提交中断后先用电脑检查 U 盘"
            else "。请检查两端和目标中的 usb-*.part 临时目录"
        val task = Task(plan.root.name, plan.bytes, phase = TreePhase.COPYING)
        launch(Work(task, warning) { progress ->
            when (route) {
                is TreeRoute.Mounted -> transferTree(plan, source,
                    SystemTreeTarget(app, route.tree, route.folder), move, progress::tree)
                is TreeRoute.Direct -> route.disk.importExFat(route.part, route.boot, source, plan, move, progress::tree)
            }
            val result = if (move) "已移动，手机原件已移除" else "已复制，手机原件已保留"
            "$result\n共 ${plan.files} 个文件，已回读校验 SHA-256"
        })
    }

    private fun prepareExport(task: Task, write: (OutputStream, (Long) -> Unit) -> String) {
        awaitingTarget = { uri ->
            Work(task, "，目标可能留有不完整的文件") { progress ->
                require(uri.scheme == "content" && uri.authority != SharedVolumes.AUTHORITY)
                val resolver = app.contentResolver
                val output = resolver.openOutputStream(uri, "w") ?: throw IOException()
                val hash = output.use { write(it) { done -> progress(done, false) } }
                val input = resolver.openInputStream(uri) ?: throw IOException()
                input.use { CopyReceipt(task.total, hash).verify(it) { done -> progress(done, true) } }
                "已导出，回读校验一致 · SHA-256\n$hash"
            }
        }
    }

    fun save(uri: Uri?) {
        val operation = awaitingTarget ?: return
        awaitingTarget = null
        if (uri != null) launch(operation(uri))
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
            val warning = work.warning
            try {
                val message = withContext(Dispatchers.IO) { execute(work) }
                Queue.state.value = work.initial.copy(done = work.initial.total, result = message)
            } catch (_: CancellationException) {
                val status = if (Queue.state.value?.phase == TreePhase.REMOVING) "清理中断，部分手机原件可能已移除"
                    else "已取消或设备已断开"
                Queue.state.value = work.initial.copy(result = status + warning)
            } catch (e: Exception) {
                Queue.state.value = work.initial.copy(result = e.folderMessage() + warning)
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
        return work.action(Progress(work.initial, job))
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
            .setContentTitle("USB 正在传输或校验文件").setProgress(0, 0, true)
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
