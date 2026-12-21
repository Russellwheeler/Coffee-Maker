package uk.russ.coffeemaker

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var store: Store
    private lateinit var statusText: TextView
    private lateinit var detailText: TextView
    private lateinit var nextText: TextView
    private lateinit var oneOffRow: LinearLayout
    private lateinit var timesBox: LinearLayout
    private lateinit var runButton: Button
    private lateinit var warnBox: LinearLayout
    private lateinit var lastText: TextView
    private lateinit var headerIcon: ImageView
    private lateinit var statusCard: LinearLayout
    private lateinit var subtitle: TextView
    private var pulse: ObjectAnimator? = null
    private lateinit var dailyTitle: TextView
    private lateinit var addButton: Button
    private lateinit var morningRow: LinearLayout
    private val autoRefresh = Runnable { refreshPower() }
    private lateinit var costText: TextView
    private lateinit var switchPanel: LinearLayout
    private val baseTick = object : Runnable {
        override fun run() {
            if (isFinishing || !store.hasBase()) return
            Thread {
                val st = try { Base(store.baseAddr).status() } catch (e: Exception) { null }
                ui.post { updateSwitches(st, reachable = st != null) }
            }.start()
            ui.postDelayed(this, 4000)
        }
    }
    private var rateTxt = ""
    private var brewTxt = ""
    private var todayTxt = ""
    private var fastTicks = 0
    @Volatile private var polling = false
    private val ui = Handler(Looper.getMainLooper())

    private val bg = Color.parseColor("#2B1D14")
    private val card = Color.parseColor("#3E2C20")
    private val cream = Color.parseColor("#F3E9DC")
    private val muted = Color.parseColor("#BFA88F")
    private val teak = Color.parseColor("#A0522D")
    private val green = Color.parseColor("#3D8B5A")
    private val red = Color.parseColor("#A8433A")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        window.statusBarColor = Color.parseColor("#4A2E1D")
        setContentView(buildUi())
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (!store.isSetUp()) showSettings()
    }

    override fun onPause() {
        ui.removeCallbacks(autoRefresh)
        ui.removeCallbacks(baseTick)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        Scheduler.reschedule(this)
        renderSchedule()
        refreshStatus()
        ui.removeCallbacks(baseTick)
        if (store.hasBase()) ui.post(baseTick) else updateSwitches(null, reachable = false)
    }

    // ---------------- UI ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#4A2E1D"), Color.parseColor("#2B1D14"), Color.parseColor("#1A100A"))
            )
            setPadding(dp(14), dp(6), dp(14), dp(10))
        }

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        headerIcon = ImageView(this).apply {
            setImageResource(R.drawable.coffee_icon)
            elevation = dp(6).toFloat()
        }
        header.addView(headerIcon, LinearLayout.LayoutParams(dp(54), dp(54)).apply { rightMargin = dp(10) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(text("Coffee Maker", 23f, cream, bold = true).apply {
            setShadowLayer(8f, 0f, 2f, Color.parseColor("#80000000"))
        })
        subtitle = text("Russell Hobbs · since the '70s", 12f, Color.parseColor("#E8A866")).apply {
            typeface = Typeface.create("serif", Typeface.ITALIC)
            maxLines = 1
        }
        titles.addView(subtitle)
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(smallButton("⚙") { showSettings() }.apply { textSize = 22f })
        root.addView(header)

        // Status card – tap the status to refresh
        val status = cardBox()
        statusCard = status
        val st = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        statusText = text("Pot: …", 20f, cream, bold = true)
        st.addView(statusText, weight())
        st.addView(smallButton("↻") { refreshStatus(); renderSchedule() })
        status.addView(st)
        detailText = text("", 13f, muted)
        status.addView(detailText)
        costText = text("", 14f, Color.parseColor("#F6D9A8"), bold = true)
        status.addView(costText)
        val row = LinearLayout(this).apply { setPadding(0, dp(8), 0, 0) }
        row.addView(bigButton("Brew now", green) { act("Brewing") { Kettle.boil(this) } }, weight())
        row.addView(space(dp(10)))
        row.addView(bigButton("Off", red) { act("Off") { Kettle.off(this) } }, weight())
        status.addView(row)
        root.addView(status)

        warnBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(warnBox)

        // Coffee in …
        val soon = cardBox()
        soon.addView(text("Coffee in…", 16f, cream, bold = true))
        val soonRow = LinearLayout(this).apply { setPadding(0, dp(6), 0, 0) }
        listOf(10 to "10m", 20 to "20m", 30 to "30m", 60 to "1h").forEach { (m, label) ->
            soonRow.addView(chip(label) { setOneOff(m) }, weight())
            soonRow.addView(space(dp(6)))
        }
        soonRow.addView(chip("At…") { pickOneOffTime() }, weight())
        soon.addView(soonRow)
        oneOffRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        soon.addView(oneOffRow)
        root.addView(soon)

        // Daily coffee times
        val daily = cardBox()
        val dh = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        dailyTitle = text("Daily coffee", 16f, cream, bold = true)
        dh.addView(dailyTitle, weight())
        addButton = smallButton("+ Add") { addTeaTime() }
        dh.addView(addButton)
        daily.addView(dh)
        nextText = text("", 13f, muted)
        daily.addView(nextText)
        timesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        daily.addView(timesBox)
        morningRow = LinearLayout(this).apply { setPadding(0, dp(6), 0, 0) }
        daily.addView(morningRow)
        root.addView(daily)

        // Run time – one line
        val run = cardBox()
        val rr = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        rr.addView(text("Power stays on for", 16f, cream, bold = true), weight())
        runButton = chip("") { editRunMinutes() }
        rr.addView(runButton)
        run.addView(rr)
        root.addView(run)

        // The original switch plate, read live from the base
        switchPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#3A3A40"), Color.parseColor("#1E1E22"))
            ).apply { cornerRadius = dp(14).toFloat(); setStroke(dp(3), Color.parseColor("#8A3A1A")) }
            setPadding(dp(12), dp(6), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        root.addView(switchPanel)
        updateSwitches(null, reachable = false)

        lastText = text("", 12f, muted).apply { setPadding(dp(4), dp(6), dp(4), 0) }
        root.addView(lastText)

        return ScrollView(this).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            addView(root)
        }
    }

    private fun renderSchedule() {
        runButton.text = " ${store.runMinutes} min ✎ "

        // one-off
        oneOffRow.removeAllViews()
        val one = store.oneOffAt
        if (one > System.currentTimeMillis()) {
            oneOffRow.addView(text("Set for ${Scheduler.fmt(one)}", 15f, cream, bold = true), weight())
            oneOffRow.addView(smallButton("Cancel") {
                store.oneOffAt = 0
                Scheduler.reschedule(this)
                renderSchedule()
            })
        }

        renderWarnings()
        CoffeeWidget.refreshAll(this)
        if (store.hasBase()) { renderBase(); return }
        dailyTitle.text = "Daily coffee"
        addButton.visibility = View.VISIBLE

        // daily list – one compact line each
        timesBox.removeAllViews()
        val times = store.teaTimes
        times.forEachIndexed { i, t ->
            val r = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, 0)
            }
            r.addView(text(t.label(), 20f, if (t.enabled) cream else muted, bold = true).apply {
                setOnClickListener { editTime(i) }
                setPadding(0, 0, dp(10), 0)
            })
            r.addView(text(t.daysLabel() + " ✎", 13f, muted).apply { setOnClickListener { editDays(i) } }, weight())
            r.addView(Switch(this).apply {
                isChecked = t.enabled
                setOnCheckedChangeListener { _, on -> updateTime(i) { it.enabled = on } }
            })
            r.addView(smallButton("✕") {
                AlertDialog.Builder(this).setMessage("Delete ${t.label()}?")
                    .setPositiveButton("Delete") { _, _ ->
                        store.teaTimes = store.teaTimes.also { it.removeAt(i) }
                        Scheduler.reschedule(this); renderSchedule()
                    }.setNegativeButton("Keep", null).show()
            })
            timesBox.addView(r)
        }

        val next = Scheduler.nextAt(this)
        val nextDaily = Scheduler.nextDaily(this)
        val skipped = nextDaily != null && Scheduler.same(store.skipFor, nextDaily)
        nextText.text = when {
            next != null -> "Next: ${Scheduler.fmt(next)}" + if (skipped && next == nextDaily) " (skipped)" else ""
            times.isEmpty() -> "None yet – tap + Add"
            else -> "Nothing scheduled"
        }

        // Skip / filled for the next daily coffee
        morningRow.removeAllViews()
        if (nextDaily != null) {
            val armed = Scheduler.same(store.armedFor, nextDaily)
            morningRow.addView(toggleChip(if (skipped) "Skipping ✓" else "Skip next", skipped) {
                store.skipFor = if (skipped) 0 else nextDaily
                Scheduler.reschedule(this); renderSchedule()
            }, weight())
            if (store.fillCheck) {
                morningRow.addView(space(dp(8)))
                morningRow.addView(toggleChip(if (armed) "Filled ✓" else "Mark filled", armed) {
                    store.armedFor = if (armed) 0 else nextDaily
                    renderSchedule()
                }, weight())
            }
        }

        lastText.text = if (store.lastResult.isNotEmpty()) "Last scheduled run: ${store.lastResult}" else ""
    }

    private fun renderWarnings() {
        warnBox.removeAllViews()
        if (!Scheduler.canExact(this)) {
            val w = cardBox()
            w.addView(text("Allow 'Alarms & reminders' so coffee is made on the dot.", 14f, cream))
            w.addView(smallButton("Open setting") {
                if (Build.VERSION.SDK_INT >= 31) {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                }
            })
            warnBox.addView(w)
        }
    }

    // ---------------- base (ESP32) mode ----------------

    private fun renderBase() {
        dailyTitle.text = "Daily coffee · base"
        addButton.visibility = View.GONE
        if (timesBox.childCount == 0) nextText.text = "Asking the base…"
        Thread {
            val st = try { Base(store.baseAddr).status() } catch (e: Exception) { null }
            ui.post { if (st == null) baseUnreachable() else showBase(st) }
        }.start()
    }

    /** Draws the two rockers: POT and LAMP, each MANUAL / OFF / AUTO, with the live position lit. */
    private fun updateSwitches(st: org.json.JSONObject?, reachable: Boolean) {
        switchPanel.removeAllViews()
        switchPanel.alpha = if (reachable) 1f else 0.6f
        val lampOn = reachable && st?.optBoolean("lamp_on") == true
        val note = when {
            !store.hasBase() -> " · no base"
            !reachable -> " · offline"
            else -> ""
        }
        val row = LinearLayout(this)
        row.addView(rocker("POT$note", if (reachable) st?.optString("pot_switch") else null), weight())
        row.addView(space(dp(10)))
        row.addView(rocker(if (lampOn) "LAMP 💡" else "LAMP", if (reachable) st?.optString("lamp_switch") else null), weight())
        switchPanel.addView(row)
    }

    private fun rocker(name: String, state: String?): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(name, 12f, Color.parseColor("#EDE6D8"), bold = true).apply {
            gravity = Gravity.CENTER_HORIZONTAL; maxLines = 1
        }, LinearLayout.LayoutParams(-1, -2))
        val plate = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Color.parseColor("#101012"), 8)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        for ((pos, label) in listOf("MANUAL" to "MAN", "OFF" to "OFF", "AUTO" to "AUTO")) {
            val lit = state == pos
            val colour = when (pos) { "MANUAL" -> Color.parseColor("#E8A866"); "AUTO" -> Color.parseColor("#3D8B5A"); else -> Color.parseColor("#9C9486") }
            plate.addView(TextView(this).apply {
                text = label
                textSize = 11f
                maxLines = 1
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (lit) Color.WHITE else Color.parseColor("#6E6E76"))
                background = if (lit) rounded(colour, 6) else null
                setPadding(0, dp(5), 0, dp(5))
            }, weight())
        }
        col.addView(plate, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        return col
    }

    private fun baseUnreachable() {
        updateSwitches(null, reachable = false)
        timesBox.removeAllViews(); morningRow.removeAllViews()
        nextText.text = "Can't reach the base at ${store.baseAddr}"
    }

    private fun showBase(st: org.json.JSONObject) {
        updateSwitches(st, reachable = true)
        timesBox.removeAllViews(); morningRow.removeAllViews()
        val alarm = st.optString("alarm", "07:00")
        val days = Base.days(st)
        val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        r.addView(text(alarm, 28f, cream, bold = true).apply {
            setPadding(0, 0, dp(12), 0)
            setOnClickListener { editBaseAlarm(alarm, days) }
        })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(TeaTime(0, 0, daysMask(days)).daysLabel() + " ✎", 13f, muted).apply {
            setOnClickListener { editBaseDays(alarm, days) }
        })
        col.addView(text("Pot switch ${st.optString("pot_switch")} · Lamp ${st.optString("lamp_switch")}", 13f,
            if (st.optString("pot_switch") == "AUTO") Color.parseColor("#8FE3A8") else Color.parseColor("#E8A866")))
        r.addView(col, weight())
        timesBox.addView(r)

        val skip = st.optBoolean("skip_next")
        nextText.text = "Next: " + st.optString("next")
        morningRow.addView(toggleChip(if (skip) "Skipping ✓" else "Skip next", skip) {
            baseSet(org.json.JSONObject().put("skip_next", !skip))
        }, weight())
        if (st.optBoolean("require_fill")) {
            val armed = st.optBoolean("armed")
            morningRow.addView(space(dp(8)))
            morningRow.addView(toggleChip(if (armed) "Filled ✓" else "Mark filled", armed) {
                baseSet(org.json.JSONObject().put("armed", !armed))
            }, weight())
        }

        val b = st.optJSONObject("brew")
        val phase = b?.optString("phase") ?: "idle"
        val watts = b?.optDouble("watts", Double.NaN) ?: Double.NaN
        lastText.text = when (phase) {
            "brewing" -> "Base: brewing for ${b!!.optLong("started_s_ago") / 60} min" +
                    if (!watts.isNaN()) " · ${watts.toInt()} W" else ""
            "ready" -> "Base: coffee ready ${b!!.optLong("ready_s_ago") / 60} min ago ☕"
            "empty" -> "Base: ⚠ switched off – pot may have been empty"
            else -> st.optJSONArray("log")?.optString(0)?.let { "Base: $it" } ?: ""
        }
        // keep watching for the base's next brew so the phone can say when it's ready
        val inS = st.optLong("next_in_s", -1)
        if (inS in 0L..(24L * 3600)) Scheduler.watchAt(this, System.currentTimeMillis() + (inS + 45) * 1000L)
    }

    private fun daysMask(d: BooleanArray): Int {
        var m = 0
        d.forEachIndexed { i, on -> if (on) m = m or (1 shl i) }
        return m
    }

    private fun baseSet(values: org.json.JSONObject) {
        Thread {
            val st = try { Base(store.baseAddr).set(values) } catch (e: Exception) { null }
            ui.post { if (st == null) toast("Couldn't reach the base") else showBase(st) }
        }.start()
    }

    private fun saveBaseSchedule(alarm: String, days: BooleanArray) {
        Thread {
            val st = try { Base(store.baseAddr).setSchedule(alarm, days) } catch (e: Exception) { null }
            ui.post { if (st == null) toast("Couldn't reach the base") else showBase(st) }
        }.start()
    }

    private fun editBaseAlarm(alarm: String, days: BooleanArray) {
        val (h, m) = alarm.split(":").map { it.toIntOrNull() ?: 0 }.let { Pair(it[0], it.getOrElse(1) { 0 }) }
        TimePickerDialog(this, { _, hh, mm ->
            saveBaseSchedule(String.format(java.util.Locale.UK, "%02d:%02d", hh, mm), days)
        }, h, m, true).show()
    }

    private fun editBaseDays(alarm: String, days: BooleanArray) {
        val checked = days.copyOf()
        val names = arrayOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        AlertDialog.Builder(this).setTitle("Which days?")
            .setMultiChoiceItems(names, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton("OK") { _, _ -> saveBaseSchedule(alarm, checked) }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------------- actions ----------------

    private fun act(label: String, block: () -> Unit) {
        if (!store.isSetUp() && !store.hasBase()) { showSettings(); return }
        statusText.text = "$label…"
        Thread {
            val err = try { block(); null } catch (e: Exception) { e.message }
            ui.post {
                if (err != null) toast(err)
                refreshStatus()
                renderSchedule()
                ui.postDelayed({ if (!isFinishing) refreshStatus() }, 4000)   // re-check once the plug has settled
            }
        }.start()
    }

    private fun pence(p: Double): String = if (p >= 100) "£" + "%.2f".format(p / 100) else "%.1fp".format(p)

    /** Runs on a background thread after a full status read. */
    private fun updateCosts(on: Boolean, watts: Double?, todayWh: Double?) {
        val price = store.pricePence.toDouble()
        rateTxt = if (on && watts != null) pence(watts / 1000.0 * price) + "/hr" else ""
        if (todayWh == null) { brewTxt = ""; todayTxt = ""; ui.post { showCosts() }; return }
        todayTxt = "today " + pence(todayWh / 1000.0 * price)
        if (on) {
            if (store.brewStartWh < 0 || store.brewStartWh > todayWh) store.brewStartWh = todayWh.toFloat()
            val p = (todayWh - store.brewStartWh) / 1000.0 * price
            store.lastBrewPence = p.toFloat()
            brewTxt = "this brew " + pence(p)
        } else {
            store.brewStartWh = -1f
            brewTxt = if (store.lastBrewPence >= 0) "last brew " + pence(store.lastBrewPence.toDouble()) else ""
        }
        ui.post { showCosts() }
    }

    private fun showCosts() {
        costText.text = listOf(rateTxt, brewTxt, todayTxt).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** While the pot is on: just the watts, once a second (full status every 10 s). */
    private fun refreshPower() {
        if (isFinishing) return
        if (++fastTicks >= 10) { refreshStatus(); return }
        if (polling) { ui.postDelayed(autoRefresh, 1000); return }
        polling = true
        Thread {
            val w = try { store.tapo().powerWatts() } catch (e: Exception) { null }
            polling = false
            if (w != null) rateTxt = pence(w / 1000.0 * store.pricePence) + "/hr"
            ui.post {
                showCosts()
                if (w != null) {
                    val parts = detailText.text.toString().split(" · ").toMutableList()
                    val txt = "⚡ ${"%.0f".format(w)} W"
                    if (parts.isNotEmpty() && parts.last().startsWith("⚡")) parts[parts.size - 1] = txt else parts.add(txt)
                    detailText.text = parts.joinToString(" · ")
                }
                ui.removeCallbacks(autoRefresh)
                ui.postDelayed(autoRefresh, 1000)
            }
        }.start()
    }

    private fun refreshStatus() {
        if (!store.isSetUp() && store.hasBase()) {
            statusText.text = "Pot"
            detailText.text = "Controlled through the base – add the Tapo login in ⚙ to see the plug here."
            return
        }
        if (!store.isSetUp()) {
            statusText.text = "Not set up"
            detailText.text = "Tap ⚙ Setup and enter the plug's IP address and your Tapo login."
            return
        }
        detailText.text = "Checking…"
        Thread {
            val result = try {
                val info = store.tapo().deviceInfo()
                val on = info.optBoolean("device_on")
                val remain = info.optInt("auto_off_remain_time", 0)
                val auto = info.optString("auto_off_status") == "on"
                val base = if (on && auto && remain > 0) {
                    "Power off in ${remain / 60} min ${remain % 60} s"
                } else if (on) "On" else "Off"
                val model = info.optString("model", "Tapo")
                var watts: Double? = null
                val power = try {
                    // When the plug is off no power can flow – its meter just lags a few seconds.
                    watts = if (on) store.tapo().powerWatts() else store.tapo().powerWatts()?.let { 0.0 }
                    watts?.let { "⚡ ${"%.0f".format(it)} W" } ?: "no power meter"
                } catch (e: Exception) { "power: ${e.message}" }
                updateCosts(on, watts, try { store.tapo().todayWh() } catch (e: Exception) { null })
                val wParts = mutableListOf<String>()
                if (on) {
                    watts?.let { wParts.add("${it.toInt()} W") }
                    if (auto && remain > 0) wParts.add("off in ${(remain + 59) / 60} min")
                }
                CoffeeWidget.remember(applicationContext, on, wParts.joinToString(" · "))
                Pair(if (on) "Pot: ON" else "Pot: off", "$base · $model · $power")
            } catch (e: Exception) {
                Pair("Pot: ?", e.message ?: "Couldn't reach the plug")
            }
            ui.post {
                statusText.text = result.first
                showOn(result.first.endsWith("ON"))
                ui.removeCallbacks(autoRefresh)
                if (result.first.endsWith("ON") && !isFinishing) { fastTicks = 0; ui.postDelayed(autoRefresh, 1000) }
                if (result.first == "Pot: ?") statusText.text = "Can't reach the plug"
                detailText.text = result.second
            }
        }.start()
    }

    private fun setOneOff(minutes: Int) {
        store.oneOffAt = System.currentTimeMillis() + minutes * 60_000L
        Scheduler.reschedule(this)
        renderSchedule()
        toast("Coffee at ${Scheduler.fmt(store.oneOffAt)}")
    }

    private fun pickOneOffTime() {
        val c = java.util.Calendar.getInstance()
        TimePickerDialog(this, { _, h, m ->
            val t = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, m)
                set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_MONTH, 1)
            }
            store.oneOffAt = t.timeInMillis
            Scheduler.reschedule(this); renderSchedule()
            toast("Coffee at ${Scheduler.fmt(store.oneOffAt)}")
        }, c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE), true).show()
    }

    private fun addTeaTime() {
        TimePickerDialog(this, { _, h, m ->
            store.teaTimes = store.teaTimes.also { it.add(TeaTime(h, m)) }
            Scheduler.reschedule(this); renderSchedule()
        }, 7, 0, true).show()
    }

    private fun editTime(i: Int) {
        val t = store.teaTimes[i]
        TimePickerDialog(this, { _, h, m -> updateTime(i) { it.hour = h; it.minute = m } }, t.hour, t.minute, true).show()
    }

    private fun editDays(i: Int) {
        val t = store.teaTimes[i]
        val checked = BooleanArray(7) { t.days and (1 shl it) != 0 }
        val names = arrayOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        AlertDialog.Builder(this).setTitle("Which days?")
            .setMultiChoiceItems(names, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton("OK") { _, _ ->
                var d = 0
                checked.forEachIndexed { k, on -> if (on) d = d or (1 shl k) }
                updateTime(i) { it.days = d }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun updateTime(i: Int, change: (TeaTime) -> Unit) {
        val list = store.teaTimes
        if (i !in list.indices) return
        change(list[i])
        store.teaTimes = list
        Scheduler.reschedule(this)
        renderSchedule()
    }

    private fun editRunMinutes() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(store.runMinutes.toString())
        }
        AlertDialog.Builder(this).setTitle("Minutes of power each time")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val m = input.text.toString().toIntOrNull()
                if (m != null) {
                    store.runMinutes = m
                    renderSchedule()
                    // Update the plug's auto-off straight away so manual presses are covered too.
                    Thread { try { store.tapo().setAutoOff(true, store.runMinutes) } catch (_: Exception) {} }.start()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun field(hint: String, value: String, type: Int): EditText = EditText(this).apply {
            this.hint = hint; setText(value); inputType = type
        }
        val ip = field("Plug IP address, e.g. 192.168.1.50", store.ip, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val email = field("Tapo account email", store.email, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val pw = field("Tapo account password", store.password, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        box.addView(text("Find the IP in the Tapo app: plug → ⚙ → Device info.", 13f, Color.GRAY))
        box.addView(ip); box.addView(email); box.addView(pw)
        box.addView(text("Coffee maker base (optional) – its IP address, shown in Thonny or your router. With a base, the daily schedule lives in the base.", 13f, Color.GRAY).apply { setPadding(0, dp(10), 0, 0) })
        val base = field("Base IP, e.g. 192.168.7.120", store.baseAddr, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        box.addView(base)
        val fill = android.widget.CheckBox(this).apply {
            text = "Only brew daily coffee if the pot was confirmed filled"; isChecked = store.fillCheck
        }
        box.addView(fill)
        val remind = field("Bedtime reminder, e.g. 21:30",
            String.format(java.util.Locale.UK, "%02d:%02d", store.remindAt / 60, store.remindAt % 60),
            InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME)
        box.addView(text("Bedtime reminder", 13f, Color.GRAY))
        box.addView(remind)
        box.addView(text("Electricity price (pence per kWh)", 13f, Color.GRAY))
        val price = field("e.g. 25.88", store.pricePence.toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        box.addView(price)
        val ready = field("Coffee ready after (min)", store.readyMinutes.toString(), InputType.TYPE_CLASS_NUMBER)
        box.addView(text("Ready after (min) – used if the plug can't measure power", 13f, Color.GRAY))
        box.addView(ready)

        val dlg = AlertDialog.Builder(this).setTitle("Tapo plug")
            .setView(box)
            .setPositiveButton("Save & test", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                store.ip = ip.text.toString()
                store.email = email.text.toString()
                store.password = pw.text.toString()
                store.baseAddr = base.text.toString()
                store.fillCheck = fill.isChecked
                remind.text.toString().split(":").let { p ->
                    val h = p.getOrNull(0)?.trim()?.toIntOrNull(); val m = p.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                    if (h != null && h in 0..23 && m in 0..59) store.remindAt = h * 60 + m
                }
                ready.text.toString().toIntOrNull()?.let { store.readyMinutes = it }
                price.text.toString().trim().removeSuffix("p").toFloatOrNull()?.let { store.pricePence = it }
                Scheduler.reschedule(this)
                renderSchedule()
                toast("Testing…")
                Thread {
                    val err = try {
                        if (store.isSetUp()) {
                            val t = store.tapo()
                            t.deviceInfo()
                            t.setAutoOff(true, store.runMinutes)
                        }
                        if (store.hasBase()) Base(store.baseAddr).status()
                        if (!store.isSetUp() && !store.hasBase()) throw Exception("Enter the plug details or a base address")
                        null
                    } catch (e: Exception) { e.message }
                    ui.post {
                        if (err == null) {
                            toast(if (store.hasBase()) "Connected ✓ (plug and base)" else "Connected to the plug ✓")
                            dlg.dismiss()
                            refreshStatus()
                            renderSchedule()
                        } else {
                            AlertDialog.Builder(this).setTitle("Couldn't connect").setMessage(err)
                                .setPositiveButton("OK", null).show()
                        }
                    }
                }.start()
            }
        }
        dlg.show()
    }

    /** Lights the status panel up and makes the icon gently "breathe" while the pot is on. */
    private fun showOn(on: Boolean) {
        statusText.text = if (on) "Brewing ☕" else "Pot is off"
        statusText.setTextColor(if (on) Color.WHITE else cream)
        detailText.setTextColor(if (on) Color.parseColor("#FFF1DC") else muted)
        statusCard.background = if (on) {
            GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#C8692E"), Color.parseColor("#8A3A1A"))
            ).apply { cornerRadius = dp(14).toFloat(); setStroke(dp(2), Color.parseColor("#F6D9A8")) }
        } else rounded(card, 14)
        if (on && pulse == null) {
            pulse = ObjectAnimator.ofPropertyValuesHolder(
                headerIcon,
                PropertyValuesHolder.ofFloat("scaleX", 1f, 1.08f),
                PropertyValuesHolder.ofFloat("scaleY", 1f, 1.08f),
                PropertyValuesHolder.ofFloat("rotation", -3f, 3f)
            ).apply {
                duration = 900
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        } else if (!on) {
            pulse?.cancel(); pulse = null
            headerIcon.scaleX = 1f; headerIcon.scaleY = 1f; headerIcon.rotation = 0f
        }
    }

    // ---------------- little view helpers ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    private fun space(w: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(w, 1) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }

    private fun cardBox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card, 14)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }

    private fun bigButton(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 19f; setTextColor(Color.WHITE); isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        background = rounded(color, 12)
        minHeight = dp(48); minimumHeight = dp(48)
        setOnClickListener { onClick() }
    }

    private fun chip(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 15f; setTextColor(cream); isAllCaps = false
        maxLines = 1
        background = rounded(teak, 10)
        minHeight = dp(38); minimumHeight = dp(38)
        minWidth = 0; minimumWidth = 0
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { onClick() }
    }

    private fun toggleChip(label: String, on: Boolean, onClick: () -> Unit) = chip(label, onClick).apply {
        background = rounded(if (on) Color.parseColor("#3D8B5A") else teak, 10)
    }

    private fun smallButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 14f; setTextColor(cream); isAllCaps = false
        setBackgroundColor(Color.TRANSPARENT)
        minHeight = dp(40); minimumHeight = dp(40)
        minWidth = 0; minimumWidth = 0
        setPadding(dp(8), 0, dp(8), 0)
        layoutParams = LinearLayout.LayoutParams(-2, -2)
        setOnClickListener { onClick() }
    }
}
