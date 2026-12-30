package com.nuvio.app.connect

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal actual fun ConnectLanPairingPanel(controller: ConnectController) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var visible by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val autoplaySession by LanConnectAutoplay.armedSession.collectAsState()
    var devices by remember { mutableStateOf(emptyList<LanConnectNearbyDevice>()) }
    var own by remember { mutableStateOf(emptySet<String>()) }
    var selectedGuest by remember { mutableStateOf<LanConnectNearbyDevice?>(null) }
    var selectedAccount by remember { mutableStateOf<LanConnectPairedReceiver?>(null) }
    var connectedName by remember { mutableStateOf<String?>(null) }
    var searching by remember { mutableStateOf(false) }
    var remoteOpen by remember { mutableStateOf(false) }
    val manager = context.getSystemService(android.net.nsd.NsdManager::class.java)
    val connectivity = context.getSystemService(ConnectivityManager::class.java)

    if (!ConnectConfig.LAN_ONLY) {
        TextButton(onClick = { visible = !visible }) { Text("Local devices") }
        if (!visible) return
    }

    suspend fun connectAccount(device: LanConnectNearbyDevice) {
        val pin = checkNotNull(device.pin)
        val receiver = LanConnectPairedReceiver(device.endpoint, pin, "", "", accountDevice = device)
        receiver.connect(localConnectNetwork(connectivity)).close()
        selectedAccount = receiver
        connectedName = device.name
    }

    fun refresh() {
        if (searching) return
        searching = true
        scope.launch {
            try {
                val network = localConnectNetwork(connectivity)
                devices = discoverLanConnectReceivers(manager)
                own = LanConnectMobileAccount.ownDevices(network, devices)
                if (selectedAccount == null && connectedName == null) {
                    val accountDevice = devices.firstOrNull { it.id in own }
                    if (accountDevice != null) {
                        connectAccount(accountDevice)
                    } else {
                        val saved = withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
                        val device = saved?.let { paired -> devices.firstOrNull { it.endpoint == paired.endpoint &&
                            (it.pin == null || it.pin == paired.publicKeyPin) } }
                        if (saved != null && device != null) {
                            saved.connect(network).close()
                            connectedName = device.name
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "Could not verify nearby receivers. Check your Wi-Fi and try again."
            } finally {
                searching = false
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }
    NearbyConnectDevices(
        devices = devices.map { ConnectLanDevice(it.id, it.name, it.id in own) },
        searching = searching,
        connectedName = connectedName,
        guestName = selectedGuest?.name,
        onDiscover = { refresh() },
        onShow = { remoteOpen = !remoteOpen },
        onSelect = { id ->
            devices.firstOrNull { it.id == id }?.let { device ->
                if (id !in own) {
                    selectedGuest = device
                } else if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            LanConnectAutoplay.clear()
                            connectAccount(device)
                            status = null
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            status = "Could not connect to ${device.name} on this network."
                        } finally {
                            busy = false
                        }
                    }
                }
            }
        },
        onPairGuest = { code ->
            val target = selectedGuest
            if (target != null && !busy) {
                busy = true
                scope.launch {
                    try {
                        LanConnectAutoplay.clear()
                        val receiver = pairLanConnectReceiver(localConnectNetwork(connectivity), code, target)
                        withContext(Dispatchers.IO) { LanConnectSavedPairing(context).save(receiver) }
                        selectedAccount = null
                        selectedGuest = null
                        connectedName = target.name
                        status = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        status = "Could not pair. Enter the code shown on ${target.name}."
                    } finally {
                        busy = false
                    }
                }
            }
        },
        onDismissGuestCode = { selectedGuest = null },
    )
    if (!remoteOpen) {
        status?.let { Text(it) }
        return
    }
    fun checkTv(seekOffsetMs: Long = 0, togglePlayback: Boolean = false, stopPlayback: Boolean = false) {
        busy = true
        scope.launch {
            try {
                val receiver = selectedAccount ?: withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
                if (receiver == null) {
                    status = "Pair a TV first."
                } else {
                    val network = localConnectNetwork(context.getSystemService(ConnectivityManager::class.java))
                    status = withContext(Dispatchers.IO) {
                        fun check(client: LanConnectClient): String {
                            val current = client.command("state", JSONObject()).optJSONObject("current")
                            return if (current == null) {
                                "TV connected. No local playback is active."
                            } else if (stopPlayback) {
                                val reply = client.command("stop", JSONObject()
                                    .put("sessionId", current.getString("sessionId"))
                                    .put("itemId", current.getString("itemId")))
                                if (reply.optString("status") == "applied") {
                                    "Stop sent to the TV."
                                } else {
                                    "The TV declined the stop command."
                                }
                            } else if (seekOffsetMs != 0L) {
                                val position = current.optLong("positionMs", -1L)
                                val duration = current.optLong("durationMs", -1L)
                                if (current.optBoolean("live") || position !in 0L..duration) {
                                    return "This playback cannot be skipped."
                                }
                                val reply = client.command("seekTo", JSONObject()
                                    .put("sessionId", current.getString("sessionId"))
                                    .put("itemId", current.getString("itemId"))
                                    .put("positionMs", position + seekOffsetMs.coerceIn(-position, duration - position)))
                                if (reply.optString("status") == "applied") {
                                    "Seek sent to the TV."
                                } else {
                                    "The TV declined the seek command."
                                }
                            } else if (togglePlayback) {
                                val paused = when (current.getString("state")) {
                                    "playing" -> true
                                    "paused" -> false
                                    else -> return "Playback is not ready to pause or resume."
                                }
                                val reply = client.command("setPaused", JSONObject()
                                    .put("sessionId", current.getString("sessionId"))
                                    .put("itemId", current.getString("itemId"))
                                    .put("paused", paused))
                                if (reply.optString("status") == "applied") {
                                    if (paused) "Pause sent to the TV." else "Resume sent to the TV."
                                } else {
                                    "The TV declined the playback command."
                                }
                            } else {
                                "TV playback is ${current.getString("state")}."
                            }
                        }
                        reconnectLanReceiver(
                            context.getSystemService(android.net.nsd.NsdManager::class.java), network, receiver
                        ).use(::check)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "The paired TV is unavailable on this network."
            } finally {
                busy = false
            }
        }
    }
    TextButton(enabled = !busy, onClick = { checkTv() }) { Text("Check paired TV") }
    TextButton(enabled = !busy, onClick = { checkTv(togglePlayback = true) }) { Text("Play or pause TV") }
    TextButton(enabled = !busy, onClick = { checkTv(seekOffsetMs = -10_000L) }) { Text("Back 10 seconds") }
    TextButton(enabled = !busy, onClick = { checkTv(seekOffsetMs = 10_000L) }) { Text("Forward 10 seconds") }
    TextButton(enabled = !busy, onClick = { checkTv(stopPlayback = true) }) { Text("Stop TV playback") }
    fun sendStream(autoplay: Boolean) {
        busy = true
        scope.launch {
            try {
                val receiver = selectedAccount ?: withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
                val network = localConnectNetwork(context.getSystemService(ConnectivityManager::class.java))
                if (receiver == null) {
                    status = "Pair a TV first."
                } else {
                    var armed = false
                    controller.handoffCurrentStreamLocally { intent, source ->
                        armed = handoffToLanReceiver(
                            context.getSystemService(android.net.nsd.NsdManager::class.java),
                            receiver, network, intent, source, autoplay
                        )
                    }
                    status = when {
                        armed -> "The TV confirmed playback and autoplay."
                        autoplay -> "The TV confirmed playback. Autoplay is unavailable for this handoff."
                        else -> "The TV confirmed playback."
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "The TV could not confirm this local handoff."
            } finally {
                busy = false
            }
        }
    }
    TextButton(enabled = !busy, onClick = { sendStream(false) }) { Text("Send current stream locally") }
    TextButton(enabled = !busy, onClick = { sendStream(true) }) { Text("Send episode with autoplay") }
    autoplaySession?.let { armed ->
        TextButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    val receiver = selectedAccount ?: withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
                    val network = localConnectNetwork(connectivity)
                    val cancelled = withContext(Dispatchers.IO) {
                        reconnectLanReceiver(manager, network, checkNotNull(receiver)).use { client ->
                            val item = client.command("state", JSONObject()).optJSONObject("current")
                            if (item?.optString("sessionId") != armed) {
                                false
                            } else {
                                client.command("cancelNext", JSONObject()
                                    .put("sessionId", armed).put("itemId", item.getString("itemId")))
                                    .optString("status") == "applied"
                            }
                        }
                    }
                    LanConnectAutoplay.clear()
                    status = if (cancelled) "TV autoplay canceled." else "That handoff is no longer active."
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    status = "Could not cancel autoplay on this network."
                } finally {
                    busy = false
                }
            }
        }) { Text("Cancel TV autoplay") }
    }
    status?.let { Text(it) }
}

private fun localConnectNetwork(manager: ConnectivityManager): android.net.Network {
    val network = requireNotNull(manager.activeNetwork)
    val capabilities = requireNotNull(manager.getNetworkCapabilities(network))
    require(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    return network
}
