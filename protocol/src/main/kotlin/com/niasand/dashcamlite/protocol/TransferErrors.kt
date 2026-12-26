package com.niasand.dashcamlite.protocol

import java.io.IOException
import java.util.concurrent.CancellationException

fun Throwable.isCoroutineCancellation(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if (current is CancellationException) return true
        if (current.javaClass.name.contains("CancellationException")) return true
        current = current.cause
    }
    return false
}

fun rethrowIfCancelled(error: Throwable) {
    if (error.isCoroutineCancellation()) throw error
}

inline fun <T> runCatchingKeepCancel(block: () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (error: Throwable) {
        rethrowIfCancelled(error)
        Result.failure(error)
    }
}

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