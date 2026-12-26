package com.niasand.dashcamlite.session

import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.DownloadUrls
import com.niasand.dashcamlite.protocol.DashcamClient
import com.niasand.dashcamlite.protocol.FileDownloader
import com.niasand.dashcamlite.protocol.DeviceInfo
import com.niasand.dashcamlite.protocol.JieliClient
import com.niasand.dashcamlite.protocol.MediaFile
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.HisiliconClient
import com.niasand.dashcamlite.protocol.allowAutoResume
import com.niasand.dashcamlite.protocol.runCatchingKeepCancel
import com.niasand.dashcamlite.protocol.shouldDeferRecordingResume
import com.niasand.dashcamlite.protocol.shouldSkipHeartbeat
import com.niasand.dashcamlite.protocol.LiveAttempt
import com.niasand.dashcamlite.protocol.LiveCatalog
import com.niasand.dashcamlite.protocol.LiveFormat
import com.niasand.dashcamlite.protocol.MediaKind
import com.niasand.dashcamlite.protocol.NovatekClient
import com.niasand.dashcamlite.protocol.ProtocolDetector
import com.niasand.dashcamlite.protocol.SettingItem
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * 连接会话。心跳间隔对齐 NovaHeartBeatKit 默认 5000ms。
 * 退到后台、断开、任务被划掉时调用 resumeRecording，顺序与原版
 * DrCallbackImpl.startRecord 相同：先切回录像模式，再打开录像。
 */
object DashcamRuntime {
    @Volatile var client: DashcamClient? = null
        private set
    @Volatile var info: DeviceInfo? = null
        private set
    @Volatile var message: String = "未连接"
    @Volatile var files: List<MediaFile> = emptyList()
    @Volatile var settings: List<SettingItem> = emptyList()
    @Volatile var inPlayback: Boolean = false
    @Volatile var userStopped: Boolean = false
        private set

    /** 每次占用记录仪前再绑一次 Wi-Fi。由界面在 attach 时装上。 */
    var beforeLink: () -> Unit = {}
    var localIp: () -> String = { "" }
    var onSessionLost: (String) -> Unit = {}
    @Volatile var transferOwner: TransferOwner = TransferOwner.NONE
    @Volatile var onlinePreviewActive: Boolean = false
    @Volatile var disconnecting: Boolean = false

    fun cameraTransferBusy(): Boolean =
        transferOwner != TransferOwner.NONE || onlinePreviewActive

    private val heartbeat = AtomicBoolean(false)
    private val pauseHeartbeat = AtomicBoolean(false)
    private val pauseDepth = AtomicInteger(0)
    private val link = ReentrantLock()
    private var heartbeatThread: Thread? = null
    private var notifySocket: Socket? = null
    private var notifyThread: Thread? = null
    private val notifyGate = com.niasand.dashcamlite.protocol.NotifyGate()
    private val resumed = AtomicBoolean(false)
    private val lock = Any()
    private val connectMutex = Any()
    private val heartbeatFails = AtomicInteger(0)

    fun connect(host: String): DeviceInfo = synchronized(connectMutex) {
        disconnect(sendResume = false)
        DashcamLog.beginSession()
        DashcamLog.i("session", "新会话开始")
        val http = DashcamLink.transport()
        DashcamLog.i("session", "开始探测 $host bound=${DashcamLink.current()}")
        val found = ProtocolDetector.detect(host, http)
            ?: error("在 $host 上没有识别到记录仪。请确认手机已连上记录仪热点。")
        if (found is HisiliconClient) found.localIp = localIp().ifBlank { "0.0.0.0" }
        if (found is JieliClient) {
            found.socketBinder = { socket -> DashcamLink.current()?.bindSocket(socket) }
        }
        DashcamLog.i("session", "识别为 ${found.vendor}，开始握手")
        val device = found.handshake()
        DashcamLog.i("session", "握手完成 vendor=${device.vendor} fw=${device.firmware} recording=${device.recording} sd=${device.sdStatusText}")
        synchronized(lock) {
            client = found
            info = device
            message = "已连接 ${device.vendor} @ ${device.host}"
            resumed.set(false)
            inPlayback = false
        }
        startHeartbeat()
        if (found is NovatekClient) startNotifySocket(found.host.substringBefore(':'))
        device
    }

