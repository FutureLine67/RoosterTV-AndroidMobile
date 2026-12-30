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
import kotlinx.coroutines.runInterruptible
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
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
        val account = AuthRepository.state.value as? AuthState.Authenticated ?: return null
        if (account.isAnonymous) return null
        val session = SupabaseProvider.client.auth.currentSessionOrNull() ?: return null
        if (session.user?.id != account.userId) return null
        val point = (keys.public as ECPublicKey).w
        val key = JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", LanConnectAccountCredential.encode(LanConnectAccountCredential.coordinate(point.affineX)))
            .put("y", LanConnectAccountCredential.encode(LanConnectAccountCredential.coordinate(point.affineY)))
        val payload = JSONObject().put("publicKey", key)
        val response = http.post("https://api.roostertv.app/api/account/device-credential") {
            header(HttpHeaders.Authorization, "Bearer ${session.accessToken}")
            setBody(TextContent(payload.toString(), ContentType.Application.Json))
        }
        if (response.status.value != 200 || AuthRepository.state.value != account) return null
        val token = JSONObject(response.bodyAsText()).getString("credential")
        val proof = LanConnectAccountCredential.verify(token, issuer, System.currentTimeMillis() / 1000) ?: return null
        if (proof.deviceKey.w != point) return null
        return Identity(token, account, proof)
    }

    suspend fun ownDevices(network: Network, candidates: List<LanConnectNearbyDevice>): Set<String> {
        if (candidates.none { it.pin != null }) return emptySet()
        val local = try {
            identity()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        } ?: return emptySet()
        return runInterruptible(Dispatchers.IO) {
            candidates.filter { device ->
                val pin = device.pin ?: return@filter false
                runCatching {
                    LanConnectClient(openLanConnectSocket(network, device.endpoint, pin)).use { challenge(it, local, pin) }
                }.isSuccess
            }.mapTo(mutableSetOf()) { it.id }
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
