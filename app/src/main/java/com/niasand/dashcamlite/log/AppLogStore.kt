package com.niasand.dashcamlite.log

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.niasand.dashcamlite.BuildConfig
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.LOG_UPLOAD_MAX_RAW_BYTES
import com.niasand.dashcamlite.protocol.RotatingLog
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object AppLogStore {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dashcam-log").apply { isDaemon = true }
    }
    private lateinit var log: RotatingLog
    private lateinit var app: Context

    @Volatile
    var snapshot: (() -> String)? = null

    fun install(context: Context) {
        if (this::log.isInitialized) return
        app = context.applicationContext
        log = RotatingLog(File(app.filesDir, "logs"))
        DashcamLog.writer = { line ->
            executor.execute {
                runCatching { log.append(line) }
            }
        }
        DashcamLog.flusher = { flush() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            flush()
            runCatching {
                log.append(
                    "${System.currentTimeMillis()} E/crash thread=${thread.name}\n${error.stackTraceToString()}",
                )
            }
            previous?.uncaughtException(thread, error)
        }
        DashcamLog.i(
            "app",
            "启动 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}",
        )
    }

    /** 等到此刻之前排队的日志都写进文件。不要在日志线程自己调用。 */
    fun flush() {
        if (!this::log.isInitialized) return
        if (Thread.currentThread().name == "dashcam-log") return
        val done = CountDownLatch(1)
        executor.execute { done.countDown() }
        runCatching { done.await(2, TimeUnit.SECONDS) }
    }

    fun recentText(limit: Int = 12_000): String {
        val text = runCatching { log.tailText(limit * 4) }.getOrDefault("")
        return if (text.length <= limit) text else text.takeLast(limit)
    }

    fun clear() {
        runCatching { log.clear() }
        DashcamLog.i("app", "日志已清空")
    }

    fun mergedFile(maxBytes: Int = LOG_UPLOAD_MAX_RAW_BYTES): File {
        val out = File(app.cacheDir, "dashcam-lite-log.txt")
        val head = runCatching { snapshot?.invoke() }.getOrNull().orEmpty()
        val body = log.tailText(maxBytes)
        out.writeText(if (head.isBlank()) body else head + "\n\n" + body)
        return out
    }

    /** 诊断日志 UTF-8 尾部（含快照头），供上传 Webhook。 */
    fun fullDiagnosticUtf8(): ByteArray {
        flush()
        return mergedFile(LOG_UPLOAD_MAX_RAW_BYTES).readBytes()
    }

    fun share(context: Context) {
        flush()
        val file = mergedFile()
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun saveToDownloads(): String {
        flush()
        val bytes = mergedFile().readBytes()
        val name = "dashcam-lite-log.txt"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DashcamLite")
            }
            val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("系统没有返回下载目录地址")
            app.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: error("打不开下载目录")
            return "Download/DashcamLite/$name"
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DashcamLite")
        dir.mkdirs()
        val dest = File(dir, name)
        dest.writeBytes(bytes)
        return dest.absolutePath
    }
}
