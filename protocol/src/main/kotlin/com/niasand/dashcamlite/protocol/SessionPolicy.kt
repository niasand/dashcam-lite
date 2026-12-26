package com.niasand.dashcamlite.protocol

/** 3333 通知口的重连节奏。对端马上关掉时不能立刻再连。 */
object NotifyReconnect {
    private val delaysMs = longArrayOf(1_000, 2_000, 5_000, 10_000, 30_000)

    fun delayMs(step: Int): Long = delaysMs[step.coerceIn(0, delaysMs.lastIndex)]

    fun immediateClose(livedMs: Long, lines: Int): Boolean = livedMs < 500 && lines == 0

    fun shouldStop(immediateCloses: Int, limit: Int = 4): Boolean = immediateCloses >= limit
}

/** 同一时间只允许一个通知口循环。新的一代会让旧循环自己退出。 */
class NotifyGate {
    private var generation = 0

    @Synchronized
    fun start(): Int {
        generation += 1
        return generation
    }

    @Synchronized
    fun stop() {
        generation += 1
    }

    @Synchronized
    fun active(token: Int): Boolean = token == generation
}

/**
 * 离开预览时要不要恢复录像。
 * 去文件页会立刻切回放，这时再发 3001/2001 会和读列表抢锁。
 * 去设置或连接页时记录仪应回到录像。
 */
fun shouldResumeAfterPreview(destination: String, userStopped: Boolean): Boolean =
    !userStopped && destination != "文件"

/** 下载、整包预览或在线拉流期间，心跳不要再打记录仪 HTTP。 */
fun shouldSkipHeartbeat(
    transferBusy: Boolean,
    onlinePreview: Boolean,
    pauseHeartbeat: Boolean,
): Boolean = transferBusy || onlinePreview || pauseHeartbeat

/** 退到后台恢复录像前，传输或在线预览还在进行就先等，不能只看命令锁。 */
fun shouldDeferRecordingResume(
    transferBusy: Boolean,
    onlinePreview: Boolean,
    lockBusy: Boolean,
): Boolean = transferBusy || onlinePreview || lockBusy

/** 下载进行中不要再打开另一路文件预览，避免两路大 HTTP 并行。 */
fun canOpenFilePreview(downloadBusy: Boolean): Boolean = !downloadBusy

/** `release()` 之后或 epoch 已前进时，丢掉迟到的绑定回调。 */
fun bindEpochAccepts(callbackEpoch: Int, currentEpoch: Int, released: Boolean): Boolean =
    !released && callbackEpoch == currentEpoch

/** 网关为空且本机地址也不在目标网段时，这块网络已经失效，不能再绑。 */
fun usableDashcamNetwork(gateway: String?, localIps: List<String>, targetHost: String): Boolean {
    if (!gateway.isNullOrBlank()) return true
    if (targetHost.isBlank()) return localIps.any { it.isNotBlank() }
    return localIps.any { sameSubnet(it, targetHost) }
}

/** 未填 IP 时，用常见记录仪网关排除家里路由器（如 192.168.31.1）。 */
fun likelyDashcamGateway(gateway: String?): Boolean {
    if (gateway.isNullOrBlank()) return false
    if (gateway in ProtocolDetector.defaultHosts) return true
    val parts = gateway.split('.')
    if (parts.size == 4 && parts[0] == "192" && parts[1] == "168" && parts[3] == "254") return true
    return false
}

/**
 * 当前 Wi-Fi 是否应绑到记录仪流量。
 * 已填 targetHost 时按网关或同网段；未填时拒「能上网」的网络，且网关要像记录仪热点。
 */
fun dashcamWifiMatches(
    gateway: String?,
    localIps: List<String>,
    targetHost: String,
    internetValidated: Boolean,
): Boolean {
    if (!usableDashcamNetwork(gateway, localIps, targetHost)) return false
    val host = targetHost.trim()
    if (host.isNotBlank()) {
        if (!gateway.isNullOrBlank() && gateway == host) return true
        return localIps.any { sameSubnet(it, host) }
    }
    if (internetValidated) return false
    return likelyDashcamGateway(gateway)
}

private fun sameSubnet(a: String, b: String): Boolean {
    val left = a.split('.')
    val right = b.split('.')
    if (left.size != 4 || right.size != 4) return false
    return left[0] == right[0] && left[1] == right[1] && left[2] == right[2]
}
