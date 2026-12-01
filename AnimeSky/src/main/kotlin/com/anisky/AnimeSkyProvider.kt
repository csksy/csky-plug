package com.anisky

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import android.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * animesky.app - WordPress/torofilm multi-dub anime site.
 * Catalog: series & movies archives plus per-language category feeds; every
 * series page lists its seasons and the season ajax endpoint
 * (?action=action_select_season&season=N&post=ID) returns the episode grid.
 */
class AnimeSkyProvider : MainAPI() {

    override var mainUrl = AnimeSkySources.SITE
    override var name = "AnimeSky"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "/series/" to "All Series",
        "/movies/" to "All Movies",
        "/category/hindi/" to "Hindi Dub",
        "/category/tamil/" to "Tamil Dub",
        "/category/telugu/" to "Telugu Dub",
        "/category/malayalam/" to "Malayalam Dub",
        "/category/kannada/" to "Kannada Dub",
        "/category/english/" to "English Dub",
    )

    companion object {
        private const val PER_PAGE = 12
    }

    // ------------------------------------------------------------------ html fetch

    private suspend fun docOf(url: String, referer: String? = mainUrl): Document? {
        val html = AnimeSkySources.fetch(url, referer) ?: return null
        return Jsoup.parse(html)
    }

    // ------------------------------------------------------------------ catalog cards

    private fun Element?.posterOf(): String? {
        val img = this?.selectFirst("img") ?: return null
        val url = listOf("data-src", "data-lazy-src", "src").firstNotNullOfOrNull { img.attr(it).takeIf { a -> a.isNotBlank() && !a.startsWith("data:") } }
            ?: return null
        return if (url.startsWith("//")) "https:$url" else url
    }

    private fun cardToSearch(card: Element): SearchResponse? {
        val href = card.selectFirst("a[href]")?.absUrlOr(href0(card)) ?: return null
        val link = href.substringBefore('#')
        if (!link.contains("/series/") && !link.contains("/movies/")) return null
        val title = card.selectFirst("h3")?.text()?.trim().orEmpty().ifBlank { return null }
        val isMovie = link.contains("/movies/") || "type-movies" in card.className()
        val poster = card.posterOf()
        return newAnimeSearchResponse(title, link, if (isMovie) TvType.AnimeMovie else TvType.Anime) {
            this.posterUrl = poster
        }
    }

    private fun href0(card: Element): String = card.selectFirst("a[href]")?.attr("href").orEmpty()

    private fun Element.absUrlOr(fallback: String): String {
        val raw = attr("href").takeIf { it.isNotBlank() } ?: fallback
        return when {
            raw.startsWith("http") -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "$mainUrl$raw"
            else -> raw
        }
    }

    private fun Document.cards(): List<SearchResponse> =
        select("li.movie-wrapper").mapNotNull { cardToSearch(it) }.ifEmpty {
            select("article").mapNotNull { cardToSearch(it) }
        }

    // ------------------------------------------------------------------ home + search

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val suffix = if (page > 1) "page/$page/" else ""
        val doc = docOf("$mainUrl${request.data}$suffix") ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val items = doc.cards()
        return newHomePageResponse(request.name, items, hasNext = items.size >= PER_PAGE)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val doc = docOf("$mainUrl/?s=${java.net.URLEncoder.encode(query, "UTF-8")}") ?: return emptyList()
        return doc.cards()
    }

    // ------------------------------------------------------------------ episodes

    private class EpEntry(val season: Int, val number: Int, val title: String?, val url: String, val thumb: String?)

    private fun parseEpisodeItems(container: Element?, fallbackSeason: Int): List<EpEntry> {
        if (container == null) return emptyList()
        return container.select("li.tr-episode-item").mapNotNull { li ->
            val link = li.selectFirst("a.tr-episode-link")?.attr("href")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val url = when {
                link.startsWith("http") -> link
                link.startsWith("/") -> "$mainUrl$link"
                else -> "$mainUrl/$link"
            }.substringBefore('#')
            val epTitle = li.selectFirst(".tr-episode-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            val epNumSpan = li.selectFirst(".tr-episode-number")?.text()
                ?.let { Regex("""EP\s*(\d+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull() }
            // slug carries the authoritative season/episode pair: <slug>-<season>x<episode>
            val slugMatch = Regex("""-(\d+)x(\d+)/?$""").find(url.trimEnd('/'))
            val season = slugMatch?.groupValues?.get(1)?.toIntOrNull() ?: fallbackSeason
            val number = slugMatch?.groupValues?.get(2)?.toIntOrNull() ?: epNumSpan ?: return@mapNotNull null
            val thumb = li.posterOf()
            EpEntry(season, number, epTitle, url, thumb)
        }
    }

    private class SeasonEntry(val postId: String, val number: Int, val label: String)

    private fun parseSeasons(doc: Document): Pair<List<SeasonEntry>, Int> {
        val seasons = doc.select(".season-btn").mapNotNull { btn ->
            val postId = btn.attr("data-post").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val number = btn.attr("data-season").toIntOrNull() ?: return@mapNotNull null
            val label = btn.selectFirst(".season-label")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: "Season $number"
            SeasonEntry(postId, number, label)
        }
        val active = doc.selectFirst(".season-btn.active")?.attr("data-season")?.toIntOrNull()
            ?: seasons.firstOrNull()?.number ?: 1
        return seasons to active
    }

    private suspend fun fetchSeasonEpisodes(season: SeasonEntry): List<EpEntry> =
        runCatching {
            val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php?action=action_select_season&season=${season.number}&post=${season.postId}"
            val body = AnimeSkySources.fetch(ajaxUrl, "$mainUrl/") ?: return emptyList()
            parseEpisodeItems(Jsoup.parse(body).body(), season.number)
        }.getOrDefault(emptyList())

    // ------------------------------------------------------------------ details

    override suspend fun load(url: String): LoadResponse? {
        val clean = url.substringBefore('#').substringBefore('?')
        val isMovie = clean.contains("/movies/")
        val doc = docOf(clean) ?: return null

        val title = doc.selectFirst(".hero-title")?.text()?.trim().orEmpty()
            .ifBlank { doc.title().substringBefore(" - Anime Sky").trim() }
            .ifBlank { return null }
        val poster = doc.selectFirst(".hero-poster")?.posterOf()
            ?: doc.selectFirst(".hero-poster-wrapper")?.posterOf()
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.startsWith("http") }

        val year = doc.select(".hero-badge").mapNotNull { badge ->
            Regex("""\b(\d{4})\b""").find(badge.text())?.groupValues?.get(1)?.toIntOrNull()
        }.firstOrNull()

        if (isMovie) {
            return newMovieLoadResponse(title, clean, TvType.AnimeMovie, clean) {
                this.posterUrl = poster
                this.year = year
            }
        }

        val (seasons, activeSeason) = parseSeasons(doc)
        val pageEpisodes = parseEpisodeItems(doc.selectFirst("#episode_by_temp"), activeSeason)

        val all = coroutineScope {
            if (seasons.isEmpty()) {
                pageEpisodes
            } else {
                val deferred = seasons.filter { it.number != activeSeason }.map { season ->
                    async(Dispatchers.IO) { fetchSeasonEpisodes(season) }
                }
                val others = deferred.awaitAll().flatten()
                (pageEpisodes + others)
                    .distinctBy { it.url }
                    .sortedWith(compareBy({ it.season }, { it.number }))
            }
        }

        val episodes = all.map { ep ->
            newEpisode(ep.url) {
                this.name = ep.title
                this.season = ep.season
                this.episode = ep.number
                this.posterUrl = ep.thumb
            }
        }

        return newAnimeLoadResponse(title, clean, TvType.Anime) {
            this.posterUrl = poster
            this.year = year
            if (episodes.isNotEmpty()) {
                addEpisodes(DubStatus.Subbed, episodes)
                addEpisodes(DubStatus.Dubbed, episodes)
            }
        }
    }

    // ------------------------------------------------------------------ links

    /**
     * Episode/movie page -> two player options:
     *  - ravok.buzz iframe (multi-audio HLS, 240p..1080p)
     *  - multi-lang-plyr.php iframe whose base64 payload maps every language to
     *    an abyssplayer.com slug (direct range MP4s per quality)
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = data.substringBefore('#')
        val html = AnimeSkySources.fetch(pageUrl, mainUrl) ?: return false

        val ravokUrl = Regex("""https?://ravok\.buzz/video/[a-f0-9]+""").find(html)?.value
        val multilang = Regex("""multi-lang-plyr\.php\?data=([^"']+)""").find(html)?.groupValues?.get(1)

        val languages = mutableListOf<Pair<String, String>>() // language -> abyss embed
        if (multilang != null) {
            runCatching {
                // url-encoded standard base64; keep literal '+' intact (URLDecoder would turn it into a space)
                val decoded = java.net.URLDecoder.decode(multilang.replace("+", "%2B"), "UTF-8")
                val b64 = decoded.replace('-', '+').replace('_', '/')
                val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                val json = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
                val arr = JSONArray(json)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val language = obj.optString("language").trim()
                    val link = obj.optString("link").takeIf { it.startsWith("http") } ?: continue
                    if (language.isNotBlank()) languages.add(language to link)
                }
            }
        }

        val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        var found = false

        coroutineScope {
            val jobs = mutableListOf<kotlinx.coroutines.Deferred<Boolean>>()

            if (ravokUrl != null) {
                jobs.add(async(Dispatchers.IO) {
                    runCatching {
                        AnimeSkySources.emitRavok(ravokUrl, "$mainUrl/", "AnimeSky", seen, callback)
                    }.getOrDefault(false)
                })
            }

            for ((language, link) in languages) {
                jobs.add(async(Dispatchers.IO) {
                    runCatching {
                        AnimeSkySources.emitAbyss(link, language, "$mainUrl/", seen, callback)
                    }.getOrDefault(false)
                })
            }

            found = jobs.awaitAll().any { it }
        }
        return found
    }
}
