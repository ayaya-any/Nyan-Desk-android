package com.nyandesk.android.core

object ProtocolConstants {
    // NyanWire v2: Explicit little-endian UTF-8 binary protocol (zero Qt QDataStream dependency)
    const val PROTOCOL_VERSION: Long = 2L
    const val DEFAULT_LISTEN_PORT: Int = 19527
    const val LAN_DISCOVERY_PORT: Int = 45819
    const val DEFAULT_SIGNAL_PORT: Int = 19528
    const val DEFAULT_STUN_PRIMARY_PORT: Int = 19528
    const val DEFAULT_STUN_SECONDARY_PORT: Int = 19529
    const val DEFAULT_RELAY_PORT: Int = 19530
    const val MAX_PACKET_PAYLOAD_SIZE: Int = 32 * 1024 * 1024
    const val FILE_CHUNK_SIZE: Int = 64 * 1024
    const val FRAME_MAGIC: Int = 0x4E59414E // "NYAN"
    const val FRAME_HEADER_SIZE: Int = 10
}

enum class MsgType(val code: Int) {
    // Handshake: ServerHello and ClientHello are plaintext (authenticated via ECDH + ECDSA identity + PBKDF2/HMAC);
    // AES-256-GCM is activated immediately after ClientHello so AuthResult is the first encrypted frame (s2c seq = 0).
    ServerHello(0x0001),
    ClientHello(0x0002),
    AuthResult(0x0003),

    // Session Control (AES-256-GCM encrypted)
    Ping(0x0100),
    Pong(0x0101),
    SessionConfig(0x0102),
    MonitorList(0x0103),
    SwitchMonitor(0x0104),
    RequestKeyframe(0x0105),
    Disconnect(0x0106),
    NetworkFeedback(0x0107),
    CodecCapabilities(0x0108),
    PathUpgrade(0x0109),

    // Media
    VideoFrame(0x0200),
    AudioFrame(0x0201),
    StillFrame(0x0202),

    // Input & Clipboard
    MouseEvent(0x0300),
    KeyEvent(0x0301),
    SpecialAction(0x0302),
    ClipboardText(0x0303),

    // File Transfer & Remote FS
    FileListRequest(0x0400),
    FileListResponse(0x0401),
    FileMkdirRequest(0x0402),
    FileMkdirResponse(0x0403),
    FileTransferOffer(0x0410),
    FileTransferAccept(0x0411),
    FileTransferChunk(0x0412),
    FileTransferComplete(0x0413),
    FileTransferCancel(0x0414);

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): MsgType? = byCode[code]
    }
}

enum class PacketPriority(val level: Int) {
    Critical(0), // Handshake, Ping/Pong, Feedback, Input, Control
    Audio(1),    // AudioFrame (voice/desktop audio never blocked by video burst)
    Video(2),    // VideoFrame
    Bulk(3);     // Clipboard & File browsing/streaming chunks

    companion object {
        const val TIER_COUNT: Int = 4

        fun forMsgType(type: MsgType): PacketPriority = when (type) {
            MsgType.ServerHello,
            MsgType.ClientHello,
            MsgType.AuthResult,
            MsgType.Ping,
            MsgType.Pong,
            MsgType.SessionConfig,
            MsgType.MonitorList,
            MsgType.SwitchMonitor,
            MsgType.RequestKeyframe,
            MsgType.Disconnect,
            MsgType.NetworkFeedback,
            MsgType.CodecCapabilities,
            MsgType.PathUpgrade,
            MsgType.MouseEvent,
            MsgType.KeyEvent,
            MsgType.SpecialAction,
            -> Critical

            MsgType.AudioFrame -> Audio
            MsgType.VideoFrame,
            MsgType.StillFrame,
            -> Video

            MsgType.ClipboardText,
            MsgType.FileListRequest,
            MsgType.FileListResponse,
            MsgType.FileMkdirRequest,
            MsgType.FileMkdirResponse,
            MsgType.FileTransferOffer,
            MsgType.FileTransferAccept,
            MsgType.FileTransferChunk,
            MsgType.FileTransferComplete,
            MsgType.FileTransferCancel,
            -> Bulk
        }
    }
}

