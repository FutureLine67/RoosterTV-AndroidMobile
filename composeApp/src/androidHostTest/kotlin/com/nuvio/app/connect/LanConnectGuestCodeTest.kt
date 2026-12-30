package com.nuvio.app.connect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class LanConnectGuestCodeTest {
    @Test
    fun decodesTheReceiverGuestCodeWireFormat() {
        val pin = ByteArray(32) { it.toByte() }
        val secret = ByteArray(32) { (it + 32).toByte() }
        val endpoint = byteArrayOf(192.toByte(), 168.toByte(), 0, 8, 0xBA.toByte(), 0x24)
        val code = "RT1-" + LanConnectAccountCredential.encode(endpoint + pin + secret)

        val decoded = readGuestCode(code)
        assertEquals("192.168.0.8", decoded.endpoint.address.hostAddress)
        assertEquals(47652, decoded.endpoint.port)
        assertEquals(LanConnectAccountCredential.encode(pin), decoded.pin)
        assertEquals(LanConnectAccountCredential.encode(secret), decoded.secret)
        assertFails { readGuestCode(code.dropLast(1)) }
        assertFails { readGuestCode(code + "==") }
    }
}
