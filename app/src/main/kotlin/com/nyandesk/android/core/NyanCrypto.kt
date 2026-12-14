package com.nyandesk.android.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives wire-compatible with Windows CNG (`Nyan-Desk/src/core/Crypto.cpp`).
 *
 * Key compatibility details:
 * - ECDH P-256 public keys are exchanged as raw 64 bytes (`32B X || 32B Y`, big-endian, no 0x04 prefix).
 * - Windows CNG `BCryptDeriveKey(..., BCRYPT_KDF_HASH, BCRYPT_SHA256_ALGORITHM)` outputs `SHA-256(Z)`.
 * - ECDSA P-256 host identity signatures use 64-byte IEEE P1363 raw `(R || S)` over the 32-byte SHA-256 challenge.
 * - Password derivation uses RFC 2898 PBKDF2-HMAC-SHA256 (10,000 iterations).
 * - AES-256-GCM uses 12-byte nonce (`salt4 || seq64_BE`) and 16-byte tag appended to ciphertext.
 */
object NyanCrypto {
    const val PASSWORD_KDF_ITERATIONS: Int = 10_000

    private val rng = SecureRandom()
    private val SESSION_KEYS_INFO = "NyanDesk-v1-SessionKeys".toByteArray(StandardCharsets.US_ASCII)
    private val PATH_UPGRADE_KEYS_INFO = "NyanDesk-v2-PathUpgradeKeys".toByteArray(StandardCharsets.US_ASCII)
    private val PATH_UPGRADE_MAC_PREFIX = "NyanDesk-v2-PathUpgradeMac:".toByteArray(StandardCharsets.US_ASCII)
    val PATH_UPGRADE_MAGIC: ByteArray = "NYUP".toByteArray(StandardCharsets.US_ASCII)
    const val PATH_UPGRADE_HANDSHAKE_LEN: Int = 41
    private val TEMP_PW_PREFIX = "NyanDesk-TempPw-v2:".toByteArray(StandardCharsets.US_ASCII)
    private val SAME_ACCOUNT_PREFIX = "NyanDesk-SameAccount-v2:".toByteArray(StandardCharsets.US_ASCII)
    private val IDENTITY_CHALLENGE_PREFIX = "NyanDesk-Identity-v2:".toByteArray(StandardCharsets.US_ASCII)

    private val p256Params: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    fun randomBytes(length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        return ByteArray(length).also { rng.nextBytes(it) }
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val actualKey = if (key.isEmpty()) ByteArray(1) else key
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(actualKey, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        require(outLen > 0) { "outLen must be positive" }
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(actualSalt, ikm)

        val okm = ByteArray(outLen)
        var offset = 0
        var prev = ByteArray(0)
        var counter = 1
        while (offset < outLen) {
            val input = ByteArray(prev.size + info.size + 1)
            System.arraycopy(prev, 0, input, 0, prev.size)
            System.arraycopy(info, 0, input, prev.size, info.size)
            input[prev.size + info.size] = counter.toByte()
            prev = hmacSha256(prk, input)
            val copy = minOf(prev.size, outLen - offset)
            System.arraycopy(prev, 0, okm, offset, copy)
            offset += copy
            counter++
        }
        return okm
    }

    /**
     * Pure RFC 2898 PBKDF2-HMAC-SHA256 over raw byte arrays (bit-identical to Windows CNG `BCryptDeriveKeyPBKDF2`,
     * avoiding platform charset ambiguities in `PBEKeySpec(char[])`).
     */
    fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int = PASSWORD_KDF_ITERATIONS,
        outLen: Int = 32,
    ): ByteArray {
        require(iterations > 0 && outLen > 0) { "Invalid PBKDF2 parameters" }
        val mac = Mac.getInstance("HmacSHA256")
        val actualKey = if (password.isEmpty()) ByteArray(1) else password
        mac.init(SecretKeySpec(actualKey, "HmacSHA256"))

        val hLen = 32
        val blocks = (outLen + hLen - 1) / hLen
        val dk = ByteArray(blocks * hLen)
        val saltBlock = ByteArray(salt.size + 4)
        System.arraycopy(salt, 0, saltBlock, 0, salt.size)

        for (b in 1..blocks) {
            saltBlock[salt.size] = ((b ushr 24) and 0xFF).toByte()
            saltBlock[salt.size + 1] = ((b ushr 16) and 0xFF).toByte()
            saltBlock[salt.size + 2] = ((b ushr 8) and 0xFF).toByte()
            saltBlock[salt.size + 3] = (b and 0xFF).toByte()

            var u = mac.doFinal(saltBlock)
            val t = u.copyOf()
            for (iter in 2..iterations) {
                u = mac.doFinal(u)
                for (j in 0 until hLen) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, dk, (b - 1) * hLen, hLen)
        }
        return if (dk.size == outLen) dk else dk.copyOf(outLen)
    }

