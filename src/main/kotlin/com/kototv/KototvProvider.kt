// KototvAnime Stremio Plugin
// Reverse-engineered from kototv.to
// Features: SUB/DUB separation, multiple sources, episode titles, subtitles

package com.ktv.provider

import com.stremio.addon.sdk.*
import com.stremio.addon.sdk.model.*
import java.net.URI
import jsoup.Jsoup
import jsoup.select.Elements
import kotlin.math.ceil

const val BASE_URL = "https://kototv.to"
const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

data class EpisodeVal(
    val season: Int = 1,
    val episode: Int = 0,
    val title: String? = null,
    val sub: Boolean = false,
    val dub: Boolean = false
)

data class ServerEntry(
    val linkId: String,
    val serverName: String
)

// ----------------------------------------------------------------
// Helper functions
// ----------------------------------------------------------------

fun fetchHtml(url: String, referer: String = BASE_URL): String {
    return Jsoup.connect(url)
        .userAgent(UA)
        .referrer(referer)
        .timeout(30000)
        .get()
        .html()
}

fun fetchDoc(url: String, referer: String = BASE_URL): org.jsoup.nodes.Document {
    return Jsoup.connect(url)
        .userAgent(UA)
        .referrer(referer)
        .timeout(30000)
        .get()
}

// ----------------------------------------------------------------
// Card parsing - from homepage/catalog
// ----------------------------------------------------------------

data class AnimeCard(
    val slug: String,
    val href: String,
    val title: String,
    val year: Int?,
    val poster: String?,
    val genres: List<String>?,
    val type: String, // "SHOW" or "MOVIE"
    val category: String?,
    val meta: String?
)

// Parse anime cards from homepage/section
fun parseAnimeCards(html: String): List<AnimeCard> {
    val doc = Jsoup.parse(html)
    val cards = mutableListOf<AnimeCard>()
    
    // Find cards with slug and href pattern
    val cardElements = doc.select("[data-jp],[href*='/anime/']")
    
    for (el in cardElements) {
        val href = el.attr("href")
        if (!href.startsWith("/anime/")) continue
        
        val titleEl = el.selectFirst(".title")
        val title = titleEl?.text() ?: el.attr("title") ?: href.split("/").lastOrNull() ?: null
        if (title == null) continue
        
        val slug = href.substringAfter("/anime/").split("/").firstOrNull() ?: null
        if (slug == null) continue
        
        val yearRaw = el.select(".meta .date").text()
        val year = yearRaw.let { r ->
            r.replace("EP", "").replace("Eps", "").trim().toIntOrNull()
        }
        
        val poster = el.selectFirst("img")?.attr("src")
        
        val genresEl = el.select(".genres")
        val genres = if (genresEl.isNotEmpty()) {
            genresEl.text().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        } else null
        
        val cardType = if (el.hasClass("movie") || el.attr("type") == "MOVIE") "MOVIE" else "SHOW"
        
        val metaEl = el.selectFirst(".synopsis")
        val meta = metaEl?.text().substringBefore("...").take(200)
        
        cards.add(AnimeCard(
            slug = slug,
            href = href,
            title = title,
            year = year,
            poster = poster,
            genres = genres,
            type = cardType,
            category = null,
            meta = meta
        ))
    }
    
    return cards
}

// ----------------------------------------------------------------
// Show/Meta parsing
// ----------------------------------------------------------------

data class ShowMeta(
    val title: String,
    val year: Int?,
    val poster: String?,
    val synopsis: String?,
    val genres: List<String>?,
    val episodeRefs: List<EpisodeVal>,
    val totalEpisodes: Int?,
    val subEpisodes: Int,
    val dubEpisodes: Int
)

