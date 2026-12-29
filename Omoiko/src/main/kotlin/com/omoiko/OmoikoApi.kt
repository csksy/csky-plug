package com.omoiko

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson

private const val TAG = "Omoiko"

const val OMOIKO_BASE = "https://omoiko.com"
const val OMOIKO_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

fun omoikoHeaders(referer: String = "$OMOIKO_BASE/"): Map<String, String> = mapOf(
    "User-Agent" to OMOIKO_UA,
    "Accept" to "*/*",
    "Origin" to OMOIKO_BASE,
    "Referer" to referer
)

fun omoikoImage(path: String?): String? {
    val p = path?.takeIf { it.isNotBlank() } ?: return null
    return if (p.startsWith("http")) p else "$OMOIKO_BASE$p"
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoTitle(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoCover(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
    val color: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoMedia(
    val id: String? = null,
    val title: OmoikoTitle? = null,
    val coverImage: OmoikoCover? = null,
    val format: String? = null,
    val episodes: Int? = null,
    val averageScore: Int? = null,
    val rating: String? = null,
    val status: String? = null,
    val seasonYear: Int? = null,
    val genres: List<String>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoAir(
    val airingAt: Long? = null,
    val episode: Int? = null,
    val media: OmoikoMedia? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoWrap(val media: List<OmoikoMedia>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoHome(
    val latestDub: List<OmoikoAir>? = null,
    val latest: List<OmoikoAir>? = null,
    val trending: OmoikoWrap? = null,
    val season: OmoikoWrap? = null,
    val top: OmoikoWrap? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoSearchItem(
    val id: String? = null,
    val title: OmoikoTitle? = null,
    val cover: String? = null,
    val format: String? = null,
    val year: Int? = null,
    val episodes: Int? = null,
    val status: String? = null,
    val have: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoSearchResp(val media: List<OmoikoSearchItem>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoEpMeta(
    val title: Map<String, String>? = null,
    val image: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoAz(val episodes: Map<String, OmoikoEpMeta>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoRecs(val nodes: List<OmoikoMedia>? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoDetail(
    val id: String? = null,
    val title: OmoikoTitle? = null,
    val coverImage: OmoikoCover? = null,
    val format: String? = null,
    val episodes: Int? = null,
    val averageScore: Int? = null,
    val rating: String? = null,
    val status: String? = null,
    val seasonYear: Int? = null,
    val genres: List<String>? = null,
    val description: String? = null,
    val duration: Int? = null,
    val bannerImage: String? = null,
    val az: OmoikoAz? = null,
    val recommendations: OmoikoRecs? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoSubFile(
    val file: String? = null,
    val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoStream(
    val lang: String? = null,
    val type: String? = null,
    val url: String? = null,
    val subtitles: List<OmoikoSubFile>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoLangs(
    val sub: Int? = null,
    val dub: Int? = null,
    val hard: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class OmoikoCheck(
    val sub: Boolean? = null,
    val dub: Boolean? = null,
    val hard: Boolean? = null
)

object OmoikoApi {

    private const val HOME_TTL_MS = 10 * 60 * 1000L

    @Volatile
    private var homeCache: OmoikoHome? = null

    @Volatile
    private var homeAt = 0L

    private suspend fun getJson(url: String, referer: String = "$OMOIKO_BASE/"): String? {
        return try {
            val res = app.get(url, headers = omoikoHeaders(referer), timeout = 30L)
            if (res.code == 200) res.text else null
        } catch (e: Exception) {
            Log.d(TAG, "get: ${e.message}")
            null
        }
    }

    private inline fun <reified T : Any> parseOrNull(body: String?): T? {
        if (body.isNullOrBlank()) return null
        return try {
            parseJson<T>(body)
        } catch (e: Exception) {
            Log.d(TAG, "parse: ${e.message}")
            null
        }
    }

    suspend fun home(): OmoikoHome? {
        val now = System.currentTimeMillis()
        homeCache?.let { if (now - homeAt < HOME_TTL_MS) return it }
        val fresh = parseOrNull<OmoikoHome>(getJson("$OMOIKO_BASE/api/v1/home")) ?: return homeCache
        homeCache = fresh
        homeAt = now
        return fresh
    }

    suspend fun search(query: String): List<OmoikoSearchItem> {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        return parseOrNull<OmoikoSearchResp>(getJson("$OMOIKO_BASE/api/v1/search?q=$encoded"))?.media.orEmpty()
    }

    suspend fun detail(code: String): OmoikoDetail? =
        parseOrNull(getJson("$OMOIKO_BASE/api/v1/anime/$code"))

    suspend fun langs(code: String): OmoikoLangs? =
        parseOrNull(getJson("$OMOIKO_BASE/api/langs/$code"))

    suspend fun check(code: String, epCode: String): OmoikoCheck? =
        parseOrNull(getJson("$OMOIKO_BASE/api/stream/check/$code/$epCode"))

    suspend fun stream(code: String, epCode: String, lang: String): OmoikoStream? {
        val url = "$OMOIKO_BASE/api/stream/$code/$epCode/$lang?at=0"
        val referer = "$OMOIKO_BASE/title/$code?ep=$epCode"
        var body: String? = null
        var code200 = false
        try {
            val res = app.get(url, headers = streamHeaders(referer), cookies = OmoikoGate.cookieMap(), timeout = 30L)
            if (res.code == 200) {
                body = res.text
                code200 = true
            } else {
                Log.d(TAG, "stream $lang code=${res.code}")
            }
        } catch (e: Exception) {
            Log.d(TAG, "stream: ${e.message}")
        }
        if (!code200) {
            if (!OmoikoGate.solve(code, epCode)) return null
            body = try {
                val res = app.get(url, headers = streamHeaders(referer), cookies = OmoikoGate.cookieMap(), timeout = 30L)
                if (res.code == 200) res.text else null
            } catch (e: Exception) {
                Log.d(TAG, "stream retry: ${e.message}")
                null
            }
        }
        return parseOrNull(body)
    }

    private fun streamHeaders(referer: String): Map<String, String> =
        omoikoHeaders(referer) + mapOf("User-Agent" to OmoikoGate.userAgent())

    fun streamUrl(path: String): String =
        if (path.startsWith("http")) path else "$OMOIKO_BASE$path"

    fun subtitleUrl(path: String): String = streamUrl(path) + "#.vtt"
}
