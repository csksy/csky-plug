package com.anihosts

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * anihosts.xyz - every anime the site carries, with its real episode names and all
 * three of its servers under each episode: Kage - Multi audio, Edge - Sub & Dub and
 * Megaplay - Subbed. Sub and dub are separated exactly the way the site splits them
 * (the site probes dub per title at play time; the plugin does the same probe while
 * loading, then enforces reality per episode at link time).
 */
class AniHostsProvider : MainAPI() {

    override var mainUrl = AniHostsApi.SITE
    override var name = "AniHosts"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = listOf(
        MainPageData("Latest Releases", "latest"),
        MainPageData("Trending", "trending"),
        MainPageData("Popular", "popular"),
        MainPageData("Top Rated", "score"),
        MainPageData("Newly Added", "newest"),
    )

    // ------------------------------------------------------------------ catalog helpers

    private fun tvTypeOf(format: String): TvType = when (format.uppercase()) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA", "ONA", "SPECIAL", "TV_SHORT" -> TvType.OVA
        else -> TvType.Anime
    }

    /** anicore item -> search response; needs the MAL id for anihosts addressing. */
    private fun itemToSearch(item: JSONObject): SearchResponse? {
        val mal = item.optJSONObject("externalIds")?.optString("mal")
            ?.takeIf { it.isNotBlank() } ?: return null
        val title = item.optString("titleEnglish").ifBlank { item.optString("title") }
            .ifBlank { item.optString("titleNative") }.takeIf { it.isNotBlank() } ?: return null
        val images = item.optJSONObject("images")
        val poster = images?.optString("poster").orEmpty()
            .ifBlank { images?.optString("cover").orEmpty() }
            .ifBlank { images?.optString("banner").orEmpty() }
            .takeIf { it.startsWith("http") }
        val scoreRaw = item.optJSONObject("scores")?.optInt("average", 0) ?: 0
        return newAnimeSearchResponse(title, "/anime/${item.optString("slug")}-$mal", tvTypeOf(item.optString("format"))) {
            posterUrl = poster
            val y = item.optInt("seasonYear", 0)
            if (y > 0) year = y
            if (scoreRaw > 0) score = Score.from10(scoreRaw / 10.0)
        }
    }

    // ------------------------------------------------------------------ home + search

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items: List<SearchResponse> = when (request.data) {
            "latest" -> {
                if (page > 1) emptyList()
                else AniHostsApi.latestReleases().mapNotNull { (slug, card) ->
                    val mal = slug.substringAfterLast('-').takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    newAnimeSearchResponse(
                        card.optString("title"),
                        "/anime/$slug",
                        TvType.Anime
                    ) {
                        posterUrl = card.optString("poster").takeIf { it.startsWith("http") }
                    }
                }
            }
            "trending" -> AniHostsApi.trending().mapNotNull(::itemToSearch)
            "popular" -> AniHostsApi.popular().mapNotNull(::itemToSearch)
            else -> {
                val (list, hasNext) = AniHostsApi.sorted(request.data, page)
                return newHomePageResponse(request.name, list.mapNotNull(::itemToSearch), hasNext = hasNext)
            }
        }
        val hasNext = when (request.data) {
            "latest", "trending", "popular" -> false
            else -> items.isNotEmpty()
        }
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return AniHostsApi.searchCatalog(query).mapNotNull(::itemToSearch)
    }

    // ------------------------------------------------------------------ details + episodes

    /** Strip every url shape CloudStream/library may hand back down to the bare slug. */
    private fun slugOf(url: String): String {
        var s = url.trim()
        if (s.startsWith(mainUrl)) s = s.removePrefix(mainUrl)
        s = s.trim('/')
        if (s.startsWith("anime/")) s = s.removePrefix("anime/")
        return s.substringBefore('?').substringBefore('#').trim('/')
    }

    /**
     * Episode entries: only ids with flag 1 have actual uploads (verified: the 0.5
     * "PV" / recap entries and whole OAD seasons carry flag 0 and 404 on every
     * server). ids = "{season_mal}:{ep}:{flag}" and the season mal id is what all
     * three stream servers address.
     */
    private class EpEntry(val mal: String, val ep: String, val title: String?, val number: Double, val thumb: String?, val season: Int)

    private fun parseEpisodes(episodes: JSONArray?, seasonNumber: Int): List<EpEntry> {
        if (episodes == null) return emptyList()
        val out = mutableListOf<EpEntry>()
        for (i in 0 until episodes.length()) {
            val e = episodes.optJSONObject(i) ?: continue
            val parts = e.optString("ids").split(":")
            if (parts.size < 3 || parts[2] != "1") continue
            val mal = parts[0].takeIf { it.isNotBlank() } ?: continue
            val num = e.optDouble("number", -1.0)
            if (num < 0) continue
            val ep = e.optString("slug").ifBlank { num.toString() }
            out.add(
                EpEntry(
                    mal = mal,
                    ep = ep,
                    title = e.optString("title").takeIf { it.isNotBlank() },
                    number = num,
                    thumb = e.optString("thumbnail").takeIf { it.startsWith("http") },
                    season = seasonNumber
                )
            )
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val slug = slugOf(url)
        if (slug.isBlank()) throw ErrorLoadingException("Title not found: $url")

        // season 1 carries the info card (and usually the "complete pack" episode list)
        val first = AniHostsApi.season(slug, 1)
        if (!first.ok || first.info == null) {
            throw ErrorLoadingException(
                AniHostsApi.lastSeasonError?.let { "AniHosts unreachable: $it" }
                    ?: "Title not found on AniHosts ($slug)"
            )
        }
        val info = first.info!!

        val title = info.optString("title").ifBlank { "Anime $slug" }
        val poster = info.optString("image").takeIf { it.startsWith("http") }
        val background = info.optString("bannerImage").ifBlank { info.optString("bannerFallback") }
            .takeIf { it.startsWith("http") }
        val plot = info.optString("description").takeIf { it.isNotBlank() }
        val year = info.optInt("year", 0).takeIf { it > 0 }
        val scoreRaw = info.optDouble("score", 0.0)
        val tags = info.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }
        val showStatus = when (info.optString("status").uppercase()) {
            "RELEASING", "ONGOING" -> ShowStatus.Ongoing
            "FINISHED", "COMPLETED" -> ShowStatus.Completed
            else -> null
        }
        val type = tvTypeOf(info.optString("type").ifBlank { "TV" })

        // every season id is probed (the card's episode counts are unreliable)
        val seasonIds = info.optJSONArray("seasons")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optInt("id", -1) }
                .filter { it > 1 }
        } ?: emptyList()

        val allEpisodes = coroutineScope {
            val extra = seasonIds.map { sid ->
                async(Dispatchers.IO) { runCatching { AniHostsApi.season(slug, sid) }.getOrNull() }
            }.awaitAll()
            val lists = mutableListOf<EpEntry>()
            lists.addAll(parseEpisodes(first.episodes, 1))
            extra.forEachIndexed { idx, res ->
                val sid = seasonIds.getOrNull(idx) ?: return@forEachIndexed
                val result = res ?: return@forEachIndexed
                if (result.ok) lists.addAll(parseEpisodes(result.episodes, sid))
            }
            lists
        }

        if (allEpisodes.isEmpty()) {
            throw ErrorLoadingException("No episodes available on AniHosts for $title")
        }

        // dub probe on the first streamable episode - both servers in parallel,
        // exactly the reality the site's own audio switch checks
        val probe = allEpisodes.first()
        val hasDub = coroutineScope {
            val edge = async(Dispatchers.IO) {
                runCatching { AniHostsSources.edgeExists(probe.mal, probe.ep, "dub") }.getOrDefault(false)
            }
            val mega = async(Dispatchers.IO) {
                runCatching { AniHostsSources.megaplayExists(probe.mal, probe.ep, "dub") }.getOrDefault(false)
            }
            edge.await() || mega.await()
        }

        fun buildList(audio: String): List<Episode> = allEpisodes.map { entry ->
            newEpisode("anihosts|${entry.mal}|${entry.ep}|$audio") {
                this.episode = entry.number.toInt()
                name = entry.title ?: "Episode " +
                    (if (entry.number % 1.0 == 0.0) "${entry.number.toInt()}" else "${entry.number}")
                this.season = entry.season
                entry.thumb?.let { posterUrl = it }
            }
        }

        // movies keep the sub/dub separation too - addEpisodes works for every type
        return newAnimeLoadResponse(title, "$mainUrl/anime/$slug", type) {
            this.posterUrl = poster
            this.backgroundPosterUrl = background
            this.plot = plot
            this.year = year
            this.showStatus = showStatus
            if (scoreRaw > 0) score = Score.from10(scoreRaw)
            tags?.let { this.tags = it }
            info.optInt("malId", 0).takeIf { it > 0 }?.let { addMalId(it) }
            info.optInt("anilistId", 0).takeIf { it > 0 }?.let { addAniListId(it) }
            addEpisodes(DubStatus.Subbed, buildList("sub"))
            if (hasDub) addEpisodes(DubStatus.Dubbed, buildList("dub"))
        }
    }

    // ------------------------------------------------------------------ links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // newEpisode runs fixUrl, so the marker may arrive prefixed with the site url
        var clean = data.trim()
        if (clean.startsWith(mainUrl)) clean = clean.removePrefix(mainUrl)
        clean = clean.trimStart('/')
        if (!clean.startsWith("anihosts|")) return false

        val parts = clean.split("|")
        if (parts.size < 4) return false
        val mal = parts[1]
        val episode = parts[2]
        val audio = if (parts[3] == "dub") "dub" else "sub"
        if (mal.isBlank() || episode.isBlank()) return false

        var found = false
        coroutineScope {
            val jobs = listOf(
                async(Dispatchers.IO) {
                    runCatching { AniHostsSources.kage(mal, episode, subtitleCallback, callback) }.getOrDefault(false)
                },
                async(Dispatchers.IO) {
                    runCatching { AniHostsSources.edge(mal, episode, audio, subtitleCallback, callback) }.getOrDefault(false)
                },
                async(Dispatchers.IO) {
                    runCatching { AniHostsSources.megaplay(mal, episode, audio, subtitleCallback, callback) }.getOrDefault(false)
                }
            )
            jobs.forEach { job -> found = job.await() || found }
        }
        return found
    }
}
