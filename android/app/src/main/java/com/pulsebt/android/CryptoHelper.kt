package com.pulsebt.android

import android.util.Base64
import java.math.BigInteger
import java.security.*
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CryptoHelper(private val store: SecureStore) {
    companion object {
        private const val NONCE_SIZE = 12
        private const val TAG_BITS = 128
    }

    @Volatile
    private var keyPair: KeyPair
    private val peerKeys = ConcurrentHashMap<String, SecretKeySpec>()
    private val peerFingerprints = ConcurrentHashMap<String, String>()
    private val fpEmojis = listOf("🦊","⚡️","🌊","🚀","🔐","🌙","🔥","🎧","👾","💎","🛰️","🛡️","🍀","🎯","🧩","⭐️")

    init {
        keyPair = saved("") ?: KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }.also {
            keep(it, "")
        }
    }

    /** The key must survive restarts: people encrypt messages with its public half. */
    private fun saved(slot: String): KeyPair? = try {
        val pub = store.get("ec_public$slot")
        val priv = store.get("ec_private$slot")
        if (pub == null || priv == null) null else KeyFactory.getInstance("EC").let {
            KeyPair(it.generatePublic(X509EncodedKeySpec(pub)), it.generatePrivate(PKCS8EncodedKeySpec(priv)))
        }
    } catch (_: Exception) {
        null
    }

    private fun keep(pair: KeyPair, slot: String) {
        store.put("ec_public$slot", pair.public.encoded)
        store.put("ec_private$slot", pair.private.encoded)
    }

    // Several accounts can take turns on one phone, each with its own key

    private fun replace(pair: KeyPair) {
        keyPair = pair
        peerKeys.clear()
        peerFingerprints.clear()
        keep(pair, "")
    }

    fun use(account: String) {
        val own = saved(":" + account.lowercase()) ?: return
        if (!own.private.encoded.contentEquals(keyPair.private.encoded)) replace(own)
    }

    fun remember(account: String) {
        if (account.isNotEmpty()) keep(keyPair, ":" + account.lowercase())
    }

    // A new device gets the account key from an old one. The server passes the box on but cannot open it

    private fun publicFrom(base64: String): PublicKey? = try {
        val raw = Base64.decode(base64, Base64.DEFAULT)
        if (raw.size != 65 || raw[0] != 0x04.toByte()) null else KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(ECPoint(BigInteger(1, raw.copyOfRange(1, 33)), BigInteger(1, raw.copyOfRange(33, 65))), (keyPair.public as ECPublicKey).params)
        )
    } catch (_: Exception) {
        null
    }

    private fun linkKey(publicKey: String): SecretKeySpec? = try {
        publicFrom(publicKey)?.let { other ->
            val secret = KeyAgreement.getInstance("ECDH").run { init(keyPair.private); doPhase(other, true); generateSecret() }
            SecretKeySpec(MessageDigest.getInstance("SHA-256").digest("pulse-link".toByteArray() + secret), "AES")
        }
    } catch (_: Exception) {
        null
    }

    /** Both screens show the same signs only when nobody swapped a key on the way */
    fun linkCode(publicKey: String): String? = linkKey(publicKey)?.let { key ->
        MessageDigest.getInstance("SHA-256").digest(key.encoded).take(8).joinToString(" ") { fpEmojis[(it.toInt() and 0xFF) % fpEmojis.size] }
    }

    fun sealKey(publicKey: String): String? = linkKey(publicKey)?.let { key ->
        val nonce = ByteArray(NONCE_SIZE).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce)) }
        Base64.encodeToString(nonce + cipher.doFinal(to32Bytes((keyPair.private as ECPrivateKey).s)), Base64.NO_WRAP)
    }

    fun adopt(box: String, publicKey: String): Boolean = try {
        val data = Base64.decode(box, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, linkKey(publicKey)!!, GCMParameterSpec(TAG_BITS, data, 0, NONCE_SIZE)) }
        val secret = BigInteger(1, cipher.doFinal(data, NONCE_SIZE, data.size - NONCE_SIZE))
        val public = publicFrom(publicKey)!!
        val private = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(secret, (keyPair.public as ECPublicKey).params))
        // The two halves must belong together
        val test = "pulse".toByteArray()
        val mark = Signature.getInstance("SHA256withECDSA").run { initSign(private); update(test); sign() }
        val fits = Signature.getInstance("SHA256withECDSA").run { initVerify(public); update(test); verify(mark) }
        if (fits) replace(KeyPair(public, private))
        fits
    } catch (_: Exception) {
        false
    }

    fun hasKey(peerId: String): Boolean = peerKeys.containsKey(peerId)

    /** Online chats use only the key agreed with the peer. There is no fallback key. */
    fun encryptOnline(plain: ByteArray, peerId: String): ByteArray? {
        val key = peerKeys[peerId] ?: return null
        val nonce = ByteArray(NONCE_SIZE).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        return nonce + cipher.doFinal(plain)
    }

    fun decryptOnline(combined: ByteArray, peerId: String): ByteArray? {
        val key = peerKeys[peerId] ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, combined, 0, NONCE_SIZE))
            cipher.doFinal(combined, NONCE_SIZE, combined.size - NONCE_SIZE)
        } catch (_: Exception) {
            null
        }
    }

    /** 65-byte uncompressed X9.63 P-256 public key (0x04 || X || Y) — 100% compatible with iOS CryptoKit */
    val publicKeyBase64: String
        get() {
            val pub = keyPair.public as ECPublicKey
            val x = to32Bytes(pub.w.affineX)
            val y = to32Bytes(pub.w.affineY)
            val raw = ByteArray(65)
            raw[0] = 0x04
            System.arraycopy(x, 0, raw, 1, 32)
            System.arraycopy(y, 0, raw, 33, 32)
            return Base64.encodeToString(raw, Base64.NO_WRAP)
        }

    private fun to32Bytes(bi: BigInteger): ByteArray {
        val bytes = bi.toByteArray()
        return when {
            bytes.size == 32 -> bytes
            bytes.size > 32 -> bytes.copyOfRange(bytes.size - 32, bytes.size)
            else -> ByteArray(32 - bytes.size) + bytes
        }
    }

    fun deriveSharedKey(peerId: String, remotePublicKeyBase64: String): Boolean {
        return try {
            val raw = Base64.decode(remotePublicKeyBase64, Base64.DEFAULT)
            if (raw.size != 65 || raw[0] != 0x04.toByte()) return false
            val x = BigInteger(1, raw.copyOfRange(1, 33))
            val y = BigInteger(1, raw.copyOfRange(33, 65))
            val params = (keyPair.public as ECPublicKey).params
            val pubSpec = ECPublicKeySpec(ECPoint(x, y), params)
            val remotePub = KeyFactory.getInstance("EC").generatePublic(pubSpec)

            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(keyPair.private)
            ka.doPhase(remotePub, true)
            val secret = ka.generateSecret()
            val hash = MessageDigest.getInstance("SHA-256").digest(secret)
            peerKeys[peerId] = SecretKeySpec(hash, "AES")
            peerFingerprints[peerId] = (0 until 8).joinToString("") { i -> fpEmojis[(hash[i].toInt() and 0xFF) % fpEmojis.size] }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun fingerprint(peerId: String): String? = peerFingerprints[peerId]

    private fun resolveKey(peerId: String?, passphrase: String): SecretKeySpec {
        if (peerId != null && peerKeys.containsKey(peerId)) {
            return peerKeys[peerId]!!
        }
        val seed = if (passphrase.isEmpty()) "PulseBT-Default-E2E-Key-2026" else "PulseBT:$passphrase"
        val hash = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(hash, "AES")
    }

    fun encrypt(plaintext: ByteArray, peerId: String? = null, passphrase: String): ByteArray? {
        return try {
            val nonce = ByteArray(NONCE_SIZE)
            SecureRandom().nextBytes(nonce)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, resolveKey(peerId, passphrase), GCMParameterSpec(TAG_BITS, nonce))
            nonce + cipher.doFinal(plaintext)
        } catch (_: Exception) {
            null
        }
    }

    fun decrypt(combined: ByteArray, peerId: String? = null, passphrase: String): ByteArray? {
        if (combined.size <= NONCE_SIZE + 16) return null
        val nonce = combined.copyOfRange(0, NONCE_SIZE)
        val body = combined.copyOfRange(NONCE_SIZE, combined.size)
        // Try ECDH key first
        if (peerId != null && peerKeys.containsKey(peerId)) {
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, peerKeys[peerId]!!, GCMParameterSpec(TAG_BITS, nonce))
                return cipher.doFinal(body)
            } catch (_: Exception) {}
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, resolveKey(null, passphrase), GCMParameterSpec(TAG_BITS, nonce))
            cipher.doFinal(body)
        } catch (_: Exception) {
            null
        }
    }
}

