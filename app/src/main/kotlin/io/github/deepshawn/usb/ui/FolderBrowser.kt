package io.github.deepshawn.usb.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.deepshawn.usb.LocalDocument
import io.github.deepshawn.usb.host.*
import kotlinx.coroutines.*

private sealed interface Edit {
    data object Create : Edit
    data class Copy(val file: SourceFile) : Edit
    data class Rename(val item: DocumentItem) : Edit
    data class Delete(val item: DocumentItem) : Edit
}

@Composable
internal fun FolderBrowser(
    modifier: Modifier, tree: Uri, glass: Boolean, transfer: Transfer, onClose: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var stack by rememberSaveable(tree) {
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        mutableStateOf(listOf(root))
    }
    val current = stack.last()
    val folder = remember(current) { SystemFolder(context, tree, current) }
    var content by remember(current) { mutableStateOf<Listing?>(null) }
    var message by remember(current) { mutableStateOf<String?>(null) }
    var edit by remember(current) { mutableStateOf<Edit?>(null) }
    var updating by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val transferring = transfer.state.collectAsState().value != null
    DisposableEffect(tree) {
        val volumeId = DocumentsContract.getTreeDocumentId(tree).substringBefore(':')
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val volume = IntentCompat.getParcelableExtra(
                    intent, StorageVolume.EXTRA_STORAGE_VOLUME, StorageVolume::class.java)
                val id = volume?.uuid ?: intent.data?.lastPathSegment
                if (!volumeId.equals(id, true)) return
                if (transfer.state.value?.result == null) transfer.close()
                onClose()
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(current, revision, transferring) {
        if (transferring) return@LaunchedEffect
        content = null
        try {
            content = withContext(Dispatchers.IO) { folder.list() }
        } catch (e: Exception) {
            ensureActive()
            message = e.folderMessage()
        }
    }

    fun update(action: () -> Edit?) {
        if (updating || transferring) return
        updating = true
        message = null
        scope.launch {
            try {
                edit = withContext(Dispatchers.IO) { action() }
            } catch (e: Exception) {
                ensureActive()
                message = e.folderMessage()
            } finally {
                updating = false
                revision++
            }
        }
    }

    val sourcePicker = rememberLauncherForActivityResult(LocalDocument()) { uri ->
        if (uri != null) update { Edit.Copy(SourceFile.inspect(context.contentResolver, uri)) }
    }

    fun back() {
        if (updating || transferring) return
        if (stack.size == 1) onClose() else stack = stack.dropLast(1)
    }
    BackHandler { back() }
    val listing = content
    val path = DocumentsContract.getDocumentId(current).substringAfter(':', "")
    val location = listing?.let { it.storage + " /" + path }.orEmpty()
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Header(glass) {
                IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回上一级") }
                Column(Modifier.weight(1f)) {
                    Text(listing?.storage ?: "系统文件夹", style = MaterialTheme.typography.labelLarge)
                    Text(path.ifEmpty { "根目录" }, style = MaterialTheme.typography.titleLarge)
                }
                IconButton(onClick = { message = null; revision++ }, enabled = !updating) {
                    Icon(Icons.Default.Refresh, "刷新文件夹")
                }
            }
        }
        if (message != null) item { Text(message.orEmpty(), color = MaterialTheme.colorScheme.error) }
        if (updating || listing == null && message == null) item {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (listing != null) {
            item {
                if (listing.folder.canCreate) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(modifier = Modifier.weight(1f), enabled = !updating, onClick = {
                            sourcePicker.launch(arrayOf("*/*"))
                        }) { Text("从手机复制") }
                        OutlinedButton(modifier = Modifier.weight(1f), enabled = !updating, onClick = {
                            edit = Edit.Create
                        }) { Text("新建文件夹") }
                    }
                    if (!isPhoneTree(tree)) {
                        val route = remember(tree, current) { TreeRoute.Mounted(tree, current) }
                        TreeImport(route, location, transfer, !updating && !transferring)
                    }
                    Text("复制后自动校验。完成后请使用系统安全弹出。", style = MaterialTheme.typography.bodySmall)
                } else Text("系统不允许在此目录写入，请选择其他文件夹。")
            }
            item {
                Text(if (listing.children.isEmpty()) "此文件夹为空" else "${listing.children.size} 项",
                    style = MaterialTheme.typography.labelLarge)
            }
            items(listing.children, key = { it.uri.toString() }) { item ->
                val canEdit = !updating && listing.folder.canCreate && (item.canRename || item.canDelete)
                var menu by remember { mutableStateOf(false) }
                ListItem(
                    headlineContent = { Text(item.name) },
                    supportingContent = {
                        Text(if (item.directory) "文件夹" else item.bytes?.let { bytes(it) } ?: "文件")
                    },
                    modifier = Modifier.clickable(enabled = !updating && (item.directory || canEdit)) {
                        if (item.directory) stack = stack + item.uri else menu = true
                    },
                    trailingContent = {
                        if (canEdit) Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "管理 ${item.name}") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                if (item.canRename) DropdownMenuItem(text = { Text("重命名") }, onClick = {
                                    menu = false
                                    edit = Edit.Rename(item)
                                })
                                if (item.canDelete) DropdownMenuItem(text = { Text("删除文件") }, onClick = {
                                    menu = false
                                    edit = Edit.Delete(item)
                                })
                            }
                        }
                    },
                )
                HorizontalDivider()
            }
        }
    }
    val request = edit
    if (request != null && listing != null) {
        EditDialog(request, location, listing, onDismiss = { edit = null }) { name ->
            edit = null
            message = null
            when (request) {
                is Edit.Copy -> transfer.importFile(folder, request.file, name)
                Edit.Create -> update { folder.createDirectory(name); null }
                is Edit.Rename -> update { folder.rename(request.item, name); null }
                is Edit.Delete -> update { folder.deleteFile(request.item); null }
            }
        }
    }
}

@Composable
private fun EditDialog(
    request: Edit, location: String, listing: Listing, onDismiss: () -> Unit, confirm: (String) -> Unit,
) {
    val initial = when (request) {
        Edit.Create -> ""
        is Edit.Copy -> request.file.name
        is Edit.Rename -> request.item.name
        is Edit.Delete -> request.item.name
    }
    val title = when (request) {
        Edit.Create -> "新建文件夹"
        is Edit.Copy -> "复制到此处"
        is Edit.Rename -> "重命名"
        is Edit.Delete -> "永久删除文件"
    }
    var name by remember(request) { mutableStateOf(initial) }
    val problem = when {
        request is Edit.Delete || name.isEmpty() || request is Edit.Rename && name == initial -> null
        else -> listing.nameProblem(name)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(location, style = MaterialTheme.typography.labelLarge)
                if (request is Edit.Delete) {
                    Text(initial, style = MaterialTheme.typography.titleMedium)
                    Text("文件将直接删除，无法撤销。", color = MaterialTheme.colorScheme.error)
                } else {
                    if (request is Edit.Copy) {
                        Text("源文件 · " + initial)
                        Text((request.file.bytes?.let { bytes(it) } ?: "大小未知") + " · 保留原件，不覆盖同名文件。")
                    }
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, label = { Text("名称") },
                        singleLine = true, isError = problem != null, modifier = Modifier.fillMaxWidth(),
                    )
                    if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (request is Edit.Delete) {
                Button(onClick = { confirm(name) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                    Text("确认删除")
                }
            } else {
                Button(onClick = { confirm(name) }, enabled = name.isNotBlank() && problem == null &&
                    (request !is Edit.Rename || name != initial)) {
                    Text(if (request is Edit.Copy) "开始复制" else "确定")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
