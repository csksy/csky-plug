package com.anihosts

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.util.regex.Matcher
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The three stream servers anihosts.xyz runs, resolved exactly the way the site's
 * own players do. Every flow below was captured in the user's HAR (2026-11-30) and
 * the crypto verified byte-for-byte against it, then re-verified live.
 *
 *  Kage   anihosts.xyz/p/home/embed/mal/{mal}/{ep} -> state JSON -> uqload.vc embed
 *         (Dean Edwards packer) -> multi-audio master.m3u8 (ja/en/kn/te/ta/hi...) with a
 *         per-request 4h token + an English VTT sidecar
 *  Edge   {origin}/v/{mal}/{ep}/{sub|dub}.m3u8 - no headers needed, HEAD to probe.
 *         Subtitles from cdn.anihosts.xyz/{mal}/{ep} (full + signs tracks, ass/srt/vtt)
 *  Mega   megaplay.buzz/stream/mal/{mal}/{ep}/{sub|dub} -> data-id -> getSources ->
 *         enc (AES-256-CBC, seeded key) -> master.m3u8 + HMAC cdn token + t={audio},
 *         subtitle tracks in several languages (referer-locked to megaplay.buzz)
 */
object AniHostsSources {

    const val SRC = "AniHosts"
    const val UA = AniHostsApi.UA

    // link labels, per the site's three server buttons
    private const val KAGE_LABEL = "Kage - Multi audio"
    private const val EDGE_LABEL = "Edge - Sub & Dub"
    private const val MEGA_LABEL = "Megaplay - Subbed"

    // ================================================================== helpers

    private suspend fun emitSubtitle(
        label: String,
        url: String,
        headers: Map<String, String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        if (url.isBlank() || !url.startsWith("http")) return
        runCatching {
            subtitleCallback(
                newSubtitleFile(label.ifBlank { "English" }, url) {
                    this.headers = headers
                }
            )
        }
    }

    /** Best height out of a master playlist's RESOLUTION attributes. */
    private fun bestHeight(master: String): Int =
        Regex("RESOLUTION=(\\d+)x(\\d+)").findAll(master)
            .mapNotNull { it.groupValues[2].toIntOrNull() }
            .maxOrNull() ?: 0

    // ================================================================== Kage (uqload multi audio)

