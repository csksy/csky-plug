package com.bikiniflix

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * BikiniFlix (bikiniflix.xyz) - CloudStream provider.
 *
 * Site layout (React SPA on Cloudflare, JSON API):
 *  - /api/trending?window=day                  trending movies + tv
 *  - /api/browse/{movie|tv}?sort=&page=        catalog (sort: popular|new)
 *  - /api/search?q=&page=                      search
 *  - /api/title/{movie|tv}/{tmdbId}            details
 *  - /api/title/tv/{id}/season/{n}             episodes (real names)
 *  - /title/{movie|tv}/{id}                    web page
 *
 * Sources (media.bikiniflix.xyz):
 *  - Bikini 1     /source1/{movie|tv}/{id}[/{s}/{e}]?format=png&title=&year=&imdb=
 *                 -> captions (WebVTT, many languages) + HLS master (plain fMP4)
 *  - Bikini 4 Multi /source4/...                -> HLS master with multiple audio languages,
 *                 segments are PNG-wrapped and XOR-0xA5 encoded ("png-xor-a5"),
 *                 decoded by [BikiniProxyServer].
 *  - VidRift is intentionally not used.
 */
class BikiniFlixProvider : MainAPI() {
    override var mainUrl = "https://bikiniflix.xyz"
    override var name = "BikiniFlix"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie
    )

    override val mainPage = mainPageOf(
        "$mainUrl/api/trending?window=day" to "Trending",
        "$mainUrl/api/browse/movie?sort=popular" to "Popular Movies",
        "$mainUrl/api/browse/tv?sort=popular" to "Popular TV Shows",
        "$mainUrl/api/browse/movie?sort=new" to "New Movies",
        "$mainUrl/api/browse/tv?sort=new" to "New TV Shows",
    )

    private val apiHeaders = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json, text/plain, */*",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
    )

    private val mediaHeaders = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "*/*",
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
    )

    // caption url -> local .vtt file, re-used across episodes of the session
    private val subtitleFileCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    // ------------------------------------------------------------------ home / search

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val isTrending = request.data.contains("/api/trending")
        val url = if (isTrending) request.data else "${request.data}&page=$page"
        val root = getJson(url, apiHeaders) ?: return newHomePageResponse(request.name, emptyList())
        val items = if (isTrending) {
            (parseItems(root.getAsJsonArray("movies")) + parseItems(root.getAsJsonArray("tv")))
                .distinctBy { it.url }
        } else {
            parseItems(root.getAsJsonArray("items"))
        }
        return newHomePageResponse(request.name, items, hasNext = !isTrending && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val root = getJson(
            "$mainUrl/api/search?q=${URLEncoder.encode(query, "UTF-8")}&page=1",
            apiHeaders
        ) ?: return emptyList()
        return parseItems(root.getAsJsonArray("items"))
    }

    private fun parseItems(array: JsonArray?): List<SearchResponse> =
        array?.mapNotNull { element ->
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = item.intOrNull("id") ?: return@mapNotNull null
            val type = item.str("type") ?: return@mapNotNull null
            val title = item.str("name") ?: return@mapNotNull null
            val poster = item.str("poster")?.let { TMDB_IMAGE + it }
            val isAnime = item.bool("isAnime")
            val tvType = when {
                isAnime && type == "movie" -> TvType.AnimeMovie
                isAnime -> TvType.Anime
                type == "tv" -> TvType.TvSeries
                else -> TvType.Movie
            }
            newAnimeSearchResponse(title, "$mainUrl/title/$type/$id", tvType) {
                this.posterUrl = poster
            }
        } ?: emptyList()

    // ------------------------------------------------------------------ detail

    override suspend fun load(url: String): LoadResponse? {
        val match = Regex("""/title/(movie|tv)/(\d+)""").find(url) ?: return null
        val mediaType = match.groupValues[1]
        val id = match.groupValues[2].toInt()
        val root = getJson("$mainUrl/api/title/$mediaType/$id", apiHeaders) ?: return null

        val title = root.str("name") ?: return null
        val poster = root.str("poster")?.let { TMDB_IMAGE + it }
        val plot = root.str("overview")
        val tags = root.getAsJsonArray("genres")
            ?.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString }
            ?: emptyList()
        val year = root.str("year")?.take(4)?.toIntOrNull()
        val score = root.doubleOrNull("rating")?.let { Score.from10(it) }
        val isAnime = root.bool("isAnime")
        val imdb = root.str("imdbId") ?: ""
        val yearText = root.str("year") ?: ""

        val episodes = mutableListOf<Episode>()
        if (mediaType == "movie") {
            episodes.add(newEpisode(encodeData(mediaType, id, 0, 1, imdb, title, yearText)) {
                episode = 1
                name = "Movie"
                posterUrl = poster
            })
        } else {
            val seasonList = root.getAsJsonArray("seasonList") ?: JsonArray()
            val seasons = seasonList.mapNotNull { el ->
                el.takeIf { it.isJsonObject }?.asJsonObject?.intOrNull("number")
            }.distinct().sorted()
            val fetched = coroutineScope {
                seasons.chunked(5).flatMap { chunk ->
                    chunk.map { season ->
                        async { runCatching { fetchSeason(id, season) }.getOrDefault(emptyList()) }
                    }.awaitAll()
                }
            }
            fetched.flatten()
                .sortedWith(compareBy({ it.season }, { it.number }))
                .forEach { ep ->
                    episodes.add(newEpisode(
                        encodeData(mediaType, id, ep.season, ep.number, imdb, title, yearText)
                    ) {
                        episode = ep.number
                        season = ep.season
                        name = ep.name ?: "Episode ${ep.number}"
                        description = ep.overview
                        runTime = ep.runtime
                        posterUrl = ep.still?.let { TMDB_IMAGE + it }
                        ep.rating?.let { r -> this.score = Score.from10(r) }
                    })
                }
        }

        val tvType = when {
            isAnime && mediaType == "tv" -> TvType.Anime
            isAnime -> TvType.AnimeMovie
            mediaType == "tv" -> TvType.TvSeries
            else -> TvType.Movie
        }

        return newAnimeLoadResponse(title, url, tvType) {
            posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            this.score = score
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    private data class SeasonEpisode(
        val season: Int,
        val number: Int,
        val name: String?,
        val overview: String?,
        val runtime: Int?,
        val still: String?,
        val rating: Double?
    )

    private suspend fun fetchSeason(id: Int, season: Int): List<SeasonEpisode> {
        val root = getJson("$mainUrl/api/title/tv/$id/season/$season", apiHeaders) ?: return emptyList()
        val episodes = root.getAsJsonArray("episodes") ?: return emptyList()
        return episodes.mapNotNull { el ->
            val ep = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val number = ep.intOrNull("number") ?: return@mapNotNull null
            SeasonEpisode(
                season = season,
                number = number,
                name = ep.str("name"),
                overview = ep.str("overview"),
                runtime = ep.intOrNull("runtime"),
                still = ep.str("still"),
                rating = ep.doubleOrNull("rating")
            )
        }
    }

    // ------------------------------------------------------------------ links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.substringAfter("bikiniflix|").split("|")
        if (parts.size < 5) return false
        val type = parts[0]
        val id = parts[1]
        val season = parts[2].toIntOrNull() ?: 0
        val episode = parts[3].toIntOrNull() ?: 1
        val imdb = parts.getOrNull(4) ?: ""
        val title = parts.getOrNull(5)?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() } ?: ""
        val year = parts.getOrNull(6)?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() } ?: ""

        val path = if (type == "tv") "tv/$id/$season/$episode" else "movie/$id"

        val resolved = coroutineScope {
            val one = async { runCatching { resolveBikini1(path, title, year, imdb) }.getOrDefault(Resolved()) }
            val multi = async { runCatching { resolveBikini4(path) }.getOrDefault(Resolved()) }
            one.await() + multi.await()
        }

        resolved.subtitles.forEach { (label, subUrl) ->
            subtitleCallback(newSubtitleFile(label, subUrl))
        }
        resolved.links.forEach { link ->
            callback(newExtractorLink("BikiniFlix", link.name, link.url, type = ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.quality = link.quality
            })
        }
        return resolved.links.isNotEmpty()
    }

    private data class OutLink(val name: String, val url: String, val quality: Int)
    private data class Resolved(
        val links: List<OutLink> = emptyList(),
        val subtitles: List<Pair<String, String>> = emptyList()
    ) {
        operator fun plus(other: Resolved) =
            Resolved(links + other.links, subtitles + other.subtitles)
    }

    /** Bikini 1: plain HLS + WebVTT captions. */
    private suspend fun resolveBikini1(
        path: String,
        title: String,
        year: String,
        imdb: String
    ): Resolved {
        val url = "$MEDIA_HOST/source1/$path?format=png" +
            "&title=${URLEncoder.encode(title, "UTF-8")}" +
            "&year=${URLEncoder.encode(year, "UTF-8")}" +
            "&imdb=${URLEncoder.encode(imdb, "UTF-8")}"
        val root = getJson(url, mediaHeaders) ?: return Resolved()

        val master = root.str("url")?.let { absoluteMedia(it) }
        val masterText = master?.let {
            runCatching { app.get(it, headers = mediaHeaders).text }.getOrNull()
        } ?: ""
        val links = if (master != null && masterText.contains("#EXTM3U")) {
            listOf(OutLink("Bikini 1", master, maxHeight(masterText)))
        } else {
            emptyList()
        }

        val captionPairs = root.getAsJsonArray("captions")?.mapNotNull { el ->
            val cap = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val subUrl = cap.str("url")?.let { absoluteMedia(it) } ?: return@mapNotNull null
            val code = cap.str("language") ?: cap.str("label") ?: "und"
            languageName(code) to subUrl
        } ?: emptyList()

        val subtitles = coroutineScope {
            captionPairs.chunked(6).flatMap { chunk ->
                chunk.map { (label, subUrl) -> async { localSubtitle(label, subUrl) } }.awaitAll()
            }
        }.filterNotNull()

        return Resolved(links, subtitles)
    }

    /**
     * CloudStream guesses the subtitle mime type from the url extension
     * (`vtt` -> text/vtt) and ExoPlayer reads file uris natively, so captions
     * are stored as local `.vtt` files instead of going through the decoder.
     */
    private suspend fun localSubtitle(label: String, url: String): Pair<String, String>? {
        subtitleFileCache[url]?.let { return label to it }
        val text = runCatching { app.get(url, headers = mediaHeaders).text }.getOrNull() ?: return null
        if (!text.trimStart('\uFEFF').trimStart().startsWith("WEBVTT")) return null
        val local = cacheSubtitle(url, text) ?: return null
        subtitleFileCache[url] = local
        return label to local
    }

    private fun cacheSubtitle(url: String, text: String): String? = runCatching {
        // the asset token is unique per caption file, so names never collide
        val key = url.substringAfterLast('/').replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)
        val file = java.io.File(System.getProperty("java.io.tmpdir"), "koto_sub_$key.vtt")
        if (!file.exists() || file.length() == 0L) file.writeText(text, Charsets.UTF_8)
        file.toURI().toString()
    }.getOrNull()

    /** Bikini 4 Multi: PNG-XOR-A5 segments, proxied through the local decoder. */
    private suspend fun resolveBikini4(path: String): Resolved {
        val root = getJson("$MEDIA_HOST/source4/$path", mediaHeaders) ?: return Resolved()
        val master = root.str("url")?.let { absoluteMedia(it) } ?: return Resolved()
        val masterText = runCatching { app.get(master, headers = mediaHeaders).text }.getOrNull() ?: ""
        if (!masterText.contains("#EXTM3U")) return Resolved()
        val proxied = BikiniProxyServer.proxify(master, "play.m3u8")
        return Resolved(listOf(OutLink("Bikini 4 Multi", proxied, maxHeight(masterText))))
    }

    // ------------------------------------------------------------------ helpers

    private fun encodeData(
        type: String,
        id: Int,
        season: Int,
        episode: Int,
        imdb: String,
        title: String,
        year: String
    ): String = "bikiniflix|$type|$id|$season|$episode|$imdb|" +
        "${URLEncoder.encode(title, "UTF-8")}|${URLEncoder.encode(year, "UTF-8")}"

    private fun absoluteMedia(url: String): String =
        if (url.startsWith("http")) url else MEDIA_HOST + url

    private fun maxHeight(master: String): Int =
        Regex("""RESOLUTION=\d+x(\d+)""").findAll(master)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: Qualities.Unknown.value

    private fun languageName(code: String): String {
        val display = runCatching { Locale.forLanguageTag(code).displayLanguage }.getOrNull()
        return display?.takeIf { it.isNotBlank() && !it.equals(code, true) } ?: code.uppercase()
    }

    private suspend fun getJson(url: String, headers: Map<String, String>): JsonObject? =
        runCatching {
            JsonParser.parseString(app.get(url, headers = headers).text).asJsonObject
        }.getOrNull()

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull }?.asString?.ifBlank { null }

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asInt

    private fun JsonObject.doubleOrNull(key: String): Double? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asDouble

    private fun JsonObject.bool(key: String): Boolean =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asBoolean ?: false

    companion object {
        private const val MEDIA_HOST = "https://media.bikiniflix.xyz"
        private const val TMDB_IMAGE = "https://image.tmdb.org/t/p/w500"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