object NetworkFeedbackFlags {
    const val NEED_KEYFRAME: Int = 0x01
    const val DECODER_SLOW: Int = 0x02
    const val CONGESTED: Int = 0x04
}

data class NetworkFeedbackMsg(
    val lastReceivedFrameId: Long = 0L,
    val lastFrameTimestampMs: Long = 0L,
    val recvBitrateBps: Long = 0L,
    val decodedFpsX10: Int = 0,
    val rttMs: Int = 0,
    val decodeTimeMs: Int = 0,
    val flags: Int = 0,
)

object CodecCapBits {
    const val TILE_DELTA: Int = 1 shl 0
    const val H264: Int = 1 shl 1
    const val HEVC: Int = 1 shl 2
    const val AV1: Int = 1 shl 3
    const val HEVC_444: Int = 1 shl 4
    const val HYBRID_STILL: Int = 1 shl 5
    const val UDP_MEDIA_DATAGRAM: Int = 1 shl 6
}

object CodecCapFlags {
    const val AUTO_SELECT: Int = 0x01
    const val PREFER_444: Int = 0x02
    const val ENABLE_HYBRID_STILL: Int = 0x04
    const val ENABLE_UDP_FEC: Int = 0x08
    const val DQ_MASK: Int = 0x30
    const val DQ_LATENCY_FIRST: Int = 0x10
    const val DQ_OFF: Int = 0x20
}

enum class DynamicQualityMode(val code: Int, val label: String) {
    Balanced(0, "均衡自适应"),
    LatencyFirst(1, "低延时优先"),
    Off(2, "锁定原画");

    fun toCapFlags(): Int = when (this) {
        Balanced -> 0
        LatencyFirst -> CodecCapFlags.DQ_LATENCY_FIRST
        Off -> CodecCapFlags.DQ_OFF
    }

    companion object {
        fun fromCode(code: Int): DynamicQualityMode = entries.firstOrNull { it.code == code } ?: Balanced

        fun fromCapFlags(flags: Int): DynamicQualityMode = when (flags and CodecCapFlags.DQ_MASK) {
            CodecCapFlags.DQ_LATENCY_FIRST -> LatencyFirst
            CodecCapFlags.DQ_OFF -> Off
            else -> Balanced
        }
    }
}

/** Optional codec & transport capability exchange (`MsgType.CodecCapabilities = 0x0108`, 12 bytes LE). */
data class CodecCapabilitiesMsg(
    val encodeCaps: Int = CodecCapBits.TILE_DELTA or CodecCapBits.H264,
    val decodeCaps: Int = CodecCapBits.TILE_DELTA or CodecCapBits.H264,
    val maxWidth: Int = 3840,
    val maxHeight: Int = 2160,
    val maxFps: Int = 120,
    val flags: Int = CodecCapFlags.AUTO_SELECT or CodecCapFlags.ENABLE_HYBRID_STILL or CodecCapFlags.ENABLE_UDP_FEC,
    val reserved: Int = 0,
)

enum class VideoCodecType(val code: Int, val label: String) {
    TileDelta(0, "Tile-Delta"),
    H264(1, "H.264"),
    Hevc(2, "H.265"),
    Av1(3, "AV1");

    val capBit: Int
        get() = when (this) {
            TileDelta -> CodecCapBits.TILE_DELTA
            H264 -> CodecCapBits.H264
            Hevc -> CodecCapBits.HEVC
            Av1 -> CodecCapBits.AV1
        }

    val isHardwareStream: Boolean
        get() = this != TileDelta

    companion object {
        fun fromCode(code: Int): VideoCodecType = entries.firstOrNull { it.code == code } ?: TileDelta
    }
}

enum class AudioCodecType(val code: Int, val label: String) {
    PcmS16(0, "PCM"),
    ImaAdpcm(1, "IMA-ADPCM"),
    Opus(2, "Opus 48k");

    companion object {
        fun fromCode(code: Int): AudioCodecType = entries.firstOrNull { it.code == code } ?: ImaAdpcm
    }
}

