package com.kuronime

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.extractors.helper.AesHelper
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Element
import java.net.URI
import java.util.ArrayList

class Kuronime : MainAPI() {
    override var mainUrl = "https://kuronime.sbs"
    private var animekuUrl = "https://animeku.org"
    override var name = "Kuronime"
    override val hasQuickSearch = true
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    companion object {
        const val KEY = "3&!Z0M,VIZ;dZW=="
        fun getType(t: String): TvType {
            return if (t.contains("OVA", true) || t.contains("Special", true)) TvType.OVA
            else if (t.contains("Movie", true)) TvType.AnimeMovie
            else TvType.Anime
        }

        fun getStatus(t: String): ShowStatus {
            return when (t) {
                "Completed" -> ShowStatus.Completed
                "Ongoing" -> ShowStatus.Ongoing
                else -> ShowStatus.Completed
            }
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/ongoing-anime?page=" to "Ongoing",
        "$mainUrl/popular-anime?page=" to "Popular Anime",
        "$mainUrl/movies?page=" to "Movies",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val req = app.get(request.data + page)
        mainUrl = getBaseUrl(req.url)
        val document = req.document
        val home = document.select("article").mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, home)
    }

    private fun getProperAnimeLink(uri: String): String {
        return if (uri.contains("/anime/")) {
            uri
        } else {
            var title = uri.substringAfter("$mainUrl/")
            title = when {
                (title.contains("-episode")) && !(title.contains("-movie")) -> Regex("nonton-(.+)-episode").find(title)?.groupValues?.get(1).toString()
                (title.contains("-movie")) -> Regex("nonton-(.+)-movie").find(title)?.groupValues?.get(1).toString()
                else -> title
            }
            "$mainUrl/anime/$title"
        }
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val a = this.selectFirst("a[href*=/anime/]") ?: return null
        val href = fixUrl(a.attr("href"))
        val title = this.selectFirst("h3")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: a.attr("aria-label").trim().takeIf { it.isNotBlank() }
            ?: return null
        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))
        val epNum = this.selectFirst("span[title='Episode yang sudah rilis']")
            ?.text()?.replace(Regex("\\D"), "")?.trim()?.toIntOrNull()
        val tvType = getType(this.selectFirst("span[class*=bg-type-]")?.text() ?: "")
        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = posterUrl
            addSub(epNum)
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val req = app.get("$mainUrl/anime", params = mapOf("q" to query))
        mainUrl = getBaseUrl(req.url)
        return req.document.select("article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url).document

        // Situs baru: data halaman ada di JSON <script data-page="app">
        val json = document.selectFirst("script[data-page]")?.data()
            ?: throw ErrorLoadingException("Data halaman tidak ditemukan")
        val props = tryParseJson<KPage>(json)?.props
        val anime = props?.anime ?: throw ErrorLoadingException("Data anime kosong")

        val title = anime.title?.trim().takeUnless { it.isNullOrBlank() }
            ?: throw ErrorLoadingException("Judul tidak ditemukan")
        val type = getType(anime.type ?: "tv")
        val status = getStatus(anime.status ?: "")
        val tags = anime.genres.orEmpty().mapNotNull { it.label }

        val episodes = props.episodes.orEmpty().mapNotNull { ep ->
            val link = ep.href?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newEpisode(fixUrl(link)) {
                this.name = ep.title
                this.episode = ep.number
            }
        }

        val tracker = APIHolder.getTracker(listOf(title), TrackerType.getTypes(type), anime.year, true)

        return newAnimeLoadResponse(title, url, type) {
            engName = title
            posterUrl = tracker?.image ?: anime.poster
            backgroundPosterUrl = tracker?.cover ?: anime.banner
            this.year = anime.year
            addEpisodes(DubStatus.Subbed, episodes)
            showStatus = status
            plot = anime.description
            this.tags = tags
            addMalId(tracker?.malId)
            addAniListId(tracker?.aniId?.toIntOrNull())
        }
    }


    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document

        val scriptData = document.select("script")
            .firstOrNull { it.data().contains("xenHash") && it.data().contains("is_singular = true") }
            ?.data() ?: throw ErrorLoadingException("No script found")

        val id = Regex("""var\s+_0x\w+\s*=\s*"([A-Za-z0-9+/=]+)"""")
            .findAll(scriptData)
            .lastOrNull()
            ?.groupValues?.get(1)
            ?: throw ErrorLoadingException("No id found")

        val servers = app.post(
            "$animekuUrl/api/v9/sources",
            json = mapOf("id" to id),
            referer = "$mainUrl/",
            headers = mapOf(
                "Origin" to "https://player.animeku.org",
                "Referer" to "https://player.animeku.org/"
            )
        ).parsedSafe<Servers>()

        // Decrypt src — video utama M3U8 (HD)
        val src = servers?.src
        if (src != null) {
            val decrypt = AesHelper.cryptoAESHandler(
                base64Decode(src), KEY.toByteArray(), false, "AES/CBC/NoPadding"
            )
            val source = tryParseJson<Sources>(decrypt?.toJsonFormat())?.src?.replace("\\", "")
            if (source != null) {
                M3u8Helper.generateM3u8(
                    name, source, "https://player.animeku.org/",
                    headers = mapOf("Origin" to "https://player.animeku.org")
                ).forEach(callback)
            }
        }

        // Decrypt src_sd — M3U8 alternatif (480p SD)
        // Strukturnya sama kayak src: {"token":"...","src":"https://...m3u8"}
        val srcSd = servers?.src_sd
        if (srcSd != null) {
            val decrypt = AesHelper.cryptoAESHandler(
                base64Decode(srcSd), KEY.toByteArray(), false, "AES/CBC/NoPadding"
            )
            val source = tryParseJson<Sources>(decrypt?.toJsonFormat())?.src?.replace("\\", "")
            if (source != null) {
                M3u8Helper.generateM3u8(
                    name, source, "https://player.animeku.org/",
                    headers = mapOf("Origin" to "https://player.animeku.org")
                ).forEach(callback)
            }
        }

        // Decrypt mirror — embed server alternatif (doodstream, mp4upload, dll)
        // Strukturnya: {"embed":{"v360p":{"doodstream":"url","mp4upload":"url",...},...}}
        val mirror = servers?.mirror
        if (mirror != null) {
            val decrypt = AesHelper.cryptoAESHandler(
                base64Decode(mirror), KEY.toByteArray(), false, "AES/CBC/NoPadding"
            )
            val mirrors = tryParseJson<Mirrors>(decrypt?.toJsonFormat())
            if (mirrors != null) {
                for ((key, valueMap) in mirrors.embed) {
                    for ((_, value) in valueMap) {
                        if (value == null) continue // skip server yang null
                        loadFixedExtractor(
                            value,
                            key.removePrefix("v"),
                            "$mainUrl/",
                            subtitleCallback,
                            callback
                        )
                    }
                }
            }
        }

        return true
    }

    private fun String.toJsonFormat(): String {
        return if (this.startsWith("\"")) this.substringAfter("\"").substringBeforeLast("\"")
            .replace("\\\"", "\"") else this
    }

    private suspend fun loadFixedExtractor(
        url: String,
        quality: String? = null,
        referer: String? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = loadExtractor(url, referer, subtitleCallback, callback)

    private fun getBaseUrl(url: String): String {
        return URI(url).let { "${it.scheme}://${it.host}" }
    }

    // Model JSON halaman anime (situs baru)
    data class KPage(
        @JsonProperty("props") val props: KProps? = null,
    )

    data class KProps(
        @JsonProperty("anime") val anime: KAnime? = null,
        @JsonProperty("episodes") val episodes: List<KEpisode>? = null,
    )

    data class KAnime(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("genres") val genres: List<KGenre>? = null,
    )

    data class KGenre(
        @JsonProperty("label") val label: String? = null,
    )

    data class KEpisode(
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("href") val href: String? = null,
    )

    // Nilai Map nullable karena beberapa server bisa null di response
    data class Mirrors(
        @JsonProperty("embed") val embed: Map<String, Map<String, String?>> = emptyMap(),
    )

    data class Sources(
        @JsonProperty("src") var src: String? = null,
    )

    data class Servers(
        @JsonProperty("src") var src: String? = null,
        @JsonProperty("src_sd") var src_sd: String? = null,
        @JsonProperty("mirror") var mirror: String? = null,
    )

    data class All(
        @JsonProperty("post_image") var postImage: String? = null,
        @JsonProperty("post_image_html") var postImageHtml: String? = null,
        @JsonProperty("ID") var ID: Int? = null,
        @JsonProperty("post_title") var postTitle: String? = null,
        @JsonProperty("post_genres") var postGenres: String? = null,
        @JsonProperty("post_type") var postType: String? = null,
        @JsonProperty("post_latest") var postLatest: String? = null,
        @JsonProperty("post_sub") var postSub: String? = null,
        @JsonProperty("post_link") var postLink: String? = null
    )

    data class Anime(
        @JsonProperty("all") var all: ArrayList<All> = arrayListOf(),
    )

    data class Search(
        @JsonProperty("anime") var anime: ArrayList<Anime> = arrayListOf()
    )
}
