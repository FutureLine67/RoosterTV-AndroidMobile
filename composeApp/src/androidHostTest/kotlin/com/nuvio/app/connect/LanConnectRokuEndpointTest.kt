package com.nuvio.app.connect

import kotlinx.serialization.json.*
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.security.KeyStore
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LanConnectRokuEndpointTest {
    @Test
    fun trustedRokuCanPairAndAcknowledgeLocalPlaybackRequest() {
        val address = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().first { it.isSiteLocalAddress }
        LanConnectRokuEndpoint(address, port = 0).use { endpoint ->
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(endpoint.certificatePem.byteInputStream())
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                setCertificateEntry("local-controller", cert)
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            val tls = SSLContext.getInstance("TLSv1.3").apply { init(null, trust.trustManagers, null) }
            fun post(action: String, payload: JsonObject): Pair<Int, JsonObject> {
                val connection = URI("https://${address.hostAddress}:${endpoint.port}/lan-connect/$action")
                    .toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpsURLConnection
                return try {
                    connection.sslSocketFactory = tls.socketFactory
                    connection.connectTimeout = 3000
                    connection.readTimeout = 3000
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.outputStream.use { it.write(payload.toString().toByteArray()) }
                    val status = connection.responseCode
                    val stream = if (status == 200) connection.inputStream else connection.errorStream
                    status to stream.bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
                } finally {
                    connection.disconnect()
                }
            }
            assertEquals(403, post("poll", buildJsonObject {}).first)
            val code = "RR1-51d0096641af42fbacc07fbb2cac1345"
            val (proof, secret) = rokuGuestHandshake(code, address, endpoint.certificatePem, ByteArray(32) { it.toByte() })
            val ticket = proof.getValue("ticket").jsonPrimitive.content
            val key = HexFormat.of().parseHex(code.removePrefix("RR1-"))
            fun mac(domain: String): ByteArray = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal("$domain.$ticket".encodeToByteArray())
            }
            assertEquals(HexFormat.of().formatHex(mac("roostertv-roku-guest-v1")), proof["proof"]?.jsonPrimitive?.content)
            assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(mac("roostertv-roku-poll-v1")), secret)
            endpoint.expectPairing(secret)
            val pair = buildJsonObject { put("secret", secret) }
            val (status, credential) = post("pair", pair)
            assertEquals(200, status)
            assertEquals(403, post("pair", pair).first)
            val command = buildJsonObject {
                put("type", "openItem")
                put("body", buildJsonObject {
                    put("contentType", "movie")
                    put("title", "Fixture movie")
                    put("contentId", "fixture-movie")
                    put("streamUrl", "https://example.invalid/fixture.mp4")
                    put("positionMs", 12_000)
                })
            }
            assertTrue(endpoint.enqueue(command))
            val delivery = post("poll", credential).second
            assertEquals(command, delivery["command"])
            assertEquals(JsonNull, post("poll", credential).second["command"])
            val result = buildJsonObject { put("status", "applied") }
            val reply = JsonObject(credential + mapOf("seq" to delivery.getValue("seq"), "result" to result))
            assertEquals(200, post("reply", reply).first)
            assertEquals(403, post("reply", reply).first)
            assertEquals(result, endpoint.takeResult())
        }
    }
}
