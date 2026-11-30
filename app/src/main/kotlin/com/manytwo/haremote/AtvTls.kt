package com.manytwo.haremote

import android.content.Context
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * TLS for the Android TV Remote protocol. Both sides use self-signed certificates:
 *  - ours is made once on this phone and kept in the app's private folder;
 *  - the TV's is accepted the first time (pairing proves both sides, using a code the TV shows),
 *    and remembered: if it changes later, the TV must be paired again.
 */
object AtvTls {
    const val PAIRING_PORT = 6467
    const val REMOTE_PORT = 6466
    private const val KEY_FILE = "atv_client.key"
    private const val CERT_FILE = "atv_client.crt"
    private const val ALIAS = "haremote"

    private var dir: File? = null
    private var cert: X509Certificate? = null
    private var key: PrivateKey? = null

    /** Call once (from any screen) before using the remote. */
    fun init(context: Context) { if (dir == null) dir = context.applicationContext.filesDir }

    /**
     * This phone's key and self-signed certificate, made once and kept in the app's private
     * folder. (An Android Keystore key can't be used: the TV's TLS needs a raw RSA signature
     * that Keystore keys refuse.)
     */
    @Synchronized
    fun clientCert(): X509Certificate {
        cert?.let { return it }
        val d = dir ?: throw IllegalStateException("AtvTls.init not called")
        val kf = File(d, KEY_FILE); val cf = File(d, CERT_FILE)
        if (kf.exists() && cf.exists()) try {
            key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
            cert = CertificateFactory.getInstance("X.509").generateCertificate(cf.inputStream()) as X509Certificate
            return cert!!
        } catch (e: Exception) { DebugLog.add("ATV", "stored certificate unreadable, making a new one: $e") }
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val der = SelfSigned.make(kp, pendingName)
        kf.writeBytes(kp.private.encoded); cf.writeBytes(der)
        key = kp.private
        cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        DebugLog.add("ATV", "made this phone's remote certificate")
        return cert!!
    }

    private fun privateKey(): PrivateKey { clientCert(); return key!! }

    /** Name for the next certificate made. */
    private var pendingName = "HA Remote"
    private const val OLD_NAME = "CN=HA Remote"

    /** The name in this phone's certificate ("HA Remote 1a2b3c4d"); the TV lists the remote by it. */
    fun clientName(): String = clientCert().subjectX500Principal.name.removePrefix("CN=")

    /**
     * Before pairing: a TV keeps one pairing per certificate name, so phones must not share one.
     * Up to 0.2.1 every phone's was "HA Remote", and pairing a second phone made the TV forget the
     * first. If this phone still has that name, make a new certificate with a name of its own.
     * Any TV paired with the old certificate must then be paired again: call only when no other
     * TV is paired.
     */
    @Synchronized
    fun makeUnique(id: String) {
        if (clientCert().subjectX500Principal.name != OLD_NAME) return
        val d = dir ?: return
        File(d, KEY_FILE).delete(); File(d, CERT_FILE).delete()
        cert = null; key = null
        pendingName = "HA Remote " + id.filter { it.isLetterOrDigit() }.take(8)
        clientCert()
        DebugLog.add("ATV", "new certificate named ${clientName()} (the old shared name made TVs forget other phones)")
    }

    /** Remembers the certificate the TV showed, for pairing and pinning. */
    class TvTrust : X509TrustManager {
        @Volatile var serverCert: X509Certificate? = null
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            serverCert = chain?.firstOrNull()
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class ClientKeys : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun getCertificateChain(alias: String?) = arrayOf(clientCert())
        override fun getPrivateKey(alias: String?) = privateKey()
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = null
    }

    /** Open a TLS connection to the TV. The caller closes it. */
    fun connect(host: String, port: Int, trust: TvTrust, timeoutMs: Int = 6000): SSLSocket {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(ClientKeys()), arrayOf(trust), null)
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), timeoutMs)
        plain.tcpNoDelay = true
        val s = ctx.socketFactory.createSocket(plain, host, port, true) as SSLSocket
        s.soTimeout = timeoutMs
        s.startHandshake()
        return s
    }

    /** SHA-256 of a certificate's public key, as hex: what we pin per TV. */
    fun fingerprint(c: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(c.publicKey.encoded).joinToString("") { "%02x".format(it) }

    /** BigInteger → its bytes without the sign byte (as Python's bytes.fromhex(f"{n:X}") gives). */
    private fun unsigned(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
    }

    /**
     * The pairing secret: SHA-256 over our modulus and exponent, the TV's modulus and exponent,
     * and the last 4 hex digits of the code on the TV. The first 2 hex digits of the code must
     * equal the first byte of the result; if they don't, the code was typed wrong.
     */
    fun pairingSecret(client: X509Certificate, server: X509Certificate, code: String): ByteArray? {
        val c = client.publicKey as RSAPublicKey
        val s = server.publicKey as RSAPublicKey
        val md = MessageDigest.getInstance("SHA-256")
        md.update(unsigned(c.modulus)); md.update(unsigned(c.publicExponent))
        md.update(unsigned(s.modulus)); md.update(unsigned(s.publicExponent))
        val tail = code.substring(2)
        md.update(ByteArray(tail.length / 2) { tail.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        val h = md.digest()
        return if ((h[0].toInt() and 0xFF) == code.substring(0, 2).toInt(16)) h else null
    }
}
