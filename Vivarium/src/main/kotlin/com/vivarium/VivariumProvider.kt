package com.vivarium

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class VivariumProvider : MainAPI() {

    companion object {
        var context: android.content.Context? = null
    }

    override var mainUrl = "https://vivarium.st"
    override var name = "Vivarium"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private val tmdb = VivariumMeta.TMDB

    override val mainPage = mainPageOf(
        "trending/all/day" to "Trending Today",
        "trending/all/week" to "Trending This Week",
        "discover/movie?sort_by=popularity.desc&vote_count.gte=50" to "Popular Movies",
        "discover/tv?sort_by=popularity.desc&vote_count.gte=50" to "Popular Series",
        "discover/tv?with_genres=16&with_origin_country=JP&sort_by=popularity.desc&vote_count.gte=20" to "Anime",
        "tv/airing_today" to "Airing Today",
        "movie/now_playing" to "In Theaters",
    )

    // --------------------------------------------------------------- meta

    private fun tmdbGet(path: String): JSONObject? {
        val url = if (path.startsWith("http")) path else "$tmdb/tmdb/$path"
        return try {
            val res = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to VivariumMeta.UA,
                    "Accept" to "*/*",
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl,
                ),
                timeout = 20L,
            )
            JSONObject(res.text)
        } catch (e: Exception) {
            null
        }
    }

    private fun JSONArray?.objs(): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        if (this == null) return out
        for (i in 0 until length()) out.add(optJSONObject(i) ?: continue)
        return out
    }

    private fun JSONObject.title(): String =
        optString("title").ifBlank { optString("name") }

    private fun JSONObject.posterUrl(): String? {
        val p = optString("poster_path")
        if (p.isBlank()) return null
        return "$tmdb/img/w500$p"
    }

    private fun JSONObject.backdropUrl(): String? {
        val p = optString("backdrop_path")
        if (p.isBlank()) return null
        return "$tmdb/img/w780$p"
    }

    private fun JSONObject.isAnimeItem(): Boolean {
        val genres = optJSONArray("genre_ids") ?: return false
        for (i in 0 until genres.length()) {
            if (genres.optInt(i) == 16 && optString("original_language") == "ja") return true
        }
        return false
    }

    private fun JSONObject.toSearch(): SearchResponse? {
        val id = optInt("id")
        if (id <= 0) return null
        val mediaType = optString("media_type")
        val isMovie = mediaType == "movie" || (mediaType.isBlank() && has("title"))
        val t = title()
        if (t.isBlank()) return null
        val url = if (isMovie) "$mainUrl/m/$id" else "$mainUrl/s/$id"
        val type = when {
            !isMovie && isAnimeItem() -> TvType.Anime
            isMovie -> TvType.Movie
            else -> TvType.TvSeries
        }
        return newMovieSearchResponse(t, url, type) {
            this.posterUrl = this@toSearch.posterUrl()
        }
    }

    // --------------------------------------------------------------- home

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val sep = if ('?' in request.data) "&" else "?"
        val data = tmdbGet("${request.data}${sep}page=$page") ?: return null
        val items = data.optJSONArray("results").objs().mapNotNull { it.toSearch() }
        if (items.isEmpty()) return null
        return newHomePageResponse(request.name, items, page < data.optInt("total_pages", 1))
    }

    // --------------------------------------------------------------- search

    override suspend fun search(query: String): List<SearchResponse>? {
        val q = URLEncoder.encode(query, "UTF-8")
        val data = tmdbGet("search/multi?query=$q&include_adult=false") ?: return null
        return data.optJSONArray("results").objs()
            .filter { it.optString("media_type") in setOf("movie", "tv") }
            .mapNotNull { it.toSearch() }
    }

    // --------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse? {
        val isMovie = url.contains("/m/")
        val id = url.substringAfterLast('/').substringBefore('?').toIntOrNull() ?: return null
        val season = url.getParam("s")?.toIntOrNull()
        val episode = url.getParam("e")?.toIntOrNull()

        val details = tmdbGet(if (isMovie) "movie/$id" else "tv/$id") ?: return null
        val title = details.title()
        if (title.isBlank()) return null

        val poster = details.posterUrl()
        val backdrop = details.backdropUrl()
        val year = (optYear(details, "release_date") ?: optYear(details, "first_air_date")) ?: 0
        val runtime = details.optInt("runtime").takeIf { it > 0 }
            ?: details.optJSONArray("episode_run_time")?.optInt(0)?.takeIf { it > 0 }
        val rating = details.optDouble("vote_average").takeIf { it > 0 }?.times(10)?.toInt()
        val genres = details.optJSONArray("genres").objs().map { it.optString("name") }
        val overview = details.optString("overview")
        val isAnime = genres.any { it.equals("Animation", true) } &&
            details.optString("original_language") == "ja"

        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.rating = rating
                this.tags = genres
                this.plot = overview
                this.duration = runtime
            }
        }

        val showUrl = "$mainUrl/s/$id"
        val seasonsCount = details.optInt("number_of_seasons", 1).coerceAtMost(30)
        val seasonNo = season?.takeIf { it in 1..seasonsCount }

        val episodes = mutableListOf<Episode>()
        if (seasonNo != null) {
            appendEpisodes(episodes, id, seasonNo, tmdbGet("tv/$id/season/$seasonNo"))
        } else {
            for (s in 1..seasonsCount) {
                if (!appendEpisodes(episodes, id, s, tmdbGet("tv/$id/season/$s"))) break
            }
        }

        val tvType = if (isAnime) TvType.Anime else TvType.TvSeries
        return newTvSeriesLoadResponse(title, showUrl, tvType, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.rating = rating
            this.tags = genres
            this.plot = overview
            this.showStatus = getStatus(details.optString("status"))
        }
    }

    private fun appendEpisodes(sink: MutableList<Episode>, showId: Int, seasonNo: Int, seasonData: JSONObject?): Boolean {
        val arr = seasonData?.optJSONArray("episodes") ?: return false
        var added = 0
        for (i in 0 until arr.length()) {
            val ep = arr.optJSONObject(i) ?: continue
            val num = ep.optInt("episode_number")
            if (num <= 0) continue
            val epTitle = ep.optString("name").ifBlank { "Episode $num" }
            val epUrl = "$mainUrl/s/$showId?s=$seasonNo&e=$num"
            sink.add(newEpisode(epUrl) {
                this.name = epTitle
                this.season = seasonNo
                this.episode = num
                this.posterUrl = ep.optString("still_path").takeIf { it.isNotBlank() }?.let { "$tmdb/img/w500$it" }
                this.description = ep.optString("overview")
            })
            added++
        }
        return added > 0
    }

    private fun optYear(obj: JSONObject, key: String): Int? =
        obj.optString(key).takeIf { it.length() >= 4 }?.substring(0, 4)?.toIntOrNull()

    private fun getStatus(s: String): ShowStatus? = when (s.lowercase()) {
        "returning series", "in production", "planned" -> ShowStatus.Ongoing
        "ended", "canceled" -> ShowStatus.Completed
        else -> null
    }

    // --------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val isMovie = data.contains("/m/")
        val id = data.substringAfterLast('/').substringBefore('?').toIntOrNull() ?: return false
        val season = data.getParam("s")?.toIntOrNull()
        val episode = data.getParam("e")?.toIntOrNull()

        val streams = VivariumStreams.resolve(context, id, isMovie, season, episode)
            ?: return false

        for (sub in streams.subtitles) {
            val label = sub.label ?: sub.lang ?: "en"
            runCatching {
                subtitleCallback(
                    newSubtitleFile(label, sub.url) {
                        this.headers = mapOf(
                            "User-Agent" to VivariumMeta.UA,
                            "Referer" to "${VivariumMeta.SITE}/",
                        )
                    }
                )
            }
        }

        for (s in streams.links) {
            callback(
                newExtractorLink(
                    source = this.name,
                    name = s.name,
                    url = s.url,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.headers = mapOf(
                        "User-Agent" to VivariumMeta.UA,
                        "Referer" to "${VivariumMeta.SITE}/",
                    )
                    this.quality = s.quality
                }
            )
        }
        return streams.links.isNotEmpty()
    }

    private fun String.getParam(key: String): String? {
        val q = substringAfter('?', "")
        for (pair in q.split('&')) {
            val k = pair.substringBefore('=')
            if (k == key) return pair.substringAfter('=', "")
        }
        return null
    }
}
