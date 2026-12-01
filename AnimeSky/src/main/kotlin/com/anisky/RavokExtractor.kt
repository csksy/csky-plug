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
        val ref = referer?.takeIf { it.startsWith("http") } ?: "${AnimeSkySources.SITE}/"
        for (s in AnimeSkySources.resolveRavok(url, ref, name)) {
            AnimeSkySources.emitRavok(
                com.anisky.AnimeSkySources.RavokStream(
                    s.label.replaceFirst("AnimeSky", name),
                    s.url, s.quality, s.isHls, s.audioLanguages
                ), callback
            )
        }
    }
}

/**
 * megaplay.buzz extractor: decrypts the /stream/getSources enc payload and
 * emits the HLS master (plus caption tracks). Accepts
 * https://megaplay.buzz/stream/s-2/<id>/(sub|dub) embed urls.
 */
class MegaPlay : ExtractorApi() {
    override val name = "MegaPlay"
    override val mainUrl = AnimeSkySources.MEGAPLAY
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val ref = referer?.takeIf { it.startsWith("http") } ?: "${AnimeSkySources.SITE}/"
        val res = AnimeSkySources.resolveMegaPlay(url, ref) ?: return
        AnimeSkySources.emitMegaPlay(name, res.m3u8, mainUrl, callback)
        for ((label, file) in res.subtitles) {
            runCatching {
                subtitleCallback(
                    com.lagradost.cloudstream3.newSubtitleFile(label, file) {
                        this.headers = mapOf(
                            "User-Agent" to AnimeSkySources.UA,
                            "Referer" to "$mainUrl/"
                        )
                    }
                )
            }
        }
    }
}

/**
 * abyssplayer.com extractor: decrypts the `datas` config blob and emits the
 * whole-file sora MP4s (decrypted, range-request friendly). Accepts
 * https://abyssplayer.com/<slug> embed urls.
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
        for (s in AnimeSkySources.resolveAbyss(url, ref)) {
            val codecNote = if (s.codec.equals("av1", true)) " (AV1)" else ""
            val label = if (s.label.isBlank()) name else "${s.label}$codecNote"
            AnimeSkySources.emitAbyss(label, s, callback)
        }
    }
}
