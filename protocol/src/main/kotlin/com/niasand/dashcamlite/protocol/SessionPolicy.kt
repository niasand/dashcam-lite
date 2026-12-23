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

/** 网关为空且本机地址也不在目标网段时，这块网络已经失效，不能再绑。 */
fun usableDashcamNetwork(gateway: String?, localIps: List<String>, targetHost: String): Boolean {
    if (!gateway.isNullOrBlank()) return true
    if (targetHost.isBlank()) return localIps.any { it.isNotBlank() }
    return localIps.any { sameSubnet(it, targetHost) }
}

private fun sameSubnet(a: String, b: String): Boolean {
    val left = a.split('.')
    val right = b.split('.')
    if (left.size != 4 || right.size != 4) return false
    return left[0] == right[0] && left[1] == right[1] && left[2] == right[2]
}