enum class QualityPreset(val code: Int, val label: String) {
    Smooth(0, "流畅"),
    Balanced(1, "均衡"),
    High(2, "高清"),
    Ultra(3, "超清");

    companion object {
        fun fromCode(code: Int): QualityPreset = entries.firstOrNull { it.code == code } ?: Balanced
    }
}

enum class MouseAction(val code: Int) {
    Move(0),
    LeftDown(1),
    LeftUp(2),
    RightDown(3),
    RightUp(4),
    MiddleDown(5),
    MiddleUp(6),
    X1Down(7),
    X1Up(8),
    X2Down(9),
    X2Up(10),
    WheelVertical(11),
    WheelHorizontal(12);

    companion object {
        fun fromCode(code: Int): MouseAction = entries.firstOrNull { it.code == code } ?: Move
    }
}

enum class SpecialKeyAction(val code: Int, val label: String) {
    CtrlAltDel(0, "Ctrl+Alt+Del"),
    TaskManager(1, "任务管理器"),
    LockWorkstation(2, "锁定屏幕"),
    ShowDesktop(3, "显示桌面"),
    AltTab(4, "Alt+Tab");
}

enum class NatType(val wire: String, val label: String) {
    Unknown("unknown", "NAT 探测中"),
    OpenOrCone("open_or_cone", "Cone NAT (支持打洞)"),
    Symmetric("symmetric", "Symmetric NAT (中继)");

    companion object {
        fun fromWire(value: String): NatType = entries.firstOrNull { it.wire == value } ?: Unknown
    }
}

enum class PunchStrategy(val wire: String, val label: String) {
    Direct("direct", "直连打洞"),
    Ipv6First("ipv6_first", "IPv6 优先双栈穿透"),
    PortPredict("port_predict", "线性端口预测穿透"),
    BirthdaySpray("birthday_spray", "生日悖论多口穿透"),
    TcpSimultaneous("tcp_simultaneous", "TCP 同时打开穿透");

    companion object {
        fun fromWire(value: String): PunchStrategy =
            entries.firstOrNull { it.wire == value } ?: Direct
    }
}

data class MonitorInfo(
    val index: Int = 0,
    val name: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val isPrimary: Boolean = false,
    val dpiScale: Float = 1.0f,
)

data class SessionPermissions(
    val allowInput: Boolean = true,
    val allowClipboard: Boolean = true,
    val allowFileTransfer: Boolean = true,
    val allowAudio: Boolean = true,
)

data class ServerHelloMsg(
    val protocolVersion: Long = ProtocolConstants.PROTOCOL_VERSION,
    val hostName: String = "",
    val deviceId: String = "",
    val serverEcdhPubKey: ByteArray = ByteArray(0),
    val serverNonce: ByteArray = ByteArray(0),
    val unattendedSalt: ByteArray = ByteArray(0),
    val hasUnattendedPassword: Boolean = false,
    val identityPubKey: ByteArray = ByteArray(0),
    val identitySignature: ByteArray = ByteArray(0),
)

data class ClientHelloMsg(
    val protocolVersion: Long = ProtocolConstants.PROTOCOL_VERSION,
    val clientName: String = "",
    val deviceId: String = "",
    val clientEcdhPubKey: ByteArray = ByteArray(0),
    val clientNonce: ByteArray = ByteArray(0),
    val tempPasswordProof: ByteArray = ByteArray(0),
    val unattendedProof: ByteArray = ByteArray(0),
    val sameAccountProof: ByteArray = ByteArray(0),
)

data class AuthResultMsg(
    val accepted: Boolean = false,
    val errorMessage: String = "",
    val permissions: SessionPermissions = SessionPermissions(),
    val monitors: List<MonitorInfo> = emptyList(),
    val activeMonitor: Int = 0,
)

data class SessionConfigMsg(
    val preferredCodec: VideoCodecType = VideoCodecType.H264,
    val quality: QualityPreset = QualityPreset.Balanced,
    val targetFps: Int = 30,
    val audioEnabled: Boolean = true,
    val clipboardEnabled: Boolean = true,
    val preferredAudioCodec: AudioCodecType = AudioCodecType.Opus,
)

