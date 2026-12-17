version = 2


dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}

// cloudstream3 is provided by the CloudStream gradle plugin and is not
// resolvable from Maven for the unit-test classpath. The codec tests do not
// depend on it, so keep it out of the test configurations.
configurations.configureEach {
    if (name.startsWith("test")) {
        exclude(mapOf("group" to "com.lagradost", "module" to "cloudstream3"))
    }
}

cloudstream {
    description = "BikiniFlix - Movies, TV Shows & Anime with multi-audio and subtitles"
    authors = listOf("KSHITIJ8473")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    language = "en"
    iconUrl = "https://bikiniflix.xyz/bikiniflix-mark.png"
}
