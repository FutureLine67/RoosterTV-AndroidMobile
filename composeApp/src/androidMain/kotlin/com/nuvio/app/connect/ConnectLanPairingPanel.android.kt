package com.nuvio.app.connect

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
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
    var manualGuest by remember { mutableStateOf(false) }
    var selectedAccount by remember { mutableStateOf<LanConnectPairedReceiver?>(null) }
    val rokuSession by LanConnectRokuSession.current.collectAsState()
    var connectedName by remember { mutableStateOf<String?>(null) }
    var searching by remember { mutableStateOf(false) }
    var remoteOpen by remember { mutableStateOf(false) }
    var savedGuest by remember { mutableStateOf<LanConnectPairedReceiver?>(null) }
    var manualAddress by remember { mutableStateOf("") }
    var findAddress by remember { mutableStateOf<String?>(null) }
    val manager = context.getSystemService(android.net.nsd.NsdManager::class.java)
    val connectivity = context.getSystemService(ConnectivityManager::class.java)

    if (!ConnectConfig.LAN_ONLY) {
        TextButton(onClick = { visible = !visible }) { Text("Local devices") }
        if (!visible) return
    }

    suspend fun connectAccount(device: LanConnectNearbyDevice) {
        if (device.supportsReverseAccount || device.supportsRokuAccount) {
            val userId = checkNotNull(LanConnectRokuSession.signedInUserId())
            LanConnectRokuSession.replace(null)
            val endpoint = LanConnectMobileAccount.connectReverse(localConnectNetwork(connectivity), device)
            if (LanConnectRokuSession.signedInUserId() != userId) {
                withContext(Dispatchers.IO) { endpoint.close() }
                error("The signed-in account changed.")
            }
            LanConnectRokuSession.replace(LanConnectRokuSession.Connected(device.name, endpoint, device, userId))
            selectedAccount = null
            connectedName = device.name
            return
        }
        val pin = checkNotNull(device.pin)
        val receiver = LanConnectPairedReceiver(device.endpoint, pin, "", "", accountDevice = device)
        withContext(Dispatchers.IO) { receiver.connect(localConnectNetwork(connectivity)).close() }
        LanConnectRokuSession.replace(null)
        selectedAccount = receiver
        connectedName = device.name
    }

    fun refresh() {
        if (searching || busy) return
        searching = true
        scope.launch {
            try {
                val network = localConnectNetwork(connectivity)
                savedGuest = withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
                devices = discoverLanConnectReceivers(manager)
                own = LanConnectMobileAccount.ownDevices(network, devices)
                if (busy) return@launch
                val activeRoku = LanConnectRokuSession.current.value
                val discardSession = activeRoku?.let { session ->
                    if (session.accountDevice == null) !session.endpoint.isConnected()
                    else session.accountUserId != LanConnectRokuSession.signedInUserId()
                } ?: false
                if (discardSession) {
                    LanConnectRokuSession.replace(null)
                    connectedName = null
                }
                if (selectedAccount == null && connectedName == null && LanConnectRokuSession.current.value == null) {
                    var accountConnectionFailed = false
                    for (device in devices.filter { it.id in own }) {
                        try {
                            connectAccount(device)
                            status = null
                            break
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            accountConnectionFailed = true
                        }
                    }
                    if (connectedName == null) {
                        if (accountConnectionFailed) {
                            status = "Could not connect to your nearby TVs. Select a device to retry."
                        }
                        val saved = savedGuest
                        val device = saved?.let { paired -> devices.firstOrNull { it.endpoint == paired.endpoint &&
                            (it.pin == null || it.pin == paired.publicKeyPin) } }
                        if (saved != null && device != null) {
                            withContext(Dispatchers.IO) { saved.connect(network).close() }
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
        connectedName = rokuSession?.name ?: connectedName,
        guestName = selectedGuest?.name ?: "a TV".takeIf { manualGuest },
        onDiscover = { refresh() },
        onFindByAddress = { if (!busy) findAddress = "" },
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
            if ((target != null || manualGuest) && !busy) {
                busy = true
                scope.launch {
                    try {
                        LanConnectAutoplay.clear()
                        val network = localConnectNetwork(connectivity)
                        if (target?.transport == "roku-https-poll") {
                            LanConnectRokuSession.replace(null)
                            val endpoint = pairLanConnectRoku(network, target, code)
                            LanConnectRokuSession.replace(LanConnectRokuSession.Connected(target.name, endpoint))
                        } else {
                            val receiver = pairLanConnectReceiver(network, code, target)
                            withContext(Dispatchers.IO) { LanConnectSavedPairing(context).save(receiver) }
                            savedGuest = receiver
                            LanConnectRokuSession.replace(null)
                        }
                        selectedAccount = null
                        selectedGuest = null
                        manualGuest = false
                        connectedName = target?.name ?: "TV"
                        status = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        status = "Could not pair. Enter the code shown on ${target?.name ?: "the TV"}."
                    } finally {
                        busy = false
                    }
                }
            }
        },
        onDismissGuestCode = {
            selectedGuest = null
            manualGuest = false
        },
        onOpenGuestCode = {
            if (!busy) {
                status = null
                manualGuest = true
            }
        },
        guestCodeActions = { onCode -> GuestPairingQrActions(enabled = !busy, onCode = onCode) },
    )
    findAddress?.let { address ->
        AlertDialog(
            onDismissRequest = { findAddress = null },
            title = { Text("Find TV by local address") },
            text = {
                OutlinedTextField(address, { if (it.length <= 15) findAddress = it },
                    label = { Text("TV local IP address (port is automatic)") }, singleLine = true)
            },
            confirmButton = {
                TextButton(enabled = address.isNotBlank() && !busy, onClick = {
                    findAddress = null
                    busy = true
                    scope.launch {
                        try {
                            val network = localConnectNetwork(connectivity)
                            val device = LanConnectMobileAccount.identify(network, address)
                            devices = devices.filterNot { it.id == device.id } + device
                            own = own - device.id
                            if (device.id in LanConnectMobileAccount.ownDevices(network, listOf(device))) {
                                own = own + device.id
                                connectAccount(device)
                                status = null
                            } else {
                                selectedGuest = device
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            status = "Could not connect to RoosterTV at that local address."
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("Find TV") }
            },
            dismissButton = { TextButton(onClick = { findAddress = null }) { Text("Cancel") } },
        )
    }
    val previousGuest = savedGuest
    if (!searching && devices.isEmpty() && connectedName == null && rokuSession == null && previousGuest != null) {
        OutlinedTextField(
            value = manualAddress,
            onValueChange = { if (it.length <= 21) manualAddress = it },
            label = { Text("Paired TV’s local address") },
            singleLine = true,
            enabled = !busy,
        )
        TextButton(enabled = !busy && manualAddress.isNotBlank(), onClick = {
            busy = true
            scope.launch {
                try {
                    val receiver = previousGuest.verifyEndpoint(localConnectNetwork(connectivity), manualAddress)
                    withContext(Dispatchers.IO) { LanConnectSavedPairing(context).save(receiver) }
                    savedGuest = receiver
                    connectedName = "paired TV"
                    manualAddress = ""
                    status = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    status = "Could not verify the paired TV at that address."
                } finally {
                    busy = false
                }
            }
        }) { Text("Reconnect by local address") }
    }
    if (!remoteOpen) {
        status?.let { Text(it) }
        return
    }
    fun checkTv(seekOffsetMs: Long = 0, togglePlayback: Boolean = false, stopPlayback: Boolean = false) {
        busy = true
        scope.launch {
            try {
                val network = localConnectNetwork(connectivity)
                val roku = LanConnectRokuSession.endpointForControl(network)
                val receiver = selectedAccount ?: withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
                if (receiver == null && roku == null) {
                    status = "Pair a TV first."
                } else {
                    status = withContext(Dispatchers.IO) {
                        suspend fun check(command: suspend (String, JSONObject) -> JSONObject): String {
                            val current = command("state", JSONObject()).optJSONObject("current")
                            return if (current == null) {
                                "TV connected. No local playback is active."
                            } else if (stopPlayback) {
                                val reply = command("stop", JSONObject()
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
                                val reply = command("seekTo", JSONObject()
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
                                val reply = command("setPaused", JSONObject()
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
                        if (roku != null) {
                            check(roku::command)
                        } else {
                            reconnectLanReceiver(manager, network, checkNotNull(receiver)).use { client ->
                                check(client::command)
                            }
                        }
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
                val network = localConnectNetwork(connectivity)
                val roku = LanConnectRokuSession.endpointForControl(network)
                val receiver = selectedAccount ?: withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
                if (receiver == null && roku == null) {
                    status = "Pair a TV first."
                } else {
                    var armed = false
                    controller.handoffCurrentStreamLocally { intent, source ->
                        armed = if (roku != null) {
                            handoffToLanRemote(intent, source, autoplay, roku::command)
                        } else {
                            handoffToLanReceiver(manager, checkNotNull(receiver), network, intent, source, autoplay)
                        }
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
                    val roku = LanConnectRokuSession.endpointForControl(network)
                    val cancelled = withContext(Dispatchers.IO) {
                        suspend fun cancel(command: suspend (String, JSONObject) -> JSONObject): Boolean {
                            val item = command("state", JSONObject()).optJSONObject("current")
                            return item?.optString("sessionId") == armed &&
                                command("cancelNext", JSONObject()
                                    .put("sessionId", armed).put("itemId", item.getString("itemId")))
                                    .optString("status") == "applied"
                        }
                        if (roku != null) {
                            cancel(roku::command)
                        } else {
                            reconnectLanReceiver(manager, network, checkNotNull(receiver)).use { client ->
                                cancel(client::command)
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

@Composable
private fun GuestPairingQrActions(enabled: Boolean, onCode: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val takeQrPhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        if (bitmap != null) scope.launch {
            try {
                onCode(withContext(Dispatchers.Default) { decodePairingQr(bitmap) })
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "No readable pairing QR was found. Fill the camera frame with the TV code and try again."
            } finally {
                bitmap.recycle()
            }
        }
    }
    val chooseQr = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { image ->
        if (image != null) scope.launch {
            try {
                val decoded = withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    resolver.openInputStream(image)?.use { BitmapFactory.decodeStream(it, null, options) }
                    require(options.outWidth > 0 && options.outHeight > 0)
                    options.inSampleSize = 1
                    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) {
                        options.inSampleSize *= 2
                    }
                    options.inJustDecodeBounds = false
                    val bitmap = requireNotNull(resolver.openInputStream(image)?.use { BitmapFactory.decodeStream(it, null, options) })
                    try {
                        decodePairingQr(bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
                onCode(decoded)
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "No readable pairing QR was found in that photo."
            }
        }
    }
    TextButton(enabled = enabled, onClick = {
        try {
            takeQrPhoto.launch(null)
        } catch (_: ActivityNotFoundException) {
            error = "No camera app is available. Choose a photo of the TV pairing QR."
        }
    }) { Text("Scan TV pairing QR") }
    TextButton(enabled = enabled, onClick = { chooseQr.launch("image/*") }) { Text("Choose QR photo") }
    error?.let { Text(it) }
}

private fun decodePairingQr(bitmap: Bitmap): String {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
    return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text.also {
        require(it.length <= 1024)
    }
}
