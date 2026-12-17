package com.bikiniflix

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URL
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end test of the real [BikiniProxyServer] against a local mock of
 * media.bikiniflix.xyz: playlists must be rewritten and PNG-XOR segments must
 * come back as plain fMP4.
 */
class BikiniProxyServerTest {

    private lateinit var server: HttpServer
    private var upstreamPort = 0

    private val payload = "styp-video-payload".toByteArray()

    private fun pngHeader(idatLength: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        fun chunk(type: String, data: ByteArray) {
            val len = data.size
            out.write(byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()))
            out.write(type.toByteArray(Charsets.US_ASCII))
            out.write(data)
            out.write(ByteArray(4))
        }
        chunk("IHDR", ByteArray(13))
        chunk("IDAT", ByteArray(idatLength))
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private val wrappedSegment: ByteArray =
        pngHeader(2906) + payload.map { (it.toInt() xor 0xA5).toByte() }.toByteArray()

    private val masterText = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",URI="/audio.m3u8"
        #EXT-X-MAP:URI="/init.png"
        #EXTINF:4.0,
        /seg1.png
    """.trimIndent()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = when {
                path.endsWith("master.m3u8") -> masterText.toByteArray()
                path.endsWith("audio.m3u8") -> "#EXTM3U\n#EXTINF:4.0,\n/audio1.png\n".toByteArray()
                path.endsWith("init.png") -> wrappedSegment
                else -> wrappedSegment
            }
            val contentType =
                if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "application/octet-stream"
            exchange.responseHeaders.add("Content-Type", contentType)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        upstreamPort = server.address.port
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `proxy rewrites playlists and unwraps png-xor segments`() {
        val upstream = "http://127.0.0.1:$upstreamPort/master.m3u8"
        val proxied = BikiniProxyServer.proxify(upstream, "play.m3u8")
        assertTrue(proxied, proxied.startsWith("http://127.0.0.1:"))
        assertTrue(proxied.contains("/play.m3u8?u="))

        val playlist = URL(proxied).readText()
        assertTrue(playlist, playlist.startsWith("#EXTM3U"))
        // every media reference goes through the proxy now
        assertTrue(playlist, playlist.contains("URI=\"http://127.0.0.1:"))
        // the audio rendition got a language so the player shows a real track name
        assertTrue(playlist, playlist.contains("LANGUAGE=\"en\""))
        assertTrue(playlist, playlist.contains("NAME=\"English\""))
        val segmentLines = playlist.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(1, segmentLines.size)

        val segment = URL(segmentLines[0]).readBytes()
        assertArrayEquals(payload, segment)
    }

    @Test
    fun `proxied audio playlist and map uri also unwrap`() {
        val upstream = "http://127.0.0.1:$upstreamPort/master.m3u8"
        val playlist = URL(BikiniProxyServer.proxify(upstream, "play.m3u8")).readText()

        val audioUri = Regex("""URI="([^"]+)"""").find(playlist)!!.groupValues[1]
        val audioPlaylist = URL(audioUri).readText()
        assertTrue(audioPlaylist.startsWith("#EXTM3U"))
        val audioSeg = audioPlaylist.lines().first { it.isNotBlank() && !it.startsWith("#") }
        assertArrayEquals(payload, URL(audioSeg).readBytes())

        val mapUri = Regex("""#EXT-X-MAP:URI="([^"]+)"""").find(playlist)!!.groupValues[1]
        assertArrayEquals(payload, URL(mapUri).readBytes())
    }
}
