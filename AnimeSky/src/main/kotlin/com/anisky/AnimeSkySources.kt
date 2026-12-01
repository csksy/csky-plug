package com.anisky

import android.util.Base64
import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.NiceResponse
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.SubtitleFile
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
 * Every episode page carries up to two player options:
 *  - options-0: a direct FirePlayer embed on ravok.buzz (HLS with 7 selectable
 *    audio renditions - jpn/eng/hin/tam/tel/kan/mal - and 240p..1080p variants)
 *  - options-1: an animesky.app/as-cdn/clone/multi-lang-plyr.php iframe whose
 *    base64 payload lists one abyssplayer.com slug per language; the abyss embed
 *    stores its whole config AES-256-CTR encrypted in `const datas = "..."`
 *    (key = md5hex ascii of "user_id:slug:md5_id", IV = key[0..16]) and the
 *    decrypted config carries direct range-request MP4 urls (fristDatas).
 *
 * Both are implemented so episodes keep working when a show only ships one of
 * the two options (e.g. Pokemon Sun & Moon has abyss only).
 */
object AnimeSkySources {

    const val SITE = "https://animesky.app"
    const val RAVOK = "https://ravok.buzz"
    const val ABYSS = "https://abyssplayer.com"

    private val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"

    private val cfKillers = ConcurrentHashMap<String, CloudflareKiller>()

    private fun headers(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", UA)
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.7")
        if (referer != null) put("Referer", referer)
    }

    private fun isCfChallenge(res: NiceResponse): Boolean {
        if (res.headers["cf-mitigated"] == "challenge") return true
        val body = try { res.text.lowercase() } catch (_: Exception) { "" }
        return (body.contains("just a moment") && body.contains("challenge-platform")) ||
            body.contains("checking your browser")
    }

    /** animesky.app sits behind Cloudflare; plain requests normally pass, but
     *  fall back to the shared CloudflareKiller when a challenge is served. */
    suspend fun fetch(url: String, referer: String? = null): String? {
        val plain = runCatching {
            app.get(url, headers = headers(referer), timeout = 25L)
        }.getOrNull()
        if (plain != null && plain.code == 200 && !isCfChallenge(plain)) return plain.text

        val host = runCatching { URI(url).host }.getOrNull() ?: return plain?.text
        val killer = cfKillers.getOrPut(host) { CloudflareKiller() }
        return runCatching {
            val solved = app.get(url, headers = headers(referer), interceptor = killer, timeout = 90L)
            if (solved.code == 200 && !isCfChallenge(solved)) solved.text else null
        }.getOrNull()
    }

    private fun cookieOf(res: NiceResponse): String =
        res.headers.values("set-cookie").joinToString("; ") { it.substringBefore(";") }

    // ================================================================== ravok

    /**
     * FirePlayer chain: /video/<hash> (session cookie) ->
     * POST /player/index.php?data=<hash>&do=getVideo (hash + r referer) ->
     * JSON { hls, videoSource, videoSources, ck }.
     * HLS masters with TYPE=AUDIO renditions are emitted as a single link so
     * ExoPlayer keeps audio + language selection; variant masters are split
     * per quality. MP4-only videos decrypt videoSources with CryptoJSAesJson(ck).
     */
    class RavokStream(val label: String, val url: String, val quality: Int, val isHls: Boolean)

    suspend fun resolveRavok(
        videoUrl: String,
        referer: String = "$SITE/",
        labelPrefix: String = "AnimeSky",
        seenUrls: MutableSet<String>? = null
    ): List<RavokStream> {
        val hash = Regex("""/video/([a-f0-9]+)""").find(videoUrl)?.groupValues?.get(1)
            ?: return emptyList()

        val page = runCatching {
            app.get(videoUrl, headers = headers(referer), timeout = 25L)
        }.getOrNull() ?: return emptyList()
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
        }.getOrNull() ?: return emptyList()

        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return emptyList()

