package com.nuvio.app.connect

import android.net.Network
import android.util.Base64
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Opens a direct connection on the network selected by LAN discovery. */
internal fun openLanConnectSocket(
    network: Network,
    endpoint: InetSocketAddress,
    publicKeyPin: String
): SSLSocket {
    val address = requireNotNull(endpoint.address)
    require(address.isSiteLocalAddress || address.isLinkLocalAddress)
    require(endpoint.port in 1..65535)
    val pin = Base64.decode(publicKeyPin, Base64.URL_SAFE or Base64.NO_WRAP)
    require(pin.size == 32)
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Unexpected Connect client certificate")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val certificate = chain?.firstOrNull() ?: throw CertificateException("Missing Connect receiver certificate")
            certificate.checkValidity()
            val actual = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
            if (!MessageDigest.isEqual(pin, actual)) throw CertificateException("Connect receiver identity changed")
        }
    }
    val tls = SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(trust), null) }
    val socket = network.socketFactory.createSocket()
    try {
        socket.connect(endpoint, 5000)
        return (tls.socketFactory.createSocket(socket, address.hostAddress, endpoint.port, true) as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            soTimeout = 5000
            startHandshake()
        }
    } catch (error: Exception) {
        runCatching { socket.close() }
        throw error
    }
}
