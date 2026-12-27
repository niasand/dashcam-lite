package com.niasand.dashcamlite.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.MediaFile
import com.niasand.dashcamlite.protocol.MediaKind
import com.niasand.dashcamlite.protocol.explainOperation
import com.niasand.dashcamlite.session.DashcamRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Tab(val label: String) { Connect("连接"), Preview("预览"), Files("文件"), Settings("设置") }

@Composable
fun DashcamLiteApp(model: DashcamViewModel) {
    val state = model.state
    var tab by remember { mutableStateOf(Tab.Connect) }
    MaterialTheme(colorScheme = darkColorScheme(
        primary = Color(0xFFF2B544),
        background = Color(0xFF102033),
        surface = Color(0xFF17324C),
    )) {
        Scaffold(
            containerColor = Color(0xFF102033),
            bottomBar = {
                NavigationBar {
                    Tab.entries.forEach { item ->
                        NavigationBarItem(
                            selected = tab == item,
                            onClick = {
                                val previous = tab
                                tab = item
                                val fromPreview = previous == Tab.Preview && item == Tab.Files
                                model.onMainTabSelected(previous.label, item.label, fromPreview = fromPreview)
                            },
                            icon = {
                                Icon(
                                    when (item) {
                                        Tab.Connect -> Icons.Default.Wifi
                                        Tab.Preview -> Icons.Default.Videocam
                                        Tab.Files -> Icons.Default.VideoLibrary
                                        Tab.Settings -> Icons.Default.Settings
                                    },
                                    contentDescription = item.label,
                                )
                            },
                            label = { Text(item.label) },
                        )
                    }
                }
            },
        ) { padding ->
            when (tab) {
                Tab.Connect -> ConnectScreen(state, model, padding)
                Tab.Preview -> PreviewScreen(state, model, padding)
                Tab.Files -> FilesScreen(state, model, padding)
                Tab.Settings -> SettingsScreen(state, model, padding)
            }
        }
    }
}

