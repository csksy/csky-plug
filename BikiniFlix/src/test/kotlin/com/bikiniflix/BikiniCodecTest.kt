package com.bikiniflix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BikiniCodecTest {

    /** A structurally valid PNG header of exactly [idatLength] + 57 bytes. */
    private fun pngHeader(idatLength: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        fun chunk(type: String, data: ByteArray) {
            val len = data.size
            out.write(byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()))
            out.write(type.toByteArray(Charsets.US_ASCII))
            out.write(data)
            out.write(ByteArray(4)) // crc (not validated by the decoder)
        }
        chunk("IHDR", ByteArray(13))
        chunk("IDAT", ByteArray(idatLength))
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    @Test
    fun `png header of 2963 bytes uses the fast path and xor-decodes the payload`() {
        val header = pngHeader(2906)
        assertEquals(2963, header.size)
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val out = BikiniCodec.unwrapPngXor(header + payload)
        assertArrayEquals(payload.map { (it.toInt() xor 0xA5).toByte() }.toByteArray(), out)
    }

    @Test
    fun `small png walks the chunks up to IEND`() {
        val header = pngHeader(3)
        assertTrue(header.size < 2963)
        val payload = byteArrayOf(10, 20)
        val out = BikiniCodec.unwrapPngXor(header + payload)
        assertArrayEquals(payload.map { (it.toInt() xor 0xA5).toByte() }.toByteArray(), out)
    }

    @Test
    fun `non png data is fully xor-decoded`() {
        val data = byteArrayOf(0, 1, 2, 3)
        val out = BikiniCodec.unwrapPngXor(data)
        assertArrayEquals(data.map { (it.toInt() xor 0xA5).toByte() }.toByteArray(), out)
    }

    @Test
    fun `isPng only matches real png magic`() {
        assertTrue(BikiniCodec.isPng(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)))
        assertFalse(BikiniCodec.isPng(byteArrayOf(0, 0, 0, 0x1c, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())))
    }

    @Test
    fun `kindFor picks extensions`() {
        assertEquals("play.m3u8", BikiniCodec.kindFor("https://x/asset/a/master.m3u8"))
        assertEquals("sub.vtt", BikiniCodec.kindFor("https://x/asset/a/captions/en.vtt"))
        assertEquals("seg.mp4", BikiniCodec.kindFor("https://x/asset/a/segment.png"))
    }

    @Test
    fun `rewritePlaylist proxies media lines, map and media uris and fills language`() {
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",URI="/asset/a/audio.m3u8"
            #EXT-X-MAP:URI="/asset/a/init.png"
            #EXTINF:6.006,
            /asset/a/seg1.png
            #EXTINF:6.006,
            https://media.bikiniflix.xyz/asset/a/seg2.png
        """.trimIndent()
        val out = BikiniCodec.rewritePlaylist(playlist, "https://media.bikiniflix.xyz/asset/a/master.m3u8") { "P[$it]" }
        val lines = out.lines().filter { it.isNotBlank() }
        assertEquals(7, lines.size)
        assertTrue(lines[1].contains("LANGUAGE=\"en\""))
        assertTrue(lines[1].contains("NAME=\"English\""))
        assertTrue(lines[1].contains("URI=\"P[https://media.bikiniflix.xyz/asset/a/audio.m3u8]\""))
        assertTrue(lines[2].contains("URI=\"P[https://media.bikiniflix.xyz/asset/a/init.png]\""))
        assertEquals("P[https://media.bikiniflix.xyz/asset/a/seg1.png]", lines[4])
        assertEquals("P[https://media.bikiniflix.xyz/asset/a/seg2.png]", lines[6])
    }

    @Test
    fun `existing LANGUAGE attribute is not overwritten`() {
        val playlist = """#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",LANGUAGE="en-GB",URI="/a.m3u8""""
        val out = BikiniCodec.rewritePlaylist(playlist, "https://media.bikiniflix.xyz/master.m3u8") { "P[$it]" }
        assertTrue(out.contains("LANGUAGE=\"en-GB\""))
        assertEquals(1, Regex("""LANGUAGE="""").findAll(out).count())
    }

    @Test
    fun `languageCodeFor maps real audio names`() {
        assertEquals("en", BikiniCodec.languageCodeFor("English"))
        assertEquals("hi", BikiniCodec.languageCodeFor("Hindi"))
        assertEquals("fr", BikiniCodec.languageCodeFor("French"))
        assertEquals("en", BikiniCodec.languageCodeFor("ENGLISH 2.0"))
        assertEquals("es-419", BikiniCodec.languageCodeFor("Spanish Latin"))
        assertEquals("en", BikiniCodec.languageCodeFor("English (Crunchyroll)"))
        assertEquals(null, BikiniCodec.languageCodeFor("Not A Language"))
    }

    @Test
    fun `cacheSubtitleFile writes a vtt file and returns a file uri`() {
        val text = "WEBVTT\n\n00:01.000 --> 00:02.000\nhello"
        val uri = BikiniCodec.cacheSubtitleFile(
            "https://media.bikiniflix.xyz/asset/bikini1/AbC-123_xyz", text
        )
        assertTrue(uri, uri != null && uri.startsWith("file:") && uri.endsWith(".vtt"))
        val file = java.io.File(java.net.URI(uri))
        assertEquals(text, file.readText())
        // same caption url -> same file, different url -> different file
        assertEquals(
            uri,
            BikiniCodec.cacheSubtitleFile("https://media.bikiniflix.xyz/asset/bikini1/AbC-123_xyz", text)
        )
        assertTrue(
            BikiniCodec.cacheSubtitleFile("https://media.bikiniflix.xyz/asset/bikini1/Other", text) != uri
        )
    }

    @Test
    fun `rewritePlaylist handles the real bikini4 master`() {
        val master = javaClass.getResourceAsStream("/bikini4_master.m3u8")!!
            .readBytes().toString(Charsets.UTF_8)
        val base = "https://media.bikiniflix.xyz/asset/bikini4/master.m3u8"
        val out = BikiniCodec.rewritePlaylist(master, base) { "P[$it]" }

        val original = master.lines().filter { it.isNotBlank() }
        val rewritten = out.lines().filter { it.isNotBlank() }
        assertEquals(original.size, rewritten.size)

        for ((orig, re) in original.zip(rewritten)) {
            if (orig.startsWith("#")) {
                assertTrue(re, re.startsWith("#") || re.contains("P["))
            } else {
                assertTrue(re, re.startsWith("P[https://media.bikiniflix.xyz/asset/bikini4/"))
            }
        }
        // every EXT-X-MEDIA audio uri got proxied and a language
        val mediaCount = master.lines().count { it.startsWith("#EXT-X-MEDIA") }
        val proxiedMedia = out.lines().count { it.startsWith("#EXT-X-MEDIA") && it.contains("URI=\"P[") }
        assertEquals(mediaCount, proxiedMedia)
        val withLanguage = out.lines().count { it.startsWith("#EXT-X-MEDIA") && it.contains("LANGUAGE=") }
        assertEquals(mediaCount, withLanguage)
        assertTrue(mediaCount > 5)
    }
}
