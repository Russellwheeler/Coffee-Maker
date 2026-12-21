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

/** Home-screen widget: icon, next coffee, Brew and Off buttons. */
class CoffeeWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { mgr.updateAppWidget(it, views(ctx)) }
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
            v.setTextViewText(
                R.id.widget_status,
                when {
                    next != null -> "Next: ${Scheduler.fmt(next)}"
                    s.hasBase() -> "Schedule on the base"
                    else -> "Tap Brew for coffee"
                }
            )
            return v
        }

        fun refreshAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, CoffeeWidget::class.java))
            if (ids.isNotEmpty()) mgr.updateAppWidget(ids, views(ctx))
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
            CoffeeWidget.refreshAll(applicationContext)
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