data class VideoFrameMsg(
    val frameId: Long = 0,
    val timestampMs: Long = 0,
    val codec: VideoCodecType = VideoCodecType.TileDelta,
    val width: Int = 0,
    val height: Int = 0,
    val monitorIndex: Int = 0,
    val isKeyFrame: Boolean = false,
    val payload: ByteArray = ByteArray(0),
)

data class AudioFrameMsg(
    val seq: Long = 0,
    val sampleRate: Int = 48000,
    val channels: Int = 2,
    val codec: Int = AudioCodecType.Opus.code,
    val payload: ByteArray = ByteArray(0),
)

data class MouseEventMsg(
    val action: MouseAction = MouseAction.Move,
    val normX: Double = 0.0,
    val normY: Double = 0.0,
    val wheelDelta: Int = 0,
)

data class KeyEventMsg(
    val virtualKey: Int = 0,
    val scanCode: Int = 0,
    val isDown: Boolean = false,
    val isExtended: Boolean = false,
)

data class RemoteFileEntry(
    val name: String,
    val fullPath: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedSecs: Long,
)

data class FileListResponseMsg(
    val requestId: Long,
    val currentPath: String,
    val parentPath: String,
    val ok: Boolean,
    val error: String,
    val entries: List<RemoteFileEntry>,
)

data class FileMkdirResponseMsg(
    val requestId: Long,
    val ok: Boolean,
    val error: String,
)

data class FileTransferOfferMsg(
    val transferId: Long,
    val isDownloadRequest: Boolean,
    val remotePath: String,
    val fileName: String,
    val fileSize: Long,
)

data class FileTransferAcceptMsg(
    val transferId: Long,
    val accepted: Boolean,
    val resolvedPath: String,
    val fileSize: Long,
    val error: String,
)

data class FileTransferChunkMsg(
    val transferId: Long,
    val offset: Long,
    val data: ByteArray,
)

data class FileTransferCompleteMsg(
    val transferId: Long,
    val ok: Boolean,
    val sha256: ByteArray = ByteArray(0),
    val error: String = "",
)

data class FileTransferCancelMsg(
    val transferId: Long,
    val reason: String,
)

object ProtocolCodec {
    private fun writeMonitor(w: WireWriter, m: MonitorInfo) {
        w.writeI32(m.index)
            .writeString(m.name)
            .writeI32(m.x)
            .writeI32(m.y)
            .writeI32(m.width)
            .writeI32(m.height)
            .writeBool(m.isPrimary)
            .writeF32(m.dpiScale)
    }

    private fun readMonitor(r: WireReader): MonitorInfo = MonitorInfo(
        index = r.readI32(),
        name = r.readString(),
        x = r.readI32(),
        y = r.readI32(),
        width = r.readI32(),
        height = r.readI32(),
        isPrimary = r.readBool(),
        dpiScale = r.readF32(),
    )

    fun serializeServerHello(msg: ServerHelloMsg): ByteArray = WireWriter(320)
        .writeU32(msg.protocolVersion)
        .writeString(msg.hostName)
        .writeString(msg.deviceId)
        .writeBytes(msg.serverEcdhPubKey)
        .writeBytes(msg.serverNonce)
        .writeBytes(msg.unattendedSalt)
        .writeBool(msg.hasUnattendedPassword)
        .writeBytes(msg.identityPubKey)
        .writeBytes(msg.identitySignature)
        .toByteArray()

    fun deserializeServerHello(data: ByteArray): ServerHelloMsg {
        val r = WireReader(data)
        return ServerHelloMsg(
            protocolVersion = r.readU32(),
            hostName = r.readString(),
            deviceId = r.readString(),
            serverEcdhPubKey = r.readBytes(128),
            serverNonce = r.readBytes(128),
            unattendedSalt = r.readBytes(128),
            hasUnattendedPassword = r.readBool(),
            identityPubKey = r.readBytes(128),
            identitySignature = r.readBytes(128),
        )
    }

