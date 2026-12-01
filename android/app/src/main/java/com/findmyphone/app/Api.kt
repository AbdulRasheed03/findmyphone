package com.findmyphone.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class RemoteCommand(val id: Int, val type: String, val message: String?)

/** Blocking HTTP client. Call from a background thread (see [Api.io]). */
class Api(private val prefs: Prefs) {

    private val json = "application/json".toMediaType()

    private fun base(): String = prefs.serverUrl!!.trimEnd('/')

    private fun authed(path: String): Request.Builder = Request.Builder()
        .url(base() + path)
        .header("X-Device-Id", prefs.deviceId ?: "")
        .header("Authorization", "Bearer " + (prefs.deviceKey ?: ""))

    private fun exec(req: Request): String {
        client.newCall(req).execute().use { res ->
            val body = res.body?.string() ?: ""
            if (!res.isSuccessful) throw IOException("HTTP ${res.code}: $body")
            return body
        }
    }

    /** Returns (deviceId, deviceKey). */
    fun pair(serverUrl: String, code: String, model: String): Pair<String, String> {
        val body = JSONObject().put("code", code).put("model", model).toString().toRequestBody(json)
        val req = Request.Builder().url(serverUrl.trimEnd('/') + "/api/device/pair").post(body).build()
        val j = JSONObject(exec(req))
        return j.getString("device_id") to j.getString("device_key")
    }

    fun sendLocation(lat: Double, lon: Double, accuracy: Float?, battery: Int?, recordedAtIso: String): List<RemoteCommand> {
        val o = JSONObject().put("lat", lat).put("lon", lon).put("recorded_at", recordedAtIso)
        accuracy?.let { o.put("accuracy", it.toDouble()) }
        battery?.let { o.put("battery", it) }
        val res = JSONObject(exec(authed("/api/device/location").post(o.toString().toRequestBody(json)).build()))
        return parseCommands(res.optJSONArray("commands") ?: JSONArray())
    }

    fun pollCommands(): List<RemoteCommand> =
        parseCommands(JSONArray(exec(authed("/api/device/commands").get().build())))

    fun ack(id: Int, ok: Boolean, result: String) {
        val o = JSONObject().put("status", if (ok) "done" else "failed").put("result", result.take(500))
        exec(authed("/api/device/commands/$id/ack").post(o.toString().toRequestBody(json)).build())
    }

    fun alert(type: String, detail: String?, occurredAtIso: String? = null) {
        val o = JSONObject().put("type", type)
        occurredAtIso?.let { o.put("occurred_at", it) }
        detail?.let { o.put("detail", it.take(500)) }
        exec(authed("/api/device/alerts").post(o.toString().toRequestBody(json)).build())
    }

    private fun parseCommands(arr: JSONArray): List<RemoteCommand> = (0 until arr.length()).map {
        val c = arr.getJSONObject(it)
        RemoteCommand(c.getInt("id"), c.getString("type"), if (c.isNull("message")) null else c.optString("message"))
    }

    companion object {
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        /** Single background thread for all network work, so calls never overlap. */
        val io = Executors.newSingleThreadExecutor()
    }
}
