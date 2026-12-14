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
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class YabanciDiziNews : MainAPI() {
    override var mainUrl              = "https://yabancidizi.news"
    override var name                 = "YabanciDizi"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override val supportedTypes       = setOf(TvType.TvSeries, TvType.Movie)

    private val mapper by lazy { jacksonObjectMapper() }

    private val baseHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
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

    private val externalHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
    )

    private fun newUdys(): String = System.currentTimeMillis().toString()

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
            val response = app.get(
                url = url,
                headers = headers,
                cookies = mapOf("udys" to newUdys()),
                referer = "$mainUrl/",
            )
            val items = response.document.parseCards()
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
        if (title.isEmpty()) return null

        val img = selectFirst("img")
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: img?.attr("data-lazy")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        )

        val year = selectFirst(".mofy-movpoint p")?.text()?.trim()?.toIntOrNull()
            ?: Regex("""\b(19|20)\d{2}\b""").find(text())?.value?.toIntOrNull()
        val rating = selectFirst(".mofy-movpoint span")?.text()?.trim()?.toFloatOrNull()

        return if (type == TvType.Movie) {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year      = year
                this.score     = rating?.let { Score.from10(it) }
            }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year      = year
                this.score     = rating?.let { Score.from10(it) }
            }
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
                cookies = mapOf("udys" to newUdys()),
                referer = "$mainUrl/",
            )
            val root = mapper.readTree(response.text)
            val results = root.path("data").path("result")
            if (!results.isArray) return emptyList()

            val seen = mutableSetOf<String>()
            results.mapNotNull { node ->
                val type = node.path("s_type").asText()
                val link = node.path("s_link").asText(null)?.trim()?.ifBlank { null } ?: return@mapNotNull null
                val title = node.path("s_name").asText(null)?.trim()?.ifBlank { null } ?: return@mapNotNull null
                val isMovie = type == "1"
                val itemUrl = "$mainUrl/" + (if (isMovie) "film/" else "dizi/") + link
                if (!seen.add(itemUrl)) return@mapNotNull null

                val image = node.path("s_image").asText(null)?.trim()?.ifBlank { null }
                val poster = image?.let {
                    fixUrlNull(if (isMovie) "/uploads/series/$it" else "/uploads/series/cover/$it")
                }
                val year = node.path("s_year").asText(null)?.trim()?.toIntOrNull()

                if (isMovie) {
                    newMovieSearchResponse(title, itemUrl, TvType.Movie) {
                        this.posterUrl = poster
                        this.year      = year
                    }
                } else {
                    newTvSeriesSearchResponse(title, itemUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year      = year
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "search hatası: ${e.message}")
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        return try {
            var fixedUrl = fixUrl(url)
            if (fixedUrl.contains("/sezon-")) fixedUrl = fixedUrl.substringBefore("/sezon-")

            val response = app.get(
                url = fixedUrl,
                headers = baseHeaders,
                cookies = mapOf("udys" to newUdys()),
                referer = "$mainUrl/",
            )
            val doc = response.document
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

    private fun jsonImage(node: JsonNode?): String? {
        if (node == null || node.isMissingNode || node.isNull) return null
        if (node.isTextual) return node.asText(null)?.ifBlank { null }
        if (node.isArray) return node.firstOrNull()?.let { jsonImage(it) }
        return node.path("url").asText(null)?.ifBlank { null }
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
        val actors = mutableListOf<Actor>()
        node?.path("actor")?.let { arr ->
            if (arr.isArray) {
                arr.forEach { a ->
                    a.path("name").asText(null)?.ifBlank { null }?.let { actors.add(Actor(it)) }
                }
            } else if (arr.isObject) {
                arr.path("name").asText(null)?.ifBlank { null }?.let { actors.add(Actor(it)) }
            }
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

    private suspend fun parseMovie(doc: Document, url: String, ld: JsonNode?): LoadResponse? {
        val title = ld?.path("name")?.asText(null)?.ifBlank { null }
            ?: doc.selectFirst("h1")?.text()?.trim()?.replace(Regex("""\s+[İi]zle.*$"""), "")?.ifBlank { null }
            ?: return null

        val poster = fixUrlNull(jsonImage(ld?.path("image")) ?: doc.selectFirst("meta[property=og:image]")?.attr("content"))
        val plot = ld?.path("description")?.asText(null)?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
        val year = parseYearFromTable(doc)
            ?: ld?.path("datePublished")?.asText(null)?.take(4)?.toIntOrNull()
        val score = ld?.path("aggregateRating")?.path("ratingValue")?.asDouble(0.0)?.takeIf { it > 0.0 }
        val duration = parseDurationMinutes(
            ld?.path("trailer")?.path("timeRequired")?.asText(null)
                ?: ld?.path("timeRequired")?.asText(null)
        )
        val tags = readTags(doc, "/film/tur/", ld)
        val actors = readActors(ld)
        val trailer = ld?.path("trailer")?.path("embedUrl")?.asText(null)?.ifBlank { null }

        val recommendations = doc.select("li.mofy-moviesli, div.poster")
            .mapNotNull { it.toSearchResult()?.takeIf { r -> r.url != url } }
            .distinctBy { it.url }
            .take(20)

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl       = poster
            this.plot            = plot
            this.year            = year
            this.score           = score?.let { Score.from10(it) }
            this.duration        = duration
            this.tags            = tags
            this.recommendations = recommendations
            addActors(actors)
            addTrailer(trailer)
        }
    }

    private suspend fun parseSeries(doc: Document, url: String, ld: JsonNode?): LoadResponse? {
        val title = ld?.path("name")?.asText(null)?.ifBlank { null }
            ?: doc.selectFirst("h1")?.text()?.trim()?.replace(Regex("""\s*\(\d{4}\)\s*$"""), "")?.ifBlank { null }
            ?: return null

        val poster = fixUrlNull(jsonImage(ld?.path("image")) ?: doc.selectFirst("meta[property=og:image]")?.attr("content"))
        val plot = ld?.path("description")?.asText(null)?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
        val year = doc.selectFirst("h1")?.text()
            ?.let { Regex("""\((\d{4})\)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: parseYearFromTable(doc)
            ?: ld?.path("datePublished")?.asText(null)?.take(4)?.toIntOrNull()
        val score = ld?.path("aggregateRating")?.path("ratingValue")?.asDouble(0.0)?.takeIf { it > 0.0 }
        val tags = readTags(doc, "/dizi/tur/", ld)
        val actors = readActors(ld)
        val trailer = ld?.path("trailer")?.path("embedUrl")?.asText(null)?.ifBlank { null }

        val episodes = LinkedHashMap<String, Episode>()
        val seasons = ld?.path("containsSeason")
        if (seasons != null && seasons.isArray) {
            seasons.forEach { season ->
                val seasonNo = season.path("seasonNumber").asInt(0).takeIf { it > 0 } ?: 1
                val eps = season.path("episode")
                if (eps.isArray) {
                    eps.forEach { ep ->
                        val epUrl = ep.path("url").asText(null)?.trim()?.ifBlank { null }
                            ?.let { fixUrlNull(it) } ?: return@forEach
                        val epNo = ep.path("episodeNumber").asInt(0)
                        val epName = ep.path("name").asText(null)?.trim()?.ifBlank { null }
                        episodes[epUrl] = newEpisode(epUrl) {
                            this.season    = seasonNo
                            this.episode   = epNo
                            this.name      = epName
                            this.posterUrl = poster
                        }
                    }
                }
            }
        }

        if (episodes.isEmpty()) {
            val epRegex = Regex("""/sezon-(\d+)/bolum-(\d+)""")
            doc.select("a[href*='/sezon-'][href*='/bolum-']").forEach { a ->
                val href = fixUrlNull(a.attr("href")) ?: return@forEach
                val match = epRegex.find(href) ?: return@forEach
                val seasonNo = match.groupValues[1].toIntOrNull() ?: 1
                val epNo = match.groupValues[2].toIntOrNull() ?: 0
                episodes[href] = newEpisode(href) {
                    this.season    = seasonNo
                    this.episode   = epNo
                    this.posterUrl = poster
                }
            }
        }

        val sorted = episodes.values.sortedWith(
            compareBy({ it.season ?: 0 }, { it.episode ?: 0 })
        )

        val recommendations = doc.select("li.mofy-moviesli, div.poster")
            .mapNotNull { it.toSearchResult()?.takeIf { r -> r.url != url } }
            .distinctBy { it.url }
            .take(20)

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, sorted) {
            this.posterUrl       = poster
            this.plot            = plot
            this.year            = year
            this.score           = score?.let { Score.from10(it) }
            this.tags            = tags
            this.recommendations = recommendations
            addActors(actors)
            addTrailer(trailer)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = fixUrl(data)
        val initialCookies = mapOf("udys" to newUdys())

        return try {
            val pageResponse = app.get(
                url = pageUrl,
                headers = baseHeaders,
                cookies = initialCookies,
                referer = "$mainUrl/",
            )
            var cookies = pageResponse.cookies + initialCookies

            val doc = pageResponse.document
            val notLoaded = doc.selectFirst("#not-loaded[data-whatwehave]") ?: run {
                Log.e(TAG, "not-loaded bulunamadı: $pageUrl")
                return false
            }
            val eid = notLoaded.attr("data-whatwehave").trim()
            val vLang = notLoaded.attr("data-lang").trim().ifEmpty { "en" }
            if (eid.isEmpty()) return false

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
                return false
            }
            val apiIframe = json.path("api_iframe").asText(null)?.trim()?.ifBlank { null } ?: run {
                Log.e(TAG, "api_iframe yok: ${postResponse.text.take(200)}")
                return false
            }
            val playerUrl = fixUrl(apiIframe)

            var playerResponse = app.get(
                url = playerUrl,
                headers = baseHeaders,
                cookies = cookies,
                referer = pageUrl,
            )
            var playerHtml = playerResponse.text
            cookies = cookies + playerResponse.cookies

            var attempts = 0
            while (playerHtml.contains("Lütfen bekleyiniz", ignoreCase = true) && attempts < 3) {
                val waitToken = Regex("""[?&]t=(\d+)""").find(playerHtml)?.groupValues?.get(1) ?: break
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
            if (playerHtml.contains("Lütfen bekleyiniz", ignoreCase = true)) {
                Log.e(TAG, "oynatıcı bekleme sayfası geçilemedi")
                return false
            }

            val embedUrl = Jsoup.parse(playerHtml).selectFirst("iframe[src]")
                ?.attr("src")?.trim()?.ifBlank { null }?.let { fixUrl(it) } ?: run {
                Log.e(TAG, "oynatıcı iframe bulunamadı")
                return false
            }

            val embedResponse = app.get(
                url = embedUrl,
                headers = externalHeaders,
                referer = pageUrl,
            )
            val embedHtml = embedResponse.text
            val decrypted = decryptCryptoJs(embedHtml)
            val sourceHtml = decrypted ?: embedHtml
            val fileUrl = extractFileUrl(sourceHtml)
                ?: extractFileUrl(embedHtml)
                ?: run {
                    Log.e(TAG, "stream URL bulunamadı: $embedUrl")
                    return false
                }

            val referer = runCatching {
                val uri = java.net.URI(fileUrl)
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
            return true
        } catch (e: Exception) {
            Log.e(TAG, "loadLinks hatası: ${e.message}")
            false
        }
    }

    private fun extractFileUrl(html: String): String? {
        val patterns = listOf(
            Regex("""file\s*:\s*['"]([^'"]+)['"]"""),
            Regex("""["']file["']\s*:\s*["']([^"']+)["']"""),
            Regex("""(https?://[^\s"'<>]+\.m3u8[^\s"'<>]*)"""),
        )
        for (pattern in patterns) {
            pattern.find(html)?.groupValues?.get(1)?.trim()?.ifBlank { null }?.let { return it }
        }
        return null
    }

    private fun decryptCryptoJs(html: String): String? {
        val match = Regex("""CryptoJS\.AES\.decrypt\(\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*\)""")
            .find(html) ?: return null
        val cipherTextB64 = match.groupValues[1]
        val passphrase = match.groupValues[2]

        val raw = runCatching { Base64.decode(cipherTextB64, Base64.DEFAULT) }.getOrNull()
            ?: runCatching {
                Base64.decode(cipherTextB64.replace('-', '+').replace('_', '/'), Base64.DEFAULT)
            }.getOrNull()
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
    }
}
