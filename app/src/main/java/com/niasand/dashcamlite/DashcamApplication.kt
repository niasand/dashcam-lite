package com.niasand.dashcamlite

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.niasand.dashcamlite.log.AppLogStore
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.session.DashcamRuntime

class DashcamApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLogStore.install(this)
        watchDefaultNetwork()
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                DashcamLog.i("app", "回到前台")
            }

            override fun onStop(owner: LifecycleOwner) {
                DashcamLog.i("app", "进入后台")
                AppLogStore.flush()
                // 与原版 PlayActivity.onPause 一样：离开界面就恢复录像，连接先保持。
                if (DashcamRuntime.client != null) {
                    Thread({
                        runCatching { DashcamRuntime.ensureRecording() }
                    }, "dashcam-bg-resume").start()
                }
            }
        })
    }

    private fun watchDefaultNetwork() {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return
        var last = ""
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = note("默认网络可用 $network")
            override fun onLost(network: Network) = note("默认网络断开 $network")
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                note("默认网络变化 $network wifi=$wifi cellular=$cell validated=$validated")
            }

            private fun note(text: String) {
                if (text == last) return
                last = text
                DashcamLog.i("net", text)
            }
        })
    }
}
