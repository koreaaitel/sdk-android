package com.koreaaitel.verify

import android.content.Intent
import android.provider.Telephony
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import java.security.Signature
import java.util.Base64
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class DeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun installationIsRestorableAndSigns() {
        val scope = UUID.randomUUID().toString()
        val installation = Installation(scope)
        try {
            assertThrows(VerifyException::class.java) { installation.load(false) }
            val key = installation.load(true)
            assertNull(key.private.encoded)
            val restored = Installation(scope).load(false)
            assertArrayEquals(key.public.encoded, restored.public.encoded)
            val challenge = "kat-binding-v1." + "a".repeat(43)
            val signature = Base64.getDecoder().decode(restored.sign(challenge))
            assertTrue(Signature.getInstance("SHA256withECDSA").run {
                initVerify(key.public)
                update(challenge.toByteArray())
                verify(signature)
            })
        } finally {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .deleteEntry("KoreaAITelVerify." + scope.toByteArray().fingerprint())
        }
    }

    @Test fun onlyDefaultSmsComposerOrFailClosed() {
        if (!KoreaAITelVerify.isSupported(context)) {
            assertThrows(VerifyException::class.java) { smsIntent(context, "07000000000", "123456") }
            return
        }
        val intent = smsIntent(context, "07000000000", "123456")
        assertEquals(Intent.ACTION_SENDTO, intent.action)
        assertEquals("smsto:07000000000", intent.dataString)
        assertEquals(Telephony.Sms.getDefaultSmsPackage(context), intent.getPackage())
        assertEquals("123456", intent.getStringExtra("sms_body"))
        assertEquals(setOf("sms_body"), intent.extras!!.keySet())
    }

    @Test fun appKeyCarriesItsAttestation() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val keys = HardwareAppKeys(context)
        val binding = "DB_" + "0".repeat(32)
        val made = keys.create(binding, "kat-caller-key-v1." + "9".repeat(64))
        assertTrue(made.certificates.size >= 3)
        assertArrayEquals(made.key.public.encoded, keys.load(binding)!!.public.encoded)
        assertFalse(keys.isEnrolled("DB_" + "1".repeat(32)))
        // An emulator proves nothing. The server must refuse this chain.
        made.certificates.fold(ByteArray(0)) { a, b -> a + b }.base64().chunked(3000)
            .forEachIndexed { i, part -> android.util.Log.i("KatAttestation", "$i:$part") }
    }
}
