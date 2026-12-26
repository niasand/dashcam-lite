package com.niasand.dashcamlite.log

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.InetAddress
import com.niasand.dashcamlite.BuildConfig
import com.niasand.dashcamlite.net.DashcamLink
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.buildLogUploadPackage
import com.niasand.dashcamlite.protocol.cellularUploadUnavailableMessage
import com.niasand.dashcamlite.protocol.rethrowIfCancelled
import com.niasand.dashcamlite.protocol.uploadMustUseCellular
import com.niasand.dashcamlite.protocol.webhookSecretMissing
import com.niasand.dashcamlite.protocol.webhookUrlProblem
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

sealed class LogUploadResult {
    data class Success(val logId: String, val message: String) : LogUploadResult()
    data class NeedSecret(val message: String) : LogUploadResult()
    data class Failure(val message: String) : LogUploadResult()
}

class LogWebhookUploader(private val context: Context) {
    private val app = context.applicationContext
    private val settings = WebhookLogSettings(app)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    suspend fun upload(note: String, secretOverride: String? = null): LogUploadResult {
        val secret = secretOverride?.trim()?.takeIf { it.isNotEmpty() } ?: settings.bearerSecret()
        if (webhookSecretMissing(secret)) {
            return LogUploadResult.NeedSecret("请先填写 Webhook 密钥（仅保存在本机）。")
        }
        val url = settings.webhookUrl()
        webhookUrlProblem(url)?.let { return LogUploadResult.Failure(it) }
        val raw = AppLogStore.fullDiagnosticUtf8()
        val device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} Android ${android.os.Build.VERSION.RELEASE} (sdk=${android.os.Build.VERSION.SDK_INT})"
        val pkg = buildLogUploadPackage(
            rawUtf8 = raw,
            note = note,
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            device = device,
        )
        DashcamLog.i("upload", "准备上传 logId=${pkg.logId} raw=${pkg.rawBytes} gzip=${pkg.gzipBytes} truncated=${pkg.truncated}")
        val preferCellular = uploadMustUseCellular(DashcamLink.bound())
        val cellular = if (preferCellular) requestCellularNetwork(8_000) else null
        if (preferCellular && cellular?.network == null) {
            cellular?.release()
            return LogUploadResult.Failure(cellularUploadUnavailableMessage())
        }
        try {
            val client = buildClient(cellular?.network)
            val body = pkg.jsonBody.toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $secret")
                .header("Content-Type", "application/json")
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                val code = response.code
                val snippet = response.body?.string()?.take(200).orEmpty()
                DashcamLog.i("upload", "HTTP $code logId=${pkg.logId} via=${if (cellular?.network != null) "蜂窝" else "默认"}")
                return when (code) {
                    in 200..299 -> LogUploadResult.Success(
                        pkg.logId,
                        "已上传（编号 ${pkg.logId}），AI 正在自动分析修复",
                    )
                    401, 403 -> LogUploadResult.Failure("密钥无效，请重新填写 Webhook 密钥")
                    else -> LogUploadResult.Failure("上传失败 HTTP $code${if (snippet.isNotBlank()) "：$snippet" else ""}")
                }
            }
        } catch (error: java.net.SocketTimeoutException) {
            return LogUploadResult.Failure("上传超时：请确认蜂窝网络可用")
        } catch (error: java.net.UnknownHostException) {
            return LogUploadResult.Failure("无法解析服务器地址：${error.message ?: "无网络"}")
        } catch (error: java.io.IOException) {
            return LogUploadResult.Failure("网络错误：${error.message ?: error.javaClass.simpleName}")
        } catch (error: Exception) {
            rethrowIfCancelled(error)
            return LogUploadResult.Failure("上传失败：${error.message ?: error.javaClass.simpleName}")
        } finally {
            cellular?.release()
        }
    }

    private fun buildClient(network: Network?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
        if (network != null) {
            val bound = network
            builder.socketFactory(bound.socketFactory)
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    bound.getAllByName(hostname).toList()
            })
        }
        return builder.build()
    }

    private data class CellularLease(val network: Network?, val callback: ConnectivityManager.NetworkCallback)

    private suspend fun requestCellularNetwork(timeoutMs: Long): CellularLease? = suspendCancellableCoroutine { cont ->
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val delivered = AtomicBoolean(false)
        lateinit var callback: ConnectivityManager.NetworkCallback
        fun complete(lease: CellularLease?) {
            if (!delivered.compareAndSet(false, true)) return
            if (cont.isActive) cont.resume(lease)
        }
        callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                DashcamLog.i("upload", "已请求到蜂窝网络 $network")
                complete(CellularLease(network, this))
            }

            override fun onUnavailable() {
                DashcamLog.w("upload", "8 秒内没有蜂窝网")
                complete(CellularLease(null, this))
            }

            override fun onLost(network: Network) {
                DashcamLog.w("upload", "蜂窝网络断开 $network")
                complete(CellularLease(null, this))
            }
        }
        try {
            connectivity.requestNetwork(request, callback, timeoutMs.toInt())
        } catch (error: Exception) {
            DashcamLog.w("upload", "requestNetwork 失败 ${error.message}")
            complete(null)
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
    }

    private fun CellularLease.release() {
        runCatching { connectivity.unregisterNetworkCallback(callback) }
    }
}
