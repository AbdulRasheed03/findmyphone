package com.findmyphone.app

import android.app.Activity
import android.app.KeyguardManager
import android.os.Bundle
import android.widget.Toast

/**
 * Lets the owner stop the siren from the phone itself.
 * Asks for the phone's own PIN, pattern, password or fingerprint first,
 * so someone who took the phone cannot silence it.
 */
class StopAlarmActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Siren.isRunning) {
            finish()
            return
        }
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) {
            // No screen lock set on this phone, so there is nothing to check against.
            stopAndFinish()
            return
        }
        @Suppress("DEPRECATION")
        val confirm = km.createConfirmDeviceCredentialIntent(
            "Stop alarm",
            "Confirm it's you to stop the alarm"
        )
        if (confirm == null) stopAndFinish() else startActivityForResult(confirm, REQ_CONFIRM)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CONFIRM && resultCode == RESULT_OK) {
            stopAndFinish()
        } else {
            Toast.makeText(this, "Not confirmed. Alarm keeps ringing.", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun stopAndFinish() {
        Siren.stop()
        Toast.makeText(this, "Alarm stopped", Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        private const val REQ_CONFIRM = 1
    }
}
