package com.niasand.dashcamlite.protocol

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 把记录仪返回的路径拼成手机要请求的 HTTP 地址。
 * 原版取第一个 `/` 之后的部分，所以 `A:\...`、`SD:\...` 都会丢掉盘符。
 * 没有盘符时保留整段目录，避免把 `DCIM/MOVIE` 裁成 `/MOVIE`。
 */
fun httpFileUrl(host: String, remotePath: String): String {
    val trimmed = remotePath.trim()
    if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
    val normalized = trimmed.replace('\\', '/')
    val slash = normalized.indexOf('/')
    val path = when {
        normalized.startsWith("/") -> normalized
        slash >= 0 && normalized.substring(0, slash).contains(':') -> normalized.substring(slash)
        slash >= 0 && !normalized.contains(':') -> "/$normalized"
        else -> "/${normalized.substringAfter(':')}"
    }
    return "http://$host${encodeUrlPath(path)}"
}

/** 同一条文件在各芯片上可能出现的下载地址，按原版路径优先。 */
object DownloadUrls {
    fun candidates(vendor: String, host: String, remotePath: String, name: String): List<String> {
        val fileName = name.substringAfterLast('\\').substringAfterLast('/').ifBlank {
            remotePath.substringAfterLast('\\').substringAfterLast('/')
        }
        val primary = httpFileUrl(host, remotePath.ifBlank { fileName })
        val extras = when (vendor) {
            "novatek", "ark" -> listOf(
                "http://$host/CARDV/Movie/$fileName",
                "http://$host/DCIM/MOVIE/$fileName",
                "http://$host/DCIM/PHOTO/$fileName",
                "http://$host/CARDV/MOVIE/$fileName",
                "http://$host/CARDV/PHOTO/$fileName",
                "http://$host/MOVIE/$fileName",
                "http://$host/$fileName",
            )
            "mstar" -> listOf(
                "http://$host/SD/Normal/F/$fileName",
                "http://$host/SD/Event/F/$fileName",
                "http://$host/SD/Photo/F/$fileName",
                "http://$host/SD/Normal/$fileName",
            )
            "hisilicon" -> listOf(
                "http://$host/norm/$fileName",
                "http://$host/emr/$fileName",
                "http://$host/photo/$fileName",
                "http://$host/sd/norm/$fileName",
            )
            "goke" -> listOf(
                "http://$host/sdcard/DVR/VIDEO/$fileName",
                "http://$host/sdcard/DVR/EVENT/$fileName",
                "http://$host/sdcard/DVR/PIC/$fileName",
            )
            "grain" -> listOf("http://$host/$fileName")
            "jieli" -> listOf(
                "http://$host:8080/${remotePath.trim().trimStart('/')}",
                "http://$host:8080/$fileName",
            )
            else -> emptyList()
        }
        return (listOf(primary) + extras).map { it.trim() }.filter { it.startsWith("http") }.distinct()
    }
}

/** 记录仪用 XML/JSON 拒绝下载时，正文很短且不是媒体。 */
fun looksLikeHtml(text: String): Boolean {
    val trimmed = text.trimStart()
    return trimmed.startsWith("<!DOCTYPE", true) || trimmed.startsWith("<html", true)
}

fun looksLikeCameraErrorBody(head: ByteArray, totalLength: Long): Boolean {
    if (totalLength <= 0L) return true
    if (totalLength > 256 * 1024) return false
    val text = head.toString(Charsets.UTF_8).trimStart()
    return text.startsWith("<") || text.startsWith("{") || text.startsWith("<?xml", true)
}

/**
 * 各芯片已知的实时画面地址。顺序是先试原版默认，再试同系列常见变体。
 * 播放器按这个顺序换路，直到画面出来。
 */
