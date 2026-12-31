package com.manytwo.haremote

import android.view.KeyEvent
import org.json.JSONObject

/**
 * Sends the remote's commands to the current device by the best route that works now:
 * Wi-Fi direct to the TV if it is paired and reachable, else Home Assistant.
 * (Phone IR and a computer helper over Wi-Fi are further routes, per TV input.)
 */
class Controller(private val prefs: Prefs, private val ui: Ui) : AtvRemote.Listener, HaClient.Listener {

    /** What the screen needs to hear about. All on the main thread. */
    interface Ui {
        fun onRoute(route: Route, detail: String)
        /** The status strip: [main] = app or input, [detail] = what's playing · volume. */
        fun onSummary(main: String, detail: String)
        /** Who is connected to the TV: this phone first. */
        fun onUsers(users: List<TvUser>)
        fun onPower(on: Boolean?)
        fun onVolume(level: Int, max: Int, muted: Boolean)
        fun onTextField(text: String, label: String, wantsTyping: Boolean)
        /** A short message for the user (shown in the bubble). */
        fun onMessage(text: String)
    }

    /** An input the TV has: [label] for the list; switch with [input]. */
    class TvInput(val label: String, val command: String, val id: String = "")

    var device: Device? = null
        private set
    private var atv: AtvRemote? = null
    /** Network debugging on the TV (ADB): opens any app and switches inputs, where the remote link can't. */
    private var adb: AdbShell? = null
    private val adbWork = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var ha: HaClient? = null
    private var haUp = false
    private var atvDetail = ""
    private val states = HashMap<String, EntityState>()
    private var atvApp = ""
    private var power: Boolean? = null
    private var volLevel = -1; private var volMax = 0; private var muted = false
    /** Last status read through network debugging. */
    var status = TvStatus(); private set
    private var inputsCache: List<TvInput>? = null
    var users: List<TvUser> = emptyList(); private set
    private var startedAt = 0L
    private var lastAction = ""; private var lastActionAt = 0L
    /** Actions since the last one written to the TV's shared log. */
    private var actionCount = 0
    private var lastMerge = 0L
    private var inputLogged = ""; private var inputToLog = ""
    /** Polls of an older [start] are ignored. */
    private var gen = 0
    private val hostNames = java.util.concurrent.ConcurrentHashMap<String, String>()

    val route: Route
        get() = when {
            atv?.connected == true -> Route.DIRECT
            haUp && device?.haRemote?.isNotBlank() == true -> Route.HA
            else -> Route.NONE
        }

    /** Start talking to [d] (and to HA, if set up). */
    fun start(d: Device?) {
        stop()
        device = d
        atvApp = ""; power = null; volLevel = -1; status = TvStatus(); inputsCache = null
        lastMerge = 0L; inputLogged = ""; inputToLog = ""; notAllowedShown = false
        startedAt = System.currentTimeMillis()
        users = emptyList()
        adb = if (d != null && d.host.isNotBlank()) AdbShell(d.host).also {
            it.onAllowNeeded = { main.post {
                // The TV can't show its "Allow?" box while it's off: say so only once it's on.
                if (power == false) DebugLog.add("ADB", "TV is off: not asking to allow this phone now")
                else ui.onMessage("On the TV: tick \"Always allow\", then Allow.\nNo box? Go to the TV's home screen.")
            } }
        } else null
        if (d != null && d.paired) atv = AtvRemote(d.host, d.fingerprint, this).also { it.start() }
        else atvDetail = if (d == null) "No device: add one in Settings" else "Not paired: pair it in Settings"
        if (prefs.haConfigured) ha = HaClient(prefs.serverUrl, prefs.token, this).also { it.start() }
        report()
        val g = ++gen
        if (adb != null) main.post { poll(g) }
        summary()
    }

    fun stop() {
        gen++
        main.removeCallbacksAndMessages(POLL)
        adb?.let { a -> val id = prefs.installId; adbWork.execute { try { a.run(TvWatch.removeScript(id)) } catch (_: Exception) {} } }
        adb = null
        atv?.stop(); atv = null
        ha?.stop(); ha = null
        haUp = false
    }

