package io.github.haewoonchoi.gtvremote.tv

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** 이 앱에 필요한 만큼만 구현한 최소 protobuf 인코더/디코더. */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    private fun varint(value: Long) {
        var v = value
        while (true) {
            if (v and 0x7FL.inv() == 0L) { out.write(v.toInt()); return }
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }

    private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())

    fun uint(field: Int, value: Long): ProtoWriter { tag(field, 0); varint(value); return this }
    fun uint(field: Int, value: Int): ProtoWriter = uint(field, value.toLong())
    fun bool(field: Int, value: Boolean): ProtoWriter = uint(field, if (value) 1L else 0L)
    fun bytes(field: Int, value: ByteArray): ProtoWriter {
        tag(field, 2); varint(value.size.toLong()); out.write(value); return this
    }
    fun string(field: Int, value: String): ProtoWriter = bytes(field, value.toByteArray(Charsets.UTF_8))
    fun msg(field: Int, block: ProtoWriter.() -> Unit): ProtoWriter =
        bytes(field, ProtoWriter().apply(block).toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** 디코딩된 메시지: 필드 번호 → 값 목록 (varint는 Long, length-delimited는 ByteArray). */
class ProtoMsg(private val fields: Map<Int, List<Any>>) {
    fun has(field: Int) = fields.containsKey(field)
    fun long(field: Int, default: Long = 0): Long = (fields[field]?.lastOrNull() as? Long) ?: default
    fun int(field: Int, default: Int = 0): Int = long(field, default.toLong()).toInt()
    fun bool(field: Int): Boolean = long(field) != 0L
    fun bytes(field: Int): ByteArray? = fields[field]?.lastOrNull() as? ByteArray
    fun string(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)
    fun msg(field: Int): ProtoMsg? = bytes(field)?.let { parse(it) }

    override fun toString(): String = fields.entries.joinToString(prefix = "{", postfix = "}") { (k, v) ->
        "$k=" + v.joinToString(",") { if (it is ByteArray) "[${it.size}b]" else it.toString() }
    }

    companion object {
        fun parse(data: ByteArray): ProtoMsg {
            val map = LinkedHashMap<Int, MutableList<Any>>()
            var pos = 0
            fun readVarint(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    if (pos >= data.size) throw IllegalArgumentException("truncated varint")
                    val b = data[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                    if (shift > 63) throw IllegalArgumentException("varint too long")
                }
            }
            while (pos < data.size) {
                val key = readVarint()
                val field = (key ushr 3).toInt()
                when ((key and 7).toInt()) {
                    0 -> map.getOrPut(field) { mutableListOf() }.add(readVarint())
                    1 -> pos += 8
                    2 -> {
                        val len = readVarint().toInt()
                        if (len < 0 || pos + len > data.size) throw IllegalArgumentException("bad length")
                        map.getOrPut(field) { mutableListOf() }.add(data.copyOfRange(pos, pos + len))
                        pos += len
                    }
                    5 -> pos += 4
                    else -> throw IllegalArgumentException("unsupported wire type")
                }
            }
            return ProtoMsg(map)
        }
    }
}

/** 메시지 앞에 varint 길이를 붙이는 프레이밍. */
object Framing {
    fun write(out: OutputStream, payload: ByteArray) {
        var v = payload.size
        val header = ByteArrayOutputStream()
        while (true) {
            if (v and 0x7F.inv() == 0) { header.write(v); break }
            header.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(header.toByteArray() + payload)
        out.flush()
    }

    fun read(input: InputStream): ProtoMsg {
        var len = 0
        var shift = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("connection closed")
            len = len or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 28) throw IllegalArgumentException("bad frame length")
        }
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n < 0) throw EOFException("connection closed")
            read += n
        }
        return ProtoMsg.parse(buf)
    }
}
