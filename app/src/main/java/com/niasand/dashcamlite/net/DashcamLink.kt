package com.niasand.dashcamlite.net

import android.net.Network
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.HttpTransport
import com.niasand.dashcamlite.protocol.OkHttpTransport
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 每次请求都按当前绑定的记录仪网络新建客户端。
 * 重新 reclaim 之后，协议客户端不会继续拿着旧 Network 的 socketFactory。
 */
object DashcamLink {
    private val bound = AtomicReference<Network?>(null)
    private val active = AtomicReference<Call?>(null)
    @Volatile var usable: Boolean = false
        private set

    private val commands = OkHttpTransport { client(readSeconds = 12, callSeconds = 18) }
    private val files = OkHttpTransport { client(readSeconds = 20, callSeconds = 0) }

    fun set(network: Network?) {
        bound.set(network)
        if (network == null) usable = false
        DashcamLog.i("net", "绑定网络句柄 ${network ?: "无"}")
    }

    fun markUsable(value: Boolean) {
        usable = value && bound.get() != null
    }

    fun current(): Network? = bound.get()

    fun bound(): Boolean = bound.get() != null

    fun transport(): HttpTransport = commands

    fun fileTransport(): HttpTransport = files

    fun client(): OkHttpClient = client(readSeconds = 20, callSeconds = 0)

    fun track(call: Call) {
        active.set(call)
    }

    fun cancelActive() {
        commands.cancelActive()
        files.cancelActive()
        active.getAndSet(null)?.cancel()
        DashcamLog.w("net", "已取消进行中的请求")
    }

    private fun client(readSeconds: Long, callSeconds: Long): OkHttpClient {
        val network = bound.get() ?: error("未绑定记录仪 Wi-Fi，请求会走蜂窝网络并超时")
        val seconds = TimeUnit.SECONDS
        val builder = OkHttpClient.Builder()
            .connectTimeout(8, seconds)
            .readTimeout(readSeconds, seconds)
            .writeTimeout(20, seconds)
            .retryOnConnectionFailure(false)
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).toList()
            })
            .eventListenerFactory { TimingListener() }
        if (callSeconds > 0) builder.callTimeout(callSeconds, seconds)
        return builder.build()
    }

    /** 每次请求记一条耗时拆分。心跳成功且不慢时不记，避免刷屏。 */
    private class TimingListener : okhttp3.EventListener() {
        private var callAt = 0L
        private var dnsAt = 0L
        private var connectAt = 0L
        private var dnsMs = -1L
        private var connectMs = -1L
        private var headerMs = -1L
        private var url = ""

        override fun callStart(call: Call) {
            callAt = System.currentTimeMillis()
            url = call.request().url.toString()
        }

        override fun dnsStart(call: Call, domainName: String) {
            dnsAt = System.currentTimeMillis()
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            dnsMs = System.currentTimeMillis() - dnsAt
        }

        override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
            connectAt = System.currentTimeMillis()
        }

        override fun connectEnd(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: okhttp3.Protocol?) {
            connectMs = System.currentTimeMillis() - connectAt
        }

        override fun connectFailed(
            call: Call,
            inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy,
            protocol: okhttp3.Protocol?,
            ioe: java.io.IOException,
        ) {
            connectMs = System.currentTimeMillis() - connectAt
            DashcamLog.w("http", "TCP 建连失败 $url dns=${dnsMs}ms connect=${connectMs}ms ${ioe.javaClass.simpleName}: ${ioe.message}")
        }

        override fun responseHeadersEnd(call: Call, response: okhttp3.Response) {
            headerMs = System.currentTimeMillis() - callAt
        }

        override fun callEnd(call: Call) {
            val total = System.currentTimeMillis() - callAt
            if (quietHeartbeat() && total < 1500) return
            DashcamLog.i("http", "耗时 $url dns=${dnsMs}ms tcp=${connectMs}ms 响应头=${headerMs}ms 总计=${total}ms")
        }

        override fun callFailed(call: Call, ioe: java.io.IOException) {
            val total = System.currentTimeMillis() - callAt
            DashcamLog.w("http", "请求失败 $url dns=${dnsMs}ms tcp=${connectMs}ms 响应头=${headerMs}ms 总计=${total}ms ${ioe.javaClass.simpleName}: ${ioe.message}")
        }

        private fun quietHeartbeat(): Boolean =
            url.contains("cmd=3016") || url.contains("type=hbt") || url.contains("checkconnect")
    }
}
