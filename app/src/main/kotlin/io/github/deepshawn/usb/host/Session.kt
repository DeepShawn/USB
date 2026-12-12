package io.github.deepshawn.usb.host

import android.content.ContentResolver
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import io.github.deepshawn.usb.block.BlockDevice
import io.github.deepshawn.usb.block.DiskTools
import io.github.deepshawn.usb.block.InvalidMedia
import io.github.deepshawn.usb.partition.inspect
import io.github.deepshawn.usb.partition.signature
import io.github.deepshawn.usb.scsi.Bot
import io.github.deepshawn.usb.scsi.SenseError
import io.github.deepshawn.usb.scsi.TransportError
import io.github.deepshawn.usb.vfs.openVolume
import io.github.deepshawn.usb.vfs.ReadVolume
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CancellationException

internal data class VolumeInfo(
    val start: Long,
    val bytes: Long,
    val label: String,
    val hint: String?,
    val volume: ReadVolume?,
    val issue: String? = null,
    val direct: TreeRoute.Direct? = null,
)

internal data class DiskInfo(
    val name: String,
    val bytes: Long,
    val sectorSize: Int,
    val physicalSize: Int?,
    val table: String,
    val partitions: List<VolumeInfo>,
    val tools: DiskTools,
)

internal data class Report(val disks: List<DiskInfo>, val issues: List<String>)

internal fun Exception.userMessage(): String = when (this) {
    is CancellationException -> throw this
    is InvalidMedia, is TransportError, is SenseError -> message ?: "无法读取介质"
    is SecurityException -> "访问权限已失效"
    // Report the failed stage without displaying arbitrary exceptions or private paths.
    else -> when (message) {
        "FatFs: cannot mount volume" -> "已识别文件系统，但无法加载卷。请先用电脑备份文件"
        "FatFs: cannot open directory" -> "无法打开此目录，请返回上一级或重新识别设备"
        "FatFs: invalid directory entry or chain" -> "目录记录或簇链校验失败，已停止浏览。请先用电脑备份文件"
        "FatFs: directory read failed" -> "读取目录数据失败，请检查连接后重新识别设备"
        else -> "读取失败，请确认介质完整、设备已连接且未被占用"
    }
}

/** The worker owns the handles. Invalidation precedes close and defeats stale UI results. */
internal class Session : Closeable {
    private val handles = mutableListOf<Closeable>()
    @Volatile private var invalid = false

    fun invalidate() { invalid = true }

    fun checkActive() {
        if (invalid) throw CancellationException("设备会话已结束")
    }

    fun image(resolver: ContentResolver, uri: Uri, sectorSize: Int): Report {
        val image = DocumentImage.open(resolver, uri, sectorSize)
        handles.add(image)
        return Report(listOf(probe(image, "磁盘镜像")), emptyList())
    }

    fun usb(manager: UsbManager, device: UsbDevice): Report {
        val disks = mutableListOf<DiskInfo>()
        val issues = mutableListOf<String>()
        for (intf in device.storageInterfaces) {
            checkActive()
            val id = "接口 ${intf.id}"
            if (!intf.isBot) {
                issues.add("$id · 不支持该协议")
                continue
            }
            try {
                val bot = Bot(UsbPipe.open(manager, device, intf), ::checkActive)
                handles.add(bot)
                for (lun in 0..bot.maxLun) {
                    checkActive()
                    try {
                        val disk = bot.open(lun)
                        disks += probe(disk, "$id · LUN $lun  ${disk.model}", disk.physicalSectorSize)
                    } catch (e: IOException) {
                        issues.add("$id · LUN $lun · ${e.userMessage()}")
                    }
                }
            } catch (e: IOException) {
                issues.add("$id · ${e.userMessage()}")
            }
        }
        checkActive()
        if (disks.isEmpty()) throw TransportError(issues.joinToString("\n").ifEmpty { "没有可读的接口" })
        return Report(disks, issues)
    }

    private fun probe(disk: BlockDevice, name: String, physical: Int? = null): DiskInfo {
        val guarded = object : BlockDevice(disk.sectors, disk.sectorSize) {
            override fun readExact(lba: Long, count: Int): ByteArray {
                checkActive()
                return disk.read(lba, count).also { checkActive() }
            }
        }
        val layout = inspect(guarded)
        val parts = layout.partitions.map { part ->
            val view = part.open(guarded)
            val hint = signature(view)
            var issue: String? = null
            val volume = try {
                openVolume(view, hint)
            } catch (error: InvalidMedia) {
                issue = error.userMessage()
                null
            }
            val direct = if (disk is io.github.deepshawn.usb.scsi.ScsiDisk && volume?.format == "exFAT" &&
                part.allowsExFatCreate) TreeRoute.Direct(disk, part, view.read(0)) else null
            VolumeInfo(part.start, view.size, part.name, volume?.format ?: hint, volume, issue, direct)
        }
        return DiskInfo(name, disk.size, disk.sectorSize, physical, layout.table.name, parts, DiskTools(guarded))
    }

    @Synchronized
    override fun close() {
        invalidate()
        var failure: Exception? = null
        for (handle in handles.asReversed()) {
            try { handle.close() } catch (e: Exception) { failure = e }
        }
        handles.clear()
        failure?.let { throw it }
    }
}
