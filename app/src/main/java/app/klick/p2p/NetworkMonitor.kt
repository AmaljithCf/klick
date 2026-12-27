package app.klick.p2p

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Debounced ConnectivityManager monitor for smooth Wi-Fi ↔ 4G/5G handoffs.
 * Avoids thrashing iroh during brief radio transitions and refreshes endpoints + queued sends once settled.
 */
class NetworkMonitor(
    context: Context,
    private val transport: P2pTransport,
    private val debounceMs: Long = 650L
) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isOnline = MutableStateFlow(false)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    @Volatile private var lastNetworkLabel = ""
    @Volatile private var started = false
    private var debounceJob: Job? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scheduleNetworkUpdate(describeActiveNetwork())
        }

        override fun onLost(network: Network) {
            scheduleNetworkUpdate(describeActiveNetwork())
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
            scheduleNetworkUpdate(describeCapabilities(caps))
        }
    }

    private fun scheduleNetworkUpdate(label: String) {
        _isOnline.value = label != "Offline"
        if (label == lastNetworkLabel) return
        lastNetworkLabel = label
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(debounceMs)
            transport.onNetworkChanged(label)
        }
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        lastNetworkLabel = describeActiveNetwork()
        _isOnline.value = lastNetworkLabel != "Offline"
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(req, callback)
        } catch (_: Exception) {
            started = false
        }
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        debounceJob?.cancel()
        debounceJob = null
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }

    private fun describeActiveNetwork(): String {
        val active = cm.activeNetwork ?: return "Offline"
        val caps = cm.getNetworkCapabilities(active) ?: return "Offline"
        return describeCapabilities(caps)
    }

    private fun describeCapabilities(caps: NetworkCapabilities): String = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        else -> "Connected"
    }
}
