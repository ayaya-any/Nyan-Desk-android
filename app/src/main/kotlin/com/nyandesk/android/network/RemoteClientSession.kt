package com.nyandesk.android.network

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.view.Surface
import com.nyandesk.android.core.AudioCodecType
import com.nyandesk.android.core.ClientHelloMsg
import com.nyandesk.android.core.CodecCapBits
import com.nyandesk.android.core.CodecCapFlags
import com.nyandesk.android.core.CodecCapabilitiesMsg
import com.nyandesk.android.core.DynamicQualityMode
import com.nyandesk.android.core.EcdhP256KeyPair
import com.nyandesk.android.core.KeyEventMsg
import com.nyandesk.android.core.MonitorInfo
import com.nyandesk.android.core.MouseAction
import com.nyandesk.android.core.MouseEventMsg
import com.nyandesk.android.core.MsgType
import com.nyandesk.android.core.NativeCore
import com.nyandesk.android.core.NetworkFeedbackFlags
import com.nyandesk.android.core.NetworkFeedbackMsg
import com.nyandesk.android.core.NyanCrypto
import com.nyandesk.android.core.ProtocolCodec
import com.nyandesk.android.core.ProtocolConstants
import com.nyandesk.android.core.SessionConfigMsg
import com.nyandesk.android.core.SessionKeys
import com.nyandesk.android.core.SessionPermissions
import com.nyandesk.android.core.SpecialKeyAction
import com.nyandesk.android.core.VideoCodecType
import com.nyandesk.android.core.WindowsKeyCodes
import com.nyandesk.android.media.AudioPlaybackEngine
import com.nyandesk.android.media.H264HardwareDecoder
import com.nyandesk.android.media.ImaAdpcmStereoDecoder
import com.nyandesk.android.media.OpusAudioDecoder
import com.nyandesk.android.media.TileDeltaDecoder
import com.nyandesk.android.transfer.RemoteBrowserState
import com.nyandesk.android.transfer.RemoteFileController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class SessionPhase {
    Idle,
    Connecting,
    Authenticating,
    Connected,
    Failed,
    Disconnected,
}

data class SessionStats(
    val rttMs: Int = 0,
    val fps: Int = 0,
    val mbps: Double = 0.0,
    val codecName: String = "等待画面",
    val audioCodecName: String = "",
    val transportLabel: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val stillFrameActive: Boolean = false,
    val udpFecActive: Boolean = false,
    val fecRecoveredFrames: Long = 0L,
    val renderScalePct: Int = 100,
)

data class SessionUiState(
    val phase: SessionPhase = SessionPhase.Idle,
    val statusText: String = "",
    val errorText: String? = null,
    val remoteHostName: String = "",
    val remoteDeviceId: String = "",
    val hostIdentityFingerprint: String = "",
    val permissions: SessionPermissions = SessionPermissions(),
    val monitors: List<MonitorInfo> = emptyList(),
    val activeMonitor: Int = 0,
    val config: SessionConfigMsg = SessionConfigMsg(),
    val activeVideoCodec: VideoCodecType = VideoCodecType.H264,
    val autoSelectCodec: Boolean = true,
    val dynamicQualityMode: DynamicQualityMode = DynamicQualityMode.Balanced,
    val localDecodeCaps: Int = CodecCapBits.TILE_DELTA or CodecCapBits.H264,
    val peerEncodeCaps: Int = 0,
    val stats: SessionStats = SessionStats(),
    val audioMuted: Boolean = false,
)

/**
 * Full remote-control client session engine (Controller-only, NyanWire v2).
 * Handles Direct IPv4/IPv6 TCP & Rendezvous (IPv6-first P2P UDP / TCP Relay),
 * ECDSA-P256 TOFU host verification + ECDH-P256 + PBKDF2-HMAC-SHA256 + AES-256-GCM,
 * hardware H.264 / Tile-Delta decoding, Opus 48 kbps & 10-byte IMA-ADPCM audio, input, clipboard, and files.
 */
