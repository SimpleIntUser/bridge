package com.phoneagent.app.crypto

import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class EncryptedEnvelope(
    val dir: String,
    val seq: Long,
    val ivBase64: String,
    val ctBase64: String
)

/**
 * Pure JVM/Android standard E2EE cryptography compatible byte-for-byte with Python `cryptography`:
 * - Key agreement: ECDH over NIST P-256 (secp256r1), X.509 SPKI DER public keys
 * - Key derivation: RFC 5869 HKDF-SHA256 -> 32-byte AES-256 key
 * - Cipher: AES-256-GCM with 12-byte random IV, 128-bit tag, and AAD = "pa1:<dir>:<seq>"
 */
object E2eeCrypto {

    private const val CURVE_NAME = "secp256r1"
    private const val AES_KEY_LEN = 32
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    private val secureRandom = SecureRandom()

    fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        return kpg.generateKeyPair()
    }

    fun encodePublicKey(keyPair: KeyPair): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    fun deriveSessionKey(
        myKeyPair: KeyPair,
        peerPublicKeyBase64: String,
        saltBytes: ByteArray,
        pairingCode: String
    ): ByteArray {
        val peerPubBytes = Base64.getDecoder().decode(peerPublicKeyBase64.trim())
        val peerPubKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(peerPubBytes))

        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(myKeyPair.private)
        agreement.doPhase(peerPubKey, true)
        val sharedSecret = agreement.generateSecret()

        val normalizedCode = normalizePairingCode(pairingCode)
        val info = "PhoneAgent-E2EE-v1:$normalizedCode".toByteArray(StandardCharsets.UTF_8)
        return hkdfSha256(ikm = sharedSecret, salt = saltBytes, info = info, length = AES_KEY_LEN)
    }

    fun normalizePairingCode(code: String): String =
        code.uppercase().replace(Regex("[^A-Z0-9]"), "")

    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int = AES_KEY_LEN
    ): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(key = actualSalt, data = ikm)

        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val input = ByteArray(t.size + info.size + 1)
            System.arraycopy(t, 0, input, 0, t.size)
            System.arraycopy(info, 0, input, t.size, info.size)
            input[input.size - 1] = counter.toByte()
            t = hmacSha256(key = prk, data = input)
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copyLen)
            offset += copyLen
            counter++
        }
        return out
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun encrypt(
        sessionKey: ByteArray,
        plaintextUtf8: String,
        direction: String,
        seq: Long,
        fixedIv: ByteArray? = null
    ): EncryptedEnvelope {
        val iv = fixedIv ?: ByteArray(GCM_IV_LEN).also { secureRandom.nextBytes(it) }
        val aad = buildAad(direction, seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(sessionKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintextUtf8.toByteArray(StandardCharsets.UTF_8))
        return EncryptedEnvelope(
            dir = direction,
            seq = seq,
            ivBase64 = Base64.getEncoder().encodeToString(iv),
            ctBase64 = Base64.getEncoder().encodeToString(ct)
        )
    }

    fun decrypt(
        sessionKey: ByteArray,
        envelope: EncryptedEnvelope
    ): String {
        val iv = Base64.getDecoder().decode(envelope.ivBase64)
        val ct = Base64.getDecoder().decode(envelope.ctBase64)
        val aad = buildAad(envelope.dir, envelope.seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(sessionKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        cipher.updateAAD(aad)
        val pt = cipher.doFinal(ct)
        return String(pt, StandardCharsets.UTF_8)
    }

    fun computeFingerprint(sessionKey: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(sessionKey)
        digest.update("fingerprint".toByteArray(StandardCharsets.UTF_8))
        val hash = digest.digest()
        val hex = hash.take(8).joinToString("") { "%02X".format(it) }
        return hex.chunked(4).joinToString("-")
    }

    fun randomNonceBase64(bytes: Int = 16): String {
        val buf = ByteArray(bytes)
        secureRandom.nextBytes(buf)
        return Base64.getEncoder().encodeToString(buf)
    }

    private fun buildAad(direction: String, seq: Long): ByteArray =
        "pa1:$direction:$seq".toByteArray(StandardCharsets.UTF_8)
}
