package com.animesail

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder

class AnimeSail : MainAPI() {
    override var mainUrl = "https://anisail.com"
    override var name = "AnimeSail"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val genres = listOf(
        "Action", "Adult Cast", "Adventure", "Award Winning", "Comedy", "Demons", "Detective",
        "Drama", "Ecchi", "Fantasy", "Game", "Harem", "Historical", "Horror", "Isekai", "Kids",
        "Magic", "Martial Arts", "Mecha", "Military", "Music", "Mystery", "Mythology", "Parody",
        "Police", "Psychological", "Reincarnation", "School", "Sci-Fi", "Seinen", "Shoujo",
        "Shounen", "Slice of Life", "Space", "Sports", "Super Power", "Supernatural"
    )

    override val mainPage = mainPageOf(
        "" to "Episode Terbaru",
        "movie-terbaru" to "Movie Terbaru",
        "rilisan-donghua-terbaru" to "Donghua",
        *genres.map { "genres/${it.lowercase().replace(" ", "-")}" to it }.toTypedArray()
    )

    private suspend fun getDoc(url: String): Document {
        val res = app.get(url, cookies = mapOf("_as_ipin_ct" to "ID"), referer = "$mainUrl/")
        // Ikuti kalau situs pindah domain (khusus halaman situs utama)
        val uri = URI(res.url)
        if (uri.host?.contains("sail") == true) mainUrl = "${uri.scheme}://${uri.host}"
        return res.document
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.isEmpty()) mainUrl else "$mainUrl/${request.data}"
        val url = if (page <= 1) "$base/" else "$base/page/$page/"
        val items = getDoc(url).select("div.listupd article")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val a = selectFirst("a[href]") ?: return null
        val rawTitle = selectFirst(".tt h2")?.text() ?: a.attr("title")
        if (rawTitle.isBlank()) return null
        val title = rawTitle
            .replace("Subtitle Indonesia", "")
            .replace(Regex("""\s+Episode\s+\d+.*$"""), "")
            .trim()
        val episode = Regex("""Episode\s+(\d+)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        val info = selectFirst(".tt span")?.text().orEmpty()
        return newAnimeSearchResponse(title, fixUrl(a.attr("href")), getType(info)) {
            posterUrl = fixUrlNull(selectFirst("div.limit img")?.attr("src"))
            addSub(episode)
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val res = app.get(
            "$mainUrl/",
            params = mapOf("s" to query),
            cookies = mapOf("_as_ipin_ct" to "ID")
        )
        return res.document.select("div.listupd article").mapNotNull { it.toSearchResult() }
    }

    private fun getType(t: String): TvType = when {
        t.contains("Movie", true) -> TvType.AnimeMovie
        t.contains("OVA", true) || t.contains("Special", true) -> TvType.OVA
        else -> TvType.Anime
    }

    override suspend fun load(url: String): LoadResponse {
        var pageUrl = url
        var document = getDoc(url)

        // Kartu "Episode Terbaru" mengarah ke halaman episode: lompat ke halaman anime
        if (document.selectFirst("ul.daftar") == null) {
            document.selectFirst("a.breadcrumb-link[href*=/anime/]")?.attr("href")?.let {
                pageUrl = fixUrl(it)
                document = getDoc(pageUrl)
            }
        }

        fun info(label: String): Element? =
            document.select("div.serial-info table th")
                .firstOrNull { it.text().startsWith(label, true) }
                ?.nextElementSibling()

        val title = document.selectFirst("h1.entry-title")?.text()
            ?.replace("Subtitle Indonesia", "")?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan")
        val poster = fixUrlNull(document.selectFirst("div.serial-info > img")?.attr("src"))
        val type = getType(info("Tipe")?.text().orEmpty())
        val year = info("Dirilis")?.text()?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }
        val plot = document.selectFirst("div.serial-info")?.children()
            ?.takeWhile { it.tagName() != "h2" }
            ?.filter { it.tagName() == "p" }
            ?.joinToString("\n\n") { it.text() }
            ?.trim()

        val episodes = document.select("ul.daftar > li > a").map { a ->
            val label = a.text()
            newEpisode(fixUrl(a.attr("href"))) {
                name = label.replace("Subtitle Indonesia", "").trim()
                episode = Regex("""Episode\s+(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull()
            }
        }.reversed()

        val tracker = APIHolder.getTracker(listOf(title), TrackerType.getTypes(type), year, true)

