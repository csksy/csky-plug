package com.anihosts

import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Catalog + metadata layer for anihosts.xyz.
 *
 * Everything here was reversed from the site's own traffic (user HAR, 2026-11-30)
 * and re-verified live:
 *
 *  search / lists   anicore.dpdns.org/v1 (the metadata service the site's search box
 *                   calls; CORS-locked to anihosts but open with an Origin header)
 *  season episodes  anihosts.xyz/api/season?slug={slug}&season={id}
 *  latest releases  the home page HTML itself (a.yt-card__thumb-box cards)
 *  edge origins     anihosts.xyz/srv-pick.json
 *
 * anihosts addressing: every title lives at /anime/{anicore-slug}-{malId}, and every
 * season entry streams under the MAL id of that season (episode "ids" field,
 * "{season_mal}:{ep}:{flag}" - flag 1 means the episode actually has uploads).
 */
object AniHostsApi {

    const val SITE = "https://anihosts.xyz"
    const val CATALOG = "https://anicore.dpdns.org/v1"

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val siteHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/javascript, */*; q=0.01",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    private val catalogHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Origin" to SITE,
        "Referer" to "$SITE/",
    )

    // ------------------------------------------------------------------ catalog lists

    /** anicore search - the exact call the site's search box makes. */
    suspend fun searchCatalog(query: String, perPage: Int = 30): List<JSONObject> {
        val url = "$CATALOG/anime?search=${java.net.URLEncoder.encode(query, "UTF-8")}&perPage=$perPage"
        val text = runCatching { app.get(url, headers = catalogHeaders, timeout = 15L).text }
            .getOrNull() ?: return emptyList()
        return itemsOf(runCatching { JSONObject(text) }.getOrNull())
    }

    /** /v1/trending - fixed 24 item row (no paging). */
    suspend fun trending(): List<JSONObject> {
        val text = runCatching { app.get("$CATALOG/trending", headers = catalogHeaders, timeout = 15L).text }
            .getOrNull() ?: return emptyList()
        return itemsOf(runCatching { JSONObject(text) }.getOrNull())
    }

    /** /v1/popular - fixed 24 item row (no paging). */
    suspend fun popular(): List<JSONObject> {
        val text = runCatching { app.get("$CATALOG/popular", headers = catalogHeaders, timeout = 15L).text }
            .getOrNull() ?: return emptyList()
        return itemsOf(runCatching { JSONObject(text) }.getOrNull())
    }

    /** /v1/anime?sort=... - the paginated catalog (score / newest verified live). */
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

    /**
     * "Latest releases" off the home page - the only row anihosts renders itself.
     * Cards are a.yt-card__thumb-box anchors with the poster as the first img and
     * the title as its alt text.
     */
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

    /** Last transport error so load() can surface the real reason, not a blanket 404. */
    @Volatile
    var lastSeasonError: String? = null

    /**
     * /api/season answers the full title card + the episode list of one season id.
     * The seasons[] episode counts in the card are unreliable (they say 0 for
     * seasons that serve episodes) so every id must be probed.
     */
    suspend fun season(slug: String, seasonId: Int): SeasonResult {
        val url = "$SITE/api/season?slug=${java.net.URLEncoder.encode(slug, "UTF-8")}&season=$seasonId"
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

    // ------------------------------------------------------------------ edge origins

    private val originsCache = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    /**
     * srv-pick.json lists every edge origin with health; the plugin keeps the
     * default edge.anihosts.xyz first and appends the healthy mirrors as failover.
     */
    suspend fun edgeOrigins(): List<String> {
        originsCache["origins"]?.let { (at, list) ->
            if (System.currentTimeMillis() - at < 10 * 60 * 1000L && list.isNotEmpty()) return list
        }
        val base = listOf("https://edge.anihosts.xyz")
        val list = runCatching {
            val root = JSONObject(app.get("$SITE/srv-pick.json", headers = siteHeaders, timeout = 15L).text)
            val servers = root.optJSONArray("servers") ?: JSONArray()
            val extra = mutableListOf<String>()
            for (i in 0 until servers.length()) {
                val srv = servers.optJSONObject(i) ?: continue
                val origin = srv.optString("origin").takeIf { it.startsWith("https://") } ?: continue
                if (srv.optBoolean("ok", false) && !base.contains(origin)) extra.add(origin)
            }
            (base + extra).also {
                originsCache["origins"] = System.currentTimeMillis() to it
            }
        }.getOrDefault(base)
        return list.ifEmpty { base }
    }
}
