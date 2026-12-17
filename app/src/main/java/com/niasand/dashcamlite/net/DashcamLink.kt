package com.niasand.dashcamlite.net

import android.net.Network
import com.niasand.dashcamlite.protocol.HttpTransport
import com.niasand.dashcamlite.protocol.OkHttpTransport
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 控制指令、缩略图、下载和 MJPEG 都走这块网卡的 SocketFactory。
 * 只靠 bindProcessToNetwork 时，OkHttp 仍可能沿用默认网络的连接。
 */
object DashcamLink {
    private val bound = AtomicReference<Network?>(null)

    fun set(network: Network?) {
        bound.set(network)
    }

    fun current(): Network? = bound.get()

    fun bound(): Boolean = bound.get() != null

    /** 短指令。读超时要短，否则停止录像会和心跳一起挂住。 */
    fun transport(): HttpTransport = OkHttpTransport(client(readSeconds = 12, callSeconds = 18))

    /** 文件正文。不设整段 call 超时，读超时只限制两段数据之间的空隙。 */
    fun fileTransport(): HttpTransport = OkHttpTransport(client(readSeconds = 45, callSeconds = 0))

    fun client(): OkHttpClient = client(readSeconds = 20, callSeconds = 0)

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
