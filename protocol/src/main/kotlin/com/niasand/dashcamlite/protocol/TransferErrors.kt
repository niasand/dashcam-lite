package com.niasand.dashcamlite.protocol

import java.io.IOException
import java.util.concurrent.CancellationException

fun isUserCancelledTransfer(error: Throwable): Boolean {
    if (error is CancellationException) return true
    val name = error.javaClass.name
    if (name.contains("LeftCompositionCancellationException")) return true
    val text = generateSequence(error) { it.cause }
        .mapNotNull { it.message }
        .joinToString(" ")
    if (text.contains("已取消") || text.contains("Canceled", true) || text.contains("cancelled", true)) {
        return true
    }
    if (error is IOException && text.contains("Socket closed", true)) return true
    if (error is IOException && text.contains("Socket is closed", true)) return true
    return false
}