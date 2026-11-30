package com.manytwo.haremote

import android.os.Handler
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/**
 * Pairs this phone with an Android TV / Google TV (port 6467, the "polo" protocol):
 *   1. we ask to pair → the TV shows a 6-character code on screen;
 *   2. the user types the code → we prove we saw it → the TV trusts this phone from then on.
 * [onCode] is called when the TV shows its code; then call [submit]. Results come on the main thread.
 */
class AtvPairing(
    private val host: String,
    private val onCode: () -> Unit,
    private val onDone: (fingerprint: String?, error: String?) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val codes = LinkedBlockingQueue<String>()
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var cancelled = false

    companion object {
        private const val STATUS_OK = 200
        private const val HEX = 3          // ENCODING_TYPE_HEXADECIMAL
        private const val ROLE_INPUT = 1   // ROLE_TYPE_INPUT: we type the code the TV shows

        private fun outer() = PbOut().int(1, 2).int(2, STATUS_OK)   // protocol_version 2, status OK
        private fun encoding() = PbOut().int(1, HEX).int(2, 6)
    }

    fun start() {
        Thread({ run() }, "atv-pairing").start()
    }

    /** The 6 characters shown on the TV (0-9, A-F). */
    fun submit(code: String) = codes.offer(code.trim().uppercase())

    fun cancel() {
        cancelled = true
        codes.offer("")
        try { socket?.close() } catch (_: Exception) {}
    }

    private fun run() {
        try {
            val trust = AtvTls.TvTrust()
            val s = AtvTls.connect(host, AtvTls.PAIRING_PORT, trust)
            socket = s
            s.soTimeout = 15_000
            val out = s.outputStream
            val inp = s.inputStream
            fun exchange(m: PbOut, expectField: Int): PbMsg {
                PbMsg.writeFrame(out, m)
                val r = PbMsg.readFrame(inp)
                val status = r.int(2) ?: 0
                if (status != STATUS_OK) throw IllegalStateException(
                    if (status == 402) "Wrong code" else "TV refused (status $status)")
                if (!r.has(expectField)) throw IllegalStateException("unexpected answer from the TV")
                return r
            }
            DebugLog.add("PAIR", "asking $host to pair")
            exchange(outer().msg(10, PbOut().str(1, "atvremote").str(2, AtvTls.clientName())), 11)
            exchange(outer().msg(20, PbOut().msg(1, encoding()).int(3, ROLE_INPUT)), 20)
            exchange(outer().msg(30, PbOut().msg(1, encoding()).int(2, ROLE_INPUT)), 31)
            DebugLog.add("PAIR", "TV is showing the code")
            main.post(onCode)

            // Wait for the user (the TV gives up after about a minute).
            s.soTimeout = 0
            while (true) {
                val code = codes.poll(120, TimeUnit.SECONDS) ?: throw IllegalStateException("No code entered in time")
                if (cancelled) return
                if (!Regex("[0-9A-F]{6}").matches(code)) { post(null, "The code is 6 characters, 0-9 and A-F"); continue }
                val server = trust.serverCert ?: throw IllegalStateException("TV sent no certificate")
                val secret = AtvTls.pairingSecret(AtvTls.clientCert(), server, code)
                if (secret == null) { post(null, "That code doesn't match: check it and type it again"); continue }
                s.soTimeout = 15_000
                exchange(outer().msg(40, PbOut().bytes(1, secret)), 41)
                DebugLog.add("PAIR", "paired with $host")
                post(AtvTls.fingerprint(server), null)
                break
            }
        } catch (e: Exception) {
            if (!cancelled) {
                DebugLog.add("PAIR", "pairing with $host FAILED: ${e.javaClass.simpleName}: ${e.message}")
                post(null, "fatal:" + (e.message ?: e.javaClass.simpleName))
            }
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    /** error "fatal:…" = pairing is over; any other error = try the code again. */
    private fun post(fp: String?, err: String?) = main.post { onDone(fp, err) }
}
