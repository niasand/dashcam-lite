package com.niasand.dashcamlite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.ChunkCopy
import com.niasand.dashcamlite.protocol.MediaFile
import com.niasand.dashcamlite.protocol.THUMB_INLINE_BYTES
import com.niasand.dashcamlite.protocol.THUMB_PHOTO_BYTES
import com.niasand.dashcamlite.protocol.ThumbPlan
import com.niasand.dashcamlite.protocol.concatBytes
import com.niasand.dashcamlite.protocol.findEmbeddedJpeg
import com.niasand.dashcamlite.protocol.inlineImage
import com.niasand.dashcamlite.protocol.looksLikeCameraErrorBody
import com.niasand.dashcamlite.protocol.readAtMost
import com.niasand.dashcamlite.protocol.thumbCandidates
import com.niasand.dashcamlite.protocol.thumbPlan
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.thumbSampleSize
import com.niasand.dashcamlite.session.DashcamRuntime
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 一次只拉一个缩略图，并在请求期间停心跳。
 * 图片最多留在 512KB 内存里；更大的照片写到临时文件再抽样解码。录像只扫描前缀里的 JPEG。
 */
object ThumbLoader {
    private val gate = Any()

    fun load(cacheDir: File, vendor: String, host: String, file: MediaFile): Bitmap? {
        val urls = thumbCandidates(vendor, host, file)
        synchronized(gate) {
            for (url in urls) {
                val bitmap = runCatching {
                    DashcamRuntime.withCamera { fetch(cacheDir, url) }
                }.getOrNull()
                if (bitmap != null) return bitmap
                DashcamLog.w("thumb", "这个地址没有得到图片 $url")
            }
        }
        return null
    }

    private fun fetch(cacheDir: File, url: String): Bitmap? {
        val client = DashcamLink.client().newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        client.newCall(Request.Builder().url(url).header("Connection", "close").build()).execute().use { response ->
            val length = response.body?.contentLength()?.takeIf { it >= 0 }
            DashcamLog.i("thumb", "URL $url http=${response.code} length=$length type=${response.header("Content-Type")}")
            if (response.code !in 200..299) return null
            val body = response.body ?: return null
            body.byteStream().use { raw ->
                val sniffed = ByteArray(16)
                val read = raw.read(sniffed)
                if (read <= 0) return null
                val head = if (read == sniffed.size) sniffed else sniffed.copyOf(read)
                if (looksLikeCameraErrorBody(head, length ?: head.size.toLong())) return null
                val plan = thumbPlan(length, head)
                DashcamLog.i("thumb", "解码分支 $plan $url")
                return when (plan) {
                    ThumbPlan.SKIP -> null
                    ThumbPlan.EMBEDDED -> {
                        val rest = readAtMost(raw, THUMB_INLINE_BYTES - head.size)
                        val jpeg = findEmbeddedJpeg(concatBytes(head, rest.bytes)) ?: return null
                        decodeBytes(jpeg)
                    }
                    ThumbPlan.INLINE -> {
                        val rest = readAtMost(raw, (THUMB_INLINE_BYTES - head.size).coerceAtLeast(0))
                        val image = inlineImage(concatBytes(head, rest.bytes), rest.eof) ?: return null
                        decodeBytes(image)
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
                            decodeFile(dest)
                        } finally {
                            dest.delete()
                        }
                    }
                }
            }
        }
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