    fun serializeClientHello(msg: ClientHelloMsg): ByteArray {
        val w = WireWriter(296)
            .writeU32(msg.protocolVersion)
            .writeString(msg.clientName)
            .writeString(msg.deviceId)
            .writeBytes(msg.clientEcdhPubKey)
            .writeBytes(msg.clientNonce)
            .writeBytes(msg.tempPasswordProof)
            .writeBytes(msg.unattendedProof)
        if (msg.sameAccountProof.isNotEmpty()) {
            w.writeBytes(msg.sameAccountProof)
        }
        return w.toByteArray()
    }

    fun deserializeClientHello(data: ByteArray): ClientHelloMsg {
        val r = WireReader(data)
        val protocolVersion = r.readU32()
        val clientName = r.readString()
        val deviceId = r.readString()
        val clientEcdhPubKey = r.readBytes(128)
        val clientNonce = r.readBytes(128)
        val tempPasswordProof = r.readBytes(128)
        val unattendedProof = r.readBytes(128)
        val sameAccountProof = if (r.remaining >= 4) r.readBytes(128) else ByteArray(0)
        return ClientHelloMsg(
            protocolVersion = protocolVersion,
            clientName = clientName,
            deviceId = deviceId,
            clientEcdhPubKey = clientEcdhPubKey,
            clientNonce = clientNonce,
            tempPasswordProof = tempPasswordProof,
            unattendedProof = unattendedProof,
            sameAccountProof = sameAccountProof,
        )
    }

    fun serializeAuthResult(msg: AuthResultMsg): ByteArray {
        val w = WireWriter(128 + msg.monitors.size * 64)
            .writeBool(msg.accepted)
            .writeString(msg.errorMessage)
            .writeBool(msg.permissions.allowInput)
            .writeBool(msg.permissions.allowClipboard)
            .writeBool(msg.permissions.allowFileTransfer)
            .writeBool(msg.permissions.allowAudio)
            .writeI32(msg.activeMonitor)
            .writeU32(msg.monitors.size.toLong())
        for (m in msg.monitors) {
            writeMonitor(w, m)
        }
        return w.toByteArray()
    }

    fun deserializeAuthResult(data: ByteArray): AuthResultMsg {
        val r = WireReader(data)
        val accepted = r.readBool()
        val errorMessage = r.readString()
        val permissions = SessionPermissions(
            allowInput = r.readBool(),
            allowClipboard = r.readBool(),
            allowFileTransfer = r.readBool(),
            allowAudio = r.readBool(),
        )
        val activeMonitor = r.readI32()
        val count = r.readU32().toInt()
        require(count in 0..32) { "Invalid monitor count: $count" }
        val monitors = List(count) { readMonitor(r) }
        return AuthResultMsg(
            accepted = accepted,
            errorMessage = errorMessage,
            permissions = permissions,
            monitors = monitors,
            activeMonitor = activeMonitor,
        )
    }

    fun serializeSessionConfig(msg: SessionConfigMsg): ByteArray = WireWriter(16)
        .writeU8(msg.preferredCodec.code)
        .writeU8(msg.quality.code)
        .writeU8(msg.targetFps)
        .writeBool(msg.audioEnabled)
        .writeBool(msg.clipboardEnabled)
        .writeU8(msg.preferredAudioCodec.code)
        .toByteArray()

    fun deserializeSessionConfig(data: ByteArray): SessionConfigMsg {
        val r = WireReader(data)
        val codec = VideoCodecType.fromCode(r.readU8())
        val quality = QualityPreset.fromCode(r.readU8())
        val fps = r.readU8()
        val audio = r.readBool()
        val clipboard = r.readBool()
        val audioCodec = if (r.remaining >= 1) AudioCodecType.fromCode(r.readU8()) else AudioCodecType.ImaAdpcm
        return SessionConfigMsg(
            preferredCodec = codec,
            quality = quality,
            targetFps = fps,
            audioEnabled = audio,
            clipboardEnabled = clipboard,
            preferredAudioCodec = audioCodec,
        )
    }

