package com.cno

import java.net.URLDecoder

/**
 * Pure parsing helpers for the cno.to responses. Kept free of CloudStream
 * types so they can run in plain JVM unit tests against recorded fixtures.
 */
object CnoParse {

    fun tmdbImage(path: String?, width: String = "w500"): String? =
        path?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/$width$it" }

    // CloudStream prepends the site url to relative search and episode
    // urls, so the first pipe segment can arrive as https://cno.to/cno.
    fun payloadParts(raw: String): List<String> {
        val parts = raw.split("|")
        if (parts.isEmpty()) return parts
        return listOf(parts[0].substringAfterLast('/')) + parts.drop(1)
    }

    /** Nominal quality bucket (the pixel height it stands for, 0 = unknown). */
    fun qualityBucketFromHeight(height: Int): Int = when {
        height >= 2160 -> 2160
        height >= 1440 -> 1440
        height >= 1080 -> 1080
        height >= 720 -> 720
        height >= 480 -> 480
        height >= 360 -> 360
        else -> 0
    }

    fun qualityBucketFromName(name: String): Int {
        val tokens = name.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }.toSet()
        return when {
            "2160p" in tokens || "4k" in tokens -> 2160
            "1440p" in tokens -> 1440
            "1080p" in tokens -> 1080
            "720p" in tokens -> 720
            "480p" in tokens -> 480
            "360p" in tokens -> 360
            else -> 0
        }
    }

    fun parseMasterVariants(body: String): List<Pair<Int, String>> {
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
        return out
    }

    /** BCP-47-ish tag for a subtitle lang code, or null when unusable. */
    fun subtitleLangTag(lang: String?): String? {
        val tag = lang?.trim()?.replace('_', '-')?.takeIf {
            it.matches(Regex("^[a-z]{2,3}(-[a-zA-Z0-9]{2,8})?$"))
        } ?: return null
        return tag
    }

    fun parseFolderFiles(html: String, folderUrl: String): List<Pair<String, String>> {
        val origin = Regex("""^(https?://[^/]+)""").find(folderUrl)?.groupValues?.get(1)
            ?: return emptyList()
        return Regex("""href="([^"]+\.(?:mkv|mp4|avi|mov))"""", RegexOption.IGNORE_CASE)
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
    }

    /**
     * Keep only files tagged for this episode. Season folders sometimes hold
     * season packs with no per-episode tags; fall back to everything then.
     */
    fun filterEpisodeFiles(
        files: List<Pair<String, String>>,
        season: Int,
        episode: Int
    ): List<Pair<String, String>> {
        val epTag = "s%02de%02d".format(season, episode)
        val filtered = files.filter { (name, _) ->
            val lower = name.lowercase()
            lower.contains(epTag) || lower.contains("s${season}e${episode}") ||
                (lower.contains("season $season") && lower.contains("episode $episode"))
        }
        return filtered.ifEmpty { files }
    }
}
