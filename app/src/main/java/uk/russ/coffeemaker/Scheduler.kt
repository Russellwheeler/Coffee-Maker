package uk.russ.coffeemaker

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Switching the pot – through the base if there is one, otherwise straight to the plug. */
object Kettle {
    fun boil(ctx: Context) {
        val s = Store(ctx)
        if (s.hasBase()) {
            try {
                Base(s.baseAddr).brew()
                Scheduler.watchIn(ctx, 30)
                return
            } catch (e: Base.BaseException) {
                if (!s.isSetUp()) throw e      // no plug login to fall back on
            }
        }
        val t = s.tapo()
        t.setAutoOff(true, s.runMinutes)
        t.setOn(true)
        try { t.todayWh()?.let { s.brewStartWh = it.toFloat() } } catch (_: Exception) { }
        s.watchStart = System.currentTimeMillis(); s.watchHeat = 0; s.watchLow = 0
        Scheduler.watchIn(ctx, 30)
    }

    fun off(ctx: Context) {
        val s = Store(ctx)
        s.watchStart = 0
        if (s.hasBase()) {
            try { Base(s.baseAddr).off(); return } catch (e: Base.BaseException) {
                if (!s.isSetUp()) throw e
            }
        }
        // Switch off, then make sure it really is off (retry up to twice).
        val t = s.tapo()
        repeat(3) { attempt ->
            t.setOn(false)
            Thread.sleep(1200)
            val on = try { t.deviceInfo().optBoolean("device_on") } catch (e: Exception) { true }
            if (!on) return
            if (attempt == 2) throw Exception("The plug didn't switch off – try again")
        }
    }

    /** Retries a few times – Wi-Fi can take a moment to wake when the phone is asleep. */
    fun boilWithRetry(ctx: Context): String? {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                boil(ctx)
                return null
            } catch (e: Exception) {
                last = e
                if (attempt < 2) Thread.sleep(2000L)
            }
        }
        return last?.message ?: "Unknown error"
    }
}

object Scheduler {
    const val ACTION_BREW = "uk.russ.coffeemaker.BREW"
    const val ACTION_REMIND = "uk.russ.coffeemaker.REMIND"
    const val ACTION_WATCH = "uk.russ.coffeemaker.WATCH"

    private const val HEAT_W = 200.0
    private const val COOL_W = 80.0
    private const val EMPTY_S = 90
    private const val WATCH_S = 30
    private const val MAX_WATCH_MS = 40 * 60_000L

