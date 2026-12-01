package com.laddu100.hinatatv

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@JsonIgnoreProperties(ignoreUnknown = true)
data class VidCloudPbCf(
    val epoch: Long = 0L,
    val time: Long = 0L,
    val expires: Long = 0L,
    val publicKey: String = "",
    val challenge: String = ""
)

data class AnmxHandshakeState(
    val aesKey: ByteArray,
    val requestBody: ByteArray
)

/**
 * Pure JVM implementation of the s.vidcloud.se ECDH P-256 + AES-256-GCM + xorshift32
 * binary PNG chunk handshake used by AniEmbed's native `anmx` player.
 */
object AnmxCrypto {
    private const val VIDCLOUD_BOOTSTRAP_URL = "https://s.vidcloud.se/i/1448b"
    private const val VIDCLOUD_EXCHANGE_URL = "https://s.vidcloud.se/i/1448x"
    private const val HKDF_INFO = "vhost/runtime/v2:POST:/i/1448x"
    private const val ORIGIN = "https://aniembed.se"
    private const val REFERER = "https://aniembed.se/"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val mapper = jacksonObjectMapper()
    private val secureRandom = SecureRandom()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun fetchMedia(episodeId: Long): AnmxMediaResponse? {
        val bootstrapPng = httpBytes(
            url = VIDCLOUD_BOOTSTRAP_URL,
            method = "GET",
            body = null
        )
        val pbCfBytes = extractPngChunk(bootstrapPng, "pbCf")
            ?: throw IllegalStateException("Missing pbCf chunk in VidCloud bootstrap PNG")
        val pbCf = mapper.readValue(pbCfBytes, VidCloudPbCf::class.java)

        val handshake = buildHandshakeRequest(
            episodeId = episodeId,
            pbCf = pbCf,
            nowSec = System.currentTimeMillis() / 1000L
        )
        val exchangePng = httpBytes(
            url = VIDCLOUD_EXCHANGE_URL,
            method = "POST",
            body = handshake.requestBody
        )
        val vpAgBytes = extractPngChunk(exchangePng, "vpAg")
            ?: throw IllegalStateException("Missing vpAg chunk in VidCloud exchange PNG")
        val jsonBytes = decryptVpAg(handshake.aesKey, vpAgBytes)
        return mapper.readValue(jsonBytes, AnmxMediaResponse::class.java)
    }

    fun extractPngChunk(png: ByteArray, chunkType: String): ByteArray? {
        if (png.size < 8) return null
        val target = chunkType.toByteArray(Charsets.US_ASCII)
        var offset = 8 // Skip 8-byte PNG signature
        while (offset + 12 <= png.size) {
            val length = ByteBuffer.wrap(png, offset, 4).int
            if (length < 0 || offset + 12 + length > png.size) break
            val matches = png[offset + 4] == target[0] &&
                png[offset + 5] == target[1] &&
                png[offset + 6] == target[2] &&
                png[offset + 7] == target[3]
            if (matches) {
                return png.copyOfRange(offset + 8, offset + 8 + length)
            }
            offset += 12 + length
        }
        return null
    }

    fun buildHandshakeRequest(
        episodeId: Long,
        pbCf: VidCloudPbCf,
        nowSec: Long
    ): AnmxHandshakeState {
        val serverPubRaw = Base64.getDecoder().decode(pbCf.publicKey)
        require(serverPubRaw.size == 65 && serverPubRaw[0] == 0x04.toByte()) {
            "Invalid server P-256 public key length=${serverPubRaw.size}"
        }
        val challenge = Base64.getDecoder().decode(pbCf.challenge)
        val timeOffset = pbCf.time - nowSec

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val clientKp = kpg.generateKeyPair()
        val clientPub = clientKp.public as ECPublicKey
        val ecParams = clientPub.params

        val clientPubRaw = ByteArray(65)
        clientPubRaw[0] = 0x04
        System.arraycopy(toFixed32(clientPub.w.affineX), 0, clientPubRaw, 1, 32)
        System.arraycopy(toFixed32(clientPub.w.affineY), 0, clientPubRaw, 33, 32)

        val sx = BigInteger(1, serverPubRaw.copyOfRange(1, 33))
        val sy = BigInteger(1, serverPubRaw.copyOfRange(33, 65))
        val serverPubKey = KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(ECPoint(sx, sy), ecParams))