    /**
     * The kaze embed page hands over a state JSON whose src is the uqload player.
     * That page packs its jwplayer setup with a p,a,c,k,e,d packer; unpacking it
     * reveals the self-signed master.m3u8 (token minted for this very request,
     * valid 4h) plus the caption sidecars.
     *
     * Two rounds: the token is bound to the requesting IP and the embed-page
     * request that minted it, so a stale round (IP change, uqload hiccup) gets
     * 302'd to uqload's promo video - detected below and re-minted from scratch.
     */
    suspend fun kage(
        mal: String,
        episode: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrl = "https://anihosts.xyz/p/home/embed/mal/$mal/$episode"

        for (round in 0 until 2) {
            val page = runCatching {
                app.get(
                    embedUrl,
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                        "Referer" to "${AniHostsApi.SITE}/"
                    ),
                    timeout = 20L
                ).text
            }.getOrNull() ?: continue

            val stateMatch = Regex("""id="state-data"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
                .find(page) ?: continue
            val state = runCatching { JSONObject(stateMatch.groupValues[1]) }.getOrNull() ?: continue
            // the server itself says there is no upload - a retry cannot fix that
            if (state.optString("status") != "ready") return false
            val src = state.optString("src").takeIf { it.startsWith("http") } ?: continue

            // the embed fetch can hiccup on uqload rate limits - one retry
            val embedHtml = runCatching {
                app.get(
                    src,
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Referer" to "${AniHostsApi.SITE}/"
                    ),
                    timeout = 20L
                ).text
            }.getOrNull() ?: runCatching {
                app.get(src, headers = mapOf("User-Agent" to UA, "Referer" to "${AniHostsApi.SITE}/"), timeout = 20L).text
            }.getOrNull() ?: continue

            // packed player or (rarely) plain setup - cover both
            val setupSource = unpackPacker(embedHtml) ?: embedHtml
            val master = Regex("""file:"([^"]+\.m3u8[^"]*)"""").find(setupSource)?.groupValues?.get(1)
                ?.takeIf { it.startsWith("http") } ?: continue

            // headers the browser sends (Origin is the load-bearing one when uqload tightens up)
            val embedOrigin = Regex("""https?://([^/]+)""").find(src)?.groupValues?.get(1)
                ?.let { "https://$it" } ?: "https://uqload.vc"
            val playHeaders = mapOf(
                "User-Agent" to UA,
                "Origin" to embedOrigin,
                "Referer" to "$embedOrigin/"
            )

            // quality probe + promo guard: hotlink-rejected requests (wrong referer,
            // stale token) are 302'd to uqload's /taunt promo playlist - a single
            // "index.m3u8" variant with no audio renditions. Real masters on this
            // server always carry the audio renditions (it is the multi-audio one)
            // and index-v1-a1.m3u8 style variants.
            val masterText = runCatching {
                app.get(master, headers = playHeaders, timeout = 20L).text
            }.getOrNull()
            val promo = masterText != null && masterText.startsWith("#EXTM3U") &&
                !masterText.contains("TYPE=AUDIO") && masterText.contains("index.m3u8")
            if (promo && round == 0) continue // stale round - re-mint everything

            // caption sidecars next to the stream (English is the one uqload carries)
            for (m in Regex("""file:"([^"]+\.vtt)",label:"([^"]*)",kind:"captions"""").findAll(setupSource)) {
                emitSubtitle(m.groupValues[2].ifBlank { "English" }, m.groupValues[1], emptyMap(), subtitleCallback)
            }

            val height = masterText?.let { runCatching { bestHeight(it) }.getOrDefault(0) } ?: 0
            callback(
                newExtractorLink(SRC, KAGE_LABEL, master, type = ExtractorLinkType.M3U8) {
                    this.referer = "$embedOrigin/"
                    this.headers = playHeaders
                    if (height > 0) quality = height
                }
            )
            return true
        }
        return false
    }

    /**
     * Dean Edwards p,a,c,k,e,d unpacker. The dictionary values contain jQuery "$"
     * calls, so replacements must go through Matcher.quoteReplacement or the
     * output silently corrupts (this exact bug broke a first Node port).
     *
     * The quoted-string pattern is unrolled (`[^']*(?:\\.[^']*)*`) because the
     * naive `[^'\\]|\\.` alternation recurses once per character in java.util.regex
     * and stack-overflows on the ~4KB packed payload (verified live).
     */
    fun unpackPacker(html: String): String? {
        val idx = html.indexOf("eval(function(p,a,c,k,e,d)")
        if (idx < 0) return null
        val packed = html.substring(idx)
        val m = Regex("""\}\('([^']*(?:\\.[^']*)*)',(\d+),(\d+),'([^']*(?:\\.[^']*)*)'\.split\('\|'\)""")
            .find(packed) ?: return null

        var p = m.groupValues[1]
            .replace("\\\\", "\u0000")
            .replace("\\'", "'")
            .replace("\u0000", "\\")
        val a = m.groupValues[2].toIntOrNull() ?: return null
        val c = m.groupValues[3].toIntOrNull() ?: return null
        val k = m.groupValues[4].split("|")
        if (a < 2 || a > 36 || c <= 0) return null

        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun baseN(num: Int, base: Int): String {
            var n = num
            val sb = StringBuilder()
            while (n > 0) {
                sb.insert(0, chars[n % base])
                n /= base
            }
            return if (sb.isEmpty()) "0" else sb.toString()
        }

        for (i in (c - 1) downTo 0) {
            val replacement = k.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: continue
            val token = baseN(i, a)
            p = p.replace(
                Regex("""\b${Pattern.quote(token)}\b"""),
                Matcher.quoteReplacement(replacement)
            )
        }
        return p
    }

    // ================================================================== Edge (sub & dub)

    /**
     * The site's own storage: /v/{mal}/{ep}/{sub|dub}.m3u8 with the audio track as
     * a rendition, served by seven interchangeable origins. Dub existence is simply
     * the dub playlist answering - the exact probe the site's player makes.
     */
    suspend fun edge(
        mal: String,
        episode: String,
        audio: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val kind = if (audio == "dub") "dub" else "sub"
        val origins = runCatching { AniHostsApi.edgeOrigins() }.getOrDefault(listOf("https://edge.anihosts.xyz"))

        var master: String? = null
        var masterText: String? = null
        for (origin in origins) {
            val url = "$origin/v/$mal/$episode/$kind.m3u8"
            val res = runCatching { app.get(url, headers = mapOf("User-Agent" to UA), timeout = 20L) }.getOrNull()
            if (res != null && res.code == 200 && res.text.startsWith("#EXTM3U")) {
                master = url
                masterText = res.text
                break
            }
        }
        master ?: return false

        callback(
            newExtractorLink(SRC, EDGE_LABEL, master, type = ExtractorLinkType.M3U8) {
                this.referer = "${AniHostsApi.SITE}/"
                this.headers = mapOf("User-Agent" to UA)
                val h = masterText?.let { bestHeight(it) } ?: 0
                if (h > 0) quality = h
            }
        )

        // subtitles: every language's full-dialogue tracks for sub, signs/forced
        // tracks for dub (dub viewers only need on-screen text translated)
        val role = if (kind == "dub") "signs" else "full"
        emitCdnSubtitles(mal, episode, role, subtitleCallback)
        return true
    }

    /** Quick dub probe used while building the episode list. */
    suspend fun edgeExists(mal: String, episode: String, audio: String): Boolean {
        val kind = if (audio == "dub") "dub" else "sub"
        return runCatching {
            app.get(
                "https://edge.anihosts.xyz/v/$mal/$episode/$kind.m3u8",
                headers = mapOf("User-Agent" to UA),
                timeout = 15L
            ).code == 200
        }.getOrDefault(false)
    }

    /**
     * cdn.anihosts.xyz/{mal}/{ep} track index: role=full (all languages) or
     * role=signs (forced only). Each track lists ass/srt/vtt urls; vtt is preferred
     * for player compatibility. No headers required - the CDN is open.
     */
    private suspend fun emitCdnSubtitles(
        mal: String,
        episode: String,
        role: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        runCatching {
            val url = "https://cdn.anihosts.xyz/$mal/$episode?role=$role&format=vtt"
            val root = JSONObject(app.get(url, headers = mapOf("User-Agent" to UA), timeout = 20L).text)
            val tracks = root.optJSONArray("tracks") ?: return
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val files = t.optJSONObject("files") ?: JSONObject()
                val file = files.optString("vtt").takeIf { it.startsWith("http") }
                    ?: files.optString("srt").takeIf { it.startsWith("http") }
                    ?: files.optString("ass").takeIf { it.startsWith("http") }
                    ?: continue
                val label = t.optString("label").ifBlank { "English" }
                val suffix = if (t.optString("role") == "signs") " [Signs]" else ""
                emitSubtitle("$label$suffix", file, emptyMap(), subtitleCallback)
            }
        }
    }