        return newAnimeLoadResponse(title, pageUrl, type) {
            posterUrl = tracker?.image ?: poster
            backgroundPosterUrl = tracker?.cover
            this.year = year
            addEpisodes(DubStatus.Subbed, episodes)
            showStatus = if (info("Status")?.text()?.contains("Ongoing", true) == true)
                ShowStatus.Ongoing else ShowStatus.Completed
            this.plot = plot
            tags = info("Genre")?.select("a")?.map { it.text() }
            addMalId(tracker?.malId)
            addAniListId(tracker?.aniId?.toIntOrNull())
        }
    }

    // Semua server sudah ada di HTML: <option data-em="base64 dari <iframe>">
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val options = getDoc(data).select("select.mirror option[data-em]")
        if (options.isEmpty()) throw ErrorLoadingException("Daftar server tidak ditemukan")

        var found = false
        val send: (ExtractorLink) -> Unit = {
            found = true
            callback(it)
        }

        options.toList().amap { option ->
            try {
                val iframe = Jsoup.parse(base64Decode(option.attr("data-em")))
                    .selectFirst("iframe")?.attr("src") ?: return@amap
                val label = option.text().trim()
                val quality = Regex("""(\d{3,4})p""").find(label)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
                handleServer(fixUrl(iframe), label, quality, data, subtitleCallback, send)
            } catch (_: Exception) {
                // server ini gagal, lanjut ke yang lain
            }
        }
        return found
    }

    private fun query(url: String, key: String): String? =
        URI(url).rawQuery?.split("&")
            ?.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter("=")

    private suspend fun direct(
        link: String,
        label: String,
        quality: Int,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val type = if (link.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        callback(
            newExtractorLink(name, "$name $label", link, type) {
                this.referer = referer
                this.quality = quality
            }
        )
    }

    private suspend fun handleServer(
        url: String,
        label: String,
        quality: Int,
        episodeUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        when {
            // Tidak bisa diputar di luar browser (terenkripsi / pakai captcha)
            listOf("abyssplayer", "/player/mega/", "vikingfile", "buzzheavier")
                .any { url.contains(it) } -> return

            // pixeldrain & dropbox: link asli ada di parameter url=
            url.contains("/utils/player/popup/") -> {
                val target = URLDecoder.decode(query(url, "url") ?: return, "UTF-8")
                val id = target.substringBefore("?").trimEnd('/').substringAfterLast("/")
                when {
                    target.contains("pixeldrain.com/u/") ->
                        direct("https://pixeldrain.com/api/file/$id", label, quality, "", callback)
                    target.contains("pixeldrain.com/d/") ->
                        direct("https://pixeldrain.com/api/filesystem/$id", label, quality, "", callback)
                    target.contains("dropbox.com") ->
                        direct(target.replace("dl=0", "dl=1"), label, quality, "", callback)
                }
            }

            // framezilla: alamat embed asli ada di bsrc= (base64)
            url.contains("/framezilla/") -> {
                val bsrc = URLDecoder.decode(query(url, "bsrc") ?: return, "UTF-8")
                val target = base64Decode(bsrc)
                val fixed = if (target.startsWith("//")) "https:$target" else target
                if (fixed.contains("/player/mega/")) return
                loadExtractor(fixed, "$mainUrl/", subtitleCallback, callback)
            }

            url.contains("my3cloud.com") -> {
                if (!loadExtractor(url, "$mainUrl/", subtitleCallback, callback)) {
                    val id = url.substringAfterLast("/")
                    loadExtractor("https://dood.li/e/$id", "$mainUrl/", subtitleCallback, callback)
                }
            }

            // yourupload, mp4upload, mixdrop, lokal, kamado
            else -> if (!scrapeEmbed(url, label, quality, episodeUrl, callback)) {
                loadExtractor(url, "$mainUrl/", subtitleCallback, callback)
            }
        }
    }

    private suspend fun scrapeEmbed(
        url: String,
        label: String,
        quality: Int,
        episodeUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = app.get(url, referer = episodeUrl, cookies = mapOf("_as_ipin_ct" to "ID"))
        val html = res.text
        val script = if (html.contains("eval(function(p,a,c,k,e,d)")) {
            try { getAndUnpack(html) } catch (_: Exception) { html }
        } else html
        val text = "$html\n$script".replace("\\/", "/")

        val patterns = listOf(
            """wurl\s*=\s*"([^"]+)"""",
            """property=["']og:video["']\s+content=["']([^"']+)["']""",
            """<(?:video|source)[^>]*\ssrc=["']([^"']+)["']""",
            """(?:file|src)\s*:\s*["']([^"']+\.(?:mp4|m3u8)[^"']*)["']"""
        )
        val link = patterns.firstNotNullOfOrNull { Regex(it).find(text)?.groupValues?.get(1) }
            ?: return false

        val origin = URI(res.url).let { "${it.scheme}://${it.host}" }
        val full = when {
            link.startsWith("http") -> link
            link.startsWith("//") -> "https:$link"
            link.startsWith("/") -> "$origin$link"
            else -> return false
        }
        direct(full, label, quality, "$origin/", callback)
        return true
    }
}