    fun deserializeMonitorList(data: ByteArray): Pair<List<MonitorInfo>, Int> {
        val r = WireReader(data)
        val active = r.readI32()
        val count = r.readU32().toInt()
        require(count in 0..32) { "Invalid monitor count: $count" }
        val list = List(count) { readMonitor(r) }
        return list to active
    }

    fun serializeVideoFrame(msg: VideoFrameMsg): ByteArray = WireWriter(32 + msg.payload.size)
        .writeU64(msg.frameId)
        .writeI64(msg.timestampMs)
        .writeU8(msg.codec.code)
        .writeU16(msg.width)
        .writeU16(msg.height)
        .writeI32(msg.monitorIndex)
        .writeBool(msg.isKeyFrame)
        .writeBytes(msg.payload)
        .toByteArray()

    fun deserializeVideoFrame(data: ByteArray): VideoFrameMsg {
        val r = WireReader(data)
        return VideoFrameMsg(
            frameId = r.readU64(),
            timestampMs = r.readI64(),
            codec = VideoCodecType.fromCode(r.readU8()),
            width = r.readU16(),
            height = r.readU16(),
            monitorIndex = r.readI32(),
            isKeyFrame = r.readBool(),
            payload = r.readBytes(),
        )
    }

    fun serializeAudioFrame(msg: AudioFrameMsg): ByteArray = WireWriter(24 + msg.payload.size)
        .writeU64(msg.seq)
        .writeU32(msg.sampleRate.toLong())
        .writeU8(msg.channels)
        .writeU8(msg.codec)
        .writeBytes(msg.payload)
        .toByteArray()

    fun deserializeAudioFrame(data: ByteArray): AudioFrameMsg {
        val r = WireReader(data)
        return AudioFrameMsg(
            seq = r.readU64(),
            sampleRate = r.readU32().toInt(),
            channels = r.readU8(),
            codec = r.readU8(),
            payload = r.readBytes(2 * 1024 * 1024),
        )
    }

    fun serializeMouseEvent(msg: MouseEventMsg): ByteArray = WireWriter(24)
        .writeU8(msg.action.code)
        .writeF64(msg.normX)
        .writeF64(msg.normY)
        .writeI32(msg.wheelDelta)
        .toByteArray()

    fun deserializeMouseEvent(data: ByteArray): MouseEventMsg {
        val r = WireReader(data)
        return MouseEventMsg(
            action = MouseAction.fromCode(r.readU8()),
            normX = r.readF64(),
            normY = r.readF64(),
            wheelDelta = r.readI32(),
        )
    }

    fun serializeKeyEvent(msg: KeyEventMsg): ByteArray = WireWriter(12)
        .writeU32(msg.virtualKey.toLong())
        .writeU16(msg.scanCode)
        .writeBool(msg.isDown)
        .writeBool(msg.isExtended)
        .toByteArray()

    fun deserializeKeyEvent(data: ByteArray): KeyEventMsg {
        val r = WireReader(data)
        return KeyEventMsg(
            virtualKey = r.readU32().toInt(),
            scanCode = r.readU16(),
            isDown = r.readBool(),
            isExtended = r.readBool(),
        )
    }

    fun serializePing(timestampMs: Long, lastRttMs: Int = 0): ByteArray = WireWriter(12)
        .writeI64(timestampMs)
        .writeU32(lastRttMs.coerceAtLeast(0).toLong())
        .toByteArray()

    fun deserializePong(data: ByteArray): Long {
        val r = WireReader(data)
        return r.readI64()
    }

    fun serializeNetworkFeedback(msg: NetworkFeedbackMsg): ByteArray = WireWriter(27)
        .writeU64(msg.lastReceivedFrameId)
        .writeI64(msg.lastFrameTimestampMs)
        .writeU32(msg.recvBitrateBps.coerceIn(0L, 0xFFFF_FFFFL))
        .writeU16(msg.decodedFpsX10.coerceIn(0, 0xFFFF))
        .writeU16(msg.rttMs.coerceIn(0, 0xFFFF))
        .writeU16(msg.decodeTimeMs.coerceIn(0, 0xFFFF))
        .writeU8(msg.flags and 0xFF)
        .toByteArray()

