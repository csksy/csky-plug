package com.vivarium

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

object VivariumMeta {
    const val SITE = "https://vivarium.st"
    const val TMDB = "https://jqy7jp5dms.itsmeowenthankyouforyourservice.online"
    val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
}

data class VivLink(
    val name: String,
    val url: String,
    val quality: Int,
)

data class VivSub(
    val url: String,
    val lang: String?,
    val label: String?,
)

data class VivStreamSet(
    val links: List<VivLink>,
    val subtitles: List<VivSub>,
)

object VivariumStreams {

    private const val TAG = "Vivarium"

    @Volatile
    private var edgeCookies: String? = null

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to VivariumMeta.UA,
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to VivariumMeta.SITE + "/",
        "Origin" to VivariumMeta.SITE,
    )

    private fun collectCookies(res: com.lagradost.nicehttp.NiceResponse): String {
        val jar = LinkedHashMap<String, String>()
        edgeCookies?.split(";")?.forEach { p ->
            val eq = p.trim().indexOf('=')
            if (eq > 0) jar[p.trim().substring(0, eq)] = p.trim().substring(eq + 1)
        }
        for (raw in res.headers.values("set-cookie")) {
            val pair = raw.substringBefore(";").trim()
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            jar[pair.substring(0, eq)] = pair.substring(eq + 1)
        }
        val joined = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
        edgeCookies = joined
        return joined
    }

    private fun apiHeaders(): MutableMap<String, String> {
        val h = baseHeaders().toMutableMap()
        edgeCookies?.takeIf { it.isNotBlank() }?.let { h["Cookie"] = it }
        h["x-ts"] = (System.currentTimeMillis() / 1000).toString()
        return h
    }

    fun esPathFor(id: Int, isMovie: Boolean, season: Int?, episode: Int?): String {
        val type = if (isMovie) "movie" else "tv"
        return buildString {
            append("/api/es?id=").append(id).append("&type=").append(type).append("&dubs=1")
            if (!isMovie) {
                append("&s=").append(season ?: 1).append("&e=").append(episode ?: 1)
            }
        }
    }

    suspend fun resolve(
        context: Context?,
        id: Int,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
    ): VivStreamSet? {
        val esPath = esPathFor(id, isMovie, season, episode)
        val pageUrl = if (isMovie) {
            VivariumMeta.SITE + "/m/" + id
        } else {
            VivariumMeta.SITE + "/s/" + id + "?s=" + (season ?: 1) + "&e=" + (episode ?: 1)
        }

        val direct = tryDirect(esPath, pageUrl)
        if (direct != null && direct.links.isNotEmpty()) return direct

        return withTimeoutOrNull(50_000L) {
            resolveViaWebView(context, esPath, pageUrl)
        }
    }

    // -------------------------------------------------------------- direct

    private suspend fun tryDirect(esPath: String, pageUrl: String): VivStreamSet? {
        return try {
            if (edgeCookies.isNullOrBlank()) {
                val home = app.get(VivariumMeta.SITE + "/", headers = baseHeaders(), timeout = 20L)
                collectCookies(home)
            }
            val res = app.get(
                VivariumMeta.SITE + esPath,
                headers = apiHeaders().also { it["Referer"] = pageUrl },
                timeout = 35L,
            )
            collectCookies(res)
            parseEs(res.text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "direct es failed: ${e.message}")
            null
        }
    }

    private fun parseEs(text: String): VivStreamSet? {
        if (!text.startsWith("event:")) return null
        val links = mutableListOf<VivLink>()
        val subs = mutableListOf<VivSub>()
        forEachSource(text) { provider, stream ->
            val url = stream.optString("url")
            if (!url.startsWith("/api/c?")) return@forEachSource
            links.add(VivLink(labelOf(provider, stream), VivariumMeta.SITE + url, rankOf(stream)))
            forEachSub(stream) { sub ->
                if (sub.url.startsWith("http")) subs.add(sub)
            }
        }
        return VivStreamSet(links, subs.distinctBy { it.url })
    }

    private inline fun forEachSource(text: String, block: (String, JSONObject) -> Unit) {
        for (block0 in text.split("\n\n")) {
            val line = block0.split("\n").firstOrNull { it.startsWith("data: ") } ?: continue
            val obj = try {
                JSONObject(line.substring(6))
            } catch (e: Exception) {
                continue
            }
            val streams = obj.optJSONArray("streams") ?: continue
            for (i in 0 until streams.length()) {
                val s = streams.optJSONObject(i) ?: continue
                block(obj.optString("provider"), s)
            }
        }
    }

    private inline fun forEachSub(stream: JSONObject, block: (VivSub) -> Unit) {
        val arr = stream.optJSONArray("subs") ?: return
        for (i in 0 until arr.length()) {
            val sub = arr.optJSONObject(i) ?: continue
            val u = sub.optString("url")
            if (u.startsWith("http")) {
                block(VivSub(u, sub.optString("lang").ifBlank { null }, sub.optString("label").ifBlank { null }))
            }
        }
    }

    private fun rankOf(stream: JSONObject): Int {
        val q = stream.optString("quality")
        return when {
            q.equals("4K", true) || q.contains("2160") -> Qualities.P2160.value
            q.contains("1440") -> Qualities.P1440.value
            q.contains("1080") -> Qualities.P1080.value
            q.contains("720") -> Qualities.P720.value
            q.contains("480") -> Qualities.P480.value
            q.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun labelOf(provider: String, stream: JSONObject): String {
        val q = stream.optString("quality").ifBlank { "Auto" }
        val bits = buildList {
            if (stream.optBoolean("hdr")) add("HDR")
            if (stream.optBoolean("hevc")) add("HEVC")
        }
        return buildString {
            append(provider.trim()).append(' ').append(q)
            if (bits.isNotEmpty()) append(' ').append(bits.joinToString("/"))
        }.trim()
    }

    // -------------------------------------------------------------- webview

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun resolveViaWebView(
        context: Context?,
        esPath: String,
        pageUrl: String,
    ): VivStreamSet? {
        val ctx = context ?: return null
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val settled = AtomicBoolean(false)
                var webView: WebView? = null
                var attempts = 0

                fun finish(result: VivStreamSet?) {
                    if (settled.compareAndSet(false, true)) {
                        Handler(Looper.getMainLooper()).post {
                            try {
                                webView?.destroy()
                            } catch (_: Exception) {
                            }
                        }
                        cont.resume(result)
                    }
                }

                try {
                    webView = WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.userAgentString = VivariumMeta.UA

                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                                val msg = m?.message() ?: return true
                                if (msg.startsWith("VIVARIUM_RESULT:")) {
                                    finish(buildLinks(msg.substringAfter("VIVARIUM_RESULT:")))
                                } else if (msg.startsWith("VIVARIUM_RETRY:")) {
                                    attempts++
                                    // the site takes a moment before the edge trusts the
                                    // session, run the script again after a pause
                                    if (attempts < 3) {
                                        Handler(Looper.getMainLooper()).postDelayed({
                                            if (!settled.get()) evaluateJavascript(esScript(esPath)) { }
                                        }, 4000L)
                                    }
                                } else if (msg.startsWith("VIVARIUM_ERROR:")) {
                                    Log.d(TAG, "webview es: ${msg.substringAfter("VIVARIUM_ERROR:")}")
                                }
                                return true
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (settled.get()) return
                                view?.postDelayed({
                                    if (!settled.get()) {
                                        view.evaluateJavascript(esScript(esPath)) { }
                                    }
                                }, 3500L)
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                errorCode: Int,
                                description: String?,
                                failingUrl: String?,
                            ) {
                                // a 404 on the synthetic id-only page url is fine, the
                                // script still runs against the right origin
                            }
                        }
                    }

                    webView.loadUrl(pageUrl)

                    Handler(Looper.getMainLooper()).postDelayed({
                        finish(null)
                    }, 45_000L)

                    cont.invokeOnCancellation {
                        Handler(Looper.getMainLooper()).post {
                            try {
                                webView?.destroy()
                            } catch (_: Exception) {
                            }
                        }
                    }
                } catch (e: Exception) {
                    finish(null)
                }
            }
        }
    }

    internal fun esScript(esPath: String): String = """
        (function(){
          try{
            var ts = String(Math.floor(Date.now()/1000));
            fetch(${esPath.toJson()}, {headers:{'x-ts':ts}})
              .then(function(r){return r.text()})
              .then(function(text){
                var out = {streams:[], playlists:[]};
                var blocks = text.split('\n\n');
                for (var i = 0; i < blocks.length; i++){
                  var lines = blocks[i].split('\n');
                  var line = null;
                  for (var j = 0; j < lines.length; j++){
                    if (lines[j].indexOf('data: ') === 0){ line = lines[j]; break; }
                  }
                  if (!line) continue;
                  try{
                    var obj = JSON.parse(line.slice(6));
                    if (obj.streams){
                      for (var k = 0; k < obj.streams.length; k++){
                        obj.streams[k].provider = obj.provider;
                        out.streams.push(obj.streams[k]);
                      }
                    }
                  }catch(e){}
                }
                if (!out.streams.length){
                  console.log('VIVARIUM_RETRY:' + text.slice(0, 60));
                  return;
                }
                var fetches = out.streams.map(function(s){
                  return fetch(s.url, {headers:{'x-ts':ts}})
                    .then(function(r){return r.text()})
                    .then(function(t){
                      out.playlists.push({u:s.url, m:t.slice(0,6000)});
                    })
                    .catch(function(e){
                      out.playlists.push({u:s.url, m:''});
                    });
                });
                Promise.all(fetches).then(function(){
                  console.log('VIVARIUM_RESULT:' + JSON.stringify(out));
                });
              })
              .catch(function(e){
                console.log('VIVARIUM_ERROR:' + (e && e.message || e));
              });
          }catch(e){
            console.log('VIVARIUM_ERROR:' + (e && e.message || e));
          }
        })();
        true;
    """.trimIndent()

    // -------------------------------------------------------------- links

    private data class WebPayload(
        val streams: List<WebStream>?,
        val playlists: List<WebPlaylist>?,
    )

    private data class WebStream(
        @JsonProperty("url") val url: String?,
        @JsonProperty("provider") val provider: String?,
        @JsonProperty("quality") val quality: String?,
        @JsonProperty("hdr") val hdr: Boolean?,
        @JsonProperty("hevc") val hevc: Boolean?,
        @JsonProperty("subs") val subs: List<WebSub>?,
    )

    private data class WebSub(
        @JsonProperty("url") val url: String?,
        @JsonProperty("lang") val lang: String?,
        @JsonProperty("label") val label: String?,
    )

    private data class WebPlaylist(
        @JsonProperty("u") val u: String?,
        @JsonProperty("m") val m: String?,
    )

    private fun buildLinks(json: String): VivStreamSet? {
        return try {
            val payload = parseJson<WebPayload>(json)
            val playlistByu = payload.playlists.orEmpty().associate { (it.u ?: "") to (it.m ?: "") }
            val links = mutableListOf<VivLink>()
            val subs = mutableListOf<VivSub>()

            payload.streams.orEmpty().forEach { s ->
                val path = s.url ?: return@forEach
                if (!path.startsWith("/api/c?")) return@forEach

                val label = labelOf(
                    s.provider ?: "?",
                    JSONObject().apply {
                        put("quality", s.quality ?: "")
                        put("hdr", s.hdr ?: false)
                        put("hevc", s.hevc ?: false)
                    },
                )
                val rank = rankOf(JSONObject().apply { put("quality", s.quality ?: "") })

                // a master that points at CDN mirrors gives us an url the player
                // can fetch without going through the site edge again
                val head = playlistByu[path] ?: ""
                val cdnVariant = pickCdnVariant(head, rank)
                val url = cdnVariant ?: (VivariumMeta.SITE + path)
                links.add(VivLink(label, url, rank))

                s.subs.orEmpty().forEach { sub ->
                    if (sub.url?.startsWith("http") == true) {
                        subs.add(VivSub(sub.url, sub.lang, sub.label))
                    }
                }
            }
            VivStreamSet(links, subs.distinctBy { it.url })
        } catch (e: Exception) {
            Log.d(TAG, "link build: ${e.message}")
            null
        }
    }

    /**
     * Masters served by some providers (Hermes, Hemera) reference plain CDN
     * mirrors instead of the site edge. Those variant urls keep working from
     * any http client, so prefer them over the edge url. Media playlists that
     * only exist behind the edge are left as-is.
     */
    private fun pickCdnVariant(master: String, wanted: Int): String? {
        if (!master.contains("#EXT-X-STREAM-INF")) return null
        var pending: String? = null
        var best: Pair<Int, String>? = null
        for (line in master.split("\n")) {
            val l = line.trim()
            if (l.startsWith("#EXT-X-STREAM-INF")) {
                pending = l
            } else if (l.startsWith("http") && pending != null) {
                if (l.contains(".online/") || l.contains(".space/")) {
                    val height = Regex("RESOLUTION=(\\d+)x(\\d+)").find(pending)
                        ?.groupValues?.get(2)?.toIntOrNull() ?: 0
                    val score = if (wanted > 0) -kotlin.math.abs(height - wanted) else height
                    if (best == null || score > best!!.first) best = score to l
                }
                pending = null
            }
        }
        return best?.second
    }
}