    // ================================================================== Megaplay (sub & dub streams)

    // key material pinned from lib/e1-player.min.js; rotates in newclient.min.js
    private const val MEGA_KEY_SEED = "i?LMTAx0Q6,:}50U"
    private const val MEGA_IV_SEED = "W0;27ToaUpl_P%'c"
    private const val MEGA_TOKEN_KEY = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
    private const val MEGA_TOKEN_LIFETIME = 7L * 24L * 60L * 60L // server only rejects expired tokens

    @Volatile
    private var megaSeeds: Pair<String, String>? = null

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    /** AES-256-CBC decrypt of the getSources "enc" blob (seed-padded key/iv, base64url). */
    private fun decryptEnc(enc: String, keySeed: String, ivSeed: String): String? = runCatching {
        var b64 = enc.replace('-', '+').replace('_', '/')
        while (b64.length % 4 != 0) b64 += "="
        val cipherBytes = Base64.decode(b64, Base64.DEFAULT)

        val kb = keySeed.toByteArray(Charsets.UTF_8)
        val keyBytes = ByteArray(32)
        System.arraycopy(kb, 0, keyBytes, 0, minOf(32, kb.size))

        val ivb = ivSeed.toByteArray(Charsets.UTF_8)
        val ivBytes = ByteArray(16)
        System.arraycopy(ivb, 0, ivBytes, 0, minOf(16, ivb.size))

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }.getOrNull()

