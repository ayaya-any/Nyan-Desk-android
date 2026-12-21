package com.nyandesk.android

import com.nyandesk.android.core.Aes256GcmCipher
import com.nyandesk.android.core.AudioCodecType
import com.nyandesk.android.core.AudioFrameMsg
import com.nyandesk.android.core.AuthResultMsg
import com.nyandesk.android.core.ClientHelloMsg
import com.nyandesk.android.core.CodecCapBits
import com.nyandesk.android.core.CodecCapFlags
import com.nyandesk.android.core.CodecCapabilitiesMsg
import com.nyandesk.android.core.DynamicQualityMode
import com.nyandesk.android.core.EcdhP256KeyPair
import com.nyandesk.android.core.EcdsaP256IdentityKeyPair
import com.nyandesk.android.core.FileTransferAcceptMsg
import com.nyandesk.android.core.FileTransferChunkMsg
import com.nyandesk.android.core.FileTransferCompleteMsg
import com.nyandesk.android.core.FileTransferOfferMsg
import com.nyandesk.android.core.KeyEventMsg
import com.nyandesk.android.core.MonitorInfo
import com.nyandesk.android.core.MouseAction
import com.nyandesk.android.core.MouseEventMsg
import com.nyandesk.android.core.MsgType
import com.nyandesk.android.core.NativeCore
import com.nyandesk.android.core.NetworkFeedbackFlags
import com.nyandesk.android.core.NetworkFeedbackMsg
import com.nyandesk.android.core.NyanCrypto
import com.nyandesk.android.core.PacketPriority
import com.nyandesk.android.core.ProtocolCodec
import com.nyandesk.android.core.ProtocolConstants
import com.nyandesk.android.core.QualityPreset
import com.nyandesk.android.core.ServerHelloMsg
import com.nyandesk.android.core.ServiceSettings
import com.nyandesk.android.core.SessionConfigMsg
import com.nyandesk.android.core.SessionPermissions
import com.nyandesk.android.core.VideoCodecType
import com.nyandesk.android.core.VideoFrameMsg
import com.nyandesk.android.media.H264HardwareDecoder
import com.nyandesk.android.media.ImaAdpcmStereoDecoder
import com.nyandesk.android.media.OpusAudioDecoder
import com.nyandesk.android.media.TileDeltaDecoder
import com.nyandesk.android.network.ByteTransport
import com.nyandesk.android.network.FecCodec
import com.nyandesk.android.network.LanDiscovery
import com.nyandesk.android.network.MediaDatagramReassembler
import com.nyandesk.android.network.ReliableUdpChannel
import com.nyandesk.android.network.RendezvousClient
import com.nyandesk.android.network.SecureConnection
import com.nyandesk.android.network.TcpByteTransport
import com.nyandesk.android.network.TransportKind
import com.nyandesk.android.network.UdpEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater
import kotlin.math.PI
import kotlin.math.sin

class NyanDeskCoreTests {

    @Test
    fun testEcdhP256AndAes256GcmWireCompatibility() {
        val server = EcdhP256KeyPair()
        val client = EcdhP256KeyPair()
        assertEquals(64, server.publicKeyRaw64.size)
        assertEquals(64, client.publicKeyRaw64.size)

        val secretA = server.deriveSharedSecret(client.publicKeyRaw64)
        val secretB = client.deriveSharedSecret(server.publicKeyRaw64)
        assertEquals(32, secretA.size)
        assertArrayEquals(secretA, secretB)

        val serverNonce = NyanCrypto.randomBytes(32)
        val clientNonce = NyanCrypto.randomBytes(32)
        val keys = NyanCrypto.deriveSessionKeys(secretA, serverNonce, clientNonce)
        assertEquals(32, keys.c2sKey.size)
        assertEquals(4, keys.c2sSalt.size)
        assertEquals(32, keys.s2cKey.size)
        assertEquals(4, keys.s2cSalt.size)
        assertEquals(32, keys.authKey.size)

        val pwDigest = NyanCrypto.hashTempPassword("test-pass-123", "111222333")
        val pwDigestSame = NyanCrypto.hashTempPassword("test-pass-123", "111222333")
        val pwDigestOtherHost = NyanCrypto.hashTempPassword("test-pass-123", "999888777")
        assertEquals(32, pwDigest.size)
        assertArrayEquals(pwDigest, pwDigestSame)
        assertFalse(pwDigest.contentEquals(pwDigestOtherHost))

        val proof1 = NyanCrypto.computeAuthProof(keys.authKey, pwDigest, serverNonce, clientNonce)
        val proof2 = NyanCrypto.computeAuthProof(keys.authKey, pwDigest, serverNonce, clientNonce)
        assertTrue(NyanCrypto.constantTimeEqual(proof1, proof2))

        val enc = Aes256GcmCipher(keys.c2sKey, keys.c2sSalt)
        val dec = Aes256GcmCipher(keys.c2sKey, keys.c2sSalt)
        val aad = SecureConnection.buildAad(MsgType.VideoFrame.code, 42L)
        val plain = "Hello Nyan-Desk Android Controller!".toByteArray(StandardCharsets.UTF_8)
        val cipherAndTag = enc.encrypt(42L, aad, plain)
        assertEquals(plain.size + 16, cipherAndTag.size)
        assertArrayEquals(plain, dec.decrypt(42L, aad, cipherAndTag))

        // Tampering must fail GCM tag verification
        val tampered = cipherAndTag.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0x01).toByte()
        var failed = false
        try {
            dec.decrypt(42L, aad, tampered)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue("Tampered ciphertext must fail authentication", failed)

        // Relay handshake binary layout
        val tok = "0123456789abcdef0123456789abcdef"
        val hs = RendezvousClient.buildRelayHandshake(isClientRole = true, sessionToken = tok)
        assertEquals(40, hs.size)
        assertEquals("NYRL", String(hs, 0, 4, StandardCharsets.US_ASCII))
        assertEquals(1, hs[4].toInt())
        assertEquals(1, hs[5].toInt())
        assertEquals(tok, String(hs, 8, 32, StandardCharsets.US_ASCII))
    }

    @Test
    fun testEcdsaP256IdentityP1363AndPbkdf2() {
        val hostId = EcdsaP256IdentityKeyPair()
        assertEquals(64, hostId.publicKeyRaw64.size)
        assertTrue(hostId.fingerprint.contains(':'))

        val ecdhPub = NyanCrypto.randomBytes(64)
        val nonce = NyanCrypto.randomBytes(32)
        val challenge = NyanCrypto.buildIdentityChallengeHash(ecdhPub, nonce, "123456789")
        assertEquals(32, challenge.size)

        val sig64 = hostId.signHash(challenge)
        assertEquals(64, sig64.size)
        assertTrue(NyanCrypto.verifyEcdsaP256Signature(hostId.publicKeyRaw64, challenge, sig64))

        // Tampered signature must fail
        val badSig = sig64.copyOf()
        badSig[7] = (badSig[7].toInt() xor 0xFF).toByte()
        assertFalse(NyanCrypto.verifyEcdsaP256Signature(hostId.publicKeyRaw64, challenge, badSig))

        // Tampered challenge must fail
        val badChallenge = challenge.copyOf()
        badChallenge[0] = (badChallenge[0].toInt() xor 0x01).toByte()
        assertFalse(NyanCrypto.verifyEcdsaP256Signature(hostId.publicKeyRaw64, badChallenge, sig64))

        // PBKDF2-HMAC-SHA256 RFC 6070 / NIST standard vector sanity (1 iteration matches HMAC-SHA256(pw, salt||1))
        val salt = "salt".toByteArray(StandardCharsets.US_ASCII)
        val dk1 = NyanCrypto.pbkdf2HmacSha256("password".toByteArray(StandardCharsets.US_ASCII), salt, 1, 32)
        val expected1 = NyanCrypto.hmacSha256("password".toByteArray(StandardCharsets.US_ASCII), salt + byteArrayOf(0, 0, 0, 1))
        assertArrayEquals(expected1, dk1)
    }

