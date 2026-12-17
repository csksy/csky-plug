package com.bikiniflix

import com.lagradost.api.Log
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Localhost decoder for Bikini 4 Multi only.
 *
 * The site serves its HLS segments as fake PNG files whose payload is XOR-ed
 * with 0xA5 (source4 JSON says `"encoded":"png-xor-a5"`). ExoPlayer cannot
 * decode that on its own, so this server rewrites the playlists (also filling
 * in missing track languages), downloads each segment, strips the PNG
 * container and XOR-decodes it back to fMP4 before handing it to the player
 * (see [BikiniCodec]).
 *
 * Bikini 1 needs none of this: its segments are plain fMP4 and it is played
 * directly.
 */
object BikiniProxyServer {

    private const val TAG = "BikiniProxy"
    private const val SITE_ORIGIN = "https://bikiniflix.xyz"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private var serverSocket: ServerSocket? = null
    private var serverPort = 0

    @Volatile
    private var running = false

    private val token: String = UUID.randomUUID().toString().replace("-", "").take(16)

    // playlists are static per asset - keep the rewritten text around
    private val playlistCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Synchronized
    private fun ensureServer(): Int {
        if (running && serverPort > 0) return serverPort
        return try {
            val socket = ServerSocket(0)
            serverSocket = socket
            serverPort = socket.localPort
            running = true
            Log.d(TAG, "proxy listening on 127.0.0.1:$serverPort")
            Thread {
                while (running) {
                    try {
                        val client = socket.accept()
                        Thread { handleRequest(client) }.start()
                    } catch (e: Exception) {
                        if (running) Log.e(TAG, "accept error: ${e.message}")
                    }
                }
            }.apply { isDaemon = true }.start()
            serverPort
        } catch (e: Exception) {
            Log.e(TAG, "could not start proxy: ${e.message}")
            0
        }
    }

    /** Wraps [target] in a localhost url ending in [name] (extension drives player sniffing). */
    fun proxify(target: String, name: String): String {
        val port = ensureServer()
        if (port == 0) return target
        return "http://127.0.0.1:$port/$token/$name?u=" + URLEncoder.encode(target, "UTF-8")
    }

    // ------------------------------------------------------------------ request handling

    private fun handleRequest(client: Socket) {
        client.use { socket ->
            try {
                val input = BufferedInputStream(socket.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: "GET"
                val path = parts.getOrNull(1) ?: return
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }

                val qIndex = path.indexOf('?')
                val rawQuery = if (qIndex >= 0) path.substring(qIndex + 1) else ""
                if (!path.startsWith("/$token/")) {
                    writeResponse(socket.getOutputStream(), 404, "text/plain", ByteArray(0), method == "HEAD")
                    return
                }

                val target = rawQuery.split('&')
                    .firstOrNull { it.startsWith("u=") }
                    ?.substring(2)
                    ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                if (target == null || !target.startsWith("http")) {
                    writeResponse(socket.getOutputStream(), 400, "text/plain", ByteArray(0), method == "HEAD")
                    return
                }

                val request = Request.Builder()
                    .url(target)
                    .header("User-Agent", USER_AGENT)
                    .header("Origin", SITE_ORIGIN)
                    .header("Referer", "$SITE_ORIGIN/")
                    .header("Accept", "*/*")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.bytes() ?: ByteArray(0)
                    val head = String(body, 0, minOf(body.size, 96), Charsets.UTF_8).trimStart('\uFEFF')
                    when {
                        head.startsWith("#EXTM3U") -> {
                            if (playlistCache.size > 200) playlistCache.clear()
                            val rewritten = playlistCache[target] ?: BikiniCodec.rewritePlaylist(
                                String(body, Charsets.UTF_8), target
                            ) { absolute -> proxify(absolute, BikiniCodec.kindFor(absolute)) }
                                .also { playlistCache[target] = it }
                            writeResponse(
                                socket.getOutputStream(), 200,
                                "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8),
                                method == "HEAD"
                            )
                        }
                        head.startsWith("WEBVTT") -> writeResponse(
                            socket.getOutputStream(), 200, "text/vtt; charset=utf-8", body, method == "HEAD"
                        )
                        BikiniCodec.isPng(body) -> writeResponse(
                            socket.getOutputStream(), 200, "video/mp4",
                            BikiniCodec.unwrapPngXor(body), method == "HEAD"
                        )
                        else -> writeResponse(
                            socket.getOutputStream(), 200, "application/octet-stream", body, method == "HEAD"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "request error: ${e.message}")
                runCatching {
                    writeResponse(socket.getOutputStream(), 502, "text/plain", ByteArray(0), false)
                }
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun writeResponse(
        out: OutputStream,
        code: Int,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean
    ) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Bad Gateway"
        }
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly) out.write(body)
        out.flush()
    }
}