    fun refreshFiles(kind: MediaKind): List<MediaFile> {
        val list = requireClient().listFiles(kind)
        files = list
        return list
    }

    /**
     * 打开直播推流，再决定先播哪一路。
     * 播放器要等这条命令完成后再创建，否则第一路 RTSP 在推流开始前就连上，画面是黑的，
     * 而且地址没变时播放器不会重开。
     */
    fun openLive(): List<LiveAttempt> = withCamera {
        val current = requireClient()
        current.openLiveView()
        // 预览期间不发 2001。这台固件一开始录像，RTSP PLAY 就回 404，解码器起来了也没有画面。
        // 离开预览、退后台或断开时再恢复录像。
        DashcamLog.i("live", "预览期间保持直播，离开预览后再恢复录像 userStopped=$userStopped")
        inPlayback = false
        val formatResult = runCatching { current.liveFormat() }
        val format = formatResult.getOrNull()
        if (formatResult.isFailure) {
            DashcamLog.w("live", "读取直播格式失败 ${formatResult.exceptionOrNull()?.message}")
        } else {
            DashcamLog.i("live", "直播格式 ${format ?: "未知"}")
        }
        val link = current.liveLink()
        if (!link.isNullOrBlank()) DashcamLog.i("live", "cmd=2019 给出地址 $link")
        val hostOnly = current.host.substringBefore(':')
        val portOpen = when {
            !link.isNullOrBlank() && link.startsWith("rtsp", true) -> true
            format == LiveFormat.RTSP -> true
            format == LiveFormat.MJPEG -> false
            else -> {
                val probed = rtspReachable(hostOnly)
                DashcamLog.i("live", "554 探测 $hostOnly 打开=$probed")
                probed
            }
        }
        val attempts = LiveCatalog.attempts(current.vendor, current.host, portOpen, format, link)
        DashcamLog.i("live", "候选流 " + attempts.joinToString { "${it.url} tcp=${it.rtpOverTcp}" })
        attempts
    }

    /**
     * 记录仪通常只处理一个 HTTP 请求。指令、下载、缩略图和心跳都走这把锁。
     * 心跳拿不到锁就跳过，不再和下载并行把两边都拖到超时。
     */
    fun <T> withCamera(block: () -> T): T {
        if (disconnecting) error("正在断开连接")
        beforeLink()
        val waitAt = System.currentTimeMillis()
        val lockedHere = !link.isHeldByCurrentThread
        if (lockedHere) link.lock()
        val waited = System.currentTimeMillis() - waitAt
        if (waited > 20) DashcamLog.i("lock", "等到连接锁", waited)
        pauseDepth.incrementAndGet()
        pauseHeartbeat.set(true)
        try {
            return block()
        } finally {
            if (pauseDepth.decrementAndGet() == 0) pauseHeartbeat.set(false)
            if (lockedHere) link.unlock()
        }
    }

    fun stopRecording() {
        withCamera {
            requireClient().stopRecord()
            userStopped = true
            DashcamLog.i("record", "手动停止录像")
        }
    }

    fun leavePreview(resume: Boolean) {
        withCamera {
            val current = client ?: return@withCamera
            current.closeLiveView()
            if (resume && allowAutoResume(userStopped)) {
                DashcamLog.i("live", "离开预览，恢复录像")
                current.resumeRecording()
                inPlayback = false
                resumed.set(true)
            } else {
                DashcamLog.i("live", "离开预览，不恢复录像 resume=$resume userStopped=$userStopped")
            }
        }
    }

    fun resumeAfterFiles() {
        resumeAfterFilesIf { true }
    }

