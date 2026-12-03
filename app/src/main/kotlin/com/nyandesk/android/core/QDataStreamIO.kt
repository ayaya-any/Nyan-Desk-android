package com.nyandesk.android.core

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Bit-for-bit compatible reader/writer for Qt 6 `QDataStream`
 * (`QDataStream::Qt_6_0`, BigEndian, default `DoublePrecision` for float/double).
 */
class QDataStreamWriter(initialCapacity: Int = 256) {
    private val out = ByteArrayOutputStream(initialCapacity)
    private val scratch = ByteArray(8)

    fun writeBool(value: Boolean): QDataStreamWriter {
        out.write(if (value) 1 else 0)
        return this
    }

    fun writeUByte(value: Int): QDataStreamWriter {
        out.write(value and 0xFF)
        return this
    }

    fun writeUShort(value: Int): QDataStreamWriter {
        scratch[0] = ((value ushr 8) and 0xFF).toByte()
        scratch[1] = (value and 0xFF).toByte()
        out.write(scratch, 0, 2)
        return this
    }

    fun writeInt(value: Int): QDataStreamWriter {
        scratch[0] = ((value ushr 24) and 0xFF).toByte()
        scratch[1] = ((value ushr 16) and 0xFF).toByte()
        scratch[2] = ((value ushr 8) and 0xFF).toByte()
        scratch[3] = (value and 0xFF).toByte()
        out.write(scratch, 0, 4)
        return this
    }

    fun writeUInt(value: Long): QDataStreamWriter = writeInt((value and 0xFFFFFFFFL).toInt())

    fun writeLong(value: Long): QDataStreamWriter {
        for (i in 0 until 8) {
            scratch[i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
        out.write(scratch, 0, 8)
        return this
    }

    fun writeDouble(value: Double): QDataStreamWriter = writeLong(java.lang.Double.doubleToRawLongBits(value))

    /** Qt QDataStream default floatingPointPrecision is DoublePrecision (8-byte IEEE 754 double). */
    fun writeQtFloat(value: Float): QDataStreamWriter = writeDouble(value.toDouble())

    fun writeQString(value: String): QDataStreamWriter {
        if (value.isEmpty()) {
            writeInt(0)
            return this
        }
        val utf16Be = value.toByteArray(StandardCharsets.UTF_16BE)
        writeInt(utf16Be.size)
        out.write(utf16Be)
        return this
    }

    fun writeQByteArray(value: ByteArray): QDataStreamWriter {
        writeInt(value.size)
        if (value.isNotEmpty()) {
            out.write(value)
        }
        return this
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

class QDataStreamReader(private val data: ByteArray) {
    private val buf: ByteBuffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)

    val remaining: Int get() = buf.remaining()

    private fun requireBytes(n: Int) {
        if (n < 0 || buf.remaining() < n) {
            throw EOFException("QDataStream underflow: need $n bytes, have ${buf.remaining()}")
        }
    }

    fun readBool(): Boolean {
        requireBytes(1)
        return buf.get().toInt() != 0
    }

    fun readUByte(): Int {
        requireBytes(1)
        return buf.get().toInt() and 0xFF
    }

    fun readUShort(): Int {
        requireBytes(2)
        return buf.short.toInt() and 0xFFFF
    }

    fun readInt(): Int {
        requireBytes(4)
        return buf.int
    }

    fun readUInt(): Long = readInt().toLong() and 0xFFFFFFFFL

    fun readLong(): Long {
        requireBytes(8)
        return buf.long
    }

    fun readDouble(): Double {
        requireBytes(8)
        return buf.double
    }

    /** Qt QDataStream default floatingPointPrecision is DoublePrecision (8-byte IEEE 754 double). */
    fun readQtFloat(): Float = readDouble().toFloat()

    fun readQString(): String {
        val byteLen = readInt()
        if (byteLen == -1 || byteLen == 0) {
            return ""
        }
        if (byteLen < 0 || byteLen > 32 * 1024 * 1024 || (byteLen and 1) != 0) {
            throw IllegalArgumentException("Invalid QString byte length: $byteLen")
        }
        requireBytes(byteLen)
        val raw = ByteArray(byteLen)
        buf.get(raw)
        return String(raw, StandardCharsets.UTF_16BE)
    }

    fun readQByteArray(maxBytes: Int = 32 * 1024 * 1024): ByteArray {
        val len = readInt()
        if (len == -1 || len == 0) {
            return ByteArray(0)
        }
        if (len < 0 || len > maxBytes) {
            throw IllegalArgumentException("Invalid QByteArray length: $len")
        }
        requireBytes(len)
        val out = ByteArray(len)
        buf.get(out)
        return out
    }
}
