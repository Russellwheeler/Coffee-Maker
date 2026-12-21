package uk.russ.coffeemaker

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Talks to a Tapo P100/P105 plug on the local Wi-Fi using TP-Link's KLAP protocol
 * (the one current Tapo firmware uses). Every call does a fresh handshake, which is
 * slower by a fraction of a second but never trips over an expired session.
 */
class Tapo(private val ip: String, email: String, password: String) {

    private val authHash = sha256(sha1(email.toByteArray()) + sha1(password.toByteArray()))
    private val base = "http://$ip/app"

    class TapoException(message: String) : Exception(message)

    private class Session(
        val cookie: String,
        val key: ByteArray,
        val iv: ByteArray,
        var seq: Int,
        val sig: ByteArray,
        val born: Long = System.currentTimeMillis(),
    )

    // ---------- public calls ----------

    fun deviceInfo(): JSONObject = call("get_device_info", JSONObject())

    fun setOn(on: Boolean) {
        call("set_device_info", JSONObject().put("device_on", on))
    }

    /** The plug's own auto-off: whenever it is switched on, it switches itself off after [minutes]. */
    fun setAutoOff(enabled: Boolean, minutes: Int) {
        call("set_auto_off_config", JSONObject().put("enable", enabled).put("delay_min", minutes))
    }

    /**
     * Current power in watts, or null if the plug can't measure it (P100/P105).
     * Newer P110 firmware gives the live figure in get_emeter_data; get_energy_usage's
     * current_power can read 0 there, so that one is only the last resort.
     */
    fun powerWatts(): Double? {
        fun tryCall(method: String): JSONObject? = try {
            call(method, JSONObject())
        } catch (e: TapoException) {
            if (e.message?.contains("refused") == true) null else throw e
        }
        val methods = POWER_METHOD[ip]?.let { listOf(it) }
            ?: listOf("get_emeter_data", "get_current_power", "get_energy_usage")
        for (m in methods) {
            val r = tryCall(m) ?: continue
            val w = when (m) {
                "get_emeter_data" -> if (r.has("power_mw")) r.getDouble("power_mw") / 1000.0 else null
                "get_current_power" -> if (r.has("current_power")) r.getDouble("current_power") else null
                else -> if (r.has("current_power")) r.getDouble("current_power") / 1000.0 else null
            }
            if (w != null) { POWER_METHOD[ip] = m; return w }
        }
        return null
    }

    /** Energy used today in watt-hours, or null if the plug doesn't measure it. */
    fun todayWh(): Double? = try {
        val r = call("get_energy_usage", JSONObject())
        if (r.has("today_energy")) r.getDouble("today_energy") else null
    } catch (e: TapoException) {
        if (e.message?.contains("refused") == true) null else throw e
    }

    fun autoOffConfig(): JSONObject = call("get_auto_off_config", JSONObject().put("start_index", 0))

    // ---------- protocol ----------

    private val cacheKey = ip + ":" + authHash.joinToString("") { "%02x".format(it) }

    private fun call(method: String, params: JSONObject): JSONObject = synchronized(LOCK) {
        val cached = SESSIONS[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.born < 20 * 60_000L) {
            try {
                return callWith(cached, method, params)
            } catch (e: Exception) {
                if (e is TapoException && e.message?.contains("refused") == true) throw e   // a real answer, not a stale session
                SESSIONS.remove(cacheKey)
            }
        }
        val fresh = handshake()
        SESSIONS[cacheKey] = fresh
        try {
            return callWith(fresh, method, params)
        } catch (e: TapoException) {
            if (e.message?.contains("refused") != true) SESSIONS.remove(cacheKey)
            throw e
        }
    }

    private fun callWith(s: Session, method: String, params: JSONObject): JSONObject {
        val req = JSONObject()
            .put("method", method)
            .put("params", params)
            .put("request_time_milli", System.currentTimeMillis())
            .put("terminal_uuid", TERMINAL_UUID)
            .toString()

        s.seq += 1
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(s.key, "AES"), IvParameterSpec(s.iv + int32(s.seq)))
        val ct = cipher.doFinal(req.toByteArray())
        val body = sha256(s.sig + int32(s.seq) + ct) + ct

        val (code, resp, _) = post("$base/request?seq=${s.seq}", body, s.cookie)
        if (code != 200) throw TapoException("Plug replied $code to $method")
        if (resp.size < 48) throw TapoException("Short reply from plug")

        val dec = Cipher.getInstance("AES/CBC/PKCS5Padding")
        dec.init(Cipher.DECRYPT_MODE, SecretKeySpec(s.key, "AES"), IvParameterSpec(s.iv + int32(s.seq)))
        val json = JSONObject(String(dec.doFinal(resp.copyOfRange(32, resp.size))))
        val err = json.optInt("error_code", 0)
        if (err != 0) throw TapoException("Plug refused $method (error $err)")
        return json.optJSONObject("result") ?: JSONObject()
    }

    private fun handshake(): Session {
        val local = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val (c1, r1, cookieHeader) = post("$base/handshake1", local, null)
        if (c1 == 403) throw TapoException("Plug refused the app – turn on Third-Party Compatibility in the Tapo app (Me → Third-Party Services)")
        if (c1 != 200 || r1.size < 48) throw TapoException("Couldn't reach the plug at $ip (handshake $c1)")
        val remote = r1.copyOfRange(0, 16)
        val serverHash = r1.copyOfRange(16, 48)
        if (!MessageDigest.isEqual(serverHash, sha256(local + remote + authHash))) {
            throw TapoException("Tapo email or password is wrong (both are case-sensitive)")
        }
        val cookie = cookieHeader?.split(";")?.firstOrNull { it.trim().startsWith("TP_SESSIONID=") }?.trim()
            ?: throw TapoException("Plug didn't send a session cookie")

        val (c2, _, _) = post("$base/handshake2", sha256(remote + local + authHash), cookie)
        if (c2 != 200) throw TapoException("Plug rejected the login (handshake2 $c2)")

        val key = sha256("lsk".toByteArray() + local + remote + authHash).copyOfRange(0, 16)
        val fullIv = sha256("iv".toByteArray() + local + remote + authHash)
        val seq = ByteBuffer.wrap(fullIv, 28, 4).int
        val sig = sha256("ldk".toByteArray() + local + remote + authHash).copyOfRange(0, 28)
        return Session(cookie, key, fullIv.copyOfRange(0, 12), seq, sig)
    }

    private fun post(url: String, body: ByteArray, cookie: String?): Triple<Int, ByteArray, String?> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.doOutput = true
            conn.useCaches = false
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            if (cookie != null) conn.setRequestProperty("Cookie", cookie)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { input ->
                val out = ByteArrayOutputStream()
                input.copyTo(out)
                out.toByteArray()
            } ?: ByteArray(0)
            return Triple(code, bytes, conn.getHeaderField("Set-Cookie"))
        } catch (e: java.io.IOException) {
            throw TapoException("Couldn't reach the plug at $ip – is the phone on your home Wi-Fi?")
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private val LOCK = Any()
        private val SESSIONS = HashMap<String, Session>()
        private val POWER_METHOD = HashMap<String, String>()
        private val TERMINAL_UUID = UUID.randomUUID().toString()
        private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        private fun sha1(b: ByteArray) = MessageDigest.getInstance("SHA-1").digest(b)
        private fun int32(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    }
}