    /** The phone came back on a network: retry at once. */
    fun networkBack() { ha?.reconnectNow("network back") }

    // ---- commands ----

    /** [direction]: AtvRemote.SHORT, START_LONG or END_LONG. Returns false if nothing could take it. */
    fun key(code: Int, direction: Int = AtvRemote.SHORT): Boolean {
        val d = device ?: return false
        pcTarget()?.let { _ -> PcLink.keyName(code)?.let { k ->
            // A computer on this input: the key goes to it as a keyboard key.
            if (direction != AtvRemote.END_LONG) { did("${keyName(code)} (computer)"); PcLink.tap(k) }
            return true
        } }
        irTarget()?.let { set -> irButton(set, code)?.let { b ->
            // The player gets the key by IR; a held key is sent once (IR has no "hold").
            if (direction != AtvRemote.END_LONG) { did("${keyName(code)} (IR)"); IrBlaster.send(prefs.appContext, set, b) }
            return true
        } }
        if (direction != AtvRemote.END_LONG) did(keyName(code))
        return when (route) {
            Route.DIRECT -> { atv?.key(code, direction); true }
            Route.HA -> {
                if (direction == AtvRemote.END_LONG) return true      // HA has no "hold": the start counts as a press
                val name = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
                DebugLog.add("KEY", "$name via HA ${d.haRemote}")
                ha?.callService("remote", "send_command", d.haRemote, JSONObject().put("command", name)) == true
            }
            Route.NONE -> false
        }
    }

    // ---- IR: a device on one of the TV's inputs, through this phone's IR blaster ----

    private val irAvailable by lazy { IrBlaster.available(prefs.appContext).also { IrBlaster.beep = prefs.irBeep; IrBlaster.bursts = prefs.irBursts } }
    /** Play/pause is one key on the remote but two on the player: alternate, starting with pause. */
    private var irPlayNext = false

    /**
     * The IR code set of the device on the input the TV is showing, or null: no blaster, TV off,
     * not on an input, or that input has no IR device set (hold it in the Input list).
     */
    fun irTarget(): IrBlaster.CodeSet? {
        if (!irAvailable || power == false) return null
        val d = device ?: return null
        if (frontApp !in LIVE_TV_APPS) return null
        val id = status.inputId.ifEmpty { return null }
        val i = inputsCache?.firstOrNull { it.id == id } ?: return null
        return IrBlaster.set(prefs.inputNote(d.id, i.label).ir)
    }

