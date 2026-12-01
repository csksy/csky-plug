package com.anisky

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * ravok.buzz FirePlayer extractor (multi-audio HLS). Accepts
 * https://ravok.buzz/video/<hash> embed urls.
 */
class Ravok : ExtractorApi() {
    override val name = "Ravok"
    override val mainUrl = AnimeSkySources.RAVOK
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val seen = HashSet<String>()
        val ref = referer?.takeIf { it.startsWith("http") } ?: "${AnimeSkySources.SITE}/"
        AnimeSkySources.emitRavok(url, ref, name, seen, callback)
    }
}

/**
 * abyssplayer.com extractor: decrypts the `datas` config blob and emits the
 * direct range-request MP4 qualities.
 */
class AbyssPlayer : ExtractorApi() {
    override val name = "AbyssPlayer"
    override val mainUrl = AnimeSkySources.ABYSS
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val ref = referer?.takeIf { it.startsWith("http") } ?: "${AnimeSkySources.SITE}/"
        for (q in AnimeSkySources.resolveAbyss(url, ref)) {
            callback(
                newExtractorLink(
                    source = name,
                    name = if (q.label.isNotBlank()) q.label else name,
                    url = q.url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36",
                        "Origin" to AnimeSkySources.ABYSS,
                        "Referer" to "${AnimeSkySources.ABYSS}/"
                    )
                    this.quality = q.quality
                }
            )
        }
    }
}
