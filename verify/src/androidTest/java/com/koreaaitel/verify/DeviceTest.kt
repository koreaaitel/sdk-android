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
}
