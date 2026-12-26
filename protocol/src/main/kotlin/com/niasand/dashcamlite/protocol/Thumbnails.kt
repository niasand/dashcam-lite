package com.niasand.dashcamlite.protocol

import java.io.ByteArrayOutputStream
import java.io.InputStream

enum class ThumbPlan {
    /** 小图，前缀本身就能解码。 */
    INLINE,
    /** 照片原图。按块写到临时文件再抽样解码，不把整张图放进一个字节数组。 */
    PHOTO_FILE,
    /** 录像或未知正文。只在已读到的前缀里找内嵌 JPEG。 */
    EMBEDDED,
    SKIP,
}

const val THUMB_INLINE_BYTES = 512 * 1024
const val THUMB_PHOTO_BYTES = 32L * 1024 * 1024

fun isJpegMagic(magic: ByteArray): Boolean =
    magic.size >= 3 &&
        magic[0] == 0xFF.toByte() &&
        magic[1] == 0xD8.toByte() &&
        magic[2] == 0xFF.toByte()

/** MPEG-TS 188 字节包以 0x47 同步。 */
fun isMpegTsMagic(magic: ByteArray): Boolean =
    magic.isNotEmpty() && magic[0] == 0x47.toByte()

fun isPngMagic(magic: ByteArray): Boolean =
    magic.size >= 4 &&
        magic[0] == 0x89.toByte() &&
        magic[1] == 0x50.toByte() &&
        magic[2] == 0x4E.toByte() &&
        magic[3] == 0x47.toByte()

/**
 * Content-Length 大于 2MB 不再直接放弃。
 * 缩略图接口有时仍返回很短的 JPEG，但把头写成整段录像的大小。
 * 那种情况标成 INLINE，调用方最多再读 [THUMB_INLINE_BYTES]。
 */
fun thumbPlan(contentLength: Long?, magic: ByteArray): ThumbPlan {
    if (isJpegMagic(magic) || isPngMagic(magic)) {
        return when {
            contentLength == null -> ThumbPlan.PHOTO_FILE
            contentLength <= THUMB_INLINE_BYTES -> ThumbPlan.INLINE
            contentLength <= THUMB_PHOTO_BYTES -> ThumbPlan.PHOTO_FILE
            else -> ThumbPlan.INLINE
        }
    }
    if (isMpegTsMagic(magic)) return ThumbPlan.SKIP
    if (magic.size >= 3) return ThumbPlan.EMBEDDED
    return ThumbPlan.SKIP
}

data class BoundedRead(val bytes: ByteArray, val eof: Boolean)

fun readAtMost(input: InputStream, maxBytes: Int): BoundedRead {
    if (maxBytes <= 0) return BoundedRead(ByteArray(0), false)
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var left = maxBytes
    while (left > 0) {
        val read = input.read(buffer, 0, minOf(buffer.size, left))
        if (read < 0) return BoundedRead(out.toByteArray(), eof = true)
        if (read == 0) continue
        out.write(buffer, 0, read)
        left -= read
    }
    return BoundedRead(out.toByteArray(), eof = false)
}

fun concatBytes(head: ByteArray, tail: ByteArray): ByteArray {
    val out = ByteArray(head.size + tail.size)
    System.arraycopy(head, 0, out, 0, head.size)
    System.arraycopy(tail, 0, out, head.size, tail.size)
    return out
}

fun jpegHasEoi(data: ByteArray): Boolean =
    data.size >= 4 && data[data.size - 2] == 0xFF.toByte() && data[data.size - 1] == 0xD9.toByte()

/**
 * 前缀能解码成图片时返回这段字节。
 * 流还没结束、也看不到 JPEG 结束标记时返回 null，调用方不能把剩下的录像读进内存。
 */
fun inlineImage(prefix: ByteArray, prefixEof: Boolean): ByteArray? {
    if (!isJpegMagic(prefix) && !isPngMagic(prefix)) return findEmbeddedJpeg(prefix)
    if (prefixEof || jpegHasEoi(prefix)) return prefix
    return null
}

fun findEmbeddedJpeg(data: ByteArray, minBytes: Int = 80, maxBytes: Int = 400_000): ByteArray? {
    if (data.size < minBytes) return null
    val limit = data.size - 1
    var i = 0
    while (i < limit - 3) {
        if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte() && data[i + 2] == 0xFF.toByte()) {
            var j = i + 3
            while (j < limit) {
                if (data[j] == 0xFF.toByte() && data[j + 1] == 0xD9.toByte()) {
                    val end = j + 2
                    val size = end - i
                    if (size in minBytes..maxBytes) return data.copyOfRange(i, end)
                    break
                }
                j++
            }
        }
        i++
    }
    return null
}

fun thumbSampleSize(width: Int, height: Int, targetEdge: Int = 240): Int {
    if (width <= 0 || height <= 0) return 4
    var sample = 1
    val edge = targetEdge.coerceAtLeast(1)
    while (width / (sample * 2) >= edge && height / (sample * 2) >= edge && sample < 64) {
        sample *= 2
    }
    return sample
}

/** 缩略图地址。联咏先试文件上的 cmd=4001，再试带原始路径的同一命令，最后才是文件本身。 */
fun thumbCandidates(vendor: String, host: String, file: MediaFile): List<String> {
    val dedicated = when (vendor) {
        "novatek", "ark" -> listOfNotNull(
            file.thumbUrl?.takeIf { it.isNotBlank() },
            file.remotePath.takeIf { it.isNotBlank() }?.let { "http://$host/?custom=1&cmd=4001&str=${encodeQueryValue(it)}" },
        )
        else -> listOfNotNull(file.thumbUrl?.takeIf { it.isNotBlank() })
    }
    return (dedicated + file.url).map { it.trim() }.filter { it.startsWith("http", true) }.distinct()
}
