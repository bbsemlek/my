package com.anizium

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.util.*

class AniziumProvider : MainAPI() {
    override var mainUrl = "https://anizium.co"
    override var name = "Anizium"
    override val hasMainPage = true
    override var lang = "tr"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val apiHost = "https://anizium.co"
    private val tokenKey = "hlxjl1c2w281ax473rt1ofgrvhyjvi"

    private fun makeToken(): String {
        val tz = TimeZone.getTimeZone("GMT+3")
        val cal = Calendar.getInstance(tz)
        val days = arrayOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")
        val dayName = days[cal.get(Calendar.DAY_OF_WEEK) - 1]
        val key = "${tokenKey}_$dayName"

        val chars = "0123456789abcdefghijklmnopqrstuvwxyz"
        val rnd = (1..6).map { chars.random() }.joinToString("")
        val payload = rnd.mapIndexed { i, c -> "\"$i\":\"$c\"" }.joinToString(",", "{", "}")

        val sb = StringBuilder()
        for (i in payload.indices) {
            val xorVal = payload[i].code xor key[i % key.length].code
            sb.append(String.format("%02x", xorVal))
        }
        return sb.toString()
    }

    private fun getHeaders(): Map<String, String> {
        return mapOf(
            "Accept" to "application/json",
            "Cf-Control" to makeToken(),
            "User-Agent" to "Mozilla/5.0 AniziumCLI/1.0",
            "device" to "browser",
            "language" to "tr",
            "site" to "main"
        )
    }

    override val mainPage = mainPageOf(
        "$apiHost/page/top?platform=favorite&page=" to "Favori Animeler",
        "$apiHost/page/last-added-episodes?page=" to "Son Eklenen Bölümler"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val res = app.get("${request.data}$page", headers = getHeaders()).parsedSafe<PageResponse>()
        val items = res?.page?.data?.mapNotNull { it.toSearchResponse() } ?: emptyList()
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$apiHost/page/search?value=${java.net.URLEncoder.encode(query, "UTF-8")}&page=1"
        val res = app.get(url, headers = getHeaders()).parsedSafe<PageResponse>()
        return res?.page?.data?.mapNotNull { it.toSearchResponse() } ?: emptyList()
    }

    private fun AnimeItem.toSearchResponse(): SearchResponse? {
        val animeId = id ?: idLower ?: return null
        val title = name ?: return null
        return newAnimeSearchResponse(title, "$mainUrl/anime/$animeId", TvType.Anime) {
            this.posterUrl = poster ?: banner
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = Regex("/(?:anime|watch)/(\\d+)").find(url)?.groupValues?.get(1) ?: return null
        val res = app.get("$apiHost/anime/get?id=$id", headers = getHeaders()).parsedSafe<AnimeDetailResponse>()
        val data = res?.data ?: return null

        val episodes = mutableListOf<Episode>()
        data.seasons?.forEachIndexed { sIdx, season ->
            val sNum = season.number ?: (sIdx + 1)
            season.episodes?.forEachIndexed { eIdx, ep ->
                val eNum = ep.number ?: (eIdx + 1)
                episodes.add(
                    newEpisode("$mainUrl/watch/$id?season=$sNum&episode=$eNum") {
                        this.season = sNum
                        this.episode = eNum
                    }
                )
            }
        }

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode("$mainUrl/watch/$id?season=1&episode=1") {
                    this.season = 1
                    this.episode = 1
                }
            )
        }

        return newAnimeLoadResponse(data.name ?: "Anime", "$mainUrl/anime/$id", TvType.Anime) {
            this.posterUrl = data.poster ?: data.banner
            this.plot = data.overview ?: data.overviewShort
            this.year = data.releaseYear
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex("/watch/(\\d+)").find(data)?.groupValues?.get(1) ?: return false
        val season = Regex("season=(\\d+)").find(data)?.groupValues?.get(1) ?: "1"
        val episode = Regex("episode=(\\d+)").find(data)?.groupValues?.get(1) ?: "1"

        var foundAny = false
        var lastDebug = ""

        for (srv in listOf("1", "2", "")) {
            val apiUrl = "$apiHost/anime/source?id=$id&site=main&plan=&server=$srv&season=$season&episode=$episode"
            val rawResponse = app.get(apiUrl, headers = getHeaders())
            val text = rawResponse.text
            lastDebug = "HTTP ${rawResponse.code}: ${text.take(120)}"

            val res = rawResponse.parsedSafe<SourceResponse>() ?: continue

            res.subtitles?.forEach { sub ->
                if (!sub.link.isNullOrBlank()) {
                    val langLabel = if (sub.group == "tr") "Türkçe" else (sub.group ?: "Altyazı")
                    subtitleCallback.invoke(SubtitleFile(langLabel, sub.link))
                }
            }

            res.groups?.forEach { group ->
                group.items?.forEach { item ->
                    val streamUrl = item.link ?: return@forEach
                    val qText = item.quality?.toString()?.trim() ?: ""
                    val qualityLabel = if (qText.isNotEmpty()) "${qText.removeSuffix("p")}p" else "Video"
                    val title = if (!group.name.isNullOrBlank()) "${group.name} - $qualityLabel" else qualityLabel

                    foundAny = true
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = title,
                            url = streamUrl,
                            type = if (streamUrl.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = data
                            this.quality = getQualityFromName(qualityLabel)
                            this.headers = mapOf(
                                "Origin" to "https://anizium.co",
                                "User-Agent" to "Mozilla/5.0"
                            )
                        }
                    )
                }
            }
            if (foundAny) break
        }

        if (!foundAny) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "DEBUG: $lastDebug",
                    url = "https://example.com",
                    type = ExtractorLinkType.VIDEO
                )
            )
            return true
        }

        return true
    }

    data class PageResponse(@JsonProperty("page") val page: PageData?)
    data class PageData(@JsonProperty("data") val data: List<AnimeItem>?)
    data class AnimeItem(
        @JsonProperty("ID") val id: Int?,
        @JsonProperty("id") val idLower: Int?,
        @JsonProperty("name") val name: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("banner") val banner: String?
    )

    data class AnimeDetailResponse(@JsonProperty("data") val data: AnimeDetail?)
    data class AnimeDetail(
        @JsonProperty("name") val name: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("banner") val banner: String?,
        @JsonProperty("overview") val overview: String?,
        @JsonProperty("overview_short") val overviewShort: String?,
        @JsonProperty("release_year") val releaseYear: Int?,
        @JsonProperty("seasons") val seasons: List<SeasonItem>?
    )

    data class SeasonItem(
        @JsonProperty("number") val number: Int?,
        @JsonProperty("episodes") val episodes: List<EpisodeItem>?
    )

    data class EpisodeItem(@JsonProperty("number") val number: Int?)

    data class SourceResponse(
        @JsonProperty("groups") val groups: List<SourceGroup>?,
        @JsonProperty("subtitles") val subtitles: List<SubtitleItem>?
    )

    data class SourceGroup(
        @JsonProperty("name") val name: String?,
        @JsonProperty("items") val items: List<StreamItem>?
    )

    data class StreamItem(
        @JsonProperty("quality") val quality: Any?,
        @JsonProperty("link") val link: String?
    )

    data class SubtitleItem(
        @JsonProperty("group") val group: String?,
        @JsonProperty("link") val link: String?
    )
}