@Composable
private fun ConnectScreen(state: UiState, model: DashcamViewModel, padding: PaddingValues) {
    Column(
        Modifier.fillMaxSize().padding(padding).padding(20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("行车记录仪Lite", style = MaterialTheme.typography.headlineMedium, color = Color.White)
        Text(state.status, color = Color(0xFFD5E4F2))
        OutlinedTextField(state.host, model::updateHost, label = { Text("记录仪 IP") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(state.ssid, model::updateSsid, label = { Text("热点名称（可选）") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(state.password, model::updatePassword, label = { Text("热点密码") }, modifier = Modifier.fillMaxWidth())
        Text(model.hintForSsid(state.ssid), color = Color(0xFF9BB4C8))
        Button(onClick = { model.connect(useSpecifier = false) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.connected) "重新绑定并连接" else "绑定当前 Wi-Fi 并连接")
        }
        OutlinedButton(onClick = { model.connect(useSpecifier = true) }, enabled = !state.busy && state.ssid.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
            Text("让系统加入上面的热点")
        }
        if (state.connected) {
            OutlinedButton(onClick = model::disconnect, modifier = Modifier.fillMaxWidth()) { Text("断开并恢复录像") }
            InfoCard(state)
        } else {
            Text("当前未连接。连接成功后可以预览、下载照片和视频。", color = Color(0xFF9BB4C8))
        }
        LogActions(state, model)
    }
}

@Composable
private fun InfoCard(state: UiState) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("芯片协议：${state.vendor}")
            Text("固件：${state.firmware}")
            Text("存储卡：${state.sd}")
            Text(if (state.recording) "录像中" else "未在录像")
        }
    }
}

@Composable
private fun PreviewScreen(state: UiState, model: DashcamViewModel, padding: PaddingValues) {
    Column(Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (state.connected) "实时预览" else "预览（未连接）", color = Color.White, style = MaterialTheme.typography.titleLarge)
        Text(
            state.liveUrl.ifBlank { "连接后会依次尝试 RTSP 和 MJPEG" },
            color = Color(0xFF9BB4C8),
        )
        if (state.previewError != null) {
            Text(state.previewError, color = Color(0xFFFFB4A8))
        }
        val attempt = state.liveAttempts.getOrNull(state.liveIndex)
        if (state.connected && attempt != null && state.liveUrl.isNotBlank() && state.previewError == null) {
            CameraPicture(
                url = attempt.url,
                onError = model::previewFailed,
                modifier = Modifier.fillMaxWidth().weight(1f),
                rtpOverTcp = attempt.rtpOverTcp,
                generation = state.liveGeneration,
            )
        } else {
            Text(
                if (state.connected) "正在准备画面…" else "未连接时这里是黑的，因为还没有记录仪画面。",
                color = Color(0xFF9BB4C8),
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = model::toggleRecord, enabled = state.connected && state.liveUrl.isBlank()) {
                Text(if (state.recording) "停止录像" else "开始录像")
            }
            OutlinedButton(onClick = model::openPreview, enabled = state.connected) { Text("重试画面") }
        }
        Text("画面走记录仪热点本身，不经过手机的移动网络。直播期间暂停录像，离开本页后恢复。", color = Color(0xFF9BB4C8))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilesScreen(state: UiState, model: DashcamViewModel, padding: PaddingValues) {
    Column(Modifier.fillMaxSize().padding(padding).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (state.connected) "记录仪文件" else "文件（未连接）", color = Color.White, style = MaterialTheme.typography.titleLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(MediaKind.NORMAL to "视频", MediaKind.EVENT to "紧急", MediaKind.PHOTO to "照片").forEach { (kind, label) ->
                FilterChip(selected = state.kind == kind, onClick = { model.loadFiles(kind) }, label = { Text(label) })
            }
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = state.fileViewMode == FileViewMode.PREVIEW,
                onClick = { model.setFileViewMode(FileViewMode.PREVIEW) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            ) { Text("预览") }
            SegmentedButton(
                selected = state.fileViewMode == FileViewMode.LIST,
                onClick = { model.setFileViewMode(FileViewMode.LIST) },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            ) { Text("列表") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = model::downloadSelected, enabled = state.selected.isNotEmpty() && !state.busy) { Text("下载") }
            OutlinedButton(onClick = model::deleteSelected, enabled = state.selected.isNotEmpty()) { Text("删除") }
            if (state.busy) OutlinedButton(onClick = model::cancelTransfer) { Text("取消") }
        }
        state.downloads.forEach { row ->
            Column {
                Text("${row.name} ${row.error ?: if (row.done) "完成" else ""}", color = Color.White)
                LinearProgressIndicator(progress = { row.progress }, modifier = Modifier.fillMaxWidth())
            }
        }
        if (state.files.isEmpty()) {
            Text("这里还没有文件。连接记录仪后可以选择视频、紧急或照片。", color = Color(0xFF9BB4C8), modifier = Modifier.padding(top = 12.dp))
        } else if (state.fileViewMode == FileViewMode.PREVIEW) {
            FilePreviewGrid(state, model, Modifier.weight(1f))
        } else {
            FileNameList(state, model, Modifier.weight(1f))
        }
        state.openFile?.let { file ->
            FilePreviewDialog(file, state.vendor, state.host, model) { model.showFile(null) }
        }
    }
}

@Composable
private fun FilePreviewGrid(state: UiState, model: DashcamViewModel, modifier: Modifier) {
    LazyVerticalGrid(columns = GridCells.Fixed(2), modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(state.files, key = { it.url }) { file ->
            Column(Modifier.clickable(enabled = !state.busy) { model.showFile(file) }) {
                BoxWithCheckbox(file, model) {
                    FileThumb(file, state.vendor, state.host, fill = true)
                }
                Text(file.name, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(fileMeta(file), color = Color(0xFF9BB4C8), maxLines = 2)
                DownloadNote(state, file.name)
            }
        }
    }
}

@Composable
private fun FileNameList(state: UiState, model: DashcamViewModel, modifier: Modifier) {
    LazyColumn(modifier) {
        items(state.files, key = { it.url }) { file ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = file.url in state.selected, onCheckedChange = { model.toggle(file) })
                FileThumb(file, state.vendor, state.host, fill = false)
                Column(Modifier.weight(1f).clickable(enabled = !state.busy) { model.showFile(file) }) {
                    Text(file.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(fileMeta(file), color = Color(0xFF9BB4C8))
                    DownloadNote(state, file.name)
                }
            }
        }
    }
}

@Composable
private fun BoxWithCheckbox(file: MediaFile, model: DashcamViewModel, thumb: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().height(140.dp)) {
        thumb()
        Checkbox(
            checked = stateSelected(file, model),
            onCheckedChange = { model.toggle(file) },
            modifier = Modifier.align(Alignment.TopStart),
        )
    }
}

