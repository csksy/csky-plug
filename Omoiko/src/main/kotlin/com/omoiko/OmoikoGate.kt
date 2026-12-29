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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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

    private const val KEY_HVX = "OMOIKO_HVX"
    private const val KEY_UA = "OMOIKO_HVX_UA"
    private const val TIMEOUT_MS = 180000L

    private val mutex = Mutex()

    @Volatile
    private var cachedHvx: String? = null

    @Volatile
    private var cachedUa: String? = null

    private fun loadStored() {
        if (cachedHvx != null) return
        try {
            cachedHvx = CloudStreamApp.getKey<String>(KEY_HVX)
            cachedUa = CloudStreamApp.getKey<String>(KEY_UA)
        } catch (_: Exception) {
        }
    }

    fun hvxValue(): String? {
        loadStored()
        val value = cachedHvx?.toLongOrNull() ?: return null
        return cachedHvx?.takeIf { value - System.currentTimeMillis() / 1000 > 1200 }
    }

    fun hvxCookie(): String? = hvxValue()?.let { "hvx=$it" }

    fun userAgent(): String = cachedUa?.takeIf { it.isNotBlank() } ?: OMOIKO_UA

    private fun save(hvx: String, ua: String) {
        cachedHvx = hvx
        cachedUa = ua
        try {
            CloudStreamApp.setKey(KEY_HVX, hvx)
            CloudStreamApp.setKey(KEY_UA, ua)
        } catch (_: Exception) {
        }
    }

    suspend fun solve(code: String, epCode: String): Boolean {
        if (hvxValue() != null) return true
        return mutex.withLock {
            if (hvxValue() != null) return@withLock true
            val activity = CommonActivity.activity as? AppCompatActivity ?: return@withLock false
            withContext(Dispatchers.Main) {
                showSolver(activity, code, epCode)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun showSolver(activity: AppCompatActivity, code: String, epCode: String): Boolean {
        return suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            var webView: WebView? = null
            var dialog: AlertDialog? = null
            var done = false
            var elapsed = 0L

            fun finish(ok: Boolean) {
                if (done) return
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
                if (cont.isActive) cont.resume(ok)
            }

            val poll = object : Runnable {
                override fun run() {
                    if (done) return
                    try {
                        CookieManager.getInstance().flush()
                        val cookie = CookieManager.getInstance().getCookie(OMOIKO_BASE) ?: ""
                        val hvx = Regex("(?:^|;\\s*)hvx=(\\d+)").find(cookie)?.groupValues?.get(1)
                        if (hvx != null && hvx.toLong() - System.currentTimeMillis() / 1000 > 1200) {
                            save(hvx, webView?.settings?.userAgentString ?: OMOIKO_UA)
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
                    settings.userAgentString = OMOIKO_UA
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            container.removeView(progress)
                        }
                    }
                }
                webView = wv
                container.addView(wv, LinearLayout.LayoutParams(-1, -1))
                val dlg = AlertDialog.Builder(activity)
                    .setView(container)
                    .setNegativeButton("Cancel") { _, _ -> finish(false) }
                    .setCancelable(true)
                dialog = dlg.create()
                dialog?.setOnCancelListener { finish(false) }
                dialog?.setOnDismissListener { if (!done) finish(false) }
                wv.loadUrl("$OMOIKO_BASE/title/$code?ep=$epCode")
                dialog.show()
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
