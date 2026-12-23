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
                // 새 휴대폰이나 다시 설치한 앱에는 키가 없다. 다시 등록해야 한다.
                if (!create) throw VerifyException(Reason.REGISTRATION_INVALID)
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .apply { initialize(spec) }.generateKeyPair()
            }
        } catch (e: VerifyException) {
            throw e
        } catch (_: Exception) {
            throw VerifyException(Reason.KEY)
        }
    }
}
