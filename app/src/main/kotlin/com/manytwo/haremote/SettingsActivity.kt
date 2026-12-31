package com.manytwo.haremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.hardware.ConsumerIrManager
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.UUID

/**
 * Settings: the devices (find on Wi-Fi, add by address, pair, link to Home Assistant),
 * Home Assistant itself, the app buttons, options, and About / update.
 */
class SettingsActivity : Activity(), HaClient.Listener {

    private lateinit var prefs: Prefs
    private lateinit var body: LinearLayout
    private lateinit var devicesBox: LinearLayout
    private lateinit var haStatus: TextView
    private var ha: HaClient? = null
    private val states = HashMap<String, EntityState>()
    private var pairing: AtvPairing? = null
    private var discovery: Discovery? = null

    private val dp get() = resources.displayMetrics.density
    private fun Int.dp() = (this * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.init(this)
        AtvTls.init(this); AdbShell.init(this)
        prefs = Prefs(this)
        title = "HA Remote settings"
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp(), 8.dp(), 16.dp(), 32.dp()) }
        setContentView(ScrollView(this).apply { addView(body); keepClearOfBars(this) })
        build()
        startHa()
    }

    override fun onDestroy() {
        super.onDestroy()
        ha?.stop(); pairing?.cancel(); discovery?.stop()
    }

    // ---------------------------------------------------------------- layout

    private fun heading(s: String) = body.addView(TextView(this).apply {
        text = s; textSize = 18f; setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, 20.dp(), 0, 4.dp())
    })

    private fun note(s: String, parent: LinearLayout = body) = TextView(this).apply {
        text = s; textSize = 13f; alpha = 0.75f
    }.also { parent.addView(it) }

    private fun field(hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT, parent: LinearLayout = body) =
        EditText(this).apply { this.hint = hint; setText(value); inputType = type; isSingleLine = true }.also { parent.addView(it) }

    private fun button(label: String, parent: LinearLayout = body, act: () -> Unit) =
        Button(this).apply { text = label; isAllCaps = false; setOnClickListener { act() } }.also { parent.addView(it) }

    private var appOrder: () -> Unit = {}

    /** One row per app button: name, ▲, ▼, ✕. Every change is saved at once. */
    private fun showAppOrder(box: LinearLayout, text: EditText) {
        box.removeAllViews()
        val list = prefs.appList().toMutableList()
        fun save() {
            prefs.apps = list.joinToString("\n") { "${it.first} = ${it.second}" }
            text.setText(prefs.apps); showAppOrder(box, text)
        }
        fun small(label: String, enabled: Boolean, act: () -> Unit) = Button(this).apply {
            this.text = label; isAllCaps = false; isEnabled = enabled; textSize = 16f
            minWidth = 0; minimumWidth = 0; setPadding(14.dp(), 0, 14.dp(), 0)
            setOnClickListener { act() }
        }
        if (list.isEmpty()) { note("No app buttons yet.", box); return }
        list.forEachIndexed { i, (name, _) ->
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply { this.text = name; textSize = 16f },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(small("▲", i > 0) { list.add(i - 1, list.removeAt(i)); save() })
            row.addView(small("▼", i < list.size - 1) { list.add(i + 1, list.removeAt(i)); save() })
            row.addView(small("✕", true) {
                AlertDialog.Builder(this).setMessage("Remove the $name button?")
                    .setPositiveButton("Remove") { _, _ -> list.removeAt(i); save() }
                    .setNegativeButton("Cancel", null).show()
            })
            box.addView(row)
        }
    }

    /** Read the TV's apps (network debugging), pick one, name it, add it as a button. */
    private fun chooseTvApp(apps: EditText) {
        val d = prefs.current()
        if (d == null || d.host.isBlank()) { toast("Add the TV first"); return }
        toast("Asking the TV for its apps… (allow on the TV if it asks)")
        val main = android.os.Handler(mainLooper)
        Thread {
            var err: Exception? = null
            val out = try {
                AdbShell(d.host).run("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER")
            } catch (e: Exception) { DebugLog.add("ADB", "read TV apps FAILED: ${e.message}"); err = e; null }
            main.post {
                if (isFinishing) return@post
                if (out == null) {
                    if (err is AdbShell.NotAllowed) AlertDialog.Builder(this).setTitle("Not allowed yet")
                        .setMessage(AdbShell.NOT_ALLOWED_HELP).setPositiveButton("OK", null).show()
                    else toast("Couldn't reach the TV: is its network debugging on?")
                    return@post
                }
                val pkgs = Regex("""^\s+([A-Za-z0-9_.]+)/""", RegexOption.MULTILINE).findAll(out).map { it.groupValues[1] }.toSortedSet()
                val have = prefs.appList().map { it.second }.toSet()
                val items = pkgs.map { it to AppNames.guess(it) }.sortedBy { it.second.lowercase() }
                AlertDialog.Builder(this).setTitle("Apps on the TV")
                    .setItems(items.map { (pkg, name) -> (if (pkg in have) "✓ " else "") + "$name\n   $pkg" }.toTypedArray()) { _, i ->
                        val (pkg, name) = items[i]
                        val nameBox = EditText(this).apply { setText(name); setSingleLine(); setSelection(text.length) }
                        AlertDialog.Builder(this).setTitle("Button name").setMessage(pkg)
                            .setView(LinearLayout(this).apply { setPadding(24.dp(), 0, 24.dp(), 0); addView(nameBox,
                                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) })
                            .setPositiveButton("Add button") { _, _ ->
                                val n = nameBox.text.toString().replace("=", "").trim().ifBlank { name }
                                val text = apps.text.toString().trimEnd()
                                apps.setText(if (text.isEmpty()) "$n = $pkg" else "$text\n$n = $pkg")
                                prefs.apps = apps.text.toString(); appOrder(); toast("Added $n")
                            }
                            .setNegativeButton("Cancel", null).show()
                    }
                    .setNegativeButton("Close", null).show()
            }
        }.start()
    }

    private fun build() {
        button("⚙ Open the TV's own settings") {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_SEND_KEY, android.view.KeyEvent.KEYCODE_SETTINGS)); finish()
        }
        button("📊 Statistics: what's been watched") { startActivity(Intent(this, StatsActivity::class.java)) }
        heading("Your name")
        note("Shown on the remote, and to anyone else using HA Remote with the same TV. " +
            "Each phone leaves a small name card on the TV (in its temporary folder) while the remote is open; " +
            "this needs the TV's network debugging.")
        val nr = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val name = EditText(this).apply {
            setText(if (prefs.userNameSet) prefs.userName else ""); hint = prefs.defaultUserName(); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        nr.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        button("Save name", nr) { prefs.userName = name.text.toString(); toast("Name: ${prefs.userName}") }
        body.addView(nr)

        heading("Devices")
        note("Android TV / Google TV sets (TCL, Sony, Philips, Hisense…) are controlled straight over Wi-Fi once paired. " +
            "If the Wi-Fi link is down, the remote goes through Home Assistant when a remote entity is set.")
        devicesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(devicesBox)
        showDevices()
        val r = LinearLayout(this)
        button("Find TVs on Wi-Fi", r) { find() }
        button("Add by address", r) { editDevice(Device(UUID.randomUUID().toString(), "TV")) }
        body.addView(r)

        heading("Home Assistant (optional)")
        note("Used when the Wi-Fi link to the TV is down, for \"now playing\", and later for other devices. " +
            "Token: in Home Assistant, your profile → Security → Long-lived access tokens.")
        val url = field("https://homeassistant.local:8123", prefs.serverUrl, InputType.TYPE_TEXT_VARIATION_URI)
        val tok = field("Long-lived access token", if (prefs.token.isBlank()) "" else TOKEN_KEPT,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        haStatus = note(if (prefs.haConfigured) "Connecting…" else "Not set up")
        button("Save Home Assistant") {
            prefs.serverUrl = url.text.toString()
            val t = tok.text.toString().trim()
            if (t != TOKEN_KEPT) prefs.token = t
            startHa()
        }

        heading("App buttons")
        note("They show in this order on the remote. ▲ ▼ to move, ✕ to remove.")
        val order = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(order)
        note("Or edit as text, one per line: Name = app package, or Name = link.")
        val apps = EditText(this).apply {
            setText(prefs.apps); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isSingleLine = false; minLines = 4; gravity = Gravity.TOP
        }
        body.addView(apps)
        appOrder = { showAppOrder(order, apps) }
        appOrder()
        button("Choose from the TV…") { chooseTvApp(apps) }
        val ar = LinearLayout(this)
        button("Save app buttons", ar) { prefs.apps = apps.text.toString(); appOrder(); toast("Saved") }
        button("Back to the usual list", ar) { prefs.apps = Prefs.DEFAULT_APPS; apps.setText(prefs.apps); appOrder() }
        body.addView(ar)

        heading("Options")
        body.addView(CheckBox(this).apply {
            text = "Phone volume buttons change the TV volume"; isChecked = prefs.volumeKeys
            setOnCheckedChangeListener { _, b -> prefs.volumeKeys = b }
        })
        body.addView(CheckBox(this).apply {
            text = "Vibrate on key press"; isChecked = prefs.vibrate
            setOnCheckedChangeListener { _, b -> prefs.vibrate = b }
        })
        if (IrBlaster.available(this)) {
            body.addView(CheckBox(this).apply {
                text = "Beep when a key goes out by IR"; isChecked = prefs.irBeep
                setOnCheckedChangeListener { _, b -> prefs.irBeep = b; IrBlaster.beep = b }
            })
            note("IR: buzz when a key goes out (tap one to feel it)")
            val bz = android.widget.RadioGroup(this)
            for ((ms, label) in listOf(0 to "No buzz (the IR flash still shows)", 150 to "Short",
                                       400 to "Long (usual)", 600 to "Very long")) {
                bz.addView(android.widget.RadioButton(this).apply {
                    id = View.generateViewId(); text = label; isChecked = prefs.irBuzzMs == ms
                    setOnCheckedChangeListener { _, on ->
                        if (on) { prefs.irBuzzMs = ms; if (ms > 0) buzzFor(ms) }
                    }
                })
            }
            body.addView(bz)
            note("IR: each key press is sent")
            val g = android.widget.RadioGroup(this)
            for ((n, label) in listOf(1 to "Once: quickest, may be missed now and then",
                                      2 to "Twice: like the device's own remote (usual)",
                                      3 to "Three times: surest, but a key may act twice")) {
                g.addView(android.widget.RadioButton(this).apply {
                    id = View.generateViewId(); text = label; isChecked = prefs.irBursts == n
                    setOnCheckedChangeListener { _, on -> if (on) { prefs.irBursts = n; IrBlaster.bursts = n } }
                })
            }
            body.addView(g)
        }

        heading("About")
        val ir = (getSystemService(CONSUMER_IR_SERVICE) as? ConsumerIrManager)?.hasIrEmitter() == true
        note("HA Remote ${BuildConfig.VERSION_NAME} (built ${BuildConfig.BUILD_TIME})\n" +
            "This phone ${if (ir) "has an IR blaster: hold an input in the Input list to work the device on it by IR" else "has no IR blaster"}.\n" +
            "Debug log: ${DebugLog.where}")
        body.addView(CheckBox(this).apply {
            text = "Check for updates by itself (once a day, about 30 min after first use) and ask before installing"; isChecked = prefs.autoUpdate
            setOnCheckedChangeListener { _, b -> prefs.autoUpdate = b; if (b) { prefs.nextUpdateCheck = 0L; prefs.checkedDay = "" } }
        })
        val upd = note("")
        val ur = LinearLayout(this)
        button("Check for update", ur) { checkUpdate(upd) }
        button("GitHub page", ur) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Updater.PAGE))) }
        body.addView(ur)
    }

    private fun buzzFor(ms: Int) = try {
        getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
            ?.vibrate(android.os.VibrationEffect.createOneShot(ms.toLong(), android.os.VibrationEffect.DEFAULT_AMPLITUDE))
    } catch (_: Exception) {}

    private fun showDevices() {
        devicesBox.removeAllViews()
        val list = prefs.devices
        if (list.isEmpty()) note("No devices yet.", devicesBox)
        for (d in list) {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 6.dp(), 0, 6.dp()) }
            val t = TextView(this).apply {
                textSize = 16f
                text = "${d.name}\n" + listOfNotNull(
                    d.host.takeIf { it.isNotBlank() }?.let { "$it · " + if (d.paired) "paired" else "NOT paired" },
                    d.haRemote.takeIf { it.isNotBlank() }?.let { "HA $it" },
                ).joinToString("\n").ifBlank { "no address, no HA entity" }
            }
            row.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            button("Edit", row) { editDevice(d) }
            if (d.host.isNotBlank()) button(if (d.paired) "Pair again" else "Pair", row) { pair(d) }
            devicesBox.addView(row)
        }
    }

    // ---------------------------------------------------------------- devices

    private fun find() {
        val found = ArrayList<Pair<String, String>>()
        val dlg = AlertDialog.Builder(this).setTitle("Looking for TVs…")
            .setMessage("TVs must be switched on and on the same Wi-Fi.")
            .setNegativeButton("Stop") { _, _ -> discovery?.stop() }.create()
        dlg.show()
        discovery = Discovery(this, { name, addr ->
            found.add(name to addr)
            dlg.setMessage(found.joinToString("\n") { "${it.first}  (${it.second})" })
        }, {
            if (!dlg.isShowing) return@Discovery
            dlg.dismiss()
            if (found.isEmpty()) { toast("No TV found. Use \"Add by address\" (the TV's IP address)."); return@Discovery }
            val known = prefs.devices.map { it.host }.toSet()
            val labels = found.map { (n, a) -> "$n  ($a)" + if (a in known) " – already added" else "" }.toTypedArray()
            AlertDialog.Builder(this).setTitle("Add which TV?").setItems(labels) { _, i ->
                val (n, a) = found[i]
                val d = prefs.devices.firstOrNull { it.host == a } ?: Device(UUID.randomUUID().toString(), n, host = a).also {
                    autoLinkHa(it); prefs.saveDevice(it)
                    if (prefs.devices.size == 1) prefs.currentDevice = it.id
                }
                showDevices()
                pair(d)
            }.show()
        }).also { it.start() }
    }

    /** If HA has exactly one TV remote / media player, use it. */
    private fun autoLinkHa(d: Device) {
        states.keys.filter { it.startsWith("remote.") }.singleOrNull()?.let { d.haRemote = it }
    }

    private fun editDevice(d: Device) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20.dp(), 8.dp(), 20.dp(), 0) }
        note("Name", box); val name = field("Living room TV", d.name, parent = box)
        note("Wi-Fi address of the TV (for direct control)", box); val host = field("192.168.1.50", d.host, parent = box)
        note("Home Assistant remote entity (fallback)", box); val rem = field("remote.tv", d.haRemote, parent = box)
        if (states.isNotEmpty()) button("Choose from Home Assistant", box) { pick("remote.", rem) }
        note("Home Assistant media player (for \"now playing\")", box); val med = field("media_player.tv", d.haMedia, parent = box)
        if (states.isNotEmpty()) button("Choose from Home Assistant", box) { pick("media_player.", med) }
        AlertDialog.Builder(this).setTitle(d.name).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val newHost = host.text.toString().trim()
                if (newHost != d.host) d.fingerprint = ""            // a new address needs pairing again
                d.name = name.text.toString().trim().ifBlank { "TV" }
                d.host = newHost
                d.haRemote = rem.text.toString().trim()
                d.haMedia = med.text.toString().trim()
                prefs.saveDevice(d)
                if (prefs.devices.size == 1) prefs.currentDevice = d.id
                showDevices()
                if (d.host.isNotBlank() && !d.paired) pair(d)
            }
            .setNeutralButton("Delete") { _, _ ->
                AlertDialog.Builder(this).setMessage("Delete ${d.name}?")
                    .setPositiveButton("Delete") { _, _ -> prefs.deleteDevice(d.id); showDevices() }
                    .setNegativeButton("Keep", null).show()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun pick(prefix: String, into: EditText) {
        val ids = states.keys.filter { it.startsWith(prefix) }.sorted()
        if (ids.isEmpty()) { toast("Home Assistant has no $prefix entities"); return }
        val labels = ids.map { "${states[it]?.name}  ($it)" }.toTypedArray()
        AlertDialog.Builder(this).setItems(labels) { _, i -> into.setText(ids[i]) }.show()
    }

    /** Ask the TV for a code, let the user type it, remember the TV. */
    private fun pair(d: Device) {
        pairing?.cancel()
        // Give this phone a certificate of its own (see AtvTls.makeUnique), unless that would
        // break another TV it is paired with.
        if (prefs.devices.none { it.paired && it.id != d.id }) AtvTls.makeUnique(prefs.installId)
        val wait = AlertDialog.Builder(this).setTitle("Pairing with ${d.name}")
            .setMessage("Asking the TV… (it must be switched on)")
            .setNegativeButton("Cancel") { _, _ -> pairing?.cancel() }.show()
        var codeDlg: AlertDialog? = null
        val p = AtvPairing(d.host, onCode = {
            wait.dismiss()
            val edit = EditText(this).apply {
                hint = "Code on the TV"; isSingleLine = true; textSize = 24f; gravity = Gravity.CENTER
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                filters = arrayOf(InputFilter.LengthFilter(6), InputFilter.AllCaps())
            }
            codeDlg = AlertDialog.Builder(this).setTitle("Type the code shown on the TV")
                .setView(LinearLayout(this).apply { setPadding(24.dp(), 8.dp(), 24.dp(), 0); addView(edit, LinearLayout.LayoutParams(-1, -2)) })
                .setPositiveButton("Pair", null)
                .setNegativeButton("Cancel") { _, _ -> pairing?.cancel() }
                .create().also { dlg ->
                    dlg.setOnShowListener {
                        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { pairing?.submit(edit.text.toString()) }
                    }
                    dlg.show()
                }
        }, onDone = { fp, err ->
            when {
                fp != null -> {
                    codeDlg?.dismiss(); wait.dismiss()
                    d.fingerprint = fp
                    prefs.saveDevice(d)
                    prefs.currentDevice = d.id
                    showDevices()
                    toast("Paired with ${d.name}")
                }
                err != null && err.startsWith("fatal:") -> {
                    codeDlg?.dismiss(); wait.dismiss()
                    AlertDialog.Builder(this).setTitle("Pairing didn't work").setMessage(err.removePrefix("fatal:") +
                        "\n\nCheck the TV is on and the address is right, then try again.").setPositiveButton("OK", null).show()
                }
                err != null -> toast(err)
            }
        })
        pairing = p
        p.start()
    }

    // ---------------------------------------------------------------- HA

    private fun startHa() {
        ha?.stop(); ha = null
        states.clear()
        if (!prefs.haConfigured) { if (::haStatus.isInitialized) haStatus.text = "Not set up"; return }
        ha = HaClient(prefs.serverUrl, prefs.token, this).also { it.start() }
    }

    override fun onConnection(status: HaClient.Status, detail: String) {
        haStatus.text = when (status) {
            HaClient.Status.CONNECTED -> "Connected"
            HaClient.Status.CONNECTING -> "Connecting…"
            HaClient.Status.AUTH_FAILED -> "Token refused: $detail"
            HaClient.Status.DISCONNECTED -> "Not connected: $detail"
        }
    }

    override fun onAllStates(states: Map<String, EntityState>) {
        this.states.clear(); this.states.putAll(states)
        val tvs = states.keys.count { it.startsWith("remote.") }
        haStatus.text = "Connected · $tvs remote entit${if (tvs == 1) "y" else "ies"}"
    }

    override fun onStateChanged(state: EntityState) { states[state.entityId] = state }

    // ---------------------------------------------------------------- update

    private fun checkUpdate(out: TextView) {
        out.text = "Checking…"
        Updater.latest { rel, err ->
            if (rel == null) { out.text = "Couldn't check: $err"; return@latest }
            if (!Updater.newer(rel.version, BuildConfig.VERSION_NAME)) { out.text = "Up to date (latest is ${rel.version})"; return@latest }
            out.text = "Version ${rel.version} is out."
            AlertDialog.Builder(this).setTitle("Update to ${rel.version}?").setMessage(rel.notes.take(1500))
                .setPositiveButton("Update") { _, _ ->
                    if (!Updater.canInstall(this)) return@setPositiveButton
                    Updater.install(this, rel, { pct -> out.text = "Downloading… $pct %" }) { e ->
                        out.text = e?.let { "Update failed: $it" } ?: "Installing…"
                    }
                }.setNegativeButton("Later", null).show()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        private const val TOKEN_KEPT = "••••••••"
        /** Result extra: a key code for the remote screen to send to the TV on return. */
        const val EXTRA_SEND_KEY = "send_key"
    }
}
