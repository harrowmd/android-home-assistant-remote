package com.manytwo.haremote

import android.view.KeyEvent
import org.json.JSONObject

/**
 * Sends the remote's commands to the current device by the best route that works now:
 * Wi-Fi direct to the TV if it is paired and reachable, else Home Assistant.
 * (Phone IR and Bluetooth will be added as further routes.)
 */
class Controller(private val prefs: Prefs, private val ui: Ui) : AtvRemote.Listener, HaClient.Listener {

    /** What the screen needs to hear about. All on the main thread. */
    interface Ui {
        fun onRoute(route: Route, detail: String)
        fun onNowPlaying(text: String)
        fun onPower(on: Boolean?)
        fun onVolume(level: Int, max: Int, muted: Boolean)
        fun onTextField(text: String, label: String, wantsTyping: Boolean)
        /** A short message for the user (shown in the bubble). */
        fun onMessage(text: String)
    }

    /** An input the TV has: [label] for the list; switch with [input]. */
    class TvInput(val label: String, val command: String)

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
        atvApp = ""
        adb = if (d != null && d.host.isNotBlank()) AdbShell(d.host).also {
            it.onAllowNeeded = { main.post { ui.onMessage("On the TV: tick \"Always allow\", then Allow") } }
        } else null
        if (d != null && d.paired) atv = AtvRemote(d.host, d.fingerprint, this).also { it.start() }
        else atvDetail = if (d == null) "No device: add one in Settings" else "Not paired: pair it in Settings"
        if (prefs.haConfigured) ha = HaClient(prefs.serverUrl, prefs.token, this).also { it.start() }
        report()
    }

    fun stop() {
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

    /** Typing needs the direct link (HA's TV integration can't type into the TV). */
    val canType get() = route == Route.DIRECT

    /** Type [t] at the TV's cursor. */
    fun text(t: String) { atv?.text(t) }

    /** Run [cmd] on the TV through network debugging, then [done] (on the main thread) with its output or null. */
    private fun adbRun(cmd: String, what: String, done: (String?) -> Unit = {}) {
        val a = adb ?: return done(null)
        adbWork.execute {
            val r = try { a.run(cmd) } catch (e: Exception) {
                DebugLog.add("ADB", "$what FAILED: ${e.javaClass.simpleName}: ${e.message}")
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
        if (!app.contains("://") && adb != null) {
            DebugLog.add("APP", "open $app via network debugging")
            adbRun("monkey -p '$app' -c android.intent.category.LEANBACK_LAUNCHER 1", "open $app") { out ->
                when {
                    out == null -> ui.onMessage("Couldn't reach the TV: is its network debugging on?")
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
        adbRun("dumpsys tv_input", "read inputs") { out -> done(out?.let { parseInputs(it) }) }
    }

    fun switchInput(i: TvInput) {
        DebugLog.add("KEY", "input ${i.label} via network debugging")
        adbRun(i.command, "switch to ${i.label}") { if (it == null) ui.onMessage("Couldn't switch input") }
    }

    /** Hardware types from TvInputHardwareInfo. */
    private fun parseInputs(dump: String): List<TvInput> {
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
                type == 9 && port != null -> list += port to TvInput("HDMI $port", viewCmd)
                id.contains("passthrough", true) -> list += (100 + type) to TvInput(when (type) {
                    3 -> "AV"; 4 -> "S-Video"; 5 -> "SCART"; 6 -> "Component"; 7 -> "VGA"; 8 -> "DVI"; 10 -> "DisplayPort"
                    else -> "Input $type" }, viewCmd)
                type == 2 -> list += 200 to TvInput("TV (aerial)", viewCmd)   // the tuner takes the same command
            }
        }
        val out = list.sortedBy { it.first }.map { it.second }.distinctBy { it.label }.toMutableList()
        out += TvInput("Input menu (the TV's own)", "input keyevent KEYCODE_TV_INPUT")
        return out
    }

    // ---- AtvRemote.Listener ----

    override fun onAtvState(connected: Boolean, detail: String) {
        atvDetail = detail
        report()
    }
    override fun onAtvPower(on: Boolean) = ui.onPower(on)
    override fun onAtvVolume(level: Int, max: Int, muted: Boolean) = ui.onVolume(level, max, muted)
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

    /** "SmartTube · Some video" from HA's media player, else the app the TV told us about. */
    private fun nowPlaying() {
        val d = device
        val m = d?.haMedia?.let { states[it] }
        val parts = mutableListOf<String>()
        if (m != null && !m.isUnavailable && m.state != "off") {
            m.attrs.optString("app_name").takeIf { it.isNotBlank() }?.let { parts.add(it) }
            m.attrs.optString("media_title").takeIf { it.isNotBlank() }?.let { parts.add(it) }
        }
        if (parts.isEmpty() && atvApp.isNotEmpty()) parts.add(atvApp)
        ui.onNowPlaying(parts.joinToString(" · "))
        val r = d?.haRemote?.let { states[it] }
        if (atv?.connected != true && r != null && !r.isUnavailable) ui.onPower(r.state == "on")
    }

    private fun report() {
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
    val onLiveTv: Boolean get() = atvApp.isEmpty() || atvApp in LIVE_TV_APPS

    companion object {
        /** Apps that show the aerial / inputs on common Android TVs. */
        val LIVE_TV_APPS = setOf("com.tcl.tv", "com.android.tv", "com.google.android.tv", "com.sony.dtv.tvx",
            "com.mediatek.wwtv.tvcenter", "com.hisense.tv.live", "org.droidtv.playtv", "com.xiaomi.mitv.tvplayer")
    }
}