object LiveCatalog {
    fun of(vendor: String, host: String): List<String> = when (vendor) {
        "novatek", "ark" -> listOf(
            "rtsp://$host/xxxx.mov",
            "rtsp://$host/xxx.mov",
            "rtsp://$host/live",
            "http://$host:8192",
            "http://$host:8192/",
        )
        "mstar" -> listOf(
            "rtsp://$host/liveRTSP/av4",
            "rtsp://$host/liveRTSP/av0",
            "rtsp://$host/liveRTSP/av1",
            "rtsp://$host/liveRTSP/av2",
            "rtsp://$host/liveRTSP/v1",
        )
        "hisilicon" -> listOf(
            "rtsp://$host:554/livestream/0",
            "rtsp://$host:554/livestream/1",
            "rtsp://$host/livestream/0",
            "http://$host:8192",
        )
        "goke" -> listOf(
            "rtsp://$host/live/udp/ch1_0",
            "rtsp://$host/live/udp/ch3_0",
            "rtsp://$host/live/ch1_0",
        )
        "grain" -> listOf(
            "rtsp://$host/live/ch00_0",
            "rtsp://$host/live/ch01_0",
            "rtsp://$host:554/live/ch00_0",
        )
        "jieli" -> listOf(
            "rtsp://$host:554/avi_pcma_rt",
            "rtsp://$host:554/264_rt/XXX.sd",
            "rtsp://$host/avi_pcma_rt",
        )
        else -> listOf("rtsp://$host/xxxx.mov", "http://$host:8192")
    }

    fun isMjpeg(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("http") && (":8192" in lower || lower.contains("mjpeg") || lower.contains("action=stream"))
    }

    /**
     * 播放顺序。
     * 记录仪的 RTP 多数只走 UDP。先强行 TCP 时，会话能建立但没有图像，Surface 就一直是黑的。
     * 所以优先 RTSP 时：先 UDP，再同一地址的 TCP，接着立刻试 MJPEG，最后才是其余 RTSP。
     * 设备声明 MJPEG，或 554 端口没开时，直接从 MJPEG 开始。
     */
    fun attempts(
        vendor: String,
        host: String,
        rtspPortOpen: Boolean,
        format: LiveFormat? = null,
        preferred: String? = null,
    ): List<LiveAttempt> {
        val ordered = attemptsDefault(vendor, host, rtspPortOpen, format)
        val link = preferred?.trim().orEmpty()
        if (link.isBlank()) return ordered
        val head = if (link.startsWith("rtsp", true)) {
            val variants = novatekRtspPlayUrlVariants(link)
            variants.flatMap { variant ->
                listOf(LiveAttempt(variant, rtpOverTcp = false), LiveAttempt(variant, rtpOverTcp = true))
            }
        } else {
            listOf(LiveAttempt(link, rtpOverTcp = false))
        }
        val skip = head.map { it.url.trimEnd('/') }.toSet()
        val rest = ordered.filterNot { it.url.trimEnd('/') in skip }
        return head + rest
    }

    private fun attemptsDefault(
        vendor: String,
        host: String,
        rtspPortOpen: Boolean,
        format: LiveFormat?,
    ): List<LiveAttempt> {
        val urls = of(vendor, host)
        val mjpeg = urls.filter { isMjpeg(it) }.distinctBy { it.trimEnd('/') }
        val rtsp = urls.filter { it.startsWith("rtsp", true) }.distinct()
        val preferMjpeg = format == LiveFormat.MJPEG || (format == null && !rtspPortOpen)
        if (preferMjpeg) {
            return mjpeg.map { LiveAttempt(it, rtpOverTcp = false) } +
                rtsp.map { LiveAttempt(it, rtpOverTcp = false) }
        }
        val first = rtsp.firstOrNull()
        return buildList {
            if (first != null) {
                add(LiveAttempt(first, rtpOverTcp = false))
                add(LiveAttempt(first, rtpOverTcp = true))
            }
            mjpeg.forEach { add(LiveAttempt(it, rtpOverTcp = false)) }
            rtsp.drop(1).forEach { add(LiveAttempt(it, rtpOverTcp = false)) }
        }
    }
}

enum class LiveFormat { RTSP, MJPEG }

data class LiveAttempt(val url: String, val rtpOverTcp: Boolean = false)

