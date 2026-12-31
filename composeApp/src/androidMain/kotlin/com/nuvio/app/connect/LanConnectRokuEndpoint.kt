package com.nuvio.app.connect

import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.Closeable
import java.net.InetAddress
import org.json.JSONObject

/** Local controller endpoint for devices that can initiate HTTPS but cannot host TLS. */
internal class LanConnectRokuEndpoint(
    private val address: InetAddress,
    port: Int = 47653,
    private val accountIsCurrent: (() -> Boolean)? = null,
) : Closeable {
    private val identity = LanConnectRokuIdentity.create(address)
    private val pairing = LanConnectRokuPairing()
    private val server: NanoHTTPD
    private val commandLock = Mutex()
    private var pending: Pending? = null
    private var nextSequence = 0L
    private var controller: String? = null
    private var receivedAt = 0L
    private var lastResult: JsonObject? = null
    private var accountVerifier: ((JsonObject) -> Boolean)? = null

    private class Pending(val command: JsonObject, val sequence: Long, val expires: Long, var delivered: Boolean = false)

    init {
        require(address.isSiteLocalAddress || address.isLinkLocalAddress)
        server = object : NanoHTTPD(address.hostAddress, port) {
            override fun serve(session: IHTTPSession): Response = handleRequest(session)
        }
        server.makeSecure(identity.tls.serverSocketFactory, arrayOf("TLSv1.2", "TLSv1.3"))
        try {
            server.start(3_000, true)
        } catch (failure: Exception) {
            server.stop()
            throw failure
        }
    }

    val certificatePem get() = identity.certificatePem
    val port get() = server.listeningPort

    fun expectPairing(secret: String) = pairing.expect(secret)

    @Synchronized
    fun expectAccountPairing(verify: (JsonObject) -> Boolean) {
        accountVerifier = verify
    }

    @Synchronized
    fun isConnected(): Boolean =
        accountIsCurrent?.invoke() != false && controller != null && System.nanoTime() - receivedAt < 15_000_000_000L

    @Synchronized
    fun enqueue(command: JsonObject): Boolean {
        if (!isConnected() ||
            command.toString().toByteArray().size > 12_000
        ) return false
        if (pending?.let { System.nanoTime() < it.expires } == true) return false
        pending = Pending(command, ++nextSequence, System.nanoTime() + 15_000_000_000L)
        lastResult = null
        return true
    }

    @Synchronized
    fun takeResult(): JsonObject? = lastResult.also { lastResult = null }

    suspend fun command(type: String, body: JSONObject): JSONObject = commandLock.withLock {
        check(enqueue(buildJsonObject {
            put("type", type)
            put("body", Json.parseToJsonElement(body.toString()))
        }))
        withTimeout(10_000) {
            var result = takeResult()
            while (result == null) {
                delay(100)
                result = takeResult()
            }
            JSONObject(result.toString())
        }
    }

    private fun handleRequest(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = try {
            val length = session.headers["content-length"]?.toIntOrNull()
            if (session.method != NanoHTTPD.Method.POST || length == null || length !in 1..16_384 ||
                session.headers.containsKey("transfer-encoding")) null else {
                val bytes = ByteArray(length)
                java.io.DataInputStream(session.inputStream).readFully(bytes)
                val body = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                body?.let { dispatch(session.uri, it) }
            }
        } catch (_: Exception) {
            null
        }
        return NanoHTTPD.newFixedLengthResponse(
            if (payload == null) NanoHTTPD.Response.Status.FORBIDDEN else NanoHTTPD.Response.Status.OK,
            "application/json",
            (payload ?: buildJsonObject { put("ok", false) }).toString(),
        ).apply {
            addHeader("Cache-Control", "no-store")
            closeConnection(true)
        }
    }

    @Synchronized
    private fun dispatch(path: String, body: JsonObject): JsonObject? {
        if (accountIsCurrent?.invoke() == false) return null
        if (path == "/lan-connect/pair" || path == "/lan-connect/pair-account") {
            if (controller != null) return null
            val credential = if (path == "/lan-connect/pair-account") {
                if (accountVerifier?.invoke(body) != true) return null
                accountVerifier = null
                pairing.issueVerified()
            } else {
                pairing.authenticate("pair", body)
            }
            return credential?.also {
                controller = it.getValue("controllerId").jsonPrimitive.content
                receivedAt = System.nanoTime()
            }
        }
        val auth = pairing.authenticate("authenticate", body) ?: return null
        if (auth.getValue("controllerId").jsonPrimitive.content != controller) return null
        receivedAt = System.nanoTime()
        val current = pending?.takeIf { System.nanoTime() < it.expires }
        if (current == null) pending = null
        return when (path) {
            "/lan-connect/poll" -> buildJsonObject {
                val available = current?.takeUnless { it.delivered }
                put("command", available?.command ?: JsonNull)
                available?.let { put("seq", it.sequence); it.delivered = true }
            }
            "/lan-connect/reply" -> {
                if (current == null || !current.delivered || body["seq"]?.jsonPrimitive?.content?.toLongOrNull() != current.sequence) return null
                val result = body["result"] as? JsonObject ?: return null
                lastResult = result
                pending = null
                buildJsonObject { put("ok", true) }
            }
            else -> null
        }
    }

    override fun close() {
        server.stop()
        pairing.revokeAll()
    }
}
