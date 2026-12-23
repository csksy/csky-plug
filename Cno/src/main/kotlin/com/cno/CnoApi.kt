package com.cno

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import java.net.URLDecoder

private const val TAG = "Cno"

const val CNO_BASE = "https://cno.to"
const val CNO_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

fun cnoHeaders(referer: String = "$CNO_BASE/"): Map<String, String> = mapOf(
    "User-Agent" to CNO_UA,
    "Accept" to "application/json, text/plain, */*",
    "Accept-Language" to "en-US,en;q=0.9",
    "Referer" to referer
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoTitle(
    val type: String? = null,
    val id: Int? = null,
    val title: String? = null,
    val year: Int? = null,
    val date: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val genres: List<String>? = null,
    val rating: Double? = null,
    val votes: Int? = null,
    val runtime: Int? = null,
    val playable: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoShelf(
    val id: String? = null,
    val title: String? = null,
    val kind: String? = null,
    val items: List<CnoTitle>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoHome(
    val hero: List<CnoTitle>? = null,
    val shelves: List<CnoShelf>? = null,
    val billboards: List<CnoTitle>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSearchResp(
    val page: Int? = null,
    val totalPages: Int? = null,
    val results: List<CnoTitle>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoPerson(
    val id: Int? = null,
    val name: String? = null,
    val role: String? = null,
    val photo: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoTrailer(
    val key: String? = null,
    val name: String? = null,
    val site: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoGenreRef(
    val id: Int? = null,
    val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSeasonRef(
    val number: Int? = null,
    val name: String? = null,
    val episodes: Int? = null,
    val year: Int? = null,
    val poster: String? = null,
    val playable: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoDetail(
    val type: String? = null,
    val id: Int? = null,
    val title: String? = null,
    val year: Int? = null,
    val date: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val genres: List<String>? = null,
    val genreList: List<CnoGenreRef>? = null,
    val rating: Double? = null,
    val votes: Int? = null,
    val runtime: Int? = null,
    val certification: String? = null,
    val tagline: String? = null,
    val trailer: CnoTrailer? = null,
    val cast: List<CnoPerson>? = null,
    val directors: List<CnoPerson>? = null,
    val status: String? = null,
    val seasonList: List<CnoSeasonRef>? = null,
    val episodeCount: Int? = null,
    val playable: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoEpisode(
    val season: Int? = null,
    val episode: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val still: String? = null,
    val runtime: Int? = null,
    val date: String? = null,
    val rating: Double? = null,
    val playable: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSeasonResp(
    val showId: Int? = null,
    val number: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    val poster: String? = null,
    val episodes: List<CnoEpisode>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSubFile(
    val id: String? = null,
    val lang: String? = null,
    val label: String? = null,
    val source: String? = null,
    val release: String? = null,
    val hi: Boolean? = null,
    val forced: Boolean? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoSubsResp(
    val files: List<CnoSubFile>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CnoDownloadsResp(
    val source: String? = null,
    val folder: String? = null
)

object CnoApi {

    private const val HOME_TTL_MS = 10 * 60 * 1000L

    @Volatile
    private var homeCache: CnoHome? = null

    @Volatile
    private var homeAt = 0L

    fun tmdbImage(path: String?, width: String = "w500"): String? =
        path?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/$width$it" }

    private suspend fun getJson(url: String): String? {
        return try {
            val res = app.get(url, headers = cnoHeaders(), timeout = 30L)
            if (res.code == 200) res.text else null
        } catch (e: Exception) {
            Log.d(TAG, "get: ${e.message}")
            null
        }
    }

    private inline fun <reified T : Any> parseOrNull(body: String?): T? {
        if (body.isNullOrBlank()) return null
        return try {
            parseJson<T>(body)
        } catch (e: Exception) {
            Log.d(TAG, "parse: ${e.message}")
            null
        }
    }

    suspend fun home(): CnoHome? {
        val now = System.currentTimeMillis()
        homeCache?.let { if (now - homeAt < HOME_TTL_MS) return it }
        val fresh = parseOrNull<CnoHome>(getJson("$CNO_BASE/api/home")) ?: return homeCache
        homeCache = fresh
        homeAt = now
        return fresh
    }

    suspend fun search(query: String, page: Int): CnoSearchResp? {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        return parseOrNull(getJson("$CNO_BASE/api/search?q=$encoded&page=$page"))
    }

    suspend fun detail(kind: String, id: Int): CnoDetail? =
        parseOrNull(getJson("$CNO_BASE/api/$kind/$id"))

    suspend fun season(id: Int, number: Int): CnoSeasonResp? =
        parseOrNull(getJson("$CNO_BASE/api/tv/$id/season/$number"))

    fun masterUrl(kind: String, id: Int, season: Int?, episode: Int?): String =
        if (kind == "tv") {
            "$CNO_BASE/api/s/21/tv/$id/${season ?: 1}/${episode ?: 1}?v=3"
        } else {
            "$CNO_BASE/api/s/21/movie/$id?v=3"
        }

    // the s/21 endpoint answers without the browser gate token, the
    // returned master already carries absolute variant urls
    suspend fun masterVariants(kind: String, id: Int, season: Int?, episode: Int?): List<Pair<Int, String>> {
        val url = masterUrl(kind, id, season, episode)
        repeat(2) {
            val body = getJson(url)
            if (body != null) {
                val out = mutableListOf<Pair<Int, String>>()
                val lines = body.lines().map { it.trim() }
                for (i in lines.indices) {
                    val line = lines[i]
                    if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: continue
                    var uri: String? = null
                    for (j in i + 1 until lines.size) {
                        val cand = lines[j]
                        if (cand.startsWith("http")) { uri = cand; break }
                        if (cand.startsWith("#")) break
                    }
                    if (uri != null) out.add(height to uri)
                }
                if (out.isNotEmpty()) return out
            }
        }
        return emptyList()
    }

    suspend fun subtitles(kind: String, id: Int, season: Int?, episode: Int?): List<CnoSubFile> {
        val url = if (kind == "tv") {
            "$CNO_BASE/api/subs/list/tv/$id/${season ?: 1}/${episode ?: 1}"
        } else {
            "$CNO_BASE/api/subs/list/movie/$id"
        }
        return parseOrNull<CnoSubsResp>(getJson(url))?.files.orEmpty()
    }

    fun subtitleUrl(kind: String, id: Int, season: Int?, episode: Int?, fileId: String): String =
        if (kind == "tv") {
            "$CNO_BASE/api/subs/file/tv/$id/${season ?: 1}/${episode ?: 1}/$fileId.vtt"
        } else {
            "$CNO_BASE/api/subs/file/movie/$id/$fileId.vtt"
        }

    // the downloads api points at a plain folder listing of direct files
    suspend fun downloadFiles(
        kind: String,
        id: Int,
        season: Int?,
        episode: Int?
    ): List<Pair<String, String>> {
        val apiUrl = if (kind == "tv") {
            "$CNO_BASE/api/downloads/tv/$id/${season ?: 1}/${episode ?: 1}"
        } else {
            "$CNO_BASE/api/downloads/movie/$id"
        }
        val folder = parseOrNull<CnoDownloadsResp>(getJson(apiUrl))?.folder ?: return emptyList()
        val html = try {
            val res = app.get(folder, headers = mapOf("User-Agent" to CNO_UA), timeout = 30L)
            if (res.code == 200) res.text else return emptyList()
        } catch (e: Exception) {
            Log.d(TAG, "folder: ${e.message}")
            return emptyList()
        }
        val origin = Regex("""^(https?://[^/]+)""").find(folder)?.groupValues?.get(1) ?: return emptyList()
        val files = Regex("""href="([^"]+\.(?:mkv|mp4|avi|mov))"""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { it.groupValues[1] }
            .map { href ->
                val absolute = if (href.startsWith("http")) href else origin + href
                val name = runCatching {
                    URLDecoder.decode(absolute.substringAfterLast('/'), "UTF-8")
                }.getOrDefault(absolute.substringAfterLast('/'))
                name to absolute
            }
            .distinctBy { it.second }
            .toList()
        if (kind != "tv" || season == null || episode == null) return files
        val epTag = "s%02de%02d".format(season, episode)
        return files.filter { (name, _) ->
            val lower = name.lowercase()
            lower.contains(epTag) || lower.contains("s${season}e${episode}") ||
                (lower.contains("season $season") && lower.contains("episode $episode"))
        }
    }
}
