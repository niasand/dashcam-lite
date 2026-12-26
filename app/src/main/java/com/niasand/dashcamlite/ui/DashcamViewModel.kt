package com.niasand.dashcamlite.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.niasand.dashcamlite.net.WifiBinder
import com.niasand.dashcamlite.protocol.CameraHost
import com.niasand.dashcamlite.protocol.LiveAttempt
import com.niasand.dashcamlite.protocol.MediaFile
import com.niasand.dashcamlite.protocol.MediaKind
import com.niasand.dashcamlite.protocol.ProtocolDetector
import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.canOpenFilePreview
import com.niasand.dashcamlite.protocol.explainDownloadFailure
import com.niasand.dashcamlite.protocol.isUserCancelledTransfer
import com.niasand.dashcamlite.protocol.explainOperation
import com.niasand.dashcamlite.protocol.rethrowIfCancelled
import com.niasand.dashcamlite.protocol.runCatchingKeepCancel
import com.niasand.dashcamlite.protocol.SettingItem
import com.niasand.dashcamlite.service.ConnectionService
import com.niasand.dashcamlite.session.DashcamRuntime
import com.niasand.dashcamlite.session.GalleryStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class DownloadRow(val name: String, val progress: Float, val done: Boolean, val error: String?)

data class UiState(
    val connected: Boolean = false,
    val status: String = "未连接。请先把手机连到记录仪热点，再点连接。",
    val vendor: String = "",
    val firmware: String = "",
    val sd: String = "",
    val recording: Boolean = false,
    val host: String = "192.168.1.254",
    val ssid: String = "",
    val password: String = "12345678",
    val kind: MediaKind = MediaKind.NORMAL,
    val files: List<MediaFile> = emptyList(),
    val selected: Set<String> = emptySet(),
    val downloads: List<DownloadRow> = emptyList(),
    val settings: List<SettingItem> = emptyList(),
    val busy: Boolean = false,
    val liveUrl: String = "",
    val liveAttempts: List<LiveAttempt> = emptyList(),
    val liveIndex: Int = 0,
    val liveGeneration: Int = 0,
    val previewError: String? = null,
    val openFile: MediaFile? = null,
    val fileViewMode: FileViewMode = FileViewMode.PREVIEW,
    val webhookUrl: String = com.niasand.dashcamlite.log.WebhookLogSettings.DEFAULT_WEBHOOK_URL,
    val logUploadBusy: Boolean = false,
    val logUploadMessage: String? = null,
    val showWebhookSecretPrompt: Boolean = false,
    val pendingLogUploadNote: String = "",
)

