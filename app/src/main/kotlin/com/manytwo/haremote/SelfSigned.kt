package com.manytwo.haremote

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.Signature
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A minimal self-signed X.509 certificate (RSA, SHA-256), written in DER by hand: no library needed. */
object SelfSigned {
    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = body.size
        when {
            n < 0x80 -> out.write(n)
            n < 0x100 -> { out.write(0x81); out.write(n) }
            n < 0x10000 -> { out.write(0x82); out.write(n shr 8); out.write(n and 0xFF) }
            else -> { out.write(0x83); out.write(n shr 16); out.write((n shr 8) and 0xFF); out.write(n and 0xFF) }
        }
        out.write(body)
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun set(vararg parts: ByteArray) = tlv(0x31, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    private val NULL = byteArrayOf(0x05, 0x00)

    /** OID from "1.2.840…" notation. */
    private fun oid(s: String): ByteArray {
        val p = s.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((p[0] * 40 + p[1]).toInt())
        for (v in p.drop(2)) {
            val bytes = ArrayList<Int>()
            var x = v
            bytes.add((x and 0x7F).toInt()); x = x shr 7
            while (x > 0) { bytes.add(((x and 0x7F) or 0x80).toInt()); x = x shr 7 }
            bytes.reversed().forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun utc(d: Date) = tlv(0x17, SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(d).toByteArray())

    fun make(kp: KeyPair, commonName: String): ByteArray {
        val alg = seq(oid("1.2.840.113549.1.1.11"), NULL)            // sha256WithRSAEncryption
        val name = seq(set(seq(oid("2.5.4.3"), tlv(0x0C, commonName.toByteArray()))))
        val now = System.currentTimeMillis()
        val tbs = seq(
            tlv(0xA0, int(BigInteger.valueOf(2))),                    // version 3
            int(BigInteger.valueOf(now)),                              // serial
            alg, name,
            seq(utc(Date(now - 86_400_000L)), utc(Date(now + 20L * 365 * 86_400_000L))),
            name,
            kp.public.encoded,                                         // SubjectPublicKeyInfo
        )
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(kp.private); update(tbs) }.sign()
        return seq(tbs, alg, tlv(0x03, byteArrayOf(0) + sig))
    }
}