private fun stateSelected(file: MediaFile, model: DashcamViewModel): Boolean = file.url in model.state.selected

@Composable
private fun DownloadNote(state: UiState, name: String) {
    val row = state.downloads.lastOrNull { it.name == name } ?: return
    val line = row.error ?: if (row.done) "已保存" else "下载中 ${(row.progress * 100).toInt()}%"
    Text(line, color = if (row.error != null) Color(0xFFFFB4A8) else Color(0xFF9BB4C8), maxLines = 3)
}

private fun fileMeta(file: MediaFile): String {
    val size = if (file.size >= 1024 * 1024) {
        "%.1f MB".format(file.size / (1024.0 * 1024.0))
    } else {
        "${file.size / 1024} KB"
    }
    return listOf(file.time, size).filter { it.isNotBlank() }.joinToString(" · ")
}

@Composable
private fun FileThumb(file: MediaFile, vendor: String, host: String, fill: Boolean) {
    val context = LocalContext.current
    val placeholder = remember(file.url, vendor) {
        ThumbLoader.showsVideoPlaceholder(file, vendor, context.cacheDir)
    }
    var bitmap by remember(file.url, vendor) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var failed by remember(file.url, vendor) { mutableStateOf(false) }
    LaunchedEffect(file.url, vendor, host) {
        if (placeholder) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            ThumbLoader.load(context.cacheDir, vendor, host, file)
        }
        if (loaded != null) bitmap = loaded.asImageBitmap() else failed = true
    }
    val shape = if (fill) Modifier.fillMaxSize() else Modifier.size(64.dp)
    Box(shape, contentAlignment = Alignment.Center) {
        val shown = bitmap
        when {
            shown != null -> Image(
                shown,
                contentDescription = file.name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
            placeholder -> VideoPlaceholderCard(fill)
            failed -> Text(if (fill) "无缩略图" else "无图", color = Color(0xFF9BB4C8), maxLines = 2)
            else -> Text("…", color = Color(0xFF9BB4C8))
        }
    }
}

@Composable
private fun VideoPlaceholderCard(fill: Boolean) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize(),
    ) {
        Icon(
            Icons.Default.VideoLibrary,
            contentDescription = "录像",
            tint = Color(0xFF7AA8CC),
            modifier = Modifier.size(if (fill) 48.dp else 28.dp),
        )
        if (fill) {
            Text("录像", color = Color(0xFF9BB4C8), maxLines = 1)
        }
    }
}

@Composable
private fun FilePreviewDialog(
    file: MediaFile,
    vendor: String,
    host: String,
    model: DashcamViewModel,
    onDismiss: () -> Unit,
) {
    var playError by remember(file.url) { mutableStateOf<String?>(null) }
    var localPath by remember(file.url) { mutableStateOf<String?>(null) }
    var streamUrl by remember(file.url) { mutableStateOf<String?>(null) }
    var progress by remember(file.url) { mutableStateOf(0f) }
    val photo = file.kind == MediaKind.PHOTO ||
        file.name.endsWith(".jpg", true) ||
        file.name.endsWith(".jpeg", true)
    LaunchedEffect(file.url) {
        if (!photo) {
            streamUrl = model.previewStreamUrl(file)
            if (streamUrl != null) return@LaunchedEffect
        }
        try {
            localPath = model.stageForPreview(file) { progress = it }
        } catch (error: kotlinx.coroutines.CancellationException) {
            return@LaunchedEffect
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException || error.javaClass.simpleName.contains("LeftComposition")) {
                return@LaunchedEffect
            }
            com.niasand.dashcamlite.protocol.DashcamLog.e("preview", "预览失败 ${file.name}", error)
            com.niasand.dashcamlite.protocol.DashcamLog.flush()
            playError = explainOperation("预览 ${file.name}", vendor.ifBlank { "未知" }, host, error, DashcamLink.bound())
        }
    }
    AlertDialog(
        onDismissRequest = {
            model.cancelPreview()
            onDismiss()
        },
        title = { Text(file.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.url.substringAfter("://").substringBefore("/"), color = Color(0xFF9BB4C8))
                val path = localPath
                val remote = streamUrl
                when {
                    playError != null -> Text(playError!!, color = Color(0xFFFFB4A8))
                    photo && path == null -> {
                        Text("正在从记录仪读取，准备预览… ${(progress * 100).toInt()}%", color = Color(0xFF9BB4C8))
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    }
                    photo && path != null -> LocalPhoto(path)
                    !photo && remote != null -> {
                        DisposableEffect(remote) {
                            DashcamRuntime.onlinePreviewActive = true
                            onDispose {
                                DashcamRuntime.onlinePreviewActive = false
                                DashcamLink.cancelActive()
                            }
                        }
                        CameraPicture(
                            url = remote,
                            onError = { message ->
                                streamUrl = null
                                playError = "在线播放失败，可关闭后重试或等待整包缓存：$message"
                            },
                            modifier = Modifier.fillMaxWidth().height(220.dp),
                            reportSilence = false,
                        )
                    }
                    path == null -> {
                        Text("正在从记录仪读取，准备预览… ${(progress * 100).toInt()}%", color = Color(0xFF9BB4C8))
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    }
                    else -> CameraPicture(
                        url = java.io.File(path).toURI().toString(),
                        onError = { playError = "播放失败：$it" },
                        modifier = Modifier.fillMaxWidth().height(220.dp),
                        reportSilence = false,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                model.cancelPreview()
                onDismiss()
            }) { Text("关闭") }
        },
        dismissButton = {
            TextButton(onClick = {
                model.cancelPreview()
                onDismiss()
            }) { Text("取消读取") }
        },
    )
}

