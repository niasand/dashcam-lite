package com.niasand.dashcamlite.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.protocol.bindEpochAccepts
import com.niasand.dashcamlite.protocol.dashcamWifiMatches
import com.niasand.dashcamlite.protocol.usableDashcamNetwork
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 记录仪热点经常没有互联网。请求里去掉 INTERNET 能力，这样没声明上网能力的热点也能匹配；
 * 已经声明 INTERNET 的热点仍然匹配，因为匹配规则是网卡能力覆盖请求，而不是请求必须缺这项能力。
 * 如果系统回调一直不来，就按目标网关或网段从现有 Wi-Fi 里挑，避免绑到别的热点。
 */
class WifiBinder(context: Context) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var targetHost: String = ""
    private var targetSsid: String = ""
    private var bindEpoch = 0
    @Volatile private var released = true
    private val bindDelivered = AtomicBoolean(false)

    fun rememberTarget(host: String, ssid: String) {
        targetHost = host.trim()
        targetSsid = ssid.trim().trim('"')
    }

    fun bindExistingWifi(onReady: (String?) -> Unit, onLost: (String) -> Unit) {
        release("rebind")
        bindDelivered.set(false)
        released = false
        logNetworks("绑定前")
        val request = wifiRequest()
        val epoch = ++bindEpoch
        val created = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                DashcamLog.i("wifi", "requestNetwork onAvailable $network caps=${capsText(network)}")
                accept(network, onReady, epoch)
            }

            override fun onUnavailable() {
                DashcamLog.w("wifi", "requestNetwork onUnavailable")
                if (!bindEpochAccepts(epoch, bindEpoch, released)) return
                if (!bindMatching(onReady, epoch)) main.post { onLost("没有可用的 Wi-Fi") }
            }

            override fun onLost(network: Network) {
                DashcamLog.w("wifi", "onLost $network")
                if (!bindEpochAccepts(epoch, bindEpoch, released)) return
                if (DashcamLink.current() != network) return
                DashcamLink.set(null)
                connectivity.bindProcessToNetwork(null)
                if (!reclaim(except = network)) main.post { onLost("记录仪 Wi-Fi 已断开") }
            }
        }
        callback = created
        DashcamLog.i("wifi", "requestNetwork 开始，不要求 INTERNET 能力，目标 $targetHost $targetSsid")
        connectivity.requestNetwork(request, created)
        main.postDelayed({
            if (!bindEpochAccepts(epoch, bindEpoch, released)) return@postDelayed
            if (DashcamLink.current() == null) {
                DashcamLog.w("wifi", "回调尚未到达，改为按网关和网段匹配现有 Wi-Fi")
                bindMatching(onReady, epoch)
            }
        }, 1500)
        main.postDelayed({
            if (!bindEpochAccepts(epoch, bindEpoch, released) || DashcamLink.current() != null) return@postDelayed
            if (bindDelivered.get()) return@postDelayed
            DashcamLog.w("wifi", "等待记录仪 Wi-Fi 超时")
            if (!bindMatching(onReady, epoch)) main.post { onLost("没有绑到记录仪 Wi-Fi") }
        }, 20000)
    }

    fun requestSsid(ssid: String, password: String, onReady: (String?) -> Unit, onLost: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 29) {
            bindExistingWifi(onReady, onLost)
            return
        }
        release("specifier")
        bindDelivered.set(false)
        released = false
        rememberTarget(targetHost, ssid)
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            if (password.isNotEmpty()) setWpa2Passphrase(password)
        }.build()
        val request = wifiRequest().let {
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec)
                .build()
        }
        val epoch = ++bindEpoch
        val created = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                DashcamLog.i("wifi", "specifier onAvailable $network")
                accept(network, onReady, epoch)
            }

            override fun onUnavailable() {
                DashcamLog.w("wifi", "specifier onUnavailable")
                if (!bindEpochAccepts(epoch, bindEpoch, released)) return
                main.post { onLost("系统未加入热点 $ssid") }
            }

            override fun onLost(network: Network) {
                if (!bindEpochAccepts(epoch, bindEpoch, released)) return
                if (DashcamLink.current() != network) return
                DashcamLink.set(null)
                connectivity.bindProcessToNetwork(null)
                if (!reclaim(except = network)) main.post { onLost("热点 $ssid 已断开") }
            }
        }
        callback = created
        connectivity.requestNetwork(request, created)
        main.postDelayed({
            if (!bindEpochAccepts(epoch, bindEpoch, released) || DashcamLink.current() != null) return@postDelayed
            DashcamLog.w("wifi", "加入热点 $ssid 超时")
            main.post { onLost("系统未加入热点 $ssid") }
        }, 20000)
    }

    fun hold() {
        reclaim()
    }

    fun reclaim(except: Network? = null): Boolean {
        if (!bindEpochAccepts(bindEpoch, bindEpoch, released)) {
            DashcamLog.i("wifi", "reclaim 忽略，绑定已释放")
            return false
        }
        val epoch = bindEpoch
        val current = DashcamLink.current()
        if (current != null && current != except && stillMatches(current) && usable(current)) {
            val ok = connectivity.bindProcessToNetwork(current)
            DashcamLink.markUsable(ok)
            DashcamLog.i("wifi", "reclaim 沿用 $current bind=$ok")
            return ok
        }
        if (current != null && current != except && (!usable(current) || !stillMatches(current))) {
            DashcamLog.w("wifi", "reclaim 跳过非记录仪网络 $current gateway=${gateway(current)} local=${localIps(current)}")
            DashcamLink.set(null)
            connectivity.bindProcessToNetwork(null)
        }
        val picked = pickNetwork(except)
        if (picked == null) {
            DashcamLog.w("wifi", "reclaim 没有匹配的记录仪 Wi-Fi")
            DashcamLink.markUsable(false)
            return false
        }
        if (!bindEpochAccepts(epoch, bindEpoch, released)) {
            DashcamLog.i("wifi", "reclaim 忽略迟到结果 epoch=$epoch now=$bindEpoch")
            return false
        }
        DashcamLink.set(picked)
        val ok = connectivity.bindProcessToNetwork(picked)
        DashcamLink.markUsable(ok && usable(picked))
        DashcamLog.i("wifi", "reclaim 改绑 $picked bind=$ok gateway=${gateway(picked)} caps=${capsText(picked)}")
        return ok
    }

    fun currentSsidForLog(): String = currentSsid()

    fun localIpv4(): String {
        val network = DashcamLink.current() ?: return ""
        val link = connectivity.getLinkProperties(network) ?: return ""
        return link.linkAddresses.mapNotNull { (it.address as? Inet4Address)?.hostAddress }.firstOrNull().orEmpty()
    }

    fun currentWifiHost(): String? {
        val network = pickNetwork(null) ?: connectivity.activeNetwork
        return network?.let { gateway(it) }
    }

    fun boundEndpoint(): Pair<String?, List<String>> {
        val network = DashcamLink.current() ?: return null to emptyList()
        val link = connectivity.getLinkProperties(network) ?: return null to emptyList()
        val gateway = link.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress
        val own = link.linkAddresses.mapNotNull { (it.address as? Inet4Address)?.hostAddress }
        return gateway to own
    }

    fun release(reason: String) {
        DashcamLog.i("wifi", "release $reason")
        released = true
        bindEpoch++
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
        DashcamLink.set(null)
        DashcamLink.markUsable(false)
        connectivity.bindProcessToNetwork(null)
    }

    private fun wifiRequest(): NetworkRequest =
        NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

    private fun accept(network: Network, onReady: (String?) -> Unit, epoch: Int) {
        if (!bindEpochAccepts(epoch, bindEpoch, released)) {
            DashcamLog.i("wifi", "忽略迟到的绑定回调 epoch=$epoch now=$bindEpoch released=$released")
            return
        }
        if (!stillMatches(network)) {
            DashcamLog.w("wifi", "拒绝绑定非记录仪网络 $network gateway=${gateway(network)} local=${localIps(network)} 目标=$targetHost validated=${isValidated(network)}")
            return
        }
        DashcamLink.set(network)
        val ok = connectivity.bindProcessToNetwork(network)
        DashcamLink.markUsable(ok)
        val host = gateway(network)
        DashcamLog.i(
            "wifi",
            "bindProcessToNetwork=$ok gateway=$host local=${localIpv4()} ssid=${currentSsid()} caps=${capsText(network)}",
        )
        if (!bindDelivered.compareAndSet(false, true)) {
            DashcamLog.i("wifi", "忽略重复 onReady gateway=$host")
            return
        }
        main.post { onReady(host) }
    }

    private fun bindMatching(onReady: (String?) -> Unit, epoch: Int): Boolean {
        if (!bindEpochAccepts(epoch, bindEpoch, released)) return false
        val picked = pickNetwork(null) ?: return false
        accept(picked, onReady, epoch)
        return DashcamLink.current() != null
    }

    private fun pickNetwork(except: Network?): Network? {
        val wifi = connectivity.allNetworks.filter { it != except && isWifi(it) && usable(it) }
        return wifi.firstOrNull { stillMatches(it) }
    }

    private fun usable(network: Network): Boolean =
        usableDashcamNetwork(gateway(network), localIps(network), targetHost)

    private fun localIps(network: Network): List<String> {
        val link = connectivity.getLinkProperties(network) ?: return emptyList()
        return link.linkAddresses.mapNotNull { (it.address as? Inet4Address)?.hostAddress }
    }

    private fun stillMatches(network: Network): Boolean =
        dashcamWifiMatches(gateway(network), localIps(network), targetHost, isValidated(network))

    private fun logNetworks(reason: String) {
        connectivity.allNetworks.forEach { network ->
            DashcamLog.i("wifi", "$reason $network wifi=${isWifi(network)} validated=${isValidated(network)} gw=${gateway(network)} caps=${capsText(network)}")
        }
        DashcamLog.i("wifi", "$reason ssid=${currentSsid()}")
    }

    private fun currentSsid(): String {
        val wifi = appContext.getSystemService(WifiManager::class.java) ?: return ""
        return wifi.connectionInfo?.ssid?.trim('"').orEmpty()
    }

    private fun capsText(network: Network): String {
        val caps = connectivity.getNetworkCapabilities(network) ?: return "无"
        return caps.toString()
    }

    private fun isWifi(network: Network): Boolean {
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun isValidated(network: Network): Boolean {
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun gateway(network: Network): String? {
        val link = connectivity.getLinkProperties(network) ?: return null
        val route = link.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
        return (route?.gateway as? Inet4Address)?.hostAddress
    }
}
