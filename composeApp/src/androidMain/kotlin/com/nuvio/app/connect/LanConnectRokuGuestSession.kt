package com.nuvio.app.connect

import android.net.Network
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.DatagramSocket
import java.net.Inet4Address
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

internal suspend fun pairLanConnectRoku(
    network: Network,
    receiver: LanConnectNearbyDevice,
    code: String,
): LanConnectRokuEndpoint = withContext(Dispatchers.IO) {
    val host = receiver.endpoint.address
    require(receiver.transport == "roku-https-poll" && receiver.endpoint.port == 47654)
    require(host is Inet4Address && (host.isSiteLocalAddress || host.isLinkLocalAddress))
    val localAddress = DatagramSocket().use { socket ->
        network.bindSocket(socket)
        socket.connect(receiver.endpoint)
        socket.localAddress
    }
    require(localAddress is Inet4Address && (localAddress.isSiteLocalAddress || localAddress.isLinkLocalAddress))
    val endpoint = LanConnectRokuEndpoint(localAddress)
    var paired = false
    try {
        val nonce = ByteArray(32).also(SecureRandom()::nextBytes)
        val (proof, secret) = rokuGuestHandshake(code, localAddress, endpoint.certificatePem, nonce)
        endpoint.expectPairing(secret)

        // The bootstrap carries an authenticated ticket. Playback and control use the pinned HTTPS listener.
        val body = proof.toString().encodeToByteArray()
        network.socketFactory.createSocket().use { socket ->
            socket.connect(receiver.endpoint, 3_000)
            socket.soTimeout = 3_000
            val headers = listOf(
                "POST /lan-connect/guest HTTP/1.1",
                "Host: ${host.hostAddress}:47654",
                "Content-Type: application/json",
                "Content-Length: ${body.size}",
                "Connection: close",
                "",
                "",
            ).joinToString("\r\n")
            socket.getOutputStream().apply {
                write(headers.encodeToByteArray())
                write(body)
                flush()
            }
            val status = ByteArray(12)
            java.io.DataInputStream(socket.getInputStream()).readFully(status)
            check(status.decodeToString() in setOf("HTTP/1.0 200", "HTTP/1.1 200"))
        }
        withTimeout(TimeUnit.SECONDS.toMillis(10)) {
            while (!endpoint.isConnected()) delay(150)
        }
        paired = true
        endpoint
    } finally {
        if (!paired) endpoint.close()
    }
}

internal object LanConnectRokuSession {
    data class Connected(
        val name: String,
        val endpoint: LanConnectRokuEndpoint,
        val accountDevice: LanConnectNearbyDevice? = null,
        val accountUserId: String? = null,
    )

    private val active = MutableStateFlow<Connected?>(null)
    private val lock = Mutex()
    val current = active.asStateFlow()

    fun signedInUserId(): String? =
        (AuthRepository.state.value as? AuthState.Authenticated)?.takeUnless { it.isAnonymous }?.userId

    suspend fun replace(connection: Connected?) = lock.withLock {
        val old = active.value
        active.value = connection
        withContext(Dispatchers.IO) { old?.endpoint?.close() }
    }

    suspend fun endpointForControl(network: Network): LanConnectRokuEndpoint? = lock.withLock {
        val selected = active.value ?: return@withLock null
        val device = selected.accountDevice
        if (device != null) check(signedInUserId() == selected.accountUserId)
        if (selected.endpoint.isConnected()) return@withLock selected.endpoint
        checkNotNull(device) { "Enter the TV's guest code again to reconnect." }
        withContext(Dispatchers.IO) { selected.endpoint.close() }
        val endpoint = LanConnectMobileAccount.connectReverse(network, device)
        if (signedInUserId() != selected.accountUserId) {
            withContext(Dispatchers.IO) { endpoint.close() }
            error("The signed-in account changed.")
        }
        active.value = selected.copy(endpoint = endpoint)
        endpoint
    }
}
