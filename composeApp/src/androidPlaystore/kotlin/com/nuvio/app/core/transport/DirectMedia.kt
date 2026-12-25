@file:Suppress("UNUSED_PARAMETER")

package com.nuvio.vpn.android

import android.content.Context
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.net.HttpURLConnection
import java.net.URL

/** Play has no app VPN, service, routing policy or native libraries. Use Android networking. */
internal class VpnHttpClient private constructor(private val baseline: OkHttpClient) : Call.Factory by baseline {
    fun routedClient(): OkHttpClient = baseline

    companion object {
        fun wrap(client: OkHttpClient) = VpnHttpClient(client)
        fun wrapForRefresh(client: OkHttpClient) = wrap(client)
        fun registerDerivedDispatcher(client: OkHttpClient, dispatcher: Dispatcher) = Unit
        fun openConnection(url: URL, client: OkHttpClient? = null) = url.openConnection() as HttpURLConnection
    }
}

internal object VpnByteBufferDataSources {
    fun <T> observe(factory: T): T = factory
}

internal object VpnPlaybackProtection {
    interface NativeProxy : AutoCloseable { fun address(): String }

    private val recoveryListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun activeUserProfile() = 1
    fun initializeActiveUserProfile(id: Int) = Unit
    fun removeUserProfile(id: Int) = Unit
    fun setActiveUserProfile(id: Int) = Unit
    fun settingsRevision() = 0L
    fun networkRecoveryRevision() = 0L
    fun isRestoringProfiles() = false
    fun isOn() = false
    fun observeSettings(callback: () -> Unit) = AutoCloseable {}
    fun observeNetworkRecovery(callback: () -> Unit) = AutoCloseable {}
    fun observeConnectionRecovered(callback: () -> Unit): AutoCloseable {
        recoveryListeners += callback
        return AutoCloseable { recoveryListeners -= callback }
    }
    @JvmStatic
    fun connectionRecovered() {
        recoveryListeners.toList().forEach { it() }
    }
    fun beforeRequest(source: String, cancelled: () -> Boolean = { false }) {
        if (cancelled()) throw java.io.InterruptedIOException("Cancelled")
    }
    fun requireUniformHttpRouting() = "DIRECT"
}

internal object VpnPlaybackDiagnostics {
    fun playbackSample(source: String?) = "direct"
    fun appCpuSample() = ""
}

internal object VpnHomeBypass {
    fun set(context: Context, addresses: Collection<String>) = Unit
    fun hint(context: Context, host: String?): String? = null
    fun fullAppOn(context: Context) = false
    fun awaitConnected(context: Context, wait: Long) = true
}
