package com.laddu100.hinatatv

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder

data class HinataCatalogCard(
    val anilistId: Int,
    val ep: Int? = null,
    val title: String,
    val posterUrl: String?,
    val hasSub: Boolean = true,
    val hasDub: Boolean = false
)

data class HinataBrowsePage(
    val items: List<HinataCatalogCard>,
    val hasNext: Boolean
)

/**
 * HTTP & parser layer for HinataTV, AnimePapa, and AniEmbed.
 */
object HinataTVApi {
    const val BASE_URL = "https://hinatatv.site"
    const val AP_BASE = "https://animepapa.cyou"
    const val AE_BASE = "https://aniembed.se"
    const val PP_BASE = "https://pp.animex.one"
    const val VUMETO_REFERER = "https://vumeto.xyz/"

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    val mapper = jacksonObjectMapper()

    private val nextImageRegex = Regex("""[?&]url=([^&]+)""")
    private val watchHrefRegex = Regex("""^/watch/(\d+)(?:\?ep=(\d+))?""")
    private val animeHrefRegex = Regex("""^/anime/(\d+)""")
    private val apMalUrlRegex = Regex("""/embed/mal/(\d+)/""")
    private val aeQuotedRegex = Regex(""""([^"]+)"""")
    private val aeSubProvidersRegex = Regex("""subProviders:\[([^\]]*)\]""")
    private val aeDubProvidersRegex = Regex("""dubProviders:\[([^\]]*)\]""")
    private val aeSlugRegex = Regex("""\},id:"([^"]+)",anilistId:""")
    private val aeMalIdRegex = Regex("""malId:(\d+)""")

    suspend fun getLatestEpisodes(): List<HinataCatalogCard> {
        val html = app.get(
            BASE_URL,
            headers = mapOf("User-Agent" to DESKTOP_UA),
            timeout = 20
        ).text
        val doc = Jsoup.parse(html, BASE_URL)
        val seen = HashSet<Int>()
        val cards = ArrayList<HinataCatalogCard>()

        for (anchor in doc.select("a[href^=/watch/]")) {
            val href = anchor.attr("href")
            val match = watchHrefRegex.find(href) ?: continue
            val id = match.groupValues[1].toIntOrNull() ?: continue
            if (!seen.add(id)) continue

            val ep = match.groupValues[2].toIntOrNull()
            val title = anchor.selectFirst("h3, h2")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: continue
            val imgSrc = anchor.selectFirst("img")?.let { img ->
                img.attr("src").ifBlank { img.attr("srcset").substringBefore(" ") }
            }
            val poster = normalizePosterUrl(imgSrc)
            val cardText = anchor.text()
            cards.add(
                HinataCatalogCard(
                    anilistId = id,
                    ep = ep,
                    title = title,
                    posterUrl = poster,
                    hasSub = !cardText.contains("Dub", ignoreCase = true) ||
                        cardText.contains("Sub", ignoreCase = true),
                    hasDub = cardText.contains("Dub", ignoreCase = true)
                )
            )
        }
        return cards
    }

    suspend fun browse(queryString: String, page: Int): HinataBrowsePage {
        val separator = if (queryString.isBlank()) "" else "&"
        val url = "$BASE_URL/browse?$queryString${separator}page=$page"
        val html = app.get(
            url,
            headers = mapOf("User-Agent" to DESKTOP_UA),
            timeout = 20
        ).text
        val doc = Jsoup.parse(html, BASE_URL)
        val seen = HashSet<Int>()
        val items = ArrayList<HinataCatalogCard>()

        for (anchor in doc.select("a[href^=/anime/]")) {
            val href = anchor.attr("href")
            val match = animeHrefRegex.find(href) ?: continue
            val id = match.groupValues[1].toIntOrNull() ?: continue
            if (!seen.add(id)) continue

            val title = anchor.selectFirst("h3, h2")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: anchor.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val imgSrc = anchor.selectFirst("img")?.let { img ->
                img.attr("src").ifBlank { img.attr("srcset").substringBefore(" ") }
            }
            val cardText = anchor.text()
            val hasDub = cardText.contains("Dub", ignoreCase = true)
            val hasSub = cardText.contains("Sub", ignoreCase = true) || !hasDub

            items.add(
                HinataCatalogCard(
                    anilistId = id,
                    title = title,
                    posterUrl = normalizePosterUrl(imgSrc),
                    hasSub = hasSub,
                    hasDub = hasDub
                )
            )
        }

        val hasNext = doc.select("a[href*=page=${page + 1}]").isNotEmpty()
        return HinataBrowsePage(items = items, hasNext = hasNext)
    }

    suspend fun search(query: String): List<HinataSearchItem> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$BASE_URL/api/search?q=$encoded"
        val text = app.get(
            url,
            headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "$BASE_URL/"),
            timeout = 20
        ).text
        return runCatching {
            mapper.readValue(text, HinataSearchResponse::class.java).results
        }.getOrDefault(emptyList())
    }

    suspend fun getWatchInfo(anilistId: Int): HinataWatchData? {
        val url = "$BASE_URL/watch/$anilistId?ep=1"
        val html = app.get(
            url,
            headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "$BASE_URL/"),
            timeout = 25
        ).text
        return parseWatchDataFromHtml(html, anilistId)
    }

    fun parseWatchDataFromHtml(html: String, anilistId: Int): HinataWatchData? {
        val rscStream = buildString {
            val marker = "self.__next_f.push([1,\""
            var searchFrom = 0
            while (true) {
                val p = html.indexOf(marker, searchFrom)
                if (p < 0) break
                val startQuote = p + marker.length - 1
                var j = startQuote + 1
                var escaped = false
                while (j < html.length) {
                    val ch = html[j]
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        break
                    }
                    j++
                }
                if (j >= html.length) break
                val literal = html.substring(startQuote, j + 1)
                runCatching { mapper.readValue(literal, String::class.java) }
                    .getOrNull()
                    ?.let { append(it) }
                searchFrom = j + 1
            }
        }
        if (rscStream.isBlank()) return null

        val anchorIdx = rscStream.indexOf("\"episodeMetadata\":")
            .takeIf { it >= 0 }
            ?: rscStream.indexOf("\"id\":$anilistId,\"title\":")
        if (anchorIdx < 0) return null

        val jsonObject = extractEnclosingJsonObject(rscStream, anchorIdx) ?: return null
        return runCatching {
            mapper.readValue(jsonObject, HinataWatchData::class.java)
        }.getOrNull()
    }

    suspend fun getAvailability(anilistId: Int): List<Int> {
        val url = "$BASE_URL/api/watch/availability?anime=$anilistId"
        return runCatching {
            val text = app.get(
                url,
                headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "$BASE_URL/watch/$anilistId"),
                timeout = 15
            ).text
            mapper.readValue(text, HinataAvailabilityResponse::class.java).episodes
        }.getOrDefault(emptyList())
    }

    suspend fun resolveAnimePapaMalId(anilistId: Int, ep: Int = 1): Int? {
        for (lang in listOf("sub", "dub")) {
            val url = "$AP_BASE/embed/ani/$anilistId/$ep/$lang"
            val resp = runCatching {
                app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to DESKTOP_UA,
                        "Referer" to "$BASE_URL/"
                    ),
                    allowRedirects = true,
                    timeout = 15
                )
            }.getOrNull() ?: continue

            val finalUrl = resp.url
            apMalUrlRegex.find(finalUrl)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            apMalUrlRegex.find(resp.text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    suspend fun getAnimePapaSeries(malId: Int): ApSeriesResponse? {
        return runCatching {
            val text = app.get(
                "$AP_BASE/api/series/$malId",
                headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "$AP_BASE/"),
                timeout = 15
            ).text
            mapper.readValue(text, ApSeriesResponse::class.java)
        }.getOrNull()
    }

    suspend fun createAnimePapaSession(malId: Int, ep: Int): ApSessionResponse? {
        return runCatching {
            val resp = app.post(
                "$AP_BASE/api/session",
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "$AP_BASE/",
                    "Origin" to AP_BASE,
                    "Content-Type" to "application/json"
                ),
                requestBody = """{"malId":$malId,"episode":$ep}"""
                    .toRequestBody("application/json".toMediaType()),
                timeout = 15
            )
            if (!resp.isSuccessful) return null
            mapper.readValue(resp.text, ApSessionResponse::class.java)
        }.getOrNull()
    }

    suspend fun getAnimePapaMasterPlaylist(malId: Int, ep: Int, token: String): String? {
        val url = "$AP_BASE/playlists/${malId}_ep${ep}/master.direct.pls?t=$token"
        return runCatching {
            val resp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "$AP_BASE/",
                    "Origin" to AP_BASE
                ),
                timeout = 15
            )
            if (resp.isSuccessful && resp.text.contains("#EXTM3U")) resp.text else null
        }.getOrNull()
    }

    suspend fun getAnimePapaSubtitles(
        malId: Int,
        ep: Int,
        lang: String,
        token: String
    ): List<ApSubtitleTrack> {
        val url = "$AP_BASE/api/subtitles/$malId/$ep?lang=$lang&t=$token"
        return runCatching {
            val resp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "$AP_BASE/",
                    "Origin" to AP_BASE
                ),
                timeout = 15
            )
            if (!resp.isSuccessful) return emptyList()
            mapper.readValue(resp.text, ApSubtitlesResponse::class.java).tracks
        }.getOrDefault(emptyList())
    }

    suspend fun getAniEmbedInfo(anilistId: Int, ep: Int, lang: String): AeEmbedInfo? {
        val url = "$AE_BASE/e/$anilistId/$ep?lang=$lang"
        val html = runCatching {
            val resp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to VUMETO_REFERER
                ),
                timeout = 20
            )
            if (!resp.isSuccessful) return null
            resp.text
        }.getOrNull() ?: return null
        return parseAniEmbedHtml(html, anilistId)
    }

    fun parseAniEmbedHtml(html: String, anilistId: Int): AeEmbedInfo? {
        val slug = aeSlugRegex.find(html)?.groupValues?.get(1) ?: return null
        val subRaw = aeSubProvidersRegex.find(html)?.groupValues?.get(1).orEmpty()
        val dubRaw = aeDubProvidersRegex.find(html)?.groupValues?.get(1).orEmpty()
        val subProviders = extractProviderIds(subRaw)
        val dubProviders = extractProviderIds(dubRaw)
        val malId = aeMalIdRegex.find(html)?.groupValues?.get(1)?.toIntOrNull()
        return AeEmbedInfo(
            slug = slug,
            anilistId = anilistId,
            malId = malId,
            subProviders = subProviders,
            dubProviders = dubProviders
        )
    }

    suspend fun getAniEmbedPpSources(
        slug: String,
        ep: Int,
        type: String,
        providerId: String
    ): AeSourcesResponse? {
        val encodedSlug = URLEncoder.encode(slug, "UTF-8")
        val url = "$PP_BASE/rest/api/sources?id=$encodedSlug&epNum=$ep&type=$type&providerId=$providerId"
        return runCatching {
            val resp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "$AE_BASE/"
                ),
                timeout = 25
            )
            if (!resp.isSuccessful) return null
            mapper.readValue(resp.text, AeSourcesResponse::class.java)
        }.getOrNull()
    }

    suspend fun getAnmxEpisode(anilistId: Int, ep: Int): AnmxEpisodeInfo? {
        val url = "$AE_BASE/api/anmx/$anilistId/$ep"
        return runCatching {
            val resp = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to DESKTOP_UA,
                    "Referer" to "$AE_BASE/"
                ),
                timeout = 15
            )
            if (!resp.isSuccessful) return null
            mapper.readValue(resp.text, AnmxEpisodeResponse::class.java).episode
        }.getOrNull()
    }

    fun resolveSubtitleHeaders(subUrl: String, sourceHeaders: Map<String, String>): Map<String, String> {
        val lower = subUrl.lowercase()
        return when {
            "krussdomi.com" in lower -> mapOf(
                "User-Agent" to MOBILE_UA,
                "Referer" to "https://kaa.lt/",
                "Origin" to "https://kaa.lt"
            )
            "distantdaydreams.org" in lower || "mysubsplay.com" in lower || "emeralddrift.world" in lower -> mapOf(
                "User-Agent" to DESKTOP_UA,
                "Origin" to "https://megaplay.buzz",
                "Referer" to "https://megaplay.buzz/"
            )
            "animepapa.cyou" in lower -> mapOf(
                "User-Agent" to DESKTOP_UA,
                "Referer" to "$AP_BASE/",
                "Origin" to AP_BASE
            )
            "anicdn.se" in lower -> mapOf(
                "User-Agent" to DESKTOP_UA,
                "Referer" to "$AE_BASE/",
                "Origin" to AE_BASE
            )
            else -> buildMap {
                put("User-Agent", DESKTOP_UA)
                sourceHeaders.forEach { (k, v) -> put(k, v) }
            }
        }
    }

    fun resolveStreamHeaders(providerId: String, upstreamHeaders: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        when (providerId) {
            "sora" -> {
                out["User-Agent"] = MOBILE_UA
                out["Referer"] = "https://krussdomi.com/"
                out["Origin"] = "https://krussdomi.com"
            }
            "yuki" -> {
                out["User-Agent"] = DESKTOP_UA
                out["Referer"] = "https://megaplay.buzz/"
                out["Origin"] = "https://megaplay.buzz"
            }
            "nero" -> {
                out["User-Agent"] = DESKTOP_UA
                out["Referer"] = "https://animex.one/"
                out["Origin"] = "https://animex.one"
            }
            "loli" -> {
                out["User-Agent"] = DESKTOP_UA
                out["Referer"] = "https://re-3.echovideo.to/"
            }
            "anmx", "zuna" -> {
                out["User-Agent"] = DESKTOP_UA
                out["Referer"] = "$AE_BASE/"
                out["Origin"] = AE_BASE
            }
            else -> {
                out["User-Agent"] = DESKTOP_UA
                out["Referer"] = "$AE_BASE/"
            }
        }
        // Only copy explicit Referer/Origin from upstream when provider didn't need an override
        // (crucially, Sora's API returns Referer: https://kaa.lt/ which 403s on segments).
        if (providerId != "sora") {
            upstreamHeaders["Referer"]?.takeIf { it.isNotBlank() }?.let { out["Referer"] = it }
            upstreamHeaders["Origin"]?.takeIf { it.isNotBlank() }?.let { out["Origin"] = it }
            upstreamHeaders["User-Agent"]?.takeIf { it.isNotBlank() }?.let { out["User-Agent"] = it }
        }
        return out
    }

    fun normalizePosterUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        if (raw.startsWith("/_next/image")) {
            val encoded = nextImageRegex.find(raw)?.groupValues?.get(1) ?: return null
            return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
        }
        return when {
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "$BASE_URL$raw"
            else -> raw
        }
    }

    private fun extractProviderIds(rawBlock: String): List<String> {
        val ids = ArrayList<String>()
        // Objects look like {id:"nero",name:"Nero",...} OR strings "nero"
        val idFieldRegex = Regex("""id:"([^"]+)"""")
        val fieldMatches = idFieldRegex.findAll(rawBlock).map { it.groupValues[1] }.toList()
        if (fieldMatches.isNotEmpty()) return fieldMatches
        for (m in aeQuotedRegex.findAll(rawBlock)) {
            ids.add(m.groupValues[1])
        }
        return ids
    }

    private fun extractEnclosingJsonObject(text: String, anchorIdx: Int): String? {
        var i = anchorIdx
        var depth = 0
        var inStr = false
        var esc = false
        var start = -1

        // Walk backward: easier to balance forward once we find '{' candidates before anchorIdx.
        // Instead of reverse string-escape scanning, collect '{' start positions on a small scan from nearest '{' before anchorIdx,
        // or parse properly from nearest preceding `{"`? Better: find all `{` in a window [max(0, anchorIdx - 200_000)..anchorIdx]
        // OR walk backwards cleanly keeping string state? In JSON/Flight, scanning from 0..anchorIdx is O(N) on ~100KB (<2ms)!
        val stack = ArrayList<Int>(64)
        var pos = 0
        while (pos < text.length) {
            val ch = text[pos]
            if (inStr) {
                if (esc) {
                    esc = false
                } else if (ch == '\\') {
                    esc = true
                } else if (ch == '"') {
                    inStr = false
                }
            } else {
                when (ch) {
                    '"' -> inStr = true
                    '{' -> stack.add(pos)
                    '}' -> {
                        if (stack.isNotEmpty()) {
                            val openPos = stack.removeAt(stack.size - 1)
                            if (openPos < anchorIdx && pos > anchorIdx) {
                                // First closing brace wrapping anchorIdx is the innermost enclosing JSON object!
                                start = openPos
                                depth = pos
                                break
                            }
                        }
                    }
                }
            }
            pos++
        }
        return if (start >= 0 && depth > start) text.substring(start, depth + 1) else null
    }
}