    @Test
    fun testNyanWireV2ProtocolRoundTrip() {
        assertEquals(2L, ProtocolConstants.PROTOCOL_VERSION)

        val srvHello = ServerHelloMsg(
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            hostName = "Win11-桌面主机",
            deviceId = "123456789",
            serverEcdhPubKey = ByteArray(64) { it.toByte() },
            serverNonce = ByteArray(32) { (it * 3).toByte() },
            unattendedSalt = ByteArray(16) { 0x5A },
            hasUnattendedPassword = true,
            identityPubKey = ByteArray(64) { (it + 11).toByte() },
            identitySignature = ByteArray(64) { (it + 29).toByte() },
        )
        val decodedSrv = ProtocolCodec.deserializeServerHello(ProtocolCodec.serializeServerHello(srvHello))
        assertEquals(2L, decodedSrv.protocolVersion)
        assertEquals(srvHello.hostName, decodedSrv.hostName)
        assertEquals(srvHello.deviceId, decodedSrv.deviceId)
        assertArrayEquals(srvHello.serverEcdhPubKey, decodedSrv.serverEcdhPubKey)
        assertArrayEquals(srvHello.identityPubKey, decodedSrv.identityPubKey)
        assertArrayEquals(srvHello.identitySignature, decodedSrv.identitySignature)
        assertTrue(decodedSrv.hasUnattendedPassword)

        val auth = AuthResultMsg(
            accepted = true,
            errorMessage = "",
            permissions = SessionPermissions(allowInput = true, allowClipboard = true, allowFileTransfer = true, allowAudio = false),
            monitors = listOf(
                MonitorInfo(0, "\\\\.\\DISPLAY1", 0, 0, 2560, 1440, true, 1.5f),
                MonitorInfo(1, "\\\\.\\DISPLAY2", 2560, 0, 1920, 1080, false, 1.0f),
            ),
            activeMonitor = 1,
        )
        val decodedAuth = ProtocolCodec.deserializeAuthResult(ProtocolCodec.serializeAuthResult(auth))
        assertTrue(decodedAuth.accepted)
        assertFalse(decodedAuth.permissions.allowAudio)
        assertEquals(2, decodedAuth.monitors.size)
        assertEquals(2560, decodedAuth.monitors[0].width)
        assertEquals(1.5f, decodedAuth.monitors[0].dpiScale, 0.0001f)
        assertEquals(1, decodedAuth.activeMonitor)

        val cfg = SessionConfigMsg(
            preferredCodec = VideoCodecType.H264,
            quality = QualityPreset.High,
            targetFps = 60,
            audioEnabled = true,
            clipboardEnabled = true,
            preferredAudioCodec = AudioCodecType.Opus,
        )
        assertEquals(cfg, ProtocolCodec.deserializeSessionConfig(ProtocolCodec.serializeSessionConfig(cfg)))

        val pingBytes = ProtocolCodec.serializePing(1700000000123L, 42)
        assertEquals(12, pingBytes.size)
        assertEquals(1700000000123L, ProtocolCodec.deserializePong(pingBytes))

        val vf = VideoFrameMsg(99L, 123456789L, VideoCodecType.H264, 1920, 1080, 0, true, byteArrayOf(0, 0, 0, 1, 0x67, 0x42))
        val vf2 = ProtocolCodec.deserializeVideoFrame(ProtocolCodec.serializeVideoFrame(vf))
        assertEquals(vf.frameId, vf2.frameId)
        assertEquals(vf.width, vf2.width)
        assertArrayEquals(vf.payload, vf2.payload)

        val af = AudioFrameMsg(7L, 48000, 2, AudioCodecType.Opus.code, byteArrayOf(1, 2, 3, 4))
        val af2 = ProtocolCodec.deserializeAudioFrame(ProtocolCodec.serializeAudioFrame(af))
        assertEquals(af.sampleRate, af2.sampleRate)
        assertEquals(AudioCodecType.Opus.code, af2.codec)
        assertArrayEquals(af.payload, af2.payload)

        val mouse = MouseEventMsg(MouseAction.WheelVertical, 0.25, 0.75, -120)
        assertEquals(mouse, ProtocolCodec.deserializeMouseEvent(ProtocolCodec.serializeMouseEvent(mouse)))

        val key = KeyEventMsg(virtualKey = 0x41, scanCode = 0, isDown = true, isExtended = false)
        assertEquals(key, ProtocolCodec.deserializeKeyEvent(ProtocolCodec.serializeKeyEvent(key)))

        val offer = FileTransferOfferMsg(12L, true, "C:\\Users\\test.txt", "test.txt", 4096L)
        assertEquals(offer, ProtocolCodec.deserializeFileTransferOffer(ProtocolCodec.serializeFileTransferOffer(offer)))
        val accept = FileTransferAcceptMsg(12L, true, "C:\\Users\\test.txt", 4096L, "")
        assertEquals(accept, ProtocolCodec.deserializeFileTransferAccept(ProtocolCodec.serializeFileTransferAccept(accept)))
        val chunk = FileTransferChunkMsg(12L, 0L, ByteArray(128) { it.toByte() })
        val chunk2 = ProtocolCodec.deserializeFileTransferChunk(ProtocolCodec.serializeFileTransferChunk(chunk))
        assertArrayEquals(chunk.data, chunk2.data)
        val comp = FileTransferCompleteMsg(12L, true, ByteArray(32) { 0x11 }, "")
        val comp2 = ProtocolCodec.deserializeFileTransferComplete(ProtocolCodec.serializeFileTransferComplete(comp))
        assertArrayEquals(comp.sha256, comp2.sha256)
    }

