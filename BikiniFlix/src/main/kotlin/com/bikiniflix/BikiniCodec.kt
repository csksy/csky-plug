package com.bikiniflix

import java.net.URI
import java.util.Locale

/**
 * Pure decoding logic for Bikini 4 Multi, kept free of Android dependencies
 * so it can be unit tested on the JVM.
 */
internal object BikiniCodec {

    fun isPng(data: ByteArray): Boolean =
        data.size >= 8 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() &&
            data[2] == 'N'.code.toByte() && data[3] == 'G'.code.toByte()

    /**
     * Exact port of the site player's loader: skip the PNG signature and chunks
     * until IEND, then XOR every remaining byte with 0xA5.
     */
    fun unwrapPngXor(data: ByteArray): ByteArray {
        var offset = 0
        if (isPng(data)) {
            offset = if (data.size >= 2963) {
                2963
            } else {
                var pos = 8
                while (pos + 12 <= data.size) {
                    val length = ((data[pos].toInt() and 0xFF) shl 24) or
                        ((data[pos + 1].toInt() and 0xFF) shl 16) or
                        ((data[pos + 2].toInt() and 0xFF) shl 8) or
                        (data[pos + 3].toInt() and 0xFF)
                    if (length < 0 || length > data.size - pos - 12) break
                    val isEnd = data[pos + 4] == 'I'.code.toByte() && data[pos + 5] == 'E'.code.toByte() &&
                        data[pos + 6] == 'N'.code.toByte() && data[pos + 7] == 'D'.code.toByte()
                    pos += length + 12
                    if (isEnd) {
                        offset = pos
                        break
                    }
                }
                offset
            }
        }
        val out = ByteArray(data.size - offset)
        for (i in out.indices) out[i] = (data[offset + i].toInt() xor 0xA5).toByte()
        return out
    }

    fun resolveUrl(base: String, ref: String): String =
        try {
            URI(base).resolve(ref).toString()
        } catch (_: Exception) {
            ref
        }

    fun kindFor(url: String): String = when {
        url.contains(".m3u8") -> "play.m3u8"
        url.contains(".vtt") -> "sub.vtt"
        else -> "seg.mp4"
    }

    /**
     * Rewrites every media reference of an HLS playlist through [proxify] and
     * fills in a missing `LANGUAGE` attribute for audio/subtitle renditions,
     * so the player lists real track names instead of "und".
     */
    fun rewritePlaylist(text: String, baseUrl: String, proxify: (String) -> String): String {
        val sb = StringBuilder()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.isEmpty() -> sb.append(rawLine)
                line.startsWith("#") -> {
                    var rewritten = line
                    if (line.startsWith("#EXT-X-MEDIA") && !line.contains("LANGUAGE=")) {
                        val name = Regex("""NAME="([^"]*)"""").find(line)?.groupValues?.get(1)
                        val code = name?.let { languageCodeFor(it) }
                        if (code != null) {
                            rewritten = rewritten.replaceFirst(
                                Regex("""(TYPE=(?:AUDIO|SUBTITLES))"""),
                                "$1,LANGUAGE=\"$code\""
                            )
                        }
                    }
                    if (rewritten.contains("URI=\"")) {
                        rewritten = Regex("""URI="([^"]+)"""").replace(rewritten) { m ->
                            "URI=\"" + proxify(resolveUrl(baseUrl, m.groupValues[1])) + "\""
                        }
                    }
                    sb.append(rewritten)
                }
                else -> sb.append(proxify(resolveUrl(baseUrl, line)))
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    private val extraLanguageNames = mapOf(
        "spanish latin" to "es-419",
        "latin spanish" to "es-419",
        "portuguese brazil" to "pt-BR",
        "english (crunchyroll)" to "en",
    )

    /** ISO language code for a human readable track name like "English". */
    /** ISO language code for a human readable track name like "English". */
    fun languageCodeFor(name: String): String? {
        val clean = name
            .replace(Regex("""\s*\(.*?\)"""), "")
            .replace(Regex("""\s+\d\.\d.*$"""), "")
            .trim()
        if (clean.isBlank()) return null
        extraLanguageNames[clean.lowercase()]?.let { return it }

        val locales = Locale.getAvailableLocales()
        locales.firstOrNull {
            it.displayLanguage.equals(clean, ignoreCase = true) && it.language.isNotBlank()
        }?.let { return it.language }
        locales.firstOrNull {
            it.getDisplayLanguage(Locale.ENGLISH).equals(clean, ignoreCase = true) && it.language.isNotBlank()
        }?.let { return it.language }

        // a raw code like "en" or "hi" is used as-is when it is a known language
        val lower = clean.lowercase()
        if (lower.length in 2..3 && locales.any { it.language == lower }) return lower
        return null
    }

    /**
     * Stores a caption as a local `.vtt` file and returns its `file://` uri.
     * CloudStream derives the subtitle mime type from the url extension and
     * ExoPlayer reads file uris natively, so no local server is needed.
     */
    fun cacheSubtitleFile(captionUrl: String, text: String): String? = runCatching {
        // the asset token is unique per caption file, so names never collide
        val key = captionUrl.substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9_-]"), "_")
            .take(64)
        val file = java.io.File(System.getProperty("java.io.tmpdir"), "koto_sub_$key.vtt")
        if (!file.exists() || file.length() == 0L) file.writeText(text, Charsets.UTF_8)
        file.toURI().toString()
    }.getOrNull()
}
