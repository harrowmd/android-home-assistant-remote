package com.manytwo.haremote

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * The remote. Portrait, one screen: device + link at the top, then power/input/keyboard,
 * app buttons, the arrow pad (or swipe pad), back/home, volume / media / channel, and a
 * keyboard panel that opens by itself when a text box on the TV wants typing.
 */

/** How long a big-change button (app, input, power) must be held. */
private const val HOLD_MS = 650L
/** Shorter hold for Back and Options: enough to stop a brush of the thumb, quick to use on purpose. */
private const val SHORT_HOLD_MS = 350L
/** Brightness of buttons while the TV is off. */
private const val DIM = 0.22f
/** How long "Switching to …" stays up: the TV is slow to switch. */
private const val SWITCH_MS = 10_000L
/** How long the link may be down before the "No connection" bubble shows by itself. */
private const val NO_LINK_MS = 8_000L
/** A key that found no link: wait this long for it to come back before saying "No connection". */
private const val KEY_GRACE_MS = 2_500L
/** Time between repeats of a held arrow / volume key (0.5.4: 300 ms, user choice; was 120, then 180). */
private const val REPEAT_MS = 300L
private const val REQ_SETTINGS = 1

class MainActivity : Activity(), Controller.Ui {

    private lateinit var prefs: Prefs
    private lateinit var ctl: Controller
    private val main = Handler(Looper.getMainLooper())

    private lateinit var deviceName: TextView
    private lateinit var usersRow: LinearLayout
    private lateinit var sumMain: TextView
    private lateinit var sumDetail: TextView
    /** The ⓘ in the status strip: flashes "IR" for each key sent by IR. */
    private lateinit var infoIcon: TextView
    private var routeNow = Route.NONE
    private var routeDetail = ""
    private lateinit var infoLayer: FrameLayout
    private lateinit var infoShot: android.widget.ImageView
    private lateinit var infoShotNote: TextView
    private lateinit var infoText: TextView
    private var infoExtra: List<Pair<String, String>> = emptyList()
    private var shot: android.graphics.Bitmap? = null
    private lateinit var powerBtn: TextView
    private lateinit var appsRow: LinearLayout
    private lateinit var padHolder: FrameLayout
    private lateinit var chText: TextView
    private lateinit var screen: FrameLayout
    private lateinit var bubble: TextView
    private val hideBubble = Runnable { bubble.animate().alpha(0f).setDuration(200).withEndAction { bubble.visibility = View.GONE } }
    private lateinit var kbPanel: LinearLayout
    private lateinit var kbEdit: EditText
    private lateinit var kbLabel: TextView
    private lateinit var volText: TextView
    private var settingText = false        // true while we copy the TV's text in (don't echo it back)
    private var sentText = ""              // what the TV's text box holds, as far as we know

    private val dp get() = resources.displayMetrics.density
    private fun Int.dp() = (this * dp).toInt()

    // Colours
    private val cBg = Color.parseColor("#101214")
    private val cKey = Color.parseColor("#2C3136")
    private val cKeyText = Color.parseColor("#E8EAED")
    private val cDim = Color.parseColor("#8A9096")
    private val cAccent = Color.parseColor("#FFB300")
    private val cPower = Color.parseColor("#C62828")

