package com.koreaaitel.verify

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.TelephonyManager

internal fun smsIntent(context: Context, to: String, body: String): Intent {
    val pm = context.packageManager
    val messaging = if (Build.VERSION.SDK_INT >= 33) {
        pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING)
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(TelephonyManager::class.java)?.isSmsCapable == true
    }
    if (!messaging) throw VerifyException(Reason.UNSUPPORTED)
    val app = Telephony.Sms.getDefaultSmsPackage(context) ?: throw VerifyException(Reason.UNSUPPORTED)
    val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", to, null))
        .setPackage(app).putExtra("sms_body", body)
    if (intent.resolveActivity(pm) == null) throw VerifyException(Reason.UNSUPPORTED)
    return intent
}
