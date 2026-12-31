package com.nuvio.app.connect

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.UUID
import javax.net.ssl.SSLSocket

internal class LanConnectPairedReceiver(
    val endpoint: InetSocketAddress,
    val publicKeyPin: String,
    val controllerId: String,
    private val token: String,
    private val accountDevice: LanConnectNearbyDevice? = null,
) {
    suspend fun verifyEndpoint(network: Network, address: String): LanConnectPairedReceiver {
        val parts = address.trim().split(':', limit = 3)
        require(parts.size <= 2)
        val port = if (parts.size == 2) parts[1].toInt() else endpoint.port
        require(port in 1..65535)
        val candidate = InetSocketAddress(lanConnectIPv4(parts[0]), port)
        withContext(Dispatchers.IO) { connect(network, candidate).close() }
        return LanConnectPairedReceiver(candidate, publicKeyPin, controllerId, token)
    }

    fun storageRecord(): JSONObject = JSONObject()
        .put("address", android.util.Base64.encodeToString(endpoint.address.address, android.util.Base64.NO_WRAP))
        .put("port", endpoint.port).put("pin", publicKeyPin).put("controllerId", controllerId).put("token", token)

    suspend fun connect(network: Network, candidate: InetSocketAddress = endpoint): LanConnectClient {
        if (accountDevice != null) return LanConnectMobileAccount.connect(network, accountDevice.copy(endpoint = candidate))
        return runInterruptible(Dispatchers.IO) {
            val client = LanConnectClient(openLanConnectSocket(network, candidate, publicKeyPin))
            try {
                val identity = client.authenticate(controllerId, token)
                if (identity.getString("controllerId") != controllerId) {
                    throw IOException("Connect receiver returned a different controller identity")
                }
                client
            } catch (error: Exception) {
                runCatching { client.close() }
                throw error
            }
        }
    }
}

internal suspend fun pairLanConnectReceiver(
    network: Network,
    payload: String,
    target: LanConnectNearbyDevice? = null,
): LanConnectPairedReceiver = runInterruptible(Dispatchers.IO) {
    val code = payload.trim()
    require(code.length <= 1024)
    val (endpoint, pin, secret) = readGuestCode(code)
    if (target != null) {
        require(target.endpoint == endpoint)
        require(target.pin == null || target.pin == pin)
    }
    LanConnectClient(openLanConnectSocket(network, endpoint, pin)).use { client ->
        val result = client.pair(secret)
        LanConnectPairedReceiver(endpoint, pin, result.getString("controllerId"), result.getString("token"))
    }
}

internal data class GuestCode(val endpoint: InetSocketAddress, val pin: String, val secret: String)

internal fun readGuestCode(code: String): GuestCode {
    if (code.startsWith("RT1-")) {
        val text = code.drop(4).filterNot(Char::isWhitespace)
        val bytes = checkNotNull(LanConnectAccountCredential.decode(text))
        require(bytes.size == 70)
        val host = InetAddress.getByAddress(bytes.copyOfRange(0, 4))
        val port = ((bytes[4].toInt() and 255) shl 8) or (bytes[5].toInt() and 255)
        return GuestCode(InetSocketAddress(host, port),
            LanConnectAccountCredential.encode(bytes.copyOfRange(6, 38)),
            LanConnectAccountCredential.encode(bytes.copyOfRange(38, 70)))
    }
    val qr = JSONObject(code)
    require(qr.getInt("v") == 1)
    val address = lanConnectIPv4(qr.getString("host"))
    val endpoint = InetSocketAddress(address, qr.getInt("port"))
    val pin = qr.getString("pin")
    val secret = qr.getString("secret")
    require(pin.length == 43 && secret.length == 43)
    return GuestCode(endpoint, pin, secret)
}

internal fun lanConnectIPv4(host: String): InetAddress {
    val octets = host.split('.')
    require(octets.size == 4)
    return InetAddress.getByAddress(octets.map {
        require(it.length in 1..3 && it.all { character -> character in '0'..'9' })
        it.toInt().also { octet -> require(octet in 0..255) }.toByte()
    }.toByteArray())
}

/** Blocking exchanges on a pinned connection. The caller owns its IO lifecycle. */
internal class LanConnectClient(private val socket: SSLSocket) : Closeable {
    private val input = DataInputStream(socket.inputStream)
    private val output = DataOutputStream(socket.outputStream)
    private var sequence = 0L

    fun pair(secret: String): JSONObject =
        exchange("pair", JSONObject().put("secret", secret), "authenticated")

    fun authenticate(controllerId: String, token: String): JSONObject =
        exchange("authenticate", JSONObject().put("controllerId", controllerId).put("token", token), "authenticated")

    fun command(type: String, body: JSONObject): JSONObject = exchange(type, body, "result")

    @Synchronized
    private fun exchange(type: String, body: JSONObject, expectedType: String): JSONObject {
        val id = UUID.randomUUID().toString()
        val next = sequence + 1L
        val bytes = JSONObject().put("v", 1).put("seq", next).put("type", type)
            .put("requestId", id).put("body", body).toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FRAME_BYTES) throw IOException("Connect LAN message is too large")
        try {
            socket.soTimeout = if (type == "openItem") 20_000 else 5_000
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
            val length = input.readInt()
            if (length !in 1..MAX_FRAME_BYTES) throw IOException("Invalid Connect LAN frame length")
            val reply = ByteArray(length).also(input::readFully)
            val response = JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply)).toString())
            if (response.optInt("v") != 1 || response.optLong("seq") != next ||
                response.optString("requestId") != id || response.optString("type") != expectedType
            ) throw IOException("Invalid Connect LAN reply")
            return response.getJSONObject("body").also { sequence = next }
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    override fun close() = socket.close()

    private companion object {
        const val MAX_FRAME_BYTES = 64 * 1024
    }
}