/** BLE Chunking: [0x50, msgId, chunkIdx, totalChunks, ...payload] — matches iOS BLEChunker */
class BLEChunker {
    companion object {
        private const val MAGIC: Byte = 0x50
        private const val MAX_PAYLOAD = 160
    }

    private var nextMsgId = 1
    private val buffers = mutableMapOf<String, MutableMap<Int, ByteArray>>()

    fun split(data: ByteArray): List<ByteArray> {
        val total = maxOf(1, (data.size + MAX_PAYLOAD - 1) / MAX_PAYLOAD)
        if (total > 255) return emptyList()
        val msgId = (nextMsgId++ and 0xFF).toByte()
        val out = mutableListOf<ByteArray>()
        for (i in 0 until total) {
            val start = i * MAX_PAYLOAD
            val end = minOf(start + MAX_PAYLOAD, data.size)
            val slice = data.copyOfRange(start, end)
            val frame = ByteArray(4 + slice.size)
            frame[0] = MAGIC
            frame[1] = msgId
            frame[2] = i.toByte()
            frame[3] = total.toByte()
            System.arraycopy(slice, 0, frame, 4, slice.size)
            out.add(frame)
        }
        return out
    }

    fun receive(frame: ByteArray, senderKey: String): ByteArray? {
        if (frame.size <= 4 || frame[0] != MAGIC) return frame
        val msgId = frame[1].toInt() and 0xFF
        val idx = frame[2].toInt() and 0xFF
        val total = frame[3].toInt() and 0xFF
        val payload = frame.copyOfRange(4, frame.size)
        val key = "${senderKey}_$msgId"

        val map = buffers.getOrPut(key) { mutableMapOf() }
        map[idx] = payload
        if (map.size == total) {
            buffers.remove(key)
            val totalLen = (0 until total).sumOf { map[it]?.size ?: 0 }
            val result = ByteArray(totalLen)
            var pos = 0
            for (i in 0 until total) {
                val part = map[i] ?: continue
                System.arraycopy(part, 0, result, pos, part.size)
                pos += part.size
            }
            return result
        }
        return null
    }
}
