package uk.russ.coffeemaker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** One daily coffee time. days: bit 0 = Monday … bit 6 = Sunday. */
data class TeaTime(var hour: Int, var minute: Int, var days: Int = 0x7F, var enabled: Boolean = true) {
    fun toJson(): JSONObject = JSONObject().put("h", hour).put("m", minute).put("d", days).put("e", enabled)

    fun label(): String = String.format("%02d:%02d", hour, minute)

    fun daysLabel(): String {
        if (days == 0x7F) return "Every day"
        if (days == 0x1F) return "Weekdays"
        if (days == 0x60) return "Weekends"
        if (days == 0) return "No days"
        return DAY_NAMES.indices.filter { days and (1 shl it) != 0 }.joinToString(" ") { DAY_NAMES[it] }
    }

    /** Next time this fires, strictly after [now] (millis), or null if no days chosen. */
    fun nextAfter(now: Long): Long? {
        if (!enabled || days == 0) return null
        val c = Calendar.getInstance()
        c.timeInMillis = now
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        c.set(Calendar.HOUR_OF_DAY, hour)
        c.set(Calendar.MINUTE, minute)
        for (i in 0..7) {
            if (c.timeInMillis > now && days and (1 shl mondayIndex(c)) != 0) return c.timeInMillis
            c.add(Calendar.DAY_OF_MONTH, 1)
            c.set(Calendar.HOUR_OF_DAY, hour)
            c.set(Calendar.MINUTE, minute)
        }
        return null
    }

    companion object {
        val DAY_NAMES = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        fun fromJson(o: JSONObject) = TeaTime(o.getInt("h"), o.getInt("m"), o.optInt("d", 0x7F), o.optBoolean("e", true))
        fun mondayIndex(c: Calendar): Int = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7  // Mon=0 … Sun=6
    }
}

class Store(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("teamaker", Context.MODE_PRIVATE)

    var ip: String
        get() = p.getString("ip", "") ?: ""
        set(v) = p.edit().putString("ip", v.trim()).apply()

    var email: String
        get() = p.getString("email", "") ?: ""
        set(v) = p.edit().putString("email", v.trim()).apply()

    var password: String
        get() = p.getString("password", "") ?: ""
        set(v) = p.edit().putString("password", v).apply()

    /** How long the kettle gets power for each time it's switched on. */
    var runMinutes: Int
        get() = p.getInt("run", 20)
        set(v) = p.edit().putInt("run", v.coerceIn(1, 120)).apply()

    /** A one-off "tea in X minutes" time, 0 = none. */
    var oneOffAt: Long
        get() = p.getLong("oneoff", 0L)
        set(v) = p.edit().putLong("oneoff", v).apply()

    var teaTimes: MutableList<TeaTime>
        get() {
            val arr = JSONArray(p.getString("times", "[]"))
            return MutableList(arr.length()) { TeaTime.fromJson(arr.getJSONObject(it)) }
        }
        set(v) {
            val arr = JSONArray()
            v.forEach { arr.put(it.toJson()) }
            p.edit().putString("times", arr.toString()).apply()
        }

    var lastResult: String
        get() = p.getString("last", "") ?: ""
        set(v) = p.edit().putString("last", v).apply()

    /** IP address of the ESP32 coffee maker base, empty = no base (the app keeps the schedule). */
    var baseAddr: String
        get() = p.getString("base", "") ?: ""
        set(v) = p.edit().putString("base", v.trim().removePrefix("http://").trimEnd('/')).apply()

    fun hasBase() = baseAddr.isNotEmpty()

    /** Only brew on a daily time if the pot was confirmed filled. */
    var fillCheck: Boolean
        get() = p.getBoolean("fill", true)
        set(v) = p.edit().putBoolean("fill", v).apply()

    /** Bedtime reminder, minutes after midnight (default 21:30). */
    var remindAt: Int
        get() = p.getInt("remind", 21 * 60 + 30)
        set(v) = p.edit().putInt("remind", v).apply()

    /** Minutes from switch-on to "coffee's ready" when the plug can't measure power. */
    var readyMinutes: Int
        get() = p.getInt("ready", 10)
        set(v) = p.edit().putInt("ready", v.coerceIn(1, 60)).apply()

    /** The daily occurrence (millis) the pot was confirmed filled for, 0 = none. */
    var armedFor: Long
        get() = p.getLong("armed", 0L)
        set(v) = p.edit().putLong("armed", v).apply()

    /** The daily occurrence (millis) to skip, 0 = none. */
    var skipFor: Long
        get() = p.getLong("skip", 0L)
        set(v) = p.edit().putLong("skip", v).apply()

    // Brew being watched for "ready" (app-only mode), 0 = none
    var watchStart: Long
        get() = p.getLong("wstart", 0L)
        set(v) = p.edit().putLong("wstart", v).apply()
    var watchHeat: Int
        get() = p.getInt("wheat", 0)
        set(v) = p.edit().putInt("wheat", v).apply()
    var watchLow: Int
        get() = p.getInt("wlow", 0)
        set(v) = p.edit().putInt("wlow", v).apply()
    /** Last base brew id we sent a "ready" notification for. */
    var notifiedBrew: Long
        get() = p.getLong("nbrew", 0L)
        set(v) = p.edit().putLong("nbrew", v).apply()

    /** Electricity price in pence per kWh. */
    var pricePence: Float
        get() = p.getFloat("price", 25.88f)
        set(v) = p.edit().putFloat("price", v.coerceIn(1f, 200f)).apply()

    /** Plug's "today" energy (Wh) when the current brew started, -1 = not recorded yet. */
    var brewStartWh: Float
        get() = p.getFloat("bwh", -1f)
        set(v) = p.edit().putFloat("bwh", v).apply()

    /** Cost of the last finished brew in pence, -1 = none. */
    var lastBrewPence: Float
        get() = p.getFloat("lastp", -1f)
        set(v) = p.edit().putFloat("lastp", v).apply()

    /** Last known plug state, for the widget. */
    var lastOn: Boolean
        get() = p.getBoolean("lon", false)
        set(v) = p.edit().putBoolean("lon", v).apply()
    var lastDetail: String
        get() = p.getString("ldet", "") ?: ""
        set(v) = p.edit().putString("ldet", v).apply()

    fun isSetUp() = ip.isNotEmpty() && email.isNotEmpty() && password.isNotEmpty()

    fun tapo() = Tapo(ip, email, password)
}