    /** The key pair rotates in newclient.min.js; the pinned pair is the fallback. */
    private suspend fun megaEncSeeds(): List<Pair<String, String>> {
        val pinned = Pair(MEGA_KEY_SEED, MEGA_IV_SEED)
        megaSeeds?.let { return listOf(it, pinned) }
        val dynamic = runCatching {
            val js = app.get(
                "https://megaplay.buzz/lib/newclient.min.js",
                headers = megaHeaders(),
                timeout = 15L
            ).text
            Regex("""[A-Za-z]\w*="([^"]{16})",[A-Za-z]\w*="([^"]{16})"""").find(js)
                ?.groupValues?.let { Pair(it[1], it[2]) }
                ?.also { megaSeeds = it }
        }.getOrNull()
        return listOfNotNull(dynamic, pinned)
    }

    private fun megaHeaders() = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Referer" to "https://megaplay.buzz/"
    )

    /**
     * The CDN token the megaplay player mints: b64url("expires|h1/h2") + "." +
     * b64url(HMAC-SHA256(payload)). Verified identical to the token the site's
     * browser produced for the same episode.
     */
    private fun signUrl(url: String): String {
        val m = Regex("""/([a-f0-9]{32})/([a-f0-9]{32})/""", RegexOption.IGNORE_CASE).find(url)
            ?: return url
        val expires = System.currentTimeMillis() / 1000L + MEGA_TOKEN_LIFETIME
        val payload = "$expires|${m.groupValues[1].lowercase()}/${m.groupValues[2].lowercase()}"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(MEGA_TOKEN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val signature = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        val token = "${b64url(payload.toByteArray(Charsets.UTF_8))}.${b64url(signature)}"
        return "$url${if (url.contains('?')) '&' else '?'}token=$token"
    }

    /** data-id probe - a missing id is how megaplay says "not available". */
    suspend fun megaplayExists(mal: String, episode: String, audio: String): Boolean {
        return runCatching {
            val page = app.get(
                "https://megaplay.buzz/stream/mal/$mal/$episode/${if (audio == "dub") "dub" else "sub"}",
                headers = mapOf("User-Agent" to UA, "Accept" to "text/html", "Referer" to "${AniHostsApi.SITE}/"),
                timeout = 15L
            ).text
            Regex("""data-id="\d+""").containsMatchIn(page)
        }.getOrDefault(false)
    }

    /**
     * Full megaplay flow: stream page -> file id -> getSources (getSourcesNew as the
     * rotation fallback, mirroring the player's own client) -> enc -> master.m3u8,
     * signed and stamped with t={audio} the way withAudioType() does.
     */
    suspend fun megaplay(
        mal: String,
        episode: String,
        audio: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val kind = if (audio == "dub") "dub" else "sub"
        val pageUrl = "https://megaplay.buzz/stream/mal/$mal/$episode/$kind"
        val page = runCatching {
            app.get(
                pageUrl,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "text/html",
                    "Referer" to "${AniHostsApi.SITE}/"
                ),
                timeout = 20L
            ).text
        }.getOrNull() ?: return false

        val fileId = Regex("""data-id="(\d+)"""").find(page)?.groupValues?.get(1)
            ?: Regex("""File (\d+) - MegaPlay""").find(page)?.groupValues?.get(1)
            ?: return false

        val ajaxHeaders = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to "https://megaplay.buzz",
            "Referer" to pageUrl
        )
        var root: JSONObject? = null
        for (endpoint in listOf("getSources", "getSourcesNew")) {
            val text = runCatching {
                app.get("https://megaplay.buzz/stream/$endpoint?id=$fileId&platform=OTHER&st=other", headers = ajaxHeaders, timeout = 20L).text
            }.getOrNull() ?: continue
            val parsed = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val hasSources = parsed.opt("sources")?.let { it is JSONArray && it.length() > 0 || it is JSONObject } == true
            if (hasSources || parsed.optString("enc").isNotBlank()) {
                root = parsed
                break
            }
        }
        root ?: return false

        // subtitle tracks - the CDN refuses these files without the megaplay referer
        val tracks = root.optJSONArray("tracks")
        if (tracks != null) {
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val kindField = t.optString("kind")
                if (kindField != "captions" && kindField != "subtitles") continue
                val file = t.optString("file").takeIf { it.startsWith("http") } ?: continue
                emitSubtitle(t.optString("label"), file, megaHeaders(), subtitleCallback)
            }
        }

