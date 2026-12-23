version = 2

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}

// cloudstream3 is provided by the CloudStream gradle plugin and is not
// resolvable from Maven for the unit-test classpath. The parse tests do not
// depend on it, so keep it out of the test configurations.
configurations.configureEach {
    if (name.startsWith("test")) {
        exclude(mapOf("group" to "com.lagradost", "module" to "cloudstream3"))
    }
}

cloudstream {
    description = "Cno - Movies and TV shows with HLS streams, subtitles and downloads"
    authors = listOf("KSHITIJ8473")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime", "AnimeMovie")
    language = "en"
    iconUrl = "https://cno.to/favicon.svg"
}