    @Test
    fun testImaAdpcmPacked10ByteAndOpusHeadCsd0() {
        val frames = 960
        val pcm = ShortArray(frames * 2)
        for (i in 0 until frames) {
            pcm[i * 2] = (sin(2.0 * PI * 440.0 * i / 48000.0) * 16000.0).toInt().toShort()
            pcm[i * 2 + 1] = (sin(2.0 * PI * 880.0 * i / 48000.0) * 14000.0).toInt().toShort()
        }
        val encoded = ImaAdpcmStereoDecoder.encode(pcm)
        // Protocol v2 explicit 10-byte packed header (zero MSVC struct tail padding!)
        assertEquals(ImaAdpcmStereoDecoder.HEADER_SIZE + (frames - 1), encoded.size)
        val decoded = ImaAdpcmStereoDecoder.decode(encoded)
        assertNotNull(decoded)
        assertEquals(pcm.size, decoded!!.size)
        assertEquals(pcm[0], decoded[0])
        assertEquals(pcm[1], decoded[1])

        var sumSq = 0.0
        var count = 0
        for (i in 48 until pcm.size) {
            val diff = (pcm[i].toInt() - decoded[i].toInt()).toDouble()
            sumSq += diff * diff
            count++
        }
        val rms = kotlin.math.sqrt(sumSq / count)
        assertTrue("ADPCM steady-state RMS too high: $rms", rms < 500.0)

        // Verify RFC 7845 19-byte OpusHead CSD-0 structure for Android MediaCodec
        val csd0 = OpusAudioDecoder.buildOpusHeadCsd0(channels = 2, sampleRate = 48000)
        assertEquals(19, csd0.size)
        assertEquals("OpusHead", String(csd0, 0, 8, StandardCharsets.US_ASCII))
        assertEquals(1, csd0[8].toInt())
        assertEquals(2, csd0[9].toInt())
        val rate = ByteBuffer.wrap(csd0, 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(48000, rate)
    }

    @Test
    fun testIpv6BracketedEndpointParsingAndGlobalPriority() {
        val eps = ReliableUdpChannel.parseEndpoints(
            listOf(
                "192.168.1.20:19528",
                "[fe80::1]:19528",
                "[2001:db8:abcd::42]:19528",
                "127.0.0.1:19528",
                "[2001:db8:abcd::42]:19528", // duplicate
                "malformed-entry",
            ),
        )
        assertEquals(4, eps.size)
        assertTrue("Global unicast IPv6 must be sorted first", LanDiscovery.isGlobalUnicastIpv6(eps[0].address))
        assertEquals(19528, eps[0].port)
        assertEquals("[2001:db8::1]:19528", ReliableUdpChannel.formatEndpoint("2001:db8::1", 19528))
        assertEquals("192.168.1.10:19528", ReliableUdpChannel.formatEndpoint("192.168.1.10", 19528))
    }

    @Test
    fun testSecureConnectionPriorityPreemptionUnderBackpressure() {
        val writtenTypes = mutableListOf<MsgType>()
        var simulatedBacklog = SecureConnection.BULK_BACKPRESSURE_BYTES + 1024L

        val fakeTransport = object : ByteTransport {
            override val transportKind = TransportKind.P2pUdp
            override val peerAddress = "127.0.0.1"
            override val peerPort = 19528
            override val isOpen = true
            override val pendingBytesToWrite: Long get() = simulatedBacklog

            override fun write(bytes: ByteArray): Boolean {
                val rawType = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
                MsgType.fromCode(rawType)?.let { writtenTypes += it }
                return true
            }

            override fun startReading(
                scope: CoroutineScope,
                onData: (ByteArray) -> Unit,
                onClosed: () -> Unit,
                onError: (String) -> Unit,
            ) = Unit

            override fun close() = Unit
        }

        val conn = SecureConnection(fakeTransport)
        val key = NyanCrypto.randomBytes(32)
        val salt = NyanCrypto.randomBytes(4)
        conn.enableEncryption(key, salt, key, salt)

        // Under >= 64 KB backpressure, Bulk chunks must stay parked while Critical MouseEvent sails immediately
        assertTrue(conn.sendMessage(MsgType.FileTransferChunk, ByteArray(1024)))
        assertTrue(conn.sendMessage(MsgType.FileTransferChunk, ByteArray(1024)))
        assertEquals(0, writtenTypes.size)

        assertTrue(conn.sendMessage(MsgType.MouseEvent, ProtocolCodec.serializeMouseEvent(MouseEventMsg())))
        assertEquals(listOf(MsgType.MouseEvent), writtenTypes)

        // Once backlog drops below 64 KB, parked Bulk chunks drain in order
        simulatedBacklog = 0L
        assertTrue(conn.flushOutgoing())
        assertEquals(listOf(MsgType.MouseEvent, MsgType.FileTransferChunk, MsgType.FileTransferChunk), writtenTypes)
    }

    @Test
    fun testTileDeltaQUncompress() {
        val original = ByteArray(16 * 16 * 4) { ((it * 37) and 0xFF).toByte() }
        val deflater = Deflater(4)
        deflater.setInput(original)
        deflater.finish()
        val zlibBuf = ByteArray(original.size * 2)
        val compressedLen = deflater.deflate(zlibBuf)
        deflater.end()

        val qCompressed = ByteArray(4 + compressedLen)
        ByteBuffer.wrap(qCompressed, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(original.size)
        System.arraycopy(zlibBuf, 0, qCompressed, 4, compressedLen)

        val restored = TileDeltaDecoder.qUncompress(qCompressed)
        assertNotNull(restored)
        assertArrayEquals(original, restored)
    }

    @Test
    fun testReliableUdpChannelPunchAndOrderedStream() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val chA = ReliableUdpChannel()
        val chB = ReliableUdpChannel()
        try {
            val localhost = InetAddress.getByName("127.0.0.1")
            val token = "fedcba9876543210fedcba9876543210"

            val punchA = async(Dispatchers.IO) { chA.punch(ioScope, token, listOf(UdpEndpoint(localhost, chB.localPort)), 3000) }
            val punchB = async(Dispatchers.IO) { chB.punch(ioScope, token, listOf(UdpEndpoint(localhost, chA.localPort)), 3000) }

            assertTrue("Channel A punch should succeed", punchA.await())
            assertTrue("Channel B punch should succeed", punchB.await())

            val payload = ByteArray(64 * 1024) { ((it * 13) and 0xFF).toByte() }
            val receivedB = ByteArrayOutputStream()
            val doneB = CompletableDeferred<ByteArray>()

            chB.startReading(
                scope = ioScope,
                onData = { chunk ->
                    receivedB.write(chunk)
                    if (receivedB.size() >= payload.size) {
                        doneB.complete(receivedB.toByteArray())
                    }
                },
                onClosed = {},
                onError = {},
            )
            chA.startReading(ioScope, onData = {}, onClosed = {}, onError = {})

            assertTrue(chA.write(payload))
            val got = withTimeout(5000L) { doneB.await() }
            assertArrayEquals(payload, got)
            assertTrue(chA.currentCwnd >= ReliableUdpChannel.MIN_CWND.toInt())
        } finally {
            chA.close()
            chB.close()
            ioScope.cancel()
        }
    }

    @Test
    fun testSecureConnectionLoopbackEcdhEcdsaV2Exchange() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptDeferred = async(Dispatchers.IO) { serverSocket.accept() }
        val clientRaw = Socket("127.0.0.1", serverSocket.localPort)
        val serverRaw = acceptDeferred.await()
        serverSocket.close()

        val serverConn = SecureConnection(TcpByteTransport(serverRaw, TransportKind.DirectTcp))
        val clientConn = SecureConnection(TcpByteTransport(clientRaw, TransportKind.DirectTcp))

        try {
            val serverIdentity = EcdsaP256IdentityKeyPair()
            val serverEcdh = EcdhP256KeyPair()
            val serverNonce = NyanCrypto.randomBytes(32)
            val hostDeviceId = "111222333"
            val gotEncryptedMouse = CompletableDeferred<MouseEventMsg>()

            serverConn.start(
                scope = ioScope,
                onMessage = { type, payload ->
                    when (type) {
                        MsgType.ClientHello -> {
                            val cli = ProtocolCodec.deserializeClientHello(payload)
                            assertEquals(ProtocolConstants.PROTOCOL_VERSION, cli.protocolVersion)
                            val shared = serverEcdh.deriveSharedSecret(cli.clientEcdhPubKey)
                            val keys = NyanCrypto.deriveSessionKeys(shared, serverNonce, cli.clientNonce)
                            val expectedPw = NyanCrypto.hashTempPassword("nyan-pass", hostDeviceId)
                            val expectedProof = NyanCrypto.computeAuthProof(keys.authKey, expectedPw, serverNonce, cli.clientNonce)
                            assertTrue(NyanCrypto.constantTimeEqual(expectedProof, cli.tempPasswordProof))
                            // NyanWire v2 (aligned with Nyan-Desk-Core / Windows Host):
                            // enable AES-256-GCM immediately after ClientHello BEFORE sending AuthResult (s2c seq = 0).
                            serverConn.enableEncryption(keys.s2cKey, keys.s2cSalt, keys.c2sKey, keys.c2sSalt)
                            serverConn.sendMessage(MsgType.AuthResult, ProtocolCodec.serializeAuthResult(AuthResultMsg(accepted = true)))
                        }

                        MsgType.MouseEvent -> {
                            gotEncryptedMouse.complete(ProtocolCodec.deserializeMouseEvent(payload))
                        }

                        else -> Unit
                    }
                },
                onDisconnected = {},
                onError = {},
            )

            var clientPendingKeys: com.nyandesk.android.core.SessionKeys? = null
            clientConn.start(
                scope = ioScope,
                onMessage = { type, payload ->
                    when (type) {
                        MsgType.ServerHello -> {
                            val srv = ProtocolCodec.deserializeServerHello(payload)
                            assertEquals(ProtocolConstants.PROTOCOL_VERSION, srv.protocolVersion)
                            // Verify Host ECDSA-P256 Identity Signature!
                            val challenge = NyanCrypto.buildIdentityChallengeHash(srv.serverEcdhPubKey, srv.serverNonce, srv.deviceId)
                            assertTrue(NyanCrypto.verifyEcdsaP256Signature(srv.identityPubKey, challenge, srv.identitySignature))

                            val cliEcdh = EcdhP256KeyPair()
                            val cliNonce = NyanCrypto.randomBytes(32)
                            val shared = cliEcdh.deriveSharedSecret(srv.serverEcdhPubKey)
                            val keys = NyanCrypto.deriveSessionKeys(shared, srv.serverNonce, cliNonce)
                            clientPendingKeys = keys
                            val pwDigest = NyanCrypto.hashTempPassword("nyan-pass", srv.deviceId)
                            val proof = NyanCrypto.computeAuthProof(keys.authKey, pwDigest, srv.serverNonce, cliNonce)
                            clientConn.sendMessage(
                                MsgType.ClientHello,
                                ProtocolCodec.serializeClientHello(
                                    ClientHelloMsg(
                                        clientName = "AndroidUnit",
                                        deviceId = "987654321",
                                        clientEcdhPubKey = cliEcdh.publicKeyRaw64,
                                        clientNonce = cliNonce,
                                        tempPasswordProof = proof,
                                    ),
                                ),
                            )
                            clientConn.enableEncryption(keys.c2sKey, keys.c2sSalt, keys.s2cKey, keys.s2cSalt)
                        }

                        MsgType.AuthResult -> {
                            val res = ProtocolCodec.deserializeAuthResult(payload)
                            assertTrue(res.accepted)
                            assertNotNull(clientPendingKeys)
                            clientConn.sendMessage(
                                MsgType.MouseEvent,
                                ProtocolCodec.serializeMouseEvent(MouseEventMsg(MouseAction.LeftDown, 0.42, 0.84, 0)),
                            )
                        }

                        else -> Unit
                    }
                },
                onDisconnected = {},
                onError = {},
            )

            val challenge = NyanCrypto.buildIdentityChallengeHash(serverEcdh.publicKeyRaw64, serverNonce, hostDeviceId)
            serverConn.sendMessage(
                MsgType.ServerHello,
                ProtocolCodec.serializeServerHello(
                    ServerHelloMsg(
                        hostName = "HostPC",
                        deviceId = hostDeviceId,
                        serverEcdhPubKey = serverEcdh.publicKeyRaw64,
                        serverNonce = serverNonce,
                        identityPubKey = serverIdentity.publicKeyRaw64,
                        identitySignature = serverIdentity.signHash(challenge),
                    ),
                ),
            )

            val mouse = withTimeout(5000L) { gotEncryptedMouse.await() }
            assertEquals(MouseAction.LeftDown, mouse.action)
            assertEquals(0.42, mouse.normX, 0.0001)
            assertEquals(0.84, mouse.normY, 0.0001)
        } finally {
            clientConn.close()
            serverConn.close()
            ioScope.cancel()
        }
    }

