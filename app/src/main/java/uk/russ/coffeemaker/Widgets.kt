package uk.russ.coffeemaker

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews

/** Home-screen widget: icon, pot state, Brew and Off buttons. Turns copper while brewing. */
class CoffeeWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { mgr.updateAppWidget(it, views(ctx)) }
        val result = goAsync()
        Thread {
            try { updateFromPlug(ctx.applicationContext) } finally { result.finish() }
        }.start()
    }

    companion object {
        fun views(ctx: Context): RemoteViews {
            val v = RemoteViews(ctx.packageName, R.layout.widget)
            v.setOnClickPendingIntent(R.id.widget_brew, ActionReceiver.pending(ctx, ActionReceiver.ACTION_BREW, 20))
            v.setOnClickPendingIntent(R.id.widget_off, ActionReceiver.pending(ctx, ActionReceiver.ACTION_OFF, 21))
            val open = PendingIntent.getActivity(ctx, 22, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            v.setOnClickPendingIntent(R.id.widget_icon, open)
            val s = Store(ctx)
            val next = Scheduler.nextAt(ctx)
            val status = if (s.lastOn) {
                "☕ Brewing" + if (s.lastDetail.isNotEmpty()) " · ${s.lastDetail}" else ""
            } else {
                "Off" + when {
                    next != null -> " · next ${Scheduler.fmt(next)}"
                    s.hasBase() -> " · schedule on base"
                    else -> ""
                }
            }
            v.setTextViewText(R.id.widget_status, status)
            v.setTextColor(R.id.widget_status, if (s.lastOn) 0xFFFFF1DC.toInt() else 0xFFE8A866.toInt())
            v.setInt(R.id.widget_root, "setBackgroundResource", if (s.lastOn) R.drawable.widget_bg_on else R.drawable.widget_bg)
            return v
        }

        fun refreshAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, CoffeeWidget::class.java))
            if (ids.isNotEmpty()) mgr.updateAppWidget(ids, views(ctx))
        }

        /** Saves what the app already knows about the plug and redraws the widget. */
        fun remember(ctx: Context, on: Boolean, detail: String) {
            val s = Store(ctx)
            s.lastOn = on; s.lastDetail = detail
            refreshAll(ctx)
            if (on) scheduleTick(ctx)
        }

        /** Network: asks the plug, then redraws. Call from a background thread. */
        fun updateFromPlug(ctx: Context) {
            val s = Store(ctx)
            if (!s.isSetUp()) { refreshAll(ctx); return }
            try {
                val t = s.tapo()
                val info = t.deviceInfo()
                val on = info.optBoolean("device_on")
                val parts = mutableListOf<String>()
                if (on) {
                    try { t.powerWatts()?.let { parts.add("${it.toInt()} W") } } catch (_: Exception) { }
                    val remain = info.optInt("auto_off_remain_time", 0)
                    if (info.optString("auto_off_status") == "on" && remain > 0) parts.add("off in ${(remain + 59) / 60} min")
                }
                remember(ctx, on, parts.joinToString(" · "))
            } catch (e: Exception) {
                refreshAll(ctx)
            }
        }

        /** While brewing, refresh about once a minute (only while the phone is awake). */
        fun scheduleTick(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            if (mgr.getAppWidgetIds(ComponentName(ctx, CoffeeWidget::class.java)).isEmpty()) return
            val am = ctx.getSystemService(android.app.AlarmManager::class.java)
            am.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 60_000,
                ActionReceiver.pending(ctx, ActionReceiver.ACTION_WIDGET_TICK, 23))
        }
    }
}

/** Quick-settings tile: shows whether the pot is on; tap to brew or switch off. */
class CoffeeTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        show(null, "…")
        Thread { show(isOn(), null) }.start()
    }

    override fun onClick() {
        super.onClick()
        val wasOn = qsTile?.state == Tile.STATE_ACTIVE
        show(!wasOn, if (wasOn) "Switching off…" else "Brewing…")
        Thread {
            try {
                if (wasOn) Kettle.off(applicationContext) else Kettle.boil(applicationContext)
                show(!wasOn, null)
            } catch (e: Exception) {
                show(isOn(), "Can't reach")
            }
            CoffeeWidget.updateFromPlug(applicationContext)
        }.start()
    }

    private fun isOn(): Boolean? = try {
        Store(applicationContext).tapo().deviceInfo().optBoolean("device_on")
    } catch (e: Exception) { null }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private fun show(on: Boolean?, sub: String?) {
        main.post { showNow(on, sub) }
    }

    private fun showNow(on: Boolean?, sub: String?) {
        val t = qsTile ?: return
        t.label = "Coffee"
        t.icon = Icon.createWithResource(this, R.drawable.ic_tile)
        t.state = when (on) { true -> Tile.STATE_ACTIVE; false -> Tile.STATE_INACTIVE; null -> Tile.STATE_INACTIVE }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            t.subtitle = sub ?: when (on) { true -> "Brewing"; false -> "Off"; null -> "Can't reach" }
        }
        t.updateTile()
    }
}
