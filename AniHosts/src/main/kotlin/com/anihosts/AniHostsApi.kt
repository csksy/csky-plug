package com.anihosts

import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

object AniHostsApi {
    const val SITE = "https://anihosts.xyz"
    const val CATALOG = "https://anicore.dpdns.org/v1"
    const val CDN_PRIMARY = "https://cdn.anihosts.xyz"
    const val CDN_FALLBACK = "https://cdn.animetvplus.site"
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val siteHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/javascript, */*; q=0.01",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$SITE/",
    )

    private val catalogHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Origin" to SITE,
        "Referer" to "$SITE/",
    )

    // ------------------------------------------------------------------ catalog lists

    suspend fun searchCatalog(query: String, perPage: Int = 30): List<JSONObject> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val text = runCatching {
            app.get("$CATALOG/anime?search=$encoded&perPage=$perPage", headers = catalogHeaders, timeout = 15L).text
        }.getOrNull()
        val primary = itemsOf(text?.let { runCatching { JSONObject(it) }.getOrNull() })
        if (primary.isNotEmpty()) return primary

        // Fallback to anihosts' own /api/feed search if anicore is unreachable
        val feedText = runCatching {
            app.get("$SITE/api/feed?type=category&page=1&perPage=$perPage&search=$encoded", headers = siteHeaders, timeout = 15L).text
        }.getOrNull() ?: return emptyList()
        return itemsOf(runCatching { JSONObject(feedText) }.getOrNull())
    }

    suspend fun trending(): List<JSONObject> {
        val text = runCatching { app.get("$CATALOG/trending", headers = catalogHeaders, timeout = 15L).text }
            .getOrNull() ?: return emptyList()
        return itemsOf(runCatching { JSONObject(text) }.getOrNull())
    }

    suspend fun popular(): List<JSONObject> {
        val text = runCatching { app.get("$CATALOG/popular", headers = catalogHeaders, timeout = 15L).text }
            .getOrNull() ?: return emptyList()
        return itemsOf(runCatching { JSONObject(text) }.getOrNull())
    }

    suspend fun movies(page: Int, perPage: Int = 24): Pair<List<JSONObject>, Boolean> {
        val url = "$CATALOG/anime?format=MOVIE&perPage=$perPage&page=$page"
        val text = runCatching { app.get(url, headers = catalogHeaders, timeout = 15L).text }
            .getOrNull() ?: return emptyList<JSONObject>() to false
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList<JSONObject>() to false
        val hasNext = root.optJSONObject("pageInfo")?.optBoolean("hasNextPage") ?: false
        return itemsOf(root) to hasNext
    }

    suspend fun sorted(sort: String, page: Int, perPage: Int = 24): Pair<List<JSONObject>, Boolean> {
        val url = "$CATALOG/anime?sort=$sort&perPage=$perPage&page=$page"
        val text = runCatching { app.get(url, headers = catalogHeaders, timeout = 15L).text }
            .getOrNull() ?: return emptyList<JSONObject>() to false
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList<JSONObject>() to false
        val hasNext = root.optJSONObject("pageInfo")?.optBoolean("hasNextPage") ?: false
        return itemsOf(root) to hasNext
    }

    private fun itemsOf(root: JSONObject?): List<JSONObject> {
        if (root == null) return emptyList()
        val arr = root.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(out::add)
        }
        return out
    }

    suspend fun latestReleases(): List<Pair<String, JSONObject>> {
        val html = runCatching {
            app.get(
                SITE,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                ),
                timeout = 20L
            ).text
        }.getOrNull() ?: return emptyList()
        val doc = org.jsoup.Jsoup.parse(html)
        val seen = HashSet<String>()
        val out = mutableListOf<Pair<String, JSONObject>>()
        for (anchor in doc.select("a.yt-card__thumb-box[href^=/anime/]")) {
            val slug = anchor.attr("href").removePrefix("/anime/").trim('/')
            if (slug.isBlank() || !seen.add(slug)) continue
            val img = anchor.selectFirst("img.yt-card__thumb, img")
            val title = img?.attr("alt")?.trim().orEmpty()
            if (title.isBlank()) continue
            val poster = img?.attr("src")?.takeIf { it.startsWith("http") }
            val card = JSONObject()
                .put("title", title)
                .put("slug", slug.substringBeforeLast('-'))
                .put("poster", poster ?: JSONObject.NULL)
            out.add(slug to card)
        }
        return out
    }

    // ------------------------------------------------------------------ season metadata

    class SeasonResult(val ok: Boolean, val root: JSONObject?) {
        val info: JSONObject? get() = root?.optJSONObject("info")
        val episodes: JSONArray? get() = root?.optJSONArray("episodes")
    }

    @Volatile
    var lastSeasonError: String? = null

    suspend fun season(slug: String, seasonId: Int): SeasonResult {
        val url = "$SITE/api/season?slug=${URLEncoder.encode(slug, "UTF-8")}&season=$seasonId"
        return try {
            val res = app.get(url, headers = siteHeaders, timeout = 20L)
            lastSeasonError = null
            val root = runCatching { JSONObject(res.text) }.getOrNull()
            SeasonResult(res.code == 200 && root != null && root.optBoolean("ok", true), root)
        } catch (e: Exception) {
            lastSeasonError = e.message ?: e.javaClass.simpleName
            SeasonResult(false, null)
        }
    }

    // ------------------------------------------------------------------ edge & cdn discovery

    private val originsCache = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    suspend fun edgeOrigins(): List<String> {
        originsCache["origins"]?.let { (at, list) ->
            if (System.currentTimeMillis() - at < 10 * 60 * 1000L && list.isNotEmpty()) return list
        }
        val fallback = listOf("https://edge.animetvplus.com", "https://edge.anihosts.xyz")
        val list = runCatching {
            val root = JSONObject(app.get("$SITE/srv-pick.json", headers = siteHeaders, timeout = 15L).text)
            val servers = root.optJSONArray("servers") ?: JSONArray()
            val ranked = mutableListOf<Pair<Int, String>>()
            for (i in 0 until servers.length()) {
                val srv = servers.optJSONObject(i) ?: continue
                val origin = srv.optString("origin").trimEnd('/').takeIf { it.startsWith("https://") } ?: continue
                if (srv.optBoolean("ok", false)) {
                    ranked.add(srv.optInt("rank", i + 1) to origin)
                }
            }
            val ordered = ranked.sortedBy { it.first }.map { it.second }.distinct().toMutableList()
            for (fb in fallback) {
                if (!ordered.contains(fb)) ordered.add(fb)
            }
            ordered.also {
                originsCache["origins"] = System.currentTimeMillis() to it
            }
        }.getOrDefault(fallback)
        return list.ifEmpty { fallback }
    }

    suspend fun cdnTracks(mal: String, episode: String): JSONObject? {
        val headers = mapOf(
            "User-Agent" to UA,
            "Accept" to "application/json",
            "Referer" to "$SITE/",
        )
        for (cdn in listOf(CDN_PRIMARY, CDN_FALLBACK)) {
            val res = runCatching {
                app.get("$cdn/$mal/$episode", headers = headers, timeout = 15L)
            }.getOrNull() ?: continue
            if (res.code == 200) {
                val parsed = runCatching { JSONObject(res.text) }.getOrNull()
                if (parsed != null && parsed.optJSONArray("tracks") != null) return parsed
            }
        }
        return null
    }
}
