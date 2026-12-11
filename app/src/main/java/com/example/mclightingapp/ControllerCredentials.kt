package com.example.mclightingapp

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class ControllerCredentials(context: Context) {
    private val preferences = context.getSharedPreferences("controller_credentials", Context.MODE_PRIVATE)

    data class Remembered(val password: String, val network: String)

    fun enabled(id: String) = preferences.getBoolean("auto:$id", true)
    fun setEnabled(id: String, enabled: Boolean) {
        preferences.edit().putBoolean("auto:$id", enabled).apply()
    }

    fun rejected(id: String) = preferences.getBoolean("rejected:$id", false)
    fun setRejected(id: String, rejected: Boolean) {
        preferences.edit().putBoolean("rejected:$id", rejected).apply()
    }

    fun signedOut(id: String) = preferences.getBoolean("logout:$id", false)
    fun setSignedOut(id: String, signedOut: Boolean) {
        preferences.edit().putBoolean("logout:$id", signedOut).apply()
    }

    fun removePassword(id: String) {
        preferences.edit().remove("password:$id").remove("rejected:$id").apply()
    }

    fun read(id: String): Remembered? {
        if (Build.VERSION.SDK_INT < 23) return null
        val encrypted = preferences.getString("password:$id", null) ?: return null
        val (iv, ciphertext) = encrypted.split(':', limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, decode(iv)))
        cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
        val data = cipher.doFinal(decode(ciphertext)).toString(Charsets.UTF_8)
        return Remembered(data.substringAfter('\n'), data.substringBefore('\n'))
    }

    fun save(id: String, password: String, network: String) {
        check(Build.VERSION.SDK_INT >= 23)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal("$network\n$password".toByteArray(Charsets.UTF_8))
        check(preferences.edit().putString("password:$id", "${encode(cipher.iv)}:${encode(ciphertext)}").commit())
    }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)

    companion object {
        private const val KEY_ALIAS = "mclighting-controller-passwords-v1"

        @androidx.annotation.RequiresApi(23)
        @Synchronized
        private fun key(create: Boolean): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = store.getKey(KEY_ALIAS, null) as? SecretKey
            if (key != null) return key
            check(create) { "Keystore key not available" }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build())
            }.generateKey()
        }
    }
}
