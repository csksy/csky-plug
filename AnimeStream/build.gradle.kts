version = 1

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    compileOnly("org.chromium.net:cronet-api:119.6045.31")
}

cloudstream {
    description = "AnimeStream - anime series and movies with sub and dub audio"
    authors = listOf("KSHITIJ8473")
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie")
    language = "en"
    iconUrl = "https://anime.uniquestream.net/favicon.ico"
}