        // playlist: plain "sources" when present, otherwise the encrypted "enc"
        var master: String? = null
        when (val sources = root.opt("sources")) {
            is JSONArray -> if (sources.length() > 0) {
                master = sources.optJSONObject(0)?.optString("file")?.takeIf { it.startsWith("http") }
            }
            is JSONObject -> master = sources.optString("file").takeIf { it.startsWith("http") }
        }
        if (master == null) {
            val enc = root.optString("enc").takeIf { it.isNotBlank() } ?: return false
            for ((keySeed, ivSeed) in megaEncSeeds()) {
                val plain = decryptEnc(enc, keySeed, ivSeed) ?: continue
                master = runCatching { JSONObject(plain).optString("file") }.getOrNull()
                    ?.takeIf { it.startsWith("http") }
                if (master != null) break
            }
            master ?: return false
        }

        // t={sub|dub} mirrors the site player's withAudioType(); token from the HMAC
        val masterUrl: String = master
        val sep = if (masterUrl.contains('?')) "&" else "?"
        val stamped = "$masterUrl${sep}t=$kind"
        val signed = signUrl(stamped)
        val masterText = runCatching {
            app.get(signed, headers = megaHeaders(), timeout = 20L).text
        }.getOrNull()

        // one link per quality variant when the master lists them
        if (masterText != null && masterText.startsWith("#EXTM3U")) {
            val base = masterUrl.substringBefore('?').substringBeforeLast('/') + "/"
            val lines = masterText.lines()
            var i = 0
            var emitted = false
            while (i < lines.size) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val quality = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line)?.groupValues?.get(2)?.toIntOrNull()
                    var j = i + 1
                    while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                    if (j < lines.size) {
                        val uri = lines[j].trim()
                        if (uri.isNotEmpty()) {
                            val variant = if (uri.startsWith("http")) uri else base + uri
                            callback(
                                newExtractorLink(
                                    SRC,
                                    if (quality != null) "$MEGA_LABEL ${quality}p" else MEGA_LABEL,
                                    signUrl(variant),
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = "https://megaplay.buzz/"
                                    this.headers = megaHeaders()
                                    if (quality != null) this.quality = quality
                                }
                            )
                            emitted = true
                        }
                        i = j
                    }
                }
                i++
            }
            if (emitted) return true

            callback(
                newExtractorLink(SRC, MEGA_LABEL, signed, type = ExtractorLinkType.M3U8) {
                    this.referer = "https://megaplay.buzz/"
                    this.headers = megaHeaders()
                    val h = bestHeight(masterText)
                    if (h > 0) quality = h
                }
            )
            return true
        }

        // master text unavailable (token probe failed) - still hand over the link
        callback(
            newExtractorLink(SRC, MEGA_LABEL, signed, type = ExtractorLinkType.M3U8) {
                this.referer = "https://megaplay.buzz/"
                this.headers = megaHeaders()
            }
        )
        return true
    }
}
