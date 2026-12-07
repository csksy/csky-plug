package com.laddu100

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.Score
import java.util.concurrent.ConcurrentHashMap

class MiruroProvider : MainAPI() {

    override var mainUrl = MiruroApi.DEFAULT_DOMAIN
    override var name = "Miruro"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    private data class CursorState(val next: String?)

    private val cursors = ConcurrentHashMap<String, MutableList<CursorState>>()

    private fun cursorFor(section: String, page: Int): String? {
        if (page <= 1) return null
        return synchronized(cursors) {
            cursors[section]?.getOrNull(page - 2)?.next
        }
    }

    private fun storeCursor(section: String, page: Int, next: String?) {
        synchronized(cursors) {
            val list = cursors.getOrPut(section) { mutableListOf() }
            while (list.size < page) list.add(CursorState(null))
            list[page - 1] = CursorState(next)
        }
    }

    private fun searchResponse(anime: MiruroAnime): SearchResponse? {
        val title = anime.title?.display ?: return null
        if (anime.id.isBlank()) return null
        return newAnimeSearchResponse(title, "$mainUrl/anime/${anime.id}", TvType.Anime) {
            posterUrl = anime.cover_url
            year = anime.season_year
            addDubStatus(
                dubExist = (anime.episode_counts?.dub ?: 0) > 0,
                subExist = (anime.episode_counts?.sub ?: 0) > 0
            )
        }
    }

    override val mainPage = mainPageOf(
        "TRENDING" to "Trending",
        "POPULAR" to "Popular",
        "RECENT" to "Recently Updated",
        "TOP" to "Top Rated",
        "MOVIES" to "Movies"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val section = request.data
        val cursor = cursorFor(section, page)
        val result = when (section) {
            "POPULAR" -> MiruroApi.popular(cursor)
            "RECENT" -> MiruroApi.recent(cursor)
            "TOP" -> MiruroApi.topRated(cursor)
            "MOVIES" -> MiruroApi.movies(cursor)
            else -> MiruroApi.trending()
        }
        storeCursor(section, page, result.next_cursor?.takeIf { result.has_more })
        val home = result.data.mapNotNull { searchResponse(it) }
        return newHomePageResponse(request, home, result.has_more)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val result = MiruroApi.search(query, null)
        return result.data.mapNotNull { searchResponse(it) }
    }

    private fun tvTypeOf(format: String?): TvType = when (format) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA", "ONA", "SPECIAL" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun statusOf(status: String?): ShowStatus? = when (status) {
        "RELEASING" -> ShowStatus.Ongoing
        "FINISHED" -> ShowStatus.Completed
        else -> null
    }

    private fun qualityOf(label: String?): Int {
        val value = label?.lowercase() ?: return Qualities.Unknown.value
        return when {
            value.contains("1080") -> Qualities.P1080.value
            value.contains("720") -> Qualities.P720.value
            value.contains("480") -> Qualities.P480.value
            value.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun providerLabel(raw: String): String = when (raw.lowercase()) {
        "animepahe" -> "AnimePahe"
        "anidb" -> "AniDB"
        "animeschedule" -> "AnimeSchedule"
        "animegg" -> "AnimeGG"
        "kickassanime" -> "KickAssAnime"
        "allmanga" -> "AllManga"
        else -> raw.replaceFirstChar { it.uppercase() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = Regex("""/(?:anime|info)/([A-Za-z0-9_-]{16,})""").find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/').takeIf { it.length >= 16 }
            ?: return null

        val anime = try {
            MiruroApi.detail(id)
        } catch (e: Exception) {
            return null
        }
        val title = anime.title?.display ?: return null

        val episodes = try {
            MiruroApi.episodes(id)
        } catch (e: Exception) {
            emptyList()
        }
        val list = episodes
            .filter { it.episode_number != null }
            .distinctBy { it.episode_number }
            .sortedBy { it.episode_number }
        val episodeItems = list.mapNotNull { ep ->
            val number = ep.episode_number ?: return@mapNotNull null
            newEpisode("$id|$number") {
                this.name = ep.title?.takeIf { it.isNotBlank() } ?: "Episode $number"
                this.episode = number
                this.description = ep.synopsis
                this.posterUrl = ep.thumbnail_url
            }
        }

        val score = anime.average_score?.let { Score.from10((it / 10).toString()) }
        val aniId = anime.external_ids?.anilist?.firstOrNull()?.toIntOrNull()
        val malId = anime.external_ids?.mal?.firstOrNull()?.toIntOrNull()

        return newAnimeLoadResponse(title, url, tvTypeOf(anime.format)) {
            this.posterUrl = anime.cover_url
            this.backgroundPosterUrl = anime.banner_url ?: anime.background_url
            this.logoUrl = anime.logo_url
            this.plot = anime.description
            this.year = anime.season_year
            this.showStatus = statusOf(anime.status)
            this.score = score
            if (aniId != null) addAniListId(aniId)
            if (malId != null) addMalId(malId)
            if (episodeItems.isNotEmpty()) addEpisodes(DubStatus.Subbed, episodeItems)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        if (parts.size < 2) return false
        val id = parts[0]
        val episode = parts[1].toIntOrNull() ?: return false

        val play = try {
            MiruroApi.play(id, episode)
        } catch (e: Exception) {
            return false
        }

        var found = false
        for (track in play.tracks) {
            val trackLabel = when (track.track.lowercase()) {
                "dub" -> "Dub"
                "raw" -> "Raw"
                "sub" -> "Sub"
                "ssub" -> "Soft Sub"
                else -> track.track.replaceFirstChar { it.uppercase() }
            }
            for (provider in track.providers) {
                val providerName = providerLabel(provider.provider)
                for (subtitle in provider.subtitles) {
                    val url = subtitle.url?.takeIf { it.isNotBlank() } ?: continue
                    subtitleCallback(
                        SubtitleFile(
                            subtitle.label?.takeIf { it.isNotBlank() }
                                ?: subtitle.language?.takeIf { it.isNotBlank() }
                                ?: "English",
                            url
                        )
                    )
                }
                for (server in provider.servers) {
                    val serverHeaders = (server.headers ?: emptyMap()).toMutableMap()
                    serverHeaders.putIfAbsent("Referer", "$mainUrl/")
                    serverHeaders.putIfAbsent("User-Agent", MiruroApi.USER_AGENT)

                    for (stream in server.streams) {
                        val url = stream.url?.takeIf { it.isNotBlank() } ?: continue
                        val quality = stream.quality?.takeIf { it.isNotBlank() }
                        val linkName = "$providerName $trackLabel${quality?.let { " $it" } ?: ""}"
                        val isHls = stream.format.equals("hls", true) || url.contains(".m3u8", true)
                        callback(
                            newExtractorLink(
                                source = name,
                                name = linkName,
                                url = url,
                                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                this.quality = qualityOf(quality)
                                this.headers = serverHeaders
                            }
                        )
                        found = true
                    }

                    val embed = server.embed?.url?.takeIf { it.isNotBlank() } ?: continue
                    try {
                        when {
                            embed.contains("megaplay", true) ->
                                MiruroMegaPlay().getUrl(embed, serverHeaders["Referer"], subtitleCallback, callback)
                            embed.contains("vidwish", true) ->
                                MiruroVidWish().getUrl(embed, serverHeaders["Referer"], subtitleCallback, callback)
                            else -> loadExtractor(embed, serverHeaders["Referer"], subtitleCallback, callback)
                        }
                        found = true
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return found
    }
}
