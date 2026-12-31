package com.nuvio.app.connect

import android.net.Network
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.network.createApiHttpClient
import io.github.jan.supabase.auth.auth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.math.BigInteger
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

internal object LanConnectMobileAccount {
    private val keys by lazy {
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    }
    private val issuer by lazy {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(
            checkNotNull(LanConnectAccountCredential.decode(issuerSpki))
        ))
    }
    private val http by lazy { createApiHttpClient() }

    private data class Identity(val token: String, val account: AuthState.Authenticated, val proof: LanConnectAccountCredential) {
        fun isCurrent() = AuthRepository.state.value == account && proof.expiresAt > System.currentTimeMillis() / 1000
    }

    private suspend fun identity(): Identity? {
        val point = (keys.public as ECPublicKey).w
        val key = JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", LanConnectAccountCredential.encode(LanConnectAccountCredential.coordinate(point.affineX)))
            .put("y", LanConnectAccountCredential.encode(LanConnectAccountCredential.coordinate(point.affineY)))
        val (account, result) = requestAccountProof(JSONObject().put("publicKey", key)) ?: return null
        val token = result.getString("credential")
        val proof = LanConnectAccountCredential.verify(token, issuer, System.currentTimeMillis() / 1000) ?: return null
        if (proof.deviceKey.w != point) return null
        return Identity(token, account, proof)
    }

    private suspend fun requestAccountProof(payload: JSONObject): Pair<AuthState.Authenticated, JSONObject>? {
        val account = AuthRepository.state.value as? AuthState.Authenticated ?: return null
        if (account.isAnonymous) return null
        val session = SupabaseProvider.client.auth.currentSessionOrNull() ?: return null
        if (session.user?.id != account.userId) return null
        val response = http.post("https://api.roostertv.app/api/account/device-credential") {
            header(HttpHeaders.Authorization, "Bearer ${session.accessToken}")
            setBody(TextContent(payload.toString(), ContentType.Application.Json))
        }
        if (response.status.value != 200 || AuthRepository.state.value != account) return null
        val text = response.bodyAsText()
        return if (text.length <= 4096) account to JSONObject(text) else null
    }

    private data class RokuKey(val epoch: Long, val expiresAt: Long, val key: ByteArray)
    private data class RokuAccount(val account: AuthState.Authenticated, val keys: List<RokuKey>)

    private suspend fun rokuAccount(): RokuAccount? {
        val (account, result) = requestAccountProof(JSONObject().put("mode", "roku-lan-account-v1")) ?: return null
        if (result.optString("mode") != "roku-lan-account-v1") return null
        val entries = result.getJSONArray("keys")
        if (entries.length() !in 1..2) return null
        val proofs = (0 until entries.length()).map { index ->
            val entry = entries.getJSONObject(index)
            val key = checkNotNull(LanConnectAccountCredential.decode(entry.getString("key")))
            require(key.size == 32)
            RokuKey(entry.getLong("epoch"), entry.getLong("expiresAt"), key)
        }
        return RokuAccount(account, proofs)
    }

    private suspend fun <T> availableProof(request: suspend () -> T?): T? =
        try {
            request()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    suspend fun identify(network: Network, address: String): LanConnectNearbyDevice = runInterruptible(Dispatchers.IO) {
        val host = lanConnectIPv4(address.trim())
        val endpoint = InetSocketAddress(host, 47654)
        val reply = reverseRequest(network, endpoint, "identity")
        require(reply.optInt("v") == 1 && reply.optString("transport") == "roku-https-poll")
        val name = reply.getString("name")
        require(name.isNotBlank() && name.encodeToByteArray().size <= 80 && name.none(Char::isISOControl))
        val account = reply.optString("account")
        LanConnectNearbyDevice("${host.hostAddress}:47654", name, endpoint, null,
            "roku-https-poll", account == "reverse-v1", account == "roku-proof-v1")
    }

    suspend fun ownDevices(network: Network, candidates: List<LanConnectNearbyDevice>): Set<String> {
        val local = if (candidates.any { it.pin != null || it.supportsReverseAccount }) availableProof { identity() } else null
        val roku = if (candidates.any { it.supportsRokuAccount }) availableProof { rokuAccount() } else null
        if (local == null && roku == null) return emptySet()
        return runInterruptible(Dispatchers.IO) {
            candidates.filter { device ->
                runCatching {
                    if (device.supportsRokuAccount) {
                        val offer = rokuOffer(network, device, checkNotNull(roku), reverseNonce())
                        val reply = reverseRequest(network, device.endpoint, "roku-account-probe", offer.body)
                        require(MessageDigest.isEqual(offer.receiverProof.encodeToByteArray(),
                            reply.getString("proof").encodeToByteArray()))
                    } else if (device.supportsReverseAccount) {
                        val offer = reverseOffer(network, device, checkNotNull(local), reverseNonce())
                        require(offer.verify(reverseRequest(network, device.endpoint, "account-probe", offer.body)))
                    } else {
                        val pin = checkNotNull(device.pin)
                        LanConnectClient(openLanConnectSocket(network, device.endpoint, pin)).use { challenge(it, checkNotNull(local), pin) }
                    }
                }.isSuccess
            }.mapTo(mutableSetOf()) { it.id }
        }
    }

    suspend fun connectReverse(network: Network, device: LanConnectNearbyDevice): LanConnectRokuEndpoint {
        val roku = if (device.supportsRokuAccount) checkNotNull(rokuAccount()) else null
        val local = if (roku == null) checkNotNull(identity()) else null
        val endpoint = runInterruptible(Dispatchers.IO) {
            val address = DatagramSocket().use { socket ->
                network.bindSocket(socket)
                socket.connect(device.endpoint)
                socket.localAddress
            }
            require(address is Inet4Address && (address.isSiteLocalAddress || address.isLinkLocalAddress))
            val account = roku?.account ?: checkNotNull(local).account
            LanConnectRokuEndpoint(address, accountIsCurrent = { AuthRepository.state.value == account }).also { listener ->
                try {
                    val clientNonce = reverseNonce()
                    val ticket = Base64.getEncoder().encodeToString(JSONObject()
                        .put("v", 1).put("host", address.hostAddress).put("port", listener.port)
                        .put("nonce", clientNonce).put("certificate", listener.certificatePem)
                        .toString().encodeToByteArray())
                    if (roku != null) {
                        val offer = rokuOffer(network, device, roku, clientNonce, ticket)
                        listener.expectPairing(offer.pairProof)
                        reverseRequest(network, device.endpoint, "roku-account-open", offer.body)
                    } else {
                        val offer = reverseOffer(network, device, checkNotNull(local), clientNonce, ticket)
                        listener.expectAccountPairing { reply -> offer.verify(JSONObject(reply.toString())) }
                        reverseRequest(network, device.endpoint, "account-open", offer.body)
                    }
                } catch (error: Exception) {
                    listener.close()
                    throw error
                }
            }
        }
        var paired = false
        try {
            withTimeout(10_000) {
                while (!endpoint.isConnected()) delay(150)
            }
            paired = true
            return endpoint
        } finally {
            if (!paired) endpoint.close()
        }
    }

    private data class ReverseOffer(val body: JSONObject, val verify: (JSONObject) -> Boolean)
    private data class RokuOffer(val body: JSONObject, val receiverProof: String, val pairProof: String)

    private fun rokuOffer(
        network: Network, device: LanConnectNearbyDevice, local: RokuAccount, clientNonce: String, ticket: String = "",
    ): RokuOffer {
        val challenge = reverseRequest(network, device.endpoint, "roku-account-challenge")
        val nonce = challenge.getString("nonce")
        val epoch = challenge.getLong("epoch")
        val entry = local.keys.first { it.epoch == epoch && it.expiresAt > System.currentTimeMillis() / 1000 }
        require(nonce.matches(Regex("[a-f0-9]{12}4[a-f0-9]{3}[89ab][a-f0-9]{15}")) &&
            AuthRepository.state.value == local.account)
        val host = requireNotNull(device.endpoint.address.hostAddress)
        fun mac(role: String): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(entry.key, "HmacSHA256"))
            doFinal("roku-lan-account-v1.$role.$host.$epoch.$nonce.$clientNonce.$ticket".encodeToByteArray())
        }
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val body = JSONObject().put("epoch", epoch).put("nonce", nonce).put("clientNonce", clientNonce)
            .put("ticket", ticket).put("proof", hex(mac("controller")))
        return RokuOffer(body, hex(mac("receiver")), LanConnectAccountCredential.encode(mac("pair")))
    }

    private fun reverseNonce() =
        LanConnectAccountCredential.encode(ByteArray(32).also(SecureRandom()::nextBytes))

    private fun reverseOffer(
        network: Network, device: LanConnectNearbyDevice, local: Identity,
        clientNonce: String, ticket: String? = null,
    ): ReverseOffer {
        val nonce = reverseRequest(network, device.endpoint, "account-challenge").getString("nonce")
        require(LanConnectAccountCredential.decode(nonce)?.size == 32 && local.isCurrent())
        val host = requireNotNull(device.endpoint.address.hostAddress)
        fun fingerprint(text: String) = LanConnectAccountCredential.encode(
            MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
        )
        fun transcript(role: String, credential: String): ByteArray {
            val fields = listOf("roostertv-reverse-account-v1", role, host, nonce, clientNonce, fingerprint(credential))
            return (if (ticket == null) fields else fields + fingerprint(ticket)).joinToString(".").encodeToByteArray()
        }
        val proof = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(transcript("controller", local.token))
            sign()
        }
        val body = JSONObject().put("nonce", nonce).put("clientNonce", clientNonce)
            .put("credential", local.token).put("proof", LanConnectAccountCredential.encode(proof))
        if (ticket != null) body.put("ticket", ticket)
        return ReverseOffer(body) { reply ->
            val credential = reply.getString("credential")
            val remote = LanConnectAccountCredential.verify(credential, issuer, System.currentTimeMillis() / 1000)
            val text = reply.optString("proof")
            val signature = text.takeIf { it.length <= 100 }?.let { LanConnectAccountCredential.decode(it) }
            remote != null && signature != null && remote.subject == local.proof.subject && local.isCurrent() &&
                Signature.getInstance("SHA256withECDSA").run {
                    initVerify(remote.deviceKey)
                    update(transcript("receiver", credential))
                    verify(signature)
                }
        }
    }

    private fun reverseRequest(
        network: Network, endpoint: InetSocketAddress, path: String, body: JSONObject? = null,
    ): JSONObject {
        val host = endpoint.address
        require(endpoint.port == 47654)
        require(host is Inet4Address && (host.isSiteLocalAddress || host.isLinkLocalAddress))
        val connection = network.openConnection(URL("http://${host.hostAddress}:47654/lan-connect/$path"), Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            if (body != null) {
                val bytes = body.toString().encodeToByteArray()
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            require(connection.responseCode == 200)
            val length = connection.contentLength
            require(length in 1..4096)
            val bytes = ByteArray(length)
            java.io.DataInputStream(connection.inputStream).use { it.readFully(bytes) }
            return JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        } finally {
            connection.disconnect()
        }
    }

    suspend fun connect(network: Network, device: LanConnectNearbyDevice): LanConnectClient {
        val local = checkNotNull(identity())
        val pin = checkNotNull(device.pin)
        return runInterruptible(Dispatchers.IO) {
            val client = LanConnectClient(openLanConnectSocket(network, device.endpoint, pin))
            try {
                val transcript = challenge(client, local, pin)
                val der = Signature.getInstance("SHA256withECDSA").run {
                    initSign(keys.private)
                    update(transcript)
                    sign()
                }
                val proof = rawSignature(der)
                val response = client.command("authenticateAccount", JSONObject()
                    .put("credential", local.token).put("proof", LanConnectAccountCredential.encode(proof)))
                require(response.optBoolean("accountAuthenticated"))
                client
            } catch (error: Exception) {
                client.close()
                throw error
            }
        }
    }

    // Android's provider returns a DER ECDSA signature; Connect carries the fixed-width JWS form.
    private fun rawSignature(der: ByteArray): ByteArray {
        val bytes = ByteBuffer.wrap(der)
        require(bytes.get().toInt() == 0x30)
        val length = bytes.get().toInt()
        require(length == bytes.remaining())
        fun coordinate(): ByteArray {
            require(bytes.get().toInt() == 2)
            val count = bytes.get().toInt()
            require(count in 1..33 && count <= bytes.remaining())
            val value = BigInteger(ByteArray(count).also { bytes.get(it) })
            require(value.signum() > 0 && value.bitLength() <= 256)
            return LanConnectAccountCredential.coordinate(value)
        }
        val signature = coordinate() + coordinate()
        require(!bytes.hasRemaining())
        return signature
    }

    private fun challenge(client: LanConnectClient, local: Identity, pin: String): ByteArray {
        val challenge = client.command("accountIdentity", JSONObject())
        val receiver = checkNotNull(LanConnectAccountCredential.verify(
            challenge.getString("credential"), issuer, System.currentTimeMillis() / 1000
        ))
        val hash = MessageDigest.getInstance("SHA-256").digest(receiver.deviceKey.encoded)
        require(LanConnectAccountCredential.encode(hash) == pin && receiver.subject == local.proof.subject && local.isCurrent())
        val nonce = checkNotNull(LanConnectAccountCredential.decode(challenge.getString("nonce")))
        require(nonce.size == 32)
        val point = receiver.deviceKey.w
        return "roostertv-connect-account-v1".encodeToByteArray() + nonce + byteArrayOf(4) +
            LanConnectAccountCredential.coordinate(point.affineX) + LanConnectAccountCredential.coordinate(point.affineY)
    }

    private const val issuerSpki = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAELeHAIwrSEi9ysgciMx3iPltJb3GH7fyFuQrHWwSBOHlQTty6AX0l07oniTev_keX3CXe5dZsHOVYQmHNPFyiMg"
}
