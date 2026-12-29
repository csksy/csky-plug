package com.omoiko

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

class OmoikoProvider : MainAPI() {
    override var mainUrl = OMOIKO_BASE
    override var name = "Omoiko"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val instantLinkLoading = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
        TvType.Movie,
        TvType.TvSeries
    )

    override val mainPage = mainPageOf(
        "trending" to "Trending",
        "season" to "This Season",
        "top" to "Top Rated",
        "latestDub" to "Latest Dub",
        "latest" to "Latest Added"
    )

    private fun tvTypeOf(format: String?): TvType = when (format?.uppercase()) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA" -> TvType.OVA
        "TV", "TV_SHORT", "ONA" -> TvType.Anime
        else -> TvType.Anime
    }

    private fun OmoikoMedia.toSearchResponse(): SearchResponse? {
        val code = id?.takeIf { it.isNotBlank() } ?: return null
        val titleText = title?.english?.takeIf { it.isNotBlank() }
            ?: title?.romaji?.takeIf { it.isNotBlank() } ?: return null
        return newAnimeSearchResponse(titleText, "$mainUrl/title/$code", tvTypeOf(format)) {
            this.posterUrl = omoikoImage(coverImage?.extraLarge ?: coverImage?.large)
            this.year = seasonYear
            this.score = averageScore?.let { Score.from10(it.toFloat() / 10f) }
        }
    }

    private fun payload(code: String, ep: Int): String = "omoiko|$code|$ep"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return null
        val home = OmoikoApi.home() ?: return null
        val items = when (request.data) {
            "trending" -> home.trending?.media.orEmpty().mapNotNull { it.toSearchResponse() }
            "season" -> home.season?.media.orEmpty().mapNotNull { it.toSearchResponse() }
            "top" -> home.top?.media.orEmpty().mapNotNull { it.toSearchResponse() }
            "latestDub" -> home.latestDub.orEmpty().mapNotNull { it.media?.toSearchResponse() }
            else -> home.latest.orEmpty().mapNotNull { it.media?.toSearchResponse() }
        }
        if (items.isEmpty()) return null
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        return OmoikoApi.search(query).mapNotNull { item ->
            val code = item.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val titleText = item.title?.english?.takeIf { it.isNotBlank() }
                ?: item.title?.romaji?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newAnimeSearchResponse(titleText, "$mainUrl/title/$code", tvTypeOf(item.format)) {
                this.posterUrl = omoikoImage(item.cover)
                this.year = item.year
            }
        }
    }

    private fun codeOf(url: String): String? =
        Regex("/title/([0-9a-z]{6})").find(url)?.groupValues?.get(1)
            ?: url.substringAfter("omoiko|").substringBefore("|").takeIf { it.matches(Regex("[0-9a-z]{6}")) }

    override suspend fun load(url: String): LoadResponse? {
        val code = codeOf(url) ?: return null
        val detail = OmoikoApi.detail(code) ?: return null
        val title = detail.title?.english?.takeIf { it.isNotBlank() }
            ?: detail.title?.romaji?.takeIf { it.isNotBlank() } ?: return null
        val poster = omoikoImage(detail.coverImage?.extraLarge ?: detail.coverImage?.large)
        val backdrop = omoikoImage(detail.bannerImage)
        val plot = detail.description?.replace(Regex("<[^>]+>"), "")?.trim()
        val year = detail.seasonYear
        val score = detail.averageScore?.let { Score.from10(it.toFloat() / 10f) }
        val tags = detail.genres.orEmpty()
        val recommendations = detail.recommendations?.nodes.orEmpty().mapNotNull { it.toSearchResponse() }.take(12)

        val eps = detail.az?.episodes.orEmpty()
        if (eps.isEmpty()) return null

        if (detail.format?.uppercase() == "MOVIE") {
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, payload(code, 1)) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.score = score
                this.tags = tags
                this.recommendations = recommendations
                this.duration = detail.duration?.takeIf { it > 0 }
            }
        }

        val episodes = eps.entries.mapNotNull { (numText, meta) ->
            val num = numText.toIntOrNull() ?: return@mapNotNull null
            newEpisode(payload(code, num)) {
                this.season = 1
                this.episode = num
                this.name = meta.title?.get("en")?.takeIf { it.isNotBlank() }
                this.posterUrl = omoikoImage(meta.image)
            }
        }.sortedBy { it.episode ?: 0 }
        if (episodes.isEmpty()) return null

        return newTvSeriesLoadResponse(title, url, tvTypeOf(detail.format), episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.score = score
            this.tags = tags
            this.recommendations = recommendations
            this.showStatus = when (detail.status?.uppercase()) {
                "RELEASING" -> ShowStatus.Ongoing
                "FINISHED" -> ShowStatus.Completed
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
        val parts = data.split("|")
        if (parts.size < 3 || parts[0] != "omoiko") return false
        val code = parts[1]
        val ep = parts[2].toIntOrNull() ?: return false
        val titleId = OmoikoIds.titleId(code)
        if (titleId <= 0) return false
        val epCode = OmoikoIds.epCode(titleId, ep)
        val referer = "$OMOIKO_BASE/title/$code?ep=$epCode"

        val check = OmoikoApi.check(code, epCode)
        val langs = OmoikoApi.langs(code)
        fun available(lang: String, count: Int?): Boolean {
            val fromCheck = when (lang) {
                "sub" -> check?.sub
                "dub" -> check?.dub
                else -> check?.hard
            }
            if (fromCheck != null) return fromCheck
            val n = when (lang) {
                "sub" -> langs?.sub
                "dub" -> langs?.dub
                else -> langs?.hard
            } ?: count
            return n != null && ep <= n
        }

        val ua = OmoikoGate.userAgent()
        val streamHeaders = mapOf(
            "User-Agent" to ua,
            "Accept" to "*/*",
            "Referer" to referer
        )

        var emitted = false
        val seenSubs = HashSet<String>()
        for (lang in listOf("sub", "dub", "hard")) {
            if (!available(lang, null)) continue
            val stream = OmoikoApi.stream(code, epCode, lang) ?: continue
            val master = stream.url?.takeUnless { it.isBlank() } ?: continue
            val label = when (lang) {
                "dub" -> "Dub"
                "hard" -> "Hardsub"
                else -> "Sub"
            }
            val links = try {
                M3u8Helper.generateM3u8(
                    "Omoiko $label",
                    OmoikoApi.streamUrl(master),
                    referer,
                    headers = streamHeaders
                )
            } catch (_: Exception) {
                listOf(
                    newExtractorLink("Omoiko $label", "Omoiko $label", OmoikoApi.streamUrl(master), ExtractorLinkType.M3U8) {
                        this.referer = referer
                        this.headers = streamHeaders
                    }
                )
            }
            for (link in links) {
                callback.invoke(
                    newExtractorLink(
                        "Omoiko $label",
                        link.name,
                        link.url,
                        link.type
                    ) {
                        this.referer = link.referer
                        this.headers = streamHeaders
                        this.quality = link.quality
                    }
                )
                emitted = true
            }
            if (lang != "hard") {
                for (sub in stream.subtitles.orEmpty()) {
                    val file = sub.file?.takeUnless { it.isBlank() } ?: continue
                    val subLabel = sub.label?.takeUnless { it.isBlank() } ?: continue
                    val url = OmoikoApi.subtitleUrl(file)
                    val key = "$lang|$subLabel"
                    if (!seenSubs.add(key)) continue
                    subtitleCallback.invoke(
                        newSubtitleFile(subLabel, url).apply {
                            this.headers = streamHeaders
                        }
                    )
                }
            }
        }
        return emitted
    }
}