class DashcamViewModel : ViewModel() {
    var state by mutableStateOf(UiState())
        private set
    private lateinit var wifi: WifiBinder
    private lateinit var gallery: GalleryStore
    private lateinit var app: Context
    private lateinit var viewModes: FileViewModeStore
    private lateinit var webhookSettings: com.niasand.dashcamlite.log.WebhookLogSettings
    private val scopeJob = SupervisorJob()
    private val connectGeneration = AtomicInteger(0)
    private val disconnecting = AtomicBoolean(false)
    private val filesTabEpoch = AtomicInteger(0)
    private var leaveFilesResumeJob: Job? = null
    @Volatile var currentMainTab: String = "连接"
    private val scope = CoroutineScope(
        scopeJob + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error ->
            com.niasand.dashcamlite.protocol.DashcamLog.e("coroutine", "未捕获异常", error)
            com.niasand.dashcamlite.protocol.DashcamLog.flush()
        },
    )

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }

    private fun crumb(text: String) {
        com.niasand.dashcamlite.protocol.DashcamLog.i("ui", text)
    }

    fun attach(context: Context) {
        if (this::app.isInitialized) return
        app = context.applicationContext
        wifi = WifiBinder(app)
        gallery = GalleryStore(app)
        viewModes = FileViewModeStore(app)
        webhookSettings = com.niasand.dashcamlite.log.WebhookLogSettings(app)
        state = state.copy(webhookUrl = webhookSettings.webhookUrl())
        DashcamRuntime.beforeLink = { wifi.reclaim() }
        DashcamRuntime.localIp = { wifi.localIpv4() }
        DashcamRuntime.onSessionLost = { reason ->
            scope.launch {
                withContext(Dispatchers.IO) { runCatchingKeepCancel { DashcamRuntime.disconnect(sendResume = false) } }
                wifi.release("session-lost")
                ConnectionService.stop(app)
                state = state.copy(connected = false, liveUrl = "", previewError = null, status = reason)
            }
        }
        com.niasand.dashcamlite.log.AppLogStore.snapshot = { exportSnapshot() }
        scope.launch {
            viewModes.mode.collect { mode ->
                state = state.copy(fileViewMode = mode)
            }
        }
    }

    fun setFileViewMode(mode: FileViewMode) {
        crumb("切换文件显示 ${if (mode == FileViewMode.PREVIEW) "预览" else "列表"}")
        if (state.fileViewMode == mode) return
        state = state.copy(fileViewMode = mode)
        scope.launch { viewModes.set(mode) }
    }

    fun onPermissions(result: Map<String, Boolean>) {
        result.forEach { (name, granted) ->
            com.niasand.dashcamlite.protocol.DashcamLog.i("perm", "$name ${if (granted) "已授予" else "已拒绝"}")
        }
        val denied = result.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            state = state.copy(status = "部分权限未授予，仍可在已连接热点后尝试绑定网络。")
        }
    }

    fun updateHost(value: String) { state = state.copy(host = value) }
    fun updateSsid(value: String) { state = state.copy(ssid = value) }
    fun updatePassword(value: String) { state = state.copy(password = value) }

    fun connect(useSpecifier: Boolean) {
        if (state.host.trim().isBlank()) {
            state = state.copy(status = "请先填写记录仪 IP（Novatek 常见为 192.168.1.254）。")
            return
        }
        val generation = connectGeneration.incrementAndGet()
        state = state.copy(busy = true, status = "正在绑定记录仪网络…")
        val ready: (String?) -> Unit = ready@{ gateway ->
            if (generation != connectGeneration.get()) {
                com.niasand.dashcamlite.protocol.DashcamLog.i("session", "忽略过期的 onReady gateway=$gateway")
                return@ready
            }
            if (!DashcamLink.bound()) {
                state = state.copy(busy = false, connected = false, status = "没有绑到记录仪 Wi-Fi。请确认手机连的是记录仪热点。")
            } else {
                val (boundGateway, own) = wifi.boundEndpoint()
                val host = CameraHost.pick(boundGateway ?: gateway, own, state.host)
                handshake(host, generation)
            }
        }
        val lost: (String) -> Unit = lost@{ message ->
            if (generation != connectGeneration.get()) return@lost
            state = state.copy(busy = false, connected = false, status = message)
        }
        wifi.rememberTarget(state.host, state.ssid)
        com.niasand.dashcamlite.protocol.DashcamLog.i("ui", "用户点击连接 specifier=$useSpecifier host=${state.host} ssid=${state.ssid}")
        if (useSpecifier && state.ssid.isNotBlank()) {
            wifi.requestSsid(state.ssid, state.password, ready, lost)
        } else {
            wifi.bindExistingWifi(ready, lost)
        }
    }

    private fun handshake(host: String, generation: Int) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel { DashcamRuntime.connect(host) }
            }
            if (generation != connectGeneration.get()) return@launch
            result.onSuccess { info ->
                ConnectionService.start(app)
                state = state.copy(
                    busy = false,
                    connected = true,
                    status = "已连接 ${info.vendor}",
                    vendor = info.vendor,
                    firmware = info.firmware,
                    sd = "${info.sdStatusText}${info.freeBytes?.let { " · 剩余 ${it / 1024 / 1024} MB" } ?: ""}",
                    recording = info.recording,
                    host = info.host,
                    liveAttempts = emptyList(),
                    liveIndex = 0,
                    liveGeneration = state.liveGeneration + 1,
                    liveUrl = "",
                    previewError = null,
                )
            }.onFailure {
                com.niasand.dashcamlite.protocol.DashcamLog.e("session", "连接失败 $host", it)
                com.niasand.dashcamlite.protocol.DashcamLog.flush()
                state = state.copy(busy = false, connected = false, status = it.message ?: "连接失败")
            }
        }
    }

    fun disconnect() {
        if (!disconnecting.compareAndSet(false, true)) {
            com.niasand.dashcamlite.protocol.DashcamLog.i("ui", "忽略重复的断开请求")
            return
        }
        connectGeneration.incrementAndGet()
        crumb("断开连接")
        scope.launch {
            try {
                DashcamRuntime.cancelTransfer()
                withContext(Dispatchers.IO) {
                    wifi.hold()
                    DashcamRuntime.disconnect(sendResume = true)
                }
                wifi.release("user")
                ConnectionService.stop(app)
                state = UiState(
                    host = state.host,
                    ssid = state.ssid,
                    password = state.password,
                    status = "已断开，并已请求记录仪恢复录像。",
                )
            } finally {
                disconnecting.set(false)
            }
        }
    }

    fun onMainTabSelected(previousLabel: String, tabLabel: String, fromPreview: Boolean = false) {
        currentMainTab = tabLabel
        com.niasand.dashcamlite.protocol.DashcamLog.i("ui", "切页 $previousLabel -> $tabLabel")
        when {
            tabLabel == "文件" -> enterFilesTab(fromPreview)
            previousLabel == "文件" && tabLabel != "文件" && tabLabel != "预览" -> leaveFilesTab(tabLabel)
            previousLabel == "预览" && tabLabel != "预览" -> leavePreview(tabLabel)
        }
        if (tabLabel == "预览") openPreview()
        if (tabLabel == "设置") loadSettings()
    }

    private fun enterFilesTab(fromPreview: Boolean = false) {
        filesTabEpoch.incrementAndGet()
        leaveFilesResumeJob?.cancel()
        leaveFilesResumeJob = null
        ThumbLoader.cancelRemoteLoads()
        loadFiles(state.kind, fromPreview = fromPreview)
    }

    private fun leaveFilesTab(destination: String) {
        currentMainTab = destination
        scheduleResumeAfterFiles()
    }

    private fun scheduleResumeAfterFiles() {
        if (!state.connected) return
        val epochAtSchedule = filesTabEpoch.get()
        leaveFilesResumeJob?.cancel()
        leaveFilesResumeJob = scope.launch {
            withContext(Dispatchers.IO) {
                runCatchingKeepCancel {
                    DashcamRuntime.resumeAfterFilesIf {
                        mayResumeAfterLeavingFiles(epochAtSchedule)
                    }
                }
            }
            if (!isActive) return@launch
            val recording = withContext(Dispatchers.IO) { DashcamRuntime.recordingNow() }
            state = state.copy(
                recording = recording ?: (mayResumeAfterLeavingFiles(epochAtSchedule) && state.connected),
            )
        }
    }

    private fun mayResumeAfterLeavingFiles(epochAtSchedule: Int): Boolean {
        if (filesTabEpoch.get() != epochAtSchedule) return false
        if (currentMainTab == "文件") return false
        if (DashcamRuntime.transferOwner != com.niasand.dashcamlite.session.TransferOwner.NONE) return false
        if (state.busy) return false
        if (DashcamRuntime.disconnecting) return false
        return true
    }

    fun loadFiles(kind: MediaKind, fromPreview: Boolean = false) {
        crumb("读取文件列表 $kind")
        ThumbLoader.cancelRemoteLoads()
        if (!state.connected) {
            state = state.copy(kind = kind, files = emptyList(), status = "未连接，文件列表为空。")
            return
        }
        state = state.copy(busy = true, kind = kind, liveUrl = if (fromPreview) "" else state.liveUrl)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel {
                    DashcamRuntime.withCamera {
                        if (fromPreview) {
                            com.niasand.dashcamlite.protocol.DashcamLog.i("live", "从预览进入文件，关闭直播并切回放，不恢复录像")
                        }
                        DashcamRuntime.enterPlaybackHolding()
                        DashcamRuntime.refreshFiles(kind)
                    }
                }
            }
            result.onSuccess { files ->
                val note = if (files.isEmpty()) {
                    "已连接 ${state.vendor} @ ${state.host}，这一类文件是空的。换「普通 / 紧急 / 照片」再试。"
                } else {
                    "共 ${files.size} 个文件（${state.vendor} @ ${state.host}）"
                }
                state = state.copy(busy = false, files = files, selected = emptySet(), status = note, recording = false)
            }.onFailure {
                com.niasand.dashcamlite.protocol.DashcamLog.e("files", "读取文件列表失败 $kind", it)
                com.niasand.dashcamlite.protocol.DashcamLog.flush()
                state = state.copy(
                    busy = false,
                    status = explainOperation(
                        "读取文件",
                        state.vendor.ifBlank { "未知" },
                        state.host,
                        it,
                        DashcamLink.bound(),
                    ),
                )
            }
        }
    }

    fun toggle(file: MediaFile) {
        val next = state.selected.toMutableSet()
        if (!next.add(file.url)) next.remove(file.url)
        state = state.copy(selected = next)
    }

    fun downloadSelected() {
        val chosen = state.files.filter { it.url in state.selected }
        if (chosen.isEmpty()) return
        ThumbLoader.cancelRemoteLoads()
        crumb("开始下载 ${chosen.size} 个文件")
        scope.launch {
            val rows = chosen.map { DownloadRow(it.name, 0f, false, null) }.toMutableList()
            state = state.copy(downloads = rows, busy = true)
            chosen.forEachIndexed { index, file ->
                val result = withContext(Dispatchers.IO) {
                    try {
                        val cache = java.io.File(app.cacheDir, "downloads")
                        val partial = java.io.File(cache, "${file.name.hashCode()}.part")
                        DashcamRuntime.transferOwner = com.niasand.dashcamlite.session.TransferOwner.DOWNLOAD
                        try {
                            var lastUi = 0L
                            DashcamRuntime.preparePlaybackForTransfer()
                            DashcamRuntime.fetchToFile(file, partial) { done, total ->
                                val now = System.currentTimeMillis()
                                if (now - lastUi < 200 && (total <= 0L || done < total)) return@fetchToFile
                                lastUi = now
                                val progress = com.niasand.dashcamlite.protocol.downloadProgress(done, total, file.size)
                                scope.launch(Dispatchers.Main) {
                                    rows[index] = rows[index].copy(progress = progress)
                                    state = state.copy(downloads = rows.toList())
                                }
                            }
                            if (!com.niasand.dashcamlite.protocol.downloadComplete(partial.length(), -1L, file.size)) {
                                error("下载不完整 ${file.name} 实际=${partial.length()} 列表=${file.size}")
                            }
                            com.niasand.dashcamlite.protocol.DashcamLog.i(
                                "download",
                                "字节数核对 ${file.name} 实际=${partial.length()} 列表=${file.size}",
                            )
                            val previewDir = java.io.File(app.cacheDir, "preview")
                            previewDir.mkdirs()
                            val ext = file.name.substringAfterLast('.', "bin").ifBlank { "bin" }
                            partial.copyTo(java.io.File(previewDir, "${file.url.hashCode()}.$ext"), overwrite = true)
                            com.niasand.dashcamlite.protocol.PreviewCache.trim(previewDir)
                            gallery.publish(file, partial)
                        } finally {
                            DashcamRuntime.transferOwner = com.niasand.dashcamlite.session.TransferOwner.NONE
                        }
                        Result.success(Unit)
                    } catch (error: Throwable) {
                        rethrowIfCancelled(error)
                        runCatching { java.io.File(java.io.File(app.cacheDir, "downloads"), "${file.name.hashCode()}.part").delete() }
                        if (isUserCancelledTransfer(error)) {
                            com.niasand.dashcamlite.protocol.DashcamLog.i("download", "用户取消 ${file.name}")
                        } else {
                            com.niasand.dashcamlite.protocol.DashcamLog.e("download", "下载失败 ${file.name}", error)
                            com.niasand.dashcamlite.protocol.DashcamLog.flush()
                        }
                        Result.failure(error)
                    }
                }
                rows[index] = if (result.isSuccess) {
                    rows[index].copy(progress = 1f, done = true, error = null)
                } else {
                    val err = result.exceptionOrNull()
                    if (err != null && isUserCancelledTransfer(err)) {
                        rows[index].copy(progress = rows[index].progress, done = false, error = null)
                    } else {
                        rows[index].copy(
                            error = explainDownloadFailure(
                                state.vendor.ifBlank { "未知" },
                                state.host,
                                file.name,
                                err ?: IllegalStateException("未知错误"),
                                DashcamLink.bound(),
                            ),
                        )
                    }
                }
                state = state.copy(downloads = rows.toList())
            }
            val failed = rows.count { it.error != null }
            val cancelled = rows.any { !it.done && it.error == null && it.progress > 0f && it.progress < 1f }
            state = state.copy(
                busy = false,
                status = when {
                    failed > 0 -> "有 $failed 个文件没下下来，原因写在文件名下面。"
                    cancelled -> "已取消当前传输。"
                    else -> "下载结束。视频在相册 Movies/DashcamLite，照片在 Pictures/DashcamLite。"
                },
            )
        }
    }

    fun deleteSelected() {
        val chosen = state.files.filter { it.url in state.selected }
        crumb("删除 ${chosen.size} 个文件")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel {
                    DashcamRuntime.withCamera {
                        chosen.forEach { file ->
                            DashcamRuntime.client?.delete(file) ?: error("尚未连接记录仪")
                        }
                    }
                }
            }
            result.onFailure {
                state = state.copy(
                    status = explainOperation("删除", state.vendor.ifBlank { "未知" }, state.host, it, DashcamLink.bound()),
                )
            }
            if (result.isSuccess) loadFiles(state.kind)
        }
    }

    fun toggleRecord() {
        crumb(if (state.recording) "点击停止录像" else "点击开始录像")
        scope.launch {
            val start = !state.recording
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel {
                    if (start) DashcamRuntime.startRecording() else DashcamRuntime.stopRecording()
                }
            }
            state = if (result.isSuccess) {
                state.copy(recording = start, status = if (start) "已开始录像" else "已停止录像")
            } else {
                com.niasand.dashcamlite.protocol.DashcamLog.e(
                    "record",
                    if (start) "开始录像失败" else "停止录像失败",
                    result.exceptionOrNull(),
                )
                com.niasand.dashcamlite.protocol.DashcamLog.flush()
                state.copy(
                    status = explainOperation(
                        if (start) "开始录像" else "停止录像",
                        state.vendor.ifBlank { "未知" },
                        state.host,
                        result.exceptionOrNull() ?: IllegalStateException("录像指令失败"),
                        DashcamLink.bound(),
                    ),
                )
            }
        }
    }

    fun syncTime() {
        crumb("同步时间")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel { DashcamRuntime.withCamera { DashcamRuntime.client?.syncTime() ?: error("尚未连接记录仪") } }
            }
            if (result.isFailure) {
                com.niasand.dashcamlite.protocol.DashcamLog.e("settings", "校时失败", result.exceptionOrNull())
                com.niasand.dashcamlite.protocol.DashcamLog.flush()
            }
            state = state.copy(
                status = if (result.isSuccess) "时间已同步" else explainOperation(
                    "校时", state.vendor.ifBlank { "未知" }, state.host,
                    result.exceptionOrNull() ?: IllegalStateException("校时失败"), DashcamLink.bound(),
                ),
            )
        }
    }

    fun formatSd() {
        crumb("格式化存储卡")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel { DashcamRuntime.withCamera { DashcamRuntime.client?.formatSd() ?: error("尚未连接记录仪") } }
            }
            if (result.isFailure) {
                com.niasand.dashcamlite.protocol.DashcamLog.e("settings", "格式化失败", result.exceptionOrNull())
                com.niasand.dashcamlite.protocol.DashcamLog.flush()
            }
            state = state.copy(
                status = if (result.isSuccess) "已发送格式化指令" else explainOperation(
                    "格式化", state.vendor.ifBlank { "未知" }, state.host,
                    result.exceptionOrNull() ?: IllegalStateException("格式化失败"), DashcamLink.bound(),
                ),
            )
        }
    }

    fun loadSettings() {
        if (!state.connected) return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel { DashcamRuntime.withCamera { DashcamRuntime.readSettings() } }
            }
            result.onSuccess { state = state.copy(settings = it) }
            result.onFailure {
                state = state.copy(
                    status = explainOperation("读取设置", state.vendor.ifBlank { "未知" }, state.host, it, DashcamLink.bound()),
                )
            }
        }
    }

    fun writeSetting(item: SettingItem, optionId: String) {
        crumb("修改设置 ${item.label} -> $optionId")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingKeepCancel {
                    DashcamRuntime.withCamera {
                        DashcamRuntime.client?.writeSetting(item, optionId) ?: error("尚未连接记录仪")
                    }
                }
            }
            result.onFailure {
                com.niasand.dashcamlite.protocol.DashcamLog.e("settings", "写设置失败 ${item.label}", it)
                com.niasand.dashcamlite.protocol.DashcamLog.flush()
                state = state.copy(
                    status = explainOperation("写设置", state.vendor.ifBlank { "未知" }, state.host, it, DashcamLink.bound()),
                )
            }
            if (result.isSuccess) loadSettings()
        }
    }

    fun openPreview() {
        ThumbLoader.cancelRemoteLoads()
        crumb("打开或重试实时画面")
        if (!state.connected) {
            state = state.copy(previewError = "还没有连接记录仪，实时画面无法打开。")
            return
        }
        liveRestarted = false
        state = state.copy(status = "正在让记录仪打开直播…", previewError = null, liveUrl = "")
        scope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatchingKeepCancel {
                    wifi.hold()
                    val attempts = DashcamRuntime.openLive()
                    attempts to DashcamRuntime.recordingNow()
                }
            }
            val attempts = prepared.getOrNull()?.first.orEmpty()
            val first = attempts.firstOrNull()
            state = if (prepared.isFailure || first == null) {
                state.copy(
                    previewError = explainOperation(
                        "打开预览",
                        state.vendor.ifBlank { "未知" },
                        state.host,
                        prepared.exceptionOrNull() ?: IllegalStateException("没有可用的画面地址"),
                        DashcamLink.bound(),
                    ),
                    liveAttempts = attempts,
                    liveUrl = "",
                )
            } else {
                state.copy(
                    previewError = null,
                    liveAttempts = attempts,
                    liveIndex = 0,
                    liveGeneration = state.liveGeneration + 1,
                    liveUrl = first.url,
                    recording = prepared.getOrNull()?.second ?: !DashcamRuntime.userStopped,
                    status = "正在打开 ${first.url.substringBefore('?')}",
                )
            }
        }
    }

    private var liveRestarted = false

    fun previewFailed(message: String) {
        val current = state.liveAttempts.getOrNull(state.liveIndex)?.url ?: state.liveUrl
        if (!liveRestarted && (message.contains("PLAY 404") || message.contains("404"))) {
            liveRestarted = true
            com.niasand.dashcamlite.protocol.DashcamLog.w("live", "PLAY 404，重新打开直播后再试 $current")
            scope.launch {
                withContext(Dispatchers.IO) { runCatchingKeepCancel { DashcamRuntime.restartLiveView() } }
                state = state.copy(
                    liveGeneration = state.liveGeneration + 1,
                    previewError = null,
                    status = "记录仪拒绝了播放，正在重新打开直播",
                )
            }
            return
        }
        val next = state.liveIndex + 1
        val attempt = state.liveAttempts.getOrNull(next)
        com.niasand.dashcamlite.protocol.DashcamLog.w(
            "live",
            "预览失败 $current 原因=$message 下一路=${attempt?.url ?: "没有更多地址"}",
        )
        if (attempt != null) {
            state = state.copy(
                liveIndex = next,
                liveGeneration = state.liveGeneration + 1,
                liveUrl = attempt.url,
                previewError = null,
                status = "这一路没有画面，改试 ${attempt.url.substringAfter("://").substringBefore('/')}",
            )
        } else {
            com.niasand.dashcamlite.protocol.DashcamLog.flush()
            state = state.copy(
                previewError = "实时画面打不开（${state.vendor} @ ${state.host}）：$message",
            )
        }
    }

    fun showFile(file: MediaFile?) {
        if (file != null && !canOpenFilePreview(state.busy)) {
            state = state.copy(status = "正在下载，请等当前传输结束后再预览文件。")
            return
        }
        if (file != null) crumb("打开文件 ${file.name} 大小=${file.size}")
        state = state.copy(openFile = file)
    }

    /** 联咏录像优先 HTTP 边下边播；整包下载作为后备。 */
    fun previewStreamUrl(file: MediaFile): String? {
        if (state.vendor !in setOf("novatek", "ark")) return null
        val name = file.name
        if (!name.endsWith(".ts", true) && !name.endsWith(".mov", true) && !name.endsWith(".mp4", true)) {
            return null
        }
        return file.url
    }

    suspend fun stageForPreview(file: MediaFile, onProgress: (Float) -> Unit): String = withContext(Dispatchers.IO) {
        val ext = file.name.substringAfterLast('.', "bin").ifBlank { "bin" }
        val dir = File(app.cacheDir, "preview")
        dir.mkdirs()
        com.niasand.dashcamlite.protocol.PreviewCache.trim(dir)
        val dest = File(dir, "${file.url.hashCode()}.$ext")
        com.niasand.dashcamlite.protocol.DashcamLog.i("preview", "开始准备 ${file.name} 列表大小=${file.size}")
        val complete = dest.exists() && file.size > 0 && dest.length() == file.size
        if (!complete) {
            ThumbLoader.cancelRemoteLoads()
            DashcamRuntime.transferOwner = com.niasand.dashcamlite.session.TransferOwner.PREVIEW
            try {
                var lastUi = 0L
                DashcamRuntime.preparePlaybackForTransfer()
                DashcamRuntime.fetchToFile(file, dest) { done, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastUi < 200 && (total <= 0L || done < total)) return@fetchToFile
                        lastUi = now
                        val progress = com.niasand.dashcamlite.protocol.downloadProgress(done, total, file.size)
                        scope.launch(Dispatchers.Main) { onProgress(progress) }
                    }
            } catch (error: Throwable) {
                dest.delete()
                throw error
            } finally {
                DashcamRuntime.transferOwner = com.niasand.dashcamlite.session.TransferOwner.NONE
            }
        }
        if (!com.niasand.dashcamlite.protocol.downloadComplete(dest.length(), -1L, file.size)) {
            dest.delete()
            error("预览文件不完整 ${file.name} 实际=${dest.length()} 列表=${file.size}")
        }
        com.niasand.dashcamlite.protocol.DashcamLog.i("preview", "准备完成 ${file.name} 本地大小=${dest.length()}")
        dest.absolutePath
    }

    fun leavePreview(destination: String) {
        if (!state.connected) return
        val resume = com.niasand.dashcamlite.protocol.shouldResumeAfterPreview(destination, DashcamRuntime.userStopped)
        DashcamLink.cancelActive()
        DashcamRuntime.onlinePreviewActive = false
        scope.launch {
            withContext(Dispatchers.IO) { runCatchingKeepCancel { DashcamRuntime.leavePreview(resume) } }
            val recording = withContext(Dispatchers.IO) { DashcamRuntime.recordingNow() }
            state = state.copy(
                liveUrl = "",
                recording = recording ?: (resume && state.connected),
            )
        }
    }

    fun cancelTransfer() {
        crumb("取消当前传输")
        DashcamRuntime.cancelTransfer()
        state = state.copy(status = "已取消当前传输")
    }

    fun cancelPreview() {
        crumb("取消文件预览读取")
        DashcamRuntime.cancelPreviewTransfer()
    }

    private fun exportSnapshot(): String {
        val (gateway, own) = if (this::wifi.isInitialized) wifi.boundEndpoint() else null to emptyList()
        val free = app.filesDir.usableSpace
        return com.niasand.dashcamlite.protocol.formatExportSnapshot(
            versionName = com.niasand.dashcamlite.BuildConfig.VERSION_NAME,
            versionCode = com.niasand.dashcamlite.BuildConfig.VERSION_CODE,
            model = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
            android = android.os.Build.VERSION.RELEASE,
            freeBytes = free,
            gateway = gateway.orEmpty(),
            localIp = own.firstOrNull().orEmpty(),
            ssid = if (this::wifi.isInitialized) wifi.currentSsidForLog() else "",
            bound = DashcamLink.bound(),
            vendor = state.vendor,
            firmware = state.firmware,
        )
    }

    fun updateWebhookUrl(value: String) {
        state = state.copy(webhookUrl = value)
    }

    fun persistWebhookUrl() {
        webhookSettings.setWebhookUrl(state.webhookUrl)
        state = state.copy(status = "Webhook 地址已保存")
    }

    fun clearWebhookSecret() {
        webhookSettings.clearSecret()
        state = state.copy(status = "Webhook 密钥已清空")
    }

    fun saveWebhookSecret(secret: String) {
        webhookSettings.setBearerSecret(secret)
        val note = state.pendingLogUploadNote
        state = state.copy(showWebhookSecretPrompt = false, pendingLogUploadNote = "")
        uploadLog(note, secretOverride = secret)
    }

    fun dismissWebhookSecretPrompt() {
        state = state.copy(showWebhookSecretPrompt = false, pendingLogUploadNote = "")
    }

    fun uploadLog(note: String = "", secretOverride: String? = null) {
        crumb("一键上传日志")
        if (secretOverride == null && com.niasand.dashcamlite.protocol.webhookSecretMissing(webhookSettings.bearerSecret())) {
            state = state.copy(
                showWebhookSecretPrompt = true,
                pendingLogUploadNote = note,
                logUploadMessage = null,
            )
            return
        }
        val urlProblem = com.niasand.dashcamlite.protocol.webhookUrlProblem(webhookSettings.webhookUrl())
        if (urlProblem != null) {
            state = state.copy(logUploadBusy = false, logUploadMessage = urlProblem, status = urlProblem)
            return
        }
        scope.launch {
            state = state.copy(logUploadBusy = true, logUploadMessage = "正在上传日志…")
            try {
                val result = withContext(Dispatchers.IO) {
                    com.niasand.dashcamlite.log.LogWebhookUploader(app).upload(note, secretOverride)
                }
                when (result) {
                    is com.niasand.dashcamlite.log.LogUploadResult.Success -> state = state.copy(
                        logUploadMessage = result.message,
                        status = result.message,
                    )
                    is com.niasand.dashcamlite.log.LogUploadResult.NeedSecret -> state = state.copy(
                        showWebhookSecretPrompt = true,
                        pendingLogUploadNote = note,
                        logUploadMessage = result.message,
                    )
                    is com.niasand.dashcamlite.log.LogUploadResult.Failure -> state = state.copy(
                        logUploadMessage = result.message,
                        status = result.message,
                    )
                }
            } catch (error: Throwable) {
                rethrowIfCancelled(error)
                val message = error.message ?: "上传失败"
                state = state.copy(logUploadMessage = message, status = message)
            } finally {
                state = state.copy(logUploadBusy = false)
            }
        }
    }

    fun hintForSsid(ssid: String): String = when {
        ssid.isBlank() -> "常见热点名包含 CARDV、DVR、Papago"
        ProtocolDetector.looksLikeDashcam(ssid) -> "这个名称很像记录仪热点"
        else -> "名称不像常见记录仪热点，仍可以手动填写 IP 连接"
    }
}