    /** 在排队拿到锁后仍会再次检查 [shouldProceed]，避免用户已回到文件页仍发 3001/2001。 */
    fun resumeAfterFilesIf(shouldProceed: () -> Boolean) {
        if (!allowAutoResume(userStopped)) {
            DashcamLog.i("record", "离开文件页，用户已停录，不恢复录像")
            return
        }
        if (!shouldProceed()) {
            DashcamLog.i("record", "离开文件页恢复录像已跳过（页面或传输状态已变化）")
            return
        }
        withCamera {
            if (!shouldProceed()) {
                DashcamLog.i("record", "离开文件页恢复录像已取消（拿到锁后校验未通过）")
                return@withCamera
            }
            val current = client ?: return@withCamera
            if (!shouldProceed()) {
                DashcamLog.i("record", "离开文件页恢复录像已取消（发送前校验未通过）")
                return@withCamera
            }
            DashcamLog.i("record", "离开文件页，恢复录像")
            current.resumeRecording()
            inPlayback = false
            resumed.set(true)
        }
    }

    fun cancelTransfer() {
        DashcamLink.cancelActive()
    }

    fun cancelPreviewTransfer() {
        if (transferOwner == TransferOwner.PREVIEW) {
            DashcamLink.cancelActive()
        } else {
            DashcamLog.i("preview", "关闭预览时没有取消正在进行的下载")
        }
    }

    fun recordingNow(): Boolean? = runCatchingKeepCancel {
        withCamera { client?.recordingState() }
    }.getOrNull()

    fun startRecording() {
        withCamera {
            requireClient().startRecord()
            userStopped = false
        }
    }

    private fun rtspReachable(host: String): Boolean = try {
        Socket().use { socket ->
            DashcamLink.current()?.bindSocket(socket)
            socket.connect(InetSocketAddress(host, 554), 1200)
        }
        true
    } catch (error: Exception) {
        DashcamLog.w("live", "554 探测失败 $host ${error.javaClass.simpleName}: ${error.message}")
        false
    }

    fun restartLiveView() {
        withCamera {
            DashcamLog.i("live", "RTSP 播放被拒绝，重新打开直播")
            requireClient().openLiveView()
        }
    }

    fun enterFiles() {
        withCamera { enterPlaybackHolding() }
    }

    fun enterPlaybackHolding() {
        requireClient().enterPlayback()
        inPlayback = true
        resumed.set(false)
    }

    fun leavePlaybackAndRecord() {
        val current = client ?: return
        if (!inPlayback && current !is NovatekClient) return
        current.resumeRecording()
        inPlayback = false
        resumed.set(true)
    }

    fun ensureRecording() {
        if (!allowAutoResume(userStopped)) {
            DashcamLog.i("record", "退到后台，用户已停录，不自动恢复")
            return
        }
        beforeLink()
        val lockBusy = !link.tryLock()
        if (shouldDeferRecordingResume(cameraTransferBusy(), onlinePreviewActive, lockBusy || pauseHeartbeat.get())) {
            if (!lockBusy) link.unlock()
            DashcamLog.w("record", "退到后台时传输或预览仍在进行，等结束后再恢复录像")
            thread(name = "dashcam-resume", isDaemon = true) {
                beforeLink()
                waitForCameraIdle()
                if (disconnecting || cameraTransferBusy() || !allowAutoResume(userStopped)) return@thread
                link.lock()
                try {
                    if (disconnecting || cameraTransferBusy() || !allowAutoResume(userStopped)) return@thread
                    val current = client ?: return@thread
                    current.resumeRecording()
                    inPlayback = false
                    resumed.set(true)
                    DashcamLog.i("record", "传输结束后已恢复录像")
                } catch (error: Exception) {
                    DashcamLog.e("record", "传输结束后恢复录像失败", error)
                } finally {
                    link.unlock()
                }
            }
            return
        }
        try {
            if (pauseHeartbeat.get() || cameraTransferBusy()) return
            val current = client ?: return
            current.resumeRecording()
            inPlayback = false
            resumed.set(true)
        } finally {
            link.unlock()
        }
    }

