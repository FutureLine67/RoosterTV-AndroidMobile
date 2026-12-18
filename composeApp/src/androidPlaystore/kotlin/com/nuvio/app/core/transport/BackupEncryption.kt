package com.nuvio.vpn.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Keep existing protected Usenet entries readable across upgrades. Do not import VPN profiles. */
internal object VpnBackup {
    @Synchronized
    private fun key(): SecretKey {
        val alias = "nuvio.vpn.backup-cache.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    fun sealCache(json: String) = transform(json, true)
    fun openCache(json: String) = transform(json, false)

    private fun transform(json: String, seal: Boolean): String {
        val data = JSONObject(json)
        for (name in data.keys().asSequence().filter { it == "vpn_profiles_v1" || it.matches(Regex("usenet_sources_v1_p[1-9][0-9]*")) }.toList()) {
            val entry = data.getJSONObject(name)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            if (seal) {
                cipher.init(Cipher.ENCRYPT_MODE, key())
                cipher.updateAAD(name.toByteArray())
                val bytes = entry.toString().toByteArray()
                try {
                    data.put(name, JSONObject()
                        .put("localEncrypted", Base64.encodeToString(cipher.doFinal(bytes), Base64.NO_WRAP))
                        .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)))
                } finally { bytes.fill(0) }
            } else if (entry.has("localEncrypted")) {
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(entry.getString("iv"), Base64.NO_WRAP)))
                cipher.updateAAD(name.toByteArray())
                val bytes = cipher.doFinal(Base64.decode(entry.getString("localEncrypted"), Base64.NO_WRAP))
                try { data.put(name, JSONObject(bytes.decodeToString())) } finally { bytes.fill(0) }
            } else require(entry.optString("t") == "str" && entry.opt("v") is String)
        }
        return data.toString()
    }
}
