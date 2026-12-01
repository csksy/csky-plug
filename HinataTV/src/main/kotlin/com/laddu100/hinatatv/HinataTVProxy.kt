package com.laddu100.hinatatv

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Localhost HTTP proxy for:
 * 1) AnimePapa PNG+XOR segment decryption, #EXT-X-BYTERANGE removal, and sub/dub audio pairing
 * 2) Multi-audio HLS master DEFAULT=YES/NO rewriting & strict header injection (Sora, Anmx, Zuna)
 * 3) Pre-verified & sanitized VTT/ASS subtitle delivery with proper MIME types and extensions
 */
object HinataTVProxy {
    private const val MAX_SESSIONS = 150
    private const val MAX_SUBTITLES = 250

    private val lock = Any()
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var port: Int = 0
    private val executor = Executors.newCachedThreadPool()
    private val idCounter = AtomicInteger(1)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class ApSession(
        val malId: Int,
        val ep: Int,
        val channel: String,
        @Volatile var token: String,
        val masterPlaylist: String,
        val hasAudioSub: Boolean,
        val hasAudioDub: Boolean,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private data class HlsSession(
        val masterUrl: String,
        val rewrittenMaster: String,
        val headers: Map<String, String>
    )

    private data class SubEntry(
        val bytes: ByteArray,
        val contentType: String
    )

    private val apSessions = ConcurrentHashMap<String, ApSession>()
    private val apOrder = ConcurrentLinkedQueue<String>()

    private val hlsSessions = ConcurrentHashMap<String, HlsSession>()
    private val hlsOrder = ConcurrentLinkedQueue<String>()

    private val subEntries = ConcurrentHashMap<String, SubEntry>()
    private val subOrder = ConcurrentLinkedQueue<String>()

    private val byteRangeRegex = Regex("""^#EXT-X-BYTERANGE:(\d+)(?:@(\d+))?$""")
    private val uriAttrRegex = Regex("""URI="([^"]+)"""")
    private val languageAttrRegex = Regex("""LANGUAGE="([^"]*)"""")
    private val nameAttrRegex = Regex("""NAME="([^"]*)"""")
    private val kaaRubyRegex = Regex("""<ruby>\s*<rt>\s*kaa\.lt\s*</rt>\s*</ruby>""", RegexOption.IGNORE_CASE)
    private val kaaRtRegex = Regex("""<rt>\s*kaa\.lt\s*</rt>""", RegexOption.IGNORE_CASE)

    fun ensureStarted(): Int {
        if (serverSocket != null && !serverSocket!!.isClosed) return port
        synchronized(lock) {
            if (serverSocket != null && !serverSocket!!.isClosed) return port
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            val acceptThread = Thread({
                while (!ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    executor.execute { handleClient(client) }
                }
            }, "HinataTVProxy-Accept").apply { isDaemon = true }
            acceptThread.start()
            return port
        }
    }

    fun registerAnimePapa(
        malId: Int,
        ep: Int,
        channel: String,
        token: String,
        masterPlaylist: String
    ): String? {
        val lines = masterPlaylist.lines()
        val hasTarget = lines.any { line ->
            val trimmed = line.trim()
            !trimmed.startsWith("#") && trimmed.contains("${channel}.direct.pls", ignoreCase = true)
        }
        if (!hasTarget) return null

        val hasAudioSub = lines.any {
            it.contains("TYPE=AUDIO", ignoreCase = true) &&
                it.contains("audio_sub.direct.pls", ignoreCase = true)
        }
        val hasAudioDub = lines.any {
            it.contains("TYPE=AUDIO", ignoreCase = true) &&
                it.contains("audio_dub.direct.pls", ignoreCase = true)
        }

        val p = ensureStarted()
        val sid = "ap${idCounter.getAndIncrement()}"
        apSessions[sid] = ApSession(
            malId = malId,
            ep = ep,
            channel = channel,
            token = token,
            masterPlaylist = masterPlaylist,
            hasAudioSub = hasAudioSub,
            hasAudioDub = hasAudioDub
        )
        apOrder.add(sid)
        while (apOrder.size > MAX_SESSIONS) {
            apOrder.poll()?.let { apSessions.remove(it) }
        }
        return "http://127.0.0.1:$p/ap/$sid/master.m3u8"
    }

    fun registerMultiAudioHls(
        masterUrl: String,
        masterBody: String,
        channel: String,
        headers: Map<String, String>
    ): String? {
        val p = ensureStarted()
        val sid = "hls${idCounter.getAndIncrement()}"
        val rewritten = rewriteHlsMaster(
            masterBody = masterBody,
            masterUrl = masterUrl,
            targetChannel = channel,
            sid = sid,
            proxyPort = p
        ) ?: return null

        hlsSessions[sid] = HlsSession(
            masterUrl = masterUrl,
            rewrittenMaster = rewritten,
            headers = headers
        )
        hlsOrder.add(sid)
        while (hlsOrder.size > MAX_SESSIONS) {
            hlsOrder.poll()?.let { hlsSessions.remove(it) }
        }
        return "http://127.0.0.1:$p/hls/$sid/master.m3u8"
    }

    fun registerSubtitle(rawBytes: ByteArray, isAss: Boolean, isSrt: Boolean = false): String? {
        val content = if (isAss) {
            val text = rawBytes.toString(Charsets.UTF_8)
            if (!isValidSubtitlePayload(text, isAss = true)) return null
            rawBytes
        } else {
            val cleaned = sanitizeVtt(rawBytes.toString(Charsets.UTF_8))
            if (!isValidSubtitlePayload(cleaned, isAss = false)) return null
            cleaned.toByteArray(Charsets.UTF_8)
        }

        val p = ensureStarted()
        val sid = "sub${idCounter.getAndIncrement()}"
        val ext = when {
            isAss -> "ass"
            isSrt -> "srt"
            else -> "vtt"
        }
        val mime = when {
            isAss -> "text/x-ssa; charset=utf-8"
            isSrt -> "application/x-subrip; charset=utf-8"
            else -> "text/vtt; charset=utf-8"
        }
        subEntries[sid] = SubEntry(bytes = content, contentType = mime)
        subOrder.add(sid)
        while (subOrder.size > MAX_SUBTITLES) {
            subOrder.poll()?.let { subEntries.remove(it) }
        }
        return "http://127.0.0.1:$p/sub/$sid/track.$ext"
    }

    fun rewriteHlsMaster(
        masterBody: String,
        masterUrl: String,
        targetChannel: String,
        sid: String,
        proxyPort: Int
    ): String? {
        val lines = masterBody.lines()
        val audioLines = lines.filter { it.trimStart().startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }

        // If the master explicitly carries multiple audio tracks and we asked for dub, verify English exists
        if (audioLines.isNotEmpty() && targetChannel == "dub") {
            val hasEnglish = audioLines.any { isTargetAudioLine(it, "dub") }
            if (!hasEnglish) return null
        }

        val out = StringBuilder(masterBody.length + 512)
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                out.append('\n')
                continue
            }
            if (trimmed.startsWith("#EXT-X-MEDIA:") && trimmed.contains("TYPE=AUDIO")) {
                val isMatch = isTargetAudioLine(trimmed, targetChannel)
                var updated = trimmed
                    .replace(Regex("""DEFAULT=(?:YES|NO)"""), "DEFAULT=${if (isMatch) "YES" else "NO"}")
                    .replace(Regex("""AUTOSELECT=(?:YES|NO)"""), "AUTOSELECT=${if (isMatch) "YES" else "NO"}")
                if (!updated.contains("DEFAULT=")) {
                    updated += ",DEFAULT=${if (isMatch) "YES" else "NO"}"
                }
                updated = uriAttrRegex.replace(updated) { m ->
                    val resolved = resolveUrl(masterUrl, m.groupValues[1])
                    "URI=\"http://127.0.0.1:$proxyPort/hls/$sid/pl?u=${enc(resolved)}\""
                }
                out.append(updated).append('\n')
                continue
            }
            if (trimmed.startsWith("#")) {
                val rewrittenAttr = uriAttrRegex.replace(trimmed) { m ->
                    val resolved = resolveUrl(masterUrl, m.groupValues[1])
                    "URI=\"http://127.0.0.1:$proxyPort/hls/$sid/raw?u=${enc(resolved)}\""
                }
                out.append(rewrittenAttr).append('\n')
                continue
            }
            val resolved = resolveUrl(masterUrl, trimmed)
            out.append("http://127.0.0.1:$proxyPort/hls/$sid/pl?u=${enc(resolved)}\n")
        }
        return out.toString()
    }

    fun buildAnimePapaMaster(
        masterPls: String,
        malId: Int,
        ep: Int,
        channel: String,
        token: String,
        sid: String,
        proxyPort: Int
    ): String {
        val basePlUrl = "${HinataTVApi.AP_BASE}/playlists/${malId}_ep${ep}/"
        val lines = masterPls.lines()
        val out = StringBuilder()
        out.append("#EXTM3U\n")
        out.append("#EXT-X-VERSION:3\n")

        val audioLine = if (channel == "dub") {
            lines.firstOrNull {
                it.startsWith("#EXT-X-MEDIA:") &&
                    it.contains("TYPE=AUDIO") &&
                    it.contains("audio_dub.direct.pls", ignoreCase = true)
            }
        } else {
            lines.firstOrNull {
                it.startsWith("#EXT-X-MEDIA:") &&
                    it.contains("TYPE=AUDIO") &&
                    it.contains("audio_sub.direct.pls", ignoreCase = true)
            }
        }

        val attachSeparateAudio = audioLine != null
        if (audioLine != null) {
            val rawUri = uriAttrRegex.find(audioLine)?.groupValues?.get(1) ?: ""
            val resolved = replaceTokenParam(resolveUrl(basePlUrl, rawUri), token)
            var rewritten = audioLine
                .replace(Regex("""DEFAULT=(?:YES|NO)"""), "DEFAULT=YES")
                .replace(Regex("""AUTOSELECT=(?:YES|NO)"""), "AUTOSELECT=YES")
            rewritten = uriAttrRegex.replace(rewritten) {
                "URI=\"http://127.0.0.1:$proxyPort/ap/$sid/pl?u=${enc(resolved)}\""
            }
            out.append(rewritten).append('\n')
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val nextUri = lines.getOrNull(i + 1)?.trim().orEmpty()
                if (nextUri.contains("${channel}.direct.pls", ignoreCase = true)) {
                    val cleanedInf = if (attachSeparateAudio) {
                        line
                    } else {
                        line.replace(Regex(""",?AUDIO="[^"]*""""), "")
                    }
                    val resolved = replaceTokenParam(resolveUrl(basePlUrl, nextUri), token)
                    out.append(cleanedInf).append('\n')
                    out.append("http://127.0.0.1:$proxyPort/ap/$sid/pl?u=${enc(resolved)}\n")
                }
                i += 2
                continue
            }
            i++
        }
        return out.toString()
    }

    fun rewriteAnimePapaChildPlaylist(
        playlistText: String,
        playlistUrl: String,
        sid: String,
        proxyPort: Int
    ): String {
        val out = StringBuilder(playlistText.length + 512)
        var pendingLen: Long? = null
        var pendingOffset: Long? = null

        for (raw in playlistText.lines()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue

            val br = byteRangeRegex.find(trimmed)
            if (br != null) {
                pendingLen = br.groupValues[1].toLongOrNull()
                pendingOffset = br.groupValues[2].toLongOrNull() ?: pendingOffset
                // Deliberately strip #EXT-X-BYTERANGE because /ap/<sid>/seg returns already-unwrapped TS bytes
                continue
            }

            if (trimmed.startsWith("#")) {
                val rewritten = uriAttrRegex.replace(trimmed) { m ->
                    val resolved = resolveUrl(playlistUrl, m.groupValues[1])
                    "URI=\"http://127.0.0.1:$proxyPort/ap/$sid/seg?u=${enc(resolved)}\""
                }
                out.append(rewritten).append('\n')
                continue
            }

            val resolved = resolveUrl(playlistUrl, trimmed)
            val qs = buildString {
                append("u=").append(enc(resolved))
                if (pendingOffset != null) append("&off=").append(pendingOffset)
                if (pendingLen != null) append("&len=").append(pendingLen)
            }
            out.append("http://127.0.0.1:$proxyPort/ap/$sid/seg?").append(qs).append('\n')
            val curOffset = pendingOffset
            val curLen = pendingLen
            if (curOffset != null && curLen != null) {
                pendingOffset = curOffset + curLen
            }
            pendingLen = null
        }
        return out.toString()
    }

    fun unwrapPngXorSegment(bytes: ByteArray, offsetHint: Long?, lengthHint: Long?): ByteArray {
        val rawSlice = when {
            offsetHint != null && offsetHint > 0 && bytes.size >= 8 && isPngSignature(bytes) -> {
                val start = offsetHint.toInt().coerceAtMost(bytes.size)
                val end = if (lengthHint != null && lengthHint > 0) {
                    (start + lengthHint.toInt()).coerceAtMost(bytes.size)
                } else {
                    bytes.size
                }
                bytes.copyOfRange(start, end)
            }
            bytes.size >= 8 && isPngSignature(bytes) -> {
                val dataStart = findPngEndOffset(bytes)
                if (dataStart in 1 until bytes.size) bytes.copyOfRange(dataStart, bytes.size) else bytes
            }
            else -> bytes
        }

        if (rawSlice.isEmpty()) return rawSlice
        val first = rawSlice[0].toInt() and 0xFF
        val candidateKey = first xor 0x47
        val xorKey = if (rawSlice.size <= 188 || ((rawSlice[188].toInt() and 0xFF) xor candidateKey) == 0x47) {
            candidateKey
        } else {
            listOf(0xFF, 0x5A, 0x00).firstOrNull { k ->
                (first xor k) == 0x47 && (rawSlice.size <= 188 || ((rawSlice[188].toInt() and 0xFF) xor k) == 0x47)
            } ?: candidateKey
        }

        if (xorKey == 0) return rawSlice
        val out = ByteArray(rawSlice.size)
        for (i in rawSlice.indices) {
            out[i] = ((rawSlice[i].toInt() and 0xFF) xor xorKey).toByte()
        }
        return out
    }

    fun sanitizeVtt(raw: String): String {
        val noBom = raw.removePrefix("\uFEFF")
        val noWatermark = kaaRubyRegex.replace(noBom, "")
        return kaaRtRegex.replace(noWatermark, "")
    }

    fun isValidSubtitlePayload(text: String, isAss: Boolean): Boolean {
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.length < 12) return false
        if (trimmed.startsWith("<!DOCTYPE", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true) ||
            trimmed.startsWith("{")
        ) {
            return false
        }
        return if (isAss) {
            trimmed.contains("[Script Info]", ignoreCase = true) ||
                trimmed.contains("Dialogue:", ignoreCase = true)
        } else {
            trimmed.startsWith("WEBVTT", ignoreCase = true) ||
                trimmed.contains("-->")
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            var rangeHeader: String? = null
            while (true) {
                val hdr = readAsciiLine(input) ?: break
                if (hdr.isEmpty()) break
                if (hdr.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = hdr.substringAfter(':').trim()
                }
            }

            if (method != "GET" && method != "HEAD") {
                sendText(output, 405, "Method Not Allowed", "text/plain", "Method Not Allowed", headOnly = false)
                return
            }

            val qIdx = target.indexOf('?')
            val path = if (qIdx >= 0) target.substring(0, qIdx) else target
            val params = if (qIdx >= 0) parseQuery(target.substring(qIdx + 1)) else emptyMap()
            val headOnly = method == "HEAD"

            when {
                path.startsWith("/sub/") -> serveSub(path, output, headOnly)
                path.startsWith("/ap/") -> serveAnimePapa(path, params, rangeHeader, output, headOnly)
                path.startsWith("/hls/") -> serveHls(path, params, rangeHeader, output, headOnly)
                else -> sendText(output, 404, "Not Found", "text/plain", "Not Found", headOnly)
            }
        }
    }

    private fun serveSub(path: String, output: OutputStream, headOnly: Boolean) {
        val segs = path.removePrefix("/sub/").split('/')
        val sid = segs.firstOrNull().orEmpty()
        val entry = subEntries[sid]
        if (entry == null) {
            sendText(output, 404, "Not Found", "text/plain", "Subtitle expired", headOnly)
            return
        }
        sendBytes(output, 200, "OK", entry.contentType, entry.bytes, headOnly = headOnly)
    }

    private fun serveAnimePapa(
        path: String,
        params: Map<String, String>,
        rangeHeader: String?,
        output: OutputStream,
        headOnly: Boolean
    ) {
        val segs = path.removePrefix("/ap/").split('/')
        val sid = segs.getOrNull(0).orEmpty()
        val action = segs.getOrNull(1).orEmpty()
        val session = apSessions[sid]
        if (session == null) {
            sendText(output, 404, "Not Found", "text/plain", "Session expired", headOnly)
            return
        }

        when (action) {
            "master.m3u8" -> {
                val rewritten = buildAnimePapaMaster(
                    masterPls = session.masterPlaylist,
                    malId = session.malId,
                    ep = session.ep,
                    channel = session.channel,
                    token = session.token,
                    sid = sid,
                    proxyPort = port
                )
                sendText(
                    output,
                    200,
                    "OK",
                    "application/vnd.apple.mpegurl; charset=utf-8",
                    rewritten,
                    headOnly
                )
            }
            "pl" -> {
                val rawUrl = params["u"] ?: run {
                    sendText(output, 400, "Bad Request", "text/plain", "Missing u", headOnly)
                    return
                }
                val apHeaders = mapOf(
                    "User-Agent" to HinataTVApi.DESKTOP_UA,
                    "Referer" to "${HinataTVApi.AP_BASE}/",
                    "Origin" to HinataTVApi.AP_BASE
                )
                var urlWithToken = replaceTokenParam(rawUrl, session.token)
                var resp = fetchBytes(urlWithToken, apHeaders, null)
                if (resp.code == 401 || resp.code == 403) {
                    refreshApSessionToken(session)?.let { newToken ->
                        urlWithToken = replaceTokenParam(rawUrl, newToken)
                        resp = fetchBytes(urlWithToken, apHeaders, null)
                    }
                }
                if (resp.code !in 200..299) {
                    sendText(output, resp.code.coerceAtLeast(502), "Upstream Error", "text/plain", "", headOnly)
                    return
                }
                val rewritten = rewriteAnimePapaChildPlaylist(
                    playlistText = resp.body.toString(Charsets.UTF_8),
                    playlistUrl = urlWithToken,
                    sid = sid,
                    proxyPort = port
                )
                sendText(
                    output,
                    200,
                    "OK",
                    "application/vnd.apple.mpegurl; charset=utf-8",
                    rewritten,
                    headOnly
                )
            }
            "seg" -> {
                val rawUrl = params["u"] ?: run {
                    sendText(output, 400, "Bad Request", "text/plain", "Missing u", headOnly)
                    return
                }
                val off = params["off"]?.toLongOrNull()
                val len = params["len"]?.toLongOrNull()
                val apHeaders = mapOf(
                    "User-Agent" to HinataTVApi.DESKTOP_UA,
                    "Referer" to "${HinataTVApi.AP_BASE}/",
                    "Origin" to HinataTVApi.AP_BASE
                )
                val upstreamRange = if (off != null && len != null && len > 0) {
                    "bytes=$off-${off + len - 1}"
                } else {
                    null
                }
                val resp = fetchBytes(rawUrl, apHeaders, upstreamRange)
                if (resp.code !in 200..299) {
                    sendText(output, resp.code.coerceAtLeast(502), "Upstream Error", "text/plain", "", headOnly)
                    return
                }
                // If HTTP 206 matched our exact byte range, do NOT slice again by off
                val unwrapped = if (resp.code == 206) {
                    unwrapPngXorSegment(resp.body, offsetHint = null, lengthHint = null)
                } else {
                    unwrapPngXorSegment(resp.body, offsetHint = off, lengthHint = len)
                }
                sendBytesWithRange(output, "video/mp2t", unwrapped, rangeHeader, headOnly)
            }
            else -> sendText(output, 404, "Not Found", "text/plain", "Unknown action", headOnly)
        }
    }

    private fun serveHls(
        path: String,
        params: Map<String, String>,
        rangeHeader: String?,
        output: OutputStream,
        headOnly: Boolean
    ) {
        val segs = path.removePrefix("/hls/").split('/')
        val sid = segs.getOrNull(0).orEmpty()
        val action = segs.getOrNull(1).orEmpty()
        val session = hlsSessions[sid]
        if (session == null) {
            sendText(output, 404, "Not Found", "text/plain", "Session expired", headOnly)
            return
        }

        when (action) {
            "master.m3u8" -> {
                sendText(
                    output,
                    200,
                    "OK",
                    "application/vnd.apple.mpegurl; charset=utf-8",
                    session.rewrittenMaster,
                    headOnly
                )
            }
            "pl" -> {
                val targetUrl = params["u"] ?: run {
                    sendText(output, 400, "Bad Request", "text/plain", "Missing u", headOnly)
                    return
                }
                val resp = fetchBytes(targetUrl, session.headers, null)
                if (resp.code !in 200..299) {
                    sendText(output, resp.code.coerceAtLeast(502), "Upstream Error", "text/plain", "", headOnly)
                    return
                }
                val childText = resp.body.toString(Charsets.UTF_8)
                val rewritten = rewriteGenericChildPlaylist(
                    playlistText = childText,
                    playlistUrl = targetUrl,
                    sid = sid,
                    proxyPort = port
                )
                sendText(
                    output,
                    200,
                    "OK",
                    "application/vnd.apple.mpegurl; charset=utf-8",
                    rewritten,
                    headOnly
                )
            }
            "raw" -> {
                val targetUrl = params["u"] ?: run {
                    sendText(output, 400, "Bad Request", "text/plain", "Missing u", headOnly)
                    return
                }
                streamUpstream(targetUrl, session.headers, rangeHeader, output, headOnly)
            }
            else -> sendText(output, 404, "Not Found", "text/plain", "Unknown action", headOnly)
        }
    }

    private fun rewriteGenericChildPlaylist(
        playlistText: String,
        playlistUrl: String,
        sid: String,
        proxyPort: Int
    ): String {
        val out = StringBuilder(playlistText.length + 512)
        for (raw in playlistText.lines()) {
            val trimmed = raw.trimEnd('\r').trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("#")) {
                val rewritten = uriAttrRegex.replace(trimmed) { m ->
                    val resolved = resolveUrl(playlistUrl, m.groupValues[1])
                    "URI=\"http://127.0.0.1:$proxyPort/hls/$sid/raw?u=${enc(resolved)}\""
                }
                out.append(rewritten).append('\n')
            } else {
                val resolved = resolveUrl(playlistUrl, trimmed)
                out.append("http://127.0.0.1:$proxyPort/hls/$sid/raw?u=${enc(resolved)}\n")
            }
        }
        return out.toString()
    }

    private fun streamUpstream(
        url: String,
        headers: Map<String, String>,
        rangeHeader: String?,
        output: OutputStream,
        headOnly: Boolean
    ) {
        val req = buildOkRequest(url, headers, rangeHeader)
        try {
            httpClient.newCall(req).execute().use { resp ->
                val code = resp.code
                if (!resp.isSuccessful) {
                    sendText(output, code.coerceAtLeast(502), "Upstream Error", "text/plain", "", headOnly)
                    return
                }
                val contentType = resp.header("Content-Type") ?: "application/octet-stream"
                val contentLen = resp.body.contentLength()
                val contentRange = resp.header("Content-Range")

                val hdr = StringBuilder()
                val statusText = if (code == 206) "Partial Content" else "OK"
                hdr.append("HTTP/1.1 $code $statusText\r\n")
                hdr.append("Content-Type: $contentType\r\n")
                hdr.append("Accept-Ranges: bytes\r\n")
                if (contentRange != null) hdr.append("Content-Range: $contentRange\r\n")
                if (contentLen >= 0) hdr.append("Content-Length: $contentLen\r\n")
                hdr.append("Connection: close\r\n\r\n")
                output.write(hdr.toString().toByteArray(Charsets.US_ASCII))

                if (!headOnly) {
                    resp.body.byteStream().use { upstream ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val read = upstream.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                        }
                    }
                }
                output.flush()
            }
        } catch (_: Exception) {
            runCatching { sendText(output, 502, "Upstream Error", "text/plain", "", headOnly) }
        }
    }