    private fun pi(ctx: Context, action: String, code: Int, extras: Intent.() -> Unit = {}): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, code, Intent(ctx, AlarmReceiver::class.java).setAction(action).apply(extras),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun setAlarm(ctx: Context, at: Long, p: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (!canExact(ctx)) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
            return
        }
        val show = PendingIntent.getActivity(ctx, 2, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), p)
    }

    // ---------- what's next ----------

    /** Next daily coffee time kept by the app (none when the base keeps the schedule). */
    fun nextDaily(ctx: Context, now: Long = System.currentTimeMillis()): Long? {
        val s = Store(ctx)
        if (s.hasBase()) return null
        return s.teaTimes.mapNotNull { it.nextAfter(now) }.minOrNull()
    }

    /** Soonest app-side brew: Pair(time, isDaily). */
    fun nextBrew(ctx: Context, now: Long = System.currentTimeMillis()): Pair<Long, Boolean>? {
        val s = Store(ctx)
        val d = nextDaily(ctx, now)
        val o = if (s.oneOffAt > now) s.oneOffAt else null
        if (d == null && o == null) return null
        if (o == null) return Pair(d!!, true)
        if (d == null || o <= d) return Pair(o, false)
        return Pair(d, true)
    }

    fun nextAt(ctx: Context): Long? = nextBrew(ctx)?.first

    fun same(a: Long, b: Long) = a > 0 && b > 0 && abs(a - b) < 90_000

    // ---------- scheduling ----------

    /** Sets the brew alarm and the bedtime reminder. Call after any change. */
    fun reschedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val brewPi = pi(ctx, ACTION_BREW, 1)
        am.cancel(brewPi)
        nextBrew(ctx)?.let { (at, daily) ->
            setAlarm(ctx, at, pi(ctx, ACTION_BREW, 1) { putExtra("at", at); putExtra("daily", daily) })
        }
        scheduleReminder(ctx)
    }

    private fun scheduleReminder(ctx: Context) {
        val s = Store(ctx)
        val am = ctx.getSystemService(AlarmManager::class.java)
        val p = pi(ctx, ACTION_REMIND, 4)
        am.cancel(p)
        if (!s.fillCheck && !s.hasBase()) return
        val c = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, s.remindAt / 60); set(Calendar.MINUTE, s.remindAt % 60)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_MONTH, 1)
        }
        // inexact is fine for a reminder, and doesn't show an alarm icon
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, p)
    }

    fun watchIn(ctx: Context, seconds: Int) {
        setAlarm(ctx, System.currentTimeMillis() + seconds * 1000L, pi(ctx, ACTION_WATCH, 5))
    }

    /** Start polling for "ready" at [at] (used for the base's morning brew). */
    fun watchAt(ctx: Context, at: Long) {
        setAlarm(ctx, at, pi(ctx, ACTION_WATCH, 5))
    }

    fun canExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    fun fmt(t: Long): String = SimpleDateFormat("EEE HH:mm", Locale.UK).format(Date(t))

    // ---------- what happens when they fire ----------

    fun onBrew(ctx: Context, at: Long, daily: Boolean) {
        val s = Store(ctx)
        val now = System.currentTimeMillis()
        if (s.oneOffAt in 1..(now + 60_000)) s.oneOffAt = 0
        val stamp = fmt(now)
        if (daily && same(s.skipFor, at)) {
            s.skipFor = 0
            s.lastResult = "Skipped $stamp"
            Notify.post(ctx, Notify.ID_INFO, "Coffee skipped", "Enjoy the lie-in")
            return
        }
        if (daily && s.fillCheck && !same(s.armedFor, at)) {
            s.lastResult = "Not brewed $stamp – not confirmed filled"
            Notify.post(ctx, Notify.ID_INFO, "No coffee this time", "The pot wasn't confirmed filled last night")
            return
        }
        val err = if (s.isSetUp() || s.hasBase()) Kettle.boilWithRetry(ctx) else "App not set up"
        if (daily) s.armedFor = 0
        s.lastResult = if (err == null) "Brewing $stamp" else "Failed $stamp: $err"
        Notify.post(
            ctx, Notify.ID_INFO,
            if (err == null) "Brewing ☕" else "Couldn't switch the pot on",
            if (err == null) "I'll tell you when it's ready" else err
        )
    }

    fun onRemind(ctx: Context) {
        val s = Store(ctx)
        if (s.hasBase()) {
            val st = try { Base(s.baseAddr).status() } catch (e: Exception) { null } ?: return
            val inS = st.optLong("next_in_s", -1)
            if (inS < 0 || inS > 24 * 3600) return
            // Watch for the base's morning brew so the phone can say when it's ready.
            setAlarm(ctx, System.currentTimeMillis() + (inS + 45) * 1000L, pi(ctx, ACTION_WATCH, 5))
            if (st.optBoolean("skip_next")) return
            val next = st.optString("next")
            if (st.optString("pot_switch") != "AUTO") {
                Notify.post(ctx, Notify.ID_REMIND, "Pot switch is on ${st.optString("pot_switch")}",
                    "Set it to AUTO if you want coffee at $next", withActions = false)
            } else if (st.optBoolean("require_fill") && !st.optBoolean("armed")) {
                Notify.post(ctx, Notify.ID_REMIND, "Coffee at $next", "Is the pot filled?", withActions = true)
            }
            return
        }
        if (!s.fillCheck) return
        val at = nextDaily(ctx) ?: return
        if (at - System.currentTimeMillis() > 24 * 3600_000L) return
        if (same(s.skipFor, at) || same(s.armedFor, at)) return
        Notify.post(ctx, Notify.ID_REMIND, "Coffee at ${fmt(at)}", "Is the pot filled?", withActions = true)
    }

    /** Polls for "coffee's ready". Returns true if it should keep watching. */
    fun onWatch(ctx: Context): Boolean {
        val s = Store(ctx)
        if (s.hasBase()) {
            val st = try { Base(s.baseAddr).status() } catch (e: Exception) { null } ?: return false
            val b = st.optJSONObject("brew") ?: return false
            val id = b.optLong("id")
            when (b.optString("phase")) {
                "brewing" -> return b.optLong("started_s_ago", 0) < MAX_WATCH_MS / 1000
                "ready" -> if (id != s.notifiedBrew && b.optLong("ready_s_ago", 999) < 600) {
                    s.notifiedBrew = id
                    Notify.post(ctx, Notify.ID_INFO, "Coffee's ready ☕", "Brewed in ${minutes(b)} min")
                }
                "empty" -> if (id != s.notifiedBrew) {
                    s.notifiedBrew = id
                    Notify.post(ctx, Notify.ID_INFO, "⚠ Pot switched off", "It heated very briefly – it may be empty")
                }
                else -> {
                    val log = st.optJSONArray("log")?.optString(0) ?: ""
                    if (log.contains("NOT brewed")) {
                        Notify.post(ctx, Notify.ID_INFO, "No coffee this time", "The pot wasn't confirmed filled")
                    }
                }
            }
            return false
        }

        // App-only: watch the plug ourselves.
        val start = s.watchStart
        if (start == 0L) return false
        val elapsed = System.currentTimeMillis() - start
        if (elapsed > MAX_WATCH_MS) { s.watchStart = 0; return false }
        val watts = try { s.tapo().powerWatts() } catch (e: Exception) { return true }
        fun ready() {
            s.watchStart = 0
            Notify.post(ctx, Notify.ID_INFO, "Coffee's ready ☕", "Brewed in ${elapsed / 60_000} min")
        }
        if (watts == null) {
            if (elapsed >= s.readyMinutes * 60_000L) { ready(); return false }
            return true
        }
        if (watts >= HEAT_W) {
            s.watchHeat = s.watchHeat + WATCH_S; s.watchLow = 0
        } else if (watts < COOL_W && s.watchHeat > 0) {
            s.watchLow = s.watchLow + 1
            if (s.watchLow >= 2) {
                if (s.watchHeat < EMPTY_S) {
                    try { s.tapo().setOn(false) } catch (_: Exception) {}
                    s.watchStart = 0
                    Notify.post(ctx, Notify.ID_INFO, "⚠ Pot switched off", "It heated very briefly – it may be empty")
                } else ready()
                return false
            }
        } else if (s.watchHeat == 0 && elapsed > 3 * 60_000L && elapsed >= s.readyMinutes * 60_000L) {
            ready(); return false
        }
        return true
    }

    private fun minutes(b: org.json.JSONObject): Long {
        val st = b.optLong("started_s_ago", 0); val rd = b.optLong("ready_s_ago", 0)
        return (st - rd) / 60
    }
}

