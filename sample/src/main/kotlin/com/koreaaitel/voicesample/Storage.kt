package com.koreaaitel.voicesample

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.InputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun readDevice(stream: InputStream): String {
    val buffer = ByteArray(16 * 1024 + 1)
    var size = 0
    while (size < buffer.size) {
        val n = stream.read(buffer, size, buffer.size - size)
        if (n < 0) break
        require(n > 0)
        size += n
    }
    require(size in 1 until buffer.size)
    return String(buffer, 0, size, Charsets.UTF_8)
}

internal class Storage(context: Context) {
    private val prefs = context.getSharedPreferences("sample", Context.MODE_PRIVATE)
    val installation: UUID = prefs.getString("installation", null)?.let(UUID::fromString)
        ?: UUID.randomUUID().also { check(prefs.edit().putString("installation", it.toString()).commit()) }
    private val alias = "voice-sample"
    private val key: SecretKey by lazy {
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        vault.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun encode(name: String, value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    fun read(name: String): String? {
        val bytes = Base64.decode(prefs.getString(name, null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(name.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }

    val enabled get() = prefs.contains("token")
    fun import(json: String) = check(prefs.edit().putString("device", encode("device", json)).remove("token").commit())
    fun bind(token: String) = check(prefs.edit().putString("token", encode("token", token)).commit())
    fun clear() = check(prefs.edit().remove("device").remove("token").commit())
}
