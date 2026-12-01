package com.laddu100.hinatatv

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls

@JsonIgnoreProperties(ignoreUnknown = true)
data class HinataSearchResponse(
    val results: List<HinataSearchItem> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HinataSearchItem(
    val id: Int = 0,
    val title: String = "",
    val romaji: String? = null,
    val cover: String? = null,
    val format: String? = null,
    val year: Int? = null,
    val episodes: Int? = null,
    val score: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HinataEpisodeMeta(
    val title: String? = null,
    val thumbnail: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HinataRelatedItem(
    val id: Int = 0,
    val title: String? = null,
    val cover: String? = null,
    val format: String? = null,
    val relation: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HinataWatchData(
    val id: Int = 0,
    val title: String = "",
    val romaji: String? = null,
    val cover: String? = null,
    val logo: String? = null,
    val banner: String? = null,
    val aired: Int? = null,
    val total: Int? = null,
    val format: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val status: String? = null,
    val score: Int? = null,
    val duration: Int? = null,
    val seasonYear: Int? = null,
    val episodeMetadata: Map<String, HinataEpisodeMeta> = emptyMap(),
    val related: List<HinataRelatedItem> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HinataAvailabilityResponse(
    val episodes: List<Int> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class EpisodeLinkData(
    val anilistId: Int,
    val ep: Int,
    val channel: String,
    val malId: Int? = null,
    val hasSub: Boolean = true,
    val hasDub: Boolean = false
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApSeriesResponse(
    val series: ApSeriesInfo? = null,
    val episodes: List<ApEpisodeInfo> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApSeriesInfo(
    @JsonProperty("mal_id") val malId: Int = 0,
    @JsonProperty("anilist_id") val anilistId: Int = 0,
    val title: String? = null,
    @JsonProperty("total_episodes") val totalEpisodes: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApEpisodeInfo(
    @JsonProperty("episode_num") val episodeNum: Int = 0,
    val status: String? = null,
    val title: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApSessionResponse(
    val token: String = "",
    val expiresAt: Long = 0
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApSubtitlesResponse(
    val tracks: List<ApSubtitleTrack> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ApSubtitleTrack(
    val url: String = "",
    val label: String? = null,
    val lang: String? = null,
    val type: String? = null,
    val default: Boolean = false
)

data class AeEmbedInfo(
    val slug: String = "",
    val anilistId: Int = 0,
    val malId: Int? = null,
    val subProviders: List<String> = emptyList(),
    val dubProviders: List<String> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AeSourcesResponse(
    @JsonSetter(nulls = Nulls.AS_EMPTY) val sources: List<AeSourceItem> = emptyList(),
    @JsonSetter(nulls = Nulls.AS_EMPTY) val tracks: List<AeTrackItem> = emptyList(),
    @JsonSetter(nulls = Nulls.AS_EMPTY) val headers: Map<String, String> = emptyMap()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AeSourceItem(
    val file: String? = null,
    val url: String? = null,
    val type: String? = null,
    val label: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AeTrackItem(
    val file: String? = null,
    val url: String? = null,
    val label: String? = null,
    val kind: String? = null,
    val default: Boolean = false
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnmxEpisodeResponse(
    val episode: AnmxEpisodeInfo? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnmxEpisodeInfo(
    val episodeId: Long = 0,
    val audioLayout: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnmxMediaResponse(
    val p: List<AnmxMediaEntry> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnmxMediaEntry(
    val source: List<AnmxSourceItem> = emptyList(),
    val tracks: List<AnmxTrackItem> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnmxSourceItem(
    val src: String? = null,
    val file: String? = null,
    val label: String? = null,
    val type: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AnmxTrackItem(
    val url: String? = null,
    @JsonProperty("vtt_url") val vttUrl: String? = null,
    val label: String? = null,
    val kind: String? = null,
    val default: Boolean = false
)

data class SubtitleCandidate(
    val label: String,
    val url: String,
    val headers: Map<String, String>,
    val isAss: Boolean,
    val isDefault: Boolean = false
)
