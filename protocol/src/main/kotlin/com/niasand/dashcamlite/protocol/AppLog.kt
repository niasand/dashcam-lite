package com.niasand.dashcamlite.protocol

import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 进程内日志出口。协议层只负责格式化和脱敏，真正落盘由应用安装。 */
object DashcamLog {
    @Volatile
    var writer: ((String) -> Unit)? = null

    @Volatile
    var flusher: (() -> Unit)? = null

    @Volatile
    var session: String = "-"

    private var sessionSeq = 0

    @Synchronized
    fun beginSession(): String {
        sessionSeq += 1
        session = "S" + sessionSeq.toString().padStart(2, '0')
        return session
    }

    fun endSession() {
        session = "-"
    }

    fun flush() {
        runCatching { flusher?.invoke() }
    }

    fun i(tag: String, message: String, elapsedMs: Long? = null) = write("I", tag, message, elapsedMs)

    fun w(tag: String, message: String, elapsedMs: Long? = null) = write("W", tag, message, elapsedMs)

    fun e(tag: String, message: String, error: Throwable? = null, elapsedMs: Long? = null) {
        val detail = if (error == null) message else message + " | " + error.javaClass.simpleName + ": " + (error.message ?: "") + "\n" + error.stackTraceToString()
        write("E", tag, detail, elapsedMs)
    }

    fun snippet(text: String, limit: Int = 500): String {
        val flat = text.replace("\r", " ").replace("\n", " ")
        return if (flat.length <= limit) flat else flat.take(limit) + "…"
    }

    private fun write(level: String, tag: String, message: String, elapsedMs: Long?) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val cost = if (elapsedMs == null) "" else " ${elapsedMs}ms"
        val line = redactSecrets("$stamp $level/$tag $session$cost ${message}")
        writer?.invoke(line)
    }
}

fun formatExportSnapshot(
    versionName: String,
    versionCode: Int,
    model: String,
    android: String,
    freeBytes: Long,
    gateway: String,
    localIp: String,
    ssid: String,
    bound: Boolean,
    vendor: String,
    firmware: String,
): String = listOf(
    "导出快照",
    "app=$versionName ($versionCode)",
    "phone=$model Android $android",
    "freeBytes=$freeBytes",
    "gateway=${gateway.ifBlank { "-" }} localIp=${localIp.ifBlank { "-" }} ssid=${ssid.ifBlank { "-" }}",
    "bound=$bound vendor=${vendor.ifBlank { "-" }} firmware=${firmware.ifBlank { "-" }}",
).joinToString("\n")

fun redactSecrets(text: String): String {
    var out = text
    val keys = listOf("PASSPHRASE", "password", "passwd", "pwd", "passphrase")
    for (key in keys) {
        out = out.replace(Regex("(?i)($key\\s*[=:]\\s*)([^&\\s\"<]+)"), "$1***")
        out = out.replace(Regex("(?i)(<$key>)([^<]*)(</$key>)"), "$1***$3")
    }
    return out
}

/** 单文件写满后轮转。dashcam.log 是当前文件，dashcam.1.log 是上一份。 */
class RotatingLog(
    private val dir: File,
    private val maxBytes: Long = 4_500_000L,
    private val keep: Int = 4,
) {
    private val current: File get() = File(dir, "dashcam.log")

    @Synchronized
    fun append(line: String) {
        dir.mkdirs()
        if (current.exists() && current.length() >= maxBytes) rotate()
        current.appendText(redactSecrets(line) + "\n")
    }

    @Synchronized
    fun rotate() {
        if (!current.exists()) return
        File(dir, "dashcam.${keep - 1}.log").delete()
        for (index in keep - 2 downTo 1) {
            val from = File(dir, "dashcam.$index.log")
            if (from.exists()) from.renameTo(File(dir, "dashcam.${index + 1}.log"))
        }
        current.renameTo(File(dir, "dashcam.1.log"))
    }

    @Synchronized
    fun files(): List<File> {
        val found = mutableListOf<File>()
        for (index in keep - 1 downTo 1) {
            val file = File(dir, "dashcam.$index.log")
            if (file.exists()) found += file
        }
        if (current.exists()) found += current
        return found
    }

    @Synchronized
    fun mergedText(): String = files().joinToString("\n") { it.readText() }

    /** 只读各轮转文件尾部，避免把整份约 18 MB 日志一次性读进内存。 */
    @Synchronized
    fun tailBytes(maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val chunks = ArrayDeque<ByteArray>()
        var remaining = maxBytes
        for (file in files().asReversed()) {
            if (remaining <= 0) break
            val length = file.length()
            if (length <= 0L) continue
            val take = minOf(length, remaining.toLong()).toInt()
            val buf = ByteArray(take)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(length - take)
                raf.readFully(buf)
            }
            chunks.addFirst(buf)
            remaining -= take
        }
        if (chunks.isEmpty()) return ByteArray(0)
        val out = ByteArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        return out
    }

    @Synchronized
    fun tailText(maxBytes: Int): String = tailBytes(maxBytes).toString(Charsets.UTF_8)

    @Synchronized
    fun clear() {
        files().forEach { it.delete() }
        current.delete()
    }
}

object PreviewCache {
    const val MAX_BYTES: Long = 400L * 1024 * 1024

    /** 按最后修改时间删掉最旧的预览，直到总大小不超过上限。 */
    fun trim(dir: File, maxBytes: Long = MAX_BYTES) {
        if (!dir.isDirectory) return
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }.orEmpty()
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) break
            total -= file.length()
            file.delete()
        }
    }
}

fun encodeQueryValue(value: String): String =
    java.net.URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

fun encodeUrlPath(path: String): String =
    path.split('/').joinToString("/") { segment ->
        if (segment.isEmpty()) "" else encodeQueryValue(segment)
    }
