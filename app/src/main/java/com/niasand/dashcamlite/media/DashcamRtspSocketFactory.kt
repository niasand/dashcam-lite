package com.niasand.dashcamlite.media

import android.net.Network
import com.niasand.dashcamlite.net.DashcamLink
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/** 让 Media3 RTSP 控制信道走记录仪绑定的 Network。 */
class DashcamRtspSocketFactory(private val network: Network?) : SocketFactory() {
    override fun createSocket(): Socket {
        val socket = Socket()
        network?.bindSocket(socket)
        return socket
    }

    override fun createSocket(host: String?, port: Int): Socket {
        val socket = createSocket()
        socket.connect(java.net.InetSocketAddress(host, port), 8_000)
        return socket
    }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        createSocket(host?.hostAddress, port)

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createSocket(address?.hostAddress, port)

    companion object {
        fun current(): SocketFactory {
            val network = DashcamLink.current()
            return if (network == null) SocketFactory.getDefault() else DashcamRtspSocketFactory(network)
        }
    }
}