@Composable
private fun LocalPhoto(path: String) {
    var bitmap by remember(path) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var error by remember(path) { mutableStateOf<String?>(null) }
    LaunchedEffect(path) {
        val file = java.io.File(path)
        val decoded = withContext(Dispatchers.IO) {
            runCatching { ThumbLoader.decodeFile(file) }
                .onFailure {
                    com.niasand.dashcamlite.protocol.DashcamLog.e("preview", "本地照片解码失败 $path bytes=${file.length()}", it)
                }
                .getOrNull()
        }
        if (decoded != null) {
            bitmap = decoded.asImageBitmap()
        } else {
            com.niasand.dashcamlite.protocol.DashcamLog.w("preview", "本地照片无法解码 $path bytes=${file.length()}")
            error = "照片无法解码"
        }
    }
    Box(Modifier.fillMaxWidth().height(220.dp), contentAlignment = Alignment.Center) {
        when {
            bitmap != null -> Image(
                bitmap!!,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            error != null -> Text(error!!, color = Color(0xFFFFB4A8))
            else -> Text("正在显示照片…", color = Color(0xFF9BB4C8))
        }
    }
}

@Composable
private fun SettingsScreen(state: UiState, model: DashcamViewModel, padding: PaddingValues) {
    var confirmFormat by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("设备与设置", color = Color.White, style = MaterialTheme.typography.titleLarge) }
        item { InfoCard(state) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = model::syncTime, enabled = state.connected) { Text("同步时间") }
                OutlinedButton(onClick = { confirmFormat = true }, enabled = state.connected) { Text("格式化存储卡") }
            }
        }
        items(state.settings) { item ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("${item.label}：${item.options.firstOrNull { it.id == item.value }?.label ?: item.value}")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        item.options.take(4).forEach { option ->
                            TextButton(onClick = { model.writeSetting(item, option.id) }) { Text(option.label) }
                        }
                    }
                }
            }
        }
        item {
            Text("日志上传 Webhook", color = Color.White, style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = state.webhookUrl,
                onValueChange = model::updateWebhookUrl,
                label = { Text("Webhook URL") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = model::persistWebhookUrl) { Text("保存地址") }
                OutlinedButton(onClick = model::clearWebhookSecret) { Text("清空密钥") }
            }
        }
        item { LogActions(state, model) }
        item {
            Text("关于", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            Text("只保留连接记录仪、预览、回放下载和设备设置。没有广告、账号、论坛和推送。", color = Color(0xFF9BB4C8))
            Text("© 2026 版权所有 yangzhiwei.727", color = Color(0xFFF2B544), modifier = Modifier.padding(top = 8.dp))
        }
    }
    if (confirmFormat) {
        AlertDialog(
            onDismissRequest = { confirmFormat = false },
            title = { Text("格式化存储卡") },
            text = { Text("这会清空记录仪存储卡上的录像和照片。确定继续？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmFormat = false
                    model.formatSd()
                }) { Text("格式化") }
            },
            dismissButton = { TextButton(onClick = { confirmFormat = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun LogActions(state: UiState, model: DashcamViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var show by remember { mutableStateOf(false) }
    var recentLog by remember { mutableStateOf("") }
    var showUpload by remember { mutableStateOf(false) }
    var uploadNote by remember { mutableStateOf("") }
    var secretDraft by remember { mutableStateOf("") }
    var localNote by remember { mutableStateOf("") }
    fun shareLog() {
        com.niasand.dashcamlite.protocol.DashcamLog.i("ui", "点击分享日志")
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { com.niasand.dashcamlite.log.AppLogStore.share(context) }.exceptionOrNull()
            }
            if (error != null) localNote = error.message ?: "分享失败"
        }
    }
    fun saveLog() {
        com.niasand.dashcamlite.protocol.DashcamLog.i("ui", "点击保存日志")
        scope.launch {
            localNote = withContext(Dispatchers.IO) {
                runCatching { "已保存到 ${com.niasand.dashcamlite.log.AppLogStore.saveToDownloads()}" }
                    .getOrElse { it.message ?: "保存失败" }
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("诊断日志", color = Color.White)
        Button(
            onClick = { showUpload = true },
            enabled = !state.logUploadBusy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (state.logUploadBusy) "正在上传日志…" else "一键上传日志")
        }
        val uploadMsg = state.logUploadMessage
        if (!uploadMsg.isNullOrBlank()) {
            Text(uploadMsg, color = Color(0xFF9BB4C8))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                scope.launch {
                    recentLog = withContext(Dispatchers.IO) {
                        com.niasand.dashcamlite.log.AppLogStore.recentText().ifBlank { "还没有日志" }
                    }
                    show = true
                }
            }) { Text("查看最近日志") }
            OutlinedButton(onClick = {
                com.niasand.dashcamlite.protocol.DashcamLog.i("ui", "点击清空日志")
                com.niasand.dashcamlite.log.AppLogStore.clear()
                localNote = "日志已清空"
            }) { Text("清空日志") }
        }
        if (localNote.isNotBlank()) Text(localNote, color = Color(0xFF9BB4C8))
    }
    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("最近日志") },
            text = { Text(recentLog.ifBlank { "还没有日志" }) },
            confirmButton = { TextButton(onClick = { show = false }) { Text("关闭") } },
        )
    }
    if (showUpload) {
        AlertDialog(
            onDismissRequest = { showUpload = false },
            title = { Text("一键上传日志") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("日志会经蜂窝网（若已连记录仪 Wi-Fi）直传 Webhook，不含 Wi-Fi 密码。", color = Color(0xFF9BB4C8))
                    OutlinedTextField(
                        value = uploadNote,
                        onValueChange = { uploadNote = it },
                        label = { Text("备注（可选）") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("需要本地副本时，可以分享或保存日志。", color = Color(0xFF9BB4C8))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            showUpload = false
                            shareLog()
                        }) { Text("分享日志") }
                        OutlinedButton(onClick = { saveLog() }) { Text("保存日志") }
                    }
                    if (localNote.isNotBlank()) Text(localNote, color = Color(0xFF9BB4C8))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showUpload = false
                    model.uploadLog(uploadNote)
                    uploadNote = ""
                }) { Text("上传") }
            },
            dismissButton = { TextButton(onClick = { showUpload = false }) { Text("取消") } },
        )
    }
    if (state.showWebhookSecretPrompt) {
        AlertDialog(
            onDismissRequest = model::dismissWebhookSecretPrompt,
            title = { Text("Webhook 密钥") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("密钥只保存在本机，不会写入应用安装包。", color = Color(0xFF9BB4C8))
                    OutlinedTextField(
                        value = secretDraft,
                        onValueChange = { secretDraft = it },
                        label = { Text("Bearer 密钥") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    model.saveWebhookSecret(secretDraft)
                    secretDraft = ""
                }) { Text("保存并上传") }
            },
            dismissButton = { TextButton(onClick = model::dismissWebhookSecretPrompt) { Text("取消") } },
        )
    }
}
