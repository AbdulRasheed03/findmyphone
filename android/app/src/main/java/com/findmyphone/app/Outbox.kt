package com.findmyphone.app

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * Offline queue for alerts and locations.
 *
 * When the phone has no internet (for example the SIM was pulled out), alerts and
 * locations are kept here instead of being lost, and sent in order as soon as the
 * phone is online again. The file is encrypted with the same Android Keystore key
 * that protects the device key, so coordinates never sit on disk in plain text.
 */
object Outbox {
    private const val TAG = "FMP"
    private const val FILE = "outbox.enc"
    /** About 3 days of locations at one every 5 minutes. Alerts are never dropped for space. */
    private const val MAX_ITEMS = 1000

    /** Sends an alert now, or queues it if the phone is offline. Call from a background thread. */
    fun alert(ctx: Context, type: String, detail: String?) {
        val prefs = Prefs(ctx)
        if (!prefs.isPaired) return
        val now = Instant.now().toString()
        try {
            Api(prefs).alert(type, detail, now)
        } catch (e: Exception) {
            Log.w(TAG, "alert $type queued: ${e.message}")
            add(ctx, JSONObject().put("k", "alert").put("type", type).put("detail", detail ?: JSONObject.NULL).put("t", now))
            // No internet: also text the owner's emergency number for the important ones.
            runCatching { SmsFallback.autoAlert(ctx, type, detail) }
        }
    }

    fun addLocation(ctx: Context, lat: Double, lon: Double, accuracy: Float?, recordedAtIso: String) {
        val o = JSONObject().put("k", "loc").put("lat", lat).put("lon", lon).put("t", recordedAtIso)
        accuracy?.let { o.put("acc", it.toDouble()) }
        add(ctx, o)
    }

    @Synchronized
    fun size(ctx: Context): Int = load(ctx).length()

    /**
     * Sends everything queued, oldest first. Stops at the first failure and keeps the rest.
     * Commands the server hands back while flushing are passed to [onCommands] so none are lost.
     */
    @Synchronized
    fun flush(ctx: Context, onCommands: (List<RemoteCommand>) -> Unit = {}) {
        val prefs = Prefs(ctx)
        if (!prefs.isPaired) return
        val items = load(ctx)
        if (items.length() == 0) return
        val api = Api(prefs)
        var sent = 0
        try {
            while (sent < items.length()) {
                val o = items.getJSONObject(sent)
                try {
                    send(api, o, onCommands)
                } catch (e: java.io.IOException) {
                    // The server permanently rejected this one item (bad data): drop it so it
                    // can't block the rest. Network errors, 401 and 429 stop the flush instead.
                    val code = Regex("^HTTP (\\d{3})").find(e.message ?: "")?.groupValues?.get(1)?.toInt()
                    if (code == null || code !in 400..499 || code == 401 || code == 429) throw e
                    Log.w(TAG, "outbox dropped a rejected item: ${e.message}")
                }
                sent++
            }
        } catch (e: Exception) {
            Log.w(TAG, "outbox flush stopped after $sent: ${e.message}")
        }
        if (sent > 0) {
            val rest = JSONArray()
            for (i in sent until items.length()) rest.put(items.get(i))
            save(ctx, rest)
            Log.i(TAG, "outbox sent $sent, ${rest.length()} left")
        }
    }

    private fun send(api: Api, o: JSONObject, onCommands: (List<RemoteCommand>) -> Unit) {
                when (o.optString("k")) {
                    "loc" -> onCommands(
                        api.sendLocation(
                            o.getDouble("lat"), o.getDouble("lon"),
                            if (o.has("acc")) o.getDouble("acc").toFloat() else null,
                            null, // battery from the past would overwrite the current reading
                            o.getString("t")
                        )
                    )
                    "alert" -> api.alert(o.getString("type"), if (o.isNull("detail")) null else o.getString("detail"), o.getString("t"))
                }
    }

    @Synchronized
    private fun add(ctx: Context, item: JSONObject) {
        val items = load(ctx)
        items.put(item)
        // Over the limit: drop the oldest location, keep every alert.
        while (items.length() > MAX_ITEMS) {
            val idx = (0 until items.length()).firstOrNull { items.getJSONObject(it).optString("k") == "loc" } ?: break
            items.remove(idx)
        }
        save(ctx, items)
    }

    private fun load(ctx: Context): JSONArray {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) return JSONArray()
        val plain = Prefs(ctx).decryptString(f.readText()) ?: return JSONArray()
        return runCatching { JSONArray(plain) }.getOrDefault(JSONArray())
    }

    private fun save(ctx: Context, items: JSONArray) {
        val f = File(ctx.filesDir, FILE)
        if (items.length() == 0) {
            f.delete()
            return
        }
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        tmp.writeText(Prefs(ctx).encryptString(items.toString()))
        tmp.renameTo(f)
    }
}
