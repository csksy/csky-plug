package com.laddu100.hinatatv

import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class HinataTVTest {

    @Test
    fun `test PNG chunk extraction and vpAg decryption roundtrip`() {
        val aesKey = ByteArray(32) { (it + 1).toByte() }
        val expectedJson = """{"p":[{"source":[{"src":"https://example.com/master.txt","label":"both"}]}]}"""
            .toByteArray(Charsets.UTF_8)

        // Encrypt using JS-compatible xorshift32 + AES-GCM into synthetic PNG vpAg chunk
        val initSeed = 0x12345678
        var seed = initSeed
        val xored = ByteArray(4 + expectedJson.size)
        ByteBuffer.wrap(xored, 0, 4).putInt(initSeed)
        for (i in expectedJson.indices) {
            seed = seed xor (seed shl 13)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5)
            xored[4 + i] = (expectedJson[i].toInt() xor ((seed ushr 24) and 0xFF)).toByte()
        }

        val respAad = byteArrayOf(1, 2, 3, 4, 5)
        val respIv = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 1, 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, respIv))
        cipher.updateAAD(respAad)
        val encrypted = cipher.doFinal(xored)

        val vpAgPayload = respAad + respIv + encrypted
        val png = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            write(ByteBuffer.allocate(4).putInt(vpAgPayload.size).array())
            write("vpAg".toByteArray(Charsets.US_ASCII))
            write(vpAgPayload)
            write(ByteArray(4)) // mock CRC
        }.toByteArray()

        val extracted = AnmxCrypto.extractPngChunk(png, "vpAg")
        assertNotNull(extracted)
        val decrypted = AnmxCrypto.decryptVpAg(aesKey, extracted!!)
        assertEquals(String(expectedJson, Charsets.UTF_8), String(decrypted, Charsets.UTF_8))
    }

    @Test
    fun `test AnimePapa PNG XOR unwrap and master audio pairing`() {
        // Fake TS payload (two 188-byte packets starting with 0x47) XORed with 0x5A behind a fake PNG
        val rawTs = ByteArray(376) { 0x11 }.apply {
            this[0] = 0x47
            this[188] = 0x47
        }
        val xorKey = 0x5A
        val encodedTs = ByteArray(rawTs.size) { ((rawTs[it].toInt() and 0xFF) xor xorKey).toByte() }
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + encodedTs

        val unwrapped = HinataTVProxy.unwrapPngXorSegment(fakePng, offsetHint = 8L, lengthHint = 376L)
        assertEquals(0x47, unwrapped[0].toInt() and 0xFF)
        assertEquals(0x47, unwrapped[188].toInt() and 0xFF)
        assertTrue(rawTs.contentEquals(unwrapped))

        val masterWithAudioDub = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",LANGUAGE="en",URI="audio_dub.direct.pls?t=abc"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="audio"
            sub.direct.pls?t=abc
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,AUDIO="audio"
            dub.direct.pls?t=abc
        """.trimIndent()

        val subMaster = HinataTVProxy.buildAnimePapaMaster(
            masterPls = masterWithAudioDub,
            malId = 32281,
            ep = 1,
            channel = "sub",
            token = "tok1",
            sid = "ap99",
            proxyPort = 18080
        )
        assertFalse("Sub master must NOT attach audio_dub", subMaster.contains("audio_dub"))
        assertFalse("Sub master must strip AUDIO=\"audio\" when muxed", subMaster.contains("AUDIO=\"audio\""))
        assertTrue(subMaster.contains("sub.direct.pls"))

        val dubMaster = HinataTVProxy.buildAnimePapaMaster(
            masterPls = masterWithAudioDub,
            malId = 32281,
            ep = 1,
            channel = "dub",
            token = "tok1",
            sid = "ap99",
            proxyPort = 18080
        )
        assertTrue("Dub master must attach audio_dub", dubMaster.contains("audio_dub.direct.pls"))
        assertTrue("Dub master must keep AUDIO=\"audio\"", dubMaster.contains("AUDIO=\"audio\""))
        assertTrue(dubMaster.contains("dub.direct.pls"))
    }

    @Test
    fun `test multi-audio HLS DEFAULT rewriting and strict dub guard`() {
        val multiMaster = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Japanese",LANGUAGE="ja",DEFAULT=YES,AUTOSELECT=YES,URI="aud_ja.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",LANGUAGE="en",DEFAULT=NO,AUTOSELECT=NO,URI="aud_en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,AUDIO="aud"
            video.m3u8
        """.trimIndent()

        val dubMaster = HinataTVProxy.rewriteHlsMaster(
            masterBody = multiMaster,
            masterUrl = "https://cdn.example.com/hls/master.m3u8",
            targetChannel = "dub",
            sid = "hls1",
            proxyPort = 18080
        )
        assertNotNull(dubMaster)
        val jaLine = dubMaster!!.lines().first { it.contains("Japanese") }
        val enLine = dubMaster.lines().first { it.contains("English") }
        assertTrue(jaLine.contains("DEFAULT=NO"))
        assertTrue(enLine.contains("DEFAULT=YES"))

        val subOnlyMulti = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Japanese",LANGUAGE="ja",DEFAULT=YES,URI="aud_ja.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,AUDIO="aud"
            video.m3u8
        """.trimIndent()
        assertNull(
            HinataTVProxy.rewriteHlsMaster(
                masterBody = subOnlyMulti,
                masterUrl = "https://cdn.example.com/hls/master.m3u8",
                targetChannel = "dub",
                sid = "hls2",
                proxyPort = 18080
            )
        )
    }

    @Test
    fun `test VTT watermark removal and HTML payload rejection`() {
        val dirtyVtt = """
            WEBVTT

            00:00:01.000 --> 00:00:04.000
            Hello <ruby><rt>kaa.lt</rt></ruby> world!
        """.trimIndent()
        val cleaned = HinataTVProxy.sanitizeVtt(dirtyVtt)
        assertFalse(cleaned.contains("kaa.lt"))
        assertTrue(cleaned.contains("Hello  world!"))
        assertTrue(HinataTVProxy.isValidSubtitlePayload(cleaned, isAss = false))
        assertFalse(HinataTVProxy.isValidSubtitlePayload("<html><body>403 Forbidden</body></html>", isAss = false))
        assertTrue(HinataTVProxy.isValidSubtitlePayload("[Script Info]\nTitle: Test", isAss = true))
    }

    @Test
    fun `live test home search load Frieren and Your Name movie Sub and Dub`() = runBlocking {
        val provider = HinataTVProvider()

        val latest = provider.getMainPage(1, MainPageRequest("Latest Episodes", "", false))
        val latestList = latest.items.firstOrNull()?.list ?: emptyList()
        assertTrue("Latest episodes must not be empty", latestList.isNotEmpty())
        println("Latest count=${latestList.size}, first=${latestList.first().name}")

        val movies = provider.getMainPage(1, MainPageRequest("Anime Movies", "format=MOVIE&sort=TRENDING_DESC", false))
        val moviesList = movies.items.firstOrNull()?.list ?: emptyList()
        assertTrue("Movies browse must not be empty", moviesList.isNotEmpty())
        println("Movies count=${moviesList.size}, hasNext=${movies.hasNext}")

        val searchResults = provider.search("Frieren")
        assertTrue("Search results must not be empty", searchResults.any { it.url.contains("/anime/154587") })

        // Test TV series with Sub + Dub + Real Episode Names
        val frieren = provider.load("https://hinatatv.site/anime/154587") as AnimeLoadResponse
        val fSub = frieren.episodes[DubStatus.Subbed] ?: emptyList()
        val fDub = frieren.episodes[DubStatus.Dubbed] ?: emptyList()
        assertTrue("Frieren sub >= 28", fSub.size >= 28)
        assertTrue("Frieren dub >= 28", fDub.size >= 28)
        assertEquals("The Journey's End", fSub.first().name)
        println("Frieren ep1='${fSub.first().name}', thumb='${fSub.first().posterUrl}'")

        // Test Movie Sub & Dub separation (Your Name. 21519)
        val yourName = provider.load("https://hinatatv.site/anime/21519") as AnimeLoadResponse
        assertEquals("Movies with dub must be promoted to TvType.Anime for Sub/Dub UI", TvType.Anime, yourName.type)
        val ynSub = yourName.episodes[DubStatus.Subbed] ?: emptyList()
        val ynDub = yourName.episodes[DubStatus.Dubbed] ?: emptyList()
        assertTrue("Your Name must have Sub", ynSub.isNotEmpty())
        assertTrue("Your Name must have Dub", ynDub.isNotEmpty())
        println("Your Name: type=${yourName.type}, sub=${ynSub.size}, dub=${ynDub.size}")

        // Test massive series RSC parsing (One Piece 21, 1100+ episodes)
        val onePiece = provider.load("https://hinatatv.site/anime/21") as AnimeLoadResponse
        val opSub = onePiece.episodes[DubStatus.Subbed] ?: emptyList()
        assertTrue("One Piece must have > 1100 episodes (got ${opSub.size})", opSub.size > 1100)
        assertFalse("One Piece ep1 must have real title", opSub.first().name?.startsWith("Episode ") == true)
        println("One Piece: episodes=${opSub.size}, ep1='${opSub.first().name}'")
    }

    @Test
    fun `live test all sources and verified subtitles on Frieren and Your Name`() = runBlocking {
        val provider = HinataTVProvider()

        for ((label, marker) in listOf(
            "Frieren Sub" to "hinatatv|154587|1|sub|52991",
            "Frieren Dub" to "hinatatv|154587|1|dub|52991",
            "Solo Leveling Sub" to "hinatatv|151807|1|sub|52299",
            "Your Name Sub" to "hinatatv|21519|1|sub|32281",
            "Your Name Dub" to "hinatatv|21519|1|dub|32281"
        )) {
            val links = mutableListOf<ExtractorLink>()
            val subs = mutableListOf<SubtitleFile>()
            val ok = provider.loadLinks(
                data = marker,
                isCasting = false,
                subtitleCallback = { subs.add(it) },
                callback = { links.add(it) }
            )
            println("[$label] links=${links.map { it.name }} subs=${subs.map { it.lang }}")
            assertTrue("$label should return links", ok && links.isNotEmpty())

            // Verify AnimePapa & Anmx local proxy URLs actually serve valid #EXTM3U and TS bytes (0x47)
            for (link in links) {
                if (link.url.startsWith("http://127.0.0.1")) {
                    val master = httpGetText(link.url, emptyMap())
                    assertTrue("${link.name} master not #EXTM3U", master.contains("#EXTM3U"))
                    val childUrl = master.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    assertNotNull("${link.name} missing child playlist URI", childUrl)
                    val child = httpGetText(childUrl!!, emptyMap())
                    assertTrue("${link.name} child not #EXTM3U", child.contains("#EXTM3U"))
                    val segUrl = child.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    assertNotNull("${link.name} missing segment URI", segUrl)
                    val segBytes = httpGetBytes(segUrl!!, emptyMap())
                    assertTrue("${link.name} segment empty", segBytes.isNotEmpty())
                    // HLS could use fMP4 (for multi-audio) or MPEG-TS (0x47); check non-empty > 1KB
                    assertTrue("${link.name} segment too small (${segBytes.size})", segBytes.size > 1024)
                    if (link.name.startsWith("AnimePapa")) {
                        assertEquals("AnimePapa TS sync byte must be 0x47", 0x47, segBytes[0].toInt() and 0xFF)
                    }
                    println("  Verified proxy stream ${link.name}: segBytes=${segBytes.size}, firstByte=0x${"%02x".format(segBytes[0])}")
                }
            }

            // Verify every subtitle returns 200 and clean payload
            for (sub in subs) {
                val subText = httpGetText(sub.url, emptyMap())
                assertTrue("Subtitle ${sub.lang} too short", subText.length > 20)
                assertFalse("Subtitle ${sub.lang} leaked kaa.lt watermark", subText.contains("kaa.lt", ignoreCase = true))
            }
        }
    }

    private fun httpGetText(url: String, headers: Map<String, String>): String =
        httpGetBytes(url, headers).toString(Charsets.UTF_8)

    private fun httpGetBytes(url: String, headers: Map<String, String>): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = conn.responseCode
            assertTrue("HTTP $code for $url", code in 200..299)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
