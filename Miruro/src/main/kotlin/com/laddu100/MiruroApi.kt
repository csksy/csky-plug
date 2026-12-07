package com.laddu100

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume

object MiruroApi {

    const val DEFAULT_DOMAIN = "https://www.miruro.to"
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36"

    // the catalog answers binary payloads: xor with this key then gunzip,
    // the web client decodes them the exact same way
    private val CATALOG_KEY = "miruro/catalog".toByteArray(Charsets.US_ASCII)

    private const val RAIL_LIMIT = 24
    private const val EPISODES_LIMIT = 10000
    private const val LIST_TTL_MS = 5 * 60 * 1000L
    private const val PLAY_TTL_MS = 2 * 60 * 1000L

    private val DOMAINS = listOf(
        "https://www.miruro.to",
        "https://www.miruro.tv",
        "https://www.miruro.ru",
        "https://www.miruro.bz",
        "https://www.miruro.cx"
    )

    @Volatile
    private var lastGoodDomain: String? = null

    private data class CachedBody(val text: String, val at: Long, val ttl: Long)

    private val cache = ConcurrentHashMap<String, CachedBody>()
    private val directFailedAt = ConcurrentHashMap<String, Long>()

    private fun cacheGet(path: String): String? {
        val hit = cache[path] ?: return null
        if (System.currentTimeMillis() - hit.at > hit.ttl) {
            cache.remove(path)
            return null
        }
        return hit.text
    }

    private fun cachePut(path: String, text: String) {
        cache[path] = CachedBody(
            text,
            System.currentTimeMillis(),
            if (path.contains("/play")) PLAY_TTL_MS else LIST_TTL_MS
        )
        if (cache.size > 64) cache.clear()
    }

    private suspend fun domains(): List<String> {
        val override = try {
            FirebaseDomainHelper.getDomain("miruro")
        } catch (_: Exception) {
            null
        }
        val list = mutableListOf<String>()
        override?.removeSuffix("/")?.takeIf { it.startsWith("http") }?.let { list.add(it) }
        for (domain in DOMAINS) {
            if (domain !in list) list.add(domain)
        }
        val preferred = lastGoodDomain
        return if (preferred != null && preferred in list) {
            list.sortedByDescending { it == preferred }
        } else {
            list
        }
    }