        // MP4 mode: videoSources[] encrypted with CryptoJSAesJson + ck
        if (!json.optBoolean("hls", true)) {
            val ck = unescapeJsonHex(json.optString("ck"))
            val sources = json.optJSONArray("videoSources") ?: JSONArray()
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
        val master = json.optString("videoSource").takeIf { it.startsWith("http") }
            ?: json.optString("securedLink").takeIf { it.startsWith("http") }
            ?: return emptyList()

        // The master link is IP-bound by nginx secure_link and the sandbox
        // sometimes rotates egress IPs; retry a few times before giving up.
        var masterText: String? = null
        repeat(4) {
            if (masterText != null) return@repeat
            masterText = runCatching {
                val r = app.get(master, headers = mapOf("User-Agent" to UA, "Cookie" to cookie), timeout = 20L)
                if (r.code == 200) r.text else null
            }.getOrNull()
        }

        val text = masterText
        if (text == null || !text.startsWith("#EXTM3U")) {
            return listOf(RavokStream("$labelPrefix (Multi-Audio)", master, Qualities.Unknown.value, true))
        }

        // audio renditions present -> one link, ExoPlayer keeps language selection
        if (Regex("""#EXT-X-MEDIA:TYPE=AUDIO[^\r\n]*URI=""").containsMatchIn(text)) {
            val best = bestHeight(text)
            return listOf(
                RavokStream(
                    "$labelPrefix (Multi-Audio)",
                    master,
                    if (best > 0) best else Qualities.Unknown.value,
                    true
                )
            )
        }

        // plain variant master -> one link per quality
        val base = master.substringBefore('?').substringBeforeLast('/') + "/"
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
                                true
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
            out.add(RavokStream("$labelPrefix (Multi-Audio)", master, if (best > 0) best else Qualities.Unknown.value, true))
        }
        return out.filter { seenUrls == null || seenUrls.add(it.url) }
    }

    private fun bestHeight(master: String): Int =
        Regex("""RESOLUTION=\d+x(\d+)""").findAll(master).maxOfOrNull { it.groupValues[1].toIntOrNull() ?: 0 } ?: 0

    /** Emit ravok streams through the shared callback. */
    suspend fun emitRavok(
        videoUrl: String,
        referer: String,
        labelPrefix: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        for (s in resolveRavok(videoUrl, referer, labelPrefix, seenUrls)) {
            callback(
                newExtractorLink(
                    source = "AnimeSky",
                    name = s.label,
                    url = s.url,
                    type = if (s.isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    // stream cdn rejects requests that lack a browser UA and Accept header
                    this.headers = mapOf(
                        "Accept" to "*/*",
                        "User-Agent" to UA
                    )
                }
            )
            found = true
        }
        return found
    }

    // ================================================================== abyss

    class AbyssQuality(val label: String, val url: String, val quality: Int)

    /**
     * abyssplayer.com/<slug>: the embed page carries the player config in
     * `const datas = "<base64 json>"`; media decrypts with AES-256-CTR using
     * key = ascii(md5hex("user_id:slug:md5_id")) and IV = key[0..16], yielding
     * { mp4: { sources[], domains[], fristDatas[] } } with direct range MP4 urls.
     * The CDN requires Origin/Referer = https://abyssplayer.com on every request.
     */
    suspend fun resolveAbyss(embedUrl: String, referer: String = "$SITE/"): List<AbyssQuality> {
        val html = fetch(embedUrl, referer) ?: return emptyList()
        val datasB64 = Regex("""const\s+datas\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: return emptyList()

        val obj = runCatching {
            val raw = Base64.decode(datasB64, Base64.DEFAULT)
            JSONObject(String(raw, Charsets.ISO_8859_1))
        }.getOrNull() ?: return emptyList()

        val slug = obj.optString("slug")
        val md5Id = obj.optLong("md5_id", 0L)
        val userId = obj.optLong("user_id", 0L)
        if (slug.isBlank() || md5Id == 0L || userId == 0L) return emptyList()

        val media = obj.optString("media")
        if (media.isBlank()) return emptyList()

        val keyHex = md5Hex("$userId:$slug:$md5Id")
        val key = keyHex.toByteArray(Charsets.US_ASCII) // 32 bytes
        val plaintext = runCatching {
            aesCtrDecrypt(media.toByteArray(Charsets.ISO_8859_1), key, key.copyOfRange(0, 16))
        }.getOrNull() ?: return emptyList()

        val mediaJson = runCatching {
            JSONObject(String(plaintext, Charsets.UTF_8))
        }.getOrNull() ?: return emptyList()

        val mp4 = mediaJson.optJSONObject("mp4") ?: return emptyList()
        val labels = HashMap<Pair<Long, Long>, String>()
        val sources = mp4.optJSONArray("sources") ?: JSONArray()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            if (!s.optBoolean("status", false)) continue
            labels[Pair(s.optLong("res_id"), s.optLong("size"))] = s.optString("label")
        }

        val out = mutableListOf<AbyssQuality>()
        val frist = mp4.optJSONArray("fristDatas") ?: JSONArray()
        for (i in 0 until frist.length()) {
            val f = frist.optJSONObject(i) ?: continue
            val url = f.optString("url").takeIf { it.startsWith("http") } ?: continue
            val label = labels[Pair(f.optLong("res_id"), f.optLong("size"))].orEmpty()
            val q = Regex("""(\d{3,4})""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Qualities.Unknown.value
            out.add(AbyssQuality(label, url, q))
        }
        return out.distinctBy { it.url }
    }

    suspend fun emitAbyss(
        embedUrl: String,
        language: String,
        referer: String,
        seenUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        for (q in resolveAbyss(embedUrl, referer)) {
            if (!seenUrls.add(q.url)) continue
            val label = buildString {
                append(language)
                if (q.label.isNotBlank()) append(" • ${q.label}")
            }
            callback(
                newExtractorLink(
                    source = "AnimeSky",
                    name = label,
                    url = q.url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.headers = mapOf(
                        "User-Agent" to UA,
                        "Origin" to ABYSS,
                        "Referer" to "$ABYSS/"
                    )
                    this.quality = q.quality
                }
            )
            found = true
        }
        return found
    }

    // ================================================================== crypto helpers

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun aesCtrDecrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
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
            val result = out.toByteArray()
            return result.copyOf(48)
        }
    }

}
