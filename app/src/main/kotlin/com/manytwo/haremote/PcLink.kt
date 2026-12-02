package com.manytwo.haremote

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The phone as keyboard and touchpad for a computer on one of the TV's inputs (a Raspberry Pi on
 * HDMI 2), over the home network. The computer runs the small helper in the repo's pi/ folder
 * (haremote-pi), which makes a virtual keyboard and mouse there.
 *
 * Optional: nothing changes unless an input has a computer's address set.
 */
object PcLink {

    enum class State { OFF, CONNECTING, ON, PAIR, FAILED }

    interface Listener { fun onPcState(state: State, host: String, why: String) }

    const val PORT = 8790

    var listener: Listener? = null
    @Volatile var state = State.OFF
        private set
    /** The computer we are (or are trying to be) connected to. */
    @Volatile var host: String? = null
        private set
    @Volatile var why = ""
        private set

    private val main = Handler(Looper.getMainLooper())
    private val queue = LinkedBlockingQueue<String>()
    @Volatile private var socket: Socket? = null
    @Volatile private var thread: Thread? = null

    fun on(h: String) = state == State.ON && host == h

    private fun set(s: State, w: String = "") {
        state = s; why = w
        val h = host.orEmpty()
        main.post { listener?.onPcState(s, h, w) }
    }

    /** Connect to the helper at [address] ("192.168.21.44" or "host:port"), as [name] with [key]. */
    fun connect(address: String, key: String, name: String) {
        if (host == address && (state == State.ON || state == State.CONNECTING)) return
        stop()
        host = address
        queue.clear()
        set(State.CONNECTING)
        val t = Thread({ run(address, key, name) }, "pc-link")
        thread = t; t.start()
    }

    fun stop() {
        thread?.interrupt(); thread = null
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        if (state != State.OFF) set(State.OFF)
    }

    private fun run(address: String, key: String, name: String) {
        val me = Thread.currentThread()
        val hostOnly = address.substringBefore(':')
        val port = address.substringAfter(':', "").toIntOrNull() ?: PORT
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(hostOnly, port), 4000)
            socket = s
            val out: OutputStream = s.getOutputStream()
            val input = BufferedReader(InputStreamReader(s.getInputStream()))
            out.write((JSONObject().put("hello", key).put("name", name).toString() + "\n").toByteArray()); out.flush()
            s.soTimeout = 5000
            val hello = JSONObject(input.readLine() ?: throw java.io.IOException("closed"))
            if (!hello.optBoolean("ok")) {
                DebugLog.add("PC", "$address refused: ${hello.optString("why")}")
                if (hello.optString("why") == "pair") set(State.PAIR, "pair") else set(State.FAILED, hello.optString("why"))
                s.close(); return
            }
            DebugLog.add("PC", "connected to $address")
            set(State.ON)
            s.soTimeout = 0
            // Replies are only "ok": read and drop them so the computer's side never blocks.
            Thread({ try { while (input.readLine() != null) {} } catch (_: Exception) {}; try { s.close() } catch (_: Exception) {} }, "pc-read")
                .apply { isDaemon = true; start() }
            while (!me.isInterrupted && !s.isClosed) {
                val msg = queue.poll(20, TimeUnit.SECONDS) ?: JSONObject().put("ping", 1).toString()
                out.write((msg + "\n").toByteArray()); out.flush()
            }
        } catch (e: InterruptedException) {
            return
        } catch (e: Exception) {
            if (me.isInterrupted) return
            DebugLog.add("PC", "$address: $e")
        }
        if (thread === me) { socket = null; set(State.FAILED, "no answer") }
    }

    private fun send(o: JSONObject): Boolean {
        if (state != State.ON) return false
        queue.offer(o.toString()); return true
    }

    // ---- keyboard ----

    /** The remote's keys as the computer's keys (Linux key names); null = not one for the computer. */
    fun keyName(code: Int): String? = when (code) {
        KeyEvent.KEYCODE_DPAD_UP -> "UP"; KeyEvent.KEYCODE_DPAD_DOWN -> "DOWN"
        KeyEvent.KEYCODE_DPAD_LEFT -> "LEFT"; KeyEvent.KEYCODE_DPAD_RIGHT -> "RIGHT"
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "ENTER"
        KeyEvent.KEYCODE_BACK -> "ESC"
        KeyEvent.KEYCODE_DEL -> "BACKSPACE"
        KeyEvent.KEYCODE_TAB -> "TAB"; KeyEvent.KEYCODE_SPACE -> "SPACE"
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> "${code - KeyEvent.KEYCODE_0}"
        KeyEvent.KEYCODE_PAGE_UP -> "PAGEUP"; KeyEvent.KEYCODE_PAGE_DOWN -> "PAGEDOWN"
        KeyEvent.KEYCODE_MOVE_HOME -> "HOME"; KeyEvent.KEYCODE_MOVE_END -> "END"
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "PLAYPAUSE"
        KeyEvent.KEYCODE_MEDIA_NEXT -> "NEXTSONG"; KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "PREVIOUSSONG"
        KeyEvent.KEYCODE_MENU -> "COMPOSE"                // the context-menu key
        else -> null
    }

    /** Press and release [key] (Linux key name, e.g. "UP", "F5") with [mods] ("LEFTCTRL"…). */
    fun tap(key: String, vararg mods: String) = send(JSONObject().put("key", key).apply {
        if (mods.isNotEmpty()) put("mods", JSONArray(mods.toList()))
    })

    /** Type [text]; the computer works out the keys for its own keyboard layout. */
    fun type(text: String) = send(JSONObject().put("text", text))

    // ---- mouse ----

    fun move(dx: Int, dy: Int, wheel: Int = 0) {
        if (dx == 0 && dy == 0 && wheel == 0) return
        send(JSONObject().put("move", JSONArray(listOf(dx, dy))).apply { if (wheel != 0) put("wheel", wheel) })
    }

    /** Hold down [mask] (1 left, 2 right, 4 middle), or release all with 0. */
    fun buttons(mask: Int) = send(JSONObject().put("buttons", mask))

    fun click(button: Int) = send(JSONObject().put("click", button))
}