class RemoteClientSession(
    private val context: Context,
    private val clientNameProvider: () -> String,
    private val clientDeviceIdProvider: () -> String,
    private val trustedHostLookup: (String) -> String? = { null },
    private val trustHostRecorder: (String, String) -> Unit = { _, _ -> },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Strictly ordered single-consumer FIFO channel on Dispatchers.IO so input events (Down -> Up),
    // text paste sequences, and file browser requests never race or write on Android's main thread.
    private val outgoingChannel = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for (op in outgoingChannel) {
                runCatching { op() }
            }
        }
    }

    private fun enqueueOutgoing(block: suspend () -> Unit): Boolean =
        outgoingChannel.trySend(block).isSuccess

    private val localDecodeCaps: Int = H264HardwareDecoder.probeDecodeCaps()
    @Volatile
    private var effectiveDecodeCaps: Int = localDecodeCaps

    private val _uiState = MutableStateFlow(SessionUiState(localDecodeCaps = localDecodeCaps))
    val uiState: StateFlow<SessionUiState> = _uiState.asStateFlow()

    private val _tileBitmap = MutableStateFlow<Bitmap?>(null)
    val tileBitmap: StateFlow<Bitmap?> = _tileBitmap.asStateFlow()

    private val _stillOverlayBitmap = MutableStateFlow<Bitmap?>(null)
    val stillOverlayBitmap: StateFlow<Bitmap?> = _stillOverlayBitmap.asStateFlow()

    private val _fileBrowserState = MutableStateFlow(RemoteBrowserState())
    val fileBrowserState: StateFlow<RemoteBrowserState> = _fileBrowserState.asStateFlow()

    @Volatile
    private var connection: SecureConnection? = null
    private var fileController: RemoteFileController? = null
    private var fileForwardJob: Job? = null
    private var connectJob: Job? = null
    private var handshakeTimeoutJob: Job? = null
    private var pingJob: Job? = null
    private var feedbackJob: Job? = null
    private var statsJob: Job? = null
    private var upgradeJob: Job? = null
    @Volatile
    private var lastRxMessageMs: Long = 0L

    private var ecdh: EcdhP256KeyPair? = null
    @Volatile
    private var pendingKeys: SessionKeys? = null
    @Volatile
    private var peerHostCaps: CodecCapabilitiesMsg? = null
    private var targetHostHint: String = ""
    @Volatile
    private var expectedDeviceId: String = ""
    private var password: String = ""
    @Volatile
    private var sameAccountAuthToken: String = ""
    private var config: SessionConfigMsg = SessionConfigMsg()

    private val manualDisconnect = AtomicBoolean(false)
    @Volatile
    private var authenticated = false

    private val framesThisSecond = AtomicInteger(0)
    private val framesInFeedbackWindow = AtomicInteger(0)
    private val needKeyframeFlag = AtomicBoolean(false)
    @Volatile
    private var lastReceivedFrameId = 0L
    @Volatile
    private var lastFrameTimestampMs = 0L
    @Volatile
    private var lastFeedbackRxBytes = 0L
    @Volatile
    private var lastFeedbackTimeMs = 0L
    @Volatile
    private var lastMouseMoveSentMs = 0L
    @Volatile
    private var lastRttMs = 0
    @Volatile
    private var lastRxBytes = 0L
    @Volatile
    private var lastVideoW = 0
    @Volatile
    private var lastVideoH = 0
    @Volatile
    private var lastCodecName = "等待画面"
    @Volatile
    private var lastAudioCodecName = ""
    @Volatile
    private var lastClipboardHash = ByteArray(0)
    @Volatile
    private var preferredAutoSelectCodec = true
    @Volatile
    private var autoSelectCodec = true
    @Volatile
    private var dynamicQualityMode = DynamicQualityMode.Balanced
    @Volatile
    private var lastRenderScalePct = 100
    @Volatile
    private var stillFrameActive = false
    @Volatile
    private var udpFecActive = false
    @Volatile
    private var audioDowngradedToAdpcm = false

    private val tileDecoder = TileDeltaDecoder()
    private val audioEngine = AudioPlaybackEngine()
    private val opusDecoder = OpusAudioDecoder()
    private val h264Decoder: H264HardwareDecoder = H264HardwareDecoder(
        onNeedKeyframe = { requestKeyframe() },
        onHardwareFailure = { reason ->
            if (authenticated) {
                val active = _uiState.value.activeVideoCodec
                // Strip the failed codec bit so future negotiation never picks it again in this session
                effectiveDecodeCaps = effectiveDecodeCaps and active.capBit.inv()
                val nextCodec = when (active) {
                    VideoCodecType.Av1 -> {
                        if ((effectiveDecodeCaps and CodecCapBits.HEVC) != 0) VideoCodecType.Hevc else VideoCodecType.H264
                    }
                    VideoCodecType.Hevc -> VideoCodecType.H264
                    else -> VideoCodecType.TileDelta
                }
                if (nextCodec.isHardwareStream) {
                    // Clear MediaCodec failure latch so the fallback HW codec can initialize cleanly
                    h264Decoder.reset()
                }
                autoSelectCodec = false
                config = config.copy(preferredCodec = nextCodec)
                _uiState.value = _uiState.value.copy(
                    config = config,
                    autoSelectCodec = false,
                    localDecodeCaps = effectiveDecodeCaps,
                    statusText = "${active.label} 硬解不可用($reason)，已自动回退至 ${nextCodec.label}",
                )
                scope.launch {
                    val conn = connection ?: return@launch
                    sendCodecCapabilities(conn)
                    conn.sendMessage(
                        MsgType.SessionConfig,
                        ProtocolCodec.serializeSessionConfig(effectiveSessionConfig(config)),
                    )
                }
            }
        },
    )

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
    }

    fun connectDirect(
        host: String,
        port: Int,
        password: String,
        initialConfig: SessionConfigMsg,
    ) {
        disconnect(silent = true)
        manualDisconnect.set(false)
        this.targetHostHint = host.trim().trim('[', ']')
        this.expectedDeviceId = ""
        this.password = password
        this.sameAccountAuthToken = ""
        this.config = initialConfig
        _uiState.value = SessionUiState(
            phase = SessionPhase.Connecting,
            statusText = "正在直连 ${ReliableUdpChannel.formatEndpoint(host, port)} ...",
            config = initialConfig,
            activeVideoCodec = initialConfig.preferredCodec,
            autoSelectCodec = autoSelectCodec,
            dynamicQualityMode = dynamicQualityMode,
            localDecodeCaps = localDecodeCaps,
        )

        connectJob = scope.launch {
            try {
                val transport = TcpByteTransport.connect(host.trim().trim('[', ']'), port)
                attachAndStart(transport)
            } catch (e: Exception) {
                if (!manualDisconnect.get()) {
                    failSession("直连失败: ${e.message ?: "无法连接到目标主机"}")
                }
            }
        }
    }

    fun connectViaRendezvous(
        rendezvous: RendezvousClient,
        targetDeviceId: String,
        password: String,
        initialConfig: SessionConfigMsg,
        preferP2p: Boolean,
    ) {
        disconnect(silent = true)
        manualDisconnect.set(false)
        val normExpected = targetDeviceId.filter { it.isLetterOrDigit() }
        this.expectedDeviceId = normExpected
        this.targetHostHint = normExpected.ifEmpty { targetDeviceId.trim() }
        this.password = password
        this.sameAccountAuthToken = ""
        this.config = initialConfig
        _uiState.value = SessionUiState(
            phase = SessionPhase.Connecting,
            statusText = "正在通过中继服务查找设备 $targetDeviceId ...",
            config = initialConfig,
            activeVideoCodec = initialConfig.preferredCodec,
            autoSelectCodec = autoSelectCodec,
            dynamicQualityMode = dynamicQualityMode,
            localDecodeCaps = localDecodeCaps,
        )

        connectJob = scope.launch {
            try {
                val outcome = rendezvous.connectToDevice(
                    targetDeviceId = targetDeviceId,
                    preferP2p = preferP2p,
                    onStatus = { status ->
                        if (!manualDisconnect.get() && _uiState.value.phase == SessionPhase.Connecting) {
                            _uiState.value = _uiState.value.copy(statusText = status)
                        }
                    },
                )
                sameAccountAuthToken = outcome.sameAccountAuthToken
                attachAndStart(outcome.transport, outcome.upgradeChannel, outcome.customTransportLabel)
            } catch (e: Exception) {
                if (!manualDisconnect.get()) {
                    failSession(e.message ?: "通过中继服务连接失败")
                }
            }
        }
    }

    fun disconnect(silent: Boolean = false) {
        manualDisconnect.set(true)
        connectJob?.cancel()
        connectJob = null
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = null
        pingJob?.cancel()
        pingJob = null
        feedbackJob?.cancel()
        feedbackJob = null
        statsJob?.cancel()
        statsJob = null
        upgradeJob?.cancel()
        upgradeJob = null
        fileForwardJob?.cancel()
        fileForwardJob = null

        val wasAuthenticated = authenticated
        val conn = connection
        connection = null
        if (conn != null) {
            // Dispatch Disconnect + close off Android's UI main thread so TCP write / UDP PKT_CLOSE
            // never hits NetworkOnMainThreadException.
            CoroutineScope(Dispatchers.IO).launch {
                if (wasAuthenticated && conn.isOpen) {
                    runCatching { conn.sendMessage(MsgType.Disconnect) }
                    delay(40)
                }
                runCatching { conn.close() }
            }
        }

        fileController?.close()
        fileController = null
        _fileBrowserState.value = RemoteBrowserState()

        authenticated = false
        sameAccountAuthToken = ""
        ecdh = null
        pendingKeys = null
        peerHostCaps = null
        lastRxMessageMs = 0L
        // Clear StateFlow bitmap references BEFORE resetting tileDecoder so Compose/HWUI never reads stale slots.
        _tileBitmap.value = null
        _stillOverlayBitmap.value = null
        audioEngine.stop()
        opusDecoder.reset()
        h264Decoder.reset()
        tileDecoder.reset()
        stillFrameActive = false
        udpFecActive = false
        effectiveDecodeCaps = localDecodeCaps
        autoSelectCodec = preferredAutoSelectCodec
        audioDowngradedToAdpcm = false

        if (!silent) {
            _uiState.value = _uiState.value.copy(
                phase = SessionPhase.Disconnected,
                statusText = "已断开远程连接",
            )
        }
    }

    fun destroy() {
        disconnect(silent = true)
        opusDecoder.release()
        h264Decoder.release()
        scope.cancel()
    }

    fun setAutoSelectCodec(auto: Boolean) {
        preferredAutoSelectCodec = auto
        autoSelectCodec = auto
        _uiState.value = _uiState.value.copy(autoSelectCodec = auto)
        if (authenticated) {
            enqueueOutgoing {
                connection?.let { sendCodecCapabilities(it) }
            }
        }
    }

    fun setDynamicQualityMode(mode: DynamicQualityMode) {
        dynamicQualityMode = mode
        _uiState.value = _uiState.value.copy(dynamicQualityMode = mode)
        if (authenticated) {
            scope.launch {
                connection?.let { sendCodecCapabilities(it) }
            }
        }
    }

    private fun effectiveSessionConfig(raw: SessionConfigMsg): SessionConfigMsg {
        val canUseOpus = OpusAudioDecoder.isSupported() && !opusDecoder.isFailed && !audioDowngradedToAdpcm
        return if (raw.preferredAudioCodec == AudioCodecType.Opus && !canUseOpus) {
            raw.copy(preferredAudioCodec = AudioCodecType.ImaAdpcm)
        } else {
            raw
        }
    }

    fun updateSessionConfig(newCfg: SessionConfigMsg) {
        val codecChanged = newCfg.preferredCodec != config.preferredCodec
        val wasAuto = autoSelectCodec
        config = newCfg
        if (codecChanged) {
            autoSelectCodec = false
        }
        if (!newCfg.audioEnabled) {
            audioEngine.stop()
        }
        _uiState.value = _uiState.value.copy(
            config = newCfg,
            autoSelectCodec = autoSelectCodec,
        )
        if (authenticated) {
            scope.launch {
                val conn = connection ?: return@launch
                if (codecChanged || wasAuto != autoSelectCodec) {
                    sendCodecCapabilities(conn)
                }
                conn.sendMessage(
                    MsgType.SessionConfig,
                    ProtocolCodec.serializeSessionConfig(effectiveSessionConfig(newCfg)),
                )
            }
        }
    }

    private fun buildLocalCapabilitiesMsg(): CodecCapabilitiesMsg {
        var flags = CodecCapFlags.ENABLE_HYBRID_STILL or
            CodecCapFlags.ENABLE_UDP_FEC or
            dynamicQualityMode.toCapFlags()
        if (autoSelectCodec) {
            flags = flags or CodecCapFlags.AUTO_SELECT
        }
        return CodecCapabilitiesMsg(
            encodeCaps = CodecCapBits.TILE_DELTA,
            decodeCaps = effectiveDecodeCaps,
            maxWidth = 3840,
            maxHeight = 2160,
            maxFps = 120,
            flags = flags,
            reserved = 0,
        )
    }

    private fun sendCodecCapabilities(conn: SecureConnection) {
        conn.sendMessage(
            MsgType.CodecCapabilities,
            ProtocolCodec.serializeCodecCapabilities(buildLocalCapabilitiesMsg()),
        )
    }

    fun setAudioMuted(muted: Boolean) {
        audioEngine.muted = muted
        _uiState.value = _uiState.value.copy(audioMuted = muted)
    }

    fun switchMonitor(index: Int) {
        if (!authenticated) return
        _uiState.value = _uiState.value.copy(activeMonitor = index)
        scope.launch {
            connection?.sendMessage(MsgType.SwitchMonitor, ProtocolCodec.serializeSwitchMonitor(index))
        }
    }

    fun requestKeyframe() {
        if (!authenticated) return
        needKeyframeFlag.set(true)
        enqueueOutgoing {
            connection?.sendMessage(MsgType.RequestKeyframe)
        }
    }

    fun sendMouse(action: MouseAction, normX: Double, normY: Double, wheelDelta: Int = 0) {
        if (!authenticated || !_uiState.value.permissions.allowInput) return
        if (action == MouseAction.Move) {
            val now = System.currentTimeMillis()
            val throttleMs = if (config.targetFps >= 90) HIGH_FPS_MOUSE_MOVE_THROTTLE_MS else MOUSE_MOVE_THROTTLE_MS
            if (now - lastMouseMoveSentMs < throttleMs) return
            lastMouseMoveSentMs = now
        }
        val msg = MouseEventMsg(
            action = action,
            normX = normX.coerceIn(0.0, 1.0),
            normY = normY.coerceIn(0.0, 1.0),
            wheelDelta = wheelDelta,
        )
        enqueueOutgoing {
            connection?.sendMessage(MsgType.MouseEvent, ProtocolCodec.serializeMouseEvent(msg))
        }
    }

    fun sendKey(virtualKey: Int, isDown: Boolean, isExtended: Boolean = false, scanCode: Int = 0) {
        if (!authenticated || !_uiState.value.permissions.allowInput) return
        val msg = KeyEventMsg(virtualKey = virtualKey, scanCode = scanCode, isDown = isDown, isExtended = isExtended)
        enqueueOutgoing {
            connection?.sendMessage(MsgType.KeyEvent, ProtocolCodec.serializeKeyEvent(msg))
        }
    }

    fun sendKeyTap(virtualKey: Int, isExtended: Boolean = false) {
        if (!authenticated || !_uiState.value.permissions.allowInput) return
        enqueueOutgoing {
            connection?.sendMessage(
                MsgType.KeyEvent,
                ProtocolCodec.serializeKeyEvent(KeyEventMsg(virtualKey, 0, isDown = true, isExtended = isExtended)),
            )
            connection?.sendMessage(
                MsgType.KeyEvent,
                ProtocolCodec.serializeKeyEvent(KeyEventMsg(virtualKey, 0, isDown = false, isExtended = isExtended)),
            )
        }
    }

    fun sendKeyCombo(vararg vks: Int) {
        if (!authenticated || !_uiState.value.permissions.allowInput || vks.isEmpty()) return
        val keysCopy = vks.copyOf()
        enqueueOutgoing {
            for (vk in keysCopy) {
                connection?.sendMessage(
                    MsgType.KeyEvent,
                    ProtocolCodec.serializeKeyEvent(KeyEventMsg(vk, 0, isDown = true, isExtended = false)),
                )
            }
            for (vk in keysCopy.reversed()) {
                connection?.sendMessage(
                    MsgType.KeyEvent,
                    ProtocolCodec.serializeKeyEvent(KeyEventMsg(vk, 0, isDown = false, isExtended = false)),
                )
            }
        }
    }

    fun sendText(text: String) {
        if (!authenticated || !_uiState.value.permissions.allowInput || text.isEmpty()) return
        val allAsciiMapped = text.all { WindowsKeyCodes.mapAsciiChar(it) != null }
        enqueueOutgoing {
            if (allAsciiMapped) {
                for (ch in text) {
                    val mapped = WindowsKeyCodes.mapAsciiChar(ch) ?: continue
                    if (mapped.needShift) {
                        connection?.sendMessage(
                            MsgType.KeyEvent,
                            ProtocolCodec.serializeKeyEvent(KeyEventMsg(WindowsKeyCodes.VK_SHIFT, 0, true, false)),
                        )
                    }
                    connection?.sendMessage(
                        MsgType.KeyEvent,
                        ProtocolCodec.serializeKeyEvent(KeyEventMsg(mapped.vk, 0, true, mapped.isExtended)),
                    )
                    connection?.sendMessage(
                        MsgType.KeyEvent,
                        ProtocolCodec.serializeKeyEvent(KeyEventMsg(mapped.vk, 0, false, mapped.isExtended)),
                    )
                    if (mapped.needShift) {
                        connection?.sendMessage(
                            MsgType.KeyEvent,
                            ProtocolCodec.serializeKeyEvent(KeyEventMsg(WindowsKeyCodes.VK_SHIFT, 0, false, false)),
                        )
                    }
                }
            } else if (_uiState.value.permissions.allowClipboard && config.clipboardEnabled) {
                val utf8 = text.toByteArray(StandardCharsets.UTF_8)
                lastClipboardHash = NyanCrypto.sha256(utf8)
                connection?.sendMessage(MsgType.ClipboardText, utf8)
                delay(60)
                connection?.sendMessage(
                    MsgType.KeyEvent,
                    ProtocolCodec.serializeKeyEvent(KeyEventMsg(WindowsKeyCodes.VK_CONTROL, 0, isDown = true, isExtended = false)),
                )
                connection?.sendMessage(
                    MsgType.KeyEvent,
                    ProtocolCodec.serializeKeyEvent(KeyEventMsg('V'.code, 0, isDown = true, isExtended = false)),
                )
                connection?.sendMessage(
                    MsgType.KeyEvent,
                    ProtocolCodec.serializeKeyEvent(KeyEventMsg('V'.code, 0, isDown = false, isExtended = false)),
                )
                connection?.sendMessage(
                    MsgType.KeyEvent,
                    ProtocolCodec.serializeKeyEvent(KeyEventMsg(WindowsKeyCodes.VK_CONTROL, 0, isDown = false, isExtended = false)),
                )
            }
        }
    }

    fun sendSpecialAction(action: SpecialKeyAction) {
        if (!authenticated || !_uiState.value.permissions.allowInput) return
        enqueueOutgoing {
            connection?.sendMessage(MsgType.SpecialAction, ProtocolCodec.serializeSpecialAction(action))
        }
    }

    fun pushLocalClipboard() {
        if (!authenticated || !_uiState.value.permissions.allowClipboard || !config.clipboardEnabled) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() ?: return
        if (text.isEmpty() || text.length > 1024 * 1024) return
        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        lastClipboardHash = NyanCrypto.sha256(utf8)
        enqueueOutgoing {
            connection?.sendMessage(MsgType.ClipboardText, utf8)
        }
    }

    fun fileBrowser(): RemoteFileController? = fileController

    private fun attachAndStart(
        transport: ByteTransport,
        upgradeChannel: Channel<HotUpgradeTransport>? = null,
        customTransportLabel: String? = null,
    ) {
        val conn = SecureConnection(transport, initialTransportLabel = customTransportLabel)
        connection = conn
        lastRxMessageMs = System.currentTimeMillis()

        // Guard against silently stalled TCP/Relay handshakes (45s allows Host's 32s manual approval)
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = scope.launch {
            delay(45_000L)
            if (!authenticated && !manualDisconnect.get() && connection === conn) {
                failSession("远端握手认证超时")
            }
        }

        val fc = RemoteFileController(
            context = context,
            scope = scope,
            sendMessage = { type, payload ->
                // Never write on Android UI main thread (FileBrowserSheet triggers requests from onClick/LaunchedEffect)
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    enqueueOutgoing {
                        if (connection === conn) conn.sendMessage(type, payload)
                    }
                } else {
                    conn.sendMessage(type, payload)
                }
            },
            pendingBytesProvider = { conn.pendingBytesToWrite },
        )
        fileController = fc
        fileForwardJob = scope.launch {
            fc.state.collect { _fileBrowserState.value = it }
        }

        if (upgradeChannel != null) {
            upgradeJob?.cancel()
            upgradeJob = scope.launch(Dispatchers.IO) {
                fun resetRelayLabelIfPending(active: SecureConnection?) {
                    if (active === connection && active != null && active.transportLabel.contains("后台穿透")) {
                        active.setCustomTransportLabel("加密中继")
                        _uiState.value = _uiState.value.copy(
                            stats = _uiState.value.stats.copy(transportLabel = "加密中继"),
                        )
                    }
                }

                val upg = runCatching { upgradeChannel.receive() }.getOrNull()
                if (upg == null) {
                    resetRelayLabelIfPending(conn)
                    return@launch
                }
                // Wait until primary Relay session completes authentication so authKey is established
                // (40s exceeds Host's 32s manual approval timeout).
                var waitedMs = 0L
                while (isActive && !manualDisconnect.get() && (!authenticated || pendingKeys == null) && waitedMs < 40_000L) {
                    delay(40)
                    waitedMs += 40
                }
                val keys = pendingKeys
                val activeConn = connection
                if (!authenticated || keys == null || activeConn !== conn || !activeConn.isOpen) {
                    when (upg) {
                        is HotUpgradeTransport.P2pUdp -> upg.channel.close()
                        is HotUpgradeTransport.P2pTcp -> runCatching { upg.socket.close() }
                    }
                    resetRelayLabelIfPending(activeConn)
                    return@launch
                }

                when (upg) {
                    is HotUpgradeTransport.P2pUdp -> {
                        val res = upg.channel.performClientPathUpgradeHandshake(
                            scope = scope,
                            authKey32 = keys.authKey,
                            epoch = upg.epoch,
                            sessionToken = upg.sessionToken,
                            timeoutMs = 3000L,
                        )
                        if (res != null && activeConn === connection && activeConn.isOpen) {
                            val (newKeys, leftover) = res
                            val newLabel = "${upg.label} · 热升级"
                            if (activeConn.hotSwapTransport(
                                    newTransport = upg.channel,
                                    sendKey32 = newKeys.c2sKey,
                                    sendSalt4 = newKeys.c2sSalt,
                                    recvKey32 = newKeys.s2cKey,
                                    recvSalt4 = newKeys.s2cSalt,
                                    initialBytes = leftover,
                                    overrideLabel = newLabel,
                                )
                            ) {
                                val hc = peerHostCaps
                                val wantFec = hc != null &&
                                    (hc.encodeCaps and CodecCapBits.UDP_MEDIA_DATAGRAM) != 0 &&
                                    (hc.flags and CodecCapFlags.ENABLE_UDP_FEC) != 0
                                activeConn.enableUdpMediaDatagrams(wantFec)
                                udpFecActive = activeConn.isUdpMediaDatagramsEnabled
                                activeConn.sendMessage(MsgType.RequestKeyframe)
                                _uiState.value = _uiState.value.copy(
                                    statusText = "已热升级直连 ($newLabel)",
                                    stats = _uiState.value.stats.copy(
                                        transportLabel = newLabel,
                                        udpFecActive = udpFecActive,
                                    ),
                                )
                            } else {
                                resetRelayLabelIfPending(activeConn)
                            }
                        } else {
                            resetRelayLabelIfPending(activeConn)
                        }
                    }
                    is HotUpgradeTransport.P2pTcp -> {
                        val sock = upg.socket
                        val swapped = try {
                            sock.soTimeout = 3000
                            val myPkt = NyanCrypto.buildPathUpgradePacket(
                                keys.authKey,
                                upg.epoch,
                                isHost = false,
                                sessionToken = upg.sessionToken,
                            )
                            val out = sock.getOutputStream()
                            out.write(myPkt)
                            out.flush()
                            val peerPkt = ByteArray(NyanCrypto.PATH_UPGRADE_HANDSHAKE_LEN)
                            DataInputStream(sock.getInputStream()).readFully(peerPkt)
                            if (NyanCrypto.verifyPathUpgradePacket(
                                    peerPkt,
                                    keys.authKey,
                                    upg.epoch,
                                    expectPeerIsHost = true,
                                    sessionToken = upg.sessionToken,
                                )
                            ) {
                                sock.soTimeout = 0
                                val newKeys = NyanCrypto.derivePathUpgradeKeys(
                                    keys.authKey,
                                    upg.epoch,
                                    upg.sessionToken,
                                )
                                val newLabel = "${upg.label} · 热升级"
                                val tcpTransport = TcpByteTransport(sock, TransportKind.P2pTcp)
                                if (activeConn === connection && activeConn.isOpen &&
                                    activeConn.hotSwapTransport(
                                        newTransport = tcpTransport,
                                        sendKey32 = newKeys.c2sKey,
                                        sendSalt4 = newKeys.c2sSalt,
                                        recvKey32 = newKeys.s2cKey,
                                        recvSalt4 = newKeys.s2cSalt,
                                        overrideLabel = newLabel,
                                    )
                                ) {
                                    udpFecActive = false
                                    activeConn.sendMessage(MsgType.RequestKeyframe)
                                    _uiState.value = _uiState.value.copy(
                                        statusText = "已热升级直连 ($newLabel)",
                                        stats = _uiState.value.stats.copy(
                                            transportLabel = newLabel,
                                            udpFecActive = false,
                                        ),
                                    )
                                    true
                                } else {
                                    tcpTransport.close()
                                    false
                                }
                            } else {
                                false
                            }
                        } catch (_: Exception) {
                            false
                        }
                        if (!swapped) {
                            runCatching { sock.close() }
                            resetRelayLabelIfPending(activeConn)
                        }
                    }
                }
            }
        }

        _uiState.value = _uiState.value.copy(
            phase = SessionPhase.Authenticating,
            statusText = "已建立 ${conn.transportLabel} 通道，正在校验主机身份与安全握手...",
        )

        conn.start(
            scope = scope,
            onMessage = { type, payload -> handleMessage(type, payload) },
            onDisconnected = {
                val wasAuth = authenticated
                authenticated = false
                pingJob?.cancel()
                feedbackJob?.cancel()
                statsJob?.cancel()
                audioEngine.stop()
                if (!manualDisconnect.get()) {
                    _uiState.value = _uiState.value.copy(
                        phase = if (wasAuth) SessionPhase.Disconnected else SessionPhase.Failed,
                        statusText = if (wasAuth) "与远端主机的连接已断开" else "连接在握手完成前断开",
                        errorText = if (wasAuth) null else "连接在握手完成前断开",
                    )
                }
            },
            onError = { err ->
                if (!authenticated && !manualDisconnect.get()) {
                    failSession(err)
                }
            },
        )
    }

    private fun handleMessage(type: MsgType, payload: ByteArray) {
        lastRxMessageMs = System.currentTimeMillis()
        if (!authenticated) {
            when (type) {
                MsgType.ServerHello -> handleServerHello(payload)
                MsgType.AuthResult -> {
                    handshakeTimeoutJob?.cancel()
                    handshakeTimeoutJob = null
                    handleAuthResult(payload)
                }
                else -> Unit
            }
            return
        }

        when (type) {
            MsgType.Ping -> {
                connection?.sendMessage(MsgType.Pong, payload)
            }

            MsgType.Pong -> {
                val sentMs = runCatching { ProtocolCodec.deserializePong(payload) }.getOrNull() ?: return
                lastRttMs = (System.currentTimeMillis() - sentMs).coerceAtLeast(0L).toInt()
            }

            MsgType.VideoFrame -> handleVideoFrame(payload)

            MsgType.StillFrame -> handleStillFrame(payload)

            MsgType.AudioFrame -> handleAudioFrame(payload)

            MsgType.CodecCapabilities -> handleCodecCapabilities(payload)

            MsgType.MonitorList -> {
                val (mons, active) = runCatching { ProtocolCodec.deserializeMonitorList(payload) }.getOrNull() ?: return
                _uiState.value = _uiState.value.copy(monitors = mons, activeMonitor = active)
            }

            MsgType.ClipboardText -> {
                if (!config.clipboardEnabled) return
                val hash = NyanCrypto.sha256(payload)
                if (hash.contentEquals(lastClipboardHash)) return
                lastClipboardHash = hash
                val text = String(payload, StandardCharsets.UTF_8)
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Nyan-Desk", text))
                }
            }

            MsgType.Disconnect -> {
                val reason = String(payload, StandardCharsets.UTF_8).ifBlank { "远端主机已主动断开连接" }
                manualDisconnect.set(true)
                disconnect(silent = true)
                _uiState.value = _uiState.value.copy(
                    phase = SessionPhase.Disconnected,
                    statusText = reason,
                )
            }

            MsgType.FileListRequest,
            MsgType.FileListResponse,
            MsgType.FileMkdirRequest,
            MsgType.FileMkdirResponse,
            MsgType.FileTransferOffer,
            MsgType.FileTransferAccept,
            MsgType.FileTransferChunk,
            MsgType.FileTransferComplete,
            MsgType.FileTransferCancel,
            -> fileController?.handleMessage(type, payload)

            else -> Unit
        }
    }

    private fun handleServerHello(payload: ByteArray) {
        val srv = runCatching { ProtocolCodec.deserializeServerHello(payload) }.getOrNull()
        if (srv == null) {
            failSession("服务端握手消息损坏")
            return
        }
        if (srv.protocolVersion != ProtocolConstants.PROTOCOL_VERSION) {
            failSession("远端协议版本不匹配 (本地 NyanWire v${ProtocolConstants.PROTOCOL_VERSION}，远端 v${srv.protocolVersion})")
            return
        }

        // 1. Verify Host ECDSA-P256 long-term identity signature (anti-MITM)
        if (srv.identityPubKey.size != 64 || srv.identitySignature.size != 64) {
            failSession("远端主机未提供有效的 ECDSA-P256 长期身份签名")
            return
        }
        val challengeHash = NyanCrypto.buildIdentityChallengeHash(
            srv.serverEcdhPubKey,
            srv.serverNonce,
            srv.deviceId,
        )
        if (!NyanCrypto.verifyEcdsaP256Signature(srv.identityPubKey, challengeHash, srv.identitySignature)) {
            failSession("远端主机身份签名校验失败，疑似中间人攻击 (MITM)！")
            return
        }

        // 2. Enforce TOFU (Trust On First Use) fingerprint pinning using client-expected target key
        val fp = NyanCrypto.formatSha256Fingerprint(srv.identityPubKey)
        val expId = expectedDeviceId
        val trustKey = if (expId.isNotEmpty()) {
            val normSrvId = srv.deviceId.filter { it.isLetterOrDigit() }
            if (normSrvId != expId) {
                failSession("安全警告：远端主机设备码 (${srv.deviceId}) 与目标设备码 ($expId) 不匹配，疑似中间人攻击！")
                return
            }
            expId
        } else {
            targetHostHint
        }
        val existingFp = trustedHostLookup(trustKey)
        if (!existingFp.isNullOrBlank() && existingFp != fp) {
            failSession(
                "警告：主机 $trustKey 的长期身份指纹已变更，疑似中间人攻击！\n" +
                    "已信任: ${existingFp.take(23)}\n当前: ${fp.take(23)}\n" +
                    "（若目标主机已重装，请在「设置」中清除受信任主机指纹后重试）",
            )
            return
        }
        if (existingFp.isNullOrBlank() && trustKey.isNotBlank()) {
            trustHostRecorder(trustKey, fp)
        }

        val pair = runCatching { EcdhP256KeyPair() }.getOrNull()
        if (pair == null) {
            failSession("本地 ECDH-P256 密钥初始化失败")
            return
        }
        ecdh = pair

        val sharedSecret = runCatching { pair.deriveSharedSecret(srv.serverEcdhPubKey) }.getOrNull()
        val clientNonce = NyanCrypto.randomBytes(32)
        if (sharedSecret == null || sharedSecret.size != 32) {
            failSession("ECDH 密钥协商失败")
            return
        }

        val keys = NyanCrypto.deriveSessionKeys(sharedSecret, srv.serverNonce, clientNonce)
        pendingKeys = keys

        val sameAcctTok = sameAccountAuthToken
        val sameAccountProof = if (sameAcctTok.isNotEmpty()) {
            val tokDigest = NyanCrypto.hashSameAccountToken(sameAcctTok)
            NyanCrypto.computeAuthProof(keys.authKey, tokDigest, srv.serverNonce, clientNonce)
        } else {
            ByteArray(0)
        }

        // PBKDF2-HMAC-SHA256 (10,000 iterations) password proofs when password is provided or non-same-account
        val tempProof: ByteArray
        val unattProof: ByteArray
        if (password.isNotEmpty() || sameAcctTok.isEmpty()) {
            val tempDigest = NyanCrypto.hashTempPassword(password, srv.deviceId)
            tempProof = NyanCrypto.computeAuthProof(keys.authKey, tempDigest, srv.serverNonce, clientNonce)
            unattProof = if (srv.hasUnattendedPassword && srv.unattendedSalt.isNotEmpty()) {
                val unattDigest = NyanCrypto.hashPassword(password, srv.unattendedSalt)
                NyanCrypto.computeAuthProof(keys.authKey, unattDigest, srv.serverNonce, clientNonce)
            } else {
                ByteArray(0)
            }
        } else {
            tempProof = ByteArray(0)
            unattProof = ByteArray(0)
        }

        val cli = ClientHelloMsg(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            clientName = clientNameProvider(),
            deviceId = clientDeviceIdProvider(),
            clientEcdhPubKey = pair.publicKeyRaw64,
            clientNonce = clientNonce,
            tempPasswordProof = tempProof,
            unattendedProof = unattProof,
            sameAccountProof = sameAccountProof,
        )

        _uiState.value = _uiState.value.copy(
            remoteHostName = srv.hostName,
            remoteDeviceId = srv.deviceId,
            hostIdentityFingerprint = fp,
            statusText = if (sameAcctTok.isNotEmpty()) {
                "主机身份已验证 (TOFU)，正在完成同账号免密直连..."
            } else {
                "主机身份已验证 (TOFU)，正在校验访问密码..."
            },
        )
        val conn = connection
        if (conn == null || !conn.sendMessage(MsgType.ClientHello, ProtocolCodec.serializeClientHello(cli))) {
            failSession("发送客户端握手消息失败")
            return
        }
        // Align with Nyan-Desk-Core / Windows Host: activate AES-256-GCM immediately after
        // sending plaintext ClientHello so encrypted AuthResult (s2c seq = 0) decrypts cleanly.
        conn.enableEncryption(
            sendKey32 = keys.c2sKey,
            sendSalt4 = keys.c2sSalt,
            recvKey32 = keys.s2cKey,
            recvSalt4 = keys.s2cSalt,
        )
    }

    private fun handleAuthResult(payload: ByteArray) {
        val res = runCatching { ProtocolCodec.deserializeAuthResult(payload) }.getOrNull()
        if (res == null) {
            failSession("鉴权响应解析失败")
            return
        }
        if (!res.accepted) {
            failSession(res.errorMessage.ifBlank { "密码错误或被控端拒绝连接" })
            return
        }

        val keys = pendingKeys
        val conn = connection
        if (keys == null || conn == null) {
            failSession("会话密钥未就绪")
            return
        }

        authenticated = true
        lastRxBytes = conn.totalBytesReceived
        lastFeedbackRxBytes = conn.totalBytesReceived
        lastFeedbackTimeMs = System.currentTimeMillis()
        lastReceivedFrameId = 0L
        lastFrameTimestampMs = 0L
        framesInFeedbackWindow.set(0)
        needKeyframeFlag.set(false)
        _uiState.value = _uiState.value.copy(
            phase = SessionPhase.Connected,
            statusText = "已安全连接 (${conn.transportLabel})",
            errorText = null,
            permissions = res.permissions,
            monitors = res.monitors,
            activeMonitor = res.activeMonitor,
        )

        sendCodecCapabilities(conn)
        conn.sendMessage(
            MsgType.SessionConfig,
            ProtocolCodec.serializeSessionConfig(effectiveSessionConfig(config)),
        )
        startBackgroundTimers()
    }

    private fun handleCodecCapabilities(payload: ByteArray) {
        val hc = runCatching { ProtocolCodec.deserializeCodecCapabilities(payload) }.getOrNull() ?: return
        peerHostCaps = hc
        val conn = connection
        val wantFec = conn?.udpChannelOrNull() != null &&
            (hc.encodeCaps and CodecCapBits.UDP_MEDIA_DATAGRAM) != 0 &&
            (hc.flags and CodecCapFlags.ENABLE_UDP_FEC) != 0
        conn?.enableUdpMediaDatagrams(wantFec)
        udpFecActive = wantFec
        _uiState.value = _uiState.value.copy(peerEncodeCaps = hc.encodeCaps)
    }

    private fun handleStillFrame(payload: ByteArray) {
        val vf = runCatching { ProtocolCodec.deserializeVideoFrame(payload) }.getOrNull() ?: return
        lastReceivedFrameId = vf.frameId
        lastFrameTimestampMs = vf.timestampMs
        val bmp = tileDecoder.decode(vf) ?: return
        // Overlay crisp 4:4:4 still-frame bitmap directly over SurfaceView (zero SurfaceView teardown flicker!)
        stillFrameActive = true
        _stillOverlayBitmap.value = bmp
        framesThisSecond.incrementAndGet()
        framesInFeedbackWindow.incrementAndGet()
    }

    private fun handleVideoFrame(payload: ByteArray) {
        val vf = runCatching { ProtocolCodec.deserializeVideoFrame(payload) }.getOrNull() ?: return
        lastReceivedFrameId = vf.frameId
        lastFrameTimestampMs = vf.timestampMs
        lastVideoW = vf.width
        lastVideoH = vf.height
        lastCodecName = vf.codec.label
        val nativeW = _uiState.value.monitors
            .firstOrNull { it.index == _uiState.value.activeMonitor }
            ?.width
            ?: _uiState.value.monitors.firstOrNull()?.width
            ?: 0
        lastRenderScalePct = if (nativeW >= 320 && vf.width > 0) {
            ((vf.width * 100 + nativeW / 2) / nativeW).coerceIn(35, 100)
        } else {
            100
        }

        if (_uiState.value.activeVideoCodec != vf.codec) {
            _uiState.value = _uiState.value.copy(activeVideoCodec = vf.codec)
        }

        if (vf.codec.isHardwareStream) {
            // Clear still-frame overlay immediately when motion video resumes
            if (stillFrameActive) {
                stillFrameActive = false
                _stillOverlayBitmap.value = null
            }
            if (h264Decoder.decode(vf)) {
                framesThisSecond.incrementAndGet()
                framesInFeedbackWindow.incrementAndGet()
            }
        } else {
            val bmp = tileDecoder.decode(vf)
            if (bmp != null) {
                stillFrameActive = false
                _stillOverlayBitmap.value = null
                framesThisSecond.incrementAndGet()
                framesInFeedbackWindow.incrementAndGet()
                _tileBitmap.value = bmp
            }
        }
    }

    private fun handleAudioFrame(payload: ByteArray) {
        if (!config.audioEnabled || audioEngine.muted) return
        val af = runCatching { ProtocolCodec.deserializeAudioFrame(payload) }.getOrNull() ?: return
        when (af.codec) {
            AudioCodecType.Opus.code -> {
                val pcm = opusDecoder.decode(af.payload, af.sampleRate, af.channels)
                if (pcm != null && pcm.isNotEmpty()) {
                    lastAudioCodecName = "Opus"
                    audioEngine.playPcm16(pcm, af.sampleRate, af.channels)
                } else if ((!OpusAudioDecoder.isSupported() || opusDecoder.isFailed) && !audioDowngradedToAdpcm) {
                    audioDowngradedToAdpcm = true
                    val downgraded = effectiveSessionConfig(config)
                    scope.launch {
                        connection?.sendMessage(
                            MsgType.SessionConfig,
                            ProtocolCodec.serializeSessionConfig(downgraded),
                        )
                    }
                }
            }

            AudioCodecType.ImaAdpcm.code -> {
                val pcm = ImaAdpcmStereoDecoder.decode(af.payload)
                if (pcm != null) {
                    lastAudioCodecName = "ADPCM"
                    audioEngine.playPcm16(pcm, af.sampleRate, af.channels)
                }
            }

            AudioCodecType.PcmS16.code -> {
                lastAudioCodecName = "PCM"
                audioEngine.playRawPcm16Le(af.payload, af.sampleRate, af.channels)
            }
        }
    }

    private fun startBackgroundTimers() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive && authenticated) {
                val conn = connection
                if (conn != null && conn.transportKind != TransportKind.P2pUdp &&
                    lastRxMessageMs > 0L &&
                    System.currentTimeMillis() - lastRxMessageMs >= 20_000L
                ) {
                    failSession("远端主机响应超时，连接已断开")
                    break
                }
                conn?.sendMessage(MsgType.Ping, ProtocolCodec.serializePing(System.currentTimeMillis(), lastRttMs))
                delay(1000)
            }
        }

        feedbackJob?.cancel()
        feedbackJob = scope.launch {
            while (isActive && authenticated) {
                delay(200)
                val conn = connection ?: break
                val frameId = lastReceivedFrameId
                if (frameId <= 0L) continue

                val now = System.currentTimeMillis()
                val elapsedMs = (now - lastFeedbackTimeMs).coerceAtLeast(50L)
                lastFeedbackTimeMs = now

                val rxNow = conn.totalBytesReceived
                val rxDelta = (rxNow - lastFeedbackRxBytes).coerceAtLeast(0L)
                lastFeedbackRxBytes = rxNow
                val recvBitrateBps = (rxDelta * 8000L) / elapsedMs

                val decodedFrames = framesInFeedbackWindow.getAndSet(0)
                val decodedFpsX10 = ((decodedFrames * 10_000L) / elapsedMs).toInt().coerceIn(0, 0xFFFF)

                val udpRtt = conn.udpChannelOrNull()?.estimatedRttMs ?: 0
                val rtt = if (lastRttMs > 0) lastRttMs else udpRtt
                val decodeMs = if (_uiState.value.activeVideoCodec.isHardwareStream) {
                    h264Decoder.averageDecodeTimeMs
                } else {
                    tileDecoder.averageDecodeTimeMs
                }

                var flags = 0
                if (needKeyframeFlag.getAndSet(false)) {
                    flags = flags or NetworkFeedbackFlags.NEED_KEYFRAME
                }
                if (decodeMs > 24) {
                    flags = flags or NetworkFeedbackFlags.DECODER_SLOW
                }
                if (conn.mediaBacklogBytes > 128L * 1024L) {
                    flags = flags or NetworkFeedbackFlags.CONGESTED
                }

                val fb = NetworkFeedbackMsg(
                    lastReceivedFrameId = frameId,
                    lastFrameTimestampMs = lastFrameTimestampMs,
                    recvBitrateBps = recvBitrateBps,
                    decodedFpsX10 = decodedFpsX10,
                    rttMs = rtt.coerceIn(0, 0xFFFF),
                    decodeTimeMs = decodeMs.coerceIn(0, 0xFFFF),
                    flags = flags,
                )
                conn.sendMessage(MsgType.NetworkFeedback, NativeCore.serializeNetworkFeedback(fb))
            }
        }

        statsJob?.cancel()
        statsJob = scope.launch {
            while (isActive && authenticated) {
                delay(1000)
                val conn = connection ?: break
                val rxNow = conn.totalBytesReceived
                val delta = (rxNow - lastRxBytes).coerceAtLeast(0L)
                lastRxBytes = rxNow
                val fps = framesThisSecond.getAndSet(0)
                val mbps = (delta * 8.0) / 1_000_000.0
                _uiState.value = _uiState.value.copy(
                    stats = SessionStats(
                        rttMs = lastRttMs,
                        fps = fps,
                        mbps = mbps,
                        codecName = lastCodecName,
                        audioCodecName = lastAudioCodecName,
                        transportLabel = conn.transportLabel,
                        videoWidth = lastVideoW,
                        videoHeight = lastVideoH,
                        stillFrameActive = stillFrameActive,
                        udpFecActive = udpFecActive,
                        fecRecoveredFrames = conn.fecRecoveredRxFrames,
                        renderScalePct = lastRenderScalePct,
                    ),
                )
            }
        }
    }

    private fun failSession(message: String) {
        disconnect(silent = true)
        _uiState.value = _uiState.value.copy(
            phase = SessionPhase.Failed,
            statusText = message,
            errorText = message,
        )
    }

    companion object {
        private const val MOUSE_MOVE_THROTTLE_MS: Long = 14L // ~70 Hz move cap
        private const val HIGH_FPS_MOUSE_MOVE_THROTTLE_MS: Long = 8L // ~125 Hz move cap at 90/120 FPS
    }
}
