package com.manytwo.haremote

import android.os.Build
import android.os.Handler
import android.os.Looper
import javax.net.ssl.SSLSocket

/**
 * The live remote-control link to a paired Android TV / Google TV (port 6466), straight over
 * Wi-Fi, without Home Assistant. Sends keys, text and app launches; hears back whether the TV
 * is on, its volume, the app in front, and when a text box on the TV wants typing.
 * Reconnects on its own while started. Callbacks run on the main thread.
 */
class AtvRemote(
    private val host: String,
    private val pinnedFingerprint: String?,
    private val listener: Listener,
) {
    interface Listener {
        fun onAtvState(connected: Boolean, detail: String)
        fun onAtvPower(on: Boolean) {}
        fun onAtvVolume(level: Int, max: Int, muted: Boolean) {}
        fun onAtvApp(packageName: String) {}
        /** A text box on the TV holds [text]; [wantsTyping]: the TV asked for a keyboard now. */
        fun onAtvTextField(text: String, label: String, wantsTyping: Boolean) {}
        /** The TV's remote service has refused this phone for a while (it can hang on TCL TVs). */
        fun onAtvStuck(tries: Int, forMs: Long) {}
    }

    companion object {
        // Features we offer: ping 1, key 2, ime 4, power 32, volume 64, app link 512.
        private const val FEATURES = 1 or 2 or 4 or 32 or 64 or 512
        const val SHORT = 3; const val START_LONG = 1; const val END_LONG = 2
        private const val STUCK_MS = 30_000L
        private const val STUCK_AGAIN_MS = 5 * 60_000L
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var running = false
    /** Silent 20 s spells in a row before the link counts as dead (see session()). */
    private val QUIET_MAX = 4
    @Volatile var connected = false
        private set
    private var retryMs = 1000L
    /** This session's link opened / the TV said something on it. */
    @Volatile private var opened = false
    @Volatile private var heard = false
    /** Links in a row the TV opened, then closed without a word: it has forgotten this phone. */
    private var droppedSilently = 0
    /** Failed links in a row (not "pair again") and since when; last time we asked for a repair. */
    private var fails = 0
    private var failSince = 0L
    private var lastStuck = 0L
    private var thread: Thread? = null

    // From the TV's last text-box message; needed to type into that box.
    @Volatile private var imeCounter = 0
    @Volatile private var fieldCounter = 0
    @Volatile private var haveImeCounter = false
    @Volatile private var haveFieldCounter = false
    /** Sends go out one at a time, in order (typing = deletes, then the new letters). */
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor()

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "atv-remote").also { it.start() }
    }

    /** Try the link again now (e.g. after the TV's remote service was restarted). */
    fun retrySoon() {
        if (!running || connected) return
        retryMs = 1000L
        thread?.interrupt()
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        thread?.interrupt()
    }

    private fun loop() {
        while (running) {
            try {
                opened = false; heard = false
                session()
            } catch (e: Exception) {
                if (!running) break
                // Some TVs (TCL) take the link, then close it at once for a phone they don't know
                // (e.g. after a restart they lost its pairing): no handshake error to go on.
                droppedSilently = if (opened && !heard) droppedSilently + 1 else 0
                val msg = if (droppedSilently >= 2) "The TV doesn't know this phone: pair again (Settings)"
                          else e.message ?: e.javaClass.simpleName
                DebugLog.add("ATV", "link to $host lost: ${e.javaClass.simpleName}: $msg; again in ${retryMs / 1000.0} s")
                setState(false, if (msg.contains("pair", true)) msg else "No Wi-Fi link to the TV")
                // TCL: the remote service can hang (refuses or resets every link) while the TV runs
                // on; only a restart of that service brings it back. Ask for one after 30 s of it,
                // at most every 5 min. Not for "pair again": a restart doesn't fix that.
                if (msg.contains("pair", true)) fails = 0 else {
                    val now = System.currentTimeMillis()
                    if (fails++ == 0) failSince = now
                    if (fails >= 4 && now - failSince >= STUCK_MS && now - lastStuck >= STUCK_AGAIN_MS) {
                        lastStuck = now
                        val n = fails; val t = now - failSince
                        main.post { listener.onAtvStuck(n, t) }
                    }
                }
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                socket = null
            }
            if (!running) break
            try { Thread.sleep(retryMs) } catch (_: InterruptedException) {}
            retryMs = (retryMs * 2).coerceAtMost(15_000L)
        }
        setState(false, "stopped")
    }

    private fun session() {
        val trust = AtvTls.TvTrust()
        val s = try { AtvTls.connect(host, AtvTls.REMOTE_PORT, trust) } catch (e: javax.net.ssl.SSLException) {
            // The TV drops the handshake of a phone it doesn't know.
            throw IllegalStateException("The TV doesn't know this phone: pair again (Settings)")
        }
        socket = s; opened = true
        val fp = trust.serverCert?.let { AtvTls.fingerprint(it) }
        if (pinnedFingerprint != null && fp != pinnedFingerprint)
            throw IllegalStateException("The TV's certificate has changed: pair again (Settings)")
        s.soTimeout = 20_000          // the TV pings every ~5 s; silence this long = link dead
        val inp = s.inputStream
        DebugLog.add("ATV", "connected to $host")
        var quiet = 0
        while (running) {
            val m = try { PbMsg.readFrame(inp) } catch (e: java.net.SocketTimeoutException) {
                // TCL TVs stop pinging for a while, mostly while keys are coming in, yet the link
                // still works: keys keep arriving. Don't drop it (the "No connection" flash on held
                // arrows). Probe with a harmless message instead: a dead link fails the write or the
                // next read. Only after QUIET_MAX silent spells in a row start over.
                // While keys are going out the TV is busy, not gone: that silence doesn't count.
                val busy = System.currentTimeMillis() - lastSent < 20_000
                if (busy) quiet = 0 else quiet++
                if (quiet >= QUIET_MAX || !send(PbOut().msg(9, PbOut().int(1, 0)))) throw e
                DebugLog.add("ATV", if (busy) "TV quiet while keys go out: link kept" else "TV quiet, idle ${quiet * 20} s: link kept")
                continue
            }
            quiet = 0
            heard = true; droppedSilently = 0; fails = 0
            handle(m)
        }
    }

    private fun handle(m: PbMsg) {
        when {
            m.has(1) -> {   // remote_configure: the TV says what it can do; we answer with ours
                DebugLog.add("ATV", "TV configure: ${m.msg(1)?.dump()}")
                val info = PbOut().str(1, Build.MODEL).str(2, Build.MANUFACTURER).int(3, 1).str(4, "1")
                    .str(5, "atvremote").str(6, BuildConfig.VERSION_NAME)
                send(PbOut().msg(1, PbOut().int(1, FEATURES).msg(2, info)))
            }
            m.has(2) -> {   // remote_set_active
                DebugLog.add("ATV", "TV set_active: ${m.msg(2)?.dump()}")
                send(PbOut().msg(2, PbOut().int(1, FEATURES)))
                retryMs = 1000L
                setState(true, "Wi-Fi direct")
            }
            m.has(8) -> {   // ping
                val v = m.msg(8)?.int(1) ?: 0
                send(PbOut().msg(9, PbOut().int(1, v)))
            }
            m.has(3) -> DebugLog.add("ATV", "TV reported an error: ${m.msg(3)?.dump()}")
            m.has(20) -> {  // remote_ime_key_inject: app in front + text box state
                val ime = m.msg(20) ?: return
                val app = ime.msg(1)
                imeCounter = app?.int(1) ?: 0
                haveImeCounter = imeCounter != 0
                app?.str(12)?.let { pkg -> if (pkg.isNotEmpty()) main.post { listener.onAtvApp(pkg) } }
                fieldCounter = ime.msg(2)?.int(1) ?: 0
                haveFieldCounter = fieldCounter != 0
                ime.msg(2)?.let { f ->
                    val text = f.str(2) ?: ""
                    val label = f.str(6) ?: ""
                    main.post { listener.onAtvTextField(text, label, false) }
                }
            }
            m.has(22) -> {  // remote_ime_show_request
                val f = m.msg(22)?.msg(2)
                if (f != null) {
                    fieldCounter = f.int(1) ?: 0
                    haveFieldCounter = true
                    val text = f.str(2) ?: ""
                    main.post { listener.onAtvTextField(text, f.str(6) ?: "", true) }
                }
            }
            m.has(21) -> {  // remote_ime_batch_edit from the TV: counters, if we have none yet
                val b = m.msg(21) ?: return
                if (!haveImeCounter) imeCounter = b.int(1) ?: imeCounter
                if (!haveFieldCounter) fieldCounter = b.int(2) ?: fieldCounter
            }
            m.has(40) -> {  // remote_start: screen on / off
                val on = (m.msg(40)?.int(1) ?: 0) != 0
                main.post { listener.onAtvPower(on) }
            }
            m.has(50) -> {  // remote_set_volume_level
                val v = m.msg(50) ?: return
                val max = v.int(6) ?: 0; val lvl = v.int(7) ?: 0; val muted = (v.int(8) ?: 0) != 0
                main.post { listener.onAtvVolume(lvl, max, muted) }
            }
        }
    }

    /** When a key, text or app link last went out (see session(): a busy TV may stop pinging). */
    @Volatile private var lastSent = 0L

    private fun send(m: PbOut, user: Boolean = false): Boolean {
        val s = socket ?: return false
        return try { PbMsg.writeFrame(s.outputStream, m); if (user) lastSent = System.currentTimeMillis(); true } catch (e: Exception) {
            DebugLog.add("ATV", "send failed: ${e.message}"); try { s.close() } catch (_: Exception) {}; false
        }
    }

    private fun sendAsync(m: PbOut) { try { sender.execute { send(m, user = true) } } catch (_: Exception) {} }

    /** An Android key code (KeyEvent.KEYCODE_…); [direction] SHORT, START_LONG or END_LONG. */
    fun key(code: Int, direction: Int = SHORT) {
        if (!connected) return
        DebugLog.add("KEY", "${android.view.KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")}" +
            (if (direction == SHORT) "" else if (direction == START_LONG) " hold" else " release") + " direct")
        sendAsync(PbOut().msg(10, PbOut().int(1, code).int(2, direction)))
    }

    /** Type [text] into the TV's focused text box, at its cursor. */
    fun text(text: String) {
        if (!connected || text.isEmpty()) return
        DebugLog.add("TYPE", "${text.length} chars direct")
        val field = PbOut().int(1, text.length).int(2, text.length).str(3, text)
        val edit = PbOut().int(1, 1).msg(2, field)
        sendAsync(PbOut().msg(21, PbOut().int(1, imeCounter).int(2, fieldCounter).msg(3, edit)))
    }

    /** Open an app: a link ("https://…") or a package name (sent as market://launch?id=…). */
    fun launch(appOrLink: String) {
        if (!connected) return
        val link = if (appOrLink.contains("://")) appOrLink else "market://launch?id=$appOrLink"
        DebugLog.add("APP", "open $link direct")
        sendAsync(PbOut().msg(90, PbOut().str(1, link)))
    }

    private fun setState(c: Boolean, detail: String) {
        if (connected == c && c) return
        connected = c
        main.post { listener.onAtvState(c, detail) }
    }
}