fun parseShowMeta(html: String): ShowMeta {
    val doc = Jsoup.parse(html)
    val info = mutableMapOf<String, Any>()
    
    // Title
    val titleEl = doc.selectFirst(".title-page h1")
    val title = titleEl?.text() ?: "Unknown"
    
    // Year
    val yearEl = doc.selectFirst(".meta .year")
    val year = yearEl?.text()?.replace("Year:", "").trim().toIntOrNull()
    
    // Poster
    val posterEl = doc.selectFirst(".poster img")
    val poster = posterEl?.attr("src")
    
    // Synopsis
    val synopsisEl = doc.selectFirst(".synopsis")
    val synopsis = synopsisEl?.text()?.take(500)
    
    // Genres
    val genresEl = doc.select(".genres a")
    val genres = if (genresEl.isNotEmpty()) {
        genresEl.map { it.text() }.toList()
    } else emptyList()
    
    // Episode references - parse from the episode list
    val episodeRefs = mutableListOf<EpisodeVal>()
    val episodeLinks = doc.select("a[href*='/episode/'], a[href*='/ep-']")
    
    // First, try to get data-sub and data-dub attributes from episode buttons
    val subEpisodeLinks = doc.select("a[data-sub='1'], button[data-sub='1']")
    val dubEpisodeLinks = doc.select("a[data-dub='1'], button[data-dub='1']")
    
    // Parse episode numbers from links
    var epNum = 1
    for (el in episodeLinks) {
        val href = el.attr("href")
        val epText = el.text().trim()
        
        // Try to extract episode number from text or href
        val epNumFromText = epText.extractNumbers().lastOrNull()?.toInt() ?: epNum
        epNum = epNumFromText + 1
        
        // Check if this episode has sub/dub markers
        val hasSub = el.attr("data-sub") == "1" || subEpisodeLinks.contains(el)
        val hasDub = el.attr("data-dub") == "1" || dubEpisodeLinks.contains(el)
        
        val epTitle = el.attr("title") ?: null
        
        episodeRefs.add(EpisodeVal(
            season = 1,
            episode = epNumFromText,
            title = epTitle,
            sub = hasSub,
            dub = hasDub
        ))
    }
    
    // If no episode refs found, try to parse from the episode rail
    if (episodeRefs.isEmpty()) {
        // Try to parse season/episode structure
        val seasonElements = doc.select(".season-btn, .ep-btn")
        for (el in seasonElements) {
            val dataSeason = el.attr("data-season")?.toInt() ?: 1
            val dataEpisode = el.attr("data-episode")?.toInt() ?: 0
            val hasSub = el.attr("data-sub") == "1"
            val hasDub = el.attr("data-dub") == "1"
            val epTitle = el.attr("title")
            
            episodeRefs.add(EpisodeVal(
                season = dataSeason,
                episode = dataEpisode,
                title = epTitle,
                sub = hasSub,
                dub = hasDub
            ))
        }
    }
    
    // Count sub and dub episodes
    val subCount = episodeRefs.count { it.sub }
    val dubCount = episodeRefs.count { it.dub }
    
    // Try to get total episodes from the page
    val totalEpEl = doc.selectFirst(".total-episodes, .episode-count")
    val totalEpisodes = totalEpEl?.text()?.extractNumbers().lastOrNull()?.toInt()
        ?: episodeRefs.isNotEmpty() episodeRefs.maxBy { it.episode }?.episode
        ?: null
    
    return ShowMeta(
        title = title,
        year = year,
        poster = poster,
        synopsis = synopsis,
        genres = genres,
        episodeRefs = episodeRefs,
        totalEpisodes = totalEpisodes,
        subEpisodes = subCount,
        dubEpisodes = dubCount
    )
}

// ----------------------------------------------------------------
// Stream parsing - extract sources with sub/dub info
// ----------------------------------------------------------------

data class StreamSource(
    val name: String,
    val url: String,
    val quality: String?,
    val isSub: Boolean,
    val isDub: Boolean,
    val serverName: String
)

