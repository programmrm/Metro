package com.programmer

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun JsonNode?.str(field: String): String? =
    this?.path(field)?.asText(null)?.trim()?.ifBlank { null }

private fun JsonNode?.intOf(field: String): Int? =
    this?.path(field)?.asText(null)?.trim()?.toIntOrNull()

class YabanciDiziNews : MainAPI() {
    override var mainUrl              = "https://yabancidizi.news"
    override var name                 = "YabanciDiziNews"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override val supportedTypes       = setOf(TvType.TvSeries, TvType.Movie)

    private val mapper by lazy { jacksonObjectMapper() }

    private val uaHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
    )

    private val baseHeaders = uaHeaders + mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
        "sec-ch-ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none",
        "Sec-Fetch-User" to "?1",
    )

    private val listHeaders = baseHeaders + mapOf(
        "Accept" to "text/html, */*; q=0.01",
        "X-Requested-With" to "XMLHttpRequest",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
    )

    private val ajaxHeaders = baseHeaders + mapOf(
        "Accept" to "application/json, text/javascript, */*; q=0.01",
        "X-Requested-With" to "XMLHttpRequest",
        "Origin" to mainUrl,
        "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
    )

    private fun udys() = mapOf("udys" to System.currentTimeMillis().toString())

    private suspend fun getDoc(
        url: String,
        headers: Map<String, String> = baseHeaders,
        reqCookies: Map<String, String> = udys(),
        referer: String = "$mainUrl/",
    ): Document = app.get(url = url, headers = headers, cookies = reqCookies, referer = referer).document

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Son Eklenenler",
        "$mainUrl/_get_movies_list/SAYFA" to "Filmler",
        "$mainUrl/_get_dizi_tur/aksiyon-izle-1/SAYFA" to "Aksiyon Dizileri",
        "$mainUrl/_get_dizi_tur/dram-izle/SAYFA" to "Dram Dizileri",
        "$mainUrl/_get_dizi_tur/komedi-izle/SAYFA" to "Komedi Dizileri",
        "$mainUrl/_get_dizi_tur/bilim-kurgu-izle-1/SAYFA" to "Bilim Kurgu Dizileri",
        "$mainUrl/_get_dizi_tur/korku-izle/SAYFA" to "Korku Dizileri",
        "$mainUrl/_get_film_tur/aksiyon-izle-1/SAYFA" to "Aksiyon Filmleri",
        "$mainUrl/_get_film_tur/komedi-izle/SAYFA" to "Komedi Filmleri",
        "$mainUrl/_get_film_tur/korku-izle/SAYFA" to "Korku Filmleri",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val name = request.name
        if (request.data == "$mainUrl/" && page > 1) {
            return newHomePageResponse(name, emptyList(), false)
        }

        val url = when {
            !request.data.endsWith("/SAYFA") -> request.data
            page <= 1 -> request.data.removeSuffix("/SAYFA")
            else -> request.data.removeSuffix("/SAYFA") + "/$page"
        }

        return try {
            val headers = if (request.data.startsWith("$mainUrl/_get_")) listHeaders else baseHeaders
            val items = getDoc(url, headers).parseCards()
            val hasNext = request.data != "$mainUrl/" && items.isNotEmpty()
            newHomePageResponse(name, items, hasNext)
        } catch (e: Exception) {
            Log.e(TAG, "getMainPage($name) hatası: ${e.message}")
            newHomePageResponse(name, emptyList(), false)
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        return (select("li.mofy-moviesli") + select("div.poster"))
            .distinct()
            .mapNotNull { it.toSearchResult() }
            .filter { seen.add(it.url) }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("a[href]") ?: return null
        val rawHref = link.attr("href").trim()
        if (rawHref.startsWith("dizi/tur/") || rawHref.startsWith("film/tur/")) return null
        if (!rawHref.startsWith("dizi/") && !rawHref.startsWith("film/")) return null

        val type = if (rawHref.startsWith("film/")) TvType.Movie else TvType.TvSeries
        val href = if (type == TvType.TvSeries && rawHref.contains("/sezon-")) {
            "dizi/" + rawHref.removePrefix("dizi/").substringBefore("/sezon-")
        } else {
            rawHref
        }
        val url = fixUrlNull(href) ?: return null

        val title = selectFirst("h2.truncate")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("a.block.truncate")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("h2")?.text()?.trim()?.ifBlank { null }
            ?: link.attr("title").trim().removeSuffix(" izle").trim().ifBlank { null }
            ?: link.text().trim().ifBlank { null }
            ?: return null

        val img = selectFirst("img")
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: img?.attr("data-lazy")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        )

        val year = selectFirst(".mofy-movpoint p")?.text()?.trim()?.toIntOrNull()
            ?: YEAR_RE.find(text())?.value?.toIntOrNull()
        val rating = selectFirst(".mofy-movpoint span")?.text()?.trim()?.toFloatOrNull()

        return buildSearchResponse(title, url, type, poster, year, rating)
    }

    private fun buildSearchResponse(
        title: String,
        url: String,
        type: TvType,
        poster: String? = null,
        year: Int? = null,
        score: Float? = null,
    ): SearchResponse = if (type == TvType.Movie) {
        newMovieSearchResponse(title, url, TvType.Movie) {
            this.posterUrl = poster
            this.year      = year
            this.score     = score?.let { Score.from10(it) }
        }
    } else {
        newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
            this.posterUrl = poster
            this.year      = year
            this.score     = score?.let { Score.from10(it) }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 3) return emptyList()

        return try {
            val url = "$mainUrl/search?qr=" + URLEncoder.encode(q, "UTF-8")
            val response = app.post(
                url = url,
                data = emptyMap(),
                headers = ajaxHeaders,
                cookies = udys(),
                referer = "$mainUrl/",
            )
            val results = mapper.readTree(response.text).path("data").path("result")
            if (!results.isArray) return emptyList()

            val seen = mutableSetOf<String>()
            results.mapNotNull { node ->
                val link = node.str("s_link") ?: return@mapNotNull null
                val title = node.str("s_name") ?: return@mapNotNull null
                val isMovie = node.str("s_type") == "1"
                val itemUrl = "$mainUrl/" + (if (isMovie) "film/" else "dizi/") + link
                if (!seen.add(itemUrl)) return@mapNotNull null

                val poster = node.str("s_image")?.let {
                    fixUrlNull(if (isMovie) "/uploads/series/$it" else "/uploads/series/cover/$it")
                }
                buildSearchResponse(
                    title, itemUrl,
                    if (isMovie) TvType.Movie else TvType.TvSeries,
                    poster, node.intOf("s_year"), null,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "search hatası: ${e.message}")
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val fixedUrl = fixUrl(url).let {
                if (it.contains("/sezon-")) it.substringBefore("/sezon-") else it
            }
            val doc = getDoc(fixedUrl)
            val movieLd = findJsonLd(doc, "Movie")
            if (movieLd != null || fixedUrl.contains("/film/")) {
                parseMovie(doc, fixedUrl, movieLd)
            } else {
                parseSeries(doc, fixedUrl, findJsonLd(doc, "TVSeries"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "load hatası: ${e.message}")
            null
        }
    }

    private fun findJsonLd(doc: Document, type: String): JsonNode? {
        for (script in doc.select("script[type=application/ld+json]")) {
            val node = runCatching { mapper.readTree(script.data()) }.getOrNull() ?: continue
            if (node.path("@type").asText() == type) return node
            val graph = node.path("@graph")
            if (graph.isArray) {
                for (child in graph) if (child.path("@type").asText() == type) return child
            }
        }
        return null
    }

    private fun imageOf(node: JsonNode?): String? {
        if (node == null || node.isMissingNode || node.isNull) return null
        if (node.isTextual) return node.asText(null)?.ifBlank { null }
        if (node.isArray) return node.firstOrNull()?.let { imageOf(it) }
        return node.path("url").asText(null)?.ifBlank { null }
    }

    private data class Meta(
        val title: String,
        val poster: String?,
        val plot: String?,
        val year: Int?,
        val score: Double?,
        val tags: List<String>,
        val actors: List<Actor>,
        val trailer: String?,
    )

    private fun parseMeta(doc: Document, ld: JsonNode?, turPath: String, h1Cleanup: Regex): Meta? {
        val title = ld.str("name")
            ?: doc.selectFirst("h1")?.text()?.trim()?.replace(h1Cleanup, "")?.ifBlank { null }
            ?: return null

        val poster = fixUrlNull(imageOf(ld?.path("image")) ?: doc.selectFirst("meta[property=og:image]")?.attr("content"))
        val plot = ld.str("description")
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
        val year = doc.selectFirst("h1")?.text()
            ?.let { H1_YEAR_RE.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: parseYearFromTable(doc)
            ?: ld.str("datePublished")?.take(4)?.toIntOrNull()
        val score = ld?.path("aggregateRating")?.path("ratingValue")?.asDouble(0.0)?.takeIf { it > 0.0 }

        return Meta(
            title = title,
            poster = poster,
            plot = plot,
            year = year,
            score = score,
            tags = readTags(doc, turPath, ld),
            actors = readActors(ld),
            trailer = ld?.path("trailer").str("embedUrl"),
        )
    }

    private fun parseYearFromTable(doc: Document): Int? {
        val label = doc.select("div, td").firstOrNull { it.ownText().trim() == "Yapım Yılı" } ?: return null
        return label.nextElementSibling()?.text()?.trim()?.toIntOrNull()
            ?: label.parent()?.selectFirst("div.truncate, .truncate")?.text()?.trim()?.toIntOrNull()
    }

    private fun parseDurationMinutes(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val h = Regex("""(\d+)H""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val m = Regex("""(\d+)M""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = h * 60 + m
        return total.takeIf { it > 0 }
    }

    private fun readActors(node: JsonNode?): List<Actor> {
        val arr = node?.path("actor") ?: return emptyList()
        val actors = mutableListOf<Actor>()
        when {
            arr.isArray -> arr.forEach { it.str("name")?.let { name -> actors.add(Actor(name)) } }
            arr.isObject -> arr.str("name")?.let { actors.add(Actor(it)) }
        }
        return actors
    }

    private fun readTags(doc: Document, pathPart: String, ld: JsonNode?): List<String> {
        val tags = mutableListOf<String>()
        ld?.path("genre")?.let { g ->
            if (g.isArray) {
                g.forEach { it.asText(null)?.trim()?.ifBlank { null }?.let(tags::add) }
            } else {
                g.asText(null)?.trim()?.ifBlank { null }?.let(tags::add)
            }
        }
        doc.select("a[href*='$pathPart']").forEach { tags.add(it.text().trim()) }
        return tags.filter { it.isNotBlank() }.distinct().take(12)
    }

    private fun buildRecommendations(doc: Document, url: String): List<SearchResponse> =
        doc.select("li.mofy-moviesli, div.poster")
            .mapNotNull { it.toSearchResult()?.takeIf { r -> r.url != url } }
            .distinctBy { it.url }
            .take(20)

    private suspend fun parseMovie(doc: Document, url: String, ld: JsonNode?): LoadResponse? {
        val meta = parseMeta(doc, ld, "/film/tur/", TITLE_IZLE_RE) ?: return null
        val duration = parseDurationMinutes(
            ld?.path("trailer").str("timeRequired") ?: ld.str("timeRequired")
        )

        return newMovieLoadResponse(meta.title, url, TvType.Movie, url) {
            this.posterUrl       = meta.poster
            this.plot            = meta.plot
            this.year            = meta.year
            this.score           = meta.score?.let { Score.from10(it) }
            this.duration        = duration
            this.tags            = meta.tags
            this.recommendations = buildRecommendations(doc, url)
            addActors(meta.actors)
            addTrailer(meta.trailer)
        }
    }

    private suspend fun parseSeries(doc: Document, url: String, ld: JsonNode?): LoadResponse? {
        val meta = parseMeta(doc, ld, "/dizi/tur/", TITLE_YEAR_RE) ?: return null
        val episodes = parseEpisodes(doc, ld, meta.poster)

        return newTvSeriesLoadResponse(meta.title, url, TvType.TvSeries, episodes) {
            this.posterUrl       = meta.poster
            this.plot            = meta.plot
            this.year            = meta.year
            this.score           = meta.score?.let { Score.from10(it) }
            this.tags            = meta.tags
            this.recommendations = buildRecommendations(doc, url)
            addActors(meta.actors)
            addTrailer(meta.trailer)
        }
    }

    private fun parseEpisodes(doc: Document, ld: JsonNode?, poster: String?): List<Episode> {
        val episodes = linkedMapOf<String, Episode>()

        val seasons = ld?.path("containsSeason")
        if (seasons != null && seasons.isArray) {
            seasons.forEach { season ->
                val seasonNo = season.path("seasonNumber").asInt(0).takeIf { it > 0 } ?: 1
                val eps = season.path("episode")
                if (eps.isArray) {
                    eps.forEach { ep ->
                        val epUrl = ep.str("url")?.let { fixUrlNull(it) } ?: return@forEach
                        episodes[epUrl] = newEpisode(epUrl) {
                            this.season    = seasonNo
                            this.episode   = ep.path("episodeNumber").asInt(0)
                            this.name      = ep.str("name")
                            this.posterUrl = poster
                        }
                    }
                }
            }
        }

        if (episodes.isEmpty()) {
            doc.select("a[href*='/sezon-'][href*='/bolum-']").forEach { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@forEach
                val match = EP_RE.find(href) ?: return@forEach
                episodes[href] = newEpisode(href) {
                    this.season    = match.groupValues[1].toIntOrNull() ?: 1
                    this.episode   = match.groupValues[2].toIntOrNull() ?: 0
                    this.posterUrl = poster
                }
            }
        }

        return episodes.values.sortedWith(
            compareBy({ it.season ?: 0 }, { it.episode ?: 0 })
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = fixUrl(data)

        return try {
            val embedUrl = resolvePlayerUrl(pageUrl) ?: return false
            val fileUrl = resolveStreamUrl(pageUrl, embedUrl) ?: run {
                Log.e(TAG, "stream URL bulunamadı: $embedUrl")
                return false
            }

            val referer = runCatching {
                val uri = URI(fileUrl)
                "${uri.scheme}://${uri.host}/"
            }.getOrDefault("$mainUrl/")

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = fileUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = referer
                    this.quality = getQualityFromName("1080p")
                }
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "loadLinks hatası: ${e.message}")
            false
        }
    }

    private suspend fun resolvePlayerUrl(pageUrl: String): String? {
        val udysCookies = udys()
        val pageResponse = app.get(
            url = pageUrl,
            headers = baseHeaders,
            cookies = udysCookies,
            referer = "$mainUrl/",
        )
        var cookies = pageResponse.cookies + udysCookies

        val notLoaded = pageResponse.document.selectFirst("#not-loaded[data-whatwehave]") ?: run {
            Log.e(TAG, "not-loaded bulunamadı: $pageUrl")
            return null
        }
        val eid = notLoaded.attr("data-whatwehave").trim()
        val vLang = notLoaded.attr("data-lang").trim().ifEmpty { "en" }
        if (eid.isEmpty()) return null

        val postResponse = app.post(
            url = "$mainUrl/ajax/service",
            data = mapOf("e_id" to eid, "v_lang" to vLang, "type" to "get_whatwehave"),
            headers = ajaxHeaders,
            cookies = cookies,
            referer = pageUrl,
        )
        cookies = cookies + postResponse.cookies

        val json = runCatching { mapper.readTree(postResponse.text) }.getOrNull() ?: run {
            Log.e(TAG, "ajax/service JSON hatası: ${postResponse.text.take(200)}")
            return null
        }
        val playerUrl = json.str("api_iframe")?.let { fixUrl(it) } ?: run {
            Log.e(TAG, "api_iframe yok: ${postResponse.text.take(200)}")
            return null
        }

        var playerResponse = app.get(
            url = playerUrl,
            headers = baseHeaders,
            cookies = cookies,
            referer = pageUrl,
        )
        var playerHtml = playerResponse.text
        cookies = cookies + playerResponse.cookies

        var attempts = 0
        while (playerHtml.contains(WAIT_TEXT, ignoreCase = true) && attempts < 3) {
            val waitToken = WAIT_TOKEN_RE.find(playerHtml)?.groupValues?.get(1) ?: break
            val retryUrl = if (playerUrl.contains("?")) "$playerUrl&t=$waitToken" else "$playerUrl?t=$waitToken"
            playerResponse = app.get(
                url = retryUrl,
                headers = baseHeaders,
                cookies = cookies,
                referer = pageUrl,
            )
            playerHtml = playerResponse.text
            cookies = cookies + playerResponse.cookies
            attempts++
        }
        if (playerHtml.contains(WAIT_TEXT, ignoreCase = true)) {
            Log.e(TAG, "oynatıcı bekleme sayfası geçilemedi")
            return null
        }

        return Jsoup.parse(playerHtml).selectFirst("iframe[src]")
            ?.attr("src")?.trim()?.ifBlank { null }?.let { fixUrl(it) } ?: run {
            Log.e(TAG, "oynatıcı iframe bulunamadı")
            null
        }
    }

    private suspend fun resolveStreamUrl(pageUrl: String, embedUrl: String): String? {
        val embedHtml = app.get(url = embedUrl, headers = uaHeaders, referer = pageUrl).text
        return extractFileUrl(decryptCryptoJs(embedHtml) ?: embedHtml)
    }

    private fun extractFileUrl(html: String): String? =
        FILE_RE.find(html)?.groupValues?.get(1)?.trim()?.ifBlank { null }

    private fun decryptCryptoJs(html: String): String? {
        val match = CRYPTO_RE.find(html) ?: return null
        val cipherTextB64 = match.groupValues[1]
        val passphrase = match.groupValues[2]

        val raw = runCatching { Base64.decode(cipherTextB64, Base64.DEFAULT) }.getOrNull()
            ?: return null

        if (raw.size < 16) return null
        if (String(raw, 0, 8, Charsets.US_ASCII) != "Salted__") return null

        val salt = raw.copyOfRange(8, 16)
        val cipherText = raw.copyOfRange(16, raw.size)
        val keyIv = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt, 48)
        val key = keyIv.copyOfRange(0, 32)
        val iv = keyIv.copyOfRange(32, 48)

        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "AES decrypt hatası: ${e.message}")
            null
        }
    }

    private fun evpBytesToKey(password: ByteArray, salt: ByteArray, length: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var prev = ByteArray(0)
        val md = MessageDigest.getInstance("MD5")
        while (out.size() < length) {
            md.reset()
            md.update(prev)
            md.update(password)
            md.update(salt)
            prev = md.digest()
            out.write(prev)
        }
        return out.toByteArray().copyOf(length)
    }

    companion object {
        private const val TAG = "YDN"
        private const val WAIT_TEXT = "Lütfen bekleyiniz"
        private val WAIT_TOKEN_RE = Regex("""[?&]t=(\d+)""")
        private val EP_RE = Regex("""/sezon-(\d+)/bolum-(\d+)""")
        private val FILE_RE = Regex("""file\s*:\s*['"]([^'"]+)['"]""")
        private val CRYPTO_RE = Regex("""CryptoJS\.AES\.decrypt\(\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*\)""")
        private val YEAR_RE = Regex("""\b(19|20)\d{2}\b""")
        private val TITLE_IZLE_RE = Regex("""\s+[İi]zle.*$""")
        private val TITLE_YEAR_RE = Regex("""\s*\(\d{4}\)\s*$""")
        private val H1_YEAR_RE = Regex("""\((\d{4})\)""")
    }
}
