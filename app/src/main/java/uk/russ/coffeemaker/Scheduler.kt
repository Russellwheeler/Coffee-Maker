package uk.russ.coffeemaker

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.app.Notification
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Kettle {
    /** Switch the kettle on, making sure the plug will cut the power after the run time. */
    fun boil(ctx: Context) {
        val s = Store(ctx)
        val t = s.tapo()
        t.setAutoOff(true, s.runMinutes)
        t.setOn(true)
    }

    fun off(ctx: Context) = Store(ctx).tapo().setOn(false)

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
    private fun pending(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, 1, Intent(ctx, AlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** The soonest upcoming coffee time (daily times and the one-off), or null. */
    fun nextAt(ctx: Context, now: Long = System.currentTimeMillis()): Long? {
        val s = Store(ctx)
        val times = s.teaTimes.mapNotNull { it.nextAfter(now) }.toMutableList()
        if (s.oneOffAt > now) times.add(s.oneOffAt)
        return times.minOrNull()
    }

    /** Sets a single system alarm for the next coffee time. Call after any change. */
    fun reschedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = pending(ctx)
        am.cancel(pi)
        val next = nextAt(ctx) ?: return
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            // Falls back to an inexact alarm; the app shows a warning in this case.
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
            return
        }
        val show = PendingIntent.getActivity(
            ctx, 2, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        am.setAlarmClock(AlarmManager.AlarmClockInfo(next, show), pi)
    }

    fun canExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    fun fmt(t: Long): String = SimpleDateFormat("EEE HH:mm", Locale.UK).format(Date(t))
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val result = goAsync()
        Thread {
            try {
                val s = Store(ctx)
                val now = System.currentTimeMillis()
                // Clear a one-off that is due (allow a little lateness from the system).
                if (s.oneOffAt in 1..(now + 60_000)) s.oneOffAt = 0
                val err = if (s.isSetUp()) Kettle.boilWithRetry(ctx) else "App not set up"
                val stamp = Scheduler.fmt(now)
                s.lastResult = if (err == null) "Coffee pot switched on $stamp" else "Failed $stamp: $err"
                Notify.post(
                    ctx,
                    if (err == null) "Coffee's on ☕" else "Couldn't switch the coffee pot on",
                    if (err == null) "Power off automatically after ${s.runMinutes} min" else err
                )
            } finally {
                Scheduler.reschedule(ctx)
                result.finish()
            }
        }.start()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Scheduler.reschedule(context.applicationContext)
    }
}

object Notify {
    private const val CHANNEL = "coffee"

    fun post(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Coffee maker", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(
            ctx, 3, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(1, n)
        } catch (_: SecurityException) {
            // Notifications not allowed – nothing else to do.
        }
    }
}