    private var netCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.init(this)
        AtvTls.init(this); AdbShell.init(this)
        DebugLog.add("APP", DebugLog.deviceLine(this))
        prefs = Prefs(this)
        ctl = Controller(prefs, this)
        window.statusBarColor = cBg
        window.navigationBarColor = cBg
        setContentView(withBubble(build()).also { keepClearOfBars(it) })
        IrBlaster.onSent = { main.post { irSent() } }
    }

    override fun onDestroy() {
        if (IrBlaster.onSent != null) IrBlaster.onSent = null
        super.onDestroy()
    }

    private val irFlashEnd = Runnable { infoIcon.text = "ⓘ"; infoIcon.textSize = 22f; infoIcon.setTextColor(cDim); infoIcon.background = null }

    /** Each key sent by IR: the ⓘ shows a bright "IR" for a moment, and a firm buzz (if vibrate is on). */
    private fun irSent() {
        if (!::infoIcon.isInitialized) return
        main.removeCallbacks(irFlashEnd)
        infoIcon.text = "IR"; infoIcon.textSize = 15f; infoIcon.setTextColor(cBg)
        infoIcon.background = round(cAccent, 10.dp().toFloat())
        main.postDelayed(irFlashEnd, 350)
        if (prefs.vibrate && prefs.irBuzzMs > 0) firmBuzz(prefs.irBuzzMs)
    }

    /**
     * A clear buzz of [ms] (Settings → Options). The normal key "tap" is too faint to feel on some
     * phones: on the Pilot 6 only about 0.4 s or more can be felt.
     */
    private fun firmBuzz(ms: Int) = try {
        val vib = getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
        vib?.vibrate(android.os.VibrationEffect.createOneShot(ms.toLong(), 255))
    } catch (_: Exception) {}

    private var shown = false
    private val updateCheck = Runnable { if (shown && !isFinishing) Updater.autoCheck(this, prefs) }

    override fun onResume() {
        super.onResume()
        shown = true; noLinkWarned = false
        PcLink.listener = object : PcLink.Listener {
            override fun onPcState(state: PcLink.State, host: String, why: String) {
                when (state) {
                    PcLink.State.ON -> toast("Keyboard & touchpad connected to $host", 2500)
                    PcLink.State.PAIR -> onMessage("$host doesn't know this phone yet. On the computer run:\n" +
                        "sudo haremote-pi --pair\nthen within 2 minutes hold Input, hold its input and tap Connect.")
                    else -> {}
                }
                ctl.refresh()
            }
        }
        val d = prefs.current()
        deviceName.text = d?.name ?: "No device"
        // The name is only needed to switch between several devices: with one, it is just "TV".
        deviceName.visibility = if (prefs.devices.size > 1) View.VISIBLE else View.GONE
        buildApps()
        buildPad()
        ctl.start(d)
        val cm = getSystemService(ConnectivityManager::class.java)
        netCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { main.post { ctl.networkBack() } }
        }.also { cm.registerDefaultNetworkCallback(it) }
        if (prefs.devices.isEmpty()) main.postDelayed({ if (!isFinishing) openSettings() }, 600)
        else Updater.dueIn(prefs).takeIf { it >= 0 }?.let { ms ->
            // Due now: ask a few seconds after opening. Due later: ask then, if the remote is still open.
            main.postDelayed(updateCheck, ms.coerceAtLeast(3000))
        }
    }

    override fun onPause() {
        super.onPause()
        shown = false; main.removeCallbacks(noLinkCheck); main.removeCallbacks(updateCheck)
        PcLink.listener = null
        PcLink.stop()
        pcMode = null
        ctl.stop()
        netCallback?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCallback = null
    }

    // ---------------------------------------------------------------- layout

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
            setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
        }

        // Top: device (tap to switch) · link · settings
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        deviceName = TextView(this).apply {
            textSize = 22f; setTextColor(cKeyText); typeface = Typeface.DEFAULT_BOLD
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { chooseDevice() }
        }
        deviceName.maxWidth = (resources.displayMetrics.widthPixels * 0.38).toInt()
        top.addView(deviceName, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // Who is connected to the TV: this phone first. Tap = link, hold = details.
        val us = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true }
        usersRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.END }
        us.addView(usersRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        top.addView(us, LinearLayout.LayoutParams(0, 40.dp(), 1f).apply { marginStart = 8.dp() })
        val gear = TextView(this).apply {
            text = "⚙"; textSize = 24f; setTextColor(cKeyText); gravity = Gravity.CENTER
            setOnClickListener { openSettings() }
        }
        top.addView(gear, LinearLayout.LayoutParams(48.dp(), 48.dp()))
        root.addView(top)

        // Status strip: app or input · what's playing · volume. Tap for details and a screenshot.
        val strip = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(Color.parseColor("#1B1F23"), 12.dp().toFloat())
            setPadding(12.dp(), 6.dp(), 6.dp(), 6.dp())
            isClickable = true
            setOnClickListener { buzz(it); showInfo() }
        }
        val sumBox = column()
        sumMain = TextView(this).apply {
            textSize = 16f; setTextColor(cKeyText); typeface = Typeface.DEFAULT_BOLD
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; text = "…"
        }
        sumDetail = TextView(this).apply { textSize = 13f; setTextColor(cDim); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        sumBox.addView(sumMain); sumBox.addView(sumDetail)
        strip.addView(sumBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        infoIcon = TextView(this).apply { text = "ⓘ"; textSize = 22f; setTextColor(cDim); gravity = Gravity.CENTER }
        strip.addView(infoIcon,
            LinearLayout.LayoutParams(40.dp(), 40.dp()))
        root.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 2.dp() })

        // Power · Input · (gap) · Home
        val row1 = row()
        val pw = glyph("⏻", "Power")
        powerBtn = held(pw, if (pw == "Power") 15f else 24f, cPower, "turn the TV on or off", dims = false) { powerPressed() }
        row1.addView(powerBtn, weight())
        row1.addView(held("Input", 15f, cKey, "choose an input") { chooseInput() }, weight())
        row1.addView(View(this), weight())
        row1.addView(held("⌂ Home", 15f, cKey, "go to the TV's home screen") { send(KeyEvent.KEYCODE_HOME) }, weight())
        root.addView(row1, rowParams(52))

        // App buttons (scroll sideways)
        val hs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        appsRow = LinearLayout(this)
        hs.addView(appsRow)
        root.addView(hs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 44.dp()).apply { topMargin = 8.dp() })

        // Arrow pad / swipe pad: takes the room left
        padHolder = FrameLayout(this)
        root.addView(padHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = 8.dp() })

        // Back · Home · pad/swipe switch · Menu
        val row2 = row()
        row2.addView(held("↩ Back", 15f, cKey, "go back", ms = SHORT_HOLD_MS) { send(KeyEvent.KEYCODE_BACK) }, weight())
        row2.addView(action("⌨", 22f) { toggleKeyboard() }, weight())
        row2.addView(action("123", 15f) { numberPad() }, weight())
        row2.addView(action("Pad ⇄", 14f) {
            // On a computer's input: touchpad ⇄ arrow keys; elsewhere: arrows ⇄ swipe pad.
            if (pcMode != null) pcArrows = !pcArrows else prefs.touchpad = !prefs.touchpad
            buildPad()
        }, weight())
        row2.addView(held("Options", 13f, cKey, "open options", ms = SHORT_HOLD_MS) { holdOk() }, weight())
        root.addView(row2, rowParams(52))

        // Volume | media | channel
        val bottom = LinearLayout(this)
        val vol = column()
        vol.addView(key("+", KeyEvent.KEYCODE_VOLUME_UP, repeat = true, size = 26f), vweight())
        volText = TextView(this).apply { text = "VOL"; textSize = 12f; setTextColor(cDim); gravity = Gravity.CENTER }
        vol.addView(volText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 18.dp()))
        vol.addView(key("−", KeyEvent.KEYCODE_VOLUME_DOWN, repeat = true, size = 26f), vweight())
        bottom.addView(vol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        val media = column()
        val m1 = row(); val m2 = row()
        m1.addView(key(glyph("⏪", "◀◀"), KeyEvent.KEYCODE_MEDIA_REWIND, size = 20f), weight())
        m1.addView(key(glyph("⏯", "▶ ❚❚"), KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, size = 22f), weight())
        m1.addView(key(glyph("⏩", "▶▶"), KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, size = 20f), weight())
        m2.addView(key(glyph("⏮", "❚◀◀"), KeyEvent.KEYCODE_MEDIA_PREVIOUS, size = 20f), weight())
        m2.addView(key(glyph("🔇", "Mute"), KeyEvent.KEYCODE_VOLUME_MUTE, size = 20f), weight())
        m2.addView(key(glyph("⏭", "▶▶❚"), KeyEvent.KEYCODE_MEDIA_NEXT, size = 20f), weight())
        media.addView(m1, vweight(0)); media.addView(m2, vweight(0))
        bottom.addView(media, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2.2f))

        val ch = column()
        ch.addView(key("∧", KeyEvent.KEYCODE_CHANNEL_UP, repeat = true, size = 22f), vweight())
        chText = TextView(this).apply { text = "CH"; textSize = 12f; setTextColor(cDim); gravity = Gravity.CENTER }
        ch.addView(chText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 18.dp()))
        ch.addView(key("∨", KeyEvent.KEYCODE_CHANNEL_DOWN, repeat = true, size = 22f), vweight())
        bottom.addView(ch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(bottom, rowParams(128))

        // Keyboard panel (hidden until wanted)
        kbPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            setPadding(0, 8.dp(), 0, 0)
        }
        kbLabel = TextView(this).apply { textSize = 13f; setTextColor(cDim) }
        kbPanel.addView(kbLabel)
        val kbRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        kbEdit = EditText(this).apply {
            setTextColor(cKeyText); setHintTextColor(cDim); hint = "Type here: it appears on the TV"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, ev ->
                // Some keyboards send Enter as a key (down + up) rather than the Go action: send once.
                if (ev == null || ev.action == KeyEvent.ACTION_DOWN) ctl.key(KeyEvent.KEYCODE_ENTER)
                true
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val now = s?.toString() ?: ""
                    if (settingText) { sentText = now; return }
                    if (!ctl.canType) { toast(if (ctl.pcTarget() != null) "Not connected to the computer yet" else "Typing needs the Wi-Fi link to the TV"); return }
                    // The TV types at its cursor: delete what changed, then type the new end.
                    val same = now.commonPrefixWith(sentText).length
                    repeat(sentText.length - same) { ctl.key(KeyEvent.KEYCODE_DEL) }
                    ctl.text(now.substring(same))
                    sentText = now
                }
            })
        }
        kbRow.addView(kbEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        kbRow.addView(action("⏎", 20f) { ctl.key(KeyEvent.KEYCODE_ENTER) }, LinearLayout.LayoutParams(52.dp(), 48.dp()))
        kbRow.addView(action("✕", 18f) { hideKeyboard() }, LinearLayout.LayoutParams(48.dp(), 48.dp()).apply { marginStart = 4.dp() })
        kbPanel.addView(kbRow)
        root.addView(kbPanel)
        return root
    }

    private fun buildApps() {
        appsRow.removeAllViews()
        for ((name, app) in prefs.appList()) {
            val b = held(name, 14f, cKey, "open $name") {
                if (ctl.launch(app)) toast("Switching to $name", SWITCH_MS) else noConnection()
            }
            b.setPadding(14.dp(), 0, 14.dp(), 0)
            appsRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = 6.dp() })
        }
    }

    /** Arrow buttons around OK, or the swipe pad. */
    private fun buildPad() {
        padHolder.removeAllViews()
        if (pcMode != null && !pcArrows) {
            padHolder.addView(TouchPad(this), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return
        }
        if (prefs.touchpad && pcMode == null) {
            padHolder.addView(SwipePad(this), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            return
        }
        // 3 rows of 3 equal cells: blank ▲ blank / ◀ OK ▶ / blank ▼ blank
        val g = column()
        fun r(a: View?, b: View?, c: View?) {
            val row = row()
            for (v in listOf(a, b, c)) row.addView(v ?: View(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { setMargins(4.dp(), 4.dp(), 4.dp(), 4.dp()) })
            g.addView(row, vweight(0))
        }
        r(null, key("▲", KeyEvent.KEYCODE_DPAD_UP, repeat = true, size = 28f), null)
        r(key("◀", KeyEvent.KEYCODE_DPAD_LEFT, repeat = true, size = 28f),
          key("OK", KeyEvent.KEYCODE_DPAD_CENTER, long = true, bg = Color.parseColor("#3A4148"), size = 22f),
          key("▶", KeyEvent.KEYCODE_DPAD_RIGHT, repeat = true, size = 28f))
        r(null, key("▼", KeyEvent.KEYCODE_DPAD_DOWN, repeat = true, size = 28f), null)
        // Keep it square and centred.
        padHolder.addView(g, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        padHolder.post {
            val sz = minOf(padHolder.width, padHolder.height)
            if (sz > 0) g.layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.CENTER)
        }
    }

    // ---------------------------------------------------------------- keys

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { setMargins(3.dp(), 3.dp(), 3.dp(), 3.dp()) }
    /** Equal share of a column's height. */
    private fun vweight(m: Int = 3) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { setMargins(m.dp(), m.dp(), m.dp(), m.dp()) }
    /** [sym] if this phone's font can draw it, else [fallback]. */
    private fun glyph(sym: String, fallback: String) = if (android.graphics.Paint().hasGlyph(sym)) sym else fallback
    private fun rowParams(h: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h.dp()).apply { topMargin = 6.dp() }

    private fun round(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = r }

    private fun styled(label: String, size: Float, bg: Int) = TextView(this).apply {
        text = label; textSize = size; setTextColor(cKeyText); gravity = Gravity.CENTER
        maxLines = 1; includeFontPadding = false
        background = round(bg, 14.dp().toFloat())
        isClickable = true; isHapticFeedbackEnabled = true
    }

    private fun buzz(v: View) { if (prefs.vibrate) v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }

    /** A button that runs [act]. */
    private fun action(label: String, size: Float, act: () -> Unit) = styled(label, size, cKey).apply {
        dimmable.add(this)
        setOnClickListener { if (tvOff()) return@setOnClickListener; buzz(it); act() }
    }

    /**
     * A button for something big (open an app, change input, power): it acts only when held
     * for [HOLD_MS]; a quick tap just says "Hold to [what]".
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun held(label: String, size: Float, bg: Int, what: String, dims: Boolean = true,
                     ms: Long = HOLD_MS, act: () -> Unit): TextView {
        val v = styled(label, size, bg)
        if (dims) dimmable.add(v)
        var done = false
        val fire = Runnable { done = true; v.alpha = 1f; v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); act() }
        v.setOnTouchListener { view, e ->
            if (dims && tvOff()) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { done = false; view.alpha = 0.6f; buzz(view); main.postDelayed(fire, ms) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(fire); view.alpha = 1f
                    if (e.actionMasked == MotionEvent.ACTION_UP && !done) toast("Hold to $what")
                }
            }
            true
        }
        return v
    }

    /** Last power state the TV told us: null = not known. */
    private var tvOn: Boolean? = null
    /** Buttons that dim and stop working while the TV is off (all but Power and the top bar). */
    private val dimmable = ArrayList<View>()
    private fun tvOff() = tvOn == false

    private fun powerPressed() {
        if (tvOn == false) { send(KeyEvent.KEYCODE_POWER); toast("Turning the TV on", SWITCH_MS); return }   // no need to ask
        ctl.irTarget()?.let { set -> irPowerMenu(set); return }
        AlertDialog.Builder(this).setTitle("Turn the TV off?")
            .setPositiveButton("Turn off") { _, _ -> send(KeyEvent.KEYCODE_POWER); toast("Turning the TV off", SWITCH_MS) }
            .setNeutralButton("Restart…") { _, _ -> confirmRestart() }
            .setNegativeButton("Cancel", null).show()
    }

    /** Power, on an input with an IR device: the TV, that device, or its other buttons. */
    private fun irPowerMenu(set: IrBlaster.CodeSet) {
        val power = set.extra.firstOrNull { it.label == "Power" }
        val eject = set.extra.firstOrNull { it.label == "Eject" }
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += "Turn the TV off" to { send(KeyEvent.KEYCODE_POWER); toast("Turning the TV off", SWITCH_MS) }
        if (power != null) items += "${set.name}: power on / off" to { irSend(set, power) }
        if (eject != null) items += "${set.name}: eject" to { irSend(set, eject) }
        items += "${set.name}: more buttons…" to { irButtons(set) }
        items += "Restart the TV…" to { confirmRestart() }
        AlertDialog.Builder(this).setTitle("Power")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Cancel", null).show()
    }

    /** Options, on an input with an IR device: its Tools menu, eject, or all its other buttons. */
    private fun irOptionsMenu(set: IrBlaster.CodeSet) {
        val tools = set.extra.firstOrNull { it.label == "Tools" }
        val eject = set.extra.firstOrNull { it.label == "Eject" }
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (tools != null) items += "Tools menu" to { irSend(set, tools) }
        if (eject != null) items += "Eject" to { irSend(set, eject) }
        items += "More buttons…" to { irButtons(set) }
        AlertDialog.Builder(this).setTitle(set.name)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Cancel", null).show()
    }

    /** All of an IR device's buttons that aren't on the remote screen. The list stays open. */
    private fun irButtons(set: IrBlaster.CodeSet) {
        val dlg = AlertDialog.Builder(this).setTitle(set.name)
            .setItems(set.extra.map { it.label }.toTypedArray(), null)
            .setNegativeButton("Close", null).create()
        dlg.setOnShowListener {
            dlg.listView.setOnItemClickListener { _, v, i, _ -> buzz(v); irSend(set, set.extra[i]) }
        }
        dlg.show()
    }

    private fun irSend(set: IrBlaster.CodeSet, b: IrBlaster.Button) {
        if (!ctl.irSend(set, b)) toast("Couldn't send by IR")
    }

    /** A full restart, for when the TV gets stuck or slow. Needs the TV's network debugging. */
    private fun confirmRestart() {
        AlertDialog.Builder(this).setTitle("Restart the TV?")
            .setMessage("The TV shuts down and starts again, like Settings → Restart on the TV. It takes about a minute; " +
                "whatever is playing stops.")
            .setPositiveButton("Restart") { _, _ ->
                toast("Restarting the TV…", SWITCH_MS)
                ctl.restartTv { ok ->
                    toast(if (ok) "The TV is restarting: back in about a minute" else "Couldn't restart: is the TV's network debugging on?", if (ok) 15_000L else 4000L)
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** The TV's inputs, read from the TV through network debugging. Hold one to name it. */
    private fun chooseInput() {
        toast("Asking the TV for its inputs…")
        ctl.inputs { list ->
            if (list.isNullOrEmpty()) { toast("Couldn't read the TV's inputs: is network debugging on?"); return@inputs }
            main.removeCallbacks(hideBubble); hideBubble.run()
            showInputs(list)
        }
    }

    private fun showInputs(list: List<Controller.TvInput>) {
        val devId = ctl.device?.id ?: return
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = list.size
            override fun getItem(i: Int) = list[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, convert: View?, parent: ViewGroup): View {
                val t = (convert as? TextView) ?: TextView(this@MainActivity).apply {
                    textSize = 18f; setPadding(24.dp(), 14.dp(), 24.dp(), 14.dp()); minHeight = 52.dp()
                    gravity = Gravity.CENTER_VERTICAL
                }
                val n = prefs.inputNote(devId, list[i].label)
                t.text = list[i].label + when {
                    n.unused -> " · not in use"
                    n.name.isNotBlank() -> " · " + n.name
                    else -> ""
                } + (if (ctl.hasIr && IrBlaster.set(n.ir) != null) " · IR" else "") + if (n.pc.isNotBlank()) " · ⌨" else ""
                t.setTextColor(cKeyText); t.alpha = if (n.unused) 0.35f else 1f
                return t
            }
        }
        lateinit var dlg: AlertDialog
        dlg = AlertDialog.Builder(this).setTitle("Switch the TV to")
            .setAdapter(adapter) { _, i -> ctl.switchInput(list[i]); toast("Switching to ${inputName(devId, list[i])}", SWITCH_MS) }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Hold an input to name it", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).apply { isEnabled = false; textSize = 12f }
            dlg.listView.setOnItemLongClickListener { _, v, i, _ ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                editInputNote(devId, list[i]) { adapter.notifyDataSetChanged() }
                true
            }
        }
        dlg.show()
    }

    /** "HDMI 1 (DVD)" if you've named it, else "HDMI 1". */
    private fun inputName(devId: String, i: Controller.TvInput): String {
        val n = prefs.inputNote(devId, i.label).name
        return if (n.isBlank()) i.label else "${i.label} ($n)"
    }

    private fun editInputNote(devId: String, input: Controller.TvInput, changed: () -> Unit) {
        val note = prefs.inputNote(devId, input.label)
        val name = EditText(this).apply {
            setText(note.name); hint = "Name, e.g. DVD"; setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val unused = android.widget.CheckBox(this).apply { text = "Not in use (shown dimmed)"; isChecked = note.unused }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(24.dp(), 8.dp(), 24.dp(), 0)
            addView(name); addView(unused)
        }
        // Phones with an IR blaster: the device on this input can be worked by IR.
        val irIds = listOf("") + IrBlaster.SETS.map { it.id }
        val irGroup = android.widget.RadioGroup(this)
        if (ctl.hasIr) {
            box.addView(TextView(this).apply {
                text = "Control by this phone's IR blaster (arrows, OK, Back, play/pause, stop… go to it while the TV shows this input):"
                textSize = 13f; setPadding(0, 12.dp(), 0, 4.dp())
            })
            irIds.forEachIndexed { k, id ->
                irGroup.addView(android.widget.RadioButton(this).apply {
                    this.id = View.generateViewId(); tag = id
                    text = if (id.isEmpty()) "No (the TV's own remote keys)" else IrBlaster.set(id)!!.hint
                    isChecked = id == note.ir || (k == 0 && IrBlaster.set(note.ir) == null)
                })
            }
            box.addView(irGroup)
        }
        // A computer on this input (running haremote-pi): the phone as its keyboard and touchpad.
        box.addView(TextView(this).apply {
            text = "A computer on this input: its network address (e.g. 192.168.1.20). It needs the small " +
                "HA Remote helper installed (see the README). Leave empty if none."
            textSize = 13f; setPadding(0, 12.dp(), 0, 4.dp())
        })
        val pc = EditText(this).apply {
            setText(note.pc); hint = "Computer's address"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        box.addView(pc)
                AlertDialog.Builder(this).setTitle(input.label).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val ir = if (ctl.hasIr) (irGroup.findViewById<View>(irGroup.checkedRadioButtonId)?.tag as? String).orEmpty() else note.ir
                val addr = pc.text.toString().trim()
                prefs.setInputNote(devId, input.label, Prefs.InputNote(name.text.toString(), unused.isChecked, ir, addr)); changed()
                // "Connect": try at once (also the step after pairing on the computer).
                if (addr.isNotEmpty()) PcLink.connect(addr, prefs.pcKey, android.os.Build.MODEL)
                pcTried = System.currentTimeMillis()
                ctl.refresh()
            }
            .setNeutralButton("Clear") { _, _ -> prefs.setInputNote(devId, input.label, Prefs.InputNote()); changed() }
            .setNegativeButton("Cancel", null).show()
    }

    /**
     * A key. [repeat]: held down, it repeats (arrows, volume). [long]: held down, the TV gets
     * a long press (e.g. OK opens a menu); otherwise a hold is just a press.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun key(label: String, code: Int, repeat: Boolean = false, long: Boolean = false,
                    bg: Int = cKey, size: Float = 18f): TextView {
        val v = styled(label, size, bg)
        dimmable.add(v)
        var repeater: Runnable? = null
        var longSent = false
        var irNow = false
        val longStart = Runnable { longSent = true; buzz(v); ctl.key(code, AtvRemote.START_LONG) }
        v.setOnTouchListener { view, e ->
            if (tvOff()) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.alpha = 0.6f; buzz(view)
                    // A key going out by IR has no "hold": send it straight away, not on release.
                    irNow = !repeat && ctl.irTarget() != null
                    when {
                        irNow -> send(code)
                        repeat -> {
                            send(code)
                            repeater = object : Runnable {
                                override fun run() { send(code); main.postDelayed(this, REPEAT_MS) }
                            }.also { main.postDelayed(it, 450) }
                        }
                        long -> { longSent = false; main.postDelayed(longStart, 500) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.alpha = if (tvOff()) DIM else 1f
                    repeater?.let { main.removeCallbacks(it) }; repeater = null
                    main.removeCallbacks(longStart)
                    if (e.actionMasked == MotionEvent.ACTION_UP) when {
                        irNow || repeat -> {}
                        long && longSent -> ctl.key(code, AtvRemote.END_LONG)
                        else -> send(code)
                    }
                }
            }
            true
        }
        return v
    }

    private var lastWarn = 0L
    private var chWarned = 0L
    private fun send(code0: Int) {
        if ((code0 == KeyEvent.KEYCODE_CHANNEL_UP || code0 == KeyEvent.KEYCODE_CHANNEL_DOWN) && ctl.onExternalInput) {
            val now = System.currentTimeMillis()
            if (now - chWarned > 3000) { chWarned = now; toast("No channels on ${ctl.inputLabel().ifEmpty { "this input" }}: use Input to change input", 3500) }
            return
        }
        // In streaming apps the channel keys do nothing: there they move up / down instead.
        val code = when {
            ctl.onLiveTv -> code0
            code0 == KeyEvent.KEYCODE_CHANNEL_UP -> KeyEvent.KEYCODE_DPAD_UP
            code0 == KeyEvent.KEYCODE_CHANNEL_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            else -> code0
        }
        if (!ctl.key(code)) {
            // The link is often back within a second or two (the TV restarts it): only say
            // "No connection" if it's still down after KEY_GRACE_MS.
            main.removeCallbacks(keyNoLink); main.postDelayed(keyNoLink, KEY_GRACE_MS)
        }
    }

    private val keyNoLink = Runnable {
        val now = System.currentTimeMillis()
        if (routeNow == Route.NONE && shown && now - lastWarn > 3000) { lastWarn = now; noConnection() }
    }

    /** True if the phone is on Wi-Fi (or Ethernet) right now. */
    private fun onWifi(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /** Why nothing works, in the bubble: Wi-Fi off, the TV needs pairing again, or the TV can't be reached. */
    private fun noConnection() {
        val msg = when {
            !onWifi() -> "No connection: is your Wi-Fi turned on?"
            routeDetail.contains("pair", true) -> routeDetail
            else -> "No connection to the TV: is it switched on?\n$routeDetail"
        }
        toast(msg, 6000)
    }

    /** Said by itself when the link stays down for a few seconds; again only after it came back. */
    private var noLinkWarned = false
    private val noLinkCheck = Runnable {
        if (shown && routeNow == Route.NONE && ctl.device != null && !noLinkWarned && !isFinishing) { noLinkWarned = true; noConnection() }
    }

    /** The phone's volume buttons work the TV while the remote is open. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (prefs.volumeKeys && ctl.route != Route.NONE &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            ctl.key(keyCode); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (prefs.volumeKeys && ctl.route != Route.NONE &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) return true
        return super.onKeyUp(keyCode, event)
    }

    // ---------------------------------------------------------------- keyboard, number pad, devices

    private fun toggleKeyboard() = if (kbPanel.visibility == View.VISIBLE) hideKeyboard() else showKeyboard(null, "")

    private fun showKeyboard(text: String?, label: String) {
        if (text != null) { settingText = true; kbEdit.setText(text); kbEdit.setSelection(text.length); settingText = false }
        kbLabel.text = when {
            ctl.pcTarget() != null -> if (ctl.canType) "Typing on the computer" else "Not connected to the computer yet"
            label.isNotBlank() -> "TV asks: $label"
            ctl.canType -> "Typing on the TV"
            else -> "Typing needs the Wi-Fi link to the TV"
        }
        kbPanel.visibility = View.VISIBLE
        kbEdit.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(kbEdit, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(kbEdit.windowToken, 0)
        kbPanel.visibility = View.GONE
    }

    /** Numbers, colour keys and the other keys a TV remote has. Stays open while used. */
    private fun numberPad() {
        val g = GridLayout(this).apply { columnCount = 4; setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp()) }
        fun add(v: View) = g.addView(v, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
            width = 0; height = 52.dp(); setMargins(3.dp(), 3.dp(), 3.dp(), 3.dp())
        })
        val keys = listOf(
            "1" to KeyEvent.KEYCODE_1, "2" to KeyEvent.KEYCODE_2, "3" to KeyEvent.KEYCODE_3, "Info" to KeyEvent.KEYCODE_INFO,
            "4" to KeyEvent.KEYCODE_4, "5" to KeyEvent.KEYCODE_5, "6" to KeyEvent.KEYCODE_6, "Guide" to KeyEvent.KEYCODE_GUIDE,
            "7" to KeyEvent.KEYCODE_7, "8" to KeyEvent.KEYCODE_8, "9" to KeyEvent.KEYCODE_9, "Subs" to KeyEvent.KEYCODE_CAPTIONS,
            "⌫" to KeyEvent.KEYCODE_DEL, "0" to KeyEvent.KEYCODE_0, "⏎" to KeyEvent.KEYCODE_ENTER, "Audio" to KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK,
        )
        for ((l, c) in keys) add(key(l, c, size = 20f))
        val colours = listOf(
            "#C62828" to KeyEvent.KEYCODE_PROG_RED, "#2E7D32" to KeyEvent.KEYCODE_PROG_GREEN,
            "#F9A825" to KeyEvent.KEYCODE_PROG_YELLOW, "#1565C0" to KeyEvent.KEYCODE_PROG_BLUE,
        )
        for ((col, c) in colours) add(key("", c, bg = Color.parseColor(col)))
        for ((l, c) in listOf("TV" to KeyEvent.KEYCODE_TV, "Search" to KeyEvent.KEYCODE_SEARCH,
            "Assistant" to KeyEvent.KEYCODE_ASSIST, "⏹" to KeyEvent.KEYCODE_MEDIA_STOP)) add(key(l, c, size = 14f))
        g.setBackgroundColor(cBg)
        AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(g) }).setPositiveButton("Close", null).show()
    }

    private fun chooseDevice() {
        val list = prefs.devices
        if (list.isEmpty()) { openSettings(); return }
        val names = list.map { it.name }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Control")
            .setItems(names) { _, i ->
                prefs.currentDevice = list[i].id
                deviceName.text = list[i].name
                ctl.start(list[i])
            }
            .setNeutralButton("Devices…") { _, _ -> openSettings() }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun openSettings() = startActivityForResult(Intent(this, SettingsActivity::class.java), REQ_SETTINGS)

    /** Settings can ask for a key to be sent to the TV on the way back (e.g. "TV settings"). */
    @Deprecated("Activity result API not needed for one simple result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val k = data?.getIntExtra(SettingsActivity.EXTRA_SEND_KEY, 0) ?: 0
        if (requestCode == REQ_SETTINGS && k != 0) main.postDelayed({ send(k) }, 400)
    }

    /** What "hold OK" does on the TV: opens the options for the item in focus. */
    private fun holdOk() {
        // On an input with an IR device, Options is that device's Tools menu.
        ctl.irTarget()?.let { set -> irOptionsMenu(set); return }
        ctl.key(KeyEvent.KEYCODE_DPAD_CENTER, AtvRemote.START_LONG)
        main.postDelayed({ ctl.key(KeyEvent.KEYCODE_DPAD_CENTER, AtvRemote.END_LONG) }, 1000)
    }

    /** The screen, plus a message bubble that floats over the arrows. */
    private fun withBubble(content: View): View {
        screen = FrameLayout(this)
        screen.addView(content)
        bubble = TextView(this).apply {
            textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding(22.dp(), 14.dp(), 22.dp(), 14.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2384656")); cornerRadius = 22.dp().toFloat()
                setStroke(2.dp(), Color.parseColor("#8FA3B8"))
            }
            elevation = 12.dp().toFloat(); visibility = View.GONE
        }
        bubble.setOnClickListener { main.removeCallbacks(hideBubble); hideBubble.run() }
        infoLayer = buildInfo()
        screen.addView(infoLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        screen.addView(bubble, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { marginStart = 24.dp(); marginEnd = 24.dp() })
        return screen
    }

    // ---------------------------------------------------------------- info panel

    /** The details panel: a screenshot of the TV and what it reports. Hidden until the strip is tapped. */
    private fun buildInfo(): FrameLayout {
        val layer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#B3000000")); visibility = View.GONE; elevation = 10.dp().toFloat()
            isClickable = true; setOnClickListener { hideInfo() }
        }
        val card = column().apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2253038")); cornerRadius = 22.dp().toFloat()
                setStroke(2.dp(), Color.parseColor("#8FA3B8"))
            }
            setPadding(16.dp(), 10.dp(), 16.dp(), 16.dp())
            isClickable = true
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply { text = "On the TV now"; textSize = 18f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(this).apply {
            text = "✕"; textSize = 22f; setTextColor(cKeyText); gravity = Gravity.CENTER; setOnClickListener { hideInfo() }
        }, LinearLayout.LayoutParams(44.dp(), 44.dp()))
        card.addView(head)
        infoShot = android.widget.ImageView(this).apply {
            adjustViewBounds = true; scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            setOnClickListener { takeShot() }
            setOnLongClickListener { shot?.let { fullShot(it) }; true }
        }
        card.addView(infoShot, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 4.dp() })
        infoShotNote = TextView(this).apply { textSize = 12f; setTextColor(cDim); setPadding(0, 4.dp(), 0, 8.dp()) }
        card.addView(infoShotNote)
        infoText = TextView(this).apply { textSize = 15f; setTextColor(cKeyText); setLineSpacing(3.dp().toFloat(), 1f) }
        card.addView(infoText)
        card.addView(styled("📊 Statistics", 15f, cKey).apply {
            setOnClickListener { hideInfo(); startActivity(Intent(this@MainActivity, StatsActivity::class.java)) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 48.dp()).apply { topMargin = 12.dp() })
        val sc = ScrollView(this).apply { addView(card) }
        layer.addView(sc, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            setMargins(12.dp(), 56.dp(), 12.dp(), 12.dp())
        })
        return layer
    }

    private fun showInfo() {
        infoExtra = emptyList()
        fillInfo()
        infoLayer.visibility = View.VISIBLE
        if (shot == null) infoShot.setImageDrawable(null)
        takeShot()
        ctl.tvInfo { infoExtra = it; fillInfo() }
    }

    private fun hideInfo() { infoLayer.visibility = View.GONE }

    private fun fillInfo() {
        val sb = android.text.SpannableStringBuilder()
        for ((k, v) in ctl.details() + infoExtra) {
            val st = sb.length
            sb.append(k).append("\n")
            sb.setSpan(android.text.style.ForegroundColorSpan(cDim), st, sb.length, 0)
            sb.setSpan(android.text.style.RelativeSizeSpan(0.8f), st, sb.length, 0)
            sb.append(v).append("\n\n")
        }
        infoText.text = sb.trimEnd()
    }

    private var shotBusy = false
    private fun takeShot() {
        if (shotBusy) return
        shotBusy = true
        infoShotNote.text = "Taking a picture of the TV screen…"
        ctl.screenshot { b ->
            shotBusy = false
            if (b == null) { infoShotNote.text = "No picture: the TV's network debugging is needed"; return@screenshot }
            shot = b
            infoShot.setImageBitmap(b)
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.UK).format(java.util.Date())
            infoShotNote.text = "Taken $t · tap to refresh · hold for full screen\nVideo from most apps shows black (copy protection)"
        }
    }

    private fun fullShot(b: android.graphics.Bitmap) {
        val d = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.setContentView(android.widget.ImageView(this).apply {
            setImageBitmap(b); setBackgroundColor(Color.BLACK); setOnClickListener { d.dismiss() }
        })
        d.show()
    }

    @Deprecated("Back closes the details panel first")
    override fun onBackPressed() {
        if (infoLayer.visibility == View.VISIBLE) hideInfo() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------------------------------------------------------------- who's connected

    private fun linkColour(u: TvUser): Int = when {
        u.me -> when (routeNow) { Route.DIRECT -> Color.parseColor("#4CAF50"); Route.HA -> cAccent; Route.NONE -> Color.parseColor("#E53935") }
        "Remote link" in u.links || u.route == Route.DIRECT.label -> Color.parseColor("#4CAF50")
        u.route == Route.HA.label -> cAccent
        else -> Color.parseColor("#42A5F5")
    }

    private fun renderUsers() {
        usersRow.removeAllViews()
        val list = ctl.users.ifEmpty { listOf(TvUser(prefs.userName, "", true, true, emptyList())) }
        for (u in list) {
            val chip = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = round(Color.parseColor(if (u.me) "#2C3136" else "#1E2328"), 14.dp().toFloat())
                setPadding(10.dp(), 4.dp(), 12.dp(), 4.dp())
                setOnClickListener { toast(if (u.me) routeDetail.ifBlank { "Not connected" } else "${u.name}: " + u.links.joinToString(" + ").ifEmpty { "connected" }) }
                setOnLongClickListener { it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); toast(userDetails(u), 9000, small = true); true }
            }
            chip.addView(View(this).apply { background = round(linkColour(u), 5.dp().toFloat()) },
                LinearLayout.LayoutParams(10.dp(), 10.dp()).apply { marginEnd = 6.dp() })
            chip.addView(TextView(this).apply {
                text = u.name; textSize = 13f; maxLines = 1
                setTextColor(if (u.known) cKeyText else cDim)
                if (u.me) typeface = Typeface.DEFAULT_BOLD
            })
            usersRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 30.dp()).apply { marginStart = 6.dp() })
        }
    }

    private fun userDetails(u: TvUser): String {
        val l = ArrayList<String>()
        l += u.name + if (u.me) " (this phone)" else ""
        if (u.model.isNotBlank()) l += "${u.model}" + if (u.android.isNotBlank()) " · Android ${u.android}" else ""
        if (u.ip.isNotBlank()) l += "Address ${u.ip}"
        if (u.me) l += "Link: ${routeDetail.ifBlank { routeNow.label }}"
        else if (u.route.isNotBlank()) l += "Their link: ${u.route}"
        if (u.links.isNotEmpty()) l += "Connected by: " + u.links.joinToString(", ")
        if (u.appVersion.isNotBlank()) l += "HA Remote ${u.appVersion}"
        else if (!u.known) l += "Not HA Remote (e.g. Home Assistant, a computer, another remote app)"
        if (u.sinceSec >= 0) l += "Remote open for ${Controller.ago(u.sinceSec)}"
        if (u.action.isNotBlank()) l += "Last: ${u.action}" + if (u.actionAgo >= 0) ", ${Controller.ago(u.actionAgo)} ago" else ""
        return l.joinToString("\n")
    }

    /** Show [s] in the bubble over the arrows for a moment. [small]: smaller text, left aligned (details). */
    private fun toast(s: String, ms: Long = 1800, small: Boolean = false) {
        bubble.text = s
        bubble.textSize = if (small) 15f else 20f
        bubble.gravity = if (small) Gravity.START else Gravity.CENTER
        val a = IntArray(2); val b = IntArray(2)
        padHolder.getLocationInWindow(a); screen.getLocationInWindow(b)
        bubble.translationY = (a[1] - b[1] + 24.dp()).toFloat()
        main.removeCallbacks(hideBubble)
        bubble.animate().cancel(); bubble.alpha = 1f; bubble.visibility = View.VISIBLE
        main.postDelayed(hideBubble, ms)
    }

    // ---------------------------------------------------------------- Controller.Ui

    override fun onRoute(route: Route, detail: String) {
        routeNow = route; routeDetail = detail
        main.removeCallbacks(noLinkCheck)
        if (route == Route.NONE) { if (shown) main.postDelayed(noLinkCheck, NO_LINK_MS) } else noLinkWarned = false
        renderUsers()
    }

    override fun onSummary(main: String, detail: String) {
        sumMain.text = main.ifEmpty { if (routeNow == Route.NONE) routeDetail.ifBlank { "Not connected" } else "…" }
        sumDetail.text = detail
        sumDetail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
        chText.text = if (ctl.onLiveTv) "CH" else "▲ ▼"
        if (infoLayer.visibility == View.VISIBLE) fillInfo()
        checkPc()
    }

    // ---------------------------------------------------------------- computer keyboard / touchpad

    /** Address of the computer the pad works as a touchpad for, or null (the usual remote pad). */
    private var pcMode: String? = null
    /** On a computer's input, show the arrow keys instead of the touchpad (Pad ⇄). */
    private var pcArrows = false
    private var pcTried = 0L

    /** On an input with a computer: connect to it and turn the pad into a touchpad. */
    private fun checkPc() {
        val t = ctl.pcTarget()
        if (t != pcMode) { pcMode = t; buildPad() }
        if (t == null) { if (PcLink.state != PcLink.State.OFF) PcLink.stop(); return }
        if (PcLink.on(t) || (PcLink.host == t && PcLink.state == PcLink.State.CONNECTING)) return
        // Not paired yet: wait for "Connect" in the input's dialog rather than asking again and again.
        if (PcLink.host == t && PcLink.state == PcLink.State.PAIR) return
        val now = System.currentTimeMillis()
        if (now - pcTried > 10_000) { pcTried = now; PcLink.connect(t, prefs.pcKey, android.os.Build.MODEL) }
    }

    /**
     * The pad as a laptop touchpad for the computer: drag to move the pointer, tap = left click,
     * two-finger tap = right click, two-finger drag = scroll; Left / Right buttons below
     * (hold Left and drag to select or move things).
     */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    private inner class TouchPad(ctx: Context) : LinearLayout(ctx) {
        private var lx = 0f; private var ly = 0f; private var fx = 0f; private var fy = 0f
        private var t0 = 0L; private var moved = false; private var fingers = 1
        private var scrollAcc = 0f; private var held = 0
        private val pad = object : View(ctx) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cDim; textAlign = Paint.Align.CENTER; textSize = 14 * dp }
            override fun onDraw(c: Canvas) {
                super.onDraw(c)
                c.drawText("Touchpad · tap = click · 2 fingers: tap = right click, drag = scroll", width / 2f, height / 2f, paint)
            }
        }

        init {
            orientation = VERTICAL
            pad.background = round(Color.parseColor("#1B1F23"), 18.dp().toFloat())
            addView(pad, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            val btns = LinearLayout(ctx)
            fun mb(label: String, bit: Int) = styled(label, 15f, cKey).apply {
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { v.alpha = 0.6f; buzz(v); held = held or bit; PcLink.buttons(held) }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.alpha = 1f; held = held and bit.inv(); PcLink.buttons(held) }
                    }
                    true
                }
            }
            btns.addView(mb("Left", 1), LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { setMargins(0, 0, 4.dp(), 0) })
            btns.addView(mb("Right", 2), LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { setMargins(4.dp(), 0, 0, 0) })
            addView(btns, LayoutParams(LayoutParams.MATCH_PARENT, 56.dp()).apply { topMargin = 6.dp() })
            pad.setOnTouchListener { _, e -> touch(e); true }
        }

        private fun touch(e: MotionEvent) {
            val speed = 1.6f
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lx = e.x; ly = e.y; fx = e.x; fy = e.y; t0 = System.currentTimeMillis(); moved = false; fingers = 1; scrollAcc = 0f }
                MotionEvent.ACTION_POINTER_DOWN -> { fingers = maxOf(fingers, e.pointerCount); lx = e.getX(0); ly = e.getY(0) }
                MotionEvent.ACTION_MOVE -> {
                    val x = e.getX(0); val y = e.getY(0)
                    val dx = x - lx; val dy = y - ly
                    if (abs(x - fx) > 12.dp() || abs(y - fy) > 12.dp()) moved = true
                    if (e.pointerCount >= 2) {
                        scrollAcc += dy
                        val step = 24.dp()
                        val n = (scrollAcc / step).toInt()
                        if (n != 0) { PcLink.move(0, 0, -n); scrollAcc -= n * step }
                    } else if (fingers == 1) {
                        // Faster swipes move further (a little acceleration, like a laptop pad).
                        val acc = 1f + minOf(2f, (abs(dx) + abs(dy)) / (12 * dp))
                        PcLink.move((dx * speed * acc / dp).toInt(), (dy * speed * acc / dp).toInt())
                    }
                    lx = x; ly = y
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && System.currentTimeMillis() - t0 < 300) {
                        buzz(pad); PcLink.click(if (fingers >= 2) 2 else 1)
                    }
                }
            }
        }
    }

    override fun onUsers(users: List<TvUser>) = renderUsers()

    override fun onMessage(text: String) = if (text.length > 60) toast(text, 12_000, small = true) else toast(text, if ('\n' in text) 6000 else 1800)

    override fun onPower(on: Boolean?) {
        if (on != tvOn) DebugLog.add("ATV", "TV is " + when (on) { true -> "on"; false -> "off"; null -> "?" })
        tvOn = on
        powerBtn.background = round(if (on == false) Color.parseColor("#5A2424") else cPower, 14.dp().toFloat())
        dimmable.removeAll { !it.isAttachedToWindow }   // e.g. keys of a closed 123 panel
        for (v in dimmable) v.alpha = if (on == false) DIM else 1f
    }

    override fun onVolume(level: Int, max: Int, muted: Boolean) {
        volText.text = if (muted) "MUTED" else if (max > 0) "VOL $level" else "VOL"
    }

    override fun onTextField(text: String, label: String, wantsTyping: Boolean) {
        if (wantsTyping) showKeyboard(text, label)
        else if (kbPanel.visibility == View.VISIBLE && !kbEdit.hasFocus()) showKeyboard(text, label)
    }

    // ---------------------------------------------------------------- swipe pad

    /** Swipe to move (one step per finger-width), tap = OK, hold = long OK. */
    @SuppressLint("ViewConstructor")
    private inner class SwipePad(ctx: Context) : View(ctx) {
        private val step = 48.dp()
        private var x0 = 0f; private var y0 = 0f
        private var moved = false
        private var longSent = false
        private val longStart = Runnable { if (!moved) { longSent = true; buzz(this); ctl.key(KeyEvent.KEYCODE_DPAD_CENTER, AtvRemote.START_LONG) } }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cDim; textAlign = Paint.Align.CENTER; textSize = 15 * dp }

        init { background = round(Color.parseColor("#1B1F23"), 18.dp().toFloat()) }

        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            c.drawText("Swipe to move · tap = OK · hold = long OK", width / 2f, height / 2f, paint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; moved = false; longSent = false; main.postDelayed(longStart, 500) }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.x - x0; val dy = e.y - y0
                    if (abs(dx) >= step || abs(dy) >= step) {
                        moved = true; main.removeCallbacks(longStart)
                        val code = if (abs(dx) > abs(dy)) (if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                                   else (if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
                        buzz(this); send(code)
                        x0 = e.x; y0 = e.y
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longStart)
                    if (longSent) ctl.key(KeyEvent.KEYCODE_DPAD_CENTER, AtvRemote.END_LONG)
                    else if (!moved) { buzz(this); send(KeyEvent.KEYCODE_DPAD_CENTER) }
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longStart)
            }
            return true
        }
    }
}
