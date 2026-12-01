package com.anisky

import android.util.Base64
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Stream resolvers for animesky.app.
 *
 * Episode/movie pages expose up to three player systems through #options-N
 * iframes (the site labels them "Server 1", "Server 2", sometimes with a
 * badge such as [Abyss], [sub], [dub]):
 *
 *  1. ravok.buzz FirePlayer — multi-audio HLS master (jpn/eng/hin/tam/tel/
 *     kan/mal renditions, 240p..1080p). Emitted as ONE link so ExoPlayer
 *     keeps native audio-track selection.
 *  2. megaplay.buzz/stream/s-2/<id>/(sub|dub) — encrypted /stream/getSources
 *     API (AES-CBC, seeds from /lib/newclient.min.js) returning an HLS
 *     master plus caption tracks.
 *  3. animesky.app/as-cdn/clone/multi-lang-plyr.php?data=<base64> — one
 *     abyssplayer.com embed per language. The embed page stores its whole
 *     config AES-CTR encrypted in `const datas` (key = md5hex ascii of
 *     "user_id:slug:md5_id"). Every mp4 source turns into a *sora* URL:
 *     https://<sub>.sssrr.org/sora/<size>/<token> where
 *     token = b64(b64(AES-CTR("/mp4/<md5_id>/<res_id>/<size>?v=<slug>",
 *                key = md5hex(md5(<size digits as byte values>))[:32 ascii],
 *                iv  = key[:16])))
 *     The sora endpoint answers with the DECRYPTED full MP4 (range enabled)
 *     as long as the request carries Referer https://abyssplayer.com/ and
 *     NO Origin header (an Origin header makes the CDN answer 404).
 *
 * Abyss languages that the ravok master already serves as audio renditions
 * are skipped so the source list stays one-multi-audio-link-per-server
 * instead of exploding into per-language entries.
 */
object AnimeSkySources {

    const val SITE = "https://animesky.app"
    const val RAVOK = "https://ravok.buzz"
    const val ABYSS = "https://abyssplayer.com"
    const val MEGAPLAY = "https://megaplay.buzz"

    val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

    private val cfKillers = ConcurrentHashMap<String, CloudflareKiller>()

    fun headers(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", UA)
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.7")
        if (referer != null) put("Referer", referer)
    }

    private fun isCfChallenge(body: String): Boolean =
        (body.contains("just a moment") && body.contains("challenge-platform")) ||
            body.contains("checking your browser")

    /** animesky.app sits behind Cloudflare; plain requests normally pass, but
     *  fall back to the shared CloudflareKiller when a challenge is served. */
    suspend fun fetch(url: String, referer: String? = null): String? {
        val plain = runCatching {
            app.get(url, headers = headers(referer), timeout = 25L)
        }.getOrNull()
        if (plain != null && plain.code == 200 && !isCfChallenge(plain.text)) return plain.text

        val host = runCatching { URI(url).host }.getOrNull() ?: return plain?.text
        val killer = cfKillers.getOrPut(host) { CloudflareKiller() }
        return runCatching {
            val solved = app.get(url, headers = headers(referer), interceptor = killer, timeout = 90L)
            if (solved.code == 200 && !isCfChallenge(solved.text)) solved.text else null
        }.getOrNull()
    }

    private fun cookieOf(res: com.lagradost.nicehttp.NiceResponse): String =
        res.headers.values("set-cookie").joinToString("; ") { it.substringBefore(";") }

    // ================================================================== ravok

    class RavokStream(
        val label: String,
        val url: String,
        val quality: Int,
        val isHls: Boolean,
        val audioLanguages: Set<String> = emptySet()
    )

