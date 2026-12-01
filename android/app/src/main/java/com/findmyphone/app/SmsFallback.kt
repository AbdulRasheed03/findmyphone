package com.findmyphone.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import java.security.MessageDigest
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * SMS backup for places with signal too weak for mobile data.
 *
 * 1. Commands by SMS: anyone who knows the secret code can text the phone
 *      FMP <code> LOCATE | RING | STOP
 *    and gets a reply with the location. 3 wrong codes from a number block it for an hour.
 * 2. Automatic SMS: important alerts raised while the phone is offline are also texted,
 *    with the last known location, to the owner's emergency number.
 */
object SmsFallback {
    private const val TAG = "FMP"
    private const val MAX_FAILS = 3
    private const val LOCKOUT_MS = 60 * 60_000L
    private const val AUTO_SMS_GAP_MS = 30 * 60_000L

    /** Alerts worth an SMS when the dashboard can't be reached. */
    private val SMS_WORTHY = setOf("unlock_failed", "low_battery", "device_admin_disabled", "sim_changed")

    private val COMMAND = Regex("""^\s*FMP\s+(\S+)\s+(LOCATE|RING|STOP)\s*$""", RegexOption.IGNORE_CASE)

    data class Command(val action: String, val sender: String)

    fun canSend(ctx: Context) = granted(ctx, Manifest.permission.SEND_SMS)
    fun canReceive(ctx: Context) = granted(ctx, Manifest.permission.RECEIVE_SMS)

    fun hashSecret(code: String): String =
        MessageDigest.getInstance("SHA-256").digest(code.trim().toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * Checks an incoming SMS. Returns the command if the code is right, or null.
     * Wrong codes are counted per sender and raise an alert at the limit.
     */
    @Synchronized
    fun parse(ctx: Context, sender: String, body: String): Command? {
        val m = COMMAND.matchEntire(body) ?: return null
        val prefs = Prefs(ctx)
        val expected = prefs.smsCodeHash ?: return null
        val fails = JSONObject(prefs.smsFailures ?: "{}")
        val now = System.currentTimeMillis()
        val entry = fails.optJSONObject(sender)
        if (entry != null && entry.optInt("n") >= MAX_FAILS && now - entry.optLong("t") < LOCKOUT_MS) {
            Log.w(TAG, "SMS command ignored: $sender is locked out")
            return null
        }
        val given = hashSecret(m.groupValues[1])
        if (!MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())) {
            val n = if (entry != null && now - entry.optLong("t") < LOCKOUT_MS) entry.optInt("n") + 1 else 1
            fails.put(sender, JSONObject().put("n", n).put("t", now))
            prefs.smsFailures = fails.toString()
            if (n == MAX_FAILS) {
                Api.io.execute { runCatching { Outbox.alert(ctx, "sms_code_failed", "$MAX_FAILS wrong SMS codes from $sender, blocked for 1 hour") } }
            }
            return null
        }
        fails.remove(sender)
        prefs.smsFailures = fails.toString()
        return Command(m.groupValues[2].uppercase(Locale.ROOT), sender)
    }

    fun send(ctx: Context, to: String, text: String) {
        if (!canSend(ctx)) return
        try {
            val sms = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
            else @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = sms.divideMessage(text)
            sms.sendMultipartTextMessage(to, null, parts, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "SMS send failed: ${e.message}")
        }
    }

    fun locationText(loc: Location?, battery: Int?): String {
        if (loc == null) return "Location not available yet" + (battery?.let { ", battery $it%" } ?: "") + "."
        val lat = "%.5f".format(Locale.ROOT, loc.latitude)
        val lon = "%.5f".format(Locale.ROOT, loc.longitude)
        val acc = if (loc.hasAccuracy()) " (±${loc.accuracy.toInt()} m)" else ""
        val time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        val batt = battery?.let { ", battery $it%" } ?: ""
        return "$lat,$lon$acc$batt, at $time. https://maps.google.com/?q=$lat,$lon"
    }

    /** Called when an alert could not reach the server. Runs on a background thread. */
    fun autoAlert(ctx: Context, type: String, detail: String?) {
        if (type !in SMS_WORTHY) return
        val prefs = Prefs(ctx)
        val to = prefs.smsNumber ?: return
        if (!canSend(ctx)) return
        val sent = JSONObject(prefs.smsAutoSent ?: "{}")
        val now = System.currentTimeMillis()
        if (now - sent.optLong(type) < AUTO_SMS_GAP_MS) return
        sent.put(type, now)
        prefs.smsAutoSent = sent.toString()
        val battery = batteryPercent(ctx)
        send(ctx, to, "Find My Phone alert: ${detail ?: type}. Last location: ${locationText(lastLocation(ctx), battery)}")
    }

    @Suppress("MissingPermission")
    fun lastLocation(ctx: Context): Location? {
        if (!granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) return null
        return runCatching {
            Tasks.await(LocationServices.getFusedLocationProviderClient(ctx).lastLocation, 5, TimeUnit.SECONDS)
        }.getOrNull()
    }

    fun batteryPercent(ctx: Context): Int? =
        ctx.getSystemService(android.os.BatteryManager::class.java)
            ?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }

    private fun granted(ctx: Context, p: String) =
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
}