    fun constantTimeEqual(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun hashPassword(password: String, salt: ByteArray): ByteArray =
        pbkdf2HmacSha256(password.toByteArray(StandardCharsets.UTF_8), salt, PASSWORD_KDF_ITERATIONS, 32)

    fun hashTempPassword(password: String, hostDeviceId: String): ByteArray {
        val devBytes = hostDeviceId.toByteArray(StandardCharsets.UTF_8)
        val salt = ByteArray(TEMP_PW_PREFIX.size + devBytes.size)
        System.arraycopy(TEMP_PW_PREFIX, 0, salt, 0, TEMP_PW_PREFIX.size)
        System.arraycopy(devBytes, 0, salt, TEMP_PW_PREFIX.size, devBytes.size)
        return pbkdf2HmacSha256(password.toByteArray(StandardCharsets.UTF_8), salt, PASSWORD_KDF_ITERATIONS, 32)
    }

    fun hashSameAccountToken(accountAuthToken: String): ByteArray {
        val tokBytes = accountAuthToken.toByteArray(StandardCharsets.UTF_8)
        val input = ByteArray(SAME_ACCOUNT_PREFIX.size + tokBytes.size)
        System.arraycopy(SAME_ACCOUNT_PREFIX, 0, input, 0, SAME_ACCOUNT_PREFIX.size)
        System.arraycopy(tokBytes, 0, input, SAME_ACCOUNT_PREFIX.size, tokBytes.size)
        return sha256(input)
    }

    fun formatSha256Fingerprint(rawBytes: ByteArray): String {
        if (rawBytes.isEmpty()) return ""
        return sha256(rawBytes).joinToString(":") { "%02X".format(it) }
    }

    fun normalizeFingerprint(fp: String): String {
        val sb = StringBuilder(fp.length)
        for (ch in fp.trim().uppercase()) {
            if (ch in '0'..'9' || ch in 'A'..'F' || ch == ':') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun buildIdentityChallengeHash(
        serverEcdhPubKey64: ByteArray,
        serverNonce32: ByteArray,
        hostDeviceId: String,
    ): ByteArray {
        val devBytes = hostDeviceId.toByteArray(StandardCharsets.UTF_8)
        val msg = ByteArray(IDENTITY_CHALLENGE_PREFIX.size + serverEcdhPubKey64.size + serverNonce32.size + devBytes.size)
        var pos = 0
        System.arraycopy(IDENTITY_CHALLENGE_PREFIX, 0, msg, pos, IDENTITY_CHALLENGE_PREFIX.size); pos += IDENTITY_CHALLENGE_PREFIX.size
        System.arraycopy(serverEcdhPubKey64, 0, msg, pos, serverEcdhPubKey64.size); pos += serverEcdhPubKey64.size
        System.arraycopy(serverNonce32, 0, msg, pos, serverNonce32.size); pos += serverNonce32.size
        System.arraycopy(devBytes, 0, msg, pos, devBytes.size)
        return sha256(msg)
    }

    /**
     * Converts a 64-byte IEEE P1363 raw ECDSA-P256 signature (`R || S`) to ASN.1 DER
     * so `NONEwithECDSA` works consistently on all Android API 26+ devices and JVM.
     */
    fun p1363ToDer(sig64: ByteArray): ByteArray {
        require(sig64.size == 64) { "IEEE P1363 P-256 signature must be 64 bytes" }
        val r = BigInteger(1, sig64.copyOfRange(0, 32)).toByteArray()
        val s = BigInteger(1, sig64.copyOfRange(32, 64)).toByteArray()
        val seqLen = 2 + r.size + 2 + s.size
        val out = ByteArrayOutputStream(2 + seqLen)
        out.write(0x30)
        if (seqLen < 128) {
            out.write(seqLen)
        } else {
            out.write(0x81)
            out.write(seqLen)
        }
        out.write(0x02)
        out.write(r.size)
        out.write(r)
        out.write(0x02)
        out.write(s.size)
        out.write(s)
        return out.toByteArray()
    }

    fun derToP1363(der: ByteArray): ByteArray {
        var pos = 0
        require(der.size >= 8 && der[pos++].toInt() == 0x30) { "Invalid DER sequence" }
        val seqLenByte = der[pos++].toInt() and 0xFF
        if ((seqLenByte and 0x80) != 0) {
            val count = seqLenByte and 0x7F
            pos += count
        }
        require(der[pos++].toInt() == 0x02) { "Expected DER INTEGER for R" }
        val rLen = der[pos++].toInt() and 0xFF
        val r = BigInteger(1, der.copyOfRange(pos, pos + rLen))
        pos += rLen
        require(der[pos++].toInt() == 0x02) { "Expected DER INTEGER for S" }
        val sLen = der[pos++].toInt() and 0xFF
        val s = BigInteger(1, der.copyOfRange(pos, pos + sLen))

        val out = ByteArray(64)
        System.arraycopy(toFixedUnsigned32(r), 0, out, 0, 32)
        System.arraycopy(toFixedUnsigned32(s), 0, out, 32, 32)
        return out
    }

    fun verifyEcdsaP256Signature(
        peerPublicKey64: ByteArray,
        hash32: ByteArray,
        signature64: ByteArray,
    ): Boolean {
        if (peerPublicKey64.size != 64 || hash32.size != 32 || signature64.size != 64) {
            return false
        }
        return runCatching {
            val peerX = BigInteger(1, peerPublicKey64.copyOfRange(0, 32))
            val peerY = BigInteger(1, peerPublicKey64.copyOfRange(32, 64))
            val keyFactory = KeyFactory.getInstance("EC")
            val pubKey = keyFactory.generatePublic(ECPublicKeySpec(ECPoint(peerX, peerY), p256Params))
            val sig = Signature.getInstance("NONEwithECDSA")
            sig.initVerify(pubKey)
            sig.update(hash32)
            sig.verify(p1363ToDer(signature64))
        }.getOrDefault(false)
    }

    fun deriveSessionKeys(
        sharedSecret: ByteArray,
        serverNonce: ByteArray,
        clientNonce: ByteArray,
    ): SessionKeys {
        val salt = ByteArray(serverNonce.size + clientNonce.size)
        System.arraycopy(serverNonce, 0, salt, 0, serverNonce.size)
        System.arraycopy(clientNonce, 0, salt, serverNonce.size, clientNonce.size)

        val material = hkdfSha256(sharedSecret, salt, SESSION_KEYS_INFO, 104)
        return SessionKeys(
            c2sKey = material.copyOfRange(0, 32),
            c2sSalt = material.copyOfRange(32, 36),
            s2cKey = material.copyOfRange(36, 68),
            s2cSalt = material.copyOfRange(68, 72),
            authKey = material.copyOfRange(72, 104),
        )
    }

    fun computeAuthProof(
        authKey: ByteArray,
        passwordDigest: ByteArray,
        serverNonce: ByteArray,
        clientNonce: ByteArray,
    ): ByteArray {
        val data = ByteArray(passwordDigest.size + serverNonce.size + clientNonce.size)
        var pos = 0
        System.arraycopy(passwordDigest, 0, data, pos, passwordDigest.size); pos += passwordDigest.size
        System.arraycopy(serverNonce, 0, data, pos, serverNonce.size); pos += serverNonce.size
        System.arraycopy(clientNonce, 0, data, pos, clientNonce.size)
        return hmacSha256(authKey, data)
    }

    /**
     * Derives fresh epoch AES-256-GCM keys for Relay -> P2P hot-upgrade, wire-identical to
     * `nyan_crypto::derive_path_upgrade_keys`.
     */
    fun derivePathUpgradeKeys(
        authKey32: ByteArray,
        epoch: Int,
        sessionToken: String,
    ): SessionKeys {
        val tokBytes = sessionToken.toByteArray(StandardCharsets.UTF_8)
        val salt = ByteArray(4 + tokBytes.size)
        salt[0] = ((epoch ushr 24) and 0xFF).toByte()
        salt[1] = ((epoch ushr 16) and 0xFF).toByte()
        salt[2] = ((epoch ushr 8) and 0xFF).toByte()
        salt[3] = (epoch and 0xFF).toByte()
        System.arraycopy(tokBytes, 0, salt, 4, tokBytes.size)

        val material = hkdfSha256(authKey32, salt, PATH_UPGRADE_KEYS_INFO, 104)
        return SessionKeys(
            c2sKey = material.copyOfRange(0, 32),
            c2sSalt = material.copyOfRange(32, 36),
            s2cKey = material.copyOfRange(36, 68),
            s2cSalt = material.copyOfRange(68, 72),
            authKey = material.copyOfRange(72, 104),
        )
    }

    /**
     * Computes 32-byte mutual authentication proof for `"NYUP"` path upgrade (`roleTag`: `0=Host`, `1=Client`),
     * wire-identical to `nyan_crypto::compute_path_upgrade_proof`.
     */
    fun computePathUpgradeProof(
        authKey32: ByteArray,
        epoch: Int,
        roleTag: Int,
        sessionToken: String,
    ): ByteArray {
        val tokBytes = sessionToken.toByteArray(StandardCharsets.UTF_8)
        val data = ByteArray(PATH_UPGRADE_MAC_PREFIX.size + 5 + tokBytes.size)
        var pos = 0
        System.arraycopy(PATH_UPGRADE_MAC_PREFIX, 0, data, pos, PATH_UPGRADE_MAC_PREFIX.size)
        pos += PATH_UPGRADE_MAC_PREFIX.size
        data[pos++] = ((epoch ushr 24) and 0xFF).toByte()
        data[pos++] = ((epoch ushr 16) and 0xFF).toByte()
        data[pos++] = ((epoch ushr 8) and 0xFF).toByte()
        data[pos++] = (epoch and 0xFF).toByte()
        data[pos++] = (roleTag and 0xFF).toByte()
        System.arraycopy(tokBytes, 0, data, pos, tokBytes.size)
        return hmacSha256(authKey32, data)
    }

    fun buildPathUpgradePacket(
        authKey32: ByteArray,
        epoch: Int,
        isHost: Boolean,
        sessionToken: String,
    ): ByteArray {
        val roleTag = if (isHost) 0 else 1
        val proof = computePathUpgradeProof(authKey32, epoch, roleTag, sessionToken)
        val out = ByteArray(PATH_UPGRADE_HANDSHAKE_LEN)
        System.arraycopy(PATH_UPGRADE_MAGIC, 0, out, 0, 4)
        out[4] = ((epoch ushr 24) and 0xFF).toByte()
        out[5] = ((epoch ushr 16) and 0xFF).toByte()
        out[6] = ((epoch ushr 8) and 0xFF).toByte()
        out[7] = (epoch and 0xFF).toByte()
        out[8] = roleTag.toByte()
        System.arraycopy(proof, 0, out, 9, 32)
        return out
    }

    fun verifyPathUpgradePacket(
        pkt: ByteArray,
        authKey32: ByteArray,
        expectedEpoch: Int,
        expectPeerIsHost: Boolean,
        sessionToken: String,
    ): Boolean {
        if (pkt.size < PATH_UPGRADE_HANDSHAKE_LEN) return false
        for (i in 0 until 4) {
            if (pkt[i] != PATH_UPGRADE_MAGIC[i]) return false
        }
        val epoch = ((pkt[4].toInt() and 0xFF) shl 24) or
            ((pkt[5].toInt() and 0xFF) shl 16) or
            ((pkt[6].toInt() and 0xFF) shl 8) or
            (pkt[7].toInt() and 0xFF)
        if (epoch != expectedEpoch) return false
        val expectedRole = if (expectPeerIsHost) 0 else 1
        if ((pkt[8].toInt() and 0xFF) != expectedRole) return false
        val expectedProof = computePathUpgradeProof(authKey32, epoch, expectedRole, sessionToken)
        return constantTimeEqual(pkt.copyOfRange(9, 41), expectedProof)
    }

    internal fun toFixedUnsigned32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        if (raw.size == 32) {
            System.arraycopy(raw, 0, out, 0, 32)
        } else if (raw.size > 32) {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        }
        return out
    }
}

data class SessionKeys(
    val c2sKey: ByteArray,
    val c2sSalt: ByteArray,
    val s2cKey: ByteArray,
    val s2cSalt: ByteArray,
    val authKey: ByteArray,
)

/** ECDSA-P256 identity keypair (used for testing & host-side simulation). */
class EcdsaP256IdentityKeyPair {
    private val keyPair: KeyPair
    val publicKeyRaw64: ByteArray
    val fingerprint: String

    init {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        keyPair = gen.generateKeyPair()

        val pub = keyPair.public as ECPublicKey
        val x = NyanCrypto.toFixedUnsigned32(pub.w.affineX)
        val y = NyanCrypto.toFixedUnsigned32(pub.w.affineY)
        publicKeyRaw64 = ByteArray(64)
        System.arraycopy(x, 0, publicKeyRaw64, 0, 32)
        System.arraycopy(y, 0, publicKeyRaw64, 32, 32)
        fingerprint = NyanCrypto.formatSha256Fingerprint(publicKeyRaw64)
    }

    fun signHash(hash32: ByteArray): ByteArray {
        require(hash32.size == 32) { "Challenge hash must be 32 bytes" }
        val sig = Signature.getInstance("NONEwithECDSA")
        sig.initSign(keyPair.private)
        sig.update(hash32)
        return NyanCrypto.derToP1363(sig.sign())
    }
}

class EcdhP256KeyPair {
    private val keyPair: KeyPair
    val publicKeyRaw64: ByteArray

    init {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        keyPair = gen.generateKeyPair()

        val pub = keyPair.public as ECPublicKey
        val x = NyanCrypto.toFixedUnsigned32(pub.w.affineX)
        val y = NyanCrypto.toFixedUnsigned32(pub.w.affineY)
        publicKeyRaw64 = ByteArray(64)
        System.arraycopy(x, 0, publicKeyRaw64, 0, 32)
        System.arraycopy(y, 0, publicKeyRaw64, 32, 32)
    }

    fun deriveSharedSecret(peerPublicKeyRaw64: ByteArray): ByteArray {
        require(peerPublicKeyRaw64.size == 64) { "Peer ECDH P-256 public key must be 64 bytes" }
        val peerX = BigInteger(1, peerPublicKeyRaw64.copyOfRange(0, 32))
        val peerY = BigInteger(1, peerPublicKeyRaw64.copyOfRange(32, 64))
        val ecParams = (keyPair.public as ECPublicKey).params

        val keyFactory = KeyFactory.getInstance("EC")
        val peerPubKey = keyFactory.generatePublic(ECPublicKeySpec(ECPoint(peerX, peerY), ecParams))

        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(keyPair.private)
        ka.doPhase(peerPubKey, true)
        val rawZ = ka.generateSecret()

        val z32 = if (rawZ.size == 32) {
            rawZ
        } else {
            NyanCrypto.toFixedUnsigned32(BigInteger(1, rawZ))
        }
        return NyanCrypto.sha256(z32)
    }
}

class Aes256GcmCipher(key32: ByteArray, nonceSalt4: ByteArray) {
    private val secretKey: SecretKeySpec
    private val salt4: ByteArray

    init {
        require(key32.size == 32) { "AES-256 key must be 32 bytes" }
        require(nonceSalt4.size == 4) { "GCM nonce salt must be 4 bytes" }
        secretKey = SecretKeySpec(key32.copyOf(), "AES")
        salt4 = nonceSalt4.copyOf()
    }

    private fun buildNonce(sequence: Long): ByteArray {
        val nonce = ByteArray(12)
        System.arraycopy(salt4, 0, nonce, 0, 4)
        for (i in 0 until 8) {
            nonce[4 + i] = ((sequence ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
        return nonce
    }

    @Synchronized
    fun encrypt(sequence: Long, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, buildNonce(sequence)))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(plaintext)
    }

    @Synchronized
    fun decrypt(sequence: Long, aad: ByteArray, cipherAndTag: ByteArray): ByteArray {
        require(cipherAndTag.size >= 16) { "Ciphertext shorter than 16-byte GCM tag" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, buildNonce(sequence)))
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(cipherAndTag)
    }
}