    /**
     * FirePlayer chain: /video/<hash> (session cookie) ->
     * POST /player/index.php?data=<hash>&do=getVideo (hash + r referer) ->
     * JSON { hls, videoSource, videoSources, ck }. HLS masters with
     * TYPE=AUDIO renditions are emitted as a single link (language codes are
     * reported back so the caller can skip redundant abyss languages).
     * MP4-only videos decrypt videoSources with CryptoJSAesJson(ck).
     */
    suspend fun resolveRavok(
        videoUrl: String,
        referer: String = "$SITE/",
        labelPrefix: String = "AnimeSky"
    ): List<RavokStream> {
        val hash = Regex("""/video/([a-f0-9]+)""").find(videoUrl)?.groupValues?.get(1)
            ?: return emptyList()

        // The master URL is protected by an nginx secure_link that is bound to
        // the client IP; when the egress IP rotates between token mint and
        // fetch the CDN answers 403, so the whole mint+fetch chain is retried.
        var json: JSONObject? = null
        var master: String? = null
        var masterText: String? = null
        for (attempt in 0 until 3) {
            val page = runCatching {
                app.get(videoUrl, headers = headers(referer), timeout = 25L)
            }.getOrNull() ?: continue
            val cookie = cookieOf(page)

            val payload = runCatching {
                app.post(
                    "$RAVOK/player/index.php?data=$hash&do=getVideo",
                    data = mapOf("hash" to hash, "r" to referer),
                    headers = mapOf(
                        "User-Agent" to UA,
                        "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to videoUrl,
                        "Origin" to RAVOK,
                        "Cookie" to cookie
                    ),
                    timeout = 25L,
                    allowRedirects = false
                ).text
            }.getOrNull() ?: continue

            val parsed = runCatching { JSONObject(payload) }.getOrNull() ?: continue
            json = parsed
            master = parsed.optString("videoSource").takeIf { it.startsWith("http") }
                ?: parsed.optString("securedLink").takeIf { it.startsWith("http") }
                ?: return emptyList()

            // NOTE: the CDN 403s when a session cookie or a Referer is sent,
            // and 403s without Accept — the exact browser-ish header set the
            // emitted link carries: { User-Agent, Accept: */* }.
            masterText = runCatching {
                val r = app.get(master, headers = mapOf("User-Agent" to UA, "Accept" to "*/*"), timeout = 20L)
                if (r.code == 200) r.text else null
            }.getOrNull()
            if (masterText != null) break
        }

        val j = json ?: return emptyList()

        // MP4 mode: videoSources[] encrypted with CryptoJSAesJson + ck
        if (!j.optBoolean("hls", true)) {
            val ck = unescapeJsonHex(j.optString("ck"))
            val sources = j.optJSONArray("videoSources") ?: JSONArray()
            val out = mutableListOf<RavokStream>()
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                val file = s.optString("file")
                val label = s.optString("label").ifBlank { "auto" }
                val q = Regex("""(\d{3,4})""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
                val decrypted = runCatching { CryptoJsAes.decrypt(file, ck) }.getOrNull()
                if (decrypted != null && decrypted.startsWith("http")) {
                    out.add(RavokStream("$labelPrefix $label", decrypted, q, false))
                }
            }
            if (out.isNotEmpty()) return out
        }

        // HLS mode
        val masterUrl = master ?: return emptyList()
        val text = masterText
        if (text == null || !text.startsWith("#EXTM3U")) {
            return listOf(RavokStream("$labelPrefix (Multi-Audio)", masterUrl, Qualities.Unknown.value, true))
        }

        val langs = Regex("""#EXT-X-MEDIA:TYPE=AUDIO[^\r\n]*LANGUAGE="([a-z]{3})"""")
            .findAll(text).map { it.groupValues[1] }.toSet()

        // audio renditions present -> one link, ExoPlayer keeps language selection
        if (Regex("""#EXT-X-MEDIA:TYPE=AUDIO[^\r\n]*URI=""").containsMatchIn(text)) {
            val best = bestHeight(text)
            return listOf(
                RavokStream(
                    "$labelPrefix (Multi-Audio)",
                    masterUrl,
                    if (best > 0) best else Qualities.Unknown.value,
                    true,
                    langs
                )
            )
        }

        // plain variant master -> one link per quality
        val base = masterUrl.substringBefore('?').substringBeforeLast('/') + "/"
        val out = mutableListOf<RavokStream>()
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val q = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                if (j < lines.size) {
                    val uri = lines[j].trim()
                    if (uri.isNotEmpty()) {
                        val variant = if (uri.startsWith("http")) uri else base + uri
                        out.add(
                            RavokStream(
                                if (q != null) "$labelPrefix ${q}p" else labelPrefix,
                                variant,
                                q ?: Qualities.Unknown.value,
                                true,
                                langs
                            )
                        )
                        i = j
                    }
                }
            }
            i++
        }
        if (out.isEmpty()) {
            val best = bestHeight(text)
            out.add(RavokStream("$labelPrefix (Multi-Audio)", masterUrl, if (best > 0) best else Qualities.Unknown.value, true, langs))
        }
        return out
    }

