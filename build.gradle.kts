plugins {
    kotlin("jvm") version "1.9.22"
    `cloudstream-plugin` version "1.0.0"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.jsoup:jsoup:1.17.2")
}

cloudstream {
    description = "Koto anime - Watch Anime Sub & Dub in HD"
    authors = listOf("KSHITIJ8473")
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie", "OVA")
    language = "en"
    iconUrl = "https://kototv.to/uploads/branding/favicon_1789506839.png"
}