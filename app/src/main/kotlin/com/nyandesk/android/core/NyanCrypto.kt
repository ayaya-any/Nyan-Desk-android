package com.nyandesk.android.core

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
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
 * Key compatibility detail:
 * - ECDH P-256 public keys are exchanged as raw 64 bytes (`32B X || 32B Y`, big-endian, no 0x04 prefix).
 * - Windows CNG `BCryptDeriveKey(..., BCRYPT_KDF_HASH, BCRYPT_SHA256_ALGORITHM)` outputs `SHA-256(Z)`
 *   where `Z` is the 32-byte big-endian raw ECDH shared secret X-coordinate.
 * - AES-256-GCM uses 12-byte nonce (`salt4 || seq64_BE`) and 16-byte tag appended to ciphertext.
 */
object NyanCrypto {
    private val rng = SecureRandom()
    private val SESSION_KEYS_INFO = "NyanDesk-v1-SessionKeys".toByteArray(StandardCharsets.US_ASCII)
    private val SERVICE_KEY_PREFIX = "NyanDesk-Service-Key-v1:".toByteArray(StandardCharsets.US_ASCII)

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

    fun constantTimeEqual(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun hashPassword(password: String, salt: ByteArray): ByteArray {
        val pw = password.toByteArray(StandardCharsets.UTF_8)
        val combined = ByteArray(salt.size + pw.size)
        System.arraycopy(salt, 0, combined, 0, salt.size)
        System.arraycopy(pw, 0, combined, salt.size, pw.size)
        return sha256(combined)
    }

    fun hashServiceAccessKey(accessKey: String): String {
        if (accessKey.isEmpty()) return ""
        val keyBytes = accessKey.toByteArray(StandardCharsets.UTF_8)
        val combined = ByteArray(SERVICE_KEY_PREFIX.size + keyBytes.size)
        System.arraycopy(SERVICE_KEY_PREFIX, 0, combined, 0, SERVICE_KEY_PREFIX.size)
        System.arraycopy(keyBytes, 0, combined, SERVICE_KEY_PREFIX.size, keyBytes.size)
        return sha256(combined).joinToString("") { "%02x".format(it) }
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

    internal fun toFixedUnsigned32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        if (raw.size == 32) {
            System.arraycopy(raw, 0, out, 0, 32)
        } else if (raw.size > 32) {
            // Strip leading 0x00 sign byte(s)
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

    /**
     * Derives the 32-byte shared secret matching Windows CNG `BCryptDeriveKey(BCRYPT_KDF_HASH, SHA256)`.
     */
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

        // Ensure exact 32-byte big-endian Z before SHA-256 hashing (matches Windows CNG)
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