    private fun bestHeight(master: String): Int =
        Regex("""RESOLUTION=\d+x(\d+)""").findAll(master).maxOfOrNull { it.groupValues[1].toIntOrNull() ?: 0 } ?: 0

    // ================================================================== megaplay

    class MegaPlayStream(val m3u8: String, val subtitles: List<Pair<String, String>>)

    private const val MEGAPLAY_KEY_SEED = "i?LMTAx0Q6,:}50U"
    private const val MEGAPLAY_IV_SEED = "W0;27ToaUpl_P%'c"

    @Volatile
    private var megaPlaySeeds: Pair<String, String>? = null

    /**
     * megaplay.buzz FirePlayer: embed page -> data-id ->
     * GET /stream/getSourcesNew?id=<id>&type=<sub|dub> -> { enc, tracks }.
     * enc is AES-256-CBC (PKCS5) over the urlsafe-base64 blob, key/iv grown
     * from two 16-char seeds published in /lib/newclient.min.js (with
     * hardcoded fallbacks). The plain JSON carries sources[].file (an HLS
     * master) plus caption tracks. Legacy cdn.imgnex.top/anime hosts are
     * migrated to megap.norami.top.
     */
    suspend fun resolveMegaPlay(embedUrl: String, referer: String? = "$SITE/"): MegaPlayStream? {
        val id = Regex("""/stream/s-\d+/(\d+)""").find(embedUrl)?.groupValues?.get(1)
            ?: run {
                val html = runCatching {
                    app.get(embedUrl, headers = headers(referer), timeout = 25L).text
                }.getOrNull() ?: return null
                Regex("""data-id=["'](\d+)""").find(html)?.groupValues?.get(1)
                    ?: Regex("""data-realid=["'](\d+)""").find(html)?.groupValues?.get(1)
            }
        if (id.isNullOrBlank()) return null

        val audioType = Regex("""/(dub|sub)(?:[/?#]|$)""").find(embedUrl)?.groupValues?.get(1) ?: "sub"

        val ajaxHeaders = mapOf(
            "User-Agent" to UA,
            "Accept" to "*/*",
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to MEGAPLAY,
            "Referer" to embedUrl
        )

        for (endpoint in listOf("getSourcesNew", "getSources")) {
            val body = runCatching {
                app.get("$MEGAPLAY/stream/$endpoint?id=$id&type=$audioType", headers = ajaxHeaders, timeout = 25L).text
            }.getOrNull() ?: continue
            val json = runCatching { JSONObject(body) }.getOrNull() ?: continue

            val direct = json.optJSONObject("sources")?.optString("file")?.takeIf { it.startsWith("http") }
                ?: json.optJSONArray("sources")?.optJSONObject(0)?.optString("file")?.takeIf { it.startsWith("http") }
            val enc = json.optString("enc").takeIf { it.isNotBlank() }
            val file = direct ?: enc?.let { decryptMegaPlayEnc(it) } ?: continue
            if (!file.startsWith("http")) continue

            val subs = mutableListOf<Pair<String, String>>()
            val tracks = json.optJSONArray("tracks") ?: JSONArray()
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val kind = t.optString("kind")
                if (kind != "captions" && kind != "subtitles") continue
                val tf = t.optString("file").takeIf { it.startsWith("http") } ?: continue
                subs.add((t.optString("label").ifBlank { "English" }) to migrateMegaPlayUrl(tf))
            }
            return MegaPlayStream(migrateMegaPlayUrl(file), subs)
        }
        return null
    }

    private fun migrateMegaPlayUrl(url: String): String =
        if (url.contains("cdn.imgnex.top/anime")) {
            url.replace("cdn.imgnex.top/anime", "megap.norami.top")
        } else url

    private suspend fun megaPlaySeedsOrFallback(): Pair<String, String> {
        megaPlaySeeds?.let { return it }
        val dyn = runCatching {
            val js = app.get("$MEGAPLAY/lib/newclient.min.js", headers = headers(MEGAPLAY), timeout = 10L).text
            Regex("""[A-Za-z]\w*="([^"]{16})",[A-Za-z]\w*="([^"]{16})"""").find(js)?.groupValues
                ?.let { g -> g[1] to g[2] }
        }.getOrNull()
        val seeds = dyn ?: (MEGAPLAY_KEY_SEED to MEGAPLAY_IV_SEED)
        megaPlaySeeds = seeds
        return seeds
    }

    private suspend fun decryptMegaPlayEnc(enc: String): String? = runCatching {
        val (keySeed, ivSeed) = megaPlaySeedsOrFallback()
        var b64 = enc.replace('-', '+').replace('_', '/')
        while (b64.length % 4 != 0) b64 += "="
        val cipherBytes = Base64.decode(b64, Base64.DEFAULT)

        val key = ByteArray(32)
        val seed = keySeed.toByteArray(Charsets.UTF_8)
        System.arraycopy(seed, 0, key, 0, minOf(32, seed.size))
        val iv = ByteArray(16)
        val ivSeedBytes = ivSeed.toByteArray(Charsets.UTF_8)
        System.arraycopy(ivSeedBytes, 0, iv, 0, minOf(16, ivSeedBytes.size))

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = cipher.doFinal(cipherBytes).toString(Charsets.UTF_8)
        Regex(""""file"\s*:\s*"([^"]+)"""").find(plain)?.groupValues?.get(1)
    }.getOrNull()

    // ================================================================== abyss (sora)

    class SoraStream(val label: String, val codec: String, val url: String, val quality: Int)

    /**
     * abyssplayer.com/<slug>: `const datas` holds {slug, md5_id, user_id,
     * media} where media is AES-CTR (key = md5hex ascii of
     * "user_id:slug:md5_id", iv = key[0..16]) over the source config JSON
     * {mp4:{sources[], fristDatas[]}}. Every active mp4 source maps to a
     * whole-file sora URL on <sub>.sssrr.org that answers with the decrypted
     * MP4 (needs Referer https://abyssplayer.com/ and NO Origin header).
     */
    suspend fun resolveAbyss(embedUrl: String, referer: String = "$SITE/"): List<SoraStream> {
        val html = fetch(embedUrl, referer) ?: return emptyList()
        val datasB64 = Regex("""const\s+datas\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: return emptyList()

        val obj = runCatching {
            JSONObject(String(Base64.decode(datasB64, Base64.DEFAULT), Charsets.ISO_8859_1))
        }.getOrNull() ?: return emptyList()

        val slug = obj.optString("slug")
        val md5Id = obj.optLong("md5_id", 0L)
        val userId = obj.optLong("user_id", 0L)
        if (slug.isBlank() || md5Id == 0L || userId == 0L) return emptyList()

        val configKey = md5Hex("$userId:$slug:$md5Id").toByteArray(Charsets.US_ASCII)
        val mediaJson = runCatching {
            val ct = obj.optString("media").toByteArray(Charsets.ISO_8859_1)
            String(aesCtr(ct, configKey, configKey.copyOfRange(0, 16), encrypt = false), Charsets.UTF_8)
        }.getOrNull() ?: return emptyList()

        val mp4 = runCatching { JSONObject(mediaJson).optJSONObject("mp4") }.getOrNull() ?: return emptyList()
        val sources = mp4.optJSONArray("sources") ?: JSONArray()

        val out = mutableListOf<SoraStream>()
        val seen = HashSet<String>()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            if (!s.optBoolean("status", false)) continue
            val size = s.optLong("size", 0L)
            val resId = s.optLong("res_id", 0L)
            val sub = s.optString("sub")
            val label = s.optString("label")
            val codec = s.optString("codec").ifBlank { "h264" }
            if (size == 0L || resId == 0L || sub.isBlank()) continue
            // one link per (label, codec): mirrors of the same rendition duplicate the list
            if (!seen.add("$label/$codec")) continue

            val soraKey = md5HexOfDigitBytes(size).toByteArray(Charsets.US_ASCII)
            val pt = "/mp4/$md5Id/$resId/$size?v=$slug".toByteArray(Charsets.UTF_8)
            val ct = aesCtr(pt, soraKey, soraKey.copyOfRange(0, 16), encrypt = true)
            val token = doubleB64(ct)
            val url = "https://$sub.sssrr.org/sora/$size/$token"

            val q = Regex("""(\d{3,4})""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Qualities.Unknown.value
            out.add(SoraStream(label, codec, url, q))
        }
        return out
    }

    // ================================================================== emit helpers

    suspend fun emitRavok(
        stream: RavokStream,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(
                source = "AnimeSky",
                name = stream.label,
                url = stream.url,
                type = if (stream.isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                // stream cdn rejects requests that lack a browser UA and Accept header
                this.headers = mapOf(
                    "Accept" to "*/*",
                    "User-Agent" to UA
                )
            }
        )
    }

    suspend fun emitMegaPlay(
        label: String,
        m3u8: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(
                source = "AnimeSky",
                name = label,
                url = signMegaPlayUrl(m3u8),
                type = ExtractorLinkType.M3U8
            ) {
                // the megaplay CDNs only accept Referer https://megaplay.buzz/
                // (missing trailing slash or any other origin -> 403).
                this.headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to referer.trimEnd('/').let { "$it/" }
                )
            }
        )
    }

    suspend fun emitAbyss(
        label: String,
        stream: SoraStream,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(
                source = "AnimeSky",
                name = label,
                url = stream.url,
                type = ExtractorLinkType.VIDEO
            ) {
                // the sssrr.org sora endpoint: Referer MUST be abyssplayer.com
                // and the request MUST NOT carry an Origin header (-> 404).
                this.headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to "$ABYSS/"
                )
                this.quality = stream.quality
            }
        )
    }

    // ================================================================== megaplay signed url

    private const val MEGAPLAY_TOKEN_KEY = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
    private const val MEGAPLAY_TOKEN_LIFETIME_SECONDS = 7L * 24L * 60L * 60L
    private val hexIdsRegex = Regex("""/([a-f0-9]{32})/([a-f0-9]{32})/""", RegexOption.IGNORE_CASE)

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun signMegaPlayUrl(url: String): String {
        val m = hexIdsRegex.find(url) ?: return url
        val expires = System.currentTimeMillis() / 1000L + MEGAPLAY_TOKEN_LIFETIME_SECONDS
        val payload = "$expires|${m.groupValues[1].lowercase()}/${m.groupValues[2].lowercase()}"
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(MEGAPLAY_TOKEN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val signature = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        val token = "${b64url(payload.toByteArray(Charsets.UTF_8))}.${b64url(signature)}"
        val sep = if (url.contains('?')) "&" else "?"
        return "$url${sep}token=$token"
    }

    // ================================================================== crypto helpers

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * The abyssplayer md5 wrapper treats numbers specially: the decimal
     * string is fed to the words converter as-is, so each DIGIT VALUE (not
     * its ascii code) becomes one byte. md5(248431304) is therefore
     * md5(bytes [2,4,8,4,3,1,3,0,4]).
     */
    private fun md5HexOfDigitBytes(n: Long): String {
        val digits = n.toString().map { (it - '0').toByte() }.toByteArray()
        val digest = MessageDigest.getInstance("MD5").digest(digits)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun aesCtr(data: ByteArray, key: ByteArray, iv: ByteArray, encrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    /** token = base64(base64(ct)) with every '=' stripped, exactly like the player JS. */
    private fun doubleB64(ct: ByteArray): String {
        val inner = Base64.encodeToString(ct, Base64.NO_WRAP).replace("=", "")
        return Base64.encodeToString(inner.toByteArray(Charsets.US_ASCII), Base64.NO_WRAP).replace("=", "")
    }

    /** ravok's ck arrives as literal "\xNN" escape sequences; turn them into chars. */
    private fun unescapeJsonHex(s: String): String =
        Regex("""\\x([0-9a-fA-F]{2})""").replace(s) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }

    /**
     * CryptoJSAesJson (brainfoolong/cryptojs-aes-php) used by ravok's MP4 mode:
     * ciphertext = base64(ct), salt = hex(s), key+iv derived with the OpenSSL
     * EVP_BytesToKey (MD5, one iteration) over the passphrase, AES-256-CBC.
     */
    object CryptoJsAes {
        fun decrypt(encryptedJson: String, passphrase: String): String? = runCatching {
            val obj = JSONObject(encryptedJson)
            val ct = Base64.decode(obj.getString("ct"), Base64.DEFAULT)
            val salt = hexToBytes(obj.optString("s").ifBlank { "" })
            val keyIv = evpKdf(passphrase.toByteArray(Charsets.UTF_8), salt)
            val key = keyIv.copyOfRange(0, 32)
            val iv = keyIv.copyOfRange(32, 48)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()

        private fun hexToBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

        /** OpenSSL EVP_BytesToKey with MD5 and a single iteration. */
        private fun evpKdf(password: ByteArray, salt: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var previous = ByteArray(0)
            while (out.size() < 48) {
                val md = MessageDigest.getInstance("MD5")
                md.update(previous)
                md.update(password)
                if (salt.isNotEmpty()) md.update(salt)
                previous = md.digest()
                out.write(previous)
            }
            return out.toByteArray().copyOf(48)
        }
    }

}