    private fun refreshApSessionToken(session: ApSession): String? {
        val url = "${HinataTVApi.AP_BASE}/api/session"
        val payload = """{"malId":${session.malId},"episode":${session.ep}}"""
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", HinataTVApi.DESKTOP_UA)
            .header("Referer", "${HinataTVApi.AP_BASE}/")
            .header("Origin", HinataTVApi.AP_BASE)
            .post(payload)
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body.string()
                val parsed = HinataTVApi.mapper.readValue(body, ApSessionResponse::class.java)
                if (parsed.token.isNotBlank()) {
                    session.token = parsed.token
                    parsed.token
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private data class BytesResp(val code: Int, val body: ByteArray)

    private fun fetchBytes(url: String, headers: Map<String, String>, rangeHeader: String?): BytesResp {
        val req = buildOkRequest(url, headers, rangeHeader)
        return try {
            httpClient.newCall(req).execute().use { resp ->
                BytesResp(resp.code, resp.body.bytes())
            }
        } catch (_: Exception) {
            BytesResp(502, ByteArray(0))
        }
    }

    private fun buildOkRequest(url: String, headers: Map<String, String>, rangeHeader: String?): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (!rangeHeader.isNullOrBlank()) {
            builder.header("Range", rangeHeader)
        }
        return builder.build()
    }

    private fun isTargetAudioLine(line: String, targetChannel: String): Boolean {
        val lang = languageAttrRegex.find(line)?.groupValues?.get(1)?.lowercase().orEmpty()
        val name = nameAttrRegex.find(line)?.groupValues?.get(1)?.lowercase().orEmpty()
        return if (targetChannel == "dub") {
            lang == "en" || lang == "eng" || name.contains("english") || name.contains("dub")
        } else {
            lang == "ja" || lang == "jpn" || name.contains("japanese") || name.contains("orig")
        }
    }

    private fun isPngSignature(bytes: ByteArray): Boolean {
        return bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
    }

    private fun findPngEndOffset(bytes: ByteArray): Int {
        var offset = 8
        while (offset + 12 <= bytes.size) {
            val len = ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
            if (len < 0 || offset + 12 + len > bytes.size) break
            val isIend = bytes[offset + 4] == 'I'.code.toByte() &&
                bytes[offset + 5] == 'E'.code.toByte() &&
                bytes[offset + 6] == 'N'.code.toByte() &&
                bytes[offset + 7] == 'D'.code.toByte()
            offset += 12 + len
            if (isIend) return offset
        }
        return 0
    }

    private fun replaceTokenParam(url: String, token: String): String {
        val encoded = enc(token)
        return when {
            Regex("""([?&])t=[^&]*""").containsMatchIn(url) ->
                url.replace(Regex("""([?&])t=[^&]*"""), "$1t=$encoded")
            url.contains("?") -> "$url&t=$encoded"
            else -> "$url?t=$encoded"
        }
    }

    private fun resolveUrl(baseUrl: String, relative: String): String {
        if (relative.startsWith("http://") || relative.startsWith("https://")) return relative
        return runCatching { URI(baseUrl).resolve(relative).toString() }.getOrDefault(relative)
    }

    private fun sendBytesWithRange(
        output: OutputStream,
        contentType: String,
        data: ByteArray,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',')
            val startStr = spec.substringBefore('-')
            val endStr = spec.substringAfter('-', "")
            val total = data.size
            val start = startStr.toIntOrNull()?.coerceIn(0, (total - 1).coerceAtLeast(0)) ?: 0
            val end = (endStr.toIntOrNull() ?: (total - 1)).coerceIn(start, (total - 1).coerceAtLeast(start))
            val slice = if (total == 0) ByteArray(0) else data.copyOfRange(start, end + 1)
            val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: $contentType\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Content-Range: bytes $start-$end/$total\r\n" +
                "Content-Length: ${slice.size}\r\n" +
                "Connection: close\r\n\r\n"
            output.write(hdr.toByteArray(Charsets.US_ASCII))
            if (!headOnly && slice.isNotEmpty()) output.write(slice)
            output.flush()
            return
        }
        sendBytes(output, 200, "OK", contentType, data, headOnly)
    }

    private fun sendText(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
        headOnly: Boolean
    ) {
        sendBytes(output, code, reason, contentType, body.toByteArray(Charsets.UTF_8), headOnly)
    }

    private fun sendBytes(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        bytes: ByteArray,
        headOnly: Boolean
    ) {
        val hdr = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(hdr.toByteArray(Charsets.US_ASCII))
        if (!headOnly && bytes.isNotEmpty()) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) dec(pair.substring(0, eq)) else dec(pair)
            val value = if (eq >= 0) dec(pair.substring(eq + 1)) else ""
            map[key] = value
        }
        return map
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (baos.size() == 0) null else baos.toString(Charsets.US_ASCII.name())
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString(Charsets.US_ASCII.name())
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")
    private fun dec(v: String): String = URLDecoder.decode(v, "UTF-8")
}
