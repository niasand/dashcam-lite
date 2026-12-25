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
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 一次只拉一个缩略图。
 * `.TS` 不走 cmd=4001 内嵌 JPEG；改从录像 HTTP 前缀用 Retriever 抓帧，失败后记入跳过表。
 */
object ThumbLoader {
    private val gate = Any()
    private val skipNovatekTsCmd = ConcurrentHashMap.newKeySet<String>()

    fun load(cacheDir: File, vendor: String, host: String, file: MediaFile): Bitmap? {
        val isNovatekTs =
            file.name.endsWith(".ts", true) && vendor in setOf("novatek", "ark")
        if (isNovatekTs) {
            val frame = runCatching { fetchTsVideoFrame(cacheDir, file.url) }.getOrNull()
            if (frame != null) return frame
        }
        val urls = thumbCandidates(vendor, host, file).filter { url ->
            !(isNovatekTs && skipNovatekTsCmd.contains(file.url) && url.contains("cmd=4001"))
        }
        var reason = "没有可用地址"
        synchronized(gate) {
            for (url in urls) {
                val result = runCatching {
                    if (url.contains("cmd=4001")) {
                        DashcamRuntime.withCamera { fetch(cacheDir, url, file.name) }
                    } else {
                        fetch(cacheDir, url, file.name)
                    }
                }
                val bitmap = result.getOrNull()
                if (bitmap != null) return bitmap
                reason = result.exceptionOrNull()?.message ?: "解码返回空"
                if (isNovatekTs && url.contains("cmd=4001")) {
                    skipNovatekTsCmd.add(file.url)
                }
            }
        }
        DashcamLog.w("thumb", "缩略图失败 ${file.name} 原因=$reason")
        return null
    }

    private fun fetchTsVideoFrame(cacheDir: File, fileUrl: String): Bitmap? {
        val client = DashcamLink.client().newBuilder().readTimeout(45, TimeUnit.SECONDS).build()
        val dest = File(cacheDir, "thumb-ts-${fileUrl.hashCode()}.part")
        dest.parentFile?.mkdirs()
        val call = client.newCall(Request.Builder().url(fileUrl).header("Connection", "close").build())
        DashcamLink.track(call)
        call.execute().use { response ->
            if (response.code !in 200..299) error("HTTP ${response.code}")
            val body = response.body ?: error("空响应")
            body.byteStream().use { input ->
                dest.outputStream().use { output ->
                    ChunkCopy.copyAtMost(input, output, 4L * 1024 * 1024)
                }
            }
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(dest.absolutePath)
            val frame = retriever.getFrameAtTime(800_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            frame?.let { scaleThumb(it) }
        } finally {
            runCatching { retriever.release() }
            dest.delete()
        }
    }

    private fun fetch(cacheDir: File, url: String, fileName: String): Bitmap? {
        val client = DashcamLink.client().newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        client.newCall(Request.Builder().url(url).header("Connection", "close").build()).execute().use { response ->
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
                if (isMpegTsMagic(head) && url.contains("cmd=4001")) {
                    error("解码返回空 cmd=4001 返回的是 MPEG-TS 不是 JPEG")
                }
                val plan = thumbPlan(length, head)
                return when (plan) {
                    ThumbPlan.SKIP -> error("解码返回空 内容不是图片")
                    ThumbPlan.EMBEDDED -> {
                        val rest = readAtMost(raw, THUMB_INLINE_BYTES - head.size)
                        val jpeg = findEmbeddedJpeg(concatBytes(head, rest.bytes)) ?: error("解码返回空 录像前缀里没有 JPEG")
                        decodeBytes(jpeg) ?: error("解码返回空")
                    }
                    ThumbPlan.INLINE -> {
                        val rest = readAtMost(raw, (THUMB_INLINE_BYTES - head.size).coerceAtLeast(0))
                        val image = inlineImage(concatBytes(head, rest.bytes), rest.eof) ?: error("解码返回空 图片不完整")
                        decodeBytes(image) ?: error("解码返回空")
                    }
                    ThumbPlan.PHOTO_FILE -> {
                        val dest = File(cacheDir, "thumb-${url.hashCode()}.part")
                        dest.parentFile?.mkdirs()
                        dest.outputStream().use { output ->
                            output.write(head)
                            ChunkCopy.copyAtMost(raw, output, THUMB_PHOTO_BYTES - head.size)
                        }
                        val truncated = dest.length() >= THUMB_PHOTO_BYTES
                        try {
                            if (truncated) {
                                DashcamLog.w("thumb", "照片超过上限，仍尝试解码已写入的 ${dest.length()} 字节 $url")
                            }
                            decodeFile(dest) ?: error("解码返回空")
                        } finally {
                            dest.delete()
                        }
                    }
                }
            }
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