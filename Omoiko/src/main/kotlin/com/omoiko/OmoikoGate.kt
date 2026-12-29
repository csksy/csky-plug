package com.omoiko

import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.app.Activity
import android.app.AlertDialog
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

private const val TAG = "Omoiko"

object OmoikoGate {

    private const val KEY_COOKIES = "OMOIKO_COOKIES"
    private const val KEY_UA = "OMOIKO_HVX_UA"
    private const val TIMEOUT_MS = 180000L

    private val mutex = Mutex()

    @Volatile
    private var cachedCookies: String? = null

    @Volatile
    private var cachedUa: String? = null

    @Volatile
    private var loaded = false

    private fun loadStored() {
        if (loaded) return
        loaded = true
        try {
            cachedCookies = CloudStreamApp.getKey<String>(KEY_COOKIES)
            cachedUa = CloudStreamApp.getKey<String>(KEY_UA)
        } catch (_: Exception) {
        }
    }

    fun cookieMap(): Map<String, String> {
        loadStored()
        val raw = cachedCookies ?: return emptyMap()
        val hvx = Regex("(?:^|;\\s*)hvx=(\\d+)").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: return emptyMap()
        if (hvx - System.currentTimeMillis() / 1000 <= 1200) return emptyMap()
        if (!raw.contains("hv=")) return emptyMap()
        return raw.split(";").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx).trim() to part.substring(idx + 1).trim()
        }.toMap()
    }

    fun hasPass(): Boolean = cookieMap().isNotEmpty()

    fun userAgent(): String {
        loadStored()
        return cachedUa?.takeIf { it.isNotBlank() } ?: OMOIKO_UA
    }

    private fun save(cookies: String, ua: String) {
        Log.d(TAG, "pass captured")
        cachedCookies = cookies
        cachedUa = ua
        loaded = true
        try {
            CloudStreamApp.setKey(KEY_COOKIES, cookies)
            CloudStreamApp.setKey(KEY_UA, ua)
        } catch (_: Exception) {
        }
    }

    suspend fun solve(code: String, epCode: String): Boolean {
        if (hasPass()) return true
        return mutex.withLock {
            if (hasPass()) return@withLock true
            val activity = CommonActivity.activity ?: return@withLock false
            withContext(Dispatchers.Main) {
                showSolver(activity, code, epCode)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun showSolver(activity: Activity, code: String, epCode: String): Boolean {
        return suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            var webView: WebView? = null
            var dialog: AlertDialog? = null
            var done = false
            var elapsed = 0L

            fun finish(ok: Boolean) {
                if (done) return
                done = true
                Log.d(TAG, "solve result=$ok")
                handler.removeCallbacksAndMessages(null)
                try {
                    webView?.destroy()
                } catch (_: Exception) {
                }
                try {
                    dialog?.dismiss()
                } catch (_: Exception) {
                }
                if (cont.isActive) cont.resume(ok)
            }

            val poll = object : Runnable {
                override fun run() {
                    if (done) return
                    try {
                        CookieManager.getInstance().flush()
                        val cookie = CookieManager.getInstance().getCookie(OMOIKO_BASE) ?: ""
                        val hvx = Regex("(?:^|;\\s*)hvx=(\\d+)").find(cookie)?.groupValues?.get(1)?.toLongOrNull()
                        if (hvx != null && hvx - System.currentTimeMillis() / 1000 > 1200 && cookie.contains("hv=")) {
                            save(cookie, webView?.settings?.userAgentString ?: OMOIKO_UA)
                            finish(true)
                            return
                        }
                    } catch (_: Exception) {
                    }
                    elapsed += 1000L
                    if (elapsed >= TIMEOUT_MS) {
                        finish(false)
                    } else {
                        handler.postDelayed(this, 1000L)
                    }
                }
            }

            try {
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 32, 48, 24)
                }
                container.addView(TextView(activity).apply {
                    text = "Omoiko security check"
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                container.addView(TextView(activity).apply {
                    text = "Complete the quick check below once. It unlocks playback until it expires."
                    textSize = 12f
                    setTextColor(Color.parseColor("#A0A0B0"))
                    setPadding(0, 8, 0, 16)
                })
                val progress = ProgressBar(activity)
                container.addView(progress)
                val wv = WebView(activity).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            container.removeView(progress)
                            view?.evaluateJavascript(
                                "document.querySelector('.hcheck')?.scrollIntoView({block:'center'});",
                                null
                            )
                        }
                    }
                }
                webView = wv
                val webHeight = (activity.resources.displayMetrics.heightPixels * 0.65f).toInt()
                container.addView(wv, LinearLayout.LayoutParams(-1, webHeight))
                val dlg = AlertDialog.Builder(activity)
                    .setView(container)
                    .setNegativeButton("Cancel") { _, _ -> finish(false) }
                    .setCancelable(true)
                dialog = dlg.create()
                dialog?.setOnCancelListener { finish(false) }
                dialog?.setOnDismissListener { if (!done) finish(false) }
                wv.loadUrl("$OMOIKO_BASE/title/$code?ep=$epCode")
                dialog.show()
                dialog.window?.setLayout(
                    (activity.resources.displayMetrics.widthPixels * 0.95f).toInt(),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
                handler.postDelayed(poll, 1000L)
            } catch (e: Exception) {
                Log.d(TAG, "solver: ${e.message}")
                finish(false)
            }
            cont.invokeOnCancellation {
                done = true
                handler.removeCallbacksAndMessages(null)
                try {
                    webView?.destroy()
                } catch (_: Exception) {
                }
                try {
                    dialog?.dismiss()
                } catch (_: Exception) {
                }
            }
        }
    }
}
