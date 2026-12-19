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

    private val commands = OkHttpTransport { client(readSeconds = 12, callSeconds = 18) }
    private val files = OkHttpTransport { client(readSeconds = 20, callSeconds = 0) }

    fun set(network: Network?) {
        bound.set(network)
        DashcamLog.i("net", "绑定网络句柄 ${network ?: "无"}")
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
        if (callSeconds > 0) builder.callTimeout(callSeconds, seconds)
        return builder.build()
    }
}
