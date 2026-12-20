package com.sweetfox

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink

private const val TAG = "SweetFox"
private const val TMDB_IMG = "https://image.tmdb.org/t/p/w500"
private const val TMDB_STILL = "https://image.tmdb.org/t/p/w300"
private const val PUNKFLIX = "https://punkflix.net"

internal const val UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

internal fun siteHeaders(referer: String): Map<String, String> = mapOf(
    "User-Agent" to UA,
    "Accept" to "application/json, text/plain, */*",
    "Referer" to referer,
    "Origin" to "https://sweetfox.st"
)

class SweetFoxProvider : MainAPI() {
    override var mainUrl = "https://sweetfox.st"
    override var name = "SweetFox"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie
    )

    override val mainPage = mainPageOf(
        "multi|$mainUrl/tmdb/trending/all/day?language=en-US" to "Trending",
        "movie|$mainUrl/tmdb/movie/popular?language=en-US" to "Popular Movies",
        "tv|$mainUrl/tmdb/tv/popular?language=en-US" to "Popular TV Shows",
        "movie|$mainUrl/tmdb/movie/now_playing?language=en-US" to "In Cinemas",
        "tv|$mainUrl/tmdb/tv/on_the_air?language=en-US" to "Airing Now",
        "movie|$mainUrl/tmdb/movie/top_rated?language=en-US" to "Top Rated"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val kind = request.data.substringBefore('|')
        val url = request.data.substringAfter('|')
        val root = getJson("$url&page=$page") ?: return newHomePageResponse(request.name, emptyList())
        val items = parseResults(root.getAsJsonArray("results"), kind)
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val root = getJson("$mainUrl/tmdb/search/multi?language=en-US&query=$encoded&include_adult=false&page=1")
            ?: return emptyList()
        return parseResults(root.getAsJsonArray("results"), "multi")
    }

    private fun parseResults(array: com.google.gson.JsonArray?, fallbackKind: String): List<SearchResponse> =
        array?.mapNotNull { element ->
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = item.intOrNull("id") ?: return@mapNotNull null
            val kind = item.str("media_type") ?: fallbackKind
            if (kind != "movie" && kind != "tv") return@mapNotNull null
            val title = item.str("title") ?: item.str("name") ?: return@mapNotNull null
            val isAnimation = item.getAsJsonArray("genre_ids")
                ?.any { it.isJsonPrimitive && it.asInt == 16 } == true
            val tvType = when {
                kind == "tv" && isAnimation -> TvType.Anime
                kind == "tv" -> TvType.TvSeries
                isAnimation -> TvType.AnimeMovie
                else -> TvType.Movie
            }
            newAnimeSearchResponse(title, "$mainUrl/$kind/$id", tvType) {
                this.posterUrl = item.str("poster_path")?.let { TMDB_IMG + it }
                this.year = (item.str("release_date") ?: item.str("first_air_date"))?.take(4)?.toIntOrNull()
            }
        } ?: emptyList()

    override suspend fun load(url: String): LoadResponse? {
        val match = Regex("""/(movie|tv)/(\d+)""").find(url) ?: return null
        val kind = match.groupValues[1]
        val id = match.groupValues[2]
        val root = getJson("$mainUrl/tmdb/$kind/$id?language=en-US") ?: return null
        val title = root.str("title") ?: root.str("name") ?: return null
        val poster = root.str("poster_path")?.let { TMDB_IMG + it }
        val plot = root.str("overview")
        val genres = root.getAsJsonArray("genres")
            ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject?.str("name") }
            ?: emptyList()
        val score = root.doubleOrNull("vote_average")?.let { Score.from10(it) }

        if (kind == "movie") {
            return newMovieLoadResponse(title, url, TvType.Movie, "sf|movie|$id") {
                this.posterUrl = poster
                this.plot = plot
                this.tags = genres
                this.score = score
                this.year = root.str("release_date")?.take(4)?.toIntOrNull()
                this.duration = root.intOrNull("runtime")
            }
        }

        val episodes = mutableListOf<Episode>()
        root.getAsJsonArray("seasons")?.forEach { element ->
            val season = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val seasonNumber = season.intOrNull("season_number") ?: return@forEach
            if (seasonNumber <= 0) return@forEach
            val seasonRoot = getJson("$mainUrl/tmdb/tv/$id/season/$seasonNumber?language=en-US") ?: return@forEach
            seasonRoot.getAsJsonArray("episodes")?.forEach { epElement ->
                val ep = epElement.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                val epNumber = ep.intOrNull("episode_number") ?: return@forEach
                episodes.add(newEpisode("sf|tv|$id|$seasonNumber|$epNumber") {
                    this.season = seasonNumber
                    this.episode = epNumber
                    this.name = ep.str("name")
                    this.posterUrl = ep.str("still_path")?.let { TMDB_STILL + it }
                    this.description = ep.str("overview")
                    this.runTime = ep.intOrNull("runtime")
                })
            }
        }
        if (episodes.isEmpty()) return null
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = genres
            this.score = score
            this.year = root.str("first_air_date")?.take(4)?.toIntOrNull()
            this.showStatus = when (root.str("status")) {
                "Returning Series" -> ShowStatus.Ongoing
                "Ended", "Canceled" -> ShowStatus.Completed
                else -> null
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.substringAfter("sf|").split("|")
        val kind = parts.getOrNull(0) ?: return false
        val id = parts.getOrNull(1) ?: return false
        val sourceUrl = if (kind == "tv") "$PUNKFLIX/tv/$id.json" else "$PUNKFLIX/movie/$id.json"

        val body = try {
            app.get(
                sourceUrl,
                headers = mapOf("User-Agent" to UA, "Accept" to "*/*", "Referer" to "$mainUrl/"),
                interceptor = CloudflareKiller(),
                timeout = 60L
            ).text
        } catch (e: Exception) {
            Log.d(TAG, "punkflix: ${e.message}")
            return false
        }
        return parsePunkflix(body, subtitleCallback, callback)
    }

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.ifBlank { null }

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }

    private fun JsonObject.doubleOrNull(key: String): Double? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asDouble }.getOrNull() }

    private suspend fun getJson(url: String): JsonObject? = try {
        JsonParser.parseString(app.get(url, headers = siteHeaders("$mainUrl/")).text).asJsonObject
    } catch (e: Exception) {
        Log.d(TAG, "json: ${e.message}")
        null
    }
}

