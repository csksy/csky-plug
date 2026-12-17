package com.kototv

import android.util.Base64
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Koto TV (kototv.to) - CloudStream provider.
 *
 * Site layout (Laravel, server rendered):
 *  - /anime                     catalog with filters (q, genre, status, type, sort, letter, page)
 *  - /anime/{slug}              series / movie detail page
 *  - /anime/{slug}/watch/{n}/{sub|dub}   watch page: player servers + full episode list
 *  - /api/ajax/search?q=        JSON quick search
 *
 * Player:
 *  - each server is an iframe: https://player.kototv.to/embed/{CODE}/{sub|dub}[?server=N]
 *  - the embed page carries `window.__P`, base64 + XOR ("otaku-embed-v1") encoded JSON
 *    holding the HLS master url, subtitle VTT tracks, skip times and download mapper.
 */
class KotoProvider : MainAPI() {
    override var mainUrl = "https://kototv.to"
    override var name = "Koto TV"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "$mainUrl/anime?sort=popular" to "Most Popular",
        "$mainUrl/anime?sort=latest" to "Recently Updated",
        "$mainUrl/anime?sort=newest" to "Recently Added",
        "$mainUrl/anime?status=releasing" to "Top Airing",
        "$mainUrl/anime?status=finished" to "Completed",
        "$mainUrl/anime?type=MOVIE" to "Movies",
        "$mainUrl/anime?type=OVA" to "OVA",
        "$mainUrl/anime?type=ONA" to "ONA",
    )

    private val browserHeaders = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.5",
    )

    // Jikan episode-title cache (malId -> episode number -> real title)
    private var malTitleCache: Pair<Int, Map<Int, String>>? = null

    // ------------------------------------------------------------------ home / search

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val doc = app.get("${request.data}${sep}page=$page", headers = browserHeaders).document
        return newHomePageResponse(request.name, doc.parseCards())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get(
            "$mainUrl/anime?q=${URLEncoder.encode(query, "UTF-8")}",
            headers = browserHeaders
        ).document
        return doc.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> =
        select("div.anime-card").mapNotNull { card ->
            val link = card.selectFirst("a.card-title") ?: card.selectFirst("a[href*=/anime/]")
                ?: return@mapNotNull null
            val href = link.attr("href").substringBefore("/watch/")
            if (!href.contains("/anime/")) return@mapNotNull null
            val title = link.attr("title").ifBlank { link.text() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val poster = card.selectFirst("img.card-poster")?.attr("src")?.ifBlank { null }
            newAnimeSearchResponse(title, fixUrl(href), TvType.Anime) {
                this.posterUrl = poster
            }
        }

    // ------------------------------------------------------------------ detail

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = browserHeaders).document

        val title = doc.selectFirst("h1.re-main-title")?.text()?.trim()?.ifBlank { null }
            ?: return null
        val poster = doc.selectFirst(".re-poster-img")?.attr("src")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        val plotText = doc.selectFirst("#synopsisText")?.text()?.trim()?.ifBlank { null }
        val tags = doc.select("a.re-genre-pill").map { it.text().trim() }
            .filter { it.isNotEmpty() }.distinct()

        val meta = doc.select(".re-meta-row").mapNotNull { row ->
            val label = row.selectFirst(".re-meta-label")?.text()?.trim()?.trimEnd(':')
                ?: return@mapNotNull null
            val value = row.selectFirst(".re-meta-val")?.text()?.trim() ?: return@mapNotNull null
            label.lowercase() to value
        }.toMap()

        val typeText = meta["type"] ?: doc.selectFirst(".meta-tag.type")?.text() ?: ""
        val isMovie = typeText.contains("movie", ignoreCase = true)

        val statusText = meta["status"] ?: ""
        val showStatus = when {
            statusText.contains("airing", true) -> ShowStatus.Ongoing
            statusText.contains("releasing", true) -> ShowStatus.Ongoing
            statusText.contains("upcoming", true) -> ShowStatus.Ongoing
            else -> ShowStatus.Completed
        }

        val year = Regex("""\b(19|20)\d{2}\b""").find(meta["start date"] ?: "")?.value?.toIntOrNull()
            ?: Regex("""\b(19|20)\d{2}\b""").find(meta["season"] ?: "")?.value?.toIntOrNull()

        val rating = Regex("\"ratingValue\":\"([0-9.]+)\"")
            .find(doc.html())?.groupValues?.get(1)?.toDoubleOrNull()

        val malId = doc.selectFirst("a[href*='myanimelist.net/anime/']")?.attr("href")
            ?.let { Regex("""anime/(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }

        val stats = doc.select(".re-stat-box").mapNotNull { box ->
            val label = box.selectFirst(".re-stat-label")?.text()?.trim() ?: return@mapNotNull null
            val value = box.selectFirst(".re-stat-val")?.text()?.trim()?.toIntOrNull()
                ?: return@mapNotNull null
            label.lowercase() to value
        }.toMap()

        // Episode list lives on the watch page (all episodes are rendered there).
        val firstEp = Regex("""/watch/(\d+)""")
            .find(doc.selectFirst("a.re-btn-watch")?.attr("href") ?: "")
            ?.groupValues?.get(1) ?: "1"
        val watchDoc = runCatching {
            app.get("$url/watch/$firstEp/sub", headers = browserHeaders).document
        }.getOrNull()

        val malTitles = if (isMovie) emptyMap() else fetchMalTitles(malId)
        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()

        watchDoc?.select("li.ep-item")?.forEach { li ->
            val epNum = li.attr("data-ep-int").toIntOrNull()
                ?: li.attr("data-num").toIntOrNull() ?: return@forEach
            val hasSub = li.attr("data-sub") == "1"
            val hasDub = li.attr("data-dub") == "1"
            if (!hasSub && !hasDub) return@forEach

            val siteTitle = li.selectFirst(".ep-title-text")?.attr("title")?.trim()
                ?.ifBlank { null }
                ?.takeUnless { it.matches(Regex("""Episode\s+\d+""", RegexOption.IGNORE_CASE)) }
            val realTitle = siteTitle ?: malTitles[epNum] ?: "Episode $epNum"
            val baseName = if (isMovie) "Movie" else realTitle

            if (hasSub) subEpisodes.add(newEpisode("$url/watch/$epNum/sub") {
                episode = epNum
                name = baseName
            })
            if (hasDub) dubEpisodes.add(newEpisode("$url/watch/$epNum/dub") {
                episode = epNum
                name = "$baseName (Dub)"
            })
        }

        // Fallback when the watch page could not be read: use the counters.
        if (subEpisodes.isEmpty() && dubEpisodes.isEmpty()) {
            val subCount = stats["subbed"] ?: 0
            val dubCount = stats["dubbed"] ?: 0
            for (i in 1..subCount) subEpisodes.add(newEpisode("$url/watch/$i/sub") {
                episode = i
                name = if (isMovie) "Movie" else "Episode $i"
            })
            for (i in 1..dubCount) dubEpisodes.add(newEpisode("$url/watch/$i/dub") {
                episode = i
                name = if (isMovie) "Movie (Dub)" else "Episode $i (Dub)"
            })
        }

        // A movie with a dub keeps TvType.Anime so both audio tracks stay selectable.
        val finalType = when {
            isMovie && dubEpisodes.isNotEmpty() -> TvType.Anime
            isMovie -> TvType.AnimeMovie
            else -> TvType.Anime
        }

        return newAnimeLoadResponse(title, url, finalType) {
            posterUrl = poster
            this.plot = plotText
            this.tags = tags
            this.year = year
            rating?.let { this.score = Score.from10(it) }
            this.showStatus = showStatus
            if (subEpisodes.isNotEmpty()) addEpisodes(DubStatus.Subbed, subEpisodes)
            if (dubEpisodes.isNotEmpty()) addEpisodes(DubStatus.Dubbed, dubEpisodes)
        }
    }

    /** Real episode titles from AniList streaming episode data - best effort, cached. */
    private suspend fun fetchMalTitles(malId: Int?): Map<Int, String> {
        if (malId == null || malId <= 0) return emptyMap()
        malTitleCache?.let { (id, titles) -> if (id == malId) return titles }

        val titles = mutableMapOf<Int, String>()
        runCatching {
            val res = app.post(
                "https://graphql.anilist.co",
                json = mapOf(
                    "query" to "{Media(idMal:$malId,type:ANIME){streamingEpisodes{title}}}"
                ),
                headers = mapOf("Content-Type" to "application/json")
            ).text
            val episodes = JsonParser.parseString(res).asJsonObject
                .getAsJsonObject("data")
                ?.getAsJsonObject("Media")
                ?.getAsJsonArray("streamingEpisodes")
            episodes?.forEachIndexed { index, el ->
                val raw = el.asJsonObject.get("title")?.takeIf { !it.isJsonNull }
                    ?.asString?.trim()?.ifBlank { null } ?: return@forEachIndexed
                // "Episode 3 - A Dim Light..." -> number 3, title "A Dim Light..."
                val parsed = Regex("""^Episode\s+(\d+)\s*[-:–]\s*(.+)$""").find(raw)
                val num = parsed?.groupValues?.get(1)?.toIntOrNull() ?: (index + 1)
                val epTitle = parsed?.groupValues?.get(2)?.trim() ?: raw
                if (epTitle.isNotBlank()) titles[num] = epTitle
            }
        }
        malTitleCache = malId to titles
        return titles
    }

    // ------------------------------------------------------------------ links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val match = Regex("""/anime/([^/]+)/watch/(\d+)/(sub|dub)""").find(data)
            ?: return false
        val slug = match.groupValues[1]
        val epNum = match.groupValues[2]
        val audio = match.groupValues[3]

        val watchDoc = runCatching {
            app.get("$mainUrl/anime/$slug/watch/$epNum/$audio", headers = browserHeaders).document
        }.getOrNull() ?: return false

        // Every server button of this audio type, in page order (label -> url).
        val servers = linkedMapOf<String, String>()
        watchDoc.select("button.server").forEachIndexed { index, btn ->
            val serverUrl = Regex("""switchServer\(\s*\d+\s*,\s*'([^']+)'""")
                .find(btn.attr("onclick"))?.groupValues?.get(1) ?: return@forEachIndexed
            val label = btn.text().trim().ifBlank { "Server ${index + 1}" }
            servers.putIfAbsent(serverUrl, label)
        }
        watchDoc.selectFirst("iframe#main-player-iframe")?.attr("src")
            ?.takeIf { it.isNotBlank() }
            ?.let { servers.putIfAbsent(it, "Server 1") }

        if (servers.isEmpty()) return false

        val seenStreams = HashSet<String>()
        val seenSubs = HashSet<String>()
        val seenLabels = HashSet<String>()
        var emitted = false

        for ((serverUrl, serverLabel) in servers) {
            try {
                val embed = app.get(serverUrl, headers = mapOf("User-Agent" to USER_AGENT)).text
                val blob = Regex("""window\.__P\s*=\s*"([^"]+)"""").find(embed)
                    ?.groupValues?.get(1) ?: continue
                val payload = decodePlayer(blob) ?: continue

                val src = payload.get("src")?.takeIf { !it.isJsonNull }?.asString
                    ?.ifBlank { null } ?: continue
                if (!seenStreams.add(src)) continue

                // Probe the master playlist: skip dead sources, read qualities.
                val master = runCatching {
                    app.get(src, headers = mapOf("Referer" to "https://player.kototv.to/")).text
                }.getOrNull() ?: continue
                if (!master.contains("#EXTM3U")) continue

                val maxHeight = Regex("""RESOLUTION=\d+x(\d+)""").findAll(master)
                    .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0

                callback(newExtractorLink(
                    "Koto TV",
                    "Koto ${audio.uppercase()} · $serverLabel",
                    src,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "https://player.kototv.to/"
                    this.quality = if (maxHeight > 0) maxHeight else Qualities.Unknown.value
                })
                emitted = true

                val subs = payload.get("subtitles")?.takeIf { it.isJsonArray }?.asJsonArray
                if (subs != null && subs.size() > 0) {
                    for (el in subs) {
                        val s = el.asJsonObject
                        val subUrl = s.get("src")?.takeIf { !it.isJsonNull }?.asString
                            ?.ifBlank { null } ?: continue
                        if (!seenSubs.add(subUrl)) continue
                        val baseLabel = s.get("label")?.takeIf { !it.isJsonNull }?.asString
                            ?.trim()?.ifBlank { null } ?: "English"
                        subtitleCallback(newSubtitleFile(uniqueLabel(baseLabel, seenLabels), subUrl))
                    }
                } else {
                    // Fallback: subtitle renditions declared in the master playlist.
                    for ((label, subUrl) in subtitleRenditions(master, src)) {
                        if (!seenSubs.add(subUrl)) continue
                        subtitleCallback(newSubtitleFile(uniqueLabel(label, seenLabels), subUrl))
                    }
                }
            } catch (_: Exception) {
                // one dead server must not kill the others
            }
        }
        return emitted
    }

    private fun uniqueLabel(base: String, seen: MutableSet<String>): String {
        var label = base
        var n = 2
        while (!seen.add(label)) {
            label = "$base $n"
            n++
        }
        return label
    }

    /** Decodes the player payload: base64 -> XOR with the static key -> JSON. */
    private fun decodePlayer(blob: String): JsonObject? = runCatching {
        val raw = Base64.decode(blob, Base64.DEFAULT)
        val key = PLAYER_OBF_KEY.toByteArray(Charsets.UTF_8)
        val out = ByteArray(raw.size) { i ->
            (raw[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        JsonParser.parseString(String(out, Charsets.UTF_8)).asJsonObject
    }.getOrNull()

    /** EXT-X-MEDIA subtitle renditions of a master playlist, resolved to absolute urls. */
    private fun subtitleRenditions(master: String, masterUrl: String): List<Pair<String, String>> =
        master.lineSequence()
            .filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=SUBTITLES") }
            .mapNotNull { line ->
                val uri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                    ?: return@mapNotNull null
                val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1)
                    ?.trim()?.ifBlank { null } ?: "English"
                val absolute = when {
                    uri.startsWith("http") -> uri
                    uri.startsWith("/") -> {
                        val origin = Regex("""^(https?://[^/]+)""").find(masterUrl)
                            ?.groupValues?.get(1) ?: return@mapNotNull null
                        origin + uri
                    }
                    else -> masterUrl.substringBeforeLast('/') + "/" + uri
                }
                name to absolute
            }.toList()

    companion object {
        private const val PLAYER_OBF_KEY = "otaku-embed-v1"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
