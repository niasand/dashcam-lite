package com.niasand.dashcamlite.protocol

/**
 * Novatek Live555 直播经常在 Content-Base 带尾部斜杠。
 * Media3 对原始 DESCRIBE URI 发 PLAY 时，部分固件会直接回 404。
 */
fun novatekRtspPlayUrlVariants(url: String): List<String> {
    val trimmed = url.trim()
    if (!trimmed.startsWith("rtsp", ignoreCase = true)) return listOf(trimmed)
    val out = linkedSetOf<String>()
    val without = trimmed.trimEnd('/')
    val withSlash = "$without/"
    out += withSlash
    out += without
    if (!without.endsWith(".mov", ignoreCase = true)) {
        out += "$without/xxx.mov/"
        out += "$without/xxx.mov"
    }
    return out.toList()
}

fun normalizePreferredLiveLink(link: String): String {
    val variants = novatekRtspPlayUrlVariants(link)
    return variants.first()
}