    private fun decodeBytes(raw: ByteArray): String? {
        if (raw.isEmpty()) return null
        if (raw[0] == '{'.code.toByte() || raw[0] == '['.code.toByte()) {
            return String(raw, Charsets.UTF_8)
        }
        val plain = ByteArray(raw.size) {
            (raw[it].toInt() xor CATALOG_KEY[it % CATALOG_KEY.size].toInt()).toByte()
        }
        if (plain.size > 2 && plain[0] == 0x1f.toByte() && plain[1] == 0x8b.toByte()) {
            return try {
                GZIPInputStream(ByteArrayInputStream(plain)).use {
                    it.readBytes().toString(Charsets.UTF_8)
                }
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun directHeaders(domain: String): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Referer" to "$domain/",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        try {
            CookieManager.getInstance().getCookie("$domain/")?.takeIf { it.isNotBlank() }
                ?.let { headers["Cookie"] = it }
        } catch (_: Exception) {
        }
        return headers
    }

    private suspend fun directFetch(domain: String, path: String): String? {
        val response = app.get(
            domain + path,
            headers = directHeaders(domain),
            timeout = 15_000L
        )
        if (response.code != 200) return null
        return decodeBytes(response.body.bytes())
    }

    suspend fun fetch(path: String): String {
        cacheGet(path)?.let { return it }

        var lastError: Exception? = null
        val now = System.currentTimeMillis()
        for (domain in domains()) {
            val failedRecently = directFailedAt[domain]?.let { now - it < 10 * 60_000L } == true
            if (failedRecently) continue
            try {
                val text = directFetch(domain, path)
                if (!text.isNullOrBlank()) {
                    lastGoodDomain = domain
                    directFailedAt.remove(domain)
                    cachePut(path, text)
                    return text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
            directFailedAt[domain] = now
        }

        // the zone only lets a real browser through, so the catalog is read
        // from inside the site's own page when plain requests are challenged
        for (domain in domains().take(2)) {
            val web = try {
                MiruroWeb.fetch(domain, path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                null
            }
            if (!web.isNullOrBlank()) {
                val trimmed = web.trimStart()
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    lastGoodDomain = domain
                    directFailedAt.remove(domain)
                    cachePut(path, web)
                    return web
                }
            }
        }
        throw lastError ?: Exception("Miruro is unreachable")
    }

    suspend fun trending(): MiruroListPage =
        parseJson(fetch("/api/v1/anime/trending?limit=$RAIL_LIMIT&status=RELEASING"))

    suspend fun popular(cursor: String?): MiruroListPage =
        list("/api/v1/anime?sort=-popularity&limit=$RAIL_LIMIT", cursor)

    suspend fun recent(cursor: String?): MiruroListPage =
        list("/api/v1/anime?sort=-updated_at&limit=$RAIL_LIMIT", cursor)

    suspend fun topRated(cursor: String?): MiruroListPage =
        list("/api/v1/anime?sort=-score&limit=$RAIL_LIMIT", cursor)

    suspend fun movies(cursor: String?): MiruroListPage =
        list("/api/v1/anime?format=MOVIE&sort=-score&limit=$RAIL_LIMIT", cursor)

    suspend fun search(query: String, cursor: String?): MiruroListPage =
        list("/api/v1/anime?q=${java.net.URLEncoder.encode(query, "UTF-8")}&limit=$RAIL_LIMIT", cursor)

    private suspend fun list(path: String, cursor: String?): MiruroListPage {
        val sep = if ("?" in path) "&" else "?"
        val full = if (cursor != null) "$path${sep}cursor=$cursor" else path
        return parseJson(fetch(full))
    }

    suspend fun detail(id: String): MiruroAnime =
        parseJson(fetch("/api/v1/anime/$id"))

    suspend fun episodes(id: String): List<MiruroEpisode> =
        parseJson<MiruroEpisodesPage>(fetch("/api/v1/anime/$id/episodes?limit=$EPISODES_LIMIT")).data

    suspend fun play(id: String, episode: Int): MiruroPlay =
        parseJson(fetch("/api/v1/anime/$id/episodes/$episode/play"))
}

object MiruroWeb {

    @Volatile
    private var context: Context? = null

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var loadedDomain: String? = null

    private val handler = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        this.context = context
    }

    private fun decodeScript(path: String): String = """
        (function(){
          window.__mr = null; window.__mrErr = null;
          fetch('$path', {credentials:'same-origin', cache:'no-store'})
            .then(function(r){ return r.arrayBuffer(); })
            .then(function(b){
              var u = new Uint8Array(b);
              var k = new TextEncoder().encode('miruro/catalog');
              var p = new Uint8Array(u.length);
              for (var i = 0; i < u.length; i++) p[i] = u[i] ^ k[i % k.length];
              function done(t){ window.__mr = btoa(unescape(encodeURIComponent(t))); }
              if (p[0] === 0x1f && p[1] === 0x8b) {
                new Response(new Blob([p]).stream().pipeThrough(new DecompressionStream('gzip')))
                  .text().then(done).catch(function(e){ window.__mrErr = String(e); });
              } else { done(new TextDecoder().decode(p)); }
            }).catch(function(e){ window.__mrErr = String(e); });
          return '';
        })()
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun readyWebView(domain: String): WebView? {
        val existing = webView
        if (existing != null && loadedDomain == domain) return existing
        val context = context ?: return null
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                fun checkReady(view: WebView) {
                    if (!cont.isActive) return
                    view.evaluateJavascript("(function(){return document.title})()") { value ->
                        if (!cont.isActive) return@evaluateJavascript
                        val title = value?.removeSurrounding("\"")?.lowercase().orEmpty()
                        if (title.contains("just a moment") || title.contains("attention required") ||
                            title.contains("cloudflare") || title.contains("blocked")
                        ) {
                            handler.postDelayed({ checkReady(view) }, 900L)
                        } else {
                            webView = view
                            loadedDomain = domain
                            cont.resume(view)
                        }
                    }
                }
                val created = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = MiruroApi.USER_AGENT
                    CookieManager.getInstance().setAcceptCookie(true)
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            handler.postDelayed({ checkReady(view) }, 900L)
                        }
                    }
                }
                created.loadUrl("$domain/?_mr=${System.currentTimeMillis()}")
                handler.postDelayed({
                    if (cont.isActive) cont.resume(null)
                }, 25_000L)
            }
        }
    }

    suspend fun fetch(domain: String, path: String): String? {
        val first = try {
            fetchWith(domain, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (first != null) return first
        // a webview that the system reclaimed has to be rebuilt once
        webView = null
        loadedDomain = null
        return try {
            fetchWith(domain, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchWith(domain: String, path: String): String? {
        val view = readyWebView(domain) ?: return null
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                try {
                    view.evaluateJavascript(decodeScript(path)) {}
                } catch (_: Exception) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                poll(view, cont, System.currentTimeMillis())
            }
        }
    }

    private fun poll(view: WebView, cont: kotlinx.coroutines.CancellableContinuation<String?>, started: Long) {
        if (!cont.isActive) return
        if (System.currentTimeMillis() - started > 20_000L) {
            cont.resume(null)
            return
        }
        view.evaluateJavascript(
            "(function(){if(window.__mr)return window.__mr;if(window.__mrErr)return 'ERROR:'+window.__mrErr;return null})()"
        ) { value ->
            if (!cont.isActive) return@evaluateJavascript
            val text = value?.trim()?.removeSurrounding("\"")
            if (text.isNullOrEmpty() || text == "null") {
                handler.postDelayed({ poll(view, cont, started) }, 400L)
                return@evaluateJavascript
            }
            if (text.startsWith("ERROR:")) {
                cont.resume(null)
                return@evaluateJavascript
            }
            val decoded = try {
                String(Base64.decode(text, Base64.DEFAULT), Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
            cont.resume(decoded)
        }
    }
}