    private fun waitForCameraIdle(timeoutMs: Long = 10 * 60_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!disconnecting && cameraTransferBusy() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** 下载和预览前先切回放。只短时间占用命令锁。 */
    fun preparePlaybackForTransfer() {
        withCamera { enterPlaybackHolding() }
    }

    /**
     * 进入回放后执行 [block]。HTTP 文件流在 [block] 内不占命令锁，避免大文件堵死录像/断开/预览。
     */
    fun <T> withQuietLink(block: () -> T): T {
        preparePlaybackForTransfer()
        return block()
    }

    fun fetchToFile(file: MediaFile, dest: java.io.File, onProgress: (Long, Long) -> Unit): String {
        val current = requireClient()
        val urls = DownloadUrls.candidates(current.vendor, current.host, file.remotePath, file.name)
        return FileDownloader(DashcamLink.fileTransport()).downloadFirst(urls, dest, file.size, onProgress)
    }

    fun disconnect(sendResume: Boolean) {
        disconnecting = true
        cancelTransfer()
        stopHeartbeat()
        closeNotify()
        waitForCameraIdle(4_000)
        link.lock()
        try {
            val current = client
            if (sendResume && current != null && !resumed.get() && allowAutoResume(userStopped) && DashcamLink.bound() && DashcamLink.usable) {
                DashcamLog.i("record", "断开前恢复录像")
                runCatching { current.resumeRecording() }
                resumed.set(true)
            } else if (sendResume) {
                DashcamLog.i("record", "断开时不恢复录像 userStopped=$userStopped resumed=${resumed.get()} bound=${DashcamLink.bound()} usable=${DashcamLink.usable}")
            }
            userStopped = false
            runCatching { current?.close() }
            client = null
            info = null
            files = emptyList()
            settings = emptyList()
            inPlayback = false
            message = "未连接"
            heartbeatFails.set(0)
            transferOwner = TransferOwner.NONE
            onlinePreviewActive = false
            DashcamLog.i("session", "会话结束")
            DashcamLog.endSession()
        } finally {
            disconnecting = false
            link.unlock()
        }
    }

    /** 进程被系统回收前能跑到的最安全动作：把录像打开，再停心跳。 */
    fun resumeForProcessEnd() {
        if (cameraTransferBusy()) {
            DashcamLog.w("record", "进程退出时仍有传输或预览，先取消再恢复录像")
            cancelTransfer()
            waitForCameraIdle(2_000)
        }
        val current = client ?: return
        stopHeartbeat()
        if (!resumed.get() && allowAutoResume(userStopped) && !cameraTransferBusy()) {
            runCatching { current.resumeRecording() }
            resumed.set(true)
        }
        closeNotify()
        runCatching { current.close() }
    }

    fun readSettings(): List<SettingItem> {
        val list = requireClient().readSettings()
        settings = list
        return list
    }

    private fun requireClient(): DashcamClient = client ?: error("尚未连接记录仪")

    private fun startHeartbeat() {
        heartbeat.set(true)
        heartbeatThread = thread(name = "dashcam-heartbeat", isDaemon = true) {
            while (heartbeat.get()) {
                if (!shouldSkipHeartbeat(cameraTransferBusy(), onlinePreviewActive, pauseHeartbeat.get()) && link.tryLock()) {
                    try {
                        if (!shouldSkipHeartbeat(cameraTransferBusy(), onlinePreviewActive, pauseHeartbeat.get())) {
                            runCatching { client?.heartbeat() }
                                .onSuccess { heartbeatFails.set(0) }
                                .onFailure {
                                    val fails = heartbeatFails.incrementAndGet()
                                    DashcamLog.w("heartbeat", "心跳失败 $fails 次，固件会话可能断开：${it.javaClass.simpleName} ${it.message}")
                                    if (fails >= 3) {
                                        DashcamLog.e("heartbeat", "连续心跳失败，会话断开")
                                        onSessionLost("记录仪心跳中断，连接已断开。请重新连接。")
                                    }
                                }
                        }
                    } finally {
                        link.unlock()
                    }
                }
                val interval = if (client is HisiliconClient) 3000L else 5000L
                try {
                    Thread.sleep(interval)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun stopHeartbeat() {
        heartbeat.set(false)
        heartbeatThread?.interrupt()
        heartbeatThread = null
        stopNotify()
    }

    private fun startNotifySocket(host: String) {
        stopNotify()
        val token = notifyGate.start()
        notifyThread = thread(name = "dashcam-notify", isDaemon = true) {
            var step = 0
            var immediate = 0
            while (heartbeat.get() && notifyGate.active(token)) {
                val started = System.currentTimeMillis()
                var lines = 0
                try {
                    val socket = Socket()
                    DashcamLink.current()?.bindSocket(socket)
                    socket.connect(InetSocketAddress(host, NovatekClient.NOTIFY_PORT), 5000)
                    if (!notifyGate.active(token)) {
                        socket.close()
                        break
                    }
                    notifySocket = socket
                    socket.soTimeout = 0
                    DashcamLog.i("notify", "3333 已连接 $host bound=${DashcamLink.current()}")
                    val reader = socket.getInputStream().bufferedReader()
                    var pendingStatus = false
                    while (heartbeat.get() && notifyGate.active(token)) {
                        val line = reader.readLine() ?: break
                        lines++
                        if (pendingStatus) {
                            DashcamLog.i("notify", "3020 状态 ${DashcamLog.snippet(line, 80)}")
                            pendingStatus = false
                        } else if (line.contains("3020")) {
                            DashcamLog.i("notify", "收到 ${DashcamLog.snippet(line, 120)}")
                            pendingStatus = true
                        } else if (lines % 30 == 1) {
                            DashcamLog.i("notify", "通知摘要 ${DashcamLog.snippet(line, 120)} 已读 $lines 行")
                        }
                    }
                    val lived = System.currentTimeMillis() - started
                    if (com.niasand.dashcamlite.protocol.NotifyReconnect.immediateClose(lived, lines)) {
                        immediate++
                    } else {
                        immediate = 0
                        step = 0
                    }
                    if (com.niasand.dashcamlite.protocol.NotifyReconnect.shouldStop(immediate)) {
                        DashcamLog.w("notify", "3333 连续 $immediate 次刚连上就被关闭，停止自动重连")
                        break
                    }
                    val wait = com.niasand.dashcamlite.protocol.NotifyReconnect.delayMs(step)
                    step++
                    DashcamLog.w("notify", "3333 对端关闭，${wait}ms 后重连")
                    try {
                        Thread.sleep(wait)
                    } catch (_: InterruptedException) {
                        break
                    }
                } catch (error: Exception) {
                    if (!heartbeat.get() || !notifyGate.active(token)) break
                    val wait = com.niasand.dashcamlite.protocol.NotifyReconnect.delayMs(step)
                    step++
                    DashcamLog.w("notify", "3333 断开 ${error.javaClass.simpleName}: ${error.message}，${wait}ms 后重连")
                    try {
                        Thread.sleep(wait)
                    } catch (_: InterruptedException) {
                        break
                    }
                } finally {
                    val opened = notifySocket
                    runCatching { opened?.close() }
                    if (notifySocket === opened) notifySocket = null
                }
            }
        }
    }

    private fun stopNotify() {
        notifyGate.stop()
        closeNotify()
        notifyThread?.interrupt()
        notifyThread = null
    }

    private fun closeNotify() {
        runCatching { notifySocket?.close() }
        notifySocket = null
    }
}

enum class TransferOwner { NONE, DOWNLOAD, PREVIEW }
