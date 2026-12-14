package com.nyandesk.android.core

/**
 * Optional JNI bridge to the shared Rust `Nyan-Desk-Core` (`libnyan_android_ffi.so`).
 *
 * When the native shared library is packaged in `app/src/main/jniLibs/<abi>/libnyan_android_ffi.so`,
 * Kotlin calls directly into the shared Rust crate. When running unit tests on JVM or APKs built
 * without Android NDK `.so` artifacts, every helper transparently falls back to the bit-identical
 * pure-Kotlin implementation.
 */
object NativeCore {
    @Volatile
    private var loaded: Boolean = false

    init {
        loaded = try {
            System.loadLibrary("nyan_android_ffi")
            nativeProtocolVersion().toLong() == ProtocolConstants.PROTOCOL_VERSION
        } catch (_: Throwable) {
            false
        }
    }

    val isLoaded: Boolean get() = loaded

    fun serializeNetworkFeedback(msg: NetworkFeedbackMsg): ByteArray {
        if (loaded) {
            runCatching {
                nativeSerializeNetworkFeedback(
                    lastReceivedFrameId = msg.lastReceivedFrameId,
                    lastFrameTimestampMs = msg.lastFrameTimestampMs,
                    recvBitrateBps = msg.recvBitrateBps.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    decodedFpsX10 = msg.decodedFpsX10,
                    rttMs = msg.rttMs,
                    decodeTimeMs = msg.decodeTimeMs,
                    flags = msg.flags,
                )
            }.getOrNull()?.let { if (it.size == 27) return it }
        }
        return ProtocolCodec.serializeNetworkFeedback(msg)
    }

    @JvmStatic
    external fun nativeProtocolVersion(): Int

    @JvmStatic
    external fun nativeCreateTileDecoder(): Long

    @JvmStatic
    external fun nativeDestroyTileDecoder(handle: Long)

    @JvmStatic
    external fun nativeSerializeNetworkFeedback(
        lastReceivedFrameId: Long,
        lastFrameTimestampMs: Long,
        recvBitrateBps: Int,
        decodedFpsX10: Int,
        rttMs: Int,
        decodeTimeMs: Int,
        flags: Int,
    ): ByteArray
}
