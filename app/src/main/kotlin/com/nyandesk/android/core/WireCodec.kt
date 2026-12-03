package com.nyandesk.android.core

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * NyanWire v2: Explicit little-endian, UTF-8 compact binary codec.
 * Wire-identical to `Nyan-Desk/src/core/WireCodec.h` (zero Qt QDataStream dependency).
 *
 * Wire primitives:
 * - bool: 1 byte (0/1)
 * - u8 / u16 / i32 / u32 / i64 / u64: little-endian fixed width
 * - f32: 4-byte IEEE-754 little-endian
 * - f64: 8-byte IEEE-754 little-endian
 * - string: u32 LE byte length + UTF-8 bytes
 * - bytes: u32 LE byte length + raw bytes
 */
class WireWriter(initialCapacity: Int = 128) {
    private val out = ByteArrayOutputStream(initialCapacity)

    fun writeBool(value: Boolean): WireWriter = apply {
        out.write(if (value) 1 else 0)
    }

    fun writeU8(value: Int): WireWriter = apply {
        out.write(value and 0xFF)
    }

    fun writeU16(value: Int): WireWriter = apply {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    fun writeU32(value: Long): WireWriter = apply {
        out.write((value and 0xFFL).toInt())
        out.write(((value ushr 8) and 0xFFL).toInt())
        out.write(((value ushr 16) and 0xFFL).toInt())
        out.write(((value ushr 24) and 0xFFL).toInt())
    }

    fun writeI32(value: Int): WireWriter = writeU32(value.toLong() and 0xFFFFFFFFL)

    fun writeU64(value: Long): WireWriter = apply {
        for (i in 0 until 8) {
            out.write(((value ushr (i * 8)) and 0xFFL).toInt())
        }
    }

    fun writeI64(value: Long): WireWriter = writeU64(value)

    fun writeF32(value: Float): WireWriter = writeI32(java.lang.Float.floatToRawIntBits(value))

    fun writeF64(value: Double): WireWriter = writeI64(java.lang.Double.doubleToRawLongBits(value))

    fun writeBytes(bytes: ByteArray): WireWriter = apply {
        writeU32(bytes.size.toLong())
        if (bytes.isNotEmpty()) {
            out.write(bytes)
        }
    }

    fun writeString(text: String): WireWriter = writeBytes(text.toByteArray(StandardCharsets.UTF_8))

    fun toByteArray(): ByteArray = out.toByteArray()
}

class WireReader(private val data: ByteArray) {
    private var pos: Int = 0

    val remaining: Int get() = data.size - pos

    private fun requireBytes(n: Int) {
        if (n < 0 || pos + n > data.size) {
            throw IllegalArgumentException("Unexpected EOF in WireReader: need $n bytes, remaining ${data.size - pos}")
        }
    }

    fun readBool(): Boolean = readU8() != 0

    fun readU8(): Int {
        requireBytes(1)
        return data[pos++].toInt() and 0xFF
    }

    fun readU16(): Int {
        requireBytes(2)
        val v = (data[pos].toInt() and 0xFF) or
            ((data[pos + 1].toInt() and 0xFF) shl 8)
        pos += 2
        return v
    }

    fun readU32(): Long {
        requireBytes(4)
        val v = (data[pos].toLong() and 0xFFL) or
            ((data[pos + 1].toLong() and 0xFFL) shl 8) or
            ((data[pos + 2].toLong() and 0xFFL) shl 16) or
            ((data[pos + 3].toLong() and 0xFFL) shl 24)
        pos += 4
        return v
    }

    fun readI32(): Int = readU32().toInt()

    fun readU64(): Long {
        requireBytes(8)
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((data[pos + i].toLong() and 0xFFL) shl (i * 8))
        }
        pos += 8
        return v
    }

    fun readI64(): Long = readU64()

    fun readF32(): Float = java.lang.Float.intBitsToFloat(readI32())

    fun readF64(): Double = java.lang.Double.longBitsToDouble(readI64())

    fun readBytes(maxLen: Int = ProtocolConstants.MAX_PACKET_PAYLOAD_SIZE): ByteArray {
        val len = readU32()
        if (len < 0L || len > maxLen.toLong()) {
            throw IllegalArgumentException("WireReader byte array length out of bounds: $len")
        }
        val n = len.toInt()
        requireBytes(n)
        if (n == 0) return ByteArray(0)
        val slice = data.copyOfRange(pos, pos + n)
        pos += n
        return slice
    }

    fun readString(maxLen: Int = 4 * 1024 * 1024): String {
        val bytes = readBytes(maxLen)
        return if (bytes.isEmpty()) "" else String(bytes, StandardCharsets.UTF_8)
    }
}
