package com.aether.feature.auth.sms

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.os.BundleCompat
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.privacy.MaximumPrivacy
import com.google.android.gms.auth.api.phone.SmsRetriever
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status

/**
 * SMS User Consent API: while [listening], Play services watches for the one incoming SMS that contains a code, asks
 * the user once ("Allow Aether to read this message?") and hands back that single message — no SMS permission and no
 * app-hash in the message are needed. The extracted code goes to [onCode]. Devices without Play services simply
 * never deliver a broadcast, so manual entry keeps working.
 */
@Composable
fun SmsUserConsentEffect(listening: Boolean, onCode: (String) -> Unit) {
    val context = LocalContext.current
    val currentOnCode by rememberUpdatedState(onCode)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            SmsCodeExtractor.extract(result.data?.getStringExtra(SmsRetriever.EXTRA_SMS_MESSAGE))?.let(currentOnCode)
        }
    }
    DisposableEffect(listening, context) {
        // The helper is Play services' own process.
        if (!listening || MaximumPrivacy.on) return@DisposableEffect onDispose { }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != SmsRetriever.SMS_RETRIEVED_ACTION) return
                val extras = intent.extras ?: return
                val status = BundleCompat.getParcelable(extras, SmsRetriever.EXTRA_STATUS, Status::class.java) ?: return
                if (status.statusCode != CommonStatusCodes.SUCCESS) return
                IntentCompat.getParcelableExtra(intent, SmsRetriever.EXTRA_CONSENT_INTENT, Intent::class.java)?.let { consent ->
                    try {
                        launcher.launch(consent)
                    } catch (e: android.content.ActivityNotFoundException) {
                        SafeLogger.w(TAG, e) { "SMS consent screen unavailable" }
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(SmsRetriever.SMS_RETRIEVED_ACTION),
            SmsRetriever.SEND_PERMISSION,
            null,
            ContextCompat.RECEIVER_EXPORTED,
        )
        SmsRetriever.getClient(context).startSmsUserConsent(null)
            .addOnFailureListener { SafeLogger.i(TAG) { "SMS user consent unavailable: ${it.javaClass.simpleName}" } }
        onDispose { context.unregisterReceiver(receiver) }
    }
}

private const val TAG = "SmsUserConsent"
