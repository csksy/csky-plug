package com.vivarium

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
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

class VivLink(val name: String, val url: String, val quality: Int)

class VivSub(val url: String, val label: String?)

class VivStreamSet(val links: List<VivLink>, val subtitles: List<VivSub>)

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
        val osPath = if (isMovie) {
            "/api/os?type=movie&id=$id"
        } else {
            "/api/os?type=tv&id=$id&s=$s&e=$e"
        }

        return try {
            withTimeoutOrNull(80_000L) {
                withContext(Dispatchers.Main) {
                    runInWebView(ctx, watchUrl, osPath)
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
    private suspend fun runInWebView(ctx: Context, watchUrl: String, osPath: String): VivStreamSet? {
        return suspendCancellableCoroutine { cont ->
            val settled = AtomicBoolean(false)
            val scriptStarted = AtomicBoolean(false)
            var webView: WebView? = null

            fun finish(payload: String?) {
                if (settled.compareAndSet(false, true)) {
                    Handler(Looper.getMainLooper()).post {
                        try {
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                    }
                    cont.resume(parseResult(payload))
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
                                finish(msg.substringAfter("VIVARIUM_RESULT:"))
                            }
                            return true
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            if (url != null && url.startsWith(VivariumMeta.SITE) &&
                                scriptStarted.compareAndSet(false, true)
                            ) {
                                view?.postDelayed({
                                    view.evaluateJavascript(harvestScript(osPath)) { }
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

                Handler(Looper.getMainLooper()).postDelayed({ finish(null) }, 74_000L)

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

    private fun parseResult(payload: String?): VivStreamSet? {
        if (payload.isNullOrBlank()) return null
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
            if (links.isEmpty()) null else VivStreamSet(links, subs)
        } catch (e: Exception) {
            Log.d(TAG, "parse: ${e.message}")
            null
        }
    }

    private fun harvestScript(osPath: String): String = """
        (async function(){
          var SITE = 'https://vivarium.st';
          var out = {links: [], subs: []};
          function sleep(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }
          function vis(e){ return e && e.offsetParent !== null; }
          function txt(e){ return (e.innerText || e.textContent || '').trim(); }
          function abs(u){ return u.indexOf('http') === 0 ? u : SITE + u; }

          var cap = [];
          function note(u){
            u = abs(u);
            for (var i = 0; i < cap.length; i++) if (cap[i] === u) return;
            cap.push(u);
          }
          var of = window.fetch;
          window.fetch = function(input, init){
            var url = typeof input === 'string' ? input : (input && input.url) || '';
            var pr = of.apply(this, arguments);
            try {
              if (url.indexOf('/api/c?') !== -1) {
                pr.then(function(){ note(url); }).catch(function(){});
              }
            } catch (e) {}
            return pr;
          };
          var oo = XMLHttpRequest.prototype.open;
          XMLHttpRequest.prototype.open = function(m, u){
            try { if (String(u).indexOf('/api/c?') !== -1) this.addEventListener('load', function(){ note(u); }); } catch (e) {}
            return oo.apply(this, arguments);
          };

          var settings = null;
          for (var w = 0; w < 40; w++) {
            settings = document.querySelector('button[aria-label="Settings"]');
            if (settings && vis(settings)) break;
            await sleep(500);
          }
          if (!settings) return done(out);

          var play = document.querySelector('button[aria-label="Play"]');
          if (play && vis(play)) play.click();
          await sleep(5000);

          function panelEls(){
            return document.querySelectorAll('[class*="panel"] button, [class*="panel"] [role="button"]');
          }
          function leafClick(label){
            var els = document.querySelectorAll('[class*="panel"] *');
            for (var i = 0; i < els.length; i++) {
              var e = els[i];
              if (e.childElementCount === 0 && txt(e) === label && vis(e)) { e.click(); return true; }
            }
            return false;
          }
          async function qualityOf(url){
            try {
              var r = await fetch(url, {headers: {'x-ts': String(Math.floor(Date.now() / 1000))}});
              var t = await r.text();
              var m = /RESOLUTION=(\d+)x(\d+)/.exec(t.slice(0, 600));
              if (m) return parseInt(m[2], 10);
              m = /NAME="(\d{3,4})p"/.exec(t.slice(0, 600));
              if (m) return parseInt(m[1], 10);
            } catch (e) {}
            return 0;
          }
          async function emit(name, idx){
            if (idx < 0 || idx >= cap.length) return;
            var q = await qualityOf(cap[idx]);
            out.links.push({n: name, u: cap[idx], q: q});
          }

          settings.click();
          await sleep(700);

          var current = '';
          var els = panelEls();
          for (var i = 0; i < els.length; i++) {
            var t = txt(els[i]);
            if (t.indexOf('Source\n') === 0) { current = t.split('\n')[1].trim(); break; }
          }

          leafClick('Source');
          await sleep(700);

          var skip = ['Source', 'Quality', 'Subtitles', 'Audio', 'Playback speed', 'Volume', 'Sleep timer', 'Picture', 'Report a problem', 'Playback info', 'Shortcuts', 'Timing', 'Style', 'More languages', 'Upload file', 'Default', 'Off', 'Normal'];
          var names = [];
          els = panelEls();
          for (var i = 0; i < els.length; i++) {
            var t = txt(els[i]);
            if (t && t.indexOf('\n') === -1 && t.length < 30 && skip.indexOf(t) === -1 && names.indexOf(t) === -1) names.push(t);
          }

          var preCount = cap.length;
          for (var n = 0; n < names.length; n++) {
            var before = cap.length;
            var clicked = false;
            var btns = panelEls();
            for (var i = 0; i < btns.length; i++) {
              if (txt(btns[i]) === names[n] && vis(btns[i])) { btns[i].click(); clicked = true; break; }
            }
            if (!clicked) continue;
            for (var k = 0; k < 7 && cap.length === before; k++) await sleep(700);
            await sleep(600);
            if (cap.length > before) {
              await emit(names[n], before);
            } else if (names[n] === current && preCount > 0) {
              await emit(names[n], 0);
            }
            settings.click();
            await sleep(500);
            leafClick('Source');
            await sleep(500);
          }

          try {
            var r = await fetch('OSPATH', {headers: {'x-ts': String(Math.floor(Date.now() / 1000))}});
            var j = await r.json();
            var subs = j.subtitles || [];
            for (var i = 0; i < subs.length; i++) {
              if (subs[i].url) out.subs.push({u: abs(subs[i].url), l: subs[i].label || subs[i].lang});
            }
          } catch (e) {}

          return done(out);

          function done(o){
            var s = JSON.stringify(o);
            try { window.VivBridge.done(s); } catch (e) {}
            console.log('VIVARIUM_RESULT:' + s);
            return s;
          }
        })();
    """.trimIndent().replace("OSPATH", osPath)
}
