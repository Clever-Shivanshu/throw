package com.throwapp.crypto

import android.util.Base64
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-End Encryption (E2EE) suite used across Nearby, Air Gesture, and THROW Anywhere:
 *  - Ephemeral ECDH P-256 (secp256r1) key agreement per session
 *  - HKDF-SHA256 key derivation with symmetric transcript salt + context separation
 *  - AES-256-GCM AEAD encryption (12-byte nonce + 128-bit auth tag) for all control JSON & binary chunks
 */
object ThrowE2eeCrypto {
    private const val CURVE_NAME = "secp256r1"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val GCM_NONCE_BYTES = 12
    private const val STREAM_END_SENTINEL = -1
    private val secureRandom = SecureRandom()

    data class SessionCipherContext(
        val aesKey: SecretKey,
        val noncePrefix: ByteArray
    )

    fun generateEphemeralKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        return kpg.generateKeyPair()
    }

    fun encodePublicKey(publicKey: PublicKey): String {
        return Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)
    }

    fun decodePublicKey(encodedBase64: String): PublicKey {
        val raw = Base64.decode(encodedBase64, Base64.NO_WRAP)
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(raw))
    }

    /**
     * Derives a symmetric 256-bit AES-GCM key and 12-byte nonce prefix identically on both
     * sender and receiver using sorted public keys + context info string.
     */
    fun deriveSessionContext(
        localPrivateKey: PrivateKey,
        localPublicKey: PublicKey,
        remotePublicKey: PublicKey,
        contextTag: String
    ): SessionCipherContext {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(localPrivateKey)
        ka.doPhase(remotePublicKey, true)
        val sharedSecret = ka.generateSecret()

        // Order public keys lexicographically so both peers compute identical HKDF salt
        val a = localPublicKey.encoded
        val b = remotePublicKey.encoded
        val firstFirst = compareBytesUnsigned(a, b) <= 0
        val transcriptDigest = MessageDigest.getInstance("SHA-256").apply {
            update(if (firstFirst) a else b)
            update(if (firstFirst) b else a)
        }.digest()

        val okm = hkdfSha256(
            salt = transcriptDigest,
            ikm = sharedSecret,
            info = "THROW-E2EE-AES256GCM-V1|$contextTag".toByteArray(StandardCharsets.UTF_8),
            length = 44 // 32 bytes AES-256 key + 12 bytes nonce prefix
        )

        val keyBytes = okm.copyOfRange(0, 32)
        val noncePrefix = okm.copyOfRange(32, 44)
        return SessionCipherContext(
            aesKey = SecretKeySpec(keyBytes, "AES"),
            noncePrefix = noncePrefix
        )
    }

    fun encryptControlJson(ctx: SessionCipherContext, plainJson: JSONObject): String {
        val iv = ByteArray(GCM_NONCE_BYTES)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, ctx.aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD("THROW_CTRL_V1".toByteArray(StandardCharsets.UTF_8))
        val ct = cipher.doFinal(plainJson.toString().toByteArray(StandardCharsets.UTF_8))
        return JSONObject().apply {
            put("e2ee", 1)
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
        }.toString()
    }

    fun decryptControlJson(ctx: SessionCipherContext, envelopeJson: String): JSONObject {
        val env = JSONObject(envelopeJson)
        if (env.optInt("e2ee", 0) != 1) {
            throw SecurityException("Unencrypted control packet rejected.")
        }
        val iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP)
        val ct = Base64.decode(env.getString("ct"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, ctx.aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD("THROW_CTRL_V1".toByteArray(StandardCharsets.UTF_8))
        val plain = cipher.doFinal(ct)
        return JSONObject(String(plain, StandardCharsets.UTF_8))
    }

    fun encryptChunk(
        ctx: SessionCipherContext,
        fileIndex: Int,
        chunkSeq: Long,
        plain: ByteArray,
        offset: Int,
        length: Int
    ): ByteArray {
        val nonce = buildDeterministicNonce(ctx.noncePrefix, fileIndex, chunkSeq)
        val aad = buildChunkAad(fileIndex, chunkSeq)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, ctx.aesKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain, offset, length)
    }

    fun decryptChunk(
        ctx: SessionCipherContext,
        fileIndex: Int,
        chunkSeq: Long,
        cipherBytes: ByteArray
    ): ByteArray {
        val nonce = buildDeterministicNonce(ctx.noncePrefix, fileIndex, chunkSeq)
        val aad = buildChunkAad(fileIndex, chunkSeq)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, ctx.aesKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(cipherBytes)
    }

    /**
     * Writes encrypted framed stream: [4-byte frameLen][8-byte seq][AES-256-GCM ciphertext + 16B tag] ... [-1 EOF sentinel]
     * Computes SHA-256 of plaintext concurrently while streaming in constant memory.
     */
    fun writeEncryptedStream(
        ctx: SessionCipherContext,
        fileIndex: Int,
        plainInput: InputStream,
        encryptedOut: OutputStream,
        chunkSize: Int = 64 * 1024,
        onPlainBytesChunk: ((Long) -> Unit)? = null
    ): Pair<Long, String> {
        val dataOut = DataOutputStream(encryptedOut)
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(chunkSize)
        var seq = 0L
        var totalPlain = 0L

        while (true) {
            val read = plainInput.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
            val encrypted = encryptChunk(ctx, fileIndex, seq, buf, 0, read)
            dataOut.writeInt(encrypted.size)
            dataOut.writeLong(seq)
            dataOut.write(encrypted)
            seq++
            totalPlain += read
            onPlainBytesChunk?.invoke(totalPlain)
        }
        dataOut.writeInt(STREAM_END_SENTINEL)
        dataOut.flush()
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return totalPlain to sha
    }

    /**
     * Reads & authenticates encrypted framed stream directly to plaintext output,
     * computing plaintext SHA-256 simultaneously. Throws AEADBadTagException on tampering/corruption.
     */
    fun readAndDecryptStream(
        ctx: SessionCipherContext,
        fileIndex: Int,
        encryptedIn: InputStream,
        plainOut: OutputStream,
        onPlainBytesChunk: ((Long) -> Unit)? = null
    ): Pair<Long, String> {
        val dataIn = DataInputStream(encryptedIn)
        val digest = MessageDigest.getInstance("SHA-256")
        var expectedSeq = 0L
        var totalPlain = 0L

        while (true) {
            val frameLen = try {
                dataIn.readInt()
            } catch (_: EOFException) {
                throw SecurityException("Encrypted stream terminated without authenticated EOF sentinel.")
            }
            if (frameLen == STREAM_END_SENTINEL) {
                break
            }
            if (frameLen <= 0 || frameLen > 4 * 1024 * 1024) {
                throw SecurityException("Invalid encrypted frame size: $frameLen")
            }
            val seq = dataIn.readLong()
            if (seq != expectedSeq) {
                throw SecurityException("Chunk sequence mismatch ($seq != $expectedSeq)")
            }
            expectedSeq++

            val cipherBytes = ByteArray(frameLen)
            dataIn.readFully(cipherBytes)
            val plain = decryptChunk(ctx, fileIndex, seq, cipherBytes)
            plainOut.write(plain)
            digest.update(plain)
            totalPlain += plain.size
            onPlainBytesChunk?.invoke(totalPlain)
        }
        plainOut.flush()
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return totalPlain to sha
    }

    private fun buildDeterministicNonce(prefix: ByteArray, fileIndex: Int, chunkSeq: Long): ByteArray {
        val raw = ByteBuffer.allocate(12).putInt(fileIndex).putLong(chunkSeq).array()
        val out = ByteArray(12)
        for (i in 0 until 12) {
            out[i] = (prefix[i].toInt() xor raw[i].toInt()).toByte()
        }
        return out
    }

    private fun buildChunkAad(fileIndex: Int, chunkSeq: Long): ByteArray {
        return ByteBuffer.allocate(12).putInt(fileIndex).putLong(chunkSeq).array()
    }

    private fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        val result = ByteArray(length)
        var offset = 0
        var t = ByteArray(0)
        var counter = 1
        while (offset < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val take = minOf(t.size, length - offset)
            System.arraycopy(t, 0, result, offset, take)
            offset += take
            counter++
        }
        return result
    }

    private fun compareBytesUnsigned(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }
}
