package com.laddu100

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroTitle(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null
) {
    val display: String?
        get() = english?.takeIf { it.isNotBlank() }
            ?: romaji?.takeIf { it.isNotBlank() }
            ?: native?.takeIf { it.isNotBlank() }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroEpisodeCounts(
    val raw: Int? = null,
    val sub: Int? = null,
    val dub: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroExternalIds(
    val anilist: List<String>? = null,
    val mal: List<String>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroAnime(
    val id: String = "",
    val title: MiruroTitle? = null,
    val format: String? = null,
    val status: String? = null,
    val season_year: Int? = null,
    val average_score: Int? = null,
    val episode_counts: MiruroEpisodeCounts? = null,
    val episode_duration_minutes: Int? = null,
    val description: String? = null,
    val cover_url: String? = null,
    val banner_url: String? = null,
    val background_url: String? = null,
    val logo_url: String? = null,
    val external_ids: MiruroExternalIds? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroListPage(
    val data: List<MiruroAnime> = emptyList(),
    val next_cursor: String? = null,
    val has_more: Boolean = false
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroEpisode(
    val episode_number: Int? = null,
    val title: String? = null,
    val synopsis: String? = null,
    val thumbnail_url: String? = null,
    val aired_on: String? = null,
    val duration_seconds: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroEpisodesPage(
    val data: List<MiruroEpisode> = emptyList(),
    val next_cursor: String? = null,
    val has_more: Boolean = false
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroResolution(val width: Int? = null, val height: Int? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroStream(
    val url: String? = null,
    val format: String? = null,
    val quality: String? = null,
    val resolution: MiruroResolution? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroEmbed(val url: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroServer(
    val server: String? = null,
    val headers: Map<String, String>? = null,
    val streams: List<MiruroStream> = emptyList(),
    val embed: MiruroEmbed? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroSubtitle(
    val url: String? = null,
    val language: String? = null,
    val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroPlayProvider(
    val provider: String = "",
    val subtitles: List<MiruroSubtitle> = emptyList(),
    val servers: List<MiruroServer> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroTrack(
    val track: String = "",
    val providers: List<MiruroPlayProvider> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MiruroPlay(
    val episode_number: Int? = null,
    val tracks: List<MiruroTrack> = emptyList()
)
