package io.github.deepshawn.usb

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import io.github.deepshawn.usb.host.*
import io.github.deepshawn.usb.ui.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.settings by preferencesDataStore("display")
private val glassKey = booleanPreferencesKey("glass")

class MainActivity : ComponentActivity() {
    private val devices by viewModels<Devices>()
    private val transfer by viewModels<Transfer>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { UsbTheme { Storage(devices, transfer) } }
    }

    override fun onResume() {
        super.onResume()
        devices.refresh()
    }
}

internal class LocalDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

internal class LocalTree : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
private fun Storage(model: Devices, transfer: Transfer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preference = remember { context.settings.data.map { it[glassKey] ?: true } }
    val glass by preference.collectAsState(initial = true)
    var settings by rememberSaveable { mutableStateOf(false) }
    var sectorSize by rememberSaveable { mutableIntStateOf(512) }
    val picker = rememberLauncherForActivityResult(LocalDocument()) { it?.let { uri -> model.openImage(uri, sectorSize) } }
    var tree by rememberSaveable { mutableStateOf<Uri?>(null) }
    val folderPicker = rememberLauncherForActivityResult(LocalTree()) { tree = it }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var disk by rememberSaveable { mutableIntStateOf(0) }
    var partition by rememberSaveable { mutableIntStateOf(0) }
    val source = model.sources[selected]
    val target = source?.report?.disks?.getOrNull(disk)?.partitions?.getOrNull(partition)?.volume
    val sources = model.sources.values.sortedBy { it.id }
    val count = sources.count { it.usb != null && it.phase != Phase.DETACHED }

    Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            val body = Modifier.widthIn(max = 760.dp).fillMaxSize()
            val destination = tree
            if (destination != null) {
                FolderBrowser(body, destination, glass, transfer) { tree = null }
            } else if (target != null) {
                Browser(body, target, glass, transfer, onBack = { selected = null })
            } else {
                LazyColumn(
                    modifier = body,
                    contentPadding = PaddingValues(20.dp, 16.dp, 20.dp, 32.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("存储空间", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                            if (model.host) IconButton(onClick = model::refresh) { Icon(Icons.Default.Refresh, "刷新设备") }
                            IconButton(onClick = { settings = true }) { Icon(Icons.Default.Settings, "设置与关于") }
                        }
                    }
                    item {
                        Header(glass) {
                            Image(painterResource(R.drawable.usb_icon), null, Modifier.size(60.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(if (count > 0) "已连接 $count 台设备" else "USB 存储",
                                    style = MaterialTheme.typography.titleLarge)
                                Text(when {
                                    !model.host -> "可管理本地文件夹或读取镜像。"
                                    count == 0 -> "通过 OTG 连接 U 盘或读卡器。"
                                    else -> "系统未挂载时，可在下方只读识别 exFAT 设备。"
                                }, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    item {
                        Panel {
                            Text("写入 U 盘", style = MaterialTheme.typography.titleLarge)
                            Text("系统已挂载时选择目标目录，可复制文件或移动整个手机文件夹。",
                                style = MaterialTheme.typography.bodyMedium)
                            Button(modifier = Modifier.fillMaxWidth(), onClick = { folderPicker.launch(null) }) {
                                Text("选择写入文件夹")
                            }
                        }
                    }
                    items(sources, key = { it.id }) { entry ->
                        DeviceCard(entry, model, transfer) { d, p ->
                            selected = entry.id
                            disk = d
                            partition = p
                        }
                    }
                    item {
                        Panel {
                            Text("磁盘镜像", style = MaterialTheme.typography.titleLarge)
                            Text("选择原始镜像的逻辑扇区大小。", style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                for (size in listOf(512, 4096)) {
                                    FilterChip(
                                        selected = sectorSize == size,
                                        onClick = { sectorSize = size },
                                        label = { Text("$size B") },
                                    )
                                }
                            }
                            Button(modifier = Modifier.fillMaxWidth(), onClick = { picker.launch(arrayOf("*/*")) }) {
                                Text("打开本地镜像")
                            }
                        }
                    }
                    item {
                        Text("直连默认只读。exFAT 直连写入需单独确认。完成后关闭会话，系统已挂载的盘请安全弹出。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    TransferDialog(transfer)
    if (settings) {
        AlertDialog(
            onDismissRequest = { settings = false },
            title = { Text("设置与关于") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("玻璃背景", Modifier.weight(1f))
                        Switch(checked = glass, onCheckedChange = { checked ->
                            scope.launch { context.settings.edit { it[glassKey] = checked } }
                        })
                    }
                    Text("USB ${BuildConfig.VERSION_NAME}\nAGPL-3.0-only\ngithub.com/DeepShawn/USB")
                    Text("完全离线，无需 Root。支持系统授权目录和实验性 exFAT 直连写入。镜像和共享卷只读。尚未完成真机验证。")
                    Text("LiquidUI · MIT\nAndroidX / Material 3 · Apache 2.0\nFatFs R0.16 · ChaN")
                }
            },
            confirmButton = { TextButton(onClick = { settings = false }) { Text("完成") } },
        )
    }
}
