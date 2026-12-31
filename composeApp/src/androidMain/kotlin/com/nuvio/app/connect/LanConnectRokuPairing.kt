package com.nuvio.app.connect

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

internal class LanConnectRokuPairing {
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val controllers = mutableMapOf<String, ByteArray>()
    private var challenge: ByteArray? = null
    private var issuedAt = 0L

    @Synchronized
    fun expect(secret: String) {
        require(secret.length == 43)
        challenge = digest(secret)
        issuedAt = System.nanoTime()
    }

    @Synchronized
    fun authenticate(type: String, body: JsonObject): JsonObject? {
        return when (type) {
            "pair" -> {
                val secret = body["secret"]?.jsonPrimitive?.contentOrNull ?: return null
                val pending = challenge ?: return null
                if (System.nanoTime() - issuedAt >= 120_000_000_000L) {
                    challenge = null
                    return null
                }
                if (!matches(pending, secret) || controllers.size >= 16) return null
                challenge = null
                issueVerified()
            }
            "authenticate" -> {
                val id = body["controllerId"]?.jsonPrimitive?.contentOrNull ?: return null
                val token = body["token"]?.jsonPrimitive?.contentOrNull ?: return null
                val expected = controllers[id] ?: return null
                if (!matches(expected, token)) return null
                buildJsonObject { put("controllerId", id) }
            }
            else -> null
        }
    }

    @Synchronized
    fun issueVerified(): JsonObject? {
        if (controllers.size >= 16) return null
        val id = UUID.randomUUID().toString()
        val token = token()
        controllers[id] = digest(token)
        return buildJsonObject {
            put("controllerId", id)
            put("token", token)
        }
    }

    @Synchronized
    fun revokeAll() {
        challenge = null
        controllers.clear()
    }

    private fun token() = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    private fun matches(expected: ByteArray, token: String): Boolean =
        token.length == 43 && MessageDigest.isEqual(expected, digest(token))

    private fun digest(token: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
}
