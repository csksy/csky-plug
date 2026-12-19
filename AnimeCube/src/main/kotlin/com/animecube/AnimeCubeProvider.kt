package com.animecube

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder

private const val TAG = "AnimeCube"

class AnimeCubeProvider : MainAPI() {
    override var mainUrl = SITE
    override var name = "AnimeCube"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.Movie)

    override val mainPage = mainPageOf(
        "$mainUrl/catalog" to "Catalog"
    )

    private suspend fun fetchRsc(path: String): String? = try {
        app.get(
            "$mainUrl$path" + (if (path.contains("?")) "&" else "?") + "_rsc=ac",
            headers = mapOf(
                "User-Agent" to UA,
                "RSC" to "1",
                "Accept" to "*/*",
                "Referer" to "$mainUrl${path.substringBefore("?")}"
            ),
            timeout = 40L
        ).text
    } catch (e: Exception) {
        Log.d(TAG, "rsc: ${e.message}")
        null
    }

    private fun matchBlock(text: String, start: Int, open: Char, close: Char): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun objectsAround(text: String, anchor: String): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        var index = 0
        while (true) {
            val at = text.indexOf(anchor, index)
            if (at < 0) break
            index = at + anchor.length
            val start = text.lastIndexOf('{', at)
            if (start < 0) continue
            val end = matchBlock(text, start, '{', '}')
            if (end < 0) continue
            runCatching { JsonParser.parseString(text.substring(start, end + 1)).asJsonObject }
                .getOrNull()?.let { out.add(it) }
        }
        return out
    }

    private fun arraysAround(text: String, anchor: String): List<JsonArray> {
        val out = mutableListOf<JsonArray>()
        var index = 0
        while (true) {
            val at = text.indexOf(anchor, index)
            if (at < 0) break
            index = at + anchor.length
            val start = text.lastIndexOf('[', at)
            if (start < 0) continue
            val end = matchBlock(text, start, '[', ']')
            if (end < 0) continue
            runCatching { JsonParser.parseString(text.substring(start, end + 1)).asJsonArray }
                .getOrNull()?.let { out.add(it) }
        }
        return out
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.ifBlank { null }

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }

    private fun JsonObject.toSearch(): SearchResponse? {
        val title = str("title") ?: return null
        val watchCode = str("primaryWatchEpisodeCode") ?: str("latestWatchEpisodeCode") ?: return null
        val kind = str("cardKind") ?: str("mediaType")
        val tvType = if (kind == "movie") TvType.AnimeMovie else TvType.Anime
        return newAnimeSearchResponse(title, "$mainUrl/watch/$watchCode", tvType) {
            this.posterUrl = str("coverImage") ?: str("landscapeImage")
            this.year = intOrNull("year")
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val body = fetchRsc("/catalog") ?: return newHomePageResponse(request.name, emptyList())
        val items = objectsAround(body, "\"animeCode\":\"")
            .mapNotNull { it.toSearch() }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val root = JsonParser.parseString(
                app.get(
                    "$mainUrl/api/search?q=${URLEncoder.encode(query, "UTF-8")}",
                    headers = siteHeaders("$mainUrl/"),
                    timeout = 30L
                ).text
            ).asJsonObject
            root.getAsJsonObject("data")?.getAsJsonArray("items")
                ?.mapNotNull { el -> el.takeIf { it.isJsonObject }?.asJsonObject?.toSearch() }
                ?: emptyList()
        } catch (e: Exception) {
            Log.d(TAG, "search: ${e.message}")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val code = Regex("""/watch/([a-z0-9]+)""").find(url)?.groupValues?.get(1) ?: return null
        val body = fetchRsc("/watch/$code") ?: return null

        val anime = objectsAround(body, "\"anime\":{\"animeCode\"")
            .firstOrNull { it.has("title") }
            ?: objectsAround(body, "\"animeCode\":\"").firstOrNull { it.has("title") }
            ?: return null
        val title = anime.str("title") ?: return null
        val poster = anime.str("coverImage") ?: anime.str("heroImage") ?: anime.str("landscapeImage")
        val description = anime.str("description") ?: anime.str("synopsis")
        val genres = anime.getAsJsonArray("genres")
            ?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString?.ifBlank { null } }
            ?: emptyList()
        val year = anime.intOrNull("year") ?: anime.str("releaseDate")?.take(4)?.toIntOrNull()
        val isMovie = anime.str("cardKind") == "movie" || anime.str("mediaType") == "movie"

        val episodes = objectsAround(body, "\"episodeCode\":\"")
            .filter { it.has("number") && it.has("title") }
            .distinctBy { it.str("episodeCode") }
            .mapNotNull { ep ->
                val episodeCode = ep.str("episodeCode") ?: return@mapNotNull null
                val number = ep.intOrNull("number") ?: return@mapNotNull null
                val season = ep.getAsJsonObject("ratingSubject")?.intOrNull("seasonNumber") ?: 1
                Triple(season, number, ep.str("title") ?: "Episode $number") to episodeCode
            }
            .sortedWith(compareBy({ it.first.first }, { it.first.second }))
            .map { (meta, episodeCode) ->
                val (season, number, epTitle) = meta
                newEpisode("ac|$episodeCode") {
                    this.season = season
                    this.episode = number
                    this.name = epTitle
                }
            }

        return if (isMovie) {
            newMovieLoadResponse(title, url, TvType.AnimeMovie, "ac|$code") {
                this.posterUrl = poster
                this.plot = description
                this.tags = genres
                this.year = year
            }
        } else {
            if (episodes.isEmpty()) return null
            newAnimeLoadResponse(title, url, TvType.Anime) {
                this.posterUrl = poster
                this.plot = description
                this.tags = genres
                this.year = year
                addEpisodes(DubStatus.Subbed, episodes)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val code = data.substringAfter("ac|").substringBefore("|")
        if (code.isBlank()) return false
        return AnimeCubeSources().resolve(code, subtitleCallback, callback)
    }
}