    private fun irButton(set: IrBlaster.CodeSet, code: Int): IrBlaster.Button? {
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            val k = if (irPlayNext) KeyEvent.KEYCODE_MEDIA_PLAY else KeyEvent.KEYCODE_MEDIA_PAUSE
            irPlayNext = !irPlayNext
            return set.keys[k]
        }
        return set.keys[code]
    }

    /** Send one of the IR device's other buttons (power, eject, disc menu…). */
    fun irSend(set: IrBlaster.CodeSet, b: IrBlaster.Button): Boolean {
        did("${b.label} (IR)")
        return IrBlaster.send(prefs.appContext, set, b)
    }

    /** True if this phone has an IR blaster. */
    val hasIr: Boolean get() = irAvailable.also { IrBlaster.beep = prefs.irBeep; IrBlaster.bursts = prefs.irBursts }

    /**
     * True when the TV shows an outside input (HDMI, AV…). There the TV's channel keys step
     * through its inputs, which is never what you want from the remote's CH keys.
     */
    val onExternalInput: Boolean get() {
        if (frontApp !in LIVE_TV_APPS) return false
        val id = status.inputId.ifEmpty { return false }
        val i = inputsCache?.firstOrNull { it.id == id } ?: return false
        return !i.label.startsWith("TV")
    }

    /** Typing needs the direct link (HA's TV integration can't type into the TV). */
    val canType get() = route == Route.DIRECT || pcTarget()?.let { PcLink.on(it) } == true

    /** Type [t] at the TV's cursor. */
    fun text(t: String) {
        did("typed")
        if (pcTarget() != null) PcLink.type(t) else atv?.text(t)
    }

    /** The input the TV is showing, if it says (only while network debugging works). */
    private fun currentInput(): TvInput? {
        if (frontApp !in LIVE_TV_APPS) return null
        val id = status.inputId.ifEmpty { return null }
        return inputsCache?.firstOrNull { it.id == id }
    }

    /**
     * Address of the computer on the input the TV is showing (set by holding the input in the
     * Input list), or null. The phone is its keyboard and touchpad there.
     */
    fun pcTarget(): String? {
        if (power == false) return null
        val d = device ?: return null
        val i = currentInput() ?: return null
        return prefs.inputNote(d.id, i.label).pc.ifBlank { null }
    }

    private fun did(what: String) { lastAction = what; lastActionAt = System.currentTimeMillis(); actionCount++ }

    private fun keyName(code: Int) = when (code) {
        KeyEvent.KEYCODE_VOLUME_UP -> "volume up"; KeyEvent.KEYCODE_VOLUME_DOWN -> "volume down"
        KeyEvent.KEYCODE_VOLUME_MUTE -> "mute"; KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "play / pause"
        KeyEvent.KEYCODE_DPAD_CENTER -> "OK"; KeyEvent.KEYCODE_POWER -> "power"
        else -> KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_").removePrefix("DPAD_").replace('_', ' ').lowercase()
    }

    /** Run [cmd] on the TV through network debugging, then [done] (on the main thread) with its output or null. */
    private fun adbRun(cmd: String, what: String, done: (String?) -> Unit = {}) {
        val a = adb ?: return done(null)
        adbWork.execute {
            val r = try { a.run(cmd) } catch (e: Exception) {
                DebugLog.add("ADB", "$what FAILED: ${e.javaClass.simpleName}: ${e.message}")
                if (e is AdbShell.NotAllowed) notAllowed()
                null
            }
            main.post { done(r) }
        }
    }

    /**
     * Open an app: a web link goes over the remote link (or HA); a package name goes through the
     * TV's network debugging, which can open any app (the remote link only takes links on some TVs).
     */
    fun launch(app: String): Boolean {
        val d = device ?: return false
        did("opened " + if (app.contains("://")) app.substringAfter("://").substringBefore('/') else AppNames.guess(app))
        if (!app.contains("://") && adb != null) {
            DebugLog.add("APP", "open $app via network debugging")
            adbRun("monkey -p '$app' -c android.intent.category.LEANBACK_LAUNCHER 1", "open $app") { out ->
                when {
                    out == null -> if (!notAllowedShown) ui.onMessage("Couldn't reach the TV: is its network debugging on?")
                    out.contains("No activities found") -> ui.onMessage("That app isn't on the TV")
                }
            }
            return true
        }
        return when (route) {
            Route.DIRECT -> { atv?.launch(app); true }
            Route.HA -> ha?.callService("remote", "turn_on", d.haRemote, JSONObject().put("activity", app)) == true
            Route.NONE -> false
        }
    }

    /** The TV's inputs, read from the TV (HDMI 1-4, AV, aerial…), sorted for a list. */
    fun inputs(done: (List<TvInput>?) -> Unit) {
        adbRun("dumpsys tv_input", "read inputs") { out ->
            val l = out?.let { parseInputs(it) }
            if (!l.isNullOrEmpty()) inputsCache = l
            done(l)
        }
    }

    fun switchInput(i: TvInput) {
        DebugLog.add("KEY", "input ${i.label} via network debugging")
        did("switched to ${i.label}")
        adbRun(i.command, "switch to ${i.label}") { if (it == null) ui.onMessage("Couldn't switch input") }
    }

    // ---- AtvRemote.Listener ----

    override fun onAtvState(connected: Boolean, detail: String) {
        atvDetail = detail
        report()
    }
    override fun onAtvPower(on: Boolean) { power = on; ui.onPower(on); summary() }

    /**
     * The TV's remote service keeps refusing us while the TV is up: on TCL it can hang until the
     * TV restarts. Restart just that service through network debugging (tested 30 Dec 2026: the
     * TV starts it again by itself within ~10 s; the start command is a backup), then retry.
     */
    override fun onAtvStuck(tries: Int, forMs: Long) {
        if (adb == null) return
        if (power == false) { DebugLog.add("ATV", "remote link down but the TV is off: no repair needed"); return }
        DebugLog.add("ATV", "remote service not answering for ${forMs / 1000} s ($tries tries): restarting it via network debugging")
        adbRun("am force-stop $TV_REMOTE_PKG; sleep 2; am start-foreground-service -a com.android.athome.START_SERVICE -n $TV_REMOTE_PKG/.RemoteService",
            "restart the TV's remote service") { out ->
            if (out == null) return@adbRun     // TV off or no network debugging: logged by adbRun
            DebugLog.add("ATV", "TV remote service restarted: ${out.trim().take(160)}")
            ui.onMessage("The TV's remote service had stopped: restarted it")
            main.postDelayed({ atv?.retrySoon() }, 4_000)
        }
    }
    override fun onAtvVolume(level: Int, max: Int, muted: Boolean) {
        volLevel = level; volMax = max; this.muted = muted
        ui.onVolume(level, max, muted); summary()
    }
    override fun onAtvApp(packageName: String) {
        if (packageName != atvApp) DebugLog.add("ATV", "TV app now: $packageName")
        atvApp = packageName; nowPlaying()
    }
    override fun onAtvTextField(text: String, label: String, wantsTyping: Boolean) = ui.onTextField(text, label, wantsTyping)

    // ---- HaClient.Listener ----

    override fun onConnection(status: HaClient.Status, detail: String) {
        haUp = status == HaClient.Status.CONNECTED
        report()
    }

    override fun onAllStates(states: Map<String, EntityState>) {
        this.states.clear(); this.states.putAll(states)
        nowPlaying(); report()
    }

    override fun onStateChanged(state: EntityState) {
        states[state.entityId] = state
        val d = device ?: return
        if (state.entityId == d.haMedia || state.entityId == d.haRemote) { nowPlaying(); report() }
    }

    private fun nowPlaying() {
        summary()
        val r = device?.haRemote?.let { states[it] }
        if (atv?.connected != true && r != null && !r.isUnavailable) { power = r.state == "on"; ui.onPower(power) }
    }

    /** The app in front: from network debugging, else the remote link, else Home Assistant. */
    val frontApp: String get() = status.app.ifEmpty { atvApp }

    /** "HDMI 1 (DVD)" for the input on screen, if the TV says. */
    fun inputLabel(): String {
        val id = status.inputId.ifEmpty { return "" }
        val i = inputsCache?.firstOrNull { it.id == id } ?: return ""
        val n = device?.let { prefs.inputNote(it.id, i.label).name }.orEmpty()
        return if (n.isBlank()) i.label else "${i.label} ($n)"
    }

    fun appLabel(): String {
        val app = frontApp
        val m = device?.haMedia?.let { states[it] }
        return when {
            power == false -> "TV is off"
            app.isEmpty() -> m?.attrs?.optString("app_name")?.takeIf { it.isNotBlank() } ?: ""
            app in LIVE_TV_APPS -> inputLabel().ifEmpty { "Live TV / inputs" }
            else -> AppNames.guess(app)
        }
    }

    /** "▶ Title" or "❚❚ Title", from the TV, else from Home Assistant. */
    fun playingLabel(): String {
        val s = status
        val sym = when (s.playState) { 3 -> "▶"; 2 -> "❚❚"; 6 -> "⋯"; 1 -> "■"; else -> "" }
        if (sym.isNotEmpty()) {
            val who = if (s.mediaApp.isNotEmpty() && s.mediaApp != frontApp) " (${AppNames.guess(s.mediaApp)})" else ""
            return "$sym " + s.title.ifEmpty { when (s.playState) { 3 -> "Playing"; 2 -> "Paused"; 6 -> "Loading"; else -> "Stopped" } } + who
        }
        val m = device?.haMedia?.let { states[it] }
        if (m != null && !m.isUnavailable && m.state != "off") {
            val t = m.attrs.optString("media_title")
            if (t.isNotBlank()) return (if (m.state == "playing") "▶ " else if (m.state == "paused") "❚❚ " else "") + t
        }
        return ""
    }

    fun volumeLabel() = when {
        volLevel < 0 -> ""
        muted -> "🔇 muted"
        else -> "🔊 $volLevel"
    }

    /** Redraw the status strip (e.g. the link to a computer came up). */
    fun refresh() = summary()

    private fun summary() {
        val ir = irTarget()?.let { "IR → ${it.name}" }
            ?: pcTarget()?.let { "⌨ " + when (PcLink.state.takeIf { _ -> PcLink.host == it }) {
                PcLink.State.ON -> "keyboard & mouse"
                PcLink.State.PAIR -> "computer: needs pairing"
                PcLink.State.FAILED -> "computer: no answer"
                else -> "connecting…"
            } }
            ?: ""
        val parts = if (power == false) emptyList() else listOf(ir, playingLabel(), volumeLabel()).filter { it.isNotEmpty() }
        ui.onSummary(appLabel(), parts.joinToString("  ·  "))
    }

    /** Details for the info panel: label → value. */
    fun details(): List<Pair<String, String>> {
        val d = device
        val out = ArrayList<Pair<String, String>>()
        val app = frontApp
        if (app.isNotEmpty()) out += "App" to "${AppNames.guess(app)}\n$app"
        inputLabel().takeIf { it.isNotEmpty() }?.let { out += "Input" to it }
        out += "Playing" to playingLabel().ifEmpty { "nothing reported (some apps don't say)" }
        if (volLevel >= 0) out += "Volume" to (if (muted) "muted ($volLevel" else "$volLevel") + (if (volMax > 0) " of $volMax" else "") + if (muted) ")" else ""
        out += "Power" to when (power) { true -> "on"; false -> "off (standby)"; null -> "not known" }
        if (d != null) out += "Address" to d.host
        out += "Link" to route.label + if (adb != null && status.app.isNotEmpty()) " + network debugging" else ""
        return out
    }

    /** One-off facts about the TV: model, Android, time since switched on, picture size, app version. */
    fun tvInfo(done: (List<Pair<String, String>>) -> Unit) {
        val app = frontApp.replace(Regex("""[^\w.]"""), "")
        adbRun("getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.release; " +
            "cut -d' ' -f1 /proc/uptime; wm size; " + (if (app.isNotEmpty()) "dumpsys package $app 2>/dev/null | grep -m1 versionName" else "echo"),
            "read TV info") { out ->
            val l = out?.lines()?.map { it.trim() } ?: return@adbRun done(emptyList())
            val r = ArrayList<Pair<String, String>>()
            r += "TV" to "${l.getOrElse(0) { "" }} ${l.getOrElse(1) { "" }} · Android ${l.getOrElse(2) { "?" }}"
            l.getOrNull(3)?.toDoubleOrNull()?.let { r += "Running for" to ago(it.toLong()) + " (since last restart)" }
            l.getOrNull(4)?.substringAfter(": ", "")?.takeIf { it.isNotEmpty() }?.let { r += "Screen" to it.replace("x", " × ") }
            l.getOrNull(5)?.substringAfter("versionName=", "")?.takeIf { it.isNotEmpty() }?.let { r += "App version" to it }
            done(r)
        }
    }

    /**
     * Restart the TV, as its own Settings → Restart does (a clean shutdown, then start).
     * [done] gets true if the TV took it. The link drops while it restarts.
     */
    fun restartTv(done: (Boolean) -> Unit) {
        val a = adb ?: return done(false)
        did("restarted the TV")
        DebugLog.add("ADB", "restart the TV")
        adbWork.execute {
            val ok = try {
                val out = a.run("svc power reboot 2>&1")
                if (out.contains("Error", true) || out.contains("denied", true) || out.contains("Exception")) {
                    DebugLog.add("ADB", "svc power reboot refused (${out.trim().take(120)}); trying adb reboot")
                    try { a.service("reboot:"); true } catch (_: java.io.IOException) { true }
                } else true
            } catch (e: java.io.IOException) {
                true        // the TV closed the link because it is going down
            } catch (e: Exception) { DebugLog.add("ADB", "restart FAILED: $e"); false }
            main.post { done(ok) }
        }
    }

    /** A picture of the TV screen (protected video comes out black). */
    fun screenshot(done: (android.graphics.Bitmap?) -> Unit) {
        val a = adb ?: return done(null)
        adbWork.execute {
            val bmp = try {
                val b = a.bytes("screencap -p")
                android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)
            } catch (e: Exception) { DebugLog.add("ADB", "screenshot FAILED: $e"); null }
            main.post { done(bmp) }
        }
    }

    // ---- status poll ----

    private fun myCard(): TvWatch.Card {
        val now = System.currentTimeMillis()
        return TvWatch.Card(prefs.installId, prefs.userName, "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
            android.os.Build.VERSION.RELEASE, BuildConfig.VERSION_NAME, route.label, adb?.localIp.orEmpty(),
            (now - startedAt) / 1000, lastAction, if (lastActionAt == 0L) -1 else (now - lastActionAt) / 1000)
    }

    /** Said once per start, not on every poll. */
    @Volatile private var notAllowedShown = false
    private fun notAllowed() {
        main.post {
            if (notAllowedShown || power == false) return@post     // off: tell them once it's on
            notAllowedShown = true
            ui.onMessage(AdbShell.NOT_ALLOWED_HELP)
        }
    }

    private fun poll(g: Int) {
        if (g != gen) return
        val a = adb ?: return
        val now = System.currentTimeMillis()
        val merge = now - lastMerge > MERGE_MS
        if (merge) lastMerge = now
        val card = myCard()
        val extra = StringBuilder()
        if (actionCount > 0) { extra.append(TvWatch.actionLine(card.name, card.action, maxOf(0, card.actionAgo), actionCount)); actionCount = 0 }
        if (inputToLog.isNotEmpty()) { extra.append(TvWatch.inputLine(inputToLog)); inputLogged = inputToLog; inputToLog = "" }
        val script = TvWatch.script(card, merge, extra.toString())
        adbWork.execute {
            val r = try { TvWatch.parse(a.run(script)) } catch (e: Exception) {
                DebugLog.add("ADB", "status poll failed: ${e.javaClass.simpleName}: ${e.message}")
                if (e is AdbShell.NotAllowed) notAllowed()
                null
            }
            // Names for connected devices that don't run HA Remote (looked up once, off the main thread).
            r?.conns?.keys?.forEach { ip ->
                if (!hostNames.containsKey(ip)) hostNames[ip] = try {
                    java.net.InetAddress.getByName(ip).canonicalHostName.let { h -> if (h == ip) "" else h.substringBefore('.') }
                } catch (_: Exception) { "" }
            }
            main.post {
                if (g != gen) return@post
                if (r != null) took(r, a.localIp)
                main.postAtTime({ poll(g) }, POLL, android.os.SystemClock.uptimeMillis() + if (r != null) POLL_MS else POLL_FAIL_MS)
            }
        }
    }

    private fun took(r: TvWatch.Result, myIp: String) {
        val old = status
        status = r.status
        if (old.app != status.app && status.app.isNotEmpty()) DebugLog.add("TV", "app in front: ${status.app}")
        if (status.app in LIVE_TV_APPS && inputsCache == null && status.inputId.isNotEmpty()) inputs { summary() }
        if (status.app in LIVE_TV_APPS && status.inputId.isNotEmpty() && status.inputId != inputLogged) inputToLog = status.inputId
        // Users: this phone first, then other HA Remote phones, then anything else connected.
        val list = ArrayList<TvUser>()
        val me = prefs.installId
        val myLinks = TvWatch.linkNames(r.conns[myIp].orEmpty() + TvWatch.PORT_ADB)
        val c = myCard()
        list += TvUser(c.name, myIp, true, true, myLinks, c.model, c.android, c.appVersion, route.label, c.sinceSec, c.action, c.actionAgo)
        val seen = hashSetOf(myIp)
        for ((card, _) in r.cards) {
            if (card.id == me || card.ip in seen) continue
            // The card says who; the TV's connection list says how they're connected now.
            seen += card.ip
            list += TvUser(card.name, card.ip, false, true, TvWatch.linkNames(r.conns[card.ip].orEmpty() + TvWatch.PORT_ADB),
                card.model, card.android, card.appVersion, card.route, card.sinceSec, card.action, card.actionAgo)
        }
        for ((ip, ports) in r.conns) {
            if (ip in seen || ip == device?.host) continue
            list += TvUser(hostNames[ip].orEmpty().ifEmpty { ip }, ip, false, false, TvWatch.linkNames(ports))
        }
        users = list
        ui.onUsers(list)
        summary()
    }    private fun report() {
        val r = route
        val detail = when (r) {
            Route.DIRECT -> r.label
            Route.HA -> "${r.label}" + if (device?.paired == true) " (no Wi-Fi link)" else ""
            Route.NONE -> atvDetail.ifBlank { if (prefs.haConfigured) "No link to the TV or Home Assistant" else "No link to the TV" }
        }
        ui.onRoute(r, detail)
    }

    /** Entities Settings can offer. */
    fun haStates(): Map<String, EntityState> = states

    /**
     * True when the TV is showing live TV or an input (the TV's own tuner app), where the channel
     * keys mean something. Unknown app = assume live TV, so the keys keep their usual meaning.
     */
    val onLiveTv: Boolean get() = frontApp.let { it.isEmpty() || it in LIVE_TV_APPS }

    companion object {
        /** Hardware types from TvInputHardwareInfo. */
        fun parseInputs(dump: String): List<TvInput> {
            val hw = HashMap<String, Pair<Int, Int?>>()      // hardware id → (type, hdmi port)
            Regex("""TvInputHardwareInfo \{id=(\d+), type=(\d+)([^}]*)\}""").findAll(dump).forEach { m ->
                val port = Regex("""hdmi_port=(\d+)""").find(m.groupValues[3])?.groupValues?.get(1)?.toInt()
                hw[m.groupValues[1]] = m.groupValues[2].toInt() to port
            }
            val ids = Regex("""TvInputInfo\{id=([^,]+), pkg=""").findAll(dump).map { it.groupValues[1] }.toSet()
            val list = ArrayList<Pair<Int, TvInput>>()     // sort key, input
            for (id in ids) {
                val hwId = Regex("""/HW(\d+)$""").find(id)?.groupValues?.get(1) ?: continue
                val (type, port) = hw[hwId] ?: continue
                val uri = "content://android.media.tv/passthrough/" + android.net.Uri.encode(id)
                val viewCmd = "am start -a android.intent.action.VIEW -d '$uri'"
                when {
                    type == 9 && port != null -> list += port to TvInput("HDMI $port", viewCmd, id)
                    id.contains("passthrough", true) -> list += (100 + type) to TvInput(when (type) {
                        3 -> "AV"; 4 -> "S-Video"; 5 -> "SCART"; 6 -> "Component"; 7 -> "VGA"; 8 -> "DVI"; 10 -> "DisplayPort"
                        else -> "Input $type" }, viewCmd, id)
                    type == 2 -> list += 200 to TvInput("TV (aerial)", viewCmd, id)   // the tuner takes the same command
                }
            }
            val out = list.sortedBy { it.first }.map { it.second }.distinctBy { it.label }.toMutableList()
            out += TvInput("Input menu (the TV's own)", "input keyevent KEYCODE_TV_INPUT")
            return out
        }

        private val POLL = Any()
        private const val POLL_MS = 5_000L
        /** The TV app that runs the Android TV remote service (ports 6466/6467). */
        private const val TV_REMOTE_PKG = "com.google.android.tv.remote.service"
        private const val POLL_FAIL_MS = 30_000L
        /** How often an open remote merges the TV's last 24 hours into the shared history. */
        private const val MERGE_MS = 15 * 60_000L

        /** "3 h 20 min", "5 min", "12 s". */
        fun ago(sec: Long): String = when {
            sec < 60 -> "$sec s"
            sec < 3600 -> "${sec / 60} min"
            sec < 86400 -> "${sec / 3600} h ${(sec % 3600) / 60} min"
            else -> "${sec / 86400} days ${(sec % 86400) / 3600} h"
        }

        /** Apps that show the aerial / inputs on common Android TVs. */
        val LIVE_TV_APPS = setOf("com.tcl.tv", "com.android.tv", "com.google.android.tv", "com.sony.dtv.tvx",
            "com.mediatek.wwtv.tvcenter", "com.hisense.tv.live", "org.droidtv.playtv", "com.xiaomi.mitv.tvplayer")
    }
}
