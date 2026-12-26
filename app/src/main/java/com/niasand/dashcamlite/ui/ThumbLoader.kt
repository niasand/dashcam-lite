package com.niasand.dashcamlite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.ChunkCopy
import com.niasand.dashcamlite.protocol.MediaFile
import com.niasand.dashcamlite.protocol.THUMB_INLINE_BYTES
import com.niasand.dashcamlite.protocol.THUMB_PHOTO_BYTES
import com.niasand.dashcamlite.protocol.ThumbPlan
import com.niasand.dashcamlite.protocol.concatBytes
import com.niasand.dashcamlite.protocol.findEmbeddedJpeg
import com.niasand.dashcamlite.protocol.inlineImage
import com.niasand.dashcamlite.protocol.isMpegTsMagic
import com.niasand.dashcamlite.protocol.looksLikeCameraErrorBody
import com.niasand.dashcamlite.protocol.readAtMost
import com.niasand.dashcamlite.protocol.thumbCandidates
import com.niasand.dashcamlite.protocol.thumbPlan
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.thumbSampleSize
import com.niasand.dashcamlite.session.DashcamRuntime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 缩略图远程请求严格串行（并发=1）。
 * 联咏 `.TS` 绝不向记录仪发 HTTP（含 cmd=4001 与视频本体）；仅本地缓存可解码。
 */
object ThumbLoader {
    private val remoteGate = Mutex()
    private val activeCall = AtomicReference<Call?>(null)

    private val novatekFamily = setOf("novatek", "ark")

    /** 文件列表占位：联咏 `.TS` 且手机上没有缓存时，不发起任何记录仪 HTTP。 */
    fun showsVideoPlaceholder(file: MediaFile, vendor: String, cacheDir: File): Boolean {
        if (!isNovatekTs(file, vendor)) return false
        return localVideoCache(cacheDir, file) == null
    }

    fun cancelRemoteLoads() {
        activeCall.getAndSet(null)?.cancel()
        DashcamLog.i("thumb", "已取消进行中的缩略图 HTTP")
    }

    suspend fun load(cacheDir: File, vendor: String, host: String, file: MediaFile): Bitmap? {
        localVideoCache(cacheDir, file)?.let { local ->
            return decodeLocalVideoFrame(local)
        }
        if (isNovatekTs(file, vendor)) {
            return null
        }
        return remoteGate.withLock {
            loadRemoteLocked(cacheDir, vendor, host, file)
        }
    }

    private fun isNovatekTs(file: MediaFile, vendor: String): Boolean =
        file.name.endsWith(".ts", true) && vendor in novatekFamily

    private fun localVideoCache(cacheDir: File, file: MediaFile): File? {
        val ext = file.name.substringAfterLast('.', "bin").ifBlank { "bin" }
        val preview = File(File(cacheDir, "preview"), "${file.url.hashCode()}.$ext")
        if (preview.isFile && preview.length() > 0L) return preview
        val partial = File(File(cacheDir, "downloads"), "${file.name.hashCode()}.part")
        if (partial.isFile && partial.length() > 0L) return partial
        return null
    }

    private fun decodeLocalVideoFrame(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val frame = retriever.getFrameAtTime(500_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            frame?.let { scaleThumb(it) }
        } catch (error: Exception) {
            DashcamLog.w("thumb", "本地录像缩略图失败 ${file.name} ${error.message}")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun loadRemoteLocked(cacheDir: File, vendor: String, host: String, file: MediaFile): Bitmap? {
        val name = file.name
        val urls = thumbCandidates(vendor, host, file).filter { url ->
            !(name.endsWith(".ts", true) && url.contains("cmd=4001"))
        }
        var reason = "没有可用地址"
        for (url in urls) {
            val result = runCatching {
                if (url.contains("cmd=4001") || needsCameraLock(url)) {
                    DashcamRuntime.withCamera { fetch(cacheDir, url, name) }
                } else {
                    fetch(cacheDir, url, name)
                }
            }
            val bitmap = result.getOrNull()
            if (bitmap != null) return bitmap
            reason = result.exceptionOrNull()?.message ?: "解码返回空"
        }
        DashcamLog.w("thumb", "缩略图失败 ${file.name} 原因=$reason")
        return null
    }

    private fun needsCameraLock(url: String): Boolean = url.contains("cmd=4001")

    private fun fetch(cacheDir: File, url: String, fileName: String): Bitmap? {
        val client = DashcamLink.client().newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val call = client.newCall(Request.Builder().url(url).header("Connection", "close").build())
        activeCall.set(call)
        try {
            call.execute().use { response ->
                val length = response.body?.contentLength()?.takeIf { it >= 0 }
                val contentType = response.header("Content-Type").orEmpty()
                if (response.code !in 200..299) error("网络失败 HTTP ${response.code}")
                val body = response.body ?: error("网络失败 没有响应体")
                body.byteStream().use { raw ->
                    val sniffed = ByteArray(16)
                    val read = raw.read(sniffed)
                    if (read <= 0) error("网络失败 响应是空的")
                    val head = if (read == sniffed.size) sniffed else sniffed.copyOf(read)
                    val hex = head.joinToString("") { "%02x".format(it) }
                    if (url.contains("cmd=4001") && fileName.endsWith(".ts", true)) {
                        DashcamLog.i("thumb", "cmd=4001 ${fileName.take(32)} type=$contentType len=$length head16=$hex")
                    }
                    if (looksLikeCameraErrorBody(head, length ?: head.size.toLong())) error("网络失败 返回的不是图片")
                    if (isMpegTsMagic(head)) {
                        error("解码返回空 正文是 MPEG-TS，不向记录仪拉视频体")
                    }
                    val plan = thumbPlan(length, head)
                    return when (plan) {
                        ThumbPlan.SKIP -> error("解码返回空 内容不是图片")
                        ThumbPlan.EMBEDDED -> {
                            val rest = readAtMost(raw, THUMB_INLINE_BYTES - head.size)
                            val jpeg = findEmbeddedJpeg(concatBytes(head, rest.bytes))
                                ?: error("解码返回空 录像前缀里没有 JPEG")
                            decodeBytes(jpeg) ?: error("解码返回空")
                        }
                        ThumbPlan.INLINE -> {
                            val rest = readAtMost(raw, (THUMB_INLINE_BYTES - head.size).coerceAtLeast(0))
                            val image = inlineImage(concatBytes(head, rest.bytes), rest.eof)
                                ?: error("解码返回空 图片不完整")
                            decodeBytes(image) ?: error("解码返回空")
                        }
                        ThumbPlan.PHOTO_FILE -> {
                            val dest = File(cacheDir, "thumb-${url.hashCode()}.part")
                            dest.parentFile?.mkdirs()
                            dest.outputStream().use { output ->
                                output.write(head)
                                ChunkCopy.copyAtMost(raw, output, THUMB_PHOTO_BYTES - head.size)
                            }
                            try {
                                decodeFile(dest) ?: error("解码返回空")
                            } finally {
                                dest.delete()
                            }
                        }
                    }
                }
            }
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    private fun scaleThumb(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val sample = thumbSampleSize(w, h, 320)
        if (sample <= 1) return bitmap
        val tw = (w / sample).coerceAtLeast(1)
        val th = (h / sample).coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, tw, th, true)
    }

    private fun decodeBytes(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = thumbSampleSize(bounds.outWidth, bounds.outHeight, 320)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    fun decodeFile(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = thumbSampleSize(bounds.outWidth, bounds.outHeight, 320)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }
}