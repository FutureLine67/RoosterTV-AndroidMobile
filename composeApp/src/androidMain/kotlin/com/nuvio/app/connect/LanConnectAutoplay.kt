package com.nuvio.app.connect

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Keeps an explicitly armed handoff connected while the phone app is in the foreground. */
internal object LanConnectAutoplay : DefaultLifecycleObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = Mutex()
    private val _armed = MutableStateFlow(false)
    val armed = _armed.asStateFlow()
    @Volatile private var activeClient: LanConnectClient? = null
    private var heartbeat: Job? = null

    override fun onStop(owner: LifecycleOwner) { heartbeat?.cancel() }

    suspend fun stop() = withContext(Dispatchers.Main.immediate) {
        heartbeat?.cancelAndJoin()
    }

    suspend fun keep(client: LanConnectClient, sessionId: String): Boolean = withContext(Dispatchers.Main.immediate) {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        if (heartbeat != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@withContext false
        lifecycle.addObserver(this@LanConnectAutoplay)
        activeClient = client
        _armed.value = true
        heartbeat = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    while (true) {
                        delay(5_000)
                        val state = io.withLock { client.command("state", JSONObject()).optJSONObject("current") }
                        if (state?.optString("sessionId") != sessionId || state.optString("state") == "error") break
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The TV disarms autoplay when the connection is lost.
            } finally {
                lifecycle.removeObserver(this@LanConnectAutoplay)
                activeClient = null
                _armed.value = false
                withContext(NonCancellable + Dispatchers.IO) {
                    io.withLock { runCatching { client.close() } }
                }
                heartbeat = null
            }
        }
        true
    }

    fun owns(client: LanConnectClient): Boolean = activeClient === client

    suspend fun <T : Any> withActiveClient(action: (LanConnectClient) -> T): T? =
        withContext(Dispatchers.IO) { io.withLock { activeClient?.let(action) } }
}
