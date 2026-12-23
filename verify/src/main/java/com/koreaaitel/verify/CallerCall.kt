package com.koreaaitel.verify

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.ProviderException
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive

/** The key that proves this is the registered app on a genuine device. One per registration. */
internal interface AppKeys {
    class Attested(val key: KeyPair, val certificates: List<ByteArray>)
    fun load(binding: String): KeyPair?
    /** Replaces any earlier key. */
    fun create(binding: String, challenge: String): Attested
    fun isEnrolled(binding: String): Boolean
    fun setEnrolled(binding: String)
}

internal class HardwareAppKeys(context: Context) : AppKeys {
    private val saved = context.getSharedPreferences("KoreaAITelCaller", Context.MODE_PRIVATE)
    private fun alias(binding: String) = "KoreaAITelCaller.$binding"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun load(binding: String): KeyPair? {
        val entry = store().getEntry(alias(binding), null) as? KeyStore.PrivateKeyEntry ?: return null
        return KeyPair(entry.certificate.publicKey, entry.privateKey)
    }

    override fun create(binding: String, challenge: String): AppKeys.Attested {
        val spec = KeyGenParameterSpec.Builder(alias(binding), KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge.toByteArray())
            .build()
        val key = try {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                .apply { initialize(spec) }.generateKeyPair()
        } catch (e: ProviderException) {
            // Newer devices fetch their attestation certificates over the network.
            val cause = e.cause
            val transient = Build.VERSION.SDK_INT >= 33 && cause is android.security.KeyStoreException &&
                cause.isTransientFailure
            throw VerifyException(if (transient) Reason.NETWORK else Reason.UNSUPPORTED)
        }
        val chain = store().getCertificateChain(alias(binding))?.map { it.encoded }.orEmpty()
        if (chain.size < 3) throw VerifyException(Reason.UNSUPPORTED)
        return AppKeys.Attested(key, chain)
    }

    override fun isEnrolled(binding: String): Boolean = saved.getBoolean(binding, false)
    override fun setEnrolled(binding: String) { saved.edit().putBoolean(binding, true).commit() }
}

internal fun ByteArray.sha256(): ByteArray = MessageDigest.getInstance("SHA-256").digest(this)

@Serializable internal class KeyChallenge(
    val registered: Boolean, val nonce: String? = null, val challenge: String? = null
)
@Serializable internal class KeyReply(val registered: Boolean)

@Serializable internal class CallReply(
    val callUuid: String, val caller: String, val expiresAt: String, val sip: Sip, val iceServers: List<Ice>
) {
    @Serializable class Sip(
        val wsUrl: String, val realm: String, val username: String, val password: String, val from: String
    )
    @Serializable class Ice(val urls: JsonElement, val username: String? = null, val credential: String? = null) {
        fun list(): List<String> =
            (urls as? JsonArray)?.map { it.jsonPrimitive.content } ?: listOf(urls.jsonPrimitive.content)
    }

    fun access(id: UUID, destination: String): CallerCallAccess {
        val url = runCatching { URI(sip.wsUrl) }.getOrNull()
        val host = url?.host.orEmpty()
        val expiry = runCatching { Instant.parse(expiresAt) }.getOrNull()
        checkResponse(callUuid == id.toString() && url?.scheme == "wss" &&
            (host.endsWith(".koreaaitel.com") || host.endsWith(".claw-ops.com")) &&
            sip.username.matches(Regex("cncall_[a-f0-9]{32}")) && sip.password.isNotEmpty() &&
            sip.from.matches(Regex("070[0-9]{8}")) && caller.matches(Regex("010[*]{4}[0-9]{4}")) && expiry != null)
        return CallerCallAccess(id, destination, caller, sip.from, sip.username, sip.password, sip.realm, sip.wsUrl,
            iceServers.map { CallerCallAccess.IceServer(it.list(), it.username, it.credential) }, expiry!!)
    }
}
