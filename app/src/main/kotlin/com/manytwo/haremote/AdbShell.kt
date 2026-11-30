package com.manytwo.haremote

import android.content.Context
import android.os.Build
import android.util.Base64
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.security.interfaces.RSAPrivateCrtKey

/**
 * Runs shell commands on an Android / Google TV over its network debugging port (ADB, 5555).
 * Used for what the TV's remote link refuses on some TVs: opening any app, switching inputs.
 *
 * The first time, the TV asks "Allow debugging?" for this phone; [onAllowNeeded] is called so
 * the screen can say so. This phone's key is made once and kept in the app's private folder.
 * Blocking: call from a background thread.
 */
class AdbShell(private val host: String, private val port: Int = 5555) {

    var onAllowNeeded: (() -> Unit)? = null

    /**
     * This phone offered its key but the TV didn't allow it in time. Often no box appeared at all:
     * some TVs (TCL) don't show it while an app is playing, then ignore every new request until
     * they are restarted.
     */
    class NotAllowed : java.io.IOException("the TV didn't allow this phone")

    companion object {
        private const val CNXN = 0x4e584e43; private const val AUTH = 0x48545541
        private const val OPEN = 0x4e45504f; private const val OKAY = 0x59414b4f
        private const val CLSE = 0x45534c43; private const val WRTE = 0x45545257
        private const val VERSION = 0x01000000; private const val MAXDATA = 256 * 1024
        private const val AUTH_TOKEN = 1; private const val AUTH_SIGNATURE = 2; private const val AUTH_RSAPUBLICKEY = 3
        private const val KEY_FILE = "adb_client.key"
        /** SHA-1 DigestInfo prefix: ADB signs the TV's 20-byte token as if it were a SHA-1 hash. */
        private val SHA1_PREFIX = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

        /** What to tell the user after [NotAllowed]. */
        const val NOT_ALLOWED_HELP = "The TV didn't allow this phone.\n" +
            "No \"Allow debugging?\" box on the TV? Go to the TV's home screen (nothing playing) and try again.\n" +
            "Still no box? Restart the TV from its own Settings, or unplug it for 10 seconds, then try again from the home screen."

        /** A message for the user about a failed run: [NOT_ALLOWED_HELP], or [otherwise]. */
        fun explain(e: Throwable?, otherwise: String) = if (e is NotAllowed) NOT_ALLOWED_HELP else otherwise

        private var dir: File? = null
        private var priv: PrivateKey? = null
        private var pub: RSAPublicKey? = null
        fun init(context: Context) { if (dir == null) dir = context.applicationContext.filesDir }

        @Synchronized private fun keys(): Pair<PrivateKey, RSAPublicKey> {
            if (priv != null) return priv!! to pub!!
            val f = File(dir ?: throw IllegalStateException("AdbShell.init not called"), KEY_FILE)
            val kf = KeyFactory.getInstance("RSA")
            if (f.exists()) try {
                val k = kf.generatePrivate(PKCS8EncodedKeySpec(f.readBytes())) as RSAPrivateCrtKey
                priv = k; pub = kf.generatePublic(RSAPublicKeySpec(k.modulus, k.publicExponent)) as RSAPublicKey
                return k to pub!!
            } catch (e: Exception) { DebugLog.add("ADB", "stored key unreadable, making a new one: $e") }
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            f.writeBytes(kp.private.encoded)
            priv = kp.private; pub = kp.public as RSAPublicKey
            DebugLog.add("ADB", "made this phone's debugging key")
            return priv!! to pub!!
        }

        /** The public key in ADB's own format (what the TV shows a fingerprint of), base64 + name. */
        private fun adbPublicKey(k: RSAPublicKey): ByteArray {
            val words = 64
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n = k.modulus
            val n0inv = n.mod(r32).modInverse(r32).negate().mod(r32).toLong()
            val rr = BigInteger.ONE.shiftLeft(words * 32 * 2).mod(n)
            val bb = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(words); bb.putInt(n0inv.toInt())
            fun le(x: BigInteger) {
                val be = x.toByteArray().let { if (it.size > words * 4) it.copyOfRange(it.size - words * 4, it.size) else it }
                val out = ByteArray(words * 4)
                for (i in be.indices) out[i] = be[be.size - 1 - i]
                bb.put(out)
            }
            le(n); le(rr); bb.putInt(k.publicExponent.toInt())
            val b64 = Base64.encodeToString(bb.array(), Base64.NO_WRAP)
            return ("$b64 HA-Remote@${Build.MODEL.replace(' ', '_')}\u0000").toByteArray()
        }
    }