    fun deserializeNetworkFeedback(data: ByteArray): NetworkFeedbackMsg {
        val r = WireReader(data)
        return NetworkFeedbackMsg(
            lastReceivedFrameId = r.readU64(),
            lastFrameTimestampMs = r.readI64(),
            recvBitrateBps = r.readU32(),
            decodedFpsX10 = r.readU16(),
            rttMs = r.readU16(),
            decodeTimeMs = r.readU16(),
            flags = r.readU8(),
        )
    }

    fun serializeCodecCapabilities(msg: CodecCapabilitiesMsg): ByteArray = WireWriter(12)
        .writeU16(msg.encodeCaps and 0xFFFF)
        .writeU16(msg.decodeCaps and 0xFFFF)
        .writeU16(msg.maxWidth and 0xFFFF)
        .writeU16(msg.maxHeight and 0xFFFF)
        .writeU8(msg.maxFps and 0xFF)
        .writeU8(msg.flags and 0xFF)
        .writeU16(msg.reserved and 0xFFFF)
        .toByteArray()

    fun deserializeCodecCapabilities(data: ByteArray): CodecCapabilitiesMsg {
        val r = WireReader(data)
        return CodecCapabilitiesMsg(
            encodeCaps = r.readU16(),
            decodeCaps = r.readU16(),
            maxWidth = r.readU16(),
            maxHeight = r.readU16(),
            maxFps = r.readU8(),
            flags = r.readU8(),
            reserved = if (r.remaining >= 2) r.readU16() else 0,
        )
    }

    /** Deterministic codec selection bit-identical to Rust `nyan_wire::negotiate_video_codec`. */
    fun negotiateVideoCodec(
        hostEncodeCaps: Int,
        clientDecodeCaps: Int,
        requested: VideoCodecType,
        autoSelect: Boolean,
    ): VideoCodecType = negotiateVideoCodecForFps(
        hostEncodeCaps = hostEncodeCaps,
        clientDecodeCaps = clientDecodeCaps,
        requested = requested,
        autoSelect = autoSelect,
        targetFps = 60,
    )

    /**
     * Frame-rate-aware deterministic codec selection matching Rust
     * `nyan_wire::negotiate_video_codec_for_fps`: at 90/120 FPS prefer low-latency
     * HEVC > H.264 > AV1 > TileDelta; otherwise AV1 > HEVC > H.264 > TileDelta.
     */
    fun negotiateVideoCodecForFps(
        hostEncodeCaps: Int,
        clientDecodeCaps: Int,
        requested: VideoCodecType,
        autoSelect: Boolean,
        targetFps: Int,
    ): VideoCodecType {
        val common = hostEncodeCaps and clientDecodeCaps
        if (!autoSelect && (common and requested.capBit) != 0) {
            return requested
        }
        return if (targetFps >= 90) {
            when {
                (common and CodecCapBits.HEVC) != 0 -> VideoCodecType.Hevc
                (common and CodecCapBits.H264) != 0 -> VideoCodecType.H264
                (common and CodecCapBits.AV1) != 0 -> VideoCodecType.Av1
                else -> VideoCodecType.TileDelta
            }
        } else {
            when {
                (common and CodecCapBits.AV1) != 0 -> VideoCodecType.Av1
                (common and CodecCapBits.HEVC) != 0 -> VideoCodecType.Hevc
                (common and CodecCapBits.H264) != 0 -> VideoCodecType.H264
                else -> VideoCodecType.TileDelta
            }
        }
    }

    fun serializeSwitchMonitor(index: Int): ByteArray = WireWriter(4).writeI32(index).toByteArray()

    fun serializeSpecialAction(action: SpecialKeyAction): ByteArray = byteArrayOf(action.code.toByte())

    fun serializeFileListRequest(requestId: Long, remotePath: String): ByteArray = WireWriter(64)
        .writeU32(requestId)
        .writeString(remotePath)
        .toByteArray()