internal suspend fun parsePunkflix(
    body: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val root = try {
        JsonParser.parseString(body).asJsonObject
    } catch (e: Exception) {
        return false
    }
    var emitted = false

    val stream = root.get("stream")?.takeIf { it.isJsonObject }?.asJsonObject
    val streamUrl = listOf("hls", "original", "remux")
        .firstNotNullOfOrNull { key -> stream?.get(key)?.takeIf { !it.isJsonNull }?.asString?.ifBlank { null } }
    if (streamUrl != null) {
        val isHls = streamUrl.contains(".m3u8")
        val audios = root.getAsJsonArray("audio")
            ?.mapNotNull { it.takeIf { x -> x.isJsonObject }?.asJsonObject?.get("language")?.takeIf { l -> !l.isJsonNull }?.asString }
            ?.distinct()
            ?.joinToString(", ")
        callback.invoke(
            newExtractorLink(
                "SweetFox",
                if (audios.isNullOrBlank()) "PunkFlix" else "PunkFlix · $audios",
                streamUrl,
                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://punkflix.net/"
                this.headers = mapOf("User-Agent" to UA, "Referer" to "https://punkflix.net/")
                this.quality = Qualities.Unknown.value
            }
        )
        emitted = true
    }

    root.getAsJsonArray("subtitles")?.forEach { element ->
        val sub = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
        val url = sub.get("url")?.takeIf { !it.isJsonNull }?.asString ?: return@forEach
        val label = sub.get("title")?.takeIf { !it.isJsonNull }?.asString
            ?: sub.get("language")?.takeIf { !it.isJsonNull }?.asString
            ?: "Subtitle"
        subtitleCallback.invoke(
            newSubtitleFile(label, url) {
                this.headers = mapOf("User-Agent" to UA, "Referer" to "https://punkflix.net/")
            }
        )
    }

    return emitted
}
