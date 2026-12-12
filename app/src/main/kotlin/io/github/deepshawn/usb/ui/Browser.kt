package io.github.deepshawn.usb.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.deepshawn.usb.host.userMessage
import io.github.deepshawn.usb.vfs.Entry
import io.github.deepshawn.usb.vfs.TreePhase
import io.github.deepshawn.usb.vfs.ReadVolume
import io.github.deepshawn.usb.vfs.VolumePath
import kotlinx.coroutines.*

@Composable
internal fun TransferDialog(model: Transfer) {
    val task = model.state.collectAsState().value ?: return
    AlertDialog(
        onDismissRequest = { if (task.result != null) model.close() },
        title = { Text(task.name) },
        text = {
            if (task.result != null) SelectionContainer { Text(task.result) }
            else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (task.phase) {
                    TreePhase.COPYING -> Text("检查空间并复制，请勿拔盘")
                    TreePhase.VERIFYING -> Text("回读检查目录和文件内容")
                    TreePhase.CHECKING_SOURCE -> Text("删除前再次核对手机原件")
                    TreePhase.REMOVING -> Text("正在移除已校验的手机原件")
                    null -> if (task.verifying) Text("回读校验中")
                }
                if (task.total < 0) {
                    Text(bytes(task.done))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    Text("${bytes(task.done)} / ${bytes(task.total)}")
                    LinearProgressIndicator(
                        progress = { task.done.toFloat() / task.total.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = model::close) { Text(if (task.result == null) "取消" else "关闭") } },
    )
}

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun Browser(modifier: Modifier, volume: ReadVolume, glass: Boolean, transfer: Transfer, onBack: () -> Unit) {
    var path by rememberSaveable { mutableStateOf("/") }
    var query by rememberSaveable(path) { mutableStateOf("") }
    var bySize by rememberSaveable { mutableStateOf(false) }
    var files by remember(path, volume) { mutableStateOf<List<Entry>?>(null) }
    var error by remember(path, volume) { mutableStateOf<String?>(null) }
    var selected by remember(path, volume) { mutableStateOf<Entry?>(null) }
    val save = rememberLauncherForActivityResult(CreateLocalCopy()) {
        transfer.save(it)
    }
    LaunchedEffect(volume, path) {
        try {
            files = withContext(Dispatchers.IO) { volume.list(VolumePath.parse(path)) }
        } catch (e: Exception) {
            error = e.userMessage()
        } catch (_: LinkageError) {
            error = "当前平台无法加载文件系统驱动"
        }
    }
    val visible = remember(files, query, bySize) {
        val order = if (bySize) compareByDescending<Entry> { it.size } else compareBy { it.name.lowercase() }
        files.orEmpty().filter { it.name.contains(query, ignoreCase = true) }
            .sortedWith(compareByDescending<Entry> { it.directory }.then(order))
    }
    fun up() {
        if (path == "/") onBack() else path = VolumePath.parse(path).parent.value
    }
    BackHandler { up() }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Header(glass) {
                IconButton(onClick = ::up) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回上一级") }
                Column {
                    Text("${volume.format} · 只读", style = MaterialTheme.typography.labelLarge)
                    Text(if (path == "/") "根目录" else path, style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("搜索当前目录") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (files == null) "" else "${visible.size} 项", Modifier.weight(1f))
                TextButton(onClick = { bySize = !bySize }) { Text(if (bySize) "按大小 ↓" else "按名称 ↑") }
            }
            if (error != null) Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            else if (files == null) LoadingIndicator()
            else if (visible.isEmpty()) Text(if (query.isEmpty()) "此文件夹为空" else "没有匹配项")
        }
        items(visible, key = { it.path.value }) { file ->
            ListItem(
                headlineContent = { Text(file.name) },
                supportingContent = { Text(if (file.directory) "文件夹" else bytes(file.size)) },
                modifier = Modifier.clickable {
                    if (file.directory) path = file.path.value else selected = file
                },
            )
            HorizontalDivider()
        }
    }
    selected?.let { file ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(file.name) },
            text = { Text("${bytes(file.size)}  ·  ${file.size} 字节\n导出时请选择其他存储位置，避免与源设备冲突。") },
            confirmButton = {
                Button(onClick = {
                    selected = null
                    transfer.prepare(volume, file)
                    save.launch(file.name)
                }) { Text("导出副本") }
            },
            dismissButton = {
                TextButton(onClick = { selected = null; transfer.start(volume, file) }) { Text("计算 SHA-256") }
            },
        )
    }
}
