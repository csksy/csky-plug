package com.cno

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.util.UUID

/**
 * The site gates /api/s/<family>/ (every family except 20) behind a token
 * minted by /api/s/21/pass.js: the script fingerprints the browser by
 * reading a handful of DOM/navigator properties and calls back with a
 * token like `tqmbaf.IEUDqET51gSF.Z-nzbzV7RlAWWAAF`, which the player then
 * appends as `&g=<token>`. Without it the master playlist answers 404
 * (observed on-device). This mirrors the site's own flow: fetch the
 * script, run it against minimal browser stubs, validate the token
 * shape, cache it briefly; on failure send the site's `g=x-<err>`
 * fallback value.
 */
object CnoGateEval {

    val TOKEN_REGEX = Regex("""^[0-9a-z]{6,8}\.[\w-]{12}\.[\w-]{16}$""")

    private fun stubScript(userAgent: String): String {
        val ua = userAgent.replace('\\', ' ').replace('"', ' ').replace('$', ' ')
        return """
            var window = {
                document: {
                    nodeType: 9, nodeName: "#document", childNodes: [{}, {}],
                    documentElement: { nodeType: 1, nodeName: "HTML", childNodes: [{}, {}], tagName: "HTML", style: {}, dataset: {} },
                    head: { appendChild: function () {}, nodeType: 1, nodeName: "HEAD", tagName: "HEAD", childNodes: [] },
                    body: { nodeType: 1, nodeName: "BODY", tagName: "BODY", childNodes: [] },
                    createElement: function (tag) {
                        var up = String(tag || "").toUpperCase();
                        return { nodeType: 1, nodeName: up, tagName: up,
                                 canPlayType: function () { return ""; },
                                 childNodes: [], style: {}, dataset: {} };
                    }
                },
                navigator: {
                    userAgent: "$ua", platform: "Win32", vendor: "Google Inc.",
                    vendorSub: "", language: "en-US", languages: ["en-US", "en"],
                    maxTouchPoints: 0, hardwareConcurrency: 8
                },
                setTimeout: function () { return 1; },
                clearTimeout: function () {},
                location: { href: "https://cno.to/", protocol: "https:", host: "cno.to" },
                screen: { width: 1920, height: 1080, colorDepth: 24 },
                innerWidth: 1920, innerHeight: 1080, devicePixelRatio: 1
            };
            window.self = window;
            window.window = window;
        """.trimIndent()
    }

    /** Runs a pass script against the stubs. Returns the token, or null. */
    fun generateToken(script: String, callbackName: String, userAgent: String): String? {
        var captured: String? = null
        val ctx = Context.enter()
        try {
            ctx.optimizationLevel = -1
            val scope: Scriptable = ctx.initStandardObjects()
            ctx.evaluateString(scope, stubScript(userAgent), "stub", 1, null)
            val windowObj = ScriptableObject.getProperty(scope, "window") as? Scriptable
                ?: return null
            val callback = object : BaseFunction() {
                override fun call(
                    cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<out Any?>
                ): Any? {
                    captured = args.firstOrNull()?.toString()
                    return null
                }
            }
            ScriptableObject.putProperty(windowObj, callbackName, callback)
            ctx.evaluateString(scope, script, "pass", 1, null)
        } catch (e: Exception) {
            return null
        } finally {
            Context.exit()
        }
        val token = captured?.takeIf { TOKEN_REGEX.matches(it) }
        return token
    }
}

object CnoGate {

    private const val TAG = "Cno"
    private const val TTL_MS = 9 * 60 * 1000L

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cachedError: String? = null

    private fun randomCallback(): String =
        "__p" + UUID.randomUUID().toString().replace("-", "").substring(0, 10)

    private suspend fun fetchPassScript(url: String): String? {
        return try {
            val res = app.get(url, headers = cnoHeaders(), timeout = 15L)
            if (res.code == 200) res.text else null
        } catch (e: Exception) {
            Log.d(TAG, "pass fetch: ${e.message}")
            null
        }
    }

    private suspend fun mintToken(): Pair<String?, String> {
        // Mirrors the site: pass.js attempts, pass.txt eval as the
        // middle attempt, then pass.js again.
        val kinds = listOf("pass.js", "pass.txt", "pass.js")
        var lastError = "load"
        for (kind in kinds) {
            val cb = randomCallback()
            val millis36 = System.currentTimeMillis().toString(36)
            val script = fetchPassScript("$CNO_BASE/api/s/21/$kind?c=$cb&_=$millis36")
                ?: continue
            val token = CnoGateEval.generateToken(script, cb, CNO_UA)
            if (token != null) return token to ""
            lastError = "empty"
        }
        return null to lastError.replace(Regex("[^A-Za-z]"), "").take(24).ifEmpty { "load" }
    }

    /** `g=<token>` for a gated master request, or the `g=x-<err>` fallback. */
    suspend fun gateParam(): String {
        val now = System.currentTimeMillis()
        cachedToken?.let {
            if (now - cachedAt < TTL_MS) return "g=$it"
        }
        cachedError?.let {
            if (now - cachedAt < TTL_MS) return "g=x-$it"
        }
        val (token, error) = mintToken()
        cachedAt = System.currentTimeMillis()
        return if (token != null) {
            cachedToken = token
            cachedError = null
            "g=$token"
        } else {
            cachedToken = null
            cachedError = error
            "g=x-$error"
        }
    }
}
