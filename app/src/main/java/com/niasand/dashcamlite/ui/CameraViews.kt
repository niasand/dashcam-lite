@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.niasand.dashcamlite.ui

import android.graphics.BitmapFactory
import android.net.Network
import android.view.LayoutInflater
import android.widget.FrameLayout
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.compose.material3.Text
import com.niasand.dashcamlite.R
import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.JpegFrames
import com.niasand.dashcamlite.protocol.LiveCatalog
import com.niasand.dashcamlite.protocol.isCoroutineCancellation
import com.niasand.dashcamlite.protocol.playbackFailureMessage
import com.niasand.dashcamlite.protocol.runCatchingKeepCancel
import com.niasand.dashcamlite.media.DashcamRtspSocketFactory
import com.niasand.dashcamlite.media.NovatekRtspDiagnostics
import com.niasand.dashcamlite.session.DashcamRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun CameraPicture(
    url: String,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    rtpOverTcp: Boolean = false,
    generation: Int = 0,
    reportSilence: Boolean = true,
) {
    if (url.isBlank()) return
    if (LiveCatalog.isMjpeg(url)) {
        MjpegPicture(url, onError, modifier, generation)
    } else {
        StreamPicture(url, onError, modifier, rtpOverTcp, generation, reportSilence)
    }
}

@Composable
private fun StreamPicture(
    url: String,
    onError: (String) -> Unit,
    modifier: Modifier,
    rtpOverTcp: Boolean,
    generation: Int,
    reportSilence: Boolean,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val player = remember(url, rtpOverTcp, generation) { ExoPlayer.Builder(context).build() }
    val alive = remember(player) { AtomicBoolean(true) }
    DisposableEffect(player) {
        onDispose {
            alive.set(false)
            DashcamLog.i("live", "释放播放器 $url")
            player.release()
        }
    }
    LaunchedEffect(player) {
        val startedAt = System.currentTimeMillis()
        val reported = AtomicBoolean(false)
        val sawFrame = AtomicBoolean(false)
        fun report(message: String) {
            if (!alive.get() || !isActive) return
            if (reported.compareAndSet(false, true)) onError(message)
        }
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                DashcamLog.e("live", "播放错误 ${error.errorCodeName} $url 已出首帧=${sawFrame.get()}", error)
                if (url.startsWith("rtsp", true) && playbackFailureMessage(error.errorCodeName, error, url).contains("404")) {
                    NovatekRtspDiagnostics.logPlayFailure(url)
                }
                if (!alive.get() || !isActive) return
                reported.set(true)
                onError(playbackFailureMessage(error.errorCodeName, error, url))
            }

            override fun onRenderedFirstFrame() {
                if (sawFrame.compareAndSet(false, true)) {
                    DashcamLog.i("live", "首帧 $url tcp=$rtpOverTcp", System.currentTimeMillis() - startedAt)
                }
                reported.set(true)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val name = when (playbackState) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> playbackState.toString()
                }
                DashcamLog.i("live", "播放状态 $name $url")
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                DashcamLog.i("live", "画面尺寸 ${videoSize.width}x${videoSize.height} $url")
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                val summary = tracks.groups.joinToString { group ->
                    val type = group.type
                    val format = if (group.length > 0) group.getTrackFormat(0).sampleMimeType else "?"
                    "type=$type mime=$format selected=${group.isSelected}"
                }
                DashcamLog.i("live", "轨道 $summary $url")
            }
        }
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                DashcamLog.i("live", "视频解码器 $decoderName 初始化 ${initializationDurationMs}ms $url")
            }

            override fun onVideoCodecError(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                videoCodecError: Exception,
            ) {
                DashcamLog.e("live", "视频解码错误 $url", videoCodecError)
            }
        })
        player.addListener(listener)
        DashcamRuntime.beforeLink()
        DashcamLog.i("live", "起播 $url tcp=$rtpOverTcp bound=${DashcamLink.current()}")
        val item = MediaItem.fromUri(url)
        val local = url.startsWith("file:", true) || url.startsWith("content:", true)
        val source = when {
            url.startsWith("rtsp", true) -> RtspMediaSource.Factory()
                .setForceUseRtpTcp(rtpOverTcp)
                .setTimeoutMs(6_000)
                .setSocketFactory(DashcamRtspSocketFactory.current())
                .setDebugLoggingEnabled(true)
                .createMediaSource(item)
            local -> ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context))
                .createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(BoundDataSource.Factory(DashcamLink.current()))
                .createMediaSource(item)
        }
        player.setMediaSource(source)
        player.playWhenReady = true
        player.prepare()
        try {
            if (reportSilence) {
                val showed = withTimeoutOrNull(6_000) {
                    while (isActive && !reported.get()) {
                        kotlinx.coroutines.delay(200)
                    }
                    reported.get()
                }
                if (showed != true) report("超时没有画面 $url")
            } else {
                val deadline = System.currentTimeMillis() + 8_000
                var warned = false
                while (isActive) {
                    if (!sawFrame.get() && System.currentTimeMillis() >= deadline) {
                        if (!warned) {
                            warned = true
                            DashcamLog.w("live", "本地预览超过 8 秒仍在缓冲，还没有首帧 $url")
                            report("本地预览超时没有画面 $url")
                        }
                        break
                    }
                    kotlinx.coroutines.delay(400)
                }
            }
        } finally {
            // 首帧之后仍保留监听，中途断流才能记下来并回退。
            if (!alive.get()) runCatching { player.removeListener(listener) }
        }
    }
    AndroidView(
        factory = { ctx ->
            val view = LayoutInflater.from(ctx).inflate(R.layout.live_player, null) as PlayerView
            view.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            view.useController = false
            view
        },
        update = { it.player = player },
        modifier = modifier,
    )
}

