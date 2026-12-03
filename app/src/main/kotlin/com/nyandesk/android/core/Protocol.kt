package com.nyandesk.android.core

object ProtocolConstants {
    const val PROTOCOL_VERSION: Long = 1L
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
    // Handshake (unencrypted)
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

    // Media
    VideoFrame(0x0200),
    AudioFrame(0x0201),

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

enum class VideoCodecType(val code: Int, val label: String) {
    TileDelta(0, "Tile-Delta"),
    H264(1, "H.264");

    companion object {
        fun fromCode(code: Int): VideoCodecType = entries.firstOrNull { it.code == code } ?: TileDelta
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
)

data class ClientHelloMsg(
    val protocolVersion: Long = ProtocolConstants.PROTOCOL_VERSION,
    val clientName: String = "",
    val deviceId: String = "",
    val clientEcdhPubKey: ByteArray = ByteArray(0),
    val clientNonce: ByteArray = ByteArray(0),
    val tempPasswordProof: ByteArray = ByteArray(0),
    val unattendedProof: ByteArray = ByteArray(0),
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
    val codec: Int = 1,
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
    private fun writeMonitor(w: QDataStreamWriter, m: MonitorInfo) {
        w.writeInt(m.index)
            .writeQString(m.name)
            .writeInt(m.x)
            .writeInt(m.y)
            .writeInt(m.width)
            .writeInt(m.height)
            .writeBool(m.isPrimary)
            .writeQtFloat(m.dpiScale)
    }

    private fun readMonitor(r: QDataStreamReader): MonitorInfo = MonitorInfo(
        index = r.readInt(),
        name = r.readQString(),
        x = r.readInt(),
        y = r.readInt(),
        width = r.readInt(),
        height = r.readInt(),
        isPrimary = r.readBool(),
        dpiScale = r.readQtFloat(),
    )

    fun serializeServerHello(msg: ServerHelloMsg): ByteArray = QDataStreamWriter()
        .writeUInt(msg.protocolVersion)
        .writeQString(msg.hostName)
        .writeQString(msg.deviceId)
        .writeQByteArray(msg.serverEcdhPubKey)
        .writeQByteArray(msg.serverNonce)
        .writeQByteArray(msg.unattendedSalt)
        .writeBool(msg.hasUnattendedPassword)
        .toByteArray()

    fun deserializeServerHello(data: ByteArray): ServerHelloMsg {
        val r = QDataStreamReader(data)
        return ServerHelloMsg(
            protocolVersion = r.readUInt(),
            hostName = r.readQString(),
            deviceId = r.readQString(),
            serverEcdhPubKey = r.readQByteArray(128),
            serverNonce = r.readQByteArray(128),
            unattendedSalt = r.readQByteArray(128),
            hasUnattendedPassword = r.readBool(),
        )
    }

    fun serializeClientHello(msg: ClientHelloMsg): ByteArray = QDataStreamWriter()
        .writeUInt(msg.protocolVersion)
        .writeQString(msg.clientName)
        .writeQString(msg.deviceId)
        .writeQByteArray(msg.clientEcdhPubKey)
        .writeQByteArray(msg.clientNonce)
        .writeQByteArray(msg.tempPasswordProof)
        .writeQByteArray(msg.unattendedProof)
        .toByteArray()

    fun deserializeClientHello(data: ByteArray): ClientHelloMsg {
        val r = QDataStreamReader(data)
        return ClientHelloMsg(
            protocolVersion = r.readUInt(),
            clientName = r.readQString(),
            deviceId = r.readQString(),
            clientEcdhPubKey = r.readQByteArray(128),
            clientNonce = r.readQByteArray(128),
            tempPasswordProof = r.readQByteArray(128),
            unattendedProof = r.readQByteArray(128),
        )
    }

    fun serializeAuthResult(msg: AuthResultMsg): ByteArray {
        val w = QDataStreamWriter()
            .writeBool(msg.accepted)
            .writeQString(msg.errorMessage)
            .writeBool(msg.permissions.allowInput)
            .writeBool(msg.permissions.allowClipboard)
            .writeBool(msg.permissions.allowFileTransfer)
            .writeBool(msg.permissions.allowAudio)
            .writeInt(msg.activeMonitor)
            .writeUInt(msg.monitors.size.toLong())
        for (m in msg.monitors) {
            writeMonitor(w, m)
        }
        return w.toByteArray()
    }

    fun deserializeAuthResult(data: ByteArray): AuthResultMsg {
        val r = QDataStreamReader(data)
        val accepted = r.readBool()
        val errorMessage = r.readQString()
        val permissions = SessionPermissions(
            allowInput = r.readBool(),
            allowClipboard = r.readBool(),
            allowFileTransfer = r.readBool(),
            allowAudio = r.readBool(),
        )
        val activeMonitor = r.readInt()
        val count = r.readUInt().toInt()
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

    fun serializeSessionConfig(msg: SessionConfigMsg): ByteArray = QDataStreamWriter(16)
        .writeUByte(msg.preferredCodec.code)
        .writeUByte(msg.quality.code)
        .writeUByte(msg.targetFps)
        .writeBool(msg.audioEnabled)
        .writeBool(msg.clipboardEnabled)
        .toByteArray()

    fun deserializeSessionConfig(data: ByteArray): SessionConfigMsg {
        val r = QDataStreamReader(data)
        return SessionConfigMsg(
            preferredCodec = VideoCodecType.fromCode(r.readUByte()),
            quality = QualityPreset.fromCode(r.readUByte()),
            targetFps = r.readUByte(),
            audioEnabled = r.readBool(),
            clipboardEnabled = r.readBool(),
        )
    }

    fun deserializeMonitorList(data: ByteArray): Pair<List<MonitorInfo>, Int> {
        val r = QDataStreamReader(data)
        val active = r.readInt()
        val count = r.readUInt().toInt()
        require(count in 0..32) { "Invalid monitor count: $count" }
        val list = List(count) { readMonitor(r) }
        return list to active
    }

    fun serializeVideoFrame(msg: VideoFrameMsg): ByteArray = QDataStreamWriter(32 + msg.payload.size)
        .writeLong(msg.frameId)
        .writeLong(msg.timestampMs)
        .writeUByte(msg.codec.code)
        .writeUShort(msg.width)
        .writeUShort(msg.height)
        .writeInt(msg.monitorIndex)
        .writeBool(msg.isKeyFrame)
        .writeQByteArray(msg.payload)
        .toByteArray()

    fun deserializeVideoFrame(data: ByteArray): VideoFrameMsg {
        val r = QDataStreamReader(data)
        return VideoFrameMsg(
            frameId = r.readLong(),
            timestampMs = r.readLong(),
            codec = VideoCodecType.fromCode(r.readUByte()),
            width = r.readUShort(),
            height = r.readUShort(),
            monitorIndex = r.readInt(),
            isKeyFrame = r.readBool(),
            payload = r.readQByteArray(),
        )
    }

    fun serializeAudioFrame(msg: AudioFrameMsg): ByteArray = QDataStreamWriter(24 + msg.payload.size)
        .writeLong(msg.seq)
        .writeUInt(msg.sampleRate.toLong())
        .writeUByte(msg.channels)
        .writeUByte(msg.codec)
        .writeQByteArray(msg.payload)
        .toByteArray()

    fun deserializeAudioFrame(data: ByteArray): AudioFrameMsg {
        val r = QDataStreamReader(data)
        return AudioFrameMsg(
            seq = r.readLong(),
            sampleRate = r.readUInt().toInt(),
            channels = r.readUByte(),
            codec = r.readUByte(),
            payload = r.readQByteArray(2 * 1024 * 1024),
        )
    }

    fun serializeMouseEvent(msg: MouseEventMsg): ByteArray = QDataStreamWriter(24)
        .writeUByte(msg.action.code)
        .writeDouble(msg.normX)
        .writeDouble(msg.normY)
        .writeInt(msg.wheelDelta)
        .toByteArray()

    fun deserializeMouseEvent(data: ByteArray): MouseEventMsg {
        val r = QDataStreamReader(data)
        return MouseEventMsg(
            action = MouseAction.fromCode(r.readUByte()),
            normX = r.readDouble(),
            normY = r.readDouble(),
            wheelDelta = r.readInt(),
        )
    }

    fun serializeKeyEvent(msg: KeyEventMsg): ByteArray = QDataStreamWriter(12)
        .writeUInt(msg.virtualKey.toLong())
        .writeUShort(msg.scanCode)
        .writeBool(msg.isDown)
        .writeBool(msg.isExtended)
        .toByteArray()

    fun deserializeKeyEvent(data: ByteArray): KeyEventMsg {
        val r = QDataStreamReader(data)
        return KeyEventMsg(
            virtualKey = r.readUInt().toInt(),
            scanCode = r.readUShort(),
            isDown = r.readBool(),
            isExtended = r.readBool(),
        )
    }

    fun serializePing(timestampMs: Long): ByteArray = QDataStreamWriter(8).writeLong(timestampMs).toByteArray()

    fun deserializePong(data: ByteArray): Long = QDataStreamReader(data).readLong()

    fun serializeSwitchMonitor(index: Int): ByteArray = QDataStreamWriter(4).writeInt(index).toByteArray()

    fun serializeSpecialAction(action: SpecialKeyAction): ByteArray = byteArrayOf(action.code.toByte())

    fun serializeFileListRequest(requestId: Long, remotePath: String): ByteArray = QDataStreamWriter()
        .writeUInt(requestId)
        .writeQString(remotePath)
        .toByteArray()

    fun deserializeFileListResponse(data: ByteArray): FileListResponseMsg {
        val r = QDataStreamReader(data)
        val reqId = r.readUInt()
        val currentPath = r.readQString()
        val parentPath = r.readQString()
        val ok = r.readBool()
        val error = r.readQString()
        val count = r.readUInt().toInt()
        require(count in 0..200_000) { "Invalid file entry count: $count" }
        val entries = List(count) {
            RemoteFileEntry(
                name = r.readQString(),
                fullPath = r.readQString(),
                isDir = r.readBool(),
                size = r.readLong(),
                modifiedSecs = r.readLong(),
            )
        }
        return FileListResponseMsg(reqId, currentPath, parentPath, ok, error, entries)
    }

    fun serializeFileMkdirRequest(requestId: Long, parentPath: String, folderName: String): ByteArray =
        QDataStreamWriter()
            .writeUInt(requestId)
            .writeQString(parentPath)
            .writeQString(folderName)
            .toByteArray()

    fun deserializeFileMkdirResponse(data: ByteArray): FileMkdirResponseMsg {
        val r = QDataStreamReader(data)
        return FileMkdirResponseMsg(
            requestId = r.readUInt(),
            ok = r.readBool(),
            error = r.readQString(),
        )
    }

    fun serializeFileTransferOffer(msg: FileTransferOfferMsg): ByteArray = QDataStreamWriter()
        .writeUInt(msg.transferId)
        .writeBool(msg.isDownloadRequest)
        .writeQString(msg.remotePath)
        .writeQString(msg.fileName)
        .writeLong(msg.fileSize)
        .toByteArray()

    fun deserializeFileTransferOffer(data: ByteArray): FileTransferOfferMsg {
        val r = QDataStreamReader(data)
        return FileTransferOfferMsg(
            transferId = r.readUInt(),
            isDownloadRequest = r.readBool(),
            remotePath = r.readQString(),
            fileName = r.readQString(),
            fileSize = r.readLong(),
        )
    }

    fun serializeFileTransferAccept(msg: FileTransferAcceptMsg): ByteArray = QDataStreamWriter()
        .writeUInt(msg.transferId)
        .writeBool(msg.accepted)
        .writeQString(msg.resolvedPath)
        .writeLong(msg.fileSize)
        .writeQString(msg.error)
        .toByteArray()

    fun deserializeFileTransferAccept(data: ByteArray): FileTransferAcceptMsg {
        val r = QDataStreamReader(data)
        return FileTransferAcceptMsg(
            transferId = r.readUInt(),
            accepted = r.readBool(),
            resolvedPath = r.readQString(),
            fileSize = r.readLong(),
            error = r.readQString(),
        )
    }

    fun serializeFileTransferChunk(msg: FileTransferChunkMsg): ByteArray = QDataStreamWriter(24 + msg.data.size)
        .writeUInt(msg.transferId)
        .writeLong(msg.offset)
        .writeQByteArray(msg.data)
        .toByteArray()

    fun deserializeFileTransferChunk(data: ByteArray): FileTransferChunkMsg {
        val r = QDataStreamReader(data)
        return FileTransferChunkMsg(
            transferId = r.readUInt(),
            offset = r.readLong(),
            data = r.readQByteArray(),
        )
    }

    fun serializeFileTransferComplete(msg: FileTransferCompleteMsg): ByteArray = QDataStreamWriter()
        .writeUInt(msg.transferId)
        .writeBool(msg.ok)
        .writeQByteArray(msg.sha256)
        .writeQString(msg.error)
        .toByteArray()

    fun deserializeFileTransferComplete(data: ByteArray): FileTransferCompleteMsg {
        val r = QDataStreamReader(data)
        return FileTransferCompleteMsg(
            transferId = r.readUInt(),
            ok = r.readBool(),
            sha256 = r.readQByteArray(128),
            error = r.readQString(),
        )
    }

    fun serializeFileTransferCancel(msg: FileTransferCancelMsg): ByteArray = QDataStreamWriter()
        .writeUInt(msg.transferId)
        .writeQString(msg.reason)
        .toByteArray()

    fun deserializeFileTransferCancel(data: ByteArray): FileTransferCancelMsg {
        val r = QDataStreamReader(data)
        return FileTransferCancelMsg(
            transferId = r.readUInt(),
            reason = r.readQString(),
        )
    }
}