    fun deserializeFileListResponse(data: ByteArray): FileListResponseMsg {
        val r = WireReader(data)
        val reqId = r.readU32()
        val currentPath = r.readString()
        val parentPath = r.readString()
        val ok = r.readBool()
        val error = r.readString()
        val count = r.readU32().toInt()
        require(count in 0..200_000) { "Invalid file entry count: $count" }
        val entries = List(count) {
            RemoteFileEntry(
                name = r.readString(),
                fullPath = r.readString(),
                isDir = r.readBool(),
                size = r.readI64(),
                modifiedSecs = r.readI64(),
            )
        }
        return FileListResponseMsg(reqId, currentPath, parentPath, ok, error, entries)
    }

    fun serializeFileMkdirRequest(requestId: Long, parentPath: String, folderName: String): ByteArray =
        WireWriter(64)
            .writeU32(requestId)
            .writeString(parentPath)
            .writeString(folderName)
            .toByteArray()

    fun deserializeFileMkdirResponse(data: ByteArray): FileMkdirResponseMsg {
        val r = WireReader(data)
        return FileMkdirResponseMsg(
            requestId = r.readU32(),
            ok = r.readBool(),
            error = r.readString(),
        )
    }

    fun serializeFileTransferOffer(msg: FileTransferOfferMsg): ByteArray = WireWriter(128)
        .writeU32(msg.transferId)
        .writeBool(msg.isDownloadRequest)
        .writeString(msg.remotePath)
        .writeString(msg.fileName)
        .writeI64(msg.fileSize)
        .toByteArray()

    fun deserializeFileTransferOffer(data: ByteArray): FileTransferOfferMsg {
        val r = WireReader(data)
        return FileTransferOfferMsg(
            transferId = r.readU32(),
            isDownloadRequest = r.readBool(),
            remotePath = r.readString(),
            fileName = r.readString(),
            fileSize = r.readI64(),
        )
    }

    fun serializeFileTransferAccept(msg: FileTransferAcceptMsg): ByteArray = WireWriter(128)
        .writeU32(msg.transferId)
        .writeBool(msg.accepted)
        .writeString(msg.resolvedPath)
        .writeI64(msg.fileSize)
        .writeString(msg.error)
        .toByteArray()

    fun deserializeFileTransferAccept(data: ByteArray): FileTransferAcceptMsg {
        val r = WireReader(data)
        return FileTransferAcceptMsg(
            transferId = r.readU32(),
            accepted = r.readBool(),
            resolvedPath = r.readString(),
            fileSize = r.readI64(),
            error = r.readString(),
        )
    }

    fun serializeFileTransferChunk(msg: FileTransferChunkMsg): ByteArray = WireWriter(24 + msg.data.size)
        .writeU32(msg.transferId)
        .writeI64(msg.offset)
        .writeBytes(msg.data)
        .toByteArray()

    fun deserializeFileTransferChunk(data: ByteArray): FileTransferChunkMsg {
        val r = WireReader(data)
        return FileTransferChunkMsg(
            transferId = r.readU32(),
            offset = r.readI64(),
            data = r.readBytes(),
        )
    }

    fun serializeFileTransferComplete(msg: FileTransferCompleteMsg): ByteArray = WireWriter(128)
        .writeU32(msg.transferId)
        .writeBool(msg.ok)
        .writeBytes(msg.sha256)
        .writeString(msg.error)
        .toByteArray()

    fun deserializeFileTransferComplete(data: ByteArray): FileTransferCompleteMsg {
        val r = WireReader(data)
        return FileTransferCompleteMsg(
            transferId = r.readU32(),
            ok = r.readBool(),
            sha256 = r.readBytes(128),
            error = r.readString(),
        )
    }

    fun serializeFileTransferCancel(msg: FileTransferCancelMsg): ByteArray = WireWriter(64)
        .writeU32(msg.transferId)
        .writeString(msg.reason)
        .toByteArray()

    fun deserializeFileTransferCancel(data: ByteArray): FileTransferCancelMsg {
        val r = WireReader(data)
        return FileTransferCancelMsg(
            transferId = r.readU32(),
            reason = r.readString(),
        )
    }
}
