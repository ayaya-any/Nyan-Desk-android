package com.nyandesk.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.nyandesk.android.core.VideoFrameMsg
import com.nyandesk.android.core.WireReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Inflater

/**
 * Tile-Delta video decoder compatible with `Nyan-Desk-Core/crates/nyan-codec/src/tile_delta.rs`.
 * Supports both JPEG tiles (format=0) and Qt `qCompress` zlib BGRA tiles (format=1).
 *
 * Uses double-buffered display snapshots + reusable ARGB scratch buffer to avoid allocating
 * multi-megabyte `Bitmap` objects on every frame while still emitting distinct references
 * for `StateFlow<Bitmap?>` recomposition.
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
    private var backingCanvas: Canvas? = null
    private val displayBuffers = arrayOfNulls<Bitmap>(2)
    private val displayCanvases = arrayOfNulls<Canvas>(2)
    private var displayFlip = 0
    private var argbScratch = IntArray(0)
    private val paint = Paint().apply { isFilterBitmap = false }
    private val ewmaDecodeMs = AtomicInteger(0)
    private val _revision = MutableStateFlow(0L)

    val averageDecodeTimeMs: Int get() = ewmaDecodeMs.get()
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Synchronized
    fun draw(canvas: Canvas) {
        val bmp = backingBitmap ?: return
        if (bmp.isRecycled) return
        canvas.drawBitmap(bmp, null, Rect(0, 0, canvas.width, canvas.height), paint)
    }

    @Synchronized
    fun decode(frame: VideoFrameMsg): Bitmap? {
        if (frame.width <= 0 || frame.height <= 0 || frame.payload.isEmpty()) return null

        val startNs = System.nanoTime()
        val reader = WireReader(frame.payload)
        val flags = runCatching { reader.readU8() }.getOrNull() ?: return null
        val rectCount = runCatching { reader.readU16() }.getOrNull() ?: return null

        var bmp = backingBitmap
        if (bmp == null || bmp.width != frame.width || bmp.height != frame.height || bmp.isRecycled) {
            recycleBuffersLocked()
            bmp = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.BLACK)
            backingBitmap = bmp
            backingCanvas = Canvas(bmp)
            for (idx in 0..1) {
                val snap = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
                displayBuffers[idx] = snap
                displayCanvases[idx] = Canvas(snap)
            }
            displayFlip = 0
        } else if ((flags and 1) != 0 && rectCount == 0) {
            bmp.eraseColor(Color.BLACK)
        }

        val c = backingCanvas ?: return null
        for (i in 0 until rectCount) {
            val x = runCatching { reader.readU16() }.getOrNull() ?: return null
            val y = runCatching { reader.readU16() }.getOrNull() ?: return null
            val w = runCatching { reader.readU16() }.getOrNull() ?: return null
            val h = runCatching { reader.readU16() }.getOrNull() ?: return null
            val fmt = runCatching { reader.readU8() }.getOrNull() ?: return null
            val tileBytes = runCatching { reader.readBytes() }.getOrNull() ?: return null

            if (w <= 0 || h <= 0 || tileBytes.isEmpty()) continue
            if (x + w > frame.width || y + h > frame.height) continue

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
                        if (argbScratch.size < pixelCount) {
                            argbScratch = IntArray(pixelCount)
                        }
                        var src = 0
                        for (p in 0 until pixelCount) {
                            val b = raw[src++].toInt() and 0xFF
                            val g = raw[src++].toInt() and 0xFF
                            val r = raw[src++].toInt() and 0xFF
                            src++ // alpha (Windows RGB32 is opaque)
                            argbScratch[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                        bmp.setPixels(argbScratch, 0, w, x, y, w, h)
                    }
                }
            }
        }

        val slot = displayFlip
        displayFlip = 1 - displayFlip
        val targetSnap = displayBuffers[slot] ?: return null
        displayCanvases[slot]?.drawBitmap(bmp, 0f, 0f, paint)

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceIn(0, 500)
        val prev = ewmaDecodeMs.get()
        ewmaDecodeMs.set(if (prev == 0) elapsedMs else ((prev * 3 + elapsedMs) / 4))
        _revision.value = _revision.value + 1L
        return targetSnap
    }

    @Synchronized
    fun reset() {
        recycleBuffersLocked()
        argbScratch = IntArray(0)
        ewmaDecodeMs.set(0)
    }

    private fun recycleBuffersLocked() {
        // backingBitmap is private to TileDeltaDecoder (never exposed to Compose/RenderThread),
        // whereas displayBuffers are emitted via StateFlow and may still be drawn by HWUI.
        // Drop references to displayBuffers without calling recycle() so GC reclaims them safely.
        backingBitmap?.recycle()
        backingBitmap = null
        backingCanvas = null
        for (idx in 0..1) {
            displayBuffers[idx] = null
            displayCanvases[idx] = null
        }
    }
}