    @Test
    fun testServiceSettingsRelayConfigurationGatesAccountEntry() {
        // Default: relay disabled -> client account entry must NOT show
        val defaultCfg = ServiceSettings()
        assertFalse(defaultCfg.isRelayConfigured)
        assertFalse(defaultCfg.hasAccountSession)

        // Relay enabled but blank host -> must NOT show
        val blankHost = ServiceSettings(enabled = true, serverHost = "   ")
        assertFalse(blankHost.isRelayConfigured)

        // Host provided but relay disabled -> must NOT show
        val disabledWithHost = ServiceSettings(enabled = false, serverHost = "relay.example.com")
        assertFalse(disabledWithHost.isRelayConfigured)

        // Relay enabled AND non-blank host -> client account entry shows
        val configured = ServiceSettings(enabled = true, serverHost = "relay.example.com")
        assertTrue(configured.isRelayConfigured)
        assertFalse(configured.hasAccountSession)

        // With member session
        val signedIn = configured.copy(
            accountToken = "abcdef0123456789",
            accountUsername = "alice",
            accountDisplayName = "爱丽丝",
        )
        assertTrue(signedIn.isRelayConfigured)
        assertTrue(signedIn.hasAccountSession)
    }

    @Test
    fun testClientHelloSameAccountProofWireCompatAndTokenHash() {
        val legacyHello = ClientHelloMsg(
            clientName = "LegacyPhone",
            deviceId = "123456789",
            clientEcdhPubKey = ByteArray(64) { 0x11 },
            clientNonce = ByteArray(32) { 0x22 },
            tempPasswordProof = ByteArray(32) { 0x33 },
        )
        val legacyBytes = ProtocolCodec.serializeClientHello(legacyHello)
        val decodedLegacy = ProtocolCodec.deserializeClientHello(legacyBytes)
        assertEquals(0, decodedLegacy.sameAccountProof.size)
        assertArrayEquals(legacyHello.tempPasswordProof, decodedLegacy.tempPasswordProof)

        val token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val digest = NyanCrypto.hashSameAccountToken(token)
        assertEquals(32, digest.size)
        val authKey = ByteArray(32) { 0x44 }
        val serverNonce = ByteArray(32) { 0x55 }
        val clientNonce = ByteArray(32) { 0x66 }
        val proof = NyanCrypto.computeAuthProof(authKey, digest, serverNonce, clientNonce)

        val sameAcctHello = legacyHello.copy(
            tempPasswordProof = ByteArray(0),
            sameAccountProof = proof,
        )
        val sameAcctBytes = ProtocolCodec.serializeClientHello(sameAcctHello)
        val decodedSameAcct = ProtocolCodec.deserializeClientHello(sameAcctBytes)
        assertEquals(0, decodedSameAcct.tempPasswordProof.size)
        assertArrayEquals(proof, decodedSameAcct.sameAccountProof)
    }

    @Test
    fun testSecureConnectionLoopbackSameAccountZeroAuthExchange() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptDeferred = async(Dispatchers.IO) { serverSocket.accept() }
        val clientRaw = Socket("127.0.0.1", serverSocket.localPort)
        val serverRaw = acceptDeferred.await()
        serverSocket.close()

        val serverConn = SecureConnection(TcpByteTransport(serverRaw, TransportKind.RelayTcp))
        val clientConn = SecureConnection(TcpByteTransport(clientRaw, TransportKind.RelayTcp))

        val sharedAccountAuthToken = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        val hostDeviceId = "901111111"

