package com.niasand.dashcamlite.session

import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.DownloadUrls
import com.niasand.dashcamlite.protocol.DashcamClient
import com.niasand.dashcamlite.protocol.FileDownloader
import com.niasand.dashcamlite.protocol.DeviceInfo
import com.niasand.dashcamlite.protocol.JieliClient
import com.niasand.dashcamlite.protocol.MediaFile
import com.niasand.dashcamlite.protocol.allowAutoResume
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

    private val heartbeat = AtomicBoolean(false)
    private val pauseHeartbeat = AtomicBoolean(false)
    private val pauseDepth = AtomicInteger(0)
    private val link = ReentrantLock()
    private var heartbeatThread: Thread? = null
    private var notifySocket: Socket? = null
    private val resumed = AtomicBoolean(false)
    private val lock = Any()

    fun connect(host: String): DeviceInfo {
        disconnect(sendResume = false)
        val http = DashcamLink.transport()
        val found = ProtocolDetector.detect(host, http)
            ?: error("在 $host 上没有识别到记录仪。请确认手机已连上记录仪热点。")
        val device = found.handshake()
        synchronized(lock) {
            client = found
            info = device
            message = "已连接 ${device.vendor} @ ${device.host}"
            resumed.set(false)
            inPlayback = false
        }
        startHeartbeat()
        if (found is NovatekClient) startNotifySocket(found.host.substringBefore(':'))
        return device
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
        inPlayback = false
        val format = runCatching { current.liveFormat() }.getOrNull()
        val hostOnly = current.host.substringBefore(':')
        val portOpen = when (format) {
            LiveFormat.RTSP -> true
            LiveFormat.MJPEG -> false
            null -> rtspReachable(hostOnly)
        }
        LiveCatalog.attempts(current.vendor, current.host, portOpen, format)
    }

    /**
     * 记录仪通常只处理一个 HTTP 请求。指令、下载、缩略图和心跳都走这把锁。
     * 心跳拿不到锁就跳过，不再和下载并行把两边都拖到超时。
     */
    fun <T> withCamera(block: () -> T): T {
        beforeLink()
        val lockedHere = !link.isHeldByCurrentThread
        if (lockedHere) link.lock()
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
        }
    }

    fun startRecording() {
        withCamera {
            requireClient().startRecord()
            userStopped = false
        }
    }

    private fun rtspReachable(host: String): Boolean = runCatching {
        Socket().use { socket ->
            DashcamLink.current()?.bindSocket(socket)
            socket.connect(InetSocketAddress(host, 554), 700)
        }
        true
    }.getOrDefault(false)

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
        if (!allowAutoResume(userStopped)) return
        if (!link.tryLock()) return
        try {
            if (pauseHeartbeat.get()) return
            val current = client ?: return
            current.resumeRecording()
            inPlayback = false
            resumed.set(true)
        } finally {
            link.unlock()
        }
    }

    /**
     * 下载和文件预览前必须先关掉直播并进入回放。
     * 失败要抛出去，不能带着录像模式去拉文件，否则会一直读到超时。
     */
    fun <T> withQuietLink(block: () -> T): T = withCamera {
        enterPlaybackHolding()
        block()
    }

    fun fetchToFile(file: MediaFile, dest: java.io.File, onProgress: (Long, Long) -> Unit): String {
        val current = requireClient()
        val urls = DownloadUrls.candidates(current.vendor, current.host, file.remotePath, file.name)
        return FileDownloader(DashcamLink.fileTransport()).downloadFirst(urls, dest, onProgress)
    }

    fun disconnect(sendResume: Boolean) {
        stopHeartbeat()
        closeNotify()
        val current = client
        if (sendResume && current != null && !resumed.get() && allowAutoResume(userStopped)) {
            runCatching { current.resumeRecording() }
            resumed.set(true)
        }
        userStopped = false
        runCatching { current?.close() }
        client = null
        info = null
        files = emptyList()
        settings = emptyList()
        inPlayback = false
        message = "未连接"
    }

    /** 进程被系统回收前能跑到的最安全动作：把录像打开，再停心跳。 */
    fun resumeForProcessEnd() {
        val current = client ?: return
        stopHeartbeat()
        if (!resumed.get() && allowAutoResume(userStopped)) {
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
                if (!pauseHeartbeat.get() && link.tryLock()) {
                    try {
                        if (!pauseHeartbeat.get()) runCatching { client?.heartbeat() }
                    } finally {
                        link.unlock()
                    }
                }
                try {
                    Thread.sleep(5000)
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
    }

    private fun startNotifySocket(host: String) {
        thread(name = "dashcam-notify", isDaemon = true) {
            while (heartbeat.get()) {
                try {
                    val socket = Socket()
                    DashcamLink.current()?.bindSocket(socket)
                    socket.connect(InetSocketAddress(host, NovatekClient.NOTIFY_PORT), 5000)
                    notifySocket = socket
                    socket.soTimeout = 0
                    val reader = socket.getInputStream().bufferedReader()
                    while (heartbeat.get()) {
                        if (reader.readLine() == null) break
                    }
                } catch (_: Exception) {
                    Thread.sleep(2000)
                }
            }
        }
    }

    private fun closeNotify() {
        runCatching { notifySocket?.close() }
        notifySocket = null
    }
}