fun parseEpisodeSources(html: String, episodeNumber: Int): List<StreamSource> {
    val doc = Jsoup.parse(html)
    val sources = mutableListOf<StreamSource>()
    
    // Find server containers
    val serverContainers = doc.select(".server-item, .source-item, .player-server")
    
    for (container in serverContainers) {
        val serverName = container.selectFirst(".server-name, .server-title")?.text() ?: "Server"
        val isSub = container.attr("data-sub") == "1" || container.hasClass("sub")
        val isDub = container.attr("data-dub") == "1" || container.hasClass("dub")
        
        // Find video sources within this container
        val videoLinks = container.select("a[href], source[src]")
        
        for (link in videoLinks) {
            val url = link.attr("href").takeIf { it.startsWith("http") } 
                ?: link.attr("src").takeIf { it.startsWith("http") }
                ?: null
            
            if (url == null) continue
            
            // Determine quality
            val qualityEl = link.selectFirst(".quality, .resolution, [title*='p']")
            val quality = qualityEl?.text() 
                ?: link.attr("title") 
                ?: "unknown"
            
            // Check for subtitle availability
            val hasSubBtn = link.selectFirst(".sub-btn, [data-sub]") != null
            val hasDubBtn = link.selectFirst(".dub-btn, [data-dub]") != null
            
            sources.add(StreamSource(
                name = "$serverName ${if (isDub) "DUB" else if (isSub) "SUB" else ""}",
                url = url,
                quality = quality.isNotEmpty() ? quality : null,
                isSub = isSub || hasSubBtn,
                isDub = isDub || hasDubBtn,
                serverName = serverName
            ))
        }
    }
    
    // If no sources found from container, try the legacy approach
    if (sources.isEmpty()) {
        // Try embedded player sources
        val playerContainers = doc.select(".embed-player, .player-container")
        for (container in playerContainers) {
            val videoUrl = container.selectFirst("video source, .video-source")?.attr("src")
            val serverName = container.selectFirst(".server-name")?.text() ?: "Player"
            
            if (videoUrl != null) {
                sources.add(StreamSource(
                    name = "$serverName ${if (isDub) "DUB" else if (isSub) "SUB" else ""}",
                    url = videoUrl,
                    quality = null,
                    isSub = false,
                    isDub = false,
                    serverName = serverName
                ))
            }
        }
    }
    
    return sources
}

// ----------------------------------------------------------------
// Search function
// ----------------------------------------------------------------

fun searchAnime(query: String): List<AnimeCard> {
    val html = fetchHtml("$BASE_URL/anime?q=$query")
    return parseAnimeCards(html)
}

// ----------------------------------------------------------------
// Catalog functions
// ----------------------------------------------------------------

fun getTrending(): List<AnimeCard> {
    val html = fetchHtml("$BASE_URL/")
    return parseAnimeCards(html)
}

fun getPopularShows(): List<AnimeCard> {
    val html = fetchHtml("$BASE_URL/anime?status=releasing")
    return parseAnimeCards(html)
}

fun getCompletedShows(): List<AnimeCard> {
    val html = fetchHtml("$BASE_URL/anime?status=finished")
    return parseAnimeCards(html)
}

fun getAllShows(): List<AnimeCard> {
    val html = fetchHtml("$BASE_URL/anime")
    return parseAnimeCards(html)
}

// ----------------------------------------------------------------
// Main Meta handler
// ----------------------------------------------------------------

fun getShowMeta(slug: String): ShowMeta {
    val html = fetchHtml("$BASE_URL/anime/$slug")
    return parseShowMeta(html)
}

// ----------------------------------------------------------------
// Stream handler - get sources for an episode
// ----------------------------------------------------------------

fun getEpisodeSources(
    slug: String,
    season: Int,
    episode: Int,
    audioType: String = "sub"  // "sub" or "dub"
): List<StreamSource> {
    // Navigate to the episode page
    val episodeUrl = "$BASE_URL/anime/$slug/season-$season/episode-$episode"
    val html = fetchHtml(episodeUrl)
    
    // Parse sources
    return parseEpisodeSources(html, episode)
}

// ----------------------------------------------------------------
// Legacy/backup stream resolution
// ----------------------------------------------------------------

fun getLegacySources(episodeUrl: String): List<StreamSource> {
    val html = fetchHtml(episodeUrl)
    return parseEpisodeSources(html, 1)
}

// ----------------------------------------------------------------
// Utility extensions
// ----------------------------------------------------------------

fun String.extractNumbers(): List<Int> {
    return this.filter { it.isDigit() }.joinToString("").split("").map { it.toIntOrNull() }.filter { it != null }.map { it!! }
}