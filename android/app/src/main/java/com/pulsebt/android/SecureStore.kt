package com.pulsebt.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Small secrets, encrypted with a key that never leaves the Android Keystore. */
class SecureStore(context: Context, private val slot: String = "") {
    private val prefs = context.getSharedPreferences("pulse_secure", Context.MODE_PRIVATE)
    private val alias = "pulse_master"

    private fun masterKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    /** Proxies belong to the phone, and the keys with a colon carry the address of their account already */
    private fun full(name: String) = if (slot.isEmpty() || name == "proxy" || ':' in name) name else "$slot/$name"

    @Synchronized
    fun put(name: String, value: ByteArray) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, masterKey())
            val sealed = cipher.iv + cipher.doFinal(value)
            prefs.edit().putString(full(name), Base64.encodeToString(sealed, Base64.NO_WRAP)).commit()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun get(name: String): ByteArray? {
        val sealed = prefs.getString(full(name), null) ?: return null
        return try {
            val raw = Base64.decode(sealed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(128, raw, 0, 12))
            cipher.doFinal(raw, 12, raw.size - 12)
        } catch (_: Exception) {
            null
        }
    }

    fun remove(name: String) {
        prefs.edit().remove(full(name)).apply()
    }
}
