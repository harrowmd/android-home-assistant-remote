package com.manytwo.haremote

import android.content.Context
import android.hardware.ConsumerIrManager
import android.view.KeyEvent

/**
 * The phone's own IR blaster, for devices with no network control (a Blu-ray player on one of
 * the TV's inputs). Optional: on phones without one, [available] is false and nothing changes.
 *
 * Code sets are built in (IR blasters can only send, not learn). Codes come from the open
 * Flipper IRDB files for each remote, decoded to their bits.
 */
object IrBlaster {

    /** One button: [label] for lists, [bits] as sent. */
    class Button(val label: String, val bits: String)

    /**
     * A remote's codes. [keys]: the remote screen's keys (Android key codes) this device answers;
     * [extra]: its other buttons, offered in a list. [send] turns a button's bits into IR timings.
     */
    class CodeSet(
        val id: String, val name: String, val hint: String,
        val keys: Map<Int, Button>, val extra: List<Button>,
        /** IR timings for a button's bits, sent [times] times in a row. */
        val send: (bits: String, times: Int) -> IntArray,
    )

    /**
     * Samsung's 36-bit format (Blu-ray / DVD players): 4.5 ms header, 16 bits, a 4.5 ms gap, 20 bits.
     * Each bit is a 0.5 ms flash then a 0.5 ms (0) or 1.5 ms (1) pause.
     */
    private fun samsung36(bits: String, times: Int): IntArray {
        val p = ArrayList<Int>()
        // Repeats ~108 ms apart, as the player's own remote sends them while a key is down.
        repeat(times.coerceIn(1, 3)) { n ->
            if (n > 0) p += 57_500
            p += 4500; p += 4500
            bits.forEachIndexed { i, b ->
                if (i == 16) { p += 500; p += 4500 }
                p += 500; p += if (b == '1') 1500 else 500
            }
            p += 500
        }
        return p.toIntArray()
    }

    /** Samsung Blu-ray players (remote AK59-00149A: BD-F5100, BD-E5300, BD-D5300…). */
    private val SAMSUNG_BD: CodeSet = run {
        // Address 0x20, then "1110", the command and its inverse, each sent lowest bit first.
        fun lsb8(v: Int) = (0 until 8).joinToString("") { if ((v shr it) and 1 == 1) "1" else "0" }
        fun b(label: String, c: Int) = Button(label, "0000010000000000" + "1110" + lsb8(c) + lsb8(c xor 0xFF))
        val power = b("Power", 0x00); val eject = b("Eject", 0x01)
        val digits = (0..9).map { n -> b("$n", if (n == 0) 0x0B else n + 1) }
        val prev = b("Skip back", 0x0D); val next = b("Skip forward", 0x11)
        val rew = b("Rewind", 0x12); val stop = b("Stop", 0x13); val play = b("Play", 0x14)
        val ff = b("Fast forward", 0x15); val home = b("Home menu", 0x16); val ret = b("Return", 0x17)
        val up = b("Up", 0x18); val down = b("Down", 0x19); val right = b("Right", 0x1A); val left = b("Left", 0x1B)
        val ok = b("OK", 0x1C); val menu = b("Disc menu", 0x1D); val info = b("Info", 0x1E)
        val popup = b("Title / pop-up menu", 0x20)
        val red = b("A (red)", 0x21); val green = b("B (green)", 0x22); val yellow = b("C (yellow)", 0x23); val blue = b("D (blue)", 0x24)
        val audio = b("Audio", 0x25); val subs = b("Subtitles", 0x26); val repeat = b("Repeat", 0x27)
        val repeatAb = b("Repeat A-B", 0x28); val exit = b("Exit", 0x2B); val pause = b("Pause", 0x32)
        val bonus = b("Bonus view", 0x33); val screen = b("Screen", 0x39); val tools = b("Tools", 0x3A)
        val keys = HashMap<Int, Button>()
        keys += mapOf(
            KeyEvent.KEYCODE_DPAD_UP to up, KeyEvent.KEYCODE_DPAD_DOWN to down,
            KeyEvent.KEYCODE_DPAD_LEFT to left, KeyEvent.KEYCODE_DPAD_RIGHT to right,
            KeyEvent.KEYCODE_DPAD_CENTER to ok, KeyEvent.KEYCODE_ENTER to ok,
            KeyEvent.KEYCODE_BACK to ret,
            KeyEvent.KEYCODE_MEDIA_PLAY to play, KeyEvent.KEYCODE_MEDIA_PAUSE to pause,
            KeyEvent.KEYCODE_MEDIA_STOP to stop,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to ff, KeyEvent.KEYCODE_MEDIA_REWIND to rew,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS to prev, KeyEvent.KEYCODE_MEDIA_NEXT to next,
            KeyEvent.KEYCODE_INFO to info, KeyEvent.KEYCODE_GUIDE to menu,
            KeyEvent.KEYCODE_CAPTIONS to subs, KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK to audio,
            KeyEvent.KEYCODE_MENU to tools,
            KeyEvent.KEYCODE_PROG_RED to red, KeyEvent.KEYCODE_PROG_GREEN to green,
            KeyEvent.KEYCODE_PROG_YELLOW to yellow, KeyEvent.KEYCODE_PROG_BLUE to blue,
        )
        for (n in 0..9) keys[KeyEvent.KEYCODE_0 + n] = digits[n]
        CodeSet("samsung_bd", "Samsung Blu-ray", "Samsung Blu-ray / DVD players (BD-F5100, BD-E5300, BD-D5300…)",
            keys, listOf(power, eject, home, menu, popup, tools, info, prev, next, stop, subs, audio, repeat, repeatAb, bonus, screen, exit),
            ::samsung36)
    }

    val SETS = listOf(SAMSUNG_BD)
    fun set(id: String): CodeSet? = SETS.firstOrNull { it.id == id }

    /** True if this phone has an IR blaster. */
    fun available(context: Context): Boolean = try {
        context.getSystemService(ConsumerIrManager::class.java)?.hasIrEmitter() == true
    } catch (_: Exception) { false }

    /** A short beep after each IR send (the blaster gives no sign of its own). */
    @Volatile var beep = true
    /**
     * How many times each press is sent (1-3). The player's own remote sends 2-3 for a short press;
     * 1 is the quickest but easier to miss, 3 the surest but a long press may count twice.
     */
    @Volatile var bursts = 2
    private val tone: android.media.ToneGenerator? by lazy {
        try { android.media.ToneGenerator(android.media.AudioManager.STREAM_SYSTEM, 60) } catch (_: Exception) { null }
    }

    /**
     * Called after each IR send (any thread), so the screen can show it: the blaster gives no
     * sign, and on a phone set to silent the beep can't be heard.
     */
    @Volatile var onSent: (() -> Unit)? = null

    /** Send one button. False if the phone has no blaster or sending failed. */
    fun send(context: Context, set: CodeSet, button: Button): Boolean = try {
        val ir = context.getSystemService(ConsumerIrManager::class.java)
        if (ir == null || !ir.hasIrEmitter()) false
        else {
            if (beep) tone?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 60)
            ir.transmit(38000, set.send(button.bits, bursts)); DebugLog.add("IR", "${set.name}: ${button.label}")
            onSent?.invoke(); true
        }
    } catch (e: Exception) { DebugLog.add("IR", "send ${button.label} FAILED: $e"); false }
}
