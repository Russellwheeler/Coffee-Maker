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

    override fun onResume() {
        super.onResume()
        Scheduler.reschedule(this)
        renderSchedule()
        refreshStatus()
    }

    // ---------------- UI ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#4A2E1D"), Color.parseColor("#2B1D14"), Color.parseColor("#1A100A"))
            )
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        headerIcon = ImageView(this).apply {
            setImageResource(R.drawable.coffee_icon)
            elevation = dp(6).toFloat()
        }
        header.addView(headerIcon, LinearLayout.LayoutParams(dp(72), dp(72)).apply { rightMargin = dp(12) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(text("Coffee Maker", 26f, cream, bold = true).apply {
            setShadowLayer(8f, 0f, 2f, Color.parseColor("#80000000"))
        })
        subtitle = text("Russell Hobbs · since the '70s", 13f, Color.parseColor("#E8A866")).apply {
            typeface = Typeface.create("serif", Typeface.ITALIC)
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
        st.addView(smallButton("↻") { refreshStatus() })
        status.addView(st)
        detailText = text("", 13f, muted)
        status.addView(detailText)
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
        dh.addView(text("Daily coffee", 16f, cream, bold = true), weight())
        dh.addView(smallButton("+ Add") { addTeaTime() })
        daily.addView(dh)
        nextText = text("", 13f, muted)
        daily.addView(nextText)
        timesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        daily.addView(timesBox)
        root.addView(daily)

        // Run time – one line
        val run = cardBox()
        val rr = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        rr.addView(text("Power stays on for", 16f, cream, bold = true), weight())
        runButton = chip("") { editRunMinutes() }
        rr.addView(runButton)
        run.addView(rr)
        root.addView(run)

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
        nextText.text = when {
            next != null -> "Next: ${Scheduler.fmt(next)}"
            times.isEmpty() -> "None yet – tap + Add"
            else -> "Nothing scheduled"
        }

        // warnings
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

        lastText.text = if (store.lastResult.isNotEmpty()) "Last scheduled run: ${store.lastResult}" else ""
    }

    // ---------------- actions ----------------

    private fun act(label: String, block: () -> Unit) {
        if (!store.isSetUp()) { showSettings(); return }
        statusText.text = "$label…"
        Thread {
            val err = try { block(); null } catch (e: Exception) { e.message }
            ui.post {
                if (err != null) toast(err)
                refreshStatus()
            }
        }.start()
    }

    private fun refreshStatus() {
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
                val detail = if (on && auto && remain > 0) {
                    "Power off in ${remain / 60} min ${remain % 60} s"
                } else if (on) "On" else "Off"
                Pair(if (on) "Pot: ON" else "Pot: off", detail)
            } catch (e: Exception) {
                Pair("Pot: ?", e.message ?: "Couldn't reach the plug")
            }
            ui.post {
                statusText.text = result.first
                showOn(result.first.endsWith("ON"))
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
                toast("Testing…")
                Thread {
                    val err = try {
                        val t = store.tapo()
                        t.deviceInfo()
                        t.setAutoOff(true, store.runMinutes)
                        null
                    } catch (e: Exception) { e.message }
                    ui.post {
                        if (err == null) {
                            toast("Connected to the plug ✓")
                            dlg.dismiss()
                            refreshStatus()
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
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
    }

    private fun bigButton(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 19f; setTextColor(Color.WHITE); isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        background = rounded(color, 12)
        minHeight = dp(54); minimumHeight = dp(54)
        setOnClickListener { onClick() }
    }

    private fun chip(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 15f; setTextColor(cream); isAllCaps = false
        maxLines = 1
        background = rounded(teak, 10)
        minHeight = dp(42); minimumHeight = dp(42)
        minWidth = 0; minimumWidth = 0
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { onClick() }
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
