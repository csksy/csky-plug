package com.animecube

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val TAG = "AnimeCube"

internal const val SITE = "https://animecube.live"
internal const val DM_PLAYER = "https://geo.dailymotion.com/player/x1h6z6.html"

internal const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

internal fun siteHeaders(referer: String): Map<String, String> = mapOf(
    "Accept" to "*/*",
    "User-Agent" to UA,
    "Referer" to referer,
    "Origin" to SITE
)

class AnimeCubeSources {

    private val random = SecureRandom()

    private fun nonce(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun decrypt(blob: String, nonce: String): JsonObject {
        val raw = Base64.decode(blob)
        val key = MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, raw.copyOfRange(0, 12))
        )
        val plain = cipher.doFinal(raw.copyOfRange(12, raw.size))
        return JsonParser.parseString(String(plain, Charsets.UTF_8)).asJsonObject
    }

    private suspend fun fetchSources(episodeCode: String): JsonObject? {
        val nonce = nonce()
        val response = try {
            app.get(
                "$SITE/api/watch/$episodeCode/sources",
                headers = siteHeaders("$SITE/watch/$episodeCode") +
                    mapOf("Accept" to "application/json", "X-Obf" to nonce),
                timeout = 30L
            )
        } catch (e: Exception) {
            Log.d(TAG, "sources: ${e.message}")
            return null
        }
        if (response.code != 200) {
            Log.d(TAG, "sources http ${response.code}")
            return null
        }
        val payload = try {
            JsonParser.parseString(response.text).asJsonObject
        } catch (e: Exception) {
            return null
        }
        val data = payload.getAsJsonObject("data") ?: return null
        if (data.get("sources")?.isJsonArray == true) return data
        val blob = data.get("d")?.takeIf { !it.isJsonNull }?.asString ?: return null
        return try {
            decrypt(blob, nonce)
        } catch (e: Exception) {
            Log.d(TAG, "decrypt: ${e.message}")
            null
        }
    }

    private fun qualityFromName(name: String?): Int = when {
        name == null -> Qualities.Unknown.value
        name.contains("4k", true) || name.contains("2160", true) -> Qualities.P2160.value
        name.contains("1080", true) -> Qualities.P1080.value
        name.contains("720", true) -> Qualities.P720.value
        name.contains("480", true) -> Qualities.P480.value
        else -> Qualities.Unknown.value
    }

    private suspend fun dailymotionTracks(privateId: String): List<Pair<String, String>> {
        return try {
            val meta = app.get(
                "https://www.dailymotion.com/player/metadata/video/$privateId",
                headers = mapOf("User-Agent" to UA, "Accept" to "*/*"),
                timeout = 30L
            ).text
            val root = JsonParser.parseString(meta).asJsonObject
            val data = root.getAsJsonObject("subtitles")?.getAsJsonObject("data") ?: return emptyList()
            data.entrySet().mapNotNull { (code, element) ->
                val track = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val url = track.getAsJsonArray("urls")?.firstOrNull()?.asString ?: return@mapNotNull null
                val label = track.get("label")?.takeIf { !it.isJsonNull }?.asString
                val name = label?.takeIf { it.isNotBlank() }
                    ?: Locale.forLanguageTag(code).getDisplayName(Locale.ENGLISH).ifBlank { code }
                name to url
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun resolve(
        episodeCode: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val sources = fetchSources(episodeCode)
            ?.getAsJsonArray("sources")
            ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            ?: return false

        val seen = mutableSetOf<String>()
        var emitted = 0

        for (source in sources) {
            val platform = source.get("platform")?.takeIf { !it.isJsonNull }?.asString
            if (platform != "dailymotion") continue
            val privateId = source.get("privateId")?.takeIf { !it.isJsonNull }?.asString ?: continue
            val quality = qualityFromName(source.get("quality")?.takeIf { !it.isJsonNull }?.asString)

            val playerHtml = try {
                app.get(
                    "$DM_PLAYER?video=$privateId&scaleMode=fit",
                    headers = mapOf("User-Agent" to UA, "Accept" to "*/*", "Referer" to "$SITE/"),
                    timeout = 30L
                ).text
            } catch (e: Exception) {
                Log.d(TAG, "player: ${e.message}")
                continue
            }
            val manifest = Regex(""""stream":\{"stream_type":"[^"]+","url":"([^"]+)"""")
                .find(playerHtml)?.groupValues?.get(1)
                ?: Regex("""https://[^"]+\.m3u8[^"]*""").find(playerHtml)?.value
                ?: continue
            if (!seen.add(manifest)) continue

            callback.invoke(
                newExtractorLink("AnimeCube", "Dailymotion", manifest, type = ExtractorLinkType.M3U8) {
                    this.referer = "$SITE/"
                    this.headers = mapOf("User-Agent" to UA, "Referer" to "$SITE/")
                    this.quality = quality
                }
            )
            emitted++

            dailymotionTracks(privateId).forEach { (label, url) ->
                if (!seen.add(url)) return@forEach
                subtitleCallback.invoke(
                    newSubtitleFile(label, url) {
                        this.headers = mapOf("User-Agent" to UA, "Referer" to "https://www.dailymotion.com/")
                    }
                )
            }
        }

        Log.d(TAG, "resolved $emitted links")
        return emitted > 0
    }
}