    private class Msg(val cmd: Int, val a0: Int, val a1: Int, val data: ByteArray)

    private fun write(out: OutputStream, cmd: Int, a0: Int, a1: Int, data: ByteArray = ByteArray(0)) {
        val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        h.putInt(cmd); h.putInt(a0); h.putInt(a1); h.putInt(data.size)
        h.putInt(data.fold(0) { s, b -> s + (b.toInt() and 0xFF) }); h.putInt(cmd.inv())
        out.write(h.array()); out.write(data); out.flush()
    }

    private fun read(inp: DataInputStream): Msg {
        val h = ByteArray(24); inp.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
        if (len < 0 || len > MAXDATA * 4) throw IllegalStateException("bad ADB message length $len")
        val d = ByteArray(len); inp.readFully(d)
        return Msg(cmd, a0, a1, d)
    }

    /** This phone's address as the TV sees it (known after the first [run]). */
    @Volatile var localIp: String = ""
        private set

    /** Run [command] in the TV's shell and return what it printed. Throws on failure. */
    fun run(command: String, allowWaitMs: Int = 30_000): String = String(open("shell:$command", allowWaitMs))

    /** Open one of adbd's own services (e.g. "reboot:"). */
    fun service(name: String): ByteArray = open(name, 60_000)

    /** Run [command] without a terminal: the output's bytes come back untouched (e.g. a PNG). */
    fun bytes(command: String): ByteArray = open("exec:$command", 60_000)

    private fun open(service: String, allowWaitMs: Int): ByteArray {
        val (privKey, pubKey) = keys()
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 4000)
            localIp = s.localAddress?.hostAddress ?: ""
            s.soTimeout = 8000
            s.tcpNoDelay = true
            val inp = DataInputStream(s.getInputStream().buffered()); val out = s.getOutputStream()
            write(out, CNXN, VERSION, MAXDATA, "host::\u0000".toByteArray())
            var sentSig = false
            var offered = false
            while (true) {
                val m = try { read(inp) } catch (e: java.io.IOException) {
                    if (offered) { DebugLog.add("ADB", "TV $host didn't allow this phone (${e.javaClass.simpleName})"); throw NotAllowed() }
                    throw e
                }
                when (m.cmd) {
                    CNXN -> break
                    AUTH -> if (m.a0 == AUTH_TOKEN) {
                        if (!sentSig) {
                            val sig = Signature.getInstance("NONEwithRSA").apply { initSign(privKey); update(SHA1_PREFIX); update(m.data) }.sign()
                            write(out, AUTH, AUTH_SIGNATURE, 0, sig); sentSig = true
                        } else {
                            // The TV doesn't know this phone yet: offer our key; the TV asks the user.
                            DebugLog.add("ADB", "TV $host asks to allow this phone")
                            onAllowNeeded?.invoke()
                            write(out, AUTH, AUTH_RSAPUBLICKEY, 0, adbPublicKey(pubKey))
                            s.soTimeout = allowWaitMs; offered = true
                        }
                    }
                    else -> throw IllegalStateException("unexpected ADB reply ${Integer.toHexString(m.cmd)}")
                }
            }
            s.soTimeout = 15_000
            val local = 1
            write(out, OPEN, local, 0, "$service\u0000".toByteArray())
            val data = java.io.ByteArrayOutputStream()
            while (true) {
                val m = read(inp)
                when (m.cmd) {
                    OKAY -> {}
                    WRTE -> { data.write(m.data); write(out, OKAY, local, m.a0) }
                    CLSE -> { if (m.a0 != 0) write(out, CLSE, local, m.a0); break }
                    else -> {}
                }
            }
            return data.toByteArray()
        }
    }
}
