package com.cno

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CnoParseTest {

    private fun resource(name: String): String =
        requireNotNull(javaClass.getResource("/$name")) { "missing fixture $name" }
            .readText(Charsets.UTF_8)

    // CloudStream's AppUtils.parseJson wraps a Jackson mapper with the same
    // settings; mirror them here so model shapes are tested against bodies
    // recorded from the live site (cno.har, 2026-12-24).
    private val mapper = jacksonObjectMapper()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @Test
    fun `master playlist parses every variant with its height`() {
        val variants = CnoParse.parseMasterVariants(resource("sample_master.m3u8"))
        assertEquals(listOf(1600, 1080, 720, 480), variants.map { it.first })
        assertTrue(variants.all { it.second.startsWith("https://") })
        assertTrue(variants.all { it.second.contains("/index.m3u8") })
    }

    @Test
    fun `master playlist ignores media entries and relative uris`() {
        val body = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            relative/path.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=854x480
            https://cdn.example.com/480/index.m3u8
        """.trimIndent()
        assertEquals(listOf(480 to "https://cdn.example.com/480/index.m3u8"), CnoParse.parseMasterVariants(body))
    }

    @Test
    fun `quality buckets from height`() {
        assertEquals(2160, CnoParse.qualityBucketFromHeight(2160))
        assertEquals(2160, CnoParse.qualityBucketFromHeight(3840))
        assertEquals(1440, CnoParse.qualityBucketFromHeight(1600))
        assertEquals(1440, CnoParse.qualityBucketFromHeight(1920))
        assertEquals(1080, CnoParse.qualityBucketFromHeight(1080))
        assertEquals(720, CnoParse.qualityBucketFromHeight(720))
        assertEquals(480, CnoParse.qualityBucketFromHeight(500))
        assertEquals(360, CnoParse.qualityBucketFromHeight(360))
        assertEquals(0, CnoParse.qualityBucketFromHeight(240))
    }

    @Test
    fun `quality buckets from file names`() {
        assertEquals(2160, CnoParse.qualityBucketFromName("Movie.2026.2160p.WEB.mkv"))
        assertEquals(2160, CnoParse.qualityBucketFromName("Movie [4K] remux.mkv"))
        assertEquals(1440, CnoParse.qualityBucketFromName("Movie.1440p.mkv"))
        assertEquals(1080, CnoParse.qualityBucketFromName("Movie [bluray 1080p].mkv"))
        assertEquals(0, CnoParse.qualityBucketFromName("Movie.mkv"))
    }

    @Test
    fun `payload parts strip a prepended site url`() {
        assertEquals(listOf("cno", "movie", "969681"), CnoParse.payloadParts("cno|movie|969681"))
        assertEquals(
            listOf("cno", "tv", "254630", "1", "1"),
            CnoParse.payloadParts("https://cno.to/cno|tv|254630|1|1")
        )
    }

    @Test
    fun `tmdb image urls`() {
        assertEquals("https://image.tmdb.org/t/p/w500/abc.jpg", CnoParse.tmdbImage("/abc.jpg"))
        assertEquals("https://image.tmdb.org/t/p/original/abc.jpg", CnoParse.tmdbImage("/abc.jpg", "original"))
        assertNull(CnoParse.tmdbImage(null))
        assertNull(CnoParse.tmdbImage(" "))
    }

    @Test
    fun `subtitle language tags`() {
        assertEquals("en", CnoParse.subtitleLangTag("en"))
        assertEquals("es-419", CnoParse.subtitleLangTag("es_419"))
        assertNull(CnoParse.subtitleLangTag("english"))
        assertNull(CnoParse.subtitleLangTag(null))
    }

    @Test
    fun `folder listing parses files and episode filter keeps only the episode`() {
        val html = resource("sample_folder.html")
        val files = CnoParse.parseFolderFiles(html, "https://a.111477.xyz/movies/X/")
        assertEquals(4, files.size)
        assertTrue(files[0].second.startsWith("https://a.111477.xyz/movies/"))
        assertTrue(files[0].first.contains("2160p"))

        val ep1 = CnoParse.filterEpisodeFiles(files, 1, 1)
        assertEquals(1, ep1.size)
        assertTrue(ep1[0].first.contains("S01E01"))

        // No file carries an S01E99 tag: season-pack fallback returns all.
        assertEquals(4, CnoParse.filterEpisodeFiles(files, 1, 99).size)
    }

    @Test
    fun `recorded movie detail maps onto the model`() {
        val detail: CnoDetail = mapper.readValue(resource("sample_movie.json"))
        assertEquals("movie", detail.type)
        assertEquals(969681, detail.id)
        assertEquals("Spider-Man: Brand New Day", detail.title)
        assertEquals(true, detail.playable)
        assertEquals("P3uI5sLosKU", detail.trailer?.key)
        assertEquals("YouTube", detail.trailer?.site)
        assertEquals("Tom Holland", detail.cast?.firstOrNull()?.name)
        assertEquals(8.4, detail.rating ?: -1.0, 0.001)
    }

    @Test
    fun `recorded tv detail maps onto the model`() {
        val detail: CnoDetail = mapper.readValue(resource("sample_tv.json"))
        assertEquals("tv", detail.type)
        assertEquals("Returning Series", detail.status)
        assertEquals(8, detail.episodeCount)
        val season = detail.seasonList?.firstOrNull()
        assertEquals(1, season?.number)
        assertEquals(8, season?.episodes)
        assertEquals(true, season?.playable)
    }

    @Test
    fun `recorded home maps shelves and hero`() {
        val home: CnoHome = mapper.readValue(resource("sample_home.json"))
        val ids = home.shelves.orEmpty().mapNotNull { it.id }
        assertTrue("top10-movies" in ids)
        assertTrue("classics" in ids)
        assertTrue((home.hero?.size ?: 0) > 0)
        val first = home.shelves?.firstOrNull { it.id == "top10-movies" }?.items?.firstOrNull()
        assertEquals("movie", first?.type)
        assertEquals(true, first?.playable)
    }

    @Test
    fun `recorded subs map onto the model`() {
        val subs: CnoSubsResp = mapper.readValue(resource("sample_subs.json"))
        val files = subs.files.orEmpty()
        assertTrue(files.isNotEmpty())
        assertTrue(files.all { !it.id.isNullOrBlank() && !it.lang.isNullOrBlank() })
    }

    @Test
    fun `gate script recorded in the HAR mints the HAR token under the stubs`() {
        val script = resource("sample_pass.js")
        val token = CnoGateEval.generateToken(script, "__psiih5abnrf", CNO_UA)
        assertEquals("tqm7wu.hqg18-tSdZJn.k6Y9bwWTVx4Pcze_", token)
        assertTrue(CnoGateEval.TOKEN_REGEX.matches(token ?: ""))
    }

    @Test
    fun `recorded movie sources mark server 21 as the only self hosted hls`() {
        val detail: CnoDetail = mapper.readValue(resource("sample_movie.json"))
        val sources = detail.sources.orEmpty()
        assertEquals(3, sources.size)
        val own = sources.filter { it.kind == "hls" && it.own == true }
        assertEquals(1, own.size)
        assertEquals(21, own[0].family)
        assertEquals("Server 21", own[0].label)
    }

    @Test
    fun `api url builders`() {
        assertEquals("https://cno.to/api/s/21/movie/969681?v=3", CnoApi.masterUrl("movie", 969681, null, null))
        assertEquals("https://cno.to/api/s/21/tv/254630/1/1?v=3", CnoApi.masterUrl("tv", 254630, 1, 1))
        assertEquals(
            "https://cno.to/api/subs/file/movie/969681/os-1.vtt",
            CnoApi.subtitleUrl("movie", 969681, null, null, "os-1")
        )
        assertEquals(
            "https://cno.to/api/subs/file/tv/254630/1/1/ad-2.vtt",
            CnoApi.subtitleUrl("tv", 254630, 1, 1, "ad-2")
        )
    }
}