        val keyAgreement = KeyAgreement.getInstance("ECDH")
        keyAgreement.init(clientKp.private)
        keyAgreement.doPhase(serverPubKey, true)
        val rawSecret = keyAgreement.generateSecret()
        val sharedSecret = if (rawSecret.size == 32) {
            rawSecret
        } else {
            toFixed32(BigInteger(1, rawSecret))
        }

        val prk = hmacSha256(challenge, sharedSecret)
        val infoBytes = HKDF_INFO.toByteArray(Charsets.UTF_8) + byteArrayOf(0x01)
        val aesKey = hmacSha256(prk, infoBytes)

        val aadOut = ByteArrayOutputStream(85)
        aadOut.write("VHR2".toByteArray(Charsets.US_ASCII))
        aadOut.write(byteArrayOf(2, 0, 0, 0))
        aadOut.write(u64be(pbCf.epoch))
        aadOut.write(u16be(clientPubRaw.size))
        aadOut.write(clientPubRaw)
        aadOut.write(u16be(0))
        val aad = aadOut.toByteArray()

        val rand16 = ByteArray(16).also { secureRandom.nextBytes(it) }
        val originBytes = ORIGIN.toByteArray(Charsets.UTF_8)
        val plainOut = ByteArrayOutputStream(51 + originBytes.size + challenge.size)
        plainOut.write(1)
        plainOut.write(u64be(episodeId))
        plainOut.write(u64be(nowSec + timeOffset))
        plainOut.write(rand16)
        plainOut.write(u16be(originBytes.size))
        plainOut.write(originBytes)
        plainOut.write(challenge)
        val plain = plainOut.toByteArray()

        val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(plain)

        val reqBody = ByteArrayOutputStream(aad.size + iv.size + encrypted.size)
        reqBody.write(aad)
        reqBody.write(iv)
        reqBody.write(encrypted)

        return AnmxHandshakeState(aesKey = aesKey, requestBody = reqBody.toByteArray())
    }

    fun decryptVpAg(aesKey: ByteArray, vpAg: ByteArray): ByteArray {
        require(vpAg.size > 17) { "vpAg chunk too short: ${vpAg.size}" }
        val respAad = vpAg.copyOfRange(0, 5)
        val respIv = vpAg.copyOfRange(5, 17)
        val respCipher = vpAg.copyOfRange(17, vpAg.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, respIv))
        cipher.updateAAD(respAad)
        val decrypted = cipher.doFinal(respCipher)
        require(decrypted.size >= 4) { "Decrypted vpAg payload too short" }

        var seed = ((decrypted[0].toInt() and 0xFF) shl 24) or
            ((decrypted[1].toInt() and 0xFF) shl 16) or
            ((decrypted[2].toInt() and 0xFF) shl 8) or
            (decrypted[3].toInt() and 0xFF)
        if (seed == 0) {
            seed = 0x9E3779B9.toInt()
        }

        val out = ByteArray(decrypted.size - 4)
        for (i in out.indices) {
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5)
            out[i] = (decrypted[4 + i].toInt() xor ((seed ushr 24) and 0xFF)).toByte()
        }
        return out
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32).also { dst ->
                System.arraycopy(raw, 0, dst, 32 - raw.size, raw.size)
            }
        }
    }

    private fun u64be(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    private fun u16be(value: Int): ByteArray =
        byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())

    private fun httpBytes(url: String, method: String, body: ByteArray?): ByteArray {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Origin", ORIGIN)
            .header("Referer", REFERER)
        if (method == "POST" && body != null) {
            builder.post(body.toRequestBody("application/octet-stream".toMediaType()))
        } else {
            builder.get()
        }
        httpClient.newCall(builder.build()).execute().use { resp ->
            val bytes = resp.body.bytes()
            if (!resp.isSuccessful) {
                throw IllegalStateException("VidCloud $method $url failed with HTTP ${resp.code}")
            }
            return bytes
        }
    }
}
