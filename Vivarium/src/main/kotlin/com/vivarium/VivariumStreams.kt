package com.vivarium

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

object VivariumMeta {
    const val SITE = "https://vivarium.st"
    const val TMDB = "https://jqy7jp5dms.itsmeowenthankyouforyourservice.online"
    val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36"
}

class VivLink(val name: String, val url: String, val quality: Int)

class VivSub(val url: String, val label: String?)

class VivStreamSet(val links: List<VivLink>, val subtitles: List<VivSub>, val cookies: String? = null)

object VivariumStreams {

    private const val TAG = "Vivarium"

    suspend fun resolve(
        context: Context?,
        id: Int,
        isMovie: Boolean,
        season: Int?,
        episode: Int?,
    ): VivStreamSet? {
        val ctx = context ?: return null
        val s = season ?: 1
        val e = episode ?: 1
        val watchUrl = if (isMovie) {
            "${VivariumMeta.SITE}/m/$id?w=1"
        } else {
            "${VivariumMeta.SITE}/s/$id?s=$s&e=$e&w=1"
        }
        return try {
            withTimeoutOrNull(90_000L) {
                withContext(Dispatchers.Main) {
                    runInWebView(ctx, watchUrl)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "resolve: ${e.message}")
            null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runInWebView(ctx: Context, watchUrl: String): VivStreamSet? {
        return suspendCancellableCoroutine { cont ->
            val settled = AtomicBoolean(false)
            val harvested = AtomicBoolean(false)
            val recorded = ConcurrentLinkedQueue<String>()
            var webView: WebView? = null

            fun finish(payload: String?) {
                if (settled.compareAndSet(false, true)) {
                    val cookies = try {
                        CookieManager.getInstance().getCookie(VivariumMeta.SITE)
                    } catch (_: Exception) {
                        null
                    }
                    Handler(Looper.getMainLooper()).post {
                        try {
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                    }
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        val set = parseResult(payload, cookies, recorded.toList())
                        cont.resume(set)
                    }
                }
            }

            try {
                webView = WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.userAgentString = VivariumMeta.UA
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(m: ConsoleMessage?): Boolean {
                            val msg = m?.message() ?: return true
                            if (msg.startsWith("VIVARIUM_RESULT:")) {
                                finish(msg.substringAfter("VIVARIUM_RESULT:"))
                            }
                            return true
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: android.webkit.WebResourceRequest
                        ): android.webkit.WebResourceResponse? {
                            val url = request.url.toString()
                            if (url.contains("/api/c?")) recorded.add(url)
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                            view.evaluateJavascript(muteScript()) {}
                            view.evaluateJavascript(hookScript()) {}
                        }

                        override fun onPageFinished(view: WebView, url: String?) {
                            super.onPageFinished(view, url)
                            if (url != null && url.startsWith(VivariumMeta.SITE) &&
                                harvested.compareAndSet(false, true)
                            ) {
                                view.postDelayed({
                                    view.evaluateJavascript(hookScript()) {}
                                    view.evaluateJavascript(harvestScript()) { }
                                }, 1200L)
                            }
                        }
                    }

                    class Bridge {
                        @JavascriptInterface
                        fun done(json: String) {
                            finish(json)
                        }
                    }
                    addJavascriptInterface(Bridge(), "VivBridge")
                }

                webView.loadUrl(watchUrl)
                Handler(Looper.getMainLooper()).postDelayed({ finish(null) }, 84_000L)

                cont.invokeOnCancellation {
                    Handler(Looper.getMainLooper()).post {
                        try {
                            webView.destroy()
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (e: Exception) {
                finish(null)
            }
        }
    }

    private suspend fun parseResult(
        payload: String?,
        cookies: String?,
        recorded: List<String>
    ): VivStreamSet? {
        if (payload.isNullOrBlank()) return recoverMasters(recorded, cookies)
        return try {
            val obj = JSONObject(payload)
            val links = mutableListOf<VivLink>()
            val arr = obj.optJSONArray("links")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val l = arr.optJSONObject(i) ?: continue
                    val url = l.optString("u")
                    if (!url.startsWith("http")) continue
                    links.add(VivLink(l.optString("n"), url, l.optInt("q")))
                }
            }
            val subs = mutableListOf<VivSub>()
            val sarr = obj.optJSONArray("subs")
            if (sarr != null) {
                for (i in 0 until sarr.length()) {
                    val s = sarr.optJSONObject(i) ?: continue
                    val url = s.optString("u")
                    if (!url.startsWith("http")) continue
                    subs.add(VivSub(url, s.optString("l").ifBlank { null }))
                }
            }
            if (links.isEmpty()) recoverMasters(recorded, cookies)
            else VivStreamSet(links, subs, cookies)
        } catch (e: Exception) {
            Log.d(TAG, "parse: ${e.message}")
            recoverMasters(recorded, cookies)
        }
    }

    // page hooks can miss worker requests, so the webview log is replayed
    private suspend fun recoverMasters(recorded: List<String>, cookies: String?): VivStreamSet? {
        val headers = headers(cookies)
        val links = mutableListOf<VivLink>()
        for (url in recorded.distinct()) {
            if (!url.startsWith("http")) continue
            val body = try {
                com.lagradost.cloudstream3.app.get(url, headers = headers, timeout = 15_000L).text
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (!body.contains("#EXT-X-STREAM-INF")) continue
            if (links.any { it.url == url }) continue
            var quality = 0
            val re = Regex("""RESOLUTION=\d+x(\d+)""")
            for (m in re.findAll(body)) quality = maxOf(quality, m.groupValues[1].toIntOrNull() ?: 0)
            links.add(VivLink("Vivarium ${links.size + 1}", url, quality))
            if (links.size >= 12) break
        }
        return if (links.isEmpty()) null else VivStreamSet(links, emptyList(), cookies)
    }

    // only master playlists carry both video and audio renditions
    private fun muteScript(): String = """
        (function(){
          if (window.__vivMuted) return;
          window.__vivMuted = true;
          function all(root){
            var out = [].slice.call(root.querySelectorAll('video'));
            var els = root.querySelectorAll('*');
            for (var i = 0; i < els.length; i++) {
              if (els[i].shadowRoot) out = out.concat(all(els[i].shadowRoot));
            }
            return out;
          }
          function mute(){
            var vs = all(document);
            for (var i = 0; i < vs.length; i++) vs[i].muted = true;
          }
          mute();
          setInterval(mute, 500);
          try {
            new MutationObserver(mute).observe(document.documentElement, {childList: true, subtree: true});
          } catch (e) {}
        })();
    """.trimIndent()

    private fun hookScript(): String = """
        (function(){
          if (window.__vivHooked) return;
          window.__vivHooked = true;
          window.__cap = [];
          window.__masters = [];
          window.__masterBody = {};
          window.__os = '';
          function abs(u){ try { return new URL(u, location.href).href; } catch (e) { return u; } }
          function cap(u){ u = abs(u); if (window.__cap.indexOf(u) === -1) window.__cap.push(u); }
          function body(u, t){
            if (t.indexOf('#EXT-X-STREAM-INF') !== -1) {
              if (window.__masters.indexOf(u) === -1) window.__masters.push(u);
              window.__masterBody[u] = t;
            }
          }
          var of = window.fetch;
          window.fetch = function(input, init){
            var url = abs(typeof input === 'string' ? input : (input && input.url) || '');
            var pr = of.apply(this, arguments);
            if (url.indexOf('/api/c?') === -1 && url.indexOf('/api/os') === -1) return pr;
            return pr.then(function(r){
              try {
                var c = r.clone();
                c.text().then(function(t){
                  if (url.indexOf('/api/c?') !== -1) body(url, t);
                  else window.__os = t;
                }).catch(function(){});
              } catch (e) {}
              return r;
            });
          };
          if (window.Worker) {
            var op = Worker.prototype.postMessage;
            Worker.prototype.postMessage = function(msg){
              try {
                var s = typeof msg === 'string' ? msg : JSON.stringify(msg);
                var m = /https?:\/\/[^"'\\\s]+\/api\/c\?[^\s"'\\]+/.exec(s);
                if (m) cap(abs(m[0]));
              } catch (e) {}
              return op.apply(this, arguments);
            };
          }
          var oo = XMLHttpRequest.prototype.open;
          XMLHttpRequest.prototype.open = function(m, u){
            try {
              var url = String(u);
              if (url.indexOf('/api/c?') !== -1) {
                cap(url);
                this.addEventListener('load', function(){
                  try {
                    var t = this.responseText || '';
                    if (!t && this.response instanceof ArrayBuffer) {
                      t = new TextDecoder().decode(this.response);
                    }
                    body(url, t);
                  } catch (e) {}
                });
              } else if (url.indexOf('/api/os') !== -1) {
                this.addEventListener('load', function(){
                  try { window.__os = this.responseText || ''; } catch (e) {}
                });
              }
            } catch (e) {}
            return oo.apply(this, arguments);
          };
        })();
    """.trimIndent()

    private fun harvestScript(): String = """
        (async function(){
          var SITE = 'https://vivarium.st';
          var out = {links: [], subs: []};
          function sleep(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }
          function vis(e){ return e && e.offsetParent !== null; }
          function txt(e){ return (e.innerText || e.textContent || '').trim(); }
          function abs(u){ return u.indexOf('http') === 0 ? u : SITE + u; }
          function done(o){
            var s = JSON.stringify(o);
            try { window.VivBridge.done(s); } catch (e) {}
            console.log('VIVARIUM_RESULT:' + s);
            return s;
          }

          var settings = null;
          for (var w = 0; w < 60; w++) {
            settings = document.querySelector('button[aria-label="Settings"]');
            if (settings && vis(settings)) break;
            await sleep(500);
          }
          if (!settings) return done(out);

          function allVideos(root){
            var out = [].slice.call(root.querySelectorAll('video'));
            var els = root.querySelectorAll('*');
            for (var i = 0; i < els.length; i++) {
              if (els[i].shadowRoot) out = out.concat(allVideos(els[i].shadowRoot));
            }
            return out;
          }
          function muteAll(){
            var vs = allVideos(document);
            for (var i = 0; i < vs.length; i++) vs[i].muted = true;
          }
          muteAll();
          var vids = allVideos(document);
          for (var vi = 0; vi < vids.length; vi++) {
            if (vids[vi].paused) { try { vids[vi].play(); } catch (e) {} }
          }
          await sleep(3500);
          muteAll();

          function fiberUrls(){
            var out = [];
            var els = document.querySelectorAll('*');
            function walk(obj, depth){
              if (!obj || depth > 3) return;
              try {
                for (var k in obj) {
                  var v = obj[k];
                  if (typeof v === 'string' && v.indexOf('/api/c?') !== -1) out.push(v);
                  else if (v && typeof v === 'object') walk(v, depth + 1);
                }
              } catch (e) {}
            }
            for (var i = 0; i < els.length; i++) {
              var keys = Object.keys(els[i]);
              for (var j = 0; j < keys.length; j++) {
                if (keys[j].indexOf('__reactProps$') === 0) walk(els[i][keys[j]], 0);
              }
            }
            return out;
          }

          function panelEls(){
            var out = [];
            var els = document.querySelectorAll('[class*="panel"] *');
            for (var i = 0; i < els.length; i++) {
              if (els[i].childElementCount === 0) out.push(els[i]);
            }
            return out;
          }
          function leafClick(label){
            var els = document.querySelectorAll('[class*="panel"] *');
            for (var i = 0; i < els.length; i++) {
              var e = els[i];
              if (e.childElementCount === 0 && txt(e) === label && vis(e)) { e.click(); return true; }
            }
            return false;
          }

          settings.click();
          await sleep(700);

          var current = '';
          var els = panelEls();
          for (var i = 0; i < els.length; i++) {
            if (txt(els[i]) === 'Source' && els[i].parentElement) {
              var lines = txt(els[i].parentElement).split('\n');
              if (lines.length > 1) current = lines[1].trim();
              break;
            }
          }

          leafClick('Source');
          await sleep(800);

          var skip = ['4K', '1080p', '720p', '480p', '360p', 'Auto'];
          var names = [];
          els = panelEls();
          var start = -1, end = els.length;
          for (var i = 0; i < els.length; i++) {
            var t = txt(els[i]);
            if (start === -1 && t === 'Source') { start = i; continue; }
            if (start !== -1 && t === 'Subtitles') { end = i; break; }
          }
          for (var i = start + 1; i < end; i++) {
            var t = txt(els[i]);
            if (t && t.indexOf('\n') === -1 && t.length < 30 && skip.indexOf(t) === -1 && names.indexOf(t) === -1) names.push(t);
          }

          var lastMaster = window.__masters.length ? window.__masters[window.__masters.length - 1] : '';
          for (var n = 0; n < names.length; n++) {
            var beforeM = window.__masters.length;
            var beforeC = window.__cap.length;
            var clicked = false;
            var btns = panelEls();
            for (var i = 0; i < btns.length; i++) {
              if (txt(btns[i]) === names[n] && vis(btns[i])) { btns[i].click(); clicked = true; break; }
            }
            if (!clicked) continue;

            var master = '';
            for (var k = 0; k < 18; k++) {
              await sleep(500);
              if (window.__masters.length > beforeM) {
                master = window.__masters[window.__masters.length - 1];
                break;
              }
              if (window.__cap.length > beforeC) {
                var caps = window.__cap.slice(beforeC);
                for (var ci = 0; ci < caps.length; ci++) {
                  if (window.__masterBody[caps[ci]]) { master = caps[ci]; break; }
                }
                if (master) break;
              }
            }
            if (!master && names[n] === current && lastMaster) master = lastMaster;
            if (master) {
              var body = window.__masterBody[master] || '';
              var q = 0;
              var re = /RESOLUTION=\d+x(\d+)/g;
              var m;
              while ((m = re.exec(body))) q = Math.max(q, parseInt(m[1], 10));
              if (!q) {
                m = /NAME="(\d{3,4})p"/.exec(body);
                if (m) q = parseInt(m[1], 10);
              }
              out.links.push({n: names[n], u: master, q: q});
              lastMaster = master;
            }
            settings.click();
            await sleep(400);
            leafClick('Source');
            await sleep(400);
          }

          var extra = [];
          try {
            var perf = performance.getEntriesByType('resource') || [];
            for (var pi = 0; pi < perf.length; pi++) {
              if (perf[pi].name.indexOf('/api/c?') !== -1) extra.push(perf[pi].name);
            }
          } catch (e) {}
          extra = extra.concat(fiberUrls());

          if (!out.links.length) {
            for (var fi = 0; fi < extra.length; fi++) {
              var fu = extra[fi];
              if (out.links.some(function(x){ return x.u === fu; })) continue;
              try {
                var fr = await fetch(fu, {headers: {'x-ts': String(Math.floor(Date.now() / 1000))}});
                var ft = await fr.text();
                if (ft.indexOf('#EXT-X-STREAM-INF') !== -1) {
                  var fq = 0, fre = /RESOLUTION=\d+x(\d+)/g, fm;
                  while ((fm = fre.exec(ft))) fq = Math.max(fq, parseInt(fm[1], 10));
                  out.links.push({n: 'Vivarium', u: fu, q: fq});
                }
              } catch (e) {}
            }
          }

          if (!window.__os) {
            leafClick('Subtitles');
            await sleep(1500);
          }
          try {
            var vs = allVideos(document);
            for (var vi = 0; vi < vs.length; vi++) vs[vi].pause();
          } catch (e) {}

          try {
            var j = JSON.parse(window.__os || '{}');
            var subs = j.subtitles || [];
            for (var i = 0; i < subs.length; i++) {
              if (subs[i].url) out.subs.push({u: abs(subs[i].url), l: subs[i].label || subs[i].lang});
            }
          } catch (e) {}

          return done(out);
        })();
    """.trimIndent()

    fun headers(cookies: String?): Map<String, String> {
        val h = mutableMapOf(
            "User-Agent" to VivariumMeta.UA,
            "Referer" to "${VivariumMeta.SITE}/",
            "Origin" to VivariumMeta.SITE,
        )
        cookies?.takeIf { it.isNotBlank() }?.let { h["Cookie"] = it }
        return h
    }
}