/** 联咏 cmd=2019 的 Value：0 是 HTTP MJPEG，1 是 RTSP。没有 Value 时看 MovieLiveViewLink。 */
fun parseNovatekLiveFormat(xml: String): LiveFormat? = when (XmlSnips.first(xml, "Value")?.trim()?.toIntOrNull()) {
    0 -> LiveFormat.MJPEG
    1 -> LiveFormat.RTSP
    else -> liveFormatOf(parseNovatekLiveLink(xml).orEmpty())
}

/** 这台固件的 cmd=2019 把地址放在 MovieLiveViewLink，不一定带 Value。 */
fun parseNovatekLiveLink(xml: String): String? {
    val link = XmlSnips.first(xml, "MovieLiveViewLink")
        ?: XmlSnips.first(xml, "PhotoLiveViewLink")
        ?: return null
    val trimmed = link.trim()
    return trimmed.takeIf { it.startsWith("rtsp://", true) || it.startsWith("http://", true) }
}

fun liveFormatOf(url: String): LiveFormat? = when {
    url.startsWith("rtsp://", true) -> LiveFormat.RTSP
    url.startsWith("http://", true) -> LiveFormat.MJPEG
    else -> null
}

object JpegFrames {
    const val MAX_FRAME_BYTES = 1024 * 1024

    /** 从 MJPEG 或连续 JPEG 流里取出下一帧。单帧超过 [maxBytes] 就丢掉，避免把录像读进内存。 */
    fun next(input: InputStream, maxBytes: Int = MAX_FRAME_BYTES): ByteArray? {
        val out = ByteArrayOutputStream()
        var prev = -1
        var started = false
        var discarded = 0
        while (discarded < 4) {
            val current = input.read()
            if (current < 0) return if (started && out.size() in 5..maxBytes) out.toByteArray() else null
            if (!started) {
                if (prev == 0xFF && current == 0xD8) {
                    started = true
                    out.reset()
                    out.write(0xFF)
                    out.write(0xD8)
                }
            } else if (out.size() >= maxBytes) {
                started = false
                out.reset()
                discarded++
            } else {
                out.write(current)
                if (prev == 0xFF && current == 0xD9) return out.toByteArray()
            }
            prev = current
        }
        return null
    }
}

fun describeFailure(vendor: String, host: String, action: String, error: Throwable): String {
    val detail = error.message?.take(180) ?: error.javaClass.simpleName
    return "${action}失败（${vendor} @ ${host}）：${detail}"
}

fun commandStatus(xml: String): Int? = XmlSnips.first(xml, "Status")?.trim()?.toIntOrNull()

/** 联咏命令的 Status 为 0 才算成功。没有 Status 时不猜，留给调用方看正文。 */
fun requireCommandOk(xml: String, action: String) {
    val status = commandStatus(xml)
    if (status != null && status != 0) error("${action}被拒绝（状态 $status）")
}

/** cmd=2016 的 Value 大于 0 表示仍在录像。 */
fun stillRecording(xml: String): Boolean? =
    XmlSnips.first(xml, "Value")?.trim()?.toIntOrNull()?.let { it > 0 }

fun isTimeout(error: Throwable): Boolean {
    return generateSequence(error) { it.cause }.any { cause ->
        cause is java.net.SocketTimeoutException ||
            cause.message?.contains("timeout", true) == true ||
            cause.message?.contains("timed out", true) == true
    }
}

