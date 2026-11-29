package com.manytwo.haremote

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Just enough Protocol Buffers for the Android TV Remote protocol (no library, no generated
 * code). Messages are written with [PbOut] and read with [PbMsg]; on the wire every message
 * is preceded by its length as a varint ([writeFrame] / [readFrame]).
 */
class PbOut {
    private val out = ByteArrayOutputStream()

    private fun raw(v: Long) {
        var x = v
        while (x and 0x7FL.inv() != 0L) {
            out.write(((x and 0x7F) or 0x80).toInt())
            x = x ushr 7
        }
        out.write(x.toInt())
    }

    private fun tag(field: Int, wire: Int) = raw(((field shl 3) or wire).toLong())

    /** int32/uint32/enum/bool. Negative ints are sent as 64-bit two's complement, as protobuf does. */
    fun int(field: Int, v: Int) = apply { tag(field, 0); raw(v.toLong()) }
    fun bool(field: Int, v: Boolean) = int(field, if (v) 1 else 0)
    fun bytes(field: Int, b: ByteArray) = apply { tag(field, 2); raw(b.size.toLong()); out.write(b) }
    fun str(field: Int, s: String) = bytes(field, s.toByteArray(Charsets.UTF_8))
    fun msg(field: Int, m: PbOut) = bytes(field, m.toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** A received message: each field number → its values (Long for varints, ByteArray otherwise). */
class PbMsg(data: ByteArray) {
    private val fields = HashMap<Int, MutableList<Any>>()

    init {
        var i = 0
        fun varint(): Long {
            var shift = 0; var r = 0L
            while (true) {
                if (i >= data.size) throw EOFException("truncated varint")
                val b = data[i++].toInt() and 0xFF
                r = r or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return r
                shift += 7
            }
        }
        while (i < data.size) {
            val key = varint()
            val field = (key ushr 3).toInt()
            val v: Any = when ((key and 7).toInt()) {
                0 -> varint()
                1 -> { i += 8; 0L }                          // fixed64: not used here, skipped
                2 -> { val n = varint().toInt(); val b = data.copyOfRange(i, i + n); i += n; b }
                5 -> { i += 4; 0L }                          // fixed32: skipped
                else -> throw IllegalStateException("bad wire type in field $field")
            }
            fields.getOrPut(field) { ArrayList() }.add(v)
        }
    }

    fun has(field: Int) = fields.containsKey(field)
    fun long(field: Int): Long? = fields[field]?.firstOrNull() as? Long
    fun int(field: Int): Int? = long(field)?.toInt()
    fun bytes(field: Int): ByteArray? = fields[field]?.firstOrNull() as? ByteArray
    fun str(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)
    fun msg(field: Int): PbMsg? = bytes(field)?.let { PbMsg(it) }
    fun fieldNumbers(): Set<Int> = fields.keys

    /** For the log: {1:5 2:{1:"text"}}. Nested messages are shown when they parse, else as text or hex. */
    fun dump(depth: Int = 0): String = fields.entries.sortedBy { it.key }.joinToString(" ", "{", "}") { (k, vs) ->
        vs.joinToString(" ") { v ->
            "$k:" + when (v) {
                is ByteArray -> {
                    val asMsg = if (depth < 4 && v.isNotEmpty()) try { PbMsg(v).dump(depth + 1) } catch (_: Exception) { null } else null
                    val txt = v.toString(Charsets.UTF_8)
                    when {
                        txt.isNotEmpty() && txt.all { it.code in 32..126 } -> "\"$txt\""
                        asMsg != null -> asMsg
                        else -> v.joinToString("") { "%02x".format(it) }
                    }
                }
                else -> v.toString()
            }
        }
    }

    companion object {
        fun readFrame(input: InputStream): PbMsg {
            var shift = 0; var len = 0L
            while (true) {
                val b = input.read()
                if (b < 0) throw EOFException("connection closed")
                len = len or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            if (len > 1_000_000) throw IllegalStateException("message too long: $len")
            val buf = ByteArray(len.toInt())
            var got = 0
            while (got < buf.size) {
                val n = input.read(buf, got, buf.size - got)
                if (n < 0) throw EOFException("connection closed")
                got += n
            }
            return PbMsg(buf)
        }

        fun writeFrame(output: OutputStream, m: PbOut) {
            val body = m.toByteArray()
            val len = ByteArrayOutputStream()
            var x = body.size
            while (x and 0x7F.inv() != 0) { len.write((x and 0x7F) or 0x80); x = x ushr 7 }
            len.write(x)
            synchronized(output) {
                output.write(len.toByteArray())
                output.write(body)
                output.flush()
            }
        }
    }
}
