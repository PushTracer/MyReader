package com.myreader.core.lan

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.ArrayDeque

internal class LanServiceDiscovery(context: Context) {
    private val manager = context.getSystemService(NsdManager::class.java)
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    @Synchronized
    fun advertise(deviceId: String, port: Int) {
        stopAdvertising()
        val service = NsdServiceInfo().apply {
            serviceName = "MyReader-${deviceId.takeLast(12)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("deviceId", deviceId)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        runCatching { manager.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { registration = listener }
    }

    @Synchronized
    fun stopAdvertising() {
        registration?.let { runCatching { manager.unregisterService(it) } }
        registration = null
    }

    @Synchronized
    fun discover(onResolved: (LanDiscoveredPeer) -> Unit, onLost: (String) -> Unit) {
        if (discovery != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, error: Int) = stopDiscovery()
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit

            override fun onServiceFound(info: NsdServiceInfo) = synchronized(this@LanServiceDiscovery) {
                if (discovery !== this) return@synchronized
                if (pending.size < 64) pending.addLast(info)
                resolveNext(this, onResolved)
            }

            override fun onServiceLost(info: NsdServiceInfo) = synchronized(this@LanServiceDiscovery) {
                if (discovery !== this) return@synchronized
                pending.removeAll { it.serviceName == info.serviceName }
                onLost(info.serviceName)
            }
        }
        discovery = listener
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { discovery = null }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext(owner: NsdManager.DiscoveryListener, onResolved: (LanDiscoveredPeer) -> Unit) {
        if (resolving || discovery !== owner || pending.isEmpty()) return
        val service = pending.removeFirst()
        resolving = true
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) = complete(null)
            override fun onServiceResolved(info: NsdServiceInfo) = complete(info)

            private fun complete(info: NsdServiceInfo?) = synchronized(this@LanServiceDiscovery) {
                resolving = false
                if (discovery !== owner) return@synchronized
                val host = info?.host?.hostAddress.orEmpty()
                if (info != null && LanSyncServer.isPrivateLanIp(host) && info.port in 1..65535) {
                    val id = info.attributes["deviceId"]?.toString(Charsets.UTF_8).orEmpty()
                    val count = info.attributes["itemCount"]?.toString(Charsets.UTF_8)?.toIntOrNull() ?: 0
                    onResolved(LanDiscoveredPeer(host, info.port, info.serviceName, count, id))
                }
                resolveNext(owner, onResolved)
            }
        }
        runCatching { manager.resolveService(service, listener) }
            .onFailure { listener.onResolveFailed(service, -1) }
    }

    @Synchronized
    fun stopDiscovery() {
        val listener = discovery ?: return
        discovery = null
        pending.clear()
        resolving = false
        runCatching { manager.stopServiceDiscovery(listener) }
    }

    companion object {
        private const val SERVICE_TYPE = "_myreader._tcp."
    }
}