fun downloadProgress(done: Long, reportedTotal: Long, listedSize: Long): Float {
    val total = when {
        reportedTotal > 0L -> reportedTotal
        listedSize > 0L -> listedSize
        else -> 0L
    }
    if (total <= 0L) return 0f
    return (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

fun playbackFailureMessage(errorCodeName: String, error: Throwable, url: String): String {
    val causes = generateSequence(error) { it.cause }
        .mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
        .distinct()
        .joinToString(" ")
    return listOf(errorCodeName, causes.ifBlank { "播放器错误" }, url).joinToString(" ")
}

/**
 * 超时多半是记录仪没响应，或者请求跑到了蜂窝网络。
 * 这时再换一串地址只会把同一次超时乘上去，所以停下来把原因显示出来。
 */
fun shouldRetryDownload(error: Throwable): Boolean {
    if (isTimeout(error)) return false
    val text = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString(" ")
    if (text.contains("未绑定")) return false
    if (text.contains("已取消") || text.contains("Canceled", true) || text.contains("cancelled", true)) return false
    if (text.contains("Socket closed", true) || text.contains("Socket is closed", true)) return false
    if (text.contains("Failed to connect", true) || text.contains("ECONNREFUSED", true)) return false
    if (text.contains("内存不足") || text.contains("存储空间不足")) return false
    if (text.contains("下载不完整")) return false
    return true
}

/** 列表 SIZE 或 Content-Length 更大时，这份文件还没下完。 */
fun downloadComplete(actual: Long, reportedTotal: Long, listedSize: Long): Boolean {
    if (actual <= 0L) return false
    if (reportedTotal > 0L && actual != reportedTotal) return false
    if (listedSize > 0L && actual < listedSize) return false
    return true
}

/** 失败的候选地址共用这段预算。已经开始稳定收流的那一次不受它限制。 */
const val DOWNLOAD_FALLBACK_BUDGET_MS = 60_000L

fun wifiBindPhrase(wifiBound: Boolean): String =
    if (wifiBound) "已绑定记录仪 Wi-Fi" else "未绑定记录仪 Wi-Fi，流量可能走了蜂窝网络"

fun explainOperation(
    action: String,
    vendor: String,
    host: String,
    error: Throwable,
    wifiBound: Boolean,
): String {
    val detail = generateSequence(error) { it.cause }.mapNotNull { it.message }.firstOrNull()?.take(180)
        ?: error.javaClass.simpleName
    val why = if (isTimeout(error)) "超时" else detail
    return "${action}失败（$why，${wifiBindPhrase(wifiBound)}，$vendor @ $host）"
}

fun explainDownloadFailure(
    vendor: String,
    host: String,
    name: String,
    error: Throwable,
    wifiBound: Boolean = true,
): String {
    val chain = generateSequence(error) { it.cause }.toList()
    val storage = chain.any { isStorageFull(it) }
    val oom = chain.any { it is OutOfMemoryError }
    return when {
        oom -> "内存不足，没能保存「$name」。下载已改为分块写入，请关掉其他应用后再试。（$vendor @ $host）"
        storage -> "手机存储空间不足，无法保存「$name」。（$vendor @ $host）"
        isTimeout(error) -> "下载「$name」超时（${wifiBindPhrase(wifiBound)}，$vendor @ $host）"
        else -> explainOperation("下载 $name", vendor, host, error, wifiBound)
    }
}

/** 用户已经按下停止后，退到后台不能再自动开录。 */
fun allowAutoResume(userStopped: Boolean): Boolean = !userStopped

fun isStorageFull(error: Throwable): Boolean {
    val message = error.message.orEmpty()
    return message.contains("ENOSPC", true) ||
        message.contains("No space left", true) ||
        message.contains("not enough space", true) ||
        message.contains("存储空间不足")
}

/** 缩略图只接受小图。录像开头不是 JPEG/PNG，不能拿去解码。 */
fun shouldDecodeAsImage(contentLength: Long?, magic: ByteArray): Boolean {
    if (contentLength != null && contentLength > MAX_IMAGE_BYTES) return false
    if (magic.size < 3) return false
    val jpeg = magic[0] == 0xFF.toByte() && magic[1] == 0xD8.toByte() && magic[2] == 0xFF.toByte()
    val png = magic[0] == 0x89.toByte() && magic[1] == 0x50.toByte() && magic[2] == 0x4E.toByte()
    return jpeg || png
}

const val MAX_IMAGE_BYTES = 2L * 1024 * 1024

object CameraHost {
    fun pick(gateway: String?, interfaceAddresses: List<String>, typed: String): String {
        val own = interfaceAddresses.map { it.substringBefore('%') }.toSet()
        val gw = gateway?.substringBefore('%')?.trim().orEmpty()
        if (gw.isNotEmpty() && gw !in own && isIpv4(gw)) return gw
        val typedHost = typed.trim()
        if (typedHost.isNotEmpty()) return typedHost
        return "192.168.1.254"
    }

    fun isIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        return parts.size == 4 && parts.all { (it.toIntOrNull() ?: -1) in 0..255 }
    }
}
