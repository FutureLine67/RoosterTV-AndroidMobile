package com.nuvio.app.connect

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores the prototype's last paired receiver outside Android backup. */
internal class LanConnectSavedPairing(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "connect-lan-pairing-v1"))

    fun save(receiver: LanConnectPairedReceiver) = synchronized(lock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(receiver.storageRecord().toString().toByteArray(Charsets.UTF_8))
        val stream = file.startWrite()
        try {
            stream.write(cipher.iv)
            stream.write(encrypted)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun load(): LanConnectPairedReceiver? = synchronized(lock) {
        val bytes = try { file.readFully() } catch (_: FileNotFoundException) { return@synchronized null }
        require(bytes.size in 29..1024)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        val data = JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8))
        val address = InetAddress.getByAddress(Base64.decode(data.getString("address"), Base64.NO_WRAP))
        LanConnectPairedReceiver(
            InetSocketAddress(address, data.getInt("port")),
            data.getString("pin"),
            data.getString("controllerId"),
            data.getString("token")
        )
    }

    fun clear() = synchronized(lock) { file.delete() }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    private companion object {
        const val ALIAS = "roostertv-connect-lan-pairing-v1"
        val lock = Any()
    }
}
