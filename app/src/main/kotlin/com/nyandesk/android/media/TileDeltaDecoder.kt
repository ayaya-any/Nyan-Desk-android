package com.nyandesk.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.nyandesk.android.core.QDataStreamReader
import com.nyandesk.android.core.VideoFrameMsg
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * Tile-Delta video decoder compatible with `Nyan-Desk/src/codec/TileDeltaCodec.cpp`.
 * Supports both JPEG tiles (format=0) and Qt `qCompress` zlib BGRA tiles (format=1).
 */
class TileDeltaDecoder {
    companion object {
        private const val TILE_JPEG = 0
        private const val TILE_ZLIB_BGRA = 1

        /** Decompresses Qt `qCompress` stream: `[4B uncompressedLen BE][zlib payload]`. */
        fun qUncompress(data: ByteArray): ByteArray? {
            if (data.size < 5) return null
            val expectedLen = ByteBuffer.wrap(data, 0, 4).order(ByteOrder.BIG_ENDIAN).int
            if (expectedLen <= 0 || expectedLen > 64 * 1024 * 1024) return null

            val out = ByteArray(expectedLen)
            val inflater = Inflater()
            return try {
                inflater.setInput(data, 4, data.size - 4)
                var offset = 0
                while (!inflater.finished() && offset < expectedLen) {
                    val count = inflater.inflate(out, offset, expectedLen - offset)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    }
                    offset += count
                }
                if (offset == expectedLen) out else out.copyOf(offset)
            } catch (_: Exception) {
                null
            } finally {
                inflater.end()
            }
        }
    }

    private var backingBitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private val paint = Paint().apply { isFilterBitmap = false }

    @Synchronized
    fun decode(frame: VideoFrameMsg): Bitmap? {
        if (frame.width <= 0 || frame.height <= 0 || frame.payload.isEmpty()) return null

        val reader = QDataStreamReader(frame.payload)
        val flags = runCatching { reader.readUByte() }.getOrNull() ?: return null
        val rectCount = runCatching { reader.readUShort() }.getOrNull() ?: return null

        var bmp = backingBitmap
        if (bmp == null || bmp.width != frame.width || bmp.height != frame.height || bmp.isRecycled) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.BLACK)
            backingBitmap = bmp
            canvas = Canvas(bmp)
        } else if ((flags and 1) != 0 && rectCount == 0) {
            bmp.eraseColor(Color.BLACK)
        }

        val c = canvas ?: return null
        for (i in 0 until rectCount) {
            val x = runCatching { reader.readUShort() }.getOrNull() ?: return null
            val y = runCatching { reader.readUShort() }.getOrNull() ?: return null
            val w = runCatching { reader.readUShort() }.getOrNull() ?: return null
            val h = runCatching { reader.readUShort() }.getOrNull() ?: return null
            val fmt = runCatching { reader.readUByte() }.getOrNull() ?: return null
            val tileBytes = runCatching { reader.readQByteArray() }.getOrNull() ?: return null

            if (w <= 0 || h <= 0 || tileBytes.isEmpty()) continue

            when (fmt) {
                TILE_JPEG -> {
                    val tileBmp = BitmapFactory.decodeByteArray(tileBytes, 0, tileBytes.size)
                    if (tileBmp != null) {
                        c.drawBitmap(tileBmp, x.toFloat(), y.toFloat(), paint)
                        tileBmp.recycle()
                    }
                }

                TILE_ZLIB_BGRA -> {
                    val raw = qUncompress(tileBytes)
                    val pixelCount = w * h
                    if (raw != null && raw.size >= pixelCount * 4) {
                        val argb = IntArray(pixelCount)
                        var src = 0
                        for (p in 0 until pixelCount) {
                            val b = raw[src++].toInt() and 0xFF
                            val g = raw[src++].toInt() and 0xFF
                            val r = raw[src++].toInt() and 0xFF
                            src++ // alpha (Windows RGB32 is opaque)
                            argb[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                        bmp.setPixels(argb, 0, w, x, y, w, h)
                    }
                }
            }
        }

        // Return an immutable snapshot copy for safe Compose UI rendering
        return bmp.copy(Bitmap.Config.ARGB_8888, false)
    }

    @Synchronized
    fun reset() {
        backingBitmap?.recycle()
        backingBitmap = null
        canvas = null
    }
}
