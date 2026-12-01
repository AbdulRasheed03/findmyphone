package com.findmyphone.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat

/** Listens for "FMP <code> LOCATE|RING|STOP" text messages. */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val prefs = Prefs(context)
        if (!prefs.isPaired || prefs.smsCodeHash == null) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val sender = messages.firstOrNull()?.originatingAddress ?: return
        val body = messages.joinToString("") { it.messageBody ?: "" }
        if (!body.trimStart().startsWith("FMP", ignoreCase = true)) return

        val cmd = SmsFallback.parse(context, sender, body) ?: return
        Log.i("FMP", "SMS command ${cmd.action}")

        val pending = goAsync()
        Api.io.execute {
            runCatching { Outbox.alert(context, "sms_command", "${cmd.action} requested by SMS from ${cmd.sender}") }
            pending.finish()
        }

        when (cmd.action) {
            "RING" -> {
                Siren.start(context)
                SmsFallback.send(context, cmd.sender, "Find My Phone: siren is on. Text FMP <code> STOP to stop it.")
            }
            "STOP" -> {
                Siren.stop()
                SmsFallback.send(context, cmd.sender, "Find My Phone: siren stopped.")
            }
            "LOCATE" -> {
                // The tracking service gets a fresh high-accuracy fix and replies by SMS.
                val start = Intent(context, TrackingService::class.java)
                    .setAction(TrackingService.ACTION_SMS_LOCATE)
                    .putExtra(TrackingService.EXTRA_REPLY_TO, cmd.sender)
                val started = runCatching { ContextCompat.startForegroundService(context, start) }.isSuccess
                if (!started) {
                    // Service could not start from the background: reply with the last known fix.
                    Api.io.execute {
                        SmsFallback.send(
                            context, cmd.sender,
                            "Find My Phone: " + SmsFallback.locationText(SmsFallback.lastLocation(context), SmsFallback.batteryPercent(context))
                        )
                    }
                }
            }
        }
    }
}
