package com.laddu100.hinatatv

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class HinataTVProvider : MainAPI() {
    override var mainUrl = HinataTVApi.BASE_URL
    override var name = "HinataTV"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "" to "Latest Episodes",
        "sort=TRENDING_DESC" to "Trending Anime",
        "season=FALL&year=2026" to "Popular Fall 2026",
        "sort=POPULARITY_DESC" to "All-Time Popular",
        "sort=SCORE_DESC" to "Top Rated",
        "status=RELEASING" to "Currently Airing",
        "format=MOVIE&sort=TRENDING_DESC" to "Anime Movies"
    )

    private val anilistUrlRegex = Regex("""/(?:anime|watch)/(\d+)""")
    private val resRegex = Regex("""RESOLUTION=\d+x(\d+)""")
    private val genericEpTitleRegex = Regex("""^Episode\s+\d+(?:\.\d+)?$""", RegexOption.IGNORE_CASE)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data.isEmpty()) {
            if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
            val cards = HinataTVApi.getLatestEpisodes()
            return newHomePageResponse(request.name, cards.map { toSearchResponse(it) }, hasNext = false)
        }
        val browsePage = HinataTVApi.browse(request.data, page)
        return newHomePageResponse(
            request.name,
            browsePage.items.map { toSearchResponse(it) },
            hasNext = browsePage.hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        return HinataTVApi.search(query).mapNotNull { item ->
            if (item.id <= 0 || item.title.isBlank()) return@mapNotNull null
            val type = tvTypeOf(item.format)
            newAnimeSearchResponse(item.title, "$mainUrl/anime/${item.id}", type) {
                posterUrl = HinataTVApi.normalizePosterUrl(item.cover)
                item.episodes?.let { epCount ->
                    addDubStatus(dubExist = false, subExist = true, subEpisodes = epCount)
                }
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val anilistId = parseAnilistId(url)
            ?: throw ErrorLoadingException("Invalid HinataTV URL: $url")

        val watchData = coroutineScope {
            val watchDef = async(Dispatchers.IO) { runCatching { HinataTVApi.getWatchInfo(anilistId) }.getOrNull() }
            val availDef = async(Dispatchers.IO) { HinataTVApi.getAvailability(anilistId) }
            val aeDef = async(Dispatchers.IO) { runCatching { HinataTVApi.getAniEmbedInfo(anilistId, 1, "sub") }.getOrNull() }
            val anmxDef = async(Dispatchers.IO) { runCatching { HinataTVApi.getAnmxEpisode(anilistId, 1) }.getOrNull() }

            val watch = watchDef.await() ?: throw ErrorLoadingException("Anime not found on HinataTV ($anilistId)")
            val avail = availDef.await()
            val aeInfo = aeDef.await()
            val anmx = anmxDef.await()

            val malId = aeInfo?.malId ?: runCatching { HinataTVApi.resolveAnimePapaMalId(anilistId, 1) }.getOrNull()
            val apSeriesDef = if (malId != null) {
                async(Dispatchers.IO) { HinataTVApi.getAnimePapaSeries(malId) }
            } else null
            val apMasterDef = if (malId != null && (aeInfo?.dubProviders.isNullOrEmpty())) {
                async(Dispatchers.IO) {
                    val sess = HinataTVApi.createAnimePapaSession(malId, 1) ?: return@async null
                    HinataTVApi.getAnimePapaMasterPlaylist(malId, 1, sess.token)
                }
            } else null

            val apSeries = apSeriesDef?.await()
            val apMaster = apMasterDef?.await()
            Triple(Triple(watch, avail, aeInfo), Triple(anmx, malId, apSeries), apMaster)
        }

        val (watch, avail, aeInfo) = watchData.first
        val (anmx, malId, apSeries) = watchData.second
        val apMaster = watchData.third

        val baseType = tvTypeOf(watch.format)
        val isMovie = baseType == TvType.AnimeMovie

        val metaMax = watch.episodeMetadata.keys.mapNotNull { it.toIntOrNull() }.maxOrNull() ?: 0
        val availMax = avail.maxOrNull() ?: 0
        val apMax = apSeries?.episodes?.maxOfOrNull { it.episodeNum } ?: 0
        var epCount = maxOf(watch.aired ?: 0, metaMax, availMax, apMax)
        if (epCount <= 0 && (isMovie || aeInfo != null || apMaster != null || anmx != null)) {
            epCount = if (isMovie) (watch.total ?: 1).coerceAtLeast(1) else 1
        }
        if (epCount <= 0) {
            throw ErrorLoadingException("No episodes available for ${watch.title}")
        }

        val apHasDub = apMaster?.lines()?.any {
            val t = it.trim()
            !t.startsWith("#") && t.contains("dub.direct.pls", ignoreCase = true)
        } == true
        val apHasSub = apMaster?.lines()?.any {
            val t = it.trim()
            !t.startsWith("#") && t.contains("sub.direct.pls", ignoreCase = true)
        } == true

        val anmxLayout = anmx?.audioLayout?.lowercase().orEmpty()
        val hasDub = (aeInfo?.dubProviders?.isNotEmpty() == true) ||
            apHasDub ||
            anmxLayout == "dub" ||
            anmxLayout == "both"
        val hasSub = (aeInfo?.subProviders?.isNotEmpty() == true) ||
            apHasSub ||
            anmxLayout == "sub" ||
            anmxLayout == "both" ||
            !hasDub

        val title = watch.title.ifBlank { watch.romaji ?: "Anime $anilistId" }
        val poster = HinataTVApi.normalizePosterUrl(watch.cover)
        val banner = HinataTVApi.normalizePosterUrl(watch.banner) ?: poster
        val apTitles = apSeries?.episodes?.associateBy { it.episodeNum }.orEmpty()

        fun buildEpisodes(channel: String): List<Episode> {
            return (1..epCount).map { epNum ->
                val meta = watch.episodeMetadata[epNum.toString()]
                val metaTitle = cleanEpisodeTitle(meta?.title)
                val apTitle = cleanEpisodeTitle(apTitles[epNum]?.title)
                val epName = metaTitle ?: apTitle ?: if (isMovie && epCount == 1) title else "Episode $epNum"
                val epThumb = HinataTVApi.normalizePosterUrl(meta?.thumbnail) ?: banner

                newEpisode("hinatatv|$anilistId|$epNum|$channel|${malId ?: 0}") {
                    this.episode = epNum
                    this.name = epName
                    this.posterUrl = epThumb
                }
            }
        }

        // Promote dubbed movies/OVAs to TvType.Anime so CloudStream shows Sub & Dub selectors
        val finalType = when {
            isMovie && hasDub -> TvType.Anime
            baseType == TvType.OVA && hasDub -> TvType.Anime
            else -> baseType
        }

        return newAnimeLoadResponse(title, "$mainUrl/anime/$anilistId", finalType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = banner
            this.plot = watch.description?.takeIf { it.isNotBlank() }
            this.year = watch.seasonYear
            this.duration = watch.duration
            watch.score?.takeIf { it > 0 }?.let { this.score = Score.from100(it) }
            if (watch.genres.isNotEmpty()) this.tags = watch.genres
            this.showStatus = when (watch.status?.uppercase()) {
                "RELEASING" -> ShowStatus.Ongoing
                "FINISHED" -> ShowStatus.Completed
                else -> null
            }
            addAniListId(anilistId)
            malId?.takeIf { it > 0 }?.let { addMalId(it) }
            if (watch.related.isNotEmpty()) {
                this.recommendations = watch.related.mapNotNull { rel ->
                    val rId = rel.id.takeIf { it > 0 } ?: return@mapNotNull null
                    val rTitle = rel.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    newAnimeSearchResponse(rTitle, "$mainUrl/anime/$rId", tvTypeOf(rel.format)) {
                        this.posterUrl = HinataTVApi.normalizePosterUrl(rel.cover)
                    }
                }
            }
            if (hasSub) addEpisodes(DubStatus.Subbed, buildEpisodes("sub"))
            if (hasDub) addEpisodes(DubStatus.Dubbed, buildEpisodes("dub"))
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = parseEpisodeMarker(data) ?: return false
        val (anilistId, ep, channel, malIdHint) = parts
        val channelLabel = if (channel == "dub") "Dub" else "Sub"

        val subtitleCandidates = Collections.synchronizedList(ArrayList<SubtitleCandidate>())
        val videoFound = ConcurrentHashMap.newKeySet<String>()

        coroutineScope {
            // 1. AnimePapa source
            val apJob = async(Dispatchers.IO) {
                runCatching {
                    val malId = malIdHint ?: HinataTVApi.resolveAnimePapaMalId(anilistId, ep)
                    if (malId != null) {
                        val session = HinataTVApi.createAnimePapaSession(malId, ep)
                        if (session != null && session.token.isNotBlank()) {
                            val masterDef = async { HinataTVApi.getAnimePapaMasterPlaylist(malId, ep, session.token) }
                            val subsDef = async { HinataTVApi.getAnimePapaSubtitles(malId, ep, channel, session.token) }

                            val masterPls = masterDef.await()
                            if (masterPls != null) {
                                val proxiedUrl = HinataTVProxy.registerAnimePapa(
                                    malId = malId,
                                    ep = ep,
                                    channel = channel,
                                    token = session.token,
                                    masterPlaylist = masterPls
                                )
                                if (proxiedUrl != null && videoFound.add("animepapa")) {
                                    callback(
                                        newExtractorLink(
                                            source = name,
                                            name = "AnimePapa [$channelLabel]",
                                            url = proxiedUrl,
                                            type = ExtractorLinkType.M3U8
                                        )
                                    )
                                }
                            }

                            for (t in subsDef.await()) {
                                if (isIgnoredTrack(t.label, t.url)) continue
                                val fullUrl = buildAnimePapaSubUrl(t.url, session.token)
                                val isAss = t.type.equals("ass", ignoreCase = true) ||
                                    fullUrl.lowercase().contains(".ass")
                                val label = formatSubtitleLabel(t.label ?: t.lang ?: "English", isAss, "AnimePapa")
                                subtitleCandidates.add(
                                    SubtitleCandidate(
                                        label = label,
                                        url = fullUrl,
                                        headers = HinataTVApi.resolveSubtitleHeaders(fullUrl, emptyMap()),
                                        isAss = isAss,
                                        isDefault = t.default
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // 2. AniEmbed providers (nero, yuki, sora, zuna, loli) + native Anmx
            val aeJob = async(Dispatchers.IO) {
                runCatching {
                    val aeInfo = HinataTVApi.getAniEmbedInfo(anilistId, ep, channel)
                    val providers = if (aeInfo != null) {
                        if (channel == "dub") aeInfo.dubProviders else aeInfo.subProviders
                    } else {
                        emptyList()
                    }

                    val ppJobs = if (aeInfo != null && providers.isNotEmpty()) {
                        providers.map { pid ->
                            async(Dispatchers.IO) {
                                resolvePpProvider(
                                    slug = aeInfo.slug,
                                    ep = ep,
                                    channel = channel,
                                    channelLabel = channelLabel,
                                    providerId = pid,
                                    videoFound = videoFound,
                                    subtitleCandidates = subtitleCandidates,
                                    callback = callback
                                )
                            }
                        }
                    } else {
                        emptyList()
                    }

                    val anmxJob = async(Dispatchers.IO) {
                        resolveAnmxProvider(
                            anilistId = anilistId,
                            ep = ep,
                            channel = channel,
                            channelLabel = channelLabel,
                            videoFound = videoFound,
                            subtitleCandidates = subtitleCandidates,
                            callback = callback
                        )
                    }

                    ppJobs.awaitAll()
                    anmxJob.await()
                }
            }

            apJob.await()
            aeJob.await()
        }

        emitVerifiedSubtitles(subtitleCandidates, subtitleCallback)
        return videoFound.isNotEmpty()
    }

    private suspend fun resolvePpProvider(
        slug: String,
        ep: Int,
        channel: String,
        channelLabel: String,
        providerId: String,
        videoFound: MutableSet<String>,
        subtitleCandidates: MutableList<SubtitleCandidate>,
        callback: (ExtractorLink) -> Unit
    ) {
        val resp = HinataTVApi.getAniEmbedPpSources(slug, ep, channel, providerId) ?: return
        val streamHeaders = HinataTVApi.resolveStreamHeaders(providerId, resp.headers)
        val displayProvider = providerDisplayName(providerId)

        for (track in resp.tracks) {
            val rawUrl = track.file?.takeIf { it.isNotBlank() } ?: track.url?.takeIf { it.isNotBlank() } ?: continue
            if (isIgnoredTrack(track.label, rawUrl) || track.kind.equals("thumbnails", ignoreCase = true)) continue
            val isAss = rawUrl.lowercase().substringBefore('?').endsWith(".ass")
            val lbl = formatSubtitleLabel(track.label ?: "English", isAss, displayProvider)
            subtitleCandidates.add(
                SubtitleCandidate(
                    label = lbl,
                    url = rawUrl,
                    headers = HinataTVApi.resolveSubtitleHeaders(rawUrl, resp.headers),
                    isAss = isAss,
                    isDefault = track.default
                )
            )
        }

        for ((idx, src) in resp.sources.withIndex()) {
            val rawUrl = src.file?.takeIf { it.isNotBlank() } ?: src.url?.takeIf { it.isNotBlank() } ?: continue
            val body = fetchPlaylistText(rawUrl, streamHeaders) ?: continue
            if (!body.contains("#EXTM3U")) continue

            val needsProxy = providerId == "sora" ||
                providerId == "zuna" ||
                body.contains("TYPE=AUDIO", ignoreCase = true)

            val finalUrl = if (needsProxy) {
                HinataTVProxy.registerMultiAudioHls(rawUrl, body, channel, streamHeaders) ?: continue
            } else {
                rawUrl
            }
            val finalHeaders = if (needsProxy) emptyMap() else streamHeaders
            val key = "pp:$providerId:$idx"
            if (!videoFound.add(key)) continue

            val height = bestHeight(body)
            val suffix = if (resp.sources.size > 1) " #${idx + 1}" else ""
            callback(
                newExtractorLink(
                    source = name,
                    name = "$displayProvider [$channelLabel]$suffix",
                    url = finalUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.headers = finalHeaders
                    if (height > 0) this.quality = height
                }
            )
        }
    }

    private suspend fun resolveAnmxProvider(
        anilistId: Int,
        ep: Int,
        channel: String,
        channelLabel: String,
        videoFound: MutableSet<String>,
        subtitleCandidates: MutableList<SubtitleCandidate>,
        callback: (ExtractorLink) -> Unit
    ) {
        val epInfo = HinataTVApi.getAnmxEpisode(anilistId, ep) ?: return
        if (epInfo.episodeId <= 0L) return
        val layout = epInfo.audioLayout?.lowercase().orEmpty()
        if (channel == "dub" && layout == "sub") return
        if (channel == "sub" && layout == "dub") return

        val media = runCatching { AnmxCrypto.fetchMedia(epInfo.episodeId) }.getOrNull() ?: return
        val anmxHeaders = HinataTVApi.resolveStreamHeaders("anmx", emptyMap())

        for (entry in media.p) {
            for (track in entry.tracks) {
                if (isIgnoredTrack(track.label, track.url ?: track.vttUrl) ||
                    track.kind.equals("chapters", ignoreCase = true)
                ) {
                    continue
                }
                track.url?.takeIf { it.isNotBlank() }?.let { assUrl ->
                    val isAss = assUrl.lowercase().substringBefore('?').endsWith(".ass")
                    subtitleCandidates.add(
                        SubtitleCandidate(
                            label = formatSubtitleLabel(track.label ?: "English", isAss = isAss, sourceTag = "Anmx"),
                            url = assUrl,
                            headers = HinataTVApi.resolveSubtitleHeaders(assUrl, anmxHeaders),
                            isAss = isAss,
                            isDefault = track.default
                        )
                    )
                }
                track.vttUrl?.takeIf { it.isNotBlank() }?.let { vttUrl ->
                    subtitleCandidates.add(
                        SubtitleCandidate(
                            label = formatSubtitleLabel(track.label ?: "English", isAss = false, sourceTag = "Anmx"),
                            url = vttUrl,
                            headers = HinataTVApi.resolveSubtitleHeaders(vttUrl, anmxHeaders),
                            isAss = false,
                            isDefault = track.default
                        )
                    )
                }
            }

            for ((idx, src) in entry.source.withIndex()) {
                val lbl = src.label?.lowercase().orEmpty()
                if (lbl != channel && lbl != "both" && lbl.isNotBlank()) continue
                val streamUrl = src.src?.takeIf { it.isNotBlank() } ?: src.file?.takeIf { it.isNotBlank() } ?: continue
                val body = fetchPlaylistText(streamUrl, anmxHeaders) ?: continue
                if (!body.contains("#EXTM3U")) continue

                val proxied = HinataTVProxy.registerMultiAudioHls(streamUrl, body, channel, anmxHeaders) ?: continue
                if (!videoFound.add("anmx:$idx")) continue

                val height = bestHeight(body)
                callback(
                    newExtractorLink(
                        source = name,
                        name = "Anmx [$channelLabel]",
                        url = proxied,
                        type = ExtractorLinkType.M3U8
                    ) {
                        if (height > 0) this.quality = height
                    }
                )
            }
        }
    }

    private suspend fun emitVerifiedSubtitles(
        candidates: List<SubtitleCandidate>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (candidates.isEmpty()) return

        val distinctUrls = LinkedHashMap<String, SubtitleCandidate>()
        for (c in candidates) {
            distinctUrls.putIfAbsent(c.url, c)
        }

        val fetched = coroutineScope {
            distinctUrls.values.map { cand ->
                async(Dispatchers.IO) {
                    val rawBytes = fetchSubtitleBytes(cand.url, cand.headers) ?: return@async null
                    val isSrt = cand.url.lowercase().substringBefore('?').endsWith(".srt")
                    val proxied = HinataTVProxy.registerSubtitle(rawBytes, isAss = cand.isAss, isSrt = isSrt)
                        ?: return@async null
                    val hash = sha256Hex(rawBytes)
                    val formatKey = if (cand.isAss) "ass" else if (isSrt) "srt" else "vtt"
                    Triple(cand, proxied, "$formatKey:$hash")
                }
            }.awaitAll().filterNotNull()
        }

        val deduped = ArrayList<Triple<SubtitleCandidate, String, String>>()
        val seenHashes = HashSet<String>()
        val seenLabels = HashSet<String>()

        val sorted = fetched.sortedWith(
            compareBy<Triple<SubtitleCandidate, String, String>>(
                { subtitleSortBucket(it.first) },
                { if (it.first.isDefault) 0 else 1 },
                { if (it.first.isAss) 1 else 0 },
                { it.first.label.lowercase() }
            )
        )

        for (item in sorted) {
            val (cand, _, contentKey) = item
            if (!seenHashes.add(contentKey)) continue
            var label = cand.label
            if (!seenLabels.add(label.lowercase())) {
                var n = 2
                while (!seenLabels.add("${label.lowercase()} ($n)")) {
                    n++
                }
                label = "$label ($n)"
            }
            deduped.add(Triple(cand.copy(label = label), item.second, contentKey))
        }

        for ((cand, localUrl, _) in deduped) {
            subtitleCallback(newSubtitleFile(cand.label, localUrl))
        }
    }

    private fun subtitleSortBucket(cand: SubtitleCandidate): Int {
        val l = cand.label.lowercase()
        val isEnglish = l.startsWith("english") || l == "eng" || l.startsWith("en ")
        val isSignsOrAi = l.contains("sign") || l.contains("song") || l.contains("forced") || l.contains("ai dub")
        return when {
            isEnglish && !isSignsOrAi -> 0
            isEnglish -> 1
            else -> 2
        }
    }

    private fun formatSubtitleLabel(rawLabel: String, isAss: Boolean, sourceTag: String): String {
        val clean = rawLabel.trim()
            .replace(Regex("""^[-–—]\s*"""), "")
            .replace(Regex("""\(\s*[-–—]\s*"""), "(")
            .replace(Regex("""\s*\[[^\]]+\]\s*$"""), "")
            .replace("Portuguese (Portuguese(Brazil))", "Portuguese (Brazil)", ignoreCase = true)
            .replace("Spanish (Spanish(Latin America))", "Spanish (Latin America)", ignoreCase = true)
            .ifBlank { "English" }
        val normalized = when (clean.lowercase()) {
            "en", "eng" -> "English"
            "es", "spa" -> "Spanish"
            "pt", "por", "pt-br", "portuguese(brazil)" -> "Portuguese (Brazil)"
            "spanish(latin america)" -> "Spanish (Latin America)"
            "ar", "ara" -> "Arabic"
            "fr", "fre", "fra" -> "French"
            "de", "ger", "deu" -> "German"
            "it", "ita" -> "Italian"
            "ru", "rus" -> "Russian"
            "id", "ind" -> "Indonesian"
            "vi", "vie" -> "Vietnamese"
            else -> clean
        }
        return if (isAss) "$normalized [ASS]" else normalized
    }

    private fun isIgnoredTrack(label: String?, url: String?): Boolean {
        val l = label.orEmpty().lowercase()
        val u = url.orEmpty().lowercase()
        return l.contains("chapter") ||
            l.contains("thumbnail") ||
            l.contains("storyboard") ||
            u.contains("storyboard") ||
            u.contains("sprite")
    }

    private suspend fun fetchPlaylistText(url: String, headers: Map<String, String>): String? {
        return runCatching {
            val resp = app.get(url, headers = headers, timeout = 25)
            if (resp.isSuccessful) resp.text else null
        }.getOrNull()
    }

    private suspend fun fetchSubtitleBytes(url: String, headers: Map<String, String>): ByteArray? {
        return runCatching {
            val resp = app.get(url, headers = headers, timeout = 15)
            if (!resp.isSuccessful) return null
            resp.okhttpResponse.body.bytes()
        }.getOrNull()
    }

    private fun buildAnimePapaSubUrl(rawUrl: String, token: String): String {
        val abs = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            rawUrl
        } else {
            val sep = if (rawUrl.startsWith("/")) "" else "/"
            "${HinataTVApi.AP_BASE}$sep$rawUrl"
        }
        return if (abs.contains("t=")) abs else if (abs.contains("?")) "$abs&t=$token" else "$abs?t=$token"
    }

    private fun providerDisplayName(providerId: String): String = when (providerId.lowercase()) {
        "nero" -> "Nero"
        "yuki" -> "Yuki"
        "sora" -> "Sora"
        "zuna" -> "Zuna"
        "loli" -> "Loli"
        "anmx" -> "Anmx"
        else -> providerId.replaceFirstChar { it.uppercase() }
    }

    private fun cleanEpisodeTitle(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (genericEpTitleRegex.matches(trimmed)) null else trimmed
    }

    private fun bestHeight(m3u8Text: String): Int {
        var maxH = 0
        for (m in resRegex.findAll(m3u8Text)) {
            val h = m.groupValues[1].toIntOrNull() ?: continue
            if (h > maxH) maxH = h
        }
        return maxH
    }

    private fun parseAnilistId(url: String): Int? {
        val trimmed = url.trim()
        trimmed.toIntOrNull()?.let { return it }
        return anilistUrlRegex.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
    }

    private data class ParsedMarker(val anilistId: Int, val ep: Int, val channel: String, val malId: Int?)

    private fun parseEpisodeMarker(data: String): ParsedMarker? {
        var clean = data.trim()
        if (clean.startsWith(mainUrl)) clean = clean.removePrefix(mainUrl)
        clean = clean.trimStart('/')
        if (!clean.startsWith("hinatatv|")) return null
        val p = clean.split('|')
        if (p.size < 4) return null
        val aid = p[1].toIntOrNull() ?: return null
        val ep = p[2].toIntOrNull() ?: return null
        val ch = if (p[3] == "dub") "dub" else "sub"
        val mal = p.getOrNull(4)?.toIntOrNull()?.takeIf { it > 0 }
        return ParsedMarker(aid, ep, ch, mal)
    }

    private fun toSearchResponse(card: HinataCatalogCard): SearchResponse {
        return newAnimeSearchResponse(card.title, "$mainUrl/anime/${card.anilistId}", TvType.Anime) {
            posterUrl = card.posterUrl
            addDubStatus(
                dubExist = card.hasDub,
                subExist = card.hasSub,
                dubEpisodes = if (card.hasDub) card.ep else null,
                subEpisodes = card.ep
            )
        }
    }

    private fun tvTypeOf(format: String?): TvType = when (format?.uppercase()) {
        "MOVIE" -> TvType.AnimeMovie
        "OVA", "SPECIAL" -> TvType.OVA
        else -> TvType.Anime
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
