// ! Bu araç @programmer tarafından.

package com.programmer

import android.util.Log
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.nodes.Document
import java.net.URLEncoder

class DiziMom : MainAPI() {
    override var mainUrl              = "https://ddizimom.biz"
    override var name                 = "DiziMom"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override var supportedTypes       = setOf(TvType.TvSeries, TvType.Movie)

    override var sequentialMainPage = true
    override var sequentialMainPageDelay       = 150L
    override var sequentialMainPageScrollDelay = 150L

    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val interceptor      by lazy { CloudflareInterceptor(cloudflareKiller) }

    class CloudflareInterceptor(private val cloudflareKiller: CloudflareKiller) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val response = chain.proceed(chain.request())
            if (!isChallenge(response)) return response
            response.close()
            return cloudflareKiller.intercept(chain)
        }

        private fun isChallenge(response: Response): Boolean {
            val code = response.code
            if (code != 403 && code != 503) return false
            if (response.header("cf-mitigated").equals("challenge", ignoreCase = true)) return true
            if (response.header("Server").orEmpty().contains("cloudflare", ignoreCase = true)) return true

            val body = runCatching { response.peekBody(1024 * 1024).string() }.getOrDefault("")
            return body.contains("Just a moment", ignoreCase = true) ||
                body.contains("Attention Required", ignoreCase = true) ||
                body.contains("you have been blocked", ignoreCase = true)
        }
    }

    private val mapper by lazy {
        ObjectMapper().registerModule(KotlinModule.Builder().build()).apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
    }

    private val commonHeaders = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "$mainUrl/",
    )

    override val mainPage = mainPageOf(
        "$mainUrl/filmler"            to "Filmler",
        "$mainUrl/diziler"            to "Diziler",
        "$mainUrl/animes"             to "Animeler",
        "$mainUrl/yerli-turk-dizileri" to "Yerli Diziler",
        "$mainUrl/yerli-turk-filmleri" to "Yerli Filmler",
        "$mainUrl/trend"              to "Trend",
        "$mainUrl/imdb-top-250"       to "IMDb Top 250",
    )

    private suspend fun fetch(url: String): Document? = try {
        app.get(url, headers = commonHeaders, interceptor = interceptor).document
    } catch (e: Exception) {
        Log.e(TAG, "fetch error ($url): ${e.message}")
        null
    }

    private fun absUrl(href: String?): String? {
        val value = href?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> mainUrl + value
            else -> "$mainUrl/$value"
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val name = request.name
        return try {
            val url = if (page > 1) {
                val sep = if (request.data.contains("?")) "&" else "?"
                "${request.data}${sep}page=$page"
            } else request.data

            val doc = fetch(url) ?: return newHomePageResponse(name, emptyList(), false)
            val items = parseCards(doc)
            val hasNext = doc.selectFirst("a[rel=next]") != null
            Log.d(TAG, "$name (sayfa $page): ${items.size} öğe, hasNext=$hasNext")
            newHomePageResponse(name, items, hasNext)
        } catch (e: Exception) {
            Log.e(TAG, "getMainPage error: ${e.message}")
            newHomePageResponse(name, emptyList(), false)
        }
    }

    private fun typeForPath(href: String): TvType? = when {
        href.contains("/film/")  -> TvType.Movie
        href.contains("/dizi/")  -> TvType.TvSeries
        href.contains("/anime/") -> TvType.TvSeries
        else -> null
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = mutableSetOf<String>()
        val items = mutableListOf<SearchResponse>()

        for (card in doc.select("a[href]")) {
            val full = absUrl(card.attr("href")) ?: continue
            val type = typeForPath(full) ?: continue
            // Bölüm kartları dizi kartı değil; listelerde atlanır.
            if (full.contains("/sezon-") || full.contains("/bolum-")) continue
            if (full.contains("/izle")) continue

            val titleEl = card.selectFirst("h3") ?: card.selectFirst("h2") ?: continue
            val title = titleEl.text().trim()
            if (title.isEmpty()) continue
            if (!seen.add(full)) continue

            val poster = absUrl(card.selectFirst("img")?.attr("src"))
            val year = YEAR_REGEX.find(card.text())?.value?.toIntOrNull()
            val ratingSource = card.selectFirst(".badge-rating")?.text()
                ?: card.selectFirst("[aria-label*=puan]")?.attr("aria-label")
            val rating = ratingSource?.let {
                RATING_REGEX.find(it)?.groupValues?.getOrNull(1)?.toFloatOrNull()
            }

            items.add(
                if (type == TvType.Movie) {
                    newMovieSearchResponse(title, full, TvType.Movie) {
                        this.posterUrl = poster
                        this.year = year
                        this.score = rating?.let { Score.from10(it) }
                    }
                } else {
                    newTvSeriesSearchResponse(title, full, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year = year
                        this.score = rating?.let { Score.from10(it) }
                    }
                }
            )
        }
        return items
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val url = "$mainUrl/ara?q=" + URLEncoder.encode(query.trim(), "UTF-8")
            val doc = fetch(url) ?: return emptyList()
            parseCards(doc)
        } catch (e: Exception) {
            Log.e(TAG, "search error: ${e.message}")
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = fetch(url) ?: return null
            if (url.contains("/film/")) parseMovie(doc, url) else parseSeries(doc, url)
        } catch (e: Exception) {
            Log.e(TAG, "load error: ${e.message}")
            null
        }
    }

    private fun findJsonLd(doc: Document, type: String): JsonNode? {
        for (script in doc.select("script[type=\"application/ld+json\"]")) {
            val node = runCatching { mapper.readTree(script.data()) }.getOrNull() ?: continue
            if (node.path("@type").asText() == type) return node
            val graph = node.path("@graph")
            if (graph.isArray) {
                for (child in graph) if (child.path("@type").asText() == type) return child
            }
        }
        return null
    }

    private fun domTitle(doc: Document): String? =
        doc.selectFirst("h1")?.text()?.trim()?.ifEmpty { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifEmpty { null }

    private suspend fun parseMovie(doc: Document, url: String): LoadResponse? {
        val ld = findJsonLd(doc, "Movie")
        val title = domTitle(doc) ?: ld?.path("name")?.asText(null)?.ifBlank { null } ?: return null
        val poster = absUrl(ld?.path("image")?.asText(null)
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content"))
        val plot = ld?.path("description")?.asText(null)?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifEmpty { null }
        val year = ld?.path("datePublished")?.asText(null)?.take(4)?.toIntOrNull()
        val score = ld?.path("aggregateRating")?.path("ratingValue")?.asDouble(0.0)?.takeIf { it > 0.0 }
        val tags = ld?.path("genre")?.let { genres ->
            if (genres.isArray) genres.mapNotNull { it.asText(null)?.trim()?.ifEmpty { null } } else emptyList()
        } ?: emptyList()

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = score?.let { Score.from10(it) }
            this.tags = tags
        }
    }

    private suspend fun parseSeries(doc: Document, url: String): LoadResponse? {
        val ld = findJsonLd(doc, "TVSeries")
        val title = domTitle(doc) ?: ld?.path("name")?.asText(null)?.ifBlank { null } ?: return null
        val poster = absUrl(ld?.path("image")?.asText(null)
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content"))
        val plot = ld?.path("description")?.asText(null)?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifEmpty { null }
        val year = ld?.path("startDate")?.asText(null)?.take(4)?.toIntOrNull()
            ?: ld?.path("datePublished")?.asText(null)?.take(4)?.toIntOrNull()
        val score = ld?.path("aggregateRating")?.path("ratingValue")?.asDouble(0.0)?.takeIf { it > 0.0 }
        val tags = ld?.path("genre")?.let { genres ->
            if (genres.isArray) genres.mapNotNull { it.asText(null)?.trim()?.ifEmpty { null } } else emptyList()
        } ?: emptyList()

        val slug = url.trimEnd('/').substringAfterLast('/')
        val prefix = if (url.contains("/anime/")) "$mainUrl/anime/$slug" else "$mainUrl/dizi/$slug"
        val episodePrefix = "$prefix/sezon-"

        val seasonCount = ld?.path("numberOfSeasons")?.asInt(0) ?: 0
        val seasons = if (seasonCount > 0) (1..seasonCount).toList() else listOf(1)

        val episodes = LinkedHashMap<String, Episode>()
        for (season in seasons) {
            val seasonDoc = fetch("$url?sezon=$season") ?: continue
            for (link in seasonDoc.select("a[href]")) {
                val full = absUrl(link.attr("href")) ?: continue
                if (!full.startsWith(episodePrefix)) continue
                val match = EP_REGEX.find(full) ?: continue
                if (episodes.containsKey(full)) continue

                val seasonNo = match.groupValues[1].toIntOrNull() ?: season
                val epNo = match.groupValues[2].toIntOrNull() ?: continue
                val epName = link.selectFirst("p")?.text()?.trim()?.ifEmpty { null }

                episodes[full] = newEpisode(full) {
                    this.name = epName
                    this.season = seasonNo
                    this.episode = epNo
                }
            }
        }
        Log.d(TAG, "parseSeries $title: ${episodes.size} bölüm (${seasons.size} sezon)")

        if (episodes.isEmpty()) {
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, emptyList()) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = score?.let { Score.from10(it) }
                this.tags = tags
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.values.toList()) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = score?.let { Score.from10(it) }
            this.tags = tags
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            Log.d(TAG, "loadLinks: $data")
            var page = app.get(data, headers = commonHeaders, interceptor = interceptor).text
            var slug = PV_REGEX.find(page)?.groupValues?.getOrNull(1)

            // Film sayfasında oynatıcı yoksa /izle alt sayfası denenir.
            if (slug == null && data.contains("/film/") && !data.trimEnd('/').endsWith("/izle")) {
                val watchUrl = data.trimEnd('/') + "/izle"
                page = app.get(watchUrl, headers = commonHeaders, interceptor = interceptor).text
                slug = PV_REGEX.find(page)?.groupValues?.getOrNull(1)
            }
            if (slug == null) {
                Log.e(TAG, "data-pv bulunamadı: $data")
                return false
            }

            val playerUrl = "$PLAYER_BASE/assets/js/s.php?s=" + URLEncoder.encode(slug, "UTF-8")
            // s.php origin kilidi için Referer ddizimom.biz olmalı. Play2 sunucusu da
            // Cloudflare arkasında ama origin-lock 403'ünü CF challenge ile karıştırmamak
            // için burada interceptor kullanılmıyor.
            val playerHtml = app.get(
                playerUrl,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "*/*",
                    "Referer" to data,
                )
            ).text

            val json = extractPlayerJson(playerHtml) ?: run {
                Log.e(TAG, "window.__PLAYER__ bulunamadı")
                return false
            }
            val root = mapper.readTree(json)

            var created = false
            val stream = root.path("stream").asText(null)?.trim()?.takeIf { it.isNotEmpty() }
            val title = root.path("title").asText("").trim()
            if (stream != null) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = if (title.isNotEmpty()) "$name - $title" else name,
                        url = stream,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$PLAYER_BASE/"
                        this.quality = Qualities.Unknown.value
                    }
                )
                created = true
                Log.d(TAG, "stream: $stream")
            }

            val subs = root.path("subs")
            if (subs.isArray) {
                for (sub in subs) {
                    val subUrl = sub.path("src").asText(null)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val label = sub.path("label").asText(null)?.trim()?.ifEmpty { null }
                        ?: sub.path("lang").asText(null)?.trim()?.ifEmpty { null }
                        ?: "tr"
                    subtitleCallback.invoke(newSubtitleFile(label, subUrl))
                }
            }

            Log.d(TAG, "loadLinks sonuc: $created")
            created
        } catch (e: Exception) {
            Log.e(TAG, "loadLinks error: ${e.message}")
            false
        }
    }

    /** window.__PLAYER__ = {...}; bloğunu (iç içe süslü parantezleri sayarak) ayıklar. */
    private fun extractPlayerJson(html: String): String? {
        val marker = html.indexOf("__PLAYER__")
        if (marker < 0) return null
        val start = html.indexOf('{', marker)
        if (start < 0) return null

        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until html.length) {
            val c = html[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return html.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "DiziMom"
        private const val PLAYER_BASE = "https://play2.pilavyerplay.top"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val RATING_REGEX = Regex("""(\d+(?:[.,]\d+)?)""")
        private val EP_REGEX = Regex("""/sezon-(\d+)/bolum-(\d+)""")
        private val PV_REGEX = Regex("""data-pv="([^"]+)"""")
    }
}
