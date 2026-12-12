package io.github.deepshawn.usb.ui

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.deepshawn.usb.host.*

@Composable
internal fun bytes(n: Long) = Formatter.formatFileSize(LocalContext.current, n)

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
internal fun DeviceCard(source: Source, model: Devices, transfer: Transfer, browse: (Int, Int) -> Unit) {
    Panel {
        Text(source.name, style = MaterialTheme.typography.titleLarge)
        Text(source.detail, style = MaterialTheme.typography.bodySmall)
        val status = when (source.phase) {
            Phase.IDLE -> "等待授权或读取"
            Phase.WAITING -> "等待系统授权"
            Phase.DENIED -> "USB 授权被拒绝"
            Phase.READING -> "正在只读识别…"
            Phase.READY -> "已连接  ·  默认只读"
            Phase.CLOSING -> "正在释放接口…"
            Phase.FAILED -> source.message ?: "读取失败"
            Phase.UNSUPPORTED -> "当前仅支持 SCSI / BOT 接口"
            Phase.DETACHED -> "已断开，会话已失效"
        }
        Text(status, color = if (source.phase in listOf(Phase.FAILED, Phase.DENIED)) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary)
        if (source.phase == Phase.READING || source.phase == Phase.CLOSING) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        source.report?.let { report ->
            report.disks.forEachIndexed { diskIndex, disk ->
                HorizontalDivider()
                Text(disk.name, style = MaterialTheme.typography.labelLarge)
                Text(bytes(disk.bytes), style = MaterialTheme.typography.headlineSmall)
                val physical = disk.physicalSize?.let { "  ·  物理 $it B" }.orEmpty()
                Text("${disk.table}  ·  逻辑 ${disk.sectorSize} B$physical", style = MaterialTheme.typography.bodyMedium)
                DiskActions(disk, transfer)
                if (disk.partitions.isEmpty()) Text("分区表为空")
                disk.partitions.forEachIndexed { partIndex, part ->
                    val label = part.label.ifEmpty { if (disk.table == "RAW") "整盘" else "分区 ${partIndex + 1}" }
                    Text("$label  ·  ${part.hint ?: "未知格式"}  ·  ${bytes(part.bytes)}")
                    Text("起始 LBA ${part.start}", style = MaterialTheme.typography.bodySmall)
                    if (part.volume != null) {
                        Button(onClick = { browse(diskIndex, partIndex) }) { Text("浏览文件") }
                        val share = model.shared[part.volume]
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(
                                if (share == null) "在系统文件选择器中共享此卷（只读）"
                                else "已共享 · ${share.take(6)}，关闭会话后失效",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Switch(checked = share != null, onCheckedChange = { model.toggleSharing(source, part.volume) })
                        }
                        if (part.direct != null) {
                            HorizontalDivider()
                            if (disk.partitions.any { model.shared[it.volume] != null }) {
                                Text("请先关闭该盘的只读共享，再使用直连写入。")
                            } else {
                                TreeImport(part.direct,
                                    "${source.name} · ${disk.name} · $label · ${bytes(part.bytes)} · LBA ${part.start} /",
                                    transfer, source.phase == Phase.READY)
                            }
                        }
                    } else Text(part.issue ?: "未挂载，仅显示格式特征", style = MaterialTheme.typography.bodySmall)
                }
            }
            report.issues.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        when (source.phase) {
            Phase.IDLE, Phase.DENIED, Phase.FAILED -> {
                if (source.usb != null) {
                    Button(onClick = { model.request(source.id) }) { Text("授权并只读识别") }
                } else TextButton(onClick = { model.close(source.id) }) { Text("移除") }
            }
            Phase.READY, Phase.READING, Phase.DETACHED -> TextButton(onClick = { model.close(source.id) }) {
                Text(when (source.phase) {
                    Phase.READY -> "关闭会话"
                    Phase.READING -> "取消读取"
                    else -> "移除"
                })
            }
            else -> Unit
        }
    }
}

@Composable
private fun DiskActions(disk: DiskInfo, transfer: Transfer) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(CreateLocalCopy(), transfer::save)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { transfer.benchmark(disk.tools) }) { Text("读取测速") }
        TextButton(onClick = { confirm = true }) { Text("备份镜像") }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("导出整盘镜像") },
            text = { Text("${disk.name}  ·  ${bytes(disk.bytes)}\n镜像包含所有分区、空闲区域和可能残留的隐私数据。请保存到另一台有足够空间的存储设备。") },
            confirmButton = {
                Button(onClick = {
                    confirm = false
                    transfer.prepareImage(disk.tools)
                    save.launch("backup.img")
                }) { Text("选择保存位置") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
        )
    }
}
