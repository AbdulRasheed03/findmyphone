package com.findmyphone.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts protection after a reboot or app update, and tells the owner the phone restarted. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Keystore and app storage are not ready before the first unlock after boot.
        if (intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED) return

        val prefs = Prefs(context)
        if (!prefs.isPaired) return
        TrackingService.start(context)

        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val pending = goAsync()
            Api.io.execute {
                runCatching { Outbox.alert(context, "boot", "Phone was restarted") }
                pending.finish()
            }
        }
    }
}