        try {
            val serverIdentity = EcdsaP256IdentityKeyPair()
            val serverEcdh = EcdhP256KeyPair()
            val serverNonce = NyanCrypto.randomBytes(32)
            val gotEncryptedMouse = CompletableDeferred<MouseEventMsg>()

            serverConn.start(
                scope = ioScope,
                onMessage = { type, payload ->
                    when (type) {
                        MsgType.ClientHello -> {
                            val cli = ProtocolCodec.deserializeClientHello(payload)
                            // Password proofs MUST be empty for passwordless same-account handshake
                            assertEquals(0, cli.tempPasswordProof.size)
                            assertEquals(0, cli.unattendedProof.size)
                            assertEquals(32, cli.sameAccountProof.size)

                            val shared = serverEcdh.deriveSharedSecret(cli.clientEcdhPubKey)
                            val keys = NyanCrypto.deriveSessionKeys(shared, serverNonce, cli.clientNonce)
                            val expectedDigest = NyanCrypto.hashSameAccountToken(sharedAccountAuthToken)
                            val expectedProof = NyanCrypto.computeAuthProof(
                                keys.authKey,
                                expectedDigest,
                                serverNonce,
                                cli.clientNonce,
                            )
                            assertTrue(
                                "Valid same-account proof must authenticate without password",
                                NyanCrypto.constantTimeEqual(expectedProof, cli.sameAccountProof),
                            )

                            // Wrong token MUST NOT match
                            val forgedDigest = NyanCrypto.hashSameAccountToken("0000000000000000000000000000000000000000000000000000000000000000")
                            val forgedProof = NyanCrypto.computeAuthProof(
                                keys.authKey,
                                forgedDigest,
                                serverNonce,
                                cli.clientNonce,
                            )
                            assertFalse(NyanCrypto.constantTimeEqual(forgedProof, cli.sameAccountProof))

                            serverConn.enableEncryption(keys.s2cKey, keys.s2cSalt, keys.c2sKey, keys.c2sSalt)
                            serverConn.sendMessage(
                                MsgType.AuthResult,
                                ProtocolCodec.serializeAuthResult(AuthResultMsg(accepted = true)),
                            )
                        }

                        MsgType.MouseEvent -> {
                            gotEncryptedMouse.complete(ProtocolCodec.deserializeMouseEvent(payload))
                        }

                        else -> Unit
                    }
                },
                onDisconnected = {},
                onError = {},
            )

            var clientPendingKeys: com.nyandesk.android.core.SessionKeys? = null
            clientConn.start(
                scope = ioScope,
                onMessage = { type, payload ->
                    when (type) {
                        MsgType.ServerHello -> {
                            val srv = ProtocolCodec.deserializeServerHello(payload)
                            val challenge = NyanCrypto.buildIdentityChallengeHash(
                                srv.serverEcdhPubKey,
                                srv.serverNonce,
                                srv.deviceId,
                            )
                            assertTrue(
                                NyanCrypto.verifyEcdsaP256Signature(
                                    srv.identityPubKey,
                                    challenge,
                                    srv.identitySignature,
                                ),
                            )

                            val cliEcdh = EcdhP256KeyPair()
                            val cliNonce = NyanCrypto.randomBytes(32)
                            val shared = cliEcdh.deriveSharedSecret(srv.serverEcdhPubKey)
                            val keys = NyanCrypto.deriveSessionKeys(shared, srv.serverNonce, cliNonce)
                            clientPendingKeys = keys

                            val tokDigest = NyanCrypto.hashSameAccountToken(sharedAccountAuthToken)
                            val proof = NyanCrypto.computeAuthProof(
                                keys.authKey,
                                tokDigest,
                                srv.serverNonce,
                                cliNonce,
                            )
                            clientConn.sendMessage(
                                MsgType.ClientHello,
                                ProtocolCodec.serializeClientHello(
                                    ClientHelloMsg(
                                        clientName = "AndroidSameAcct",
                                        deviceId = "901222222",
                                        clientEcdhPubKey = cliEcdh.publicKeyRaw64,
                                        clientNonce = cliNonce,
                                        sameAccountProof = proof,
                                    ),
                                ),
                            )
                            clientConn.enableEncryption(keys.c2sKey, keys.c2sSalt, keys.s2cKey, keys.s2cSalt)
                        }

                        MsgType.AuthResult -> {
                            val res = ProtocolCodec.deserializeAuthResult(payload)
                            assertTrue(res.accepted)
                            assertNotNull(clientPendingKeys)
                            clientConn.sendMessage(
                                MsgType.MouseEvent,
                                ProtocolCodec.serializeMouseEvent(MouseEventMsg(MouseAction.RightDown, 0.25, 0.75, 0)),
                            )
                        }

                        else -> Unit
                    }
                },
                onDisconnected = {},
                onError = {},
            )

            val challenge = NyanCrypto.buildIdentityChallengeHash(serverEcdh.publicKeyRaw64, serverNonce, hostDeviceId)
            serverConn.sendMessage(
                MsgType.ServerHello,
                ProtocolCodec.serializeServerHello(
                    ServerHelloMsg(
                        hostName = "Office-Win11",
                        deviceId = hostDeviceId,
                        serverEcdhPubKey = serverEcdh.publicKeyRaw64,
                        serverNonce = serverNonce,
                        identityPubKey = serverIdentity.publicKeyRaw64,
                        identitySignature = serverIdentity.signHash(challenge),
                    ),
                ),
            )

            val mouse = withTimeout(5000L) { gotEncryptedMouse.await() }
            assertEquals(MouseAction.RightDown, mouse.action)
            assertEquals(0.25, mouse.normX, 0.0001)
            assertEquals(0.75, mouse.normY, 0.0001)
        } finally {
            clientConn.close()
            serverConn.close()
            ioScope.cancel()
        }
    }

    @Test
    fun testNetworkFeedback27ByteContractAndNativeCoreFallback() {
        val fb = NetworkFeedbackMsg(
            lastReceivedFrameId = 0x0102_0304_0506_0708L,
            lastFrameTimestampMs = 1_700_000_000_456L,
            recvBitrateBps = 1_250_000L,
            decodedFpsX10 = 595,
            rttMs = 38,
            decodeTimeMs = 7,
            flags = NetworkFeedbackFlags.NEED_KEYFRAME or NetworkFeedbackFlags.CONGESTED,
        )
        val raw = ProtocolCodec.serializeNetworkFeedback(fb)
        assertEquals(27, raw.size)
        assertArrayEquals(raw, NativeCore.serializeNetworkFeedback(fb))

        // Verify exact little-endian layout matching nyan-wire
        assertEquals(0x08.toByte(), raw[0])
        assertEquals(0x01.toByte(), raw[7])
        assertEquals((NetworkFeedbackFlags.NEED_KEYFRAME or NetworkFeedbackFlags.CONGESTED).toByte(), raw[26])

        val decoded = ProtocolCodec.deserializeNetworkFeedback(raw)
        assertEquals(fb, decoded)
    }

    @Test
    fun testFourTierQosPriorityAndMouseMoveCoalescing() {
        assertEquals(PacketPriority.Critical, PacketPriority.forMsgType(MsgType.NetworkFeedback))
        assertEquals(PacketPriority.Critical, PacketPriority.forMsgType(MsgType.MouseEvent))
        assertEquals(PacketPriority.Audio, PacketPriority.forMsgType(MsgType.AudioFrame))
        assertEquals(PacketPriority.Video, PacketPriority.forMsgType(MsgType.VideoFrame))
        assertEquals(PacketPriority.Bulk, PacketPriority.forMsgType(MsgType.FileTransferChunk))

        val sent = mutableListOf<Pair<MsgType, ByteArray>>()
        var simulatedBacklog = SecureConnection.AUDIO_BACKPRESSURE_BYTES + 1024L

        val fakeTransport = object : ByteTransport {
            override val transportKind = TransportKind.P2pUdp
            override val peerAddress = "127.0.0.1"
            override val peerPort = 19528
            override val isOpen = true
            override val pendingBytesToWrite: Long get() = simulatedBacklog

            override fun write(bytes: ByteArray): Boolean {
                val rawType = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
                val body = bytes.copyOfRange(ProtocolConstants.FRAME_HEADER_SIZE, bytes.size)
                MsgType.fromCode(rawType)?.let { sent += it to body }
                return true
            }

            override fun startReading(
                scope: CoroutineScope,
                onData: (ByteArray) -> Unit,
                onClosed: () -> Unit,
                onError: (String) -> Unit,
            ) = Unit

            override fun close() = Unit
        }

        val conn = SecureConnection(fakeTransport)

        // Park Bulk, Video, Audio under high backpressure; Audio > Video > Bulk must drain in strict tier order
        assertTrue(conn.sendMessage(MsgType.FileTransferChunk, ByteArray(4096)))
        assertTrue(conn.sendMessage(MsgType.VideoFrame, ProtocolCodec.serializeVideoFrame(VideoFrameMsg(1L, 10L, VideoCodecType.H264, 640, 360, 0, false, ByteArray(64)))))
        // Keyframe preempts stale queued video delta frame
        assertTrue(conn.sendMessage(MsgType.VideoFrame, ProtocolCodec.serializeVideoFrame(VideoFrameMsg(2L, 20L, VideoCodecType.H264, 640, 360, 0, true, ByteArray(64)))))
        assertTrue(conn.sendMessage(MsgType.AudioFrame, ByteArray(120)))
        assertEquals(0, sent.size)

        // Bulk does NOT count toward mediaBacklogBytes
        val mediaBacklogWithBulk = conn.mediaBacklogBytes
        assertTrue(mediaBacklogWithBulk < simulatedBacklog + 2000L)

        // Critical NetworkFeedback sails immediately even under severe backpressure
        assertTrue(conn.sendMessage(MsgType.NetworkFeedback, ProtocolCodec.serializeNetworkFeedback(NetworkFeedbackMsg(2L, 20L, 500_000L, 300, 20, 4, 0))))
        assertEquals(listOf(MsgType.NetworkFeedback), sent.map { it.first })

        // Release backpressure -> Audio first, then only the Video keyframe (stale delta preempted), then Bulk
        simulatedBacklog = 0L
        assertTrue(conn.flushOutgoing())
        assertEquals(
            listOf(MsgType.NetworkFeedback, MsgType.AudioFrame, MsgType.VideoFrame, MsgType.FileTransferChunk),
            sent.map { it.first },
        )
        val deliveredVf = ProtocolCodec.deserializeVideoFrame(sent[2].second)
        assertEquals(2L, deliveredVf.frameId)
        assertTrue(deliveredVf.isKeyFrame)
    }

    @Test
    fun codecCapabilitiesWireFormatAndNegotiation() {
        val msg = CodecCapabilitiesMsg(
            encodeCaps = CodecCapBits.TILE_DELTA or CodecCapBits.H264 or CodecCapBits.HEVC or CodecCapBits.AV1 or CodecCapBits.HYBRID_STILL or CodecCapBits.UDP_MEDIA_DATAGRAM,
            decodeCaps = CodecCapBits.TILE_DELTA or CodecCapBits.H264 or CodecCapBits.HEVC or CodecCapBits.HYBRID_STILL,
            maxWidth = 3840,
            maxHeight = 2160,
            maxFps = 60,
            flags = CodecCapFlags.AUTO_SELECT or CodecCapFlags.ENABLE_HYBRID_STILL or CodecCapFlags.ENABLE_UDP_FEC,
            reserved = 0,
        )
        val wire = ProtocolCodec.serializeCodecCapabilities(msg)
        assertEquals(12, wire.size)
        val parsed = ProtocolCodec.deserializeCodecCapabilities(wire)
        assertEquals(msg, parsed)

        assertEquals(PacketPriority.Critical, PacketPriority.forMsgType(MsgType.CodecCapabilities))
        assertEquals(PacketPriority.Video, PacketPriority.forMsgType(MsgType.StillFrame))

        // Auto-select picks AV1 > HEVC > H.264 > TileDelta
        assertEquals(
            VideoCodecType.Hevc,
            ProtocolCodec.negotiateVideoCodec(msg.encodeCaps, msg.decodeCaps, VideoCodecType.H264, autoSelect = true),
        )
        // Explicit user choice honored when mutually supported
        assertEquals(
            VideoCodecType.H264,
            ProtocolCodec.negotiateVideoCodec(msg.encodeCaps, msg.decodeCaps, VideoCodecType.H264, autoSelect = false),
        )
        // Unsupported requested codec falls back gracefully
        assertEquals(
            VideoCodecType.Hevc,
            ProtocolCodec.negotiateVideoCodec(msg.encodeCaps, msg.decodeCaps, VideoCodecType.Av1, autoSelect = false),
        )
        // DynamicQualityMode wire flags (default 0 -> Balanced, backward compatible)
        assertEquals(DynamicQualityMode.Balanced, DynamicQualityMode.fromCapFlags(0))
        assertEquals(
            DynamicQualityMode.LatencyFirst,
            DynamicQualityMode.fromCapFlags(CodecCapFlags.AUTO_SELECT or DynamicQualityMode.LatencyFirst.toCapFlags()),
        )
        assertEquals(
            DynamicQualityMode.Off,
            DynamicQualityMode.fromCapFlags(CodecCapFlags.AUTO_SELECT or DynamicQualityMode.Off.toCapFlags()),
        )
    }

    @Test
    fun hevcAndAv1KeyframeDetection() {
        val hevcIdr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0xAF.toByte()) // NAL type 19 (IDR_W_RADL)
        val hevcTrail = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x02, 0x01, 0x00) // NAL type 1 (TRAIL_R)
        assertTrue(H264HardwareDecoder.containsKeyFrame(VideoCodecType.Hevc, hevcIdr))
        assertFalse(H264HardwareDecoder.containsKeyFrame(VideoCodecType.Hevc, hevcTrail))

        // AV1 Temporal Delimiter (0x12, 0x00) + Sequence Header (0x0A, 0x02, 0xAA, 0xBB)
        val av1Key = byteArrayOf(0x12, 0x00, 0x0A, 0x02, 0xAA.toByte(), 0xBB.toByte())
        val av1Delta = byteArrayOf(0x12, 0x00, 0x32, 0x02, 0x11, 0x22)
        assertTrue(H264HardwareDecoder.containsKeyFrame(VideoCodecType.Av1, av1Key))
        assertFalse(H264HardwareDecoder.containsKeyFrame(VideoCodecType.Av1, av1Delta))
    }

    @Test
    fun cauchyRsFecRecoversArbitraryMultiPacketLosses() {
        val payload = ByteArray(8_321) { i -> ((i * 73 + 19) and 0xFF).toByte() }
        val encoded = FecCodec.encodeFrame(payload, parityShards = 3)!!
        assertEquals(8, encoded.dataShards)
        assertEquals(3, encoded.parityShards)
        assertEquals(11, encoded.shards.size)

        // Drop 3 arbitrary data shards (0, 3, 7) and reconstruct purely from remaining 5 data + 3 parity shards
        val received = Array<ByteArray?>(encoded.shards.size) { idx ->
            if (idx == 0 || idx == 3 || idx == 7) null else encoded.shards[idx]
        }
        val decoded = FecCodec.decodeFrame(
            dataShards = encoded.dataShards,
            parityShards = encoded.parityShards,
            origLen = payload.size,
            received = received,
        )!!
        assertTrue(decoded.usedFec)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test
    fun encryptedMediaDatagramReassemblerZeroHolRecovery() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val salt = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val sendCipher = Aes256GcmCipher(key, salt)
        val recvCipher = Aes256GcmCipher(key, salt)
        val reassembler = MediaDatagramReassembler()

        val frame2Payload = ByteArray(4_200) { ((it * 31) and 0xFF).toByte() }
        val fec2 = FecCodec.encodeFrame(frame2Payload, parityShards = 2)!!
        var pktSeq = 100L
        var recovered: com.nyandesk.android.network.ReassembledMediaFrame? = null
        // Drop shard 0 and shard 2 of frame 2; parity shards 4 and 5 must recover it cleanly!
        for ((idx, shard) in fec2.shards.withIndex()) {
            val curSeq = pktSeq++
            if (idx == 0 || idx == 2) continue
            val aad = FecCodec.buildMediaShardAad(
                msgTypeCode = MsgType.VideoFrame.code,
                mediaFrameId = 2L,
                mediaPktSeq = curSeq,
                shardIdx = idx,
                dataShards = fec2.dataShards,
            )
            val nonceSeq = FecCodec.MEDIA_NONCE_HIGH_BIT or (curSeq and 0xFFFF_FFFFL)
            val ct = sendCipher.encrypt(nonceSeq, aad, shard)
            val wire = ByteArray(FecCodec.MEDIA_DATAGRAM_META_SIZE + ct.size)
            wire[0] = fec2.parityShards.toByte()
            wire[1] = ((frame2Payload.size ushr 24) and 0xFF).toByte()
            wire[2] = ((frame2Payload.size ushr 16) and 0xFF).toByte()
            wire[3] = ((frame2Payload.size ushr 8) and 0xFF).toByte()
            wire[4] = (frame2Payload.size and 0xFF).toByte()
            System.arraycopy(ct, 0, wire, FecCodec.MEDIA_DATAGRAM_META_SIZE, ct.size)
            val meta = FecCodec.packMediaHeaderMeta(MsgType.VideoFrame.code, idx, fec2.dataShards)
            val res = reassembler.ingestShard(recvCipher, curSeq, 2L, meta, wire)
            if (res != null) recovered = res
        }

        assertNotNull(recovered)
        assertEquals(MsgType.VideoFrame, recovered!!.msgType)
        assertTrue(recovered.fecRecovered)
        assertArrayEquals(frame2Payload, recovered.payload)

        // Late shard from older video frame 1 must be dropped immediately (Zero-HoL!)
        val latePayload = ByteArray(64) { 0x5A }
        val lateAad = FecCodec.buildMediaShardAad(MsgType.VideoFrame.code, 1L, 50L, 0, 1)
        val lateCt = sendCipher.encrypt(FecCodec.MEDIA_NONCE_HIGH_BIT or 50L, lateAad, latePayload)
        val lateWire = ByteArray(FecCodec.MEDIA_DATAGRAM_META_SIZE + lateCt.size)
        lateWire[0] = 0
        lateWire[4] = latePayload.size.toByte()
        System.arraycopy(lateCt, 0, lateWire, FecCodec.MEDIA_DATAGRAM_META_SIZE, lateCt.size)
        val lateMeta = FecCodec.packMediaHeaderMeta(MsgType.VideoFrame.code, 0, 1)
        assertNull(reassembler.ingestShard(recvCipher, 50L, 1L, lateMeta, lateWire))
    }

    @Test
    fun testPathUpgradeCryptoAndNyupVerification() {
        val authKey = ByteArray(32) { (it * 5 + 1).toByte() }
        val token = "hot-upgrade-session-token-2026"

        val hostPkt = NyanCrypto.buildPathUpgradePacket(authKey, epoch = 1, isHost = true, sessionToken = token)
        val clientPkt = NyanCrypto.buildPathUpgradePacket(authKey, epoch = 1, isHost = false, sessionToken = token)
        assertEquals(NyanCrypto.PATH_UPGRADE_HANDSHAKE_LEN, hostPkt.size)
        assertEquals(NyanCrypto.PATH_UPGRADE_HANDSHAKE_LEN, clientPkt.size)

        assertTrue(NyanCrypto.verifyPathUpgradePacket(hostPkt, authKey, expectedEpoch = 1, expectPeerIsHost = true, sessionToken = token))
        assertTrue(NyanCrypto.verifyPathUpgradePacket(clientPkt, authKey, expectedEpoch = 1, expectPeerIsHost = false, sessionToken = token))
        // Cross-role, wrong epoch, wrong token, or tampered proof must all fail
        assertFalse(NyanCrypto.verifyPathUpgradePacket(hostPkt, authKey, expectedEpoch = 1, expectPeerIsHost = false, sessionToken = token))
        assertFalse(NyanCrypto.verifyPathUpgradePacket(hostPkt, authKey, expectedEpoch = 2, expectPeerIsHost = true, sessionToken = token))
        assertFalse(NyanCrypto.verifyPathUpgradePacket(hostPkt, authKey, expectedEpoch = 1, expectPeerIsHost = true, sessionToken = "other-token"))
        val tampered = hostPkt.copyOf()
        tampered[20] = (tampered[20].toInt() xor 0xFF).toByte()
        assertFalse(NyanCrypto.verifyPathUpgradePacket(tampered, authKey, expectedEpoch = 1, expectPeerIsHost = true, sessionToken = token))

        val keysEpoch1 = NyanCrypto.derivePathUpgradeKeys(authKey, epoch = 1, sessionToken = token)
        val keysEpoch2 = NyanCrypto.derivePathUpgradeKeys(authKey, epoch = 2, sessionToken = token)
        assertFalse(keysEpoch1.c2sKey.contentEquals(keysEpoch1.s2cKey))
        assertFalse(keysEpoch1.c2sKey.contentEquals(keysEpoch2.c2sKey))
    }

    @Test
    fun testNatPortClassificationPortPredictAndBirthdaySpray() {
        val cone = com.nyandesk.android.network.RendezvousClient.classifyNatObservations(
            listOf("203.0.113.1" to 40000, "203.0.113.1" to 40000, "203.0.113.1" to 40000),
        )
        assertEquals(com.nyandesk.android.core.NatType.OpenOrCone, cone.natType)
        assertEquals(0, cone.portDelta)
        assertFalse(cone.portRandom)

        val linear = com.nyandesk.android.network.RendezvousClient.classifyNatObservations(
            listOf("203.0.113.1" to 40000, "203.0.113.1" to 40003, "203.0.113.1" to 40006),
        )
        assertEquals(com.nyandesk.android.core.NatType.Symmetric, linear.natType)
        assertEquals(3, linear.portDelta)
        assertFalse(linear.portRandom)

        val randomHard = com.nyandesk.android.network.RendezvousClient.classifyNatObservations(
            listOf("203.0.113.1" to 41234, "203.0.113.1" to 59876, "203.0.113.1" to 19234),
        )
        assertEquals(com.nyandesk.android.core.NatType.Symmetric, randomHard.natType)
        assertNull(randomHard.portDelta)
        assertTrue(randomHard.portRandom)

        // PortPredict starts at k=1 (40003, 40006, ...) before k=0 (40000)
        val base = ReliableUdpChannel.parseEndpoints(listOf("203.0.113.1:40000")).first()
        val expanded = ReliableUdpChannel.expandPortPredictEndpoints(base, delta = 3, window = 6, includeJitter = false)
        assertEquals(40003, expanded[0].port)
        assertEquals(40006, expanded[1].port)
        assertEquals(40018, expanded[5].port)
        assertEquals(40000, expanded[6].port)

        // BirthdaySpray biases >= 70% into IANA ephemeral range when observed >= 49152
        val excluded = HashSet<Int>()
        val ports = ReliableUdpChannel.generateBirthdayPorts(observedPort = 54321, count = 256, exclude = excluded)
        assertEquals(256, ports.size)
        val inIana = ports.count { it >= 49152 }
        assertTrue("Expected >=180 ports in 49152..65535, got $inIana", inIana >= 180)
    }

    @Test
    fun testEncryptedAuthResultRejectionDecodesErrorMessage() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptDeferred = async(Dispatchers.IO) { serverSocket.accept() }
        val clientRaw = Socket("127.0.0.1", serverSocket.localPort)
        val serverRaw = acceptDeferred.await()
        serverSocket.close()

        val serverConn = SecureConnection(TcpByteTransport(serverRaw, TransportKind.DirectTcp))
        val clientConn = SecureConnection(TcpByteTransport(clientRaw, TransportKind.DirectTcp))

        try {
            val serverIdentity = EcdsaP256IdentityKeyPair()
            val serverEcdh = EcdhP256KeyPair()
            val serverNonce = NyanCrypto.randomBytes(32)
            val hostDeviceId = "555666777"
            val gotAuthResult = CompletableDeferred<AuthResultMsg>()

            serverConn.start(
                scope = ioScope,
                onMessage = { type, payload ->
                    if (type == MsgType.ClientHello) {
                        val cli = ProtocolCodec.deserializeClientHello(payload)
                        val shared = serverEcdh.deriveSharedSecret(cli.clientEcdhPubKey)
                        val keys = NyanCrypto.deriveSessionKeys(shared, serverNonce, cli.clientNonce)
                        serverConn.enableEncryption(keys.s2cKey, keys.s2cSalt, keys.c2sKey, keys.c2sSalt)
                        serverConn.sendMessage(
                            MsgType.AuthResult,
                            ProtocolCodec.serializeAuthResult(
                                AuthResultMsg(accepted = false, errorMessage = "访问密码错误"),
                            ),
                        )
                    }
                },
                onDisconnected = {},
                onError = {},
            )

            clientConn.start(
                scope = ioScope,
                onMessage = { type, payload ->
                    when (type) {
                        MsgType.ServerHello -> {
                            val srv = ProtocolCodec.deserializeServerHello(payload)
                            val cliEcdh = EcdhP256KeyPair()
                            val cliNonce = NyanCrypto.randomBytes(32)
                            val shared = cliEcdh.deriveSharedSecret(srv.serverEcdhPubKey)
                            val keys = NyanCrypto.deriveSessionKeys(shared, srv.serverNonce, cliNonce)
                            clientConn.sendMessage(
                                MsgType.ClientHello,
                                ProtocolCodec.serializeClientHello(
                                    ClientHelloMsg(
                                        clientName = "WrongPassClient",
                                        deviceId = "123123123",
                                        clientEcdhPubKey = cliEcdh.publicKeyRaw64,
                                        clientNonce = cliNonce,
                                        tempPasswordProof = ByteArray(32) { 0x01 },
                                    ),
                                ),
                            )
                            clientConn.enableEncryption(keys.c2sKey, keys.c2sSalt, keys.s2cKey, keys.s2cSalt)
                        }

                        MsgType.AuthResult -> {
                            gotAuthResult.complete(ProtocolCodec.deserializeAuthResult(payload))
                        }

                        else -> Unit
                    }
                },
                onDisconnected = {},
                onError = {},
            )

            val challenge = NyanCrypto.buildIdentityChallengeHash(serverEcdh.publicKeyRaw64, serverNonce, hostDeviceId)
            serverConn.sendMessage(
                MsgType.ServerHello,
                ProtocolCodec.serializeServerHello(
                    ServerHelloMsg(
                        hostName = "HostPC",
                        deviceId = hostDeviceId,
                        serverEcdhPubKey = serverEcdh.publicKeyRaw64,
                        serverNonce = serverNonce,
                        identityPubKey = serverIdentity.publicKeyRaw64,
                        identitySignature = serverIdentity.signHash(challenge),
                    ),
                ),
            )

            val auth = withTimeout(5000L) { gotAuthResult.await() }
            assertFalse(auth.accepted)
            assertEquals("访问密码错误", auth.errorMessage)
        } finally {
            clientConn.close()
            serverConn.close()
            ioScope.cancel()
        }
    }

    @Test
    fun testReliableUdpHotUpgradePreservesPostHandshakeFrames() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Initial Relay TCP pair
        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptDeferred = async(Dispatchers.IO) { serverSocket.accept() }
        val clientRelayRaw = Socket("127.0.0.1", serverSocket.localPort)
        val serverRelayRaw = acceptDeferred.await()
        serverSocket.close()

        val clientConn = SecureConnection(TcpByteTransport(clientRelayRaw, TransportKind.RelayTcp))
        val serverRelayConn = SecureConnection(TcpByteTransport(serverRelayRaw, TransportKind.RelayTcp))

        // Loopback P2P ReliableUdpChannel pair
        val hostUdpSock = java.net.DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val clientUdpSock = java.net.DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val hostUdp = ReliableUdpChannel(hostUdpSock)
        val clientUdp = ReliableUdpChannel(clientUdpSock)

        try {
            val token = "hot-upgrade-race-token"
            val authKey = ByteArray(32) { (it + 7).toByte() }
            val epoch = 1

            val hostPunch = async(Dispatchers.IO) {
                hostUdp.punch(ioScope, token, listOf(UdpEndpoint(InetAddress.getByName("127.0.0.1"), clientUdpSock.localPort)), 3000)
            }
            val clientPunch = async(Dispatchers.IO) {
                clientUdp.punch(ioScope, token, listOf(UdpEndpoint(InetAddress.getByName("127.0.0.1"), hostUdpSock.localPort)), 3000)
            }
            assertTrue(hostPunch.await())
            assertTrue(clientPunch.await())

            val receivedPostUpgrade = mutableListOf<String>()
            val gotTwoFrames = CompletableDeferred<List<String>>()
            clientConn.start(
                scope = ioScope,
                onMessage = { type, payload ->
                    if (type == MsgType.ClipboardText) {
                        synchronized(receivedPostUpgrade) {
                            receivedPostUpgrade += String(payload, Charsets.UTF_8)
                            if (receivedPostUpgrade.size == 2) {
                                gotTwoFrames.complete(receivedPostUpgrade.toList())
                            }
                        }
                    }
                },
                onDisconnected = {},
                onError = { err -> gotTwoFrames.completeExceptionally(AssertionError(err)) },
            )

            // Host reads client's 41B NYUP, immediately writes 41B host NYUP + TWO encrypted frames back-to-back!
            val hostUpgradeJob = async(Dispatchers.IO) {
                val clientNyupReady = CompletableDeferred<ByteArray>()
                val hostAcc = java.io.ByteArrayOutputStream()
                hostUdp.startReading(
                    scope = ioScope,
                    onData = { chunk ->
                        synchronized(hostAcc) {
                            hostAcc.write(chunk)
                            if (hostAcc.size() >= NyanCrypto.PATH_UPGRADE_HANDSHAKE_LEN && !clientNyupReady.isCompleted) {
                                clientNyupReady.complete(hostAcc.toByteArray())
                            }
                        }
                    },
                    onClosed = {},
                    onError = {},
                )
                val cliPkt = withTimeout(3000L) { clientNyupReady.await() }
                assertTrue(NyanCrypto.verifyPathUpgradePacket(cliPkt, authKey, epoch, expectPeerIsHost = false, sessionToken = token))

                val hostNyup = NyanCrypto.buildPathUpgradePacket(authKey, epoch, isHost = true, sessionToken = token)
                val newKeys = NyanCrypto.derivePathUpgradeKeys(authKey, epoch, token)
                val hostSendCipher = Aes256GcmCipher(newKeys.s2cKey, newKeys.s2cSalt)

                fun buildEncFrame(seq: Long, text: String): ByteArray {
                    val body = hostSendCipher.encrypt(
                        seq,
                        SecureConnection.buildAad(MsgType.ClipboardText.code, seq),
                        text.toByteArray(Charsets.UTF_8),
                    )
                    val out = ByteArray(ProtocolConstants.FRAME_HEADER_SIZE + body.size)
                    out[0] = 0x4E; out[1] = 0x59; out[2] = 0x41; out[3] = 0x4E
                    out[4] = ((MsgType.ClipboardText.code ushr 8) and 0xFF).toByte()
                    out[5] = (MsgType.ClipboardText.code and 0xFF).toByte()
                    out[6] = ((body.size ushr 24) and 0xFF).toByte()
                    out[7] = ((body.size ushr 16) and 0xFF).toByte()
                    out[8] = ((body.size ushr 8) and 0xFF).toByte()
                    out[9] = (body.size and 0xFF).toByte()
                    System.arraycopy(body, 0, out, ProtocolConstants.FRAME_HEADER_SIZE, body.size)
                    return out
                }

                // Frame 0 coalesced with hostNyup, AND Frame 1 sent in a separate PKT_DATA packet
                // BEFORE client calls hotSwapTransport!
                assertTrue(hostUdp.write(hostNyup + buildEncFrame(0L, "frame-zero-coalesced")))
                kotlinx.coroutines.delay(25)
                assertTrue(hostUdp.write(buildEncFrame(1L, "frame-one-post-nyup")))
            }

            val upgradeRes = clientUdp.performClientPathUpgradeHandshake(ioScope, authKey, epoch, token, 3000L)
            assertNotNull("Client NYUP handshake failed", upgradeRes)
            val (newKeys, leftover) = upgradeRes!!
            // Wait until host definitely sent frame 1 BEFORE calling hotSwapTransport (reproduces the race!)
            hostUpgradeJob.await()
            kotlinx.coroutines.delay(50)

            assertTrue(
                clientConn.hotSwapTransport(
                    newTransport = clientUdp,
                    sendKey32 = newKeys.c2sKey,
                    sendSalt4 = newKeys.c2sSalt,
                    recvKey32 = newKeys.s2cKey,
                    recvSalt4 = newKeys.s2cSalt,
                    initialBytes = leftover,
                    overrideLabel = "P2P UDP · 热升级",
                ),
            )

            val msgs = withTimeout(5000L) { gotTwoFrames.await() }
            assertEquals(listOf("frame-zero-coalesced", "frame-one-post-nyup"), msgs)
        } finally {
            clientConn.close()
            serverRelayConn.close()
            hostUdp.close()
            clientUdp.close()
            ioScope.cancel()
        }
    }

    @Test
    fun testNegotiateVideoCodecForFpsMatchesRustRules() {
        val allCaps = CodecCapBits.TILE_DELTA or CodecCapBits.H264 or CodecCapBits.HEVC or CodecCapBits.AV1
        assertEquals(
            VideoCodecType.Av1,
            ProtocolCodec.negotiateVideoCodecForFps(allCaps, allCaps, VideoCodecType.H264, autoSelect = true, targetFps = 60),
        )
        assertEquals(
            VideoCodecType.Hevc,
            ProtocolCodec.negotiateVideoCodecForFps(allCaps, allCaps, VideoCodecType.Av1, autoSelect = true, targetFps = 90),
        )
        assertEquals(
            VideoCodecType.Hevc,
            ProtocolCodec.negotiateVideoCodecForFps(allCaps, allCaps, VideoCodecType.Av1, autoSelect = true, targetFps = 120),
        )
        val noHevc = CodecCapBits.TILE_DELTA or CodecCapBits.H264 or CodecCapBits.AV1
        assertEquals(
            VideoCodecType.H264,
            ProtocolCodec.negotiateVideoCodecForFps(noHevc, noHevc, VideoCodecType.Av1, autoSelect = true, targetFps = 120),
        )
        // Manual override still respected when supported by both sides
        assertEquals(
            VideoCodecType.Av1,
            ProtocolCodec.negotiateVideoCodecForFps(allCaps, allCaps, VideoCodecType.Av1, autoSelect = false, targetFps = 120),
        )
    }
}
