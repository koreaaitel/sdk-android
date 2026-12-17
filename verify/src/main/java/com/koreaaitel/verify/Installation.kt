package com.koreaaitel.verify

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

internal fun ByteArray.fingerprint(): String =
    MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }

internal fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)

internal fun KeyPair.sign(challenge: String): String =
    Signature.getInstance("SHA256withECDSA").run {
        initSign(this@sign.getPrivate())
        update(challenge.toByteArray())
        sign().base64()
    }

internal class Installation(userScope: String) {
    private val alias = "KoreaAITelVerify." + userScope.toByteArray().fingerprint()

    init { require(userScope.isNotBlank()) }

    fun load(create: Boolean): KeyPair = synchronized(Installation::class.java) {
        try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(alias)) {
                val entry = store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
                KeyPair(entry.certificate.publicKey, entry.privateKey)
            } else {
                if (!create) throw VerifyException(Reason.KEY)
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .apply { initialize(spec) }.generateKeyPair()
            }
        } catch (_: Exception) {
            throw VerifyException(Reason.KEY)
        }
    }
}
