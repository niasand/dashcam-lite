package com.niasand.dashcamlite.media

import android.net.Network
import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.novatekRtspPlayUrlVariants
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** 实车排障：把 Novatek RTSP 握手与 PLAY 变体重试写入 RotatingLog。 */
object NovatekRtspDiagnostics {
    private val running = AtomicBoolean(false)
    private const val TOTAL_TIMEOUT_MS = 12_000L

    fun logPlayFailure(url: String) {
        if (!running.compareAndSet(false, true)) {
            DashcamLog.i("rtsp", "诊断已在进行，忽略重复请求 $url")
            return
        }
        thread(name = "dashcam-rtsp-diag", isDaemon = true) {
            try {
                val network = DashcamLink.current() ?: run {
                    DashcamLog.w("rtsp", "诊断跳过：未绑定网络 $url")
                    return@thread
                }
                val deadline = System.currentTimeMillis() + TOTAL_TIMEOUT_MS
                runCatching { probe(network, url, deadline) }.onFailure {
                    DashcamLog.w("rtsp", "诊断异常 ${it.javaClass.simpleName}: ${it.message}")
                }
            } finally {
                running.set(false)
            }
        }
    }

    private fun probe(network: Network, url: String, deadline: Long) {
        val uri = URI(url)
        val host = uri.host ?: return
        val port = if (uri.port > 0) uri.port else 554
        Socket().use { socket ->
            network.bindSocket(socket)
            val remain = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1)
            socket.connect(InetSocketAddress(host, port), minOf(5_000, remain))
            socket.soTimeout = minOf(6_000, (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1))
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = PrintWriter(socket.getOutputStream(), true)
            var seq = 1
            fun send(method: String, target: String, extraHeaders: String = ""): RtspExchange {
                val text = buildString {
                    append(method).append(' ').append(target).append(" RTSP/1.0\r\n")
                    append("CSeq: ").append(seq).append("\r\n")
                    append("User-Agent: dashcam-lite-rtsp-diag\r\n")
                    if (extraHeaders.isNotBlank()) append(extraHeaders)
                    append("\r\n")
                }
                seq++
                DashcamLog.i("rtsp", ">>> ${text.lines().first()}")
                writer.print(text)
                writer.flush()
                val status = reader.readLine().orEmpty()
                val headers = mutableListOf<String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    headers += line
                }
                val body = StringBuilder()
                val contentLength = headers.firstOrNull { it.startsWith("Content-Length:", true) }
                    ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                if (contentLength > 0) {
                    val buf = CharArray(contentLength.coerceAtMost(4096))
                    reader.read(buf, 0, buf.size)
                    body.append(buf)
                }
                DashcamLog.i("rtsp", "<<< $status")
                headers.forEach { DashcamLog.i("rtsp", "    $it") }
                if (body.isNotEmpty()) {
                    DashcamLog.i("rtsp", "    sdp=${DashcamLog.snippet(body.toString(), 240)}")
                }
                return RtspExchange(status, headers, body.toString())
            }

            send("OPTIONS", url)
            val describe = send("DESCRIBE", url, "Accept: application/sdp\r\n")
            val contentBase = describe.headers.firstOrNull { it.startsWith("Content-Base:", true) }
                ?.substringAfter(':')?.trim()
            val contentLocation = describe.headers.firstOrNull { it.startsWith("Content-Location:", true) }
                ?.substringAfter(':')?.trim()
            if (!contentBase.isNullOrBlank()) DashcamLog.i("rtsp", "Content-Base=$contentBase")
            if (!contentLocation.isNullOrBlank()) DashcamLog.i("rtsp", "Content-Location=$contentLocation")

            val trackUrl = findVideoTrackUrl(describe.body, contentBase ?: url)
            if (trackUrl == null) {
                DashcamLog.w("rtsp", "SDP 里找不到视频轨 SETUP 地址")
                return
            }
            val setup = send(
                "SETUP",
                trackUrl,
                "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n",
            )
            val session = setup.headers.firstOrNull { it.startsWith("Session:", true) }
                ?.substringAfter(':')?.trim()?.substringBefore(';')
            if (session.isNullOrBlank()) {
                DashcamLog.w("rtsp", "SETUP 无 Session，停 PLAY 诊断")
                return
            }
            val playTargets = linkedSetOf<String>()
            playTargets += novatekRtspPlayUrlVariants(url)
            if (!contentBase.isNullOrBlank()) playTargets += novatekRtspPlayUrlVariants(contentBase)
            playTargets += trackUrl.trimEnd('/')

            for (target in playTargets) {
                if (System.currentTimeMillis() >= deadline) {
                    DashcamLog.w("rtsp", "诊断超时，停止继续 PLAY")
                    return
                }
                seq = tryPlay(writer, reader, target, session, withRange = true, seq)
                seq = tryPlay(writer, reader, target, session, withRange = false, seq)
            }
        }
    }

    private data class RtspExchange(val status: String, val headers: List<String>, val body: String)

    private fun tryPlay(
        writer: PrintWriter,
        reader: BufferedReader,
        target: String,
        session: String,
        withRange: Boolean,
        seqIn: Int,
    ): Int {
        val headers = buildString {
            append("Session: ").append(session).append("\r\n")
            if (withRange) append("Range: npt=0.000-\r\n")
        }
        val seq = seqIn + 1
        val text = buildString {
            append("PLAY ").append(target).append(" RTSP/1.0\r\n")
            append("CSeq: ").append(seq).append("\r\n")
            append("User-Agent: dashcam-lite-rtsp-diag\r\n")
            append(headers)
            append("\r\n")
        }
        DashcamLog.i("rtsp", ">>> PLAY ${if (withRange) "Range" else "no-Range"} ${text.lines().first()}")
        writer.print(text)
        writer.flush()
        val status = reader.readLine().orEmpty()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
        DashcamLog.i("rtsp", "<<< $status")
        return seq
    }

    private fun findVideoTrackUrl(sdp: String, base: String): String? {
        val lines = sdp.lines()
        var control: String? = null
        var inVideo = false
        for (line in lines) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("m=video", true) -> {
                    inVideo = true
                    control = null
                }
                trimmed.startsWith("m=", true) && !trimmed.startsWith("m=video", true) -> inVideo = false
                inVideo && trimmed.startsWith("a=control:", true) -> {
                    control = trimmed.substringAfter("a=control:").trim()
                }
            }
        }
        if (control.isNullOrBlank()) return null
        if (control.startsWith("rtsp://", true)) return control
        val baseUri = base.trimEnd('/')
        return if (control == "*") "$baseUri/" else "$baseUri/$control"
    }
}