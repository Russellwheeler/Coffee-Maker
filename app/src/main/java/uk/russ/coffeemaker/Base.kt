package uk.russ.coffeemaker

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Talks to the ESP32 coffee maker base over the home Wi-Fi. */
class Base(private val addr: String) {

    class BaseException(message: String) : Exception(message)

    fun status(): JSONObject = request("GET", "/api/status", null)
    fun brew(): JSONObject = request("POST", "/api/brew", "{}")
    fun off(): JSONObject = request("POST", "/api/off", "{}")
    fun set(values: JSONObject): JSONObject = request("POST", "/api/set", values.toString())

    fun setSchedule(alarm: String, days: BooleanArray): JSONObject {
        val arr = JSONArray()
        days.forEach { arr.put(if (it) 1 else 0) }
        return set(JSONObject().put("alarm", alarm).put("days", arr))
    }

    private fun request(method: String, path: String, body: String?): JSONObject {
        val conn = URL("http://$addr$path").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 4000
            conn.readTimeout = 8000          // brewing waits for the plug
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            if (conn.responseCode != 200) throw BaseException("Base replied ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            if (!json.optBoolean("ok", true)) throw BaseException(json.optString("error", "Base refused"))
            return json
        } catch (e: java.io.IOException) {
            throw BaseException("Couldn't reach the coffee maker base at $addr")
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** Days array from the base's JSON, Mon … Sun. */
        fun days(s: JSONObject): BooleanArray {
            val a = s.optJSONArray("days") ?: return BooleanArray(7) { true }
            return BooleanArray(7) { a.optInt(it, 1) != 0 }
        }
    }
}