@Composable
private fun MjpegPicture(url: String, onError: (String) -> Unit, modifier: Modifier, generation: Int) {
    var frame by remember(url, generation) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    val activeCall = remember(url, generation) { java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null) }
    DisposableEffect(url, generation) {
        onDispose {
            activeCall.getAndSet(null)?.cancel()
            DashcamLink.cancelActive()
        }
    }
    LaunchedEffect(url, generation) {
        val startedAt = System.currentTimeMillis()
        DashcamLog.i("mjpeg", "起播 $url bound=${DashcamLink.current()}")
        var frames = 0
        var decodeFail = 0
        val result = withContext(Dispatchers.IO) {
            runCatchingKeepCancel {
                var shown = false
                var windowAt = System.currentTimeMillis()
                var windowFrames = 0
                val call = DashcamLink.client().newCall(
                    okhttp3.Request.Builder().url(url).header("Connection", "close").build(),
                )
                activeCall.set(call)
                DashcamLink.track(call)
                call.execute().use { response ->
                    DashcamLog.i("mjpeg", "HTTP ${response.code} type=${response.header("Content-Type")} $url")
                    if (response.code !in 200..299) error("HTTP ${response.code} $url")
                    val input = response.body?.byteStream() ?: error("没有画面数据 $url")
                    while (isActive) {
                        coroutineContext.ensureActive()
                        val jpeg = JpegFrames.next(input) ?: break
                        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                        if (bitmap == null) {
                            decodeFail++
                            if (decodeFail <= 3) DashcamLog.w("mjpeg", "JPEG 解码失败 bytes=${jpeg.size} $url")
                            continue
                        }
                        val image = bitmap.asImageBitmap()
                        withContext(Dispatchers.Main) { frame = image }
                        if (!shown) {
                            DashcamLog.i("mjpeg", "首帧 $url", System.currentTimeMillis() - startedAt)
                        }
                        shown = true
                        frames++
                        windowFrames++
                        val now = System.currentTimeMillis()
                        if (now - windowAt >= 5000) {
                            val fps = windowFrames * 1000f / (now - windowAt)
                            DashcamLog.i("mjpeg", "帧摘要 $url 累计=$frames 近5秒=${"%.1f".format(fps)}fps 解码失败=$decodeFail")
                            windowAt = now
                            windowFrames = 0
                        }
                    }
                }
                if (!shown) error("没有 JPEG 画面 $url")
            }
        }
        DashcamLog.i("mjpeg", "释放 $url 帧数=$frames 解码失败=$decodeFail")
        val failure = result.exceptionOrNull()
        if (failure != null && failure.isCoroutineCancellation()) {
            return@LaunchedEffect
        }
        if (result.isFailure && isActive) {
            DashcamLog.e("mjpeg", "流中断 $url", failure)
            onError(failure?.message ?: "MJPEG 中断 $url")
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val shown = frame
        if (shown != null) {
            Image(shown, contentDescription = "记录仪画面", modifier = Modifier.fillMaxSize())
        } else {
            Text("正在接收画面…", color = Color(0xFF9BB4C8))
        }
    }
}

private class BoundDataSource(private val network: Network?) : BaseDataSource(true) {
    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var bytesRemaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        val connection = openConnection(dataSpec)
        this.connection = connection
        connection.connectTimeout = 8_000
        connection.readTimeout = 20_000
        if (dataSpec.position > 0) {
            connection.setRequestProperty("Range", "bytes=${dataSpec.position}-")
        }
        connection.connect()
        val code = connection.responseCode
        if (code !in 200..299) error("HTTP $code ${dataSpec.uri.host}")
        input = connection.inputStream
        val length = connection.contentLengthLong
        bytesRemaining = if (length >= 0) length else Long.MAX_VALUE
        return if (length >= 0) length else androidx.media3.common.C.LENGTH_UNSET.toLong()
    }

    private fun openConnection(dataSpec: DataSpec): HttpURLConnection {
        val url = URL(dataSpec.uri.toString())
        val opened = network?.openConnection(url) ?: url.openConnection()
        return opened as HttpURLConnection
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (bytesRemaining == 0L) return androidx.media3.common.C.RESULT_END_OF_INPUT
        val stream = input ?: return androidx.media3.common.C.RESULT_END_OF_INPUT
        val read = stream.read(buffer, offset, length.coerceAtMost(if (bytesRemaining > Int.MAX_VALUE) length else bytesRemaining.toInt()))
        if (read == -1) return androidx.media3.common.C.RESULT_END_OF_INPUT
        if (bytesRemaining != Long.MAX_VALUE) bytesRemaining -= read
        return read
    }

    override fun getUri(): android.net.Uri? = connection?.url?.toString()?.let(android.net.Uri::parse)

    override fun close() {
        input?.close()
        connection?.disconnect()
        input = null
        connection = null
    }

    class Factory(private val network: Network?) : DataSource.Factory {
        override fun createDataSource(): DataSource = BoundDataSource(network)
    }
}
