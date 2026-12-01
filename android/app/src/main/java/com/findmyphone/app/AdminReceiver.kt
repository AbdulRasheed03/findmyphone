package com.findmyphone.app

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.UserHandle

/** Device admin: gives remote lock and erase, and reports wrong unlock attempts. */
class AdminReceiver : DeviceAdminReceiver() {

    override fun onPasswordFailed(context: Context, intent: Intent, user: UserHandle) {
        val prefs = Prefs(context)
        if (!prefs.isPaired) return
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val attempts = dpm.currentFailedPasswordAttempts
        // Alert from the 2nd wrong attempt so a single typo does not spam the owner.
        if (attempts >= 2) {
            val pending = goAsync()
            Api.io.execute {
                runCatching { Outbox.alert(context, "unlock_failed", "$attempts wrong unlock attempts in a row") }
                pending.finish()
            }
        }
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        context.getString(R.string.admin_disable_warning)

    override fun onDisabled(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (!prefs.isPaired) return
        val pending = goAsync()
        Api.io.execute {
            runCatching { Outbox.alert(context, "device_admin_disabled", "Remote lock and erase were turned off on the phone") }
            pending.finish()
        }
    }
}
