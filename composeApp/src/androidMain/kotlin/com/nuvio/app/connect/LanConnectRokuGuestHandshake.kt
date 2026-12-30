package com.nuvio.app.connect

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal fun rokuGuestHandshake(code: String, address: InetAddress, certificate: String, nonce: ByteArray): Pair<JsonObject, String> {
    val text = code.trim()
    require(text.startsWith("RR1-", ignoreCase = true) && nonce.size == 32)
    val keyText = text.drop(4).filterNot { it == '-' || it.isWhitespace() }.lowercase()
    require(keyText.matches(Regex("[a-f0-9]{12}4[a-f0-9]{3}[89ab][a-f0-9]{15}")))
    val key = SecretKeySpec(keyText.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "HmacSHA256")
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val ticket = Base64.getEncoder().encodeToString(buildJsonObject {
        put("v", 1)
        put("host", address.hostAddress)
        put("port", 47653)
        put("certificate", certificate)
        put("nonce", encoder.encodeToString(nonce))
    }.toString().encodeToByteArray())
    fun mac(domain: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(key)
        doFinal("$domain.$ticket".encodeToByteArray())
    }
    val request = buildJsonObject {
        put("ticket", ticket)
        put("proof", mac("roostertv-roku-guest-v1").joinToString("") { "%02x".format(it.toInt() and 0xff) })
    }
    return request to encoder.encodeToString(mac("roostertv-roku-poll-v1"))
}
