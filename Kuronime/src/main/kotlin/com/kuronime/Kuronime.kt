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
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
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
        "$mainUrl/ongoing-anime" to "Ongoing",
        "$mainUrl/popular-anime" to "Popular Anime",
        "$mainUrl/movies" to "Movies",
        "$mainUrl/genres/action" to "Genre: Action",
        "$mainUrl/genres/comedy" to "Genre: Comedy",
        "$mainUrl/genres/drama" to "Genre: Drama",
        "$mainUrl/genres/fantasy" to "Genre: Fantasy",
        "$mainUrl/genres/romance" to "Genre: Romance",
        "$mainUrl/genres/school" to "Genre: School",
        "$mainUrl/genres/slice-of-life" to "Genre: Slice of Life",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // Situs memakai paging berbasis path: /genres/school, /genres/school/page/2, dst.
        val pageUrl = if (page <= 1) request.data else "${request.data}/page/$page"
        val req = app.get(pageUrl)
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
        // 1) Halaman episode: cookie sesi + atribut <html> (prefix cookie & namespace kunci)
        val page = app.get(data, referer = "$mainUrl/")
        val cookies = page.cookies.toMutableMap()
        val htmlTag = page.document.selectFirst("html")
        val cookiePrefix = htmlTag?.attr("data-cookie-prefix").orEmpty().ifBlank { "app" }
        val keyNs = htmlTag?.attr("data-key-namespace").orEmpty().ifBlank { "web-anime" }
        val xsrfName = "$cookiePrefix-xsrf"
        val slug = URI(data).path.trim('/')

        suspend fun xsrfToken(force: Boolean): String {
            if (force || cookies[xsrfName] == null) {
                val r = app.get(
                    "$mainUrl/api/v1/csrf-token",
                    headers = mapOf(
                        "Accept" to "application/json",
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    referer = data,
                    cookies = cookies
                )
                cookies.putAll(r.cookies)
            }
            val raw = cookies[xsrfName] ?: throw ErrorLoadingException("Token XSRF tidak ditemukan")
            return URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        }

        // POST ber-enkripsi: kirim public key ECDH sementara sebagai "k", dekripsi balasan {v,k,n,c}
        suspend fun sealedPost(url: String, extra: Map<String, String>, labels: List<String>): String {
            val keyPair = newKeyPair()
            val clientPub = rawPublicKey(keyPair.public as ECPublicKey)
            val body = extra + ("k" to b64u(clientPub))

            suspend fun send(forceToken: Boolean) = app.post(
                url,
                headers = mapOf(
                    "Accept" to "application/json",
                    "Origin" to mainUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                    "X-XSRF-TOKEN" to xsrfToken(forceToken)
                ),
                referer = data,
                cookies = cookies,
                json = body
            )

            var res = send(false)
            if (res.code == 419) res = send(true)
            if (res.code !in 200..299) {
                throw ErrorLoadingException("HTTP ${res.code}: ${res.text.take(120)}")
            }
            val env = tryParseJson<StreamEnvelope>(res.text)
            return if (env?.k != null && env.n != null && env.c != null) {
                decryptEnvelope(env, keyPair, clientPub, keyNs, labels)
                    ?: throw ErrorLoadingException("Dekripsi gagal (label tidak cocok)")
            } else res.text
        }

        // 2) Endpoint stream -> VIP Player + daftar mirror + endpoint LOKALAN
        val plain = sealedPost(
            "$mainUrl/api/v1/episodes/$slug/stream",
            emptyMap(),
            listOf("stream")
        )
        val payload = tryParseJson<StreamPayload>(plain)
        var found = false

        val vipUrl = payload?.url
        if (!vipUrl.isNullOrBlank()) {
            // Master playlist dikirim utuh supaya audio terpisah ikut terbaca
            callback(
                newExtractorLink(name, "$name VIP", vipUrl, ExtractorLinkType.M3U8) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf("Referer" to "$mainUrl/")
                }
            )
            found = true
        }

        // 3) Mirror (DoodStream, Mp4upload, Pixeldrain): 2 kualitas teratas yang tersedia per host
        for (m in payload?.mirrors.orEmpty()) {
            val host = m.host ?: continue
            if (host == "filelions") continue // di web aslinya pun tidak ngeload
            for (src in m.sources.orEmpty().take(2)) {
                val label = src.label ?: continue
                val display = "${m.name ?: host} $label"
                try {
                    val mp = sealedPost(
                        "$mainUrl/api/v1/episodes/$slug/mirror",
                        mapOf("kind" to "embed", "host" to host, "label" to label),
                        listOf("mirror")
                    )
                    val embedUrl = tryParseJson<MirrorPayload>(mp)?.url
                    val ok = if (!embedUrl.isNullOrBlank()) {
                        loadMirror(
                            embedUrl,
                            display,
                            label.filter { it.isDigit() }.toIntOrNull() ?: Qualities.Unknown.value,
                            subtitleCallback,
                            callback
                        )
                    } else {
                        emitUrls(mp, display, subtitleCallback, callback)
                    }
                    if (ok) found = true
                } catch (_: Exception) {
                    // server/kualitas ini gagal atau diproteksi captcha, lanjut
                }
            }
        }

        // 4) LOKALAN (blogger)
        val endpoint = payload?.blogger?.endpoint
        if (!endpoint.isNullOrBlank()) {
            try {
                val keyPair = newKeyPair()
                val clientPub = rawPublicKey(keyPair.public as ECPublicKey)
                val sep = if (endpoint.contains("?")) "&" else "?"
                val res = app.get("$endpoint${sep}k=${b64u(clientPub)}", referer = "$mainUrl/")
                val env = tryParseJson<StreamEnvelope>(res.text)
                val bp = if (env?.k != null && env.n != null && env.c != null) {
                    decryptEnvelope(
                        env, keyPair, clientPub, keyNs,
                        listOf("blogger")
                    )
                } else res.text
                if (bp != null) {
                    val lokalan = payload?.blogger?.label ?: "LOKALAN"
                    var okB = false
                    for (src in tryParseJson<BloggerPayload>(bp)?.sources.orEmpty()) {
                        val link = src.link ?: continue
                        val q = when (src.label?.uppercase()) {
                            "HD" -> 720
                            "SD" -> 360
                            else -> Qualities.Unknown.value
                        }
                        callback(
                            newExtractorLink(name, "$name $lokalan ${src.label.orEmpty()}".trim(), link, ExtractorLinkType.VIDEO) {
                                this.quality = q
                            }
                        )
                        okB = true
                    }
                    if (!okB && emitUrls(bp, lokalan, subtitleCallback, callback)) okB = true
                    if (okB) found = true
                }
            } catch (_: Exception) {
            }
        }

        if (!found) throw ErrorLoadingException("Tidak ada link video. Isi: ${plain.take(200)}")
        return true
    }

    // Embed mirror: coba extractor bawaan Cloudstream; kalau tidak menghasilkan link, coba fallback HLS
    private suspend fun loadMirror(
        url: String,
        label: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var count = 0
        try {
            loadExtractor(url, "$mainUrl/", subtitleCallback) { link ->
                count++
                callback(link)
            }
        } catch (_: Exception) {
        }
        if (count > 0) return true
        return try {
            fallbackEmbed(url, label, quality, callback)
        } catch (_: Exception) {
            false
        }
    }

    // Fallback untuk halaman embed yang tidak dikenali extractor bawaan:
    // - <video src="...mp4"> (Mp4upload versi baru)
    // - JS ter-pack berisi link m3u8 (gaya VidHide/FileLions)
    private suspend fun fallbackEmbed(
        url: String,
        label: String,
        quality: Int,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val origin = URI(url).let { "${it.scheme}://${it.host}" }
        val html = app.get(url, referer = "$mainUrl/").text
        val script = if (html.contains("eval(function(p,a,c,k,e,d)")) {
            try { getAndUnpack(html) } catch (_: Exception) { html }
        } else html
        val text = script.replace("\\/", "/")

        var ok = false

        // Video MP4 langsung
        val mp4s = LinkedHashSet<String>()
        Regex("""<video[^>]*\ssrc=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { mp4s.add(it.groupValues[1]) }
        Regex("""src\s*:\s*["'](https?://[^"']+\.mp4[^"']*)["']""")
            .findAll(text).forEach { mp4s.add(it.groupValues[1]) }
        for (link in mp4s) {
            if (!link.startsWith("http")) continue
            callback(
                newExtractorLink(name, "$name $label", link, ExtractorLinkType.VIDEO) {
                    this.referer = "$origin/"
                    this.quality = quality
                    this.headers = mapOf("Referer" to "$origin/")
                }
            )
            ok = true
        }

        // Playlist HLS
        val hls = LinkedHashSet<String>()
        Regex("""["']hls\d?["']\s*:\s*["']([^"']+)["']""").findAll(text).forEach { hls.add(it.groupValues[1]) }
        Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""").findAll(text).forEach { hls.add(it.groupValues[1]) }
        Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""").findAll(text).forEach { hls.add(it.value) }
        for (raw in hls) {
            val link = when {
                raw.startsWith("http") -> raw
                raw.startsWith("/") -> origin + raw
                else -> continue
            }
            callback(
                newExtractorLink(name, "$name $label", link, ExtractorLinkType.M3U8) {
                    this.referer = "$origin/"
                    this.quality = quality
                    this.headers = mapOf("Referer" to "$origin/")
                }
            )
            ok = true
        }
        return ok
    }

    // Ambil semua URL dari JSON hasil dekripsi lalu kirim ke player / extractor
    private suspend fun emitUrls(
        plain: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val clean = plain.replace("\\/", "/")
        val urls = Regex("""https?://[^\s"'\\]+""").findAll(clean).map { it.value }.distinct().toList()
        val blocked = Regex("""\.(jpg|jpeg|png|webp|gif|svg|css|js|ico|vtt|srt|ass|json)(\?|$)""", RegexOption.IGNORE_CASE)
        var ok = false
        for (u in urls) {
            when {
                u.contains(".m3u8", ignoreCase = true) -> {
                    callback(
                        newExtractorLink(name, "$name $label", u, ExtractorLinkType.M3U8) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                            this.headers = mapOf("Referer" to "$mainUrl/")
                        }
                    )
                    ok = true
                }
                Regex("""\.mp4(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(u) || u.contains("videoplayback", ignoreCase = true) -> {
                    callback(
                        newExtractorLink(name, "$name $label", u, ExtractorLinkType.VIDEO) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    ok = true
                }
                !blocked.containsMatchIn(u) && !u.startsWith(mainUrl) -> {
                    if (loadExtractor(u, "$mainUrl/", subtitleCallback, callback)) ok = true
                }
            }
        }
        return ok
    }

    // ---------- Crypto helper untuk endpoint stream (ECDH P-256 + HKDF + AES-GCM) ----------

    private fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    private fun b64u(bytes: ByteArray): String =
        android.util.Base64.encodeToString(
            bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )

    private fun b64uDecode(s: String): ByteArray =
        android.util.Base64.decode(
            s,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
        )

    private fun fixed32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        val trimmed = if (b.size > 32) b.copyOfRange(b.size - 32, b.size) else b
        return ByteArray(32 - trimmed.size) + trimmed
    }

    // Public key mentah 65 byte: 0x04 || X || Y
    private fun rawPublicKey(pub: ECPublicKey): ByteArray =
        byteArrayOf(4) + fixed32(pub.w.affineX) + fixed32(pub.w.affineY)

    private fun publicKeyFromRaw(raw: ByteArray): PublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "Format public key tidak valid" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
    }

    // HKDF-SHA256 (32 byte output = 1 blok)
    private fun hkdf32(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(byteArrayOf(1))
        return mac.doFinal()
    }

    // Label pada info/AAD dicoba beberapa kandidat; AES-GCM otomatis menolak kalau label salah.
    private fun decryptEnvelope(
        env: StreamEnvelope,
        keyPair: KeyPair,
        clientPub: ByteArray,
        keyNs: String,
        labels: List<String>
    ): String? {
        val serverPub = publicKeyFromRaw(b64uDecode(env.k!!))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(keyPair.private)
            doPhase(serverPub, true)
            generateSecret()
        }
        val iv = b64uDecode(env.n!!)
        val ct = b64uDecode(env.c!!)
        for (label in labels) {
            try {
                val key = hkdf32(secret, clientPub, "$keyNs-response-v1:$label".toByteArray())
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                cipher.updateAAD("v1:$label".toByteArray())
                return String(cipher.doFinal(ct), Charsets.UTF_8)
            } catch (_: Exception) {
                // label salah, coba berikutnya
            }
        }
        return null
    }

    data class MirrorPayload(
        @JsonProperty("url") val url: String? = null,
    )

    data class BloggerSource(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("link") val link: String? = null,
    )

    data class BloggerPayload(
        @JsonProperty("sources") val sources: List<BloggerSource>? = null,
    )

    data class StreamPayload(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("mirrors") val mirrors: List<MirrorInfo>? = null,
        @JsonProperty("blogger") val blogger: BloggerInfo? = null,
    )

    data class MirrorInfo(
        @JsonProperty("host") val host: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("sources") val sources: List<MirrorSource>? = null,
    )

    data class MirrorSource(
        @JsonProperty("label") val label: String? = null,
    )

    data class BloggerInfo(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("endpoint") val endpoint: String? = null,
    )

    data class StreamEnvelope(
        @JsonProperty("v") val v: Int? = null,
        @JsonProperty("k") val k: String? = null,
        @JsonProperty("n") val n: String? = null,
        @JsonProperty("c") val c: String? = null,
    )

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
