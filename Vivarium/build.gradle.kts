version = 1

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
}

cloudstream {
    description = "vivarium.st - TMDB-fronted movie/TV/anime streaming. Providers show up as they come online (Hermes, Poseidon, Hemera, Kratos, Pallas, Tyche, Orion, Theia, Rhea, Hyperion, Vivarium, Febbox and friends). Multi-audio HLS masters with selectable subs; falls back to a WebView resolver when the edge is strict."
    authors = listOf("KSHITIJ8473", "csksy")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    language = "en"
    iconUrl = "https://vivarium.st/logo.png"
}
