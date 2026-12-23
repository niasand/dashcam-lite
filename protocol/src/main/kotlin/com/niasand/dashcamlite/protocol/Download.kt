package com.niasand.dashcamlite.protocol

import java.io.File
import java.io.InputStream
import java.io.OutputStream

object DownloadPlan {
    fun rangeHeader(existingBytes: Long): String? =
        if (existingBytes > 0) "bytes=$existingBytes-" else null

    fun appendResponse(code: Int): Boolean = code == 206
}

object ChunkCopy {
    const val BUFFER_BYTES = 8 * 1024

    /** 每次最多读 [BUFFER_BYTES]，不会把整个文件放进一个数组。 */
    fun copy(input: InputStream, output: OutputStream, onBytes: (Long) -> Unit = {}): Long {
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) {
                output.write(buffer, 0, read)
                total += read
                onBytes(total)
            }
        }
        return total
    }

    /** 和 [copy] 一样按小块读，但写满 [maxBytes] 就停，不会把后续内容拉进内存。 */
    fun copyAtMost(input: InputStream, output: OutputStream, maxBytes: Long, onBytes: (Long) -> Unit = {}): Long {
        if (maxBytes <= 0L) return 0L
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (total < maxBytes) {
            val want = minOf(BUFFER_BYTES.toLong(), maxBytes - total).toInt()
            val read = input.read(buffer, 0, want)
            if (read < 0) break
            if (read > 0) {
                output.write(buffer, 0, read)
                total += read
                onBytes(total)
            }
        }
        return total
    }
}

class FileDownloader(private val http: HttpTransport) {
    fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        try {
            http.writeToFile(url, dest, onProgress)
        } catch (error: Throwable) {
            throw IllegalStateException("下载失败 ${url.substringBefore('?')}：${error.message}", error)
        }
    }

    /**
     * 记录仪多数不支持 Range，带 Range 会直接 416。这里每次都整文件重下，
     * 并在正文是 XML 错误时换下一个地址。
     */
    fun downloadFirst(
        urls: List<String>,
        dest: File,
        listedSize: Long = 0L,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): String {
        val targets = urls.distinct()
        var last: Throwable? = null
        val started = System.currentTimeMillis()
        for (url in targets) {
            val attemptAt = System.currentTimeMillis()
            try {
                if (dest.exists()) dest.delete()
                http.writeFresh(url, dest, onProgress)
                val head = dest.inputStream().use { it.readNBytes(200) }
                if (looksLikeCameraErrorBody(head, dest.length())) {
                    last = IllegalStateException("HTTP 200 但不是视频或照片 $url")
                    DashcamLog.w("download", "候选不是媒体 $url bytes=${dest.length()}", System.currentTimeMillis() - attemptAt)
                    continue
                }
                if (!downloadComplete(dest.length(), reportedTotal = -1L, listedSize = listedSize)) {
                    last = IllegalStateException("下载不完整 $url 实际=${dest.length()} 列表=$listedSize")
                    DashcamLog.w("download", "候选不完整 $url bytes=${dest.length()} 列表=$listedSize", System.currentTimeMillis() - attemptAt)
                    break
                }
                DashcamLog.i("download", "候选成功 $url bytes=${dest.length()}", System.currentTimeMillis() - attemptAt)
                return url
            } catch (error: Throwable) {
                last = error
                DashcamLog.e("download", "候选失败 $url bytes=${dest.length()}", error, System.currentTimeMillis() - attemptAt)
                if (!shouldRetryDownload(error)) break
                if (System.currentTimeMillis() - started > DOWNLOAD_FALLBACK_BUDGET_MS) {
                    DashcamLog.w("download", "备用地址预算用完，停止继续尝试")
                    break
                }
            }
        }
        val tried = targets.joinToString(" | ") { it.substringBefore('?') }
        throw IllegalStateException("下载失败 $tried：${last?.message ?: "没有可用地址"}", last)
    }
}
