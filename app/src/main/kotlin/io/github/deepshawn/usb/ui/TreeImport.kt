package io.github.deepshawn.usb.ui

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.deepshawn.usb.LocalDocument
import io.github.deepshawn.usb.LocalTree
import io.github.deepshawn.usb.host.*
import io.github.deepshawn.usb.vfs.TreePlan
import io.github.deepshawn.usb.vfs.TreeSource
import kotlinx.coroutines.*

private data class Selection(val source: TreeSource, val plan: TreePlan, val location: String)

@Composable
internal fun TreeImport(route: TreeRoute, location: String, transfer: Transfer, enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val direct = route is TreeRoute.Direct
    var loading by remember(route) { mutableStateOf(false) }
    var message by remember(route) { mutableStateOf<String?>(null) }
    var selected by remember(route) { mutableStateOf<Selection?>(null) }
    fun scan(uri: Uri, folder: Boolean) {
        loading = true
        message = null
        scope.launch {
            try {
                selected = withContext(Dispatchers.IO) {
                    val source = if (folder) PhoneTree(context, uri) else PhoneFile(context, uri)
                    val plan = source.snapshot { ensureActive() }
                    val path = if (folder) "手机 /" + DocumentsContract.getTreeDocumentId(uri).substringAfter(':')
                        else plan.root.name
                    Selection(source, plan, path)
                }
            } catch (e: Exception) {
                ensureActive()
                message = e.folderMessage()
            } finally {
                loading = false
            }
        }
    }
    val folders = rememberLauncherForActivityResult(LocalTree()) { if (it != null) scan(it, true) }
    val files = rememberLauncherForActivityResult(LocalDocument()) { if (it != null) scan(it, false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (direct) {
            Text("exFAT 直连写入 · 实验性", style = MaterialTheme.typography.titleMedium)
            Text("仅向根目录新增。仅使用已备份的测试盘，写入中请勿拔盘。", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = enabled && !loading, onClick = {
            folders.launch(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:"))
        }) { Text("复制或移动手机文件夹") }
        if (direct) TextButton(enabled = enabled && !loading, onClick = {
            files.launch(arrayOf("*/*"))
        }) { Text("复制单个文件到根目录") }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在检查源文件夹…")
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    val selection = selected ?: return
    val plan = selection.plan
    val folder = selection.source as? PhoneTree
    var move by remember(selection) { mutableStateOf(false) }
    var accepted by remember(selection) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { selected = null },
        title = { Text(if (move) "确认移动文件夹" else if (folder != null) "复制文件夹" else "复制文件") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("来源 · " + selection.location)
                Text("目标 · " + location.trimEnd('/') + plan.root.path)
                Text("${plan.files} 个文件，${plan.items.size - plan.files} 个文件夹 · ${bytes(plan.bytes)}")
                Text("包含所有子目录和空文件夹。同名时停止，不合并或覆盖。传输时请勿修改两端。")
                if (folder != null && folder.canMove) {
                    Choice("移动文件夹，校验后删除手机原件", move) { move = it }
                    if (move) Text("完成全部回读校验后逐项删除，无法撤销。清理中断时可能保留部分原件。",
                        color = MaterialTheme.colorScheme.error)
                } else if (folder != null) Text("无法确认源文件时间或删除权限，仅可复制。")
                if (direct) {
                    Text("直连写入尚未真机验证，断电或拔盘可能损坏整个卷。", color = MaterialTheme.colorScheme.error)
                    Choice("已备份此盘，允许本次直连写入", accepted) { accepted = it }
                }
            }
        },
        confirmButton = {
            Button(enabled = enabled && (!direct || accepted), onClick = {
                selected = null
                transfer.importTree(route, selection.source, plan, move)
            }) { Text(if (move) "确认移动" else "开始复制") }
        },
        dismissButton = { TextButton(onClick = { selected = null }) { Text("取消") } },
    )
}

@Composable
private fun Choice(text: String, checked: Boolean, changed: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = changed)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Spacer(Modifier.width(10.dp))
        Text(text)
    }
}
