package com.nuvio.app.connect

import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.InetSocketAddress
import kotlin.coroutines.resume

private const val CONNECT_SERVICE = "_roostertv-connect._tcp."

@Suppress("DEPRECATION")
internal suspend fun reconnectLanReceiver(
    manager: NsdManager,
    network: Network,
    receiver: LanConnectPairedReceiver
): LanConnectClient {
    try {
        return receiver.connect(network)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Discovery addresses are candidates. The TLS pin establishes identity.
    }
    var connection: LanConnectClient? = null
    withTimeoutOrNull(8_000) {
        val tried = mutableSetOf(receiver.endpoint)
        lanAdvertisements(manager).firstOrNull { service ->
            val endpoint = withTimeoutOrNull(2_000) { resolveLanAdvertisement(manager, service) }
            if (endpoint == null || !tried.add(endpoint)) return@firstOrNull false
            try {
                connection = receiver.connect(network, endpoint)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }
    return connection ?: throw java.io.IOException("Paired TV is unavailable on this network")
}

private fun lanAdvertisements(manager: NsdManager) = callbackFlow {
    val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, code: Int) { close() }
        override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
        override fun onServiceFound(info: NsdServiceInfo) { trySend(info) }
        override fun onServiceLost(info: NsdServiceInfo) = Unit
    }
    manager.discoverServices(CONNECT_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
    awaitClose { runCatching { manager.stopServiceDiscovery(listener) } }
}

@Suppress("DEPRECATION")
private suspend fun resolveLanAdvertisement(manager: NsdManager, service: NsdServiceInfo): InetSocketAddress? =
    suspendCancellableCoroutine { continuation ->
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) { continuation.resume(null) }
            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = info.host
                val version = info.attributes["v"]?.decodeToString()
                continuation.resume(if (host != null && info.port in 1..65535 && version == "1") {
                    InetSocketAddress(host, info.port)
                } else null)
            }
        }
        manager.resolveService(service, listener)
    }
