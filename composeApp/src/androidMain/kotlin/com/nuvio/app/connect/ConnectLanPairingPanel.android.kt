package com.nuvio.app.connect

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

@Composable
internal actual fun ConnectLanPairingPanel(controller: ConnectController) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var visible by remember { mutableStateOf(false) }
    var payload by remember { mutableStateOf("") }
    var localAddress by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val autoplayArmed by LanConnectAutoplay.armed.collectAsState()
    val takeQrPhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        if (bitmap != null) scope.launch {
            try {
                payload = withContext(Dispatchers.Default) { decodePairingQr(bitmap) }
                status = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "No readable pairing QR was found. Fill the camera frame with the TV code and try again."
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
                payload = decoded
                status = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "No readable pairing QR was found in that photo."
            }
        }
    }
    if (!ConnectConfig.LAN_ONLY) {
        TextButton(onClick = { visible = !visible; payload = "" }) { Text("Local pairing preview") }
        if (!visible) return
    }
    Text("Connect your phone and TV to the same Wi-Fi, then open the pairing QR on your TV.")
    TextButton(enabled = !busy, onClick = {
        try {
            takeQrPhoto.launch(null)
        } catch (_: ActivityNotFoundException) {
            status = "No camera app is available. Choose a photo of the TV pairing QR."
        }
    }) { Text("Scan TV pairing QR") }
    TextButton(enabled = !busy, onClick = { chooseQr.launch("image/*") }) { Text("Choose QR photo") }
    OutlinedTextField(
        value = payload,
        onValueChange = { if (it.length <= 1024) payload = it },
        label = { Text("TV pairing QR contents") },
        visualTransformation = PasswordVisualTransformation()
    )
    TextButton(enabled = payload.isNotBlank() && !busy, onClick = {
        val qr = payload
        payload = ""
        busy = true
        scope.launch {
            try {
                val network = localConnectNetwork(context.getSystemService(ConnectivityManager::class.java))
                LanConnectAutoplay.stop()
                val receiver = pairLanConnectReceiver(network, qr)
                withContext(Dispatchers.IO) { LanConnectSavedPairing(context).save(receiver) }
                status = "TV paired on your local network."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "Pairing failed. Check Wi-Fi and scan a fresh TV pairing QR."
            } finally {
                busy = false
            }
        }
    }) { Text("Pair TV") }
    OutlinedTextField(
        value = localAddress,
        onValueChange = { if (it.length <= 21) localAddress = it },
        label = { Text("TV local IP or IP:port") }
    )
    TextButton(enabled = localAddress.isNotBlank() && !busy, onClick = {
        val address = localAddress
        busy = true
        scope.launch {
            try {
                val saved = LanConnectSavedPairing(context)
                val receiver = withContext(Dispatchers.IO) { saved.load() }
                if (receiver == null) {
                    status = "Pair a TV first."
                } else {
                    val network = localConnectNetwork(context.getSystemService(ConnectivityManager::class.java))
                    val verified = receiver.verifyEndpoint(network, address)
                    withContext(Dispatchers.IO) { saved.save(verified) }
                    localAddress = ""
                    status = "Reconnected to the paired TV."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "Could not verify the paired TV at that address."
            } finally {
                busy = false
            }
        }
    }) { Text("Reconnect by local address") }
    fun checkTv(seekOffsetMs: Long = 0, togglePlayback: Boolean = false, stopPlayback: Boolean = false) {
        busy = true
        scope.launch {
            try {
                val receiver = withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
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
                        LanConnectAutoplay.withActiveClient(::check) ?: reconnectLanReceiver(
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
                val receiver = withContext(Dispatchers.IO) { LanConnectSavedPairing(context).load() }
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
    if (autoplayArmed) {
        TextButton(enabled = !busy, onClick = { scope.launch { LanConnectAutoplay.stop() } }) {
            Text("Cancel TV autoplay")
        }
    }
    status?.let { Text(it) }
}

private fun decodePairingQr(bitmap: Bitmap): String {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
    return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text.also {
        require(it.length <= 1024)
    }
}

private fun localConnectNetwork(manager: ConnectivityManager): android.net.Network {
    val network = requireNotNull(manager.activeNetwork)
    val capabilities = requireNotNull(manager.getNetworkCapabilities(network))
    require(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    return network
}