/** All alarms land here. Work happens off the main thread. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val result = goAsync()
        Thread {
            try {
                when (intent.action) {
                    Scheduler.ACTION_REMIND -> Scheduler.onRemind(ctx)
                    Scheduler.ACTION_WATCH -> if (Scheduler.onWatch(ctx)) Scheduler.watchIn(ctx, 30)
                    else -> Scheduler.onBrew(ctx, intent.getLongExtra("at", 0), intent.getBooleanExtra("daily", false))
                }
            } catch (e: Exception) {
                Store(ctx).lastResult = "Error: ${e.message}"
            } finally {
                if (intent.action != Scheduler.ACTION_WATCH) Scheduler.reschedule(ctx)
                try { CoffeeWidget.updateFromPlug(ctx) } catch (_: Exception) { }
                result.finish()
            }
        }.start()
    }
}

/** Buttons on notifications, the home-screen widget and the quick-settings tile. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val result = goAsync()
        Thread {
            val s = Store(ctx)
            try {
                when (intent.action) {
                    ACTION_ARM -> {
                        if (s.hasBase()) Base(s.baseAddr).set(org.json.JSONObject().put("armed", true))
                        else Scheduler.nextDaily(ctx)?.let { s.armedFor = it }
                        Notify.cancel(ctx, Notify.ID_REMIND)
                        Notify.post(ctx, Notify.ID_INFO, "Thanks – coffee's on for the morning", "")
                    }
                    ACTION_SKIP -> {
                        if (s.hasBase()) Base(s.baseAddr).set(org.json.JSONObject().put("skip_next", true))
                        else Scheduler.nextDaily(ctx)?.let { s.skipFor = it }
                        Notify.cancel(ctx, Notify.ID_REMIND)
                        Notify.post(ctx, Notify.ID_INFO, "Skipping the next coffee", "Enjoy the lie-in")
                    }
                    ACTION_BREW -> Kettle.boil(ctx)
                    ACTION_OFF -> Kettle.off(ctx)
                    ACTION_WIDGET_TICK -> { }
                }
            } catch (e: Exception) {
                Notify.post(ctx, Notify.ID_INFO, "Coffee Maker", e.message ?: "Something went wrong")
            } finally {
                if (intent.action != ACTION_WIDGET_TICK) Scheduler.reschedule(ctx)
                if (intent.action == ACTION_BREW) Thread.sleep(1500)   // let the plug settle
                CoffeeWidget.updateFromPlug(ctx)
                result.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION_ARM = "uk.russ.coffeemaker.ARM"
        const val ACTION_SKIP = "uk.russ.coffeemaker.SKIP"
        const val ACTION_BREW = "uk.russ.coffeemaker.BREW_NOW"
        const val ACTION_OFF = "uk.russ.coffeemaker.OFF_NOW"
        const val ACTION_WIDGET_TICK = "uk.russ.coffeemaker.WIDGET_TICK"

        fun pending(ctx: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getBroadcast(
                ctx, code, Intent(ctx, ActionReceiver::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Scheduler.reschedule(context.applicationContext)
    }
}

object Notify {
    private const val CHANNEL = "coffee"
    const val ID_INFO = 1
    const val ID_REMIND = 2

    fun post(ctx: Context, id: Int, title: String, text: String, withActions: Boolean = false) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Coffee maker", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(ctx, 3, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentIntent(open)
            .setAutoCancel(true)
        if (text.isNotEmpty()) b.setContentText(text)
        if (withActions) {
            b.addAction(Notification.Action.Builder(null, "Yes, it's filled",
                ActionReceiver.pending(ctx, ActionReceiver.ACTION_ARM, 10)).build())
            b.addAction(Notification.Action.Builder(null, "Skip it",
                ActionReceiver.pending(ctx, ActionReceiver.ACTION_SKIP, 11)).build())
        }
        try { nm.notify(id, b.build()) } catch (_: SecurityException) { }
    }

    fun cancel(ctx: Context, id: Int) = ctx.getSystemService(NotificationManager::class.java).cancel(id)
}
