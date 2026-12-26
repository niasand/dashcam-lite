package com.niasand.dashcamlite.protocol

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

const val LOG_UPLOAD_MAX_RAW_BYTES = 512 * 1024

data class LogUploadPackage(
    val logId: String,
    val jsonBody: String,
    val rawBytes: Int,
    val gzipBytes: Int,
    val truncated: Boolean,
)

fun webhookSecretMissing(secret: String?): Boolean = secret.isNullOrBlank()

fun webhookUrlProblem(url: String): String? {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return "请填写 Webhook 地址"
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return "Webhook 地址无效"
    val scheme = uri.scheme?.lowercase().orEmpty()
    if (scheme != "https" && scheme != "http") return "Webhook 地址必须是 http 或 https"
    if (uri.host.isNullOrBlank()) return "Webhook 地址缺少主机名"
    return null
}

/**
 * 已绑定记录仪 Wi-Fi 时，上传只能走蜂窝网。
 * 蜂窝要不到就失败，不要回退到进程当前绑定的无网热点。
 */
fun uploadMustUseCellular(dashcamBound: Boolean): Boolean = dashcamBound

fun cellularUploadUnavailableMessage(): String =
    "需要开启移动数据，或先断开记录仪 Wi-Fi 后再上传日志。"

fun newLogUploadId(now: Date = Date(), randomHex: String = randomLogSuffix()): String {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
    return "dc-$stamp-$randomHex"
}

fun randomLogSuffix(): String = Random.nextInt(0x10000).toString(16).padStart(4, '0')

/**
 * 截断末尾、GZIP、Base64，组装 Webhook JSON。不写入任何密钥。
 */
fun buildLogUploadPackage(
    rawUtf8: ByteArray,
    note: String,
    appVersion: String,
    device: String,
    logId: String = newLogUploadId(),
): LogUploadPackage {
    val truncated = rawUtf8.size > LOG_UPLOAD_MAX_RAW_BYTES
    val kept = if (truncated) {
        rawUtf8.copyOfRange(rawUtf8.size - LOG_UPLOAD_MAX_RAW_BYTES, rawUtf8.size)
    } else {
        rawUtf8
    }
    val gzip = gzipBytes(kept)
    val b64 = androidBase64NoWrap(gzip)
    val json = buildString {
        append('{')
        append("\"logId\":").append(jsonString(logId)).append(',')
        append("\"appVersion\":").append(jsonString(appVersion)).append(',')
        append("\"device\":").append(jsonString(device)).append(',')
        append("\"note\":").append(jsonString(note.trim())).append(',')
        append("\"rawBytes\":").append(rawUtf8.size).append(',')
        append("\"gzipBytes\":").append(gzip.size).append(',')
        append("\"truncated\":").append(truncated).append(',')
        append("\"logGzipBase64\":").append(jsonString(b64))
        append('}')
    }
    return LogUploadPackage(logId, json, rawUtf8.size, gzip.size, truncated)
}

fun gzipBytes(input: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(input.size / 4 + 64)
    GZIPOutputStream(out).use { gzip -> gzip.write(input) }
    return out.toByteArray()
}

/** 与 Android Base64.NO_WRAP 一致，便于协议层单测。 */
fun androidBase64NoWrap(bytes: ByteArray): String =
    java.util.Base64.getEncoder().encodeToString(bytes)

fun jsonString(value: String): String = buildString {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append(String.format("\\u%04x", ch.code)) else append(ch)
        }
    }
    append('"')
}