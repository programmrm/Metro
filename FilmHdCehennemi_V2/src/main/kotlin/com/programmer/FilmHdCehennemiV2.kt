// ! Bu araç @programmer tarafından.

package com.programmer

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

class FilmHdCehennemiV2 : MainAPI() {
    override var mainUrl              = "https://www.hdfilmcehennemi.nl"
    override var name                 = "FilmHdCehennemi V2"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = true
    override val supportedTypes       = setOf(TvType.Movie, TvType.TvSeries)

    // Her challenge istegi ayri WebView HTML alir (cf_clearance olusmuyor).
    override var sequentialMainPage       = true
    override var sequentialMainPageDelay  = 150L
    override var sequentialMainPageScrollDelay = 150L

    private val mapper by lazy { jacksonObjectMapper() }
    private val cloudflareKiller by lazy { CloudflareKiller() }
    private val interceptor      by lazy { CloudflareInterceptor(cloudflareKiller, mainUrl) }

    private val pageHeaders = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none",
        "Sec-Fetch-User" to "?1"
    )

    private suspend fun fetchDocument(url: String, referer: String? = null): Document? = try {
        app.get(
            url,
            headers = pageHeaders,
            referer = referer,
            interceptor = interceptor,
            timeout = REQUEST_TIMEOUT_S
        ).document
    } catch (e: Exception) {
        Log.e(TAG, "fetch error ($url): ${e.message}")
        null
    }

    class CloudflareInterceptor(
        private val cloudflareKiller: CloudflareKiller,
        mainUrl: String
    ) : Interceptor {
        private val siteHost = runCatching { java.net.URI(mainUrl).host ?: "" }.getOrDefault("")

        private fun isSiteHost(host: String?): Boolean =
            host != null && host.contains("hdfilmcehennemi", ignoreCase = true)

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()

            // Embed sayfalari farkli host'ta (hdfilmcehennemi.mobi); onlar da ayni
            // cloudflare korumasindan gectigi icin WebView yoluna duser.
            if (!isSiteHost(request.url.host)) return chain.proceed(request)

            val response = chain.proceed(withSavedCookies(request))
            // CF, okhttp TLS parmak izi icin bazen body'siz bos 403 dondurur;
            // "Just a moment" body'si olmasa bile 403/503 WebView yolunu tetikler.
            Log.d(TAG, "interceptor code=${response.code} cl=${response.header("Content-Length")} url=${request.url}")
            if (response.code != 403 && response.code != 503 && !isChallenge(response)) return response

            // DiziPal ile ayni yol: CloudflareKiller WebView'da challenge'i cozer,
            // cf_clearance alir, okhttp retry eder. cf_clearance JA3'e bagli degil.
            response.close()

            // WebView + fetch: navigasyon app-block verse bile XHR/fetch farkli muamele gorebilir
            val html = fetchHtmlViaWebView(request.url.toString())
            val embed = request.url.toString().contains("/video/embed/")
            val minLen = if (embed) 500 else 5_000
            if (!html.isNullOrBlank() && html.contains("<html", true) &&
                html.length >= minLen &&
                !html.contains("desteklenmiyor", ignoreCase = true) &&
                !html.contains("Just a moment", ignoreCase = true)
            ) {
                Log.d(TAG, "fetch HTML ok (${html.length})")
                return syntheticHtmlResponse(request, html)
            }
            Log.d(TAG, "fetch HTML reddedildi len=${html?.length} head=${html?.take(120)}")

            return chain.proceed(request)
        }

        private fun withSavedCookies(request: Request): Request {
            val cookies = cloudflareKiller.savedCookies[siteHost]
            val ua = WebViewResolver.webViewUserAgent
            if (cookies.isNullOrEmpty() && ua.isNullOrBlank()) return request
            return runCatching {
                val builder = request.newBuilder()
                if (!cookies.isNullOrEmpty()) {
                    cloudflareKiller.getCookieHeaders(request.url.toString())
                        .toMultimap()
                        .forEach { (name, values) ->
                            val value = values.firstOrNull() ?: return@forEach
                            builder.header(name, value)
                        }
                } else if (!ua.isNullOrBlank()) {
                    builder.header("User-Agent", ua)
                }
                builder.build()
            }.getOrDefault(request)
        }

        private fun isChallenge(response: Response): Boolean {
            if (response.code != 403 && response.code != 503) return false
            if (response.header("cf-mitigated").equals("challenge", true)) return true
            val body = runCatching { response.peekBody(CHALLENGE_PEEK_LIMIT).string() }.getOrDefault("")
            return body.contains("Just a moment", ignoreCase = true)
        }

        /**
         * WebView ile navigasyon yapildiginda site "Uygulama desteklenmiyor" sayfasi
         * donuyor. Sayfa icindeki fetch (ayni origin, tarayici sec-fetch basliklariyla)
         * bu engeli asabiliyor mu, bunu deneyiz.
         *
         * fetch sonucu promise olarak evaluateJavascript'e birakilmaz (callback takiliyor);
         * yerine sonuc window'a yazilir ve sahte bir .css istegi tetiklenir. O istekte
         * script tekrar calisir ve sonucu senkron dondurur.
         */
        private fun buildFetchScript(url: String): String {
            val q = org.json.JSONObject.quote(url)
            // Embed sayfalarda `data-token` yok; sadece sayfa hazir olunca HTML'i aliriz.
            val isEmbed = url.contains("/video/embed/")
            val minLen = if (isEmbed) "500" else "5000"
            val needToken = if (isEmbed) "false" else "(h.indexOf('data-token')>=0)"
            val ping = org.json.JSONObject.quote("https://www.hdfilmcehennemi.nl/__hdf_ping.css")
            // WebView her istege paket adini (com.lagradost.cloudstream3) XRW olarak ekler;
            // site "lagradost"/"cloudstream" iceren degeri engelliyor. JS header'i kendimiz
            // yazdigimizda WebView ezmiyor, bu yuzden her fetch'te acikca belirtiliyor.
            val targets = "[{u:" + q + ",h:{'Accept':'text/html,application/xhtml+xml'," +
                "'X-Requested-With':'XMLHttpRequest'}}," +
                "{u:" + q + ",h:{'Accept':'text/html,application/xhtml+xml'," +
                "'X-Requested-With':'fetch'}}]"
            return "(function(){try{" +
                "if(window.__hdfDone)return 'DONE';" +
                "if(window.__hdfData){window.__hdfDone=1;return window.__hdfData;}" +
                "var h=document.documentElement?document.documentElement.outerHTML:'';" +
                "if(h&&h.length>" + minLen + "&&" + needToken + ")return h;" +
                "if(!window.__hdfHook){window.__hdfHook=1;" +
                "window.__hdfQ=" + targets + ";window.__hdfM=[];window.__hdfI=0;" +
                "var ping=function(){try{var i=new Image();" +
                "i.src=" + ping + "+'?x='+Date.now();" +
                "(document.body||document.documentElement).appendChild(i);}catch(e){}};" +
                "var step=function(){" +
                "if(window.__hdfI>=window.__hdfQ.length){" +
                "try{window.__hdfData=JSON.stringify({m:window.__hdfM,h:window.__hdfH||''});}" +
                "catch(e){window.__hdfData='{\"m\":[]}';}ping();return;}" +
                "var it=window.__hdfQ[window.__hdfI++];" +
                "var done=function(s,t){" +
                "window.__hdfM.push({s:s,len:t?t.length:0," +
                "h:(t||'').replace(/\\s+/g,' ').slice(0,400)});" +
                "if(t&&t.length>" + minLen + "&&" + needToken + "){" +
                "window.__hdfH=t;window.__hdfI=window.__hdfQ.length;step();return;}" +
                "step();};" +
                "try{fetch(it.u,{credentials:'include',headers:it.h})" +
                ".then(function(r){return r.text().then(function(t){done(r.status,t);});})" +
                ".catch(function(e){done(-1,'ERR:'+e);});}" +
                "catch(e){done(-2,'EX:'+e);}};" +
                "var start=function(){if(window.__hdfS)return;window.__hdfS=1;step();};" +
                "if(document.readyState==='loading'){" +
                "window.addEventListener('DOMContentLoaded',start);setTimeout(start,1500);}" +
                "else start();}" +
                "if(document.readyState!=='complete')return 'RD'+document.readyState;" +
                "return 'WAIT i='+(window.__hdfI||0)+' n='+" +
                "(window.__hdfM?window.__hdfM.length:0)+' rd='+document.readyState;" +
                "}catch(e){return 'ERR:'+e}})()"
        }

        private fun fetchHtmlViaWebView(url: String): String? {
            val captured = java.util.concurrent.atomic.AtomicReference<String?>(null)
            return try {
                runBlocking {
                    WebViewResolver(
                        Regex(".^"),
                        listOf(Regex(".")),
                        CHROME_MOBILE_UA,
                        false,
                        buildFetchScript(url),
                        { raw ->
                            val decoded = decodeJsString(raw)
                            val short = decoded?.take(100) ?: "null"
                            if (decoded != null && decoded.startsWith("{") &&
                                decoded.contains("\"m\"")
                            ) {
                                val obj = runCatching { org.json.JSONObject(decoded) }.getOrNull()
                                val meta = obj?.optString("m").orEmpty()
                                val html = obj?.optString("h").orEmpty()
                                Log.d(TAG, "fetch sonuc meta=$meta html=${html.length}")
                                val embed = url.contains("/video/embed/")
                                if (html.length > (if (embed) 500 else 5_000) &&
                                    (embed || html.contains("data-token"))
                                ) {
                                    captured.set(html)
                                }
                            } else {
                                Log.d(TAG, "js raw rawlen=${decoded?.length} head=$short")
                                val embed = url.contains("/video/embed/")
                                if (decoded != null && decoded.length > (if (embed) 500 else 5_000) &&
                                    (embed || decoded.contains("data-token"))
                                ) {
                                    captured.set(decoded)
                                }
                            }
                        },
                        WEBVIEW_HTML_TIMEOUT_MS
                    ).resolveUsingWebView(url, null, BROWSER_HEADERS, "GET") { req ->
                        val u = req.url.toString()
                        // Yalnizca sahte .css ping'ini bekleriz; diger istekleri bloklamayiz.
                        if (!u.contains("__hdf_ping")) return@resolveUsingWebView false
                        val deadline = System.currentTimeMillis() + 10_000
                        while (System.currentTimeMillis() < deadline) {
                            if (captured.get() != null) {
                                Log.d(TAG, "captured via ping")
                                return@resolveUsingWebView true
                            }
                            Thread.sleep(100)
                        }
                        Log.d(TAG, "ping sonucsuz")
                        false
                    }
                }
                val html = captured.get()
                Log.d(TAG, "fetchHtmlViaWebView: len=${html?.length} head=${html?.take(120)}")
                html
            } catch (e: Exception) {
                Log.e(TAG, "fetchHtmlViaWebView hata: ${e.message}")
                null
            }
        }

        private fun decodeJsString(raw: String?): String? {
            if (raw.isNullOrBlank() || raw == "null") return null
            // evaluateJavascript sonucu JSON string: "\"<html>...\""
            return runCatching {
                org.json.JSONTokener(raw).nextValue() as? String
            }.getOrNull() ?: raw.trim('"')
        }

        private fun syntheticHtmlResponse(request: Request, html: String): Response {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/html; charset=utf-8")
                .body(html.toResponseBody("text/html; charset=utf-8".toMediaType()))
                .build()
        }

    }

    override val mainPage = mainPageOf(
        "${mainUrl}/category/film-izle-2/"               to "Filmler",
        "${mainUrl}/tur/bilim-kurgu-filmlerini-izleyin-5/" to "Bilim Kurgu",
        "${mainUrl}/yabancidiziizle-5/"                  to "Diziler",
        "${mainUrl}/film-robotu-1/"                      to "Keşfet",
        "${mainUrl}/dil/turkce-dublajli-film-izleyin-5/" to "Türkçe Dublaj",
        "${mainUrl}/yil/2026-filmleri-izle/"             to "2026 Yapımları",
        "${mainUrl}/yil/2025-filmleri-izle-3/"           to "2025 Yapımları"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        try {
            // 1. sayfanin HTML'inde <nav class="pagination-container" data-page-action="...">
            // var; site sayfayi ?page= ile degil /load/page/<n>/<action>/ ile yukluyor.
            if (page <= 1) {
                val document = fetchDocument(request.data)
                if (document == null) {
                    Log.d(TAG, "mainPage ${request.name} doc=null")
                    return newHomePageResponse(request.name, emptyList(), false)
                }
                val meta = readPageMeta(document)
                pageMetaCache[request.data] = meta
                val posters = document.select(POSTER_SELECTOR)
                val items = posters.mapNotNull { it.toSearchResponse() }
                Log.d(TAG, "mainPage ${request.name} posters=${posters.size} items=${items.size} title=${document.title().take(40)}")
                val hasMore = meta.pages?.let { 1 < it } ?: false
                return newHomePageResponse(request.name, items, hasMore)
            }

            val meta = pageMetaCache[request.data] ?: run {
                val document = fetchDocument(request.data)
                    ?: return newHomePageResponse(request.name, emptyList(), false)
                readPageMeta(document).also { pageMetaCache[request.data] = it }
            }
            val action = meta.action
                ?: return newHomePageResponse(request.name, emptyList(), false)

            val document = fetchLoadPage(page, action)
                ?: return newHomePageResponse(request.name, emptyList(), false)
            val items = document.select(POSTER_SELECTOR).mapNotNull { it.toSearchResponse() }
            val hasMore = meta.pages?.let { page < it } ?: items.isNotEmpty()
            return newHomePageResponse(request.name, items, hasMore)
        } catch (e: Exception) {
            Log.e(TAG, "getMainPage error (sayfa $page): ${e.message}")
            return newHomePageResponse(request.name, emptyList(), false)
        }
    }

    private data class PageMeta(val action: String?, val pages: Int?)

    private val pageMetaCache = ConcurrentHashMap<String, PageMeta>()

    private fun readPageMeta(document: Document): PageMeta {
        val nav = document.selectFirst("nav.pagination-container")
        return PageMeta(
            action = nav?.attr("data-page-action")?.trim()?.takeIf { it.isNotEmpty() },
            pages = nav?.attr("data-pages")?.trim()?.toIntOrNull()
        )
    }

    /** /load/page/<n>/<action>/ istegi X-Requested-With: fetch ile JSON dondurur: {"html":"..."} */
    private suspend fun fetchLoadPage(page: Int, action: String): Document? = try {
        val text = app.get(
            "${mainUrl}/load/page/$page/$action/",
            headers = pageHeaders + ("X-Requested-With" to "fetch"),
            referer = mainUrl,
            interceptor = interceptor,
            timeout = REQUEST_TIMEOUT_S
        ).text
        val html = runCatching { mapper.readTree(text).get("html")?.asText(null) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: text
        Jsoup.parse(html, mainUrl)
    } catch (e: Exception) {
        Log.e(TAG, "fetchLoadPage error (sayfa $page/$action): ${e.message}")
        null
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrlNull(this.attr("href")) ?: return null
        val title = this.attr("title").ifEmpty {
            this.selectFirst(".poster-title")?.text()?.trim()
        } ?: return null

        val img = this.selectFirst(".poster-wrapper img, img")
        val posterUrl = fixUrlNull(
            img?.attr("data-src").takeIf { it?.isNotBlank() == true }
                ?: img?.attr("src").takeIf { it?.isNotBlank() == true && !it.contains("data:image") }
        )

        val info = this.selectFirst(".poster-info, .poster-meta, .poster-content")
        val year = info?.selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
            ?: info?.selectFirst(".poster-meta span")?.text()?.trim()?.toIntOrNull()
        val rating = info?.selectFirst(".imdb")?.text()?.trim()?.toFloatOrNull()
        val isSeries = href.contains("/dizi/")

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        }
    }

    private fun Element.toSearchResultResponse(): SearchResponse? {
        val href = fixUrlNull(this.attr("href")) ?: return null
        val title = this.selectFirst(".title, h4, .search-result-title")?.text()?.trim() ?: return null

        val img = this.selectFirst("img")
        val posterUrl = fixUrlNull(
            img?.attr("data-src").takeIf { it?.isNotBlank() == true }
                ?: img?.attr("src").takeIf { it?.isNotBlank() == true }
        )

        val year = this.selectFirst(".year")?.text()?.trim()?.toIntOrNull()
        val rating = this.selectFirst(".imdb")?.text()?.trim()?.toFloatOrNull()
        val type = this.selectFirst(".type")?.text()?.trim()
        val isSeries = href.contains("/dizi/") || type?.contains("Dizi", ignoreCase = true) == true

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val text = try {
            app.get(
                "${mainUrl}/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name()),
                headers = mapOf("X-Requested-With" to "fetch", "Content-Type" to "application/json"),
                interceptor = interceptor,
                timeout = REQUEST_TIMEOUT_S
            ).text
        } catch (e: Exception) {
            Log.e(TAG, "search error: ${e.message}")
            return emptyList()
        }
        return runCatching {
            val root = mapper.readTree(text)
            val results = root.get("results")
            if (results?.isArray != true) return@runCatching emptyList()
            (0 until results.size()).mapNotNull { i ->
                val html = results[i].asText()
                Jsoup.parse(html).selectFirst("a.search-result")?.toSearchResultResponse()
            }
        }.getOrDefault(emptyList())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val document = fetchDocument(url) ?: return null
        val jsonLd = document.selectFirst("script[type='application/ld+json']")
        val root = runCatching { jsonLd?.data()?.let { mapper.readTree(it) } }.getOrNull()

        val title = root?.get("name")?.asText(null)
            ?: document.selectFirst("h1.section-title, h1[class*='title']")?.text()
                ?.replace(Regex("""\s+<small>.*""", RegexOption.DOT_MATCHES_ALL), "")
                ?.trim()
            ?: document.selectFirst("title")?.text()?.trim()
                ?.replace(" izle | Hdfilmcehennemi | Film izle | HD Film izle", "")
                ?.replace(" | Hdfilmcehennemi", "")?.trim()
            ?: return null

        val poster = root?.get("image")?.takeIf { it.isTextual }?.asText().let { it?.takeIf { v -> v.isNotBlank() } }
            ?: fixUrlNull(document.selectFirst("img[data-found='1'][src*='/images/list/cover/']")?.attr("src"))
            ?: document.selectFirst("img[data-found='1'][src*='/images/list/poster/']")?.attr("src")

        val description = root?.get("description")?.asText(null)
            ?: document.selectFirst("p:matches(^.{50,})")?.text()?.trim()

        val datePublished = root?.get("datePublished")?.asText("")
        val year = datePublished?.takeIf { it.length >= 4 }?.take(4)?.toIntOrNull()
            ?: document.selectFirst("a[href*='/yil/']")?.text()?.trim()?.toIntOrNull()

        val tags = root?.get("genre")?.takeIf { it.isArray }
            ?.mapNotNull { it.asText(null)?.let(::unescapeEntities) }
            ?: document.select("a[href*='/tur/'], [class*='genre'] a, [class*='tur'] a")
                .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }

        val rating = root?.get("aggregateRating")?.get("ratingValue")?.asText("")?.toFloatOrNull()
            ?: document.selectFirst("[class*='imdb'] span, [class*='imdb']")?.text()?.trim()
                ?.replace(Regex("""[^\d.,]"""), "")?.split("/", " ")[0]?.toFloatOrNull()

        val duration = root?.get("duration")?.asText("")?.let { parseIsoDuration(it) }

        val castNames = root?.get("actor")?.takeIf { it.isArray }
            ?.mapNotNull { it?.get("name")?.asText(null)?.let(::unescapeEntities) }
            ?: document.select("a[href*='/oyuncu/']").mapNotNull { it.text().trim().takeIf { it.isNotBlank() } }
        val actors = castNames.map { Actor(it) }

        val trailer = document.selectFirst("iframe[src*='youtube']")?.attr("src")
            ?: document.selectFirst("a[href*='youtube']")?.attr("href")

        val jsonType = root?.get("@type")?.asText("") ?: ""
        val isSeries = url.contains("/dizi/") || jsonType == "TVSeries"

        val episodes = mutableListOf<Episode>()
        val episodeKeys = HashSet<String>()
        fun addEpisode(epUrl: String, seasonNo: Int, epNo: Int, epName: String?) {
            if (epNo < 1) return
            val fixed = fixUrl(epUrl)
            if (!episodeKeys.add("$seasonNo|$epNo")) return
            episodes.add(newEpisode(fixed) {
                this.season = seasonNo
                this.episode = epNo
                if (!epName.isNullOrBlank()) this.name = epName
            })
        }

        if (isSeries) {
            root?.get("containsSeason")?.let { seasonsNode ->
                val seasons = when {
                    seasonsNode.isArray -> (0 until seasonsNode.size()).map { seasonsNode[it] }
                    seasonsNode.isObject -> listOf(seasonsNode)
                    else -> emptyList()
                }
                for ((i, season) in seasons.withIndex()) {
                    val seasonNumber = season.get("seasonNumber")?.asInt(0)?.takeIf { it > 0 } ?: (i + 1)
                    val epsNode = season.get("episode") ?: continue
                    val eps = when {
                        epsNode.isArray -> (0 until epsNode.size()).map { epsNode[it] }
                        epsNode.isObject -> listOf(epsNode)
                        else -> emptyList()
                    }
                    for ((j, ep) in eps.withIndex()) {
                        val episodeNumber = ep.get("episodeNumber")?.asInt(0)?.takeIf { it > 0 } ?: (j + 1)
                        val epUrl = ep.get("url")?.asText("") ?: continue
                        addEpisode(epUrl, seasonNumber, episodeNumber, ep.get("name")?.asText(null))
                    }
                }
            }

            // JSON-LD'de sezonlar yok; bolumler sayfadaki mini-poster linklerinde:
            // /dizi/<slug>/sezon-<S>/bolum-<E>-...
            if (episodes.isEmpty()) {
                document.select("a[href*='/sezon-'][href*='/bolum-']").forEach { a ->
                    val href = a.attr("href")
                    val m = Regex("""/sezon-(\d+)/bolum-(\d+)""").find(href) ?: return@forEach
                    val seasonNo = m.groupValues[1].toIntOrNull() ?: return@forEach
                    val epNo = m.groupValues[2].toIntOrNull() ?: return@forEach
                    addEpisode(href, seasonNo, epNo, null)
                }
            }
            Log.d(TAG, "series episodes=${episodes.size} url=$url")
        }

        return if (isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags.orEmpty()
                this.score = rating?.let { Score.from10(it) }
                this.duration = duration
                addActors(actors)
                addTrailer(trailer)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags.orEmpty()
                this.score = rating?.let { Score.from10(it) }
                this.duration = duration
                addActors(actors)
                addTrailer(trailer)
            }
        }
    }

    private fun unescapeEntities(text: String): String =
        org.jsoup.parser.Parser.unescapeEntities(text, false)

    private fun parseIsoDuration(text: String): Int? {
        // ISO8601: "PT1H30M", "PT92M", "PT0M". CloudStream duration birimi dakikadir.
        val hours = Regex("""(\d+)H""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val mins = Regex("""(\d+)M""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return if (hours == 0 && mins == 0) null else hours * 60 + mins
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = fetchDocument(data)
        if (document == null) {
            Log.d(TAG, "loadLinks doc=null url=$data")
            return false
        }
        // 1) Yeni akis: detay sayfasindaki iframe data-v=<id> uzerinden
        //    /video/<id>/ XHR'i gercek embed iframe'ini (data-src = /__hdc/c/<hash>/) dondurur.
        var embedUrl: String? = null
        val dataV = document.selectFirst("iframe[data-v]")?.attr("data-v")?.trim()
        if (!dataV.isNullOrEmpty()) {
            embedUrl = resolveEmbedFromVideoApi(dataV)
        }

        // 2) Eski akis: iframe zaten dogrudan data-src/src tasiyorsa
        if (embedUrl.isNullOrEmpty()) {
            val iframeEl = document.selectFirst(
                "iframe[data-src*='/video/embed/'], iframe[src*='/video/embed/'], " +
                    "iframe.close[data-src], iframe.close[src], iframe[data-src], iframe[src]"
            )
            val raw = iframeEl?.attr("data-src")?.ifBlank { iframeEl.attr("src") }
            if (!raw.isNullOrBlank() && raw != "about:blank") {
                embedUrl = fixUrl(raw)
            }
        }

        if (embedUrl.isNullOrEmpty()) {
            val iframes = document.select("iframe").map { it.attr("data-v") + "|" + it.attr("data-src").ifBlank { it.attr("src") } }
            Log.d(TAG, "loadLinks embed yok; iframes=$iframes")
            return false
        }
        Log.d(TAG, "loadLinks embed=$embedUrl")
        return resolveEmbed(embedUrl, data, subtitleCallback, callback)
    }

    /** /video/<id>/ istegi {success,data:{html}} JSON dondurur; html icinde gercek embed iframe'i vardir. */
    private suspend fun resolveEmbedFromVideoApi(videoId: String): String? = try {
        val text = app.get(
            "${mainUrl}/video/$videoId/",
            headers = pageHeaders + ("X-Requested-With" to "fetch"),
            referer = "$mainUrl/",
            interceptor = interceptor,
            timeout = REQUEST_TIMEOUT_S
        ).text
        val root = runCatching { mapper.readTree(text) }.getOrNull()
        val html = root?.get("data")?.get("html")?.asText(null)
            ?: root?.get("html")?.asText(null)
            ?: text
        val doc = Jsoup.parse(html, mainUrl)
        val src = doc.selectFirst("iframe[data-src], iframe[src]")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }
        Log.d(TAG, "video api($videoId) src=$src")
        src?.takeIf { it.isNotBlank() && it != "about:blank" }?.let { fixUrl(it) }
    } catch (e: Exception) {
        Log.e(TAG, "video api error ($videoId): ${e.message}")
        null
    }

    private data class EmbedVideo(val url: String, val tracks: List<Pair<String, String>>)

    /**
     * Yeni embed oynaticida HLS adresi HTML'de yok. Sayfadaki JS, `n`, `j`, `hash` ve
     * `p=knF(n)` ile `/video/embed/<id>/kn/` adresine POST atar; donen hex yanit `knC`
     * ile cozulunce ilk satir video URL'i, geri kalani altyazi JSON'udur. Burada ayni
     * akis saf HTTP ile tekrarlanir (WebView zamanlamasina bagimli degil).
     */
    private suspend fun resolveKn(page: String, embedTarget: String): EmbedVideo? = try {
        val n = Regex("""var\s+n\s*=\s*"([0-9a-fA-F]+)"""").find(page)?.groupValues?.get(1)
            ?: return null
        val j = Regex("""[,;({]\s*j\s*=\s*"([0-9a-fA-F]+)"""").find(page)?.groupValues?.get(1)
            ?: return null
        val hash = Regex("""hash\s*:\s*"([0-9a-fA-F]+)"""").find(page)?.groupValues?.get(1)
            ?: return null
        val ks = Regex("""var\s+k\s*=\s*"([0-9a-fA-F]+)"""").find(page)?.groupValues?.get(1)
            ?: KN_SALT

        val p = fnv8("$n|$ks|[object Window]|[object HTMLDocument]|function")
        val knUrl = embedTarget.substringBefore('?')
            .let { if (it.endsWith("/")) "$it" else "$it/" } + "kn/"

        val cookies = runCatching {
            cloudflareKiller.getCookieHeaders(knUrl).toMultimap()
                .mapValues { it.value.firstOrNull().orEmpty() }
        }.getOrDefault(emptyMap())
        val ua = WebViewResolver.webViewUserAgent?.takeIf { it.isNotBlank() } ?: CHROME_MOBILE_UA
        val resp = app.post(
            url = knUrl,
            data = mapOf("hash" to hash, "s" to "g", "n" to n, "j" to j, "p" to p, "d" to "1"),
            headers = pageHeaders + cookies + mapOf(
                "User-Agent" to ua,
                "Accept" to "*/*",
                "Referer" to embedTarget,
                "Origin" to "https://hdfilmcehennemi.mobi",
                "X-Requested-With" to "XMLHttpRequest",
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin"
            ),
            referer = embedTarget,
            timeout = REQUEST_TIMEOUT_S
        )
        val text = resp.text
        Log.d(TAG, "kn post code=${resp.code} cookies=${cookies.size} p=$p")
        val decoded = decodeKn(text, n, p) ?: run {
            Log.d(TAG, "kn decode bos code=${resp.code} len=${text.length}")
            return null
        }
        val nl = decoded.indexOf('\n')
        val url = if (nl < 0) decoded else decoded.substring(0, nl)
        val tracksJson = if (nl < 0) "" else decoded.substring(nl + 1)
        val tracks = ArrayList<Pair<String, String>>()
        runCatching {
            val arr = mapper.readTree(tracksJson)
            if (arr.isArray) arr.forEach { t ->
                val file = t.path("file").asText("")
                if (file.startsWith("http")) {
                    tracks.add(file to t.path("label").asText("tr").ifBlank { "tr" })
                }
            }
        }
        Log.d(TAG, "kn code=${resp.code} url=${url.take(120)} tracks=${tracks.size}")
        url.takeIf { it.startsWith("http") }?.let { EmbedVideo(it, tracks) }
    } catch (e: Exception) {
        Log.e(TAG, "kn error: ${e.message}")
        null
    }

    private fun fnv8(s: String): String {
        // knF: 32-bit FNV benzeri hash, 3 tur, 8 haneli kucuk-harfli hex.
        var h = 2166136261L
        repeat(3) {
            for (ch in s) {
                h = h xor ch.code.toLong()
                h = (h + (h shl 1) + (h shl 4) + (h shl 7) + (h shl 8) + (h shl 24)) and 0xFFFFFFFFL
            }
        }
        return java.lang.Long.toHexString(h).padStart(8, '0').takeLast(8)
    }

    private fun decodeKn(raw: String, n: String, p: String): String? {
        // knC: her 4 baytta bir f(n|blok|p) anahtariyla XOR.
        val x = raw.replace(Regex("[^0-9a-fA-F]"), "").lowercase()
        if (x.length < 2) return null
        val sb = StringBuilder(x.length / 2)
        var key = ""
        var i = 0
        while (i + 1 < x.length) {
            if (i % 8 == 0) key = fnv8("$n|${i / 8}|$p")
            val k = key.substring(i % 8, i % 8 + 2).toInt(16)
            val b = x.substring(i, i + 2).toInt(16)
            sb.append((b xor k).toChar())
            i += 2
        }
        return sb.toString()
    }

    private suspend fun resolveEmbed(
        embedUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // 1) /__hdc/c/<hash>/ WebView'da acilir; 302 ile gercek mobi embed adresine gecer.
        var target = embedUrl
        val direct = resolveEmbedDirect(embedUrl)
        var video: EmbedVideo? = direct.first
        direct.second?.let { target = it }
        Log.d(TAG, "resolveEmbed direct video=${video != null} target=$target")

        // 2) mobi embed HTML'ini iframe basliklariyla HTTP'den al; yeni oynatici kaynagi
        //    /video/embed/<id>/kn/ POST'undan sifreli gelir (knF/knC).
        var videoUrl: String? = null
        if (video == null) {
            if (target == embedUrl) target = resolveRedirectLocation(embedUrl) ?: embedUrl
            warmUpMobi()
            val page = fetchEmbedHtml(target)
            if (page != null) {
                parseEmbedSubtitles(page, target, subtitleCallback)
                val kn = resolveKn(page, target)
                if (kn != null) {
                    Log.d(TAG, "embed via kn url=${kn.url.take(140)} tracks=${kn.tracks.size}")
                    kn.tracks.forEach { (url, lang) ->
                        subtitleCallback.invoke(
                            newSubtitleFile(lang = lang, url = url) {
                                headers = mapOf("Referer" to MOBI_ROOT)
                            }
                        )
                    }
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = this.name,
                            url = kn.url,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = MOBI_ROOT
                            this.quality = -1
                            headers = mapOf(
                                "Referer" to MOBI_ROOT,
                                "Origin" to "https://hdfilmcehennemi.mobi",
                            )
                        }
                    )
                    return true
                }
                val host = runCatching { java.net.URI(target).host }.getOrNull() ?: ""
                videoUrl = decodeSourcesUrl(page, host) ?: runLegacyAssignDecode(page)
                Log.d(TAG, "http decode videoUrl=$videoUrl")
            }
        }

        // 3) olmadiysa mobi kok sayfasindaki ayni-origin iframe ile dene
        if (video == null && videoUrl == null) {
            video = extractVideoUrlViaWebView(target)
        }

        if (video != null) {
            Log.d(TAG, "embed via webview url=${video.url.take(140)} tracks=${video.tracks.size}")
            if (video.tracks.isEmpty()) {
                parseM3u8Subtitles(video.url, target, subtitleCallback)
            } else {
                video.tracks.forEach { (url, lang) ->
                    subtitleCallback.invoke(
                        newSubtitleFile(lang = lang, url = url) {
                            headers = mapOf("Referer" to MOBI_ROOT)
                        }
                    )
                }
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = this.name,
                    url = video.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = MOBI_ROOT
                    this.quality = -1
                    headers = mapOf(
                        "Referer" to MOBI_ROOT,
                        "Origin" to "https://hdfilmcehennemi.mobi",
                    )
                }
            )
            return true
        }

        if (videoUrl != null && videoUrl.startsWith("http")) {
            parseM3u8Subtitles(videoUrl, target, subtitleCallback)
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = this.name,
                    url = videoUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = target
                    this.quality = -1
                    headers = mapOf(
                        "Referer" to target,
                        "Origin" to "https://hdfilmcehennemi.mobi",
                    )
                }
            )
            return true
        }

        Log.d(TAG, "embed decode basarisiz embed=$target")
        val ok = runCatching { loadExtractor(target, referer, {}, callback) }.getOrDefault(false)
        Log.d(TAG, "loadExtractor sonuc=$ok")
        return ok
    }

    // ---- Embed: WebView icinde ayni-origin iframe ile HLS kaynagi ----

    /**
     * www /__hdc/c/<hash>/ yalnizca 302 dondurur; asil oynatici ayni-origin olmasi
     * gereken hdfilmcehennemi.mobi/video/embed/... adresindedir. Redirect'i takip
     * etmeden Location basligini aliriz (mobi'ye gitmeden, CF'ye takilmadan).
     */
    private suspend fun resolveRedirectLocation(url: String): String? {
        if (!url.contains("/__hdc/c/")) return null
        return try {
            val resp = app.get(
                url,
                headers = pageHeaders,
                referer = "$mainUrl/",
                interceptor = interceptor,
                allowRedirects = false,
                timeout = REQUEST_TIMEOUT_S
            )
            val loc = resp.headers["Location"] ?: resp.headers["location"]
            Log.d(TAG, "redirect code=${resp.code} loc=$loc")
            loc?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
        } catch (e: Exception) {
            Log.e(TAG, "redirect error: ${e.message}")
            null
        }
    }

    /** mobi host'u icin cf_clearance cerezlerini CloudflareKiller ile alir. */
    private suspend fun warmUpMobi() {
        runCatching {
            app.get(
                MOBI_ROOT,
                headers = pageHeaders,
                referer = "$mainUrl/",
                interceptor = cloudflareKiller,
                timeout = REQUEST_TIMEOUT_S
            )
            Log.d(TAG, "mobi warmup ok, cookies=${cloudflareKiller.getCookieHeaders(MOBI_ROOT).size}")
        }.onFailure { Log.d(TAG, "mobi warmup: ${it.message}") }
    }

    /** mobi embed HTML'ini iframe basliklari + cf cerezleriyle alir (ust seviye anti-bot'a takilmadan). */
    private suspend fun fetchEmbedHtml(target: String): String? = try {
        val cookies = runCatching {
            cloudflareKiller.getCookieHeaders(target).toMultimap()
                .mapValues { it.value.firstOrNull().orEmpty() }
        }.getOrDefault(emptyMap())
        val ua = WebViewResolver.webViewUserAgent?.takeIf { it.isNotBlank() } ?: CHROME_MOBILE_UA
        val headers = pageHeaders + cookies + mapOf(
            "User-Agent" to ua,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Referer" to MOBI_ROOT,
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin",
            "Sec-Fetch-User" to "?1"
        )
        val resp = app.get(target, headers = headers, referer = MOBI_ROOT, timeout = REQUEST_TIMEOUT_S)
        val text = resp.text
        Log.d(TAG, "embed http code=${resp.code} len=${text.length} kn=${text.contains("knAdres")}")
        if (resp.code in 200..299 && text.contains("knAdres")) text else null
    } catch (e: Exception) {
        Log.e(TAG, "embed http error: ${e.message}")
        null
    }

    /**
     * hash URL'ini dogrudan WebView'da acar. 302 ile mobi embed'e gecer; mobi sayfasi
     * oynarsa knAdres/playlist'ten video, aksi halde location.href (mobi embed URL) alinir.
     */
    private fun buildDirectEmbedScript(): String {
        val ping = org.json.JSONObject.quote("https://hdfilmcehennemi.mobi/__hdf_ping.css")
        return "(function(){try{" +
            "if(window.__hdfData)return window.__hdfData;" +
            "if(!document.documentElement)return 'NODOC';" +
            "var host=location.hostname||'',loc=location.href,u='',t=[];" +
            "try{u=window.knAdres||'';}catch(e){}" +
            "try{var pl=window.player&&window.player.getPlaylist&&window.player.getPlaylist();" +
            "if(pl&&pl[0]){u=u||pl[0].file||'';" +
            "t=(pl[0].tracks||[]).map(function(x){return {u:x.file||'',l:x.label||''};});}}catch(e){}" +
            "var mobi=host.indexOf('hdfilmcehennemi.mobi')>=0;" +
            "if((u&&u.indexOf('http')===0)||(mobi&&document.readyState==='complete')){" +
            "var r=JSON.stringify({u:u,t:t,loc:loc,host:host});window.__hdfData=r;" +
            "try{var i=new Image();i.src=" + ping + "+'?x='+Date.now();" +
            "(document.body||document.documentElement).appendChild(i);}catch(e){}" +
            "return r;}" +
            "return 'WAIT:'+host+':'+document.readyState;" +
            "}catch(e){return 'ERR:'+e;}})()"
    }

    private fun resolveEmbedDirect(hashUrl: String): Pair<EmbedVideo?, String?> {
        val video = java.util.concurrent.atomic.AtomicReference<EmbedVideo?>(null)
        val loc = java.util.concurrent.atomic.AtomicReference<String?>(null)
        return try {
            runBlocking {
                WebViewResolver(
                    Regex(".^"),
                    listOf(Regex("__hdf_ping")),
                    CHROME_MOBILE_UA,
                    false,
                    buildDirectEmbedScript(),
                    { raw ->
                        val decoded = decodeJsResult(raw)
                        if (!decoded.isNullOrBlank() && decoded.startsWith("{")) {
                            val obj = runCatching { org.json.JSONObject(decoded) }.getOrNull()
                            if (obj != null) {
                                val u = obj.optString("u").orEmpty()
                                val l = obj.optString("loc").orEmpty()
                                Log.d(TAG, "direct embed host=${obj.optString("host")} u=${u.take(120)} loc=${l.take(120)}")
                                if (l.isNotBlank()) loc.set(l)
                                if (u.startsWith("http")) {
                                    val tracks = ArrayList<Pair<String, String>>()
                                    val arr = obj.optJSONArray("t")
                                    if (arr != null) {
                                        for (i in 0 until arr.length()) {
                                            val o = arr.optJSONObject(i) ?: continue
                                            val fu = o.optString("u")
                                            if (fu.startsWith("http")) {
                                                tracks.add(fu to o.optString("l").ifBlank { "tr" })
                                            }
                                        }
                                    }
                                    video.set(EmbedVideo(u, tracks))
                                }
                            }
                        } else if (!decoded.isNullOrBlank() && decoded != "WAIT") {
                            Log.d(TAG, "direct embed js head=${decoded.take(100)}")
                        }
                    },
                    WEBVIEW_HTML_TIMEOUT_MS
                ).resolveUsingWebView(hashUrl, null, BROWSER_HEADERS, "GET") { req ->
                    if (!req.url.toString().contains("__hdf_ping")) return@resolveUsingWebView false
                    val deadline = System.currentTimeMillis() + 5_000
                    while (System.currentTimeMillis() < deadline &&
                        video.get() == null && loc.get() == null
                    ) {
                        Thread.sleep(100)
                    }
                    video.get() != null || loc.get() != null
                }
            }
            video.get() to loc.get()
        } catch (e: Exception) {
            Log.e(TAG, "resolveEmbedDirect hata: ${e.message}")
            null to null
        }
    }

    /**
     * Embed sayfasi dogrudan document olarak alinamiyor (CF 403). Ayni origin'de
     * iframe olarak yuklenince sayfa calisiyor: /video/embed/<id>/kn/ istegi donuyor
     * ve sayfa JS'i window.knAdres alanina HLS adresini yaziyor.
     *
     * WebView once hdfilmcehennemi.mobi kok sayfasinda aciliyor (cf_clearance),
     * sonra ayni origin'den iframe enjekte ediliyor. Sonuc window'a yazilir ve
     * sahte bir .css istegi tetiklenir; o istekte senkron dondurulur.
     */
    private fun buildEmbedScript(embedUrl: String): String {
        val q = org.json.JSONObject.quote(embedUrl)
        val ping = org.json.JSONObject.quote("https://hdfilmcehennemi.mobi/__hdf_ping.css")
        return "(function(){try{" +
            "if(window.__hdfData)return window.__hdfData;" +
            "if(!document.documentElement)return 'NODOC';" +
            "if(!window.__hdfHook){window.__hdfHook=1;" +
            "var ping=function(){try{var i=new Image();i.src=" + ping + "+'?x='+Date.now();" +
            "var p=document.body||document.documentElement;if(p)p.appendChild(i);}catch(e){}};" +
            "var fin=function(o){if(window.__hdfData)return;" +
            "try{window.__hdfData=JSON.stringify(o);}" +
            "catch(e){window.__hdfData='{\"u\":\"\"}';}ping();};" +
            "var create=function(){" +
            "if(window.__hdfF)return;window.__hdfF=1;" +
            "var el=document.createElement('iframe');el.id='__hdfFrame';el.src=" + q + ";" +
            "el.style.cssText='position:fixed;left:-99999px;top:0;width:80px;height:80px;border:0;';" +
            "window.__hdfEl=el;(document.body||document.documentElement).appendChild(el);" +
            "var n=0;" +
            "window.__hdfPoll=setInterval(function(){n++;" +
            "try{var e2=window.__hdfEl;" +
            "if(e2&&e2.parentNode===null){var p=document.body||document.documentElement;if(p)p.appendChild(e2);}" +
            "var w=e2&&e2.contentWindow;if(w){" +
            "var u=w.knAdres||'';var t=[];" +
            "try{var pl=w.player&&w.player.getPlaylist&&w.player.getPlaylist();" +
            "if(pl&&pl[0]){u=u||pl[0].file||'';" +
            "t=(pl[0].tracks||[]).map(function(x){return {u:x.file||'',l:x.label||''};});}}" +
            "catch(e){}" +
            "if(u&&u.indexOf('http')===0){clearInterval(window.__hdfPoll);fin({u:u,t:t});return;}" +
            "}}catch(e){}" +
            "if(n>100){clearInterval(window.__hdfPoll);fin({u:'',e:'timeout'});}" +
            "},150);};" +
            "if(document.readyState==='loading'){" +
            "document.addEventListener('DOMContentLoaded',create);setTimeout(create,3000);}" +
            "else create();}" +
            "return window.__hdfData||'WAIT';" +
            "}catch(e){return 'ERR:'+e}})()"
    }

    private fun decodeJsResult(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            org.json.JSONTokener(raw).nextValue() as? String
        }.getOrNull() ?: raw.trim('"')
    }

    private fun extractVideoUrlViaWebView(embedUrl: String): EmbedVideo? {
        val captured = java.util.concurrent.atomic.AtomicReference<EmbedVideo?>(null)
        return try {
            runBlocking {
                WebViewResolver(
                    Regex(".^"),
                    listOf(Regex("__hdf_ping")),
                    CHROME_MOBILE_UA,
                    false,
                    buildEmbedScript(embedUrl),
                    { raw ->
                        val decoded = decodeJsResult(raw)
                        when {
                            decoded.isNullOrBlank() || decoded == "WAIT" -> {}
                            decoded.startsWith("ERR") -> Log.d(TAG, "embed js: $decoded")
                            decoded.startsWith("{") -> {
                                val obj = runCatching { org.json.JSONObject(decoded) }.getOrNull()
                                val u = obj?.optString("u").orEmpty()
                                if (u.startsWith("http")) {
                                    val tracks = ArrayList<Pair<String, String>>()
                                    val arr = obj?.optJSONArray("t")
                                    if (arr != null) {
                                        for (i in 0 until arr.length()) {
                                            val o = arr.optJSONObject(i) ?: continue
                                            val fu = o.optString("u")
                                            if (fu.startsWith("http")) {
                                                tracks.add(fu to o.optString("l").ifBlank { "tr" })
                                            }
                                        }
                                    }
                                    captured.set(EmbedVideo(u, tracks))
                                } else {
                                    Log.d(TAG, "embed js: $decoded")
                                }
                            }
                            else -> Log.d(TAG, "embed js head=${decoded.take(120)}")
                        }
                    },
                    WEBVIEW_HTML_TIMEOUT_MS
                ).resolveUsingWebView(MOBI_ROOT, null, BROWSER_HEADERS, "GET") { req ->
                    val u = req.url.toString()
                    if (!u.contains("__hdf_ping")) return@resolveUsingWebView false
                    val deadline = System.currentTimeMillis() + 12_000
                    while (System.currentTimeMillis() < deadline && captured.get() == null) {
                        Thread.sleep(100)
                    }
                    captured.get() != null
                }
            }
            val video = captured.get()
            Log.d(TAG, "extractVideoUrlViaWebView: ${video?.url?.take(140) ?: "null"}")
            video
        } catch (e: Exception) {
            Log.e(TAG, "extractVideoUrlViaWebView hata: ${e.message}")
            null
        }
    }

    private fun runLegacyAssignDecode(page: String): String? {
        val decoded = decodePackers(page)
        for (assign in ASSIGN_REGEX.findAll(decoded)) {
            val fn = assign.groupValues[2]
            val chunkStr = assign.groupValues[3]
            val chunks = Regex("\"([^\"]+)\"").findAll(chunkStr).map { it.groupValues[1] }.toList()
                .map { it.replace("\\/", "/") }
            if (chunks.isEmpty()) continue
            val fnBody = extractFunctionBody(decoded, fn) ?: continue
            val videoUrl = runEmbedDecode(chunks, fnBody) ?: continue
            if (videoUrl.startsWith("http")) return videoUrl
        }
        return null
    }

    /** sources: [{file: VAR}] -> var VAR = fn("...".split("sep")) */
    private fun decodeSourcesUrl(html: String, hostname: String = ""): String? {
        val fileVar = Regex("""sources:\s*\[\{\s*file:\s*(\w+)""").find(html)?.groupValues?.get(1)
            ?: run { Log.d(TAG, "decode: sources bulunamadi"); return null }
        val call = Regex("""(?:var|let|const)?\s*${Regex.escape(fileVar)}\s*=\s*(\w+)\s*\(""").find(html)
            ?: run { Log.d(TAG, "decode: $fileVar atamasi bulunamadi"); return null }
        val fnName = call.groupValues[1]
        val rest = html.substring(call.range.last + 1)
        val arg = Regex("""^"([^"]*)"\s*\.split\(\s*['"]([^'"])['"]\s*\)""").find(rest)
            ?: run { Log.d(TAG, "decode: split argumani bulunamadi fn=$fnName"); return null }
        val parts = arg.groupValues[1].split(arg.groupValues[2]).map { it.replace("\\/", "/") }
        val body = extractFunctionBody(html, fnName)
            ?: run { Log.d(TAG, "decode: fn body bulunamadi fn=$fnName"); return null }
        // Hash'e eklenen dinamik DOM degeri: <i id="e28i" data-p59p7="...">
        val res = runCatching { decodeStage2(parts, body, hostname, html) }.getOrNull()
        Log.d(
            TAG,
            "decode: fn=$fnName parts=${parts.size} host=$hostname bodyLen=${body.length} " +
                "loc=${body.contains("location")} stname=${body.contains("stname")} res=${res?.take(80)}"
        )
        return res
    }

    /** Hash'e eklenen JS ifadesini (hostname / DOM attribute / tagName) degerlendirir. */
    private fun evalHashConcat(expr: String, hostname: String, doc: Document?): String {
        Regex("""getElementById\(\s*['"]([^'"]+)['"]\s*\)\.getAttribute\(\s*['"]([^'"]+)['"]\s*\)""")
            .find(expr)?.let { m ->
                return doc?.getElementById(m.groupValues[1])?.attr(m.groupValues[2]) ?: ""
            }
        if (Regex("""createElement\(\s*['"][^'"]*['"]\s*\)\.tagName""", RegexOption.IGNORE_CASE)
                .containsMatchIn(expr)
        ) return "DIV"
        if (expr.contains("hostname") || (expr.contains("location") && expr.contains("stname"))) {
            return hostname
        }
        return ""
    }

    private fun decodeStage2(
        parts0: List<String>,
        body: String,
        hostname: String = "",
        html: String = ""
    ): String? {
        val parts = parts0.toMutableList()
        val n = parts.size - 2
        if (n < 0) return null
        val de9 = 8 + (n % 5)
        val th5i = n % 7
        if (de9 !in parts.indices) return null
        val opStr = parts.removeAt(de9)
        if (th5i !in parts.indices) return null

        val pair = Regex("""var\s+(\w+)\s*=\s*\w+\.splice\([^)]+\)\s*\[0\]\s*,\s*(?:var\s+)?(\w+)\s*=\s*\w+\.splice""")
            .find(body)
        val opVar = pair?.groupValues?.get(1)
            ?: Regex("""var\s+(\w+)\s*=\s*\w+\.splice""").find(body)?.groupValues?.get(1)
            ?: return null
        val hashVar = pair?.groupValues?.get(2)
            ?: Regex(""",\s*(?:var\s+)?(\w+)\s*=\s*\w+\.splice""").find(body)?.groupValues?.get(1)
            ?: return null

        // Hash: parca + JS'teki "hashVar += ..." ifadeleri (hostname, DOM attr, tagName)
        var hashStr = parts.removeAt(th5i)
        val doc = runCatching { Jsoup.parse(html) }.getOrNull()
        val concat = Regex("""${Regex.escape(hashVar)}\s*\+=\s*([^;]+);""").findAll(body).toList()
        if (concat.isEmpty()) {
            if (body.contains("self.location")) hashStr += hostname
        } else {
            concat.forEach { m -> hashStr += evalHashConcat(m.groupValues[1], hostname, doc) }
        }
        Log.d(
            TAG,
            "stage2 opVar=$opVar hashVar=$hashVar opStr=$opStr parts=${parts.size} " +
                "concat=${concat.map { it.groupValues[1].take(45) }} hashLen=${hashStr.length}"
        )
        var data = parts.joinToString("")

        data class Check(val pos: Int, val vref: String, val thr: Int, val target: String, val expr: String)
        val checks = Regex("""if\s*\(\s*(\w+)\.length\s*>\s*(\d+)\s*\)\s*\{\s*(\w+)\s*=\s*([^;]+);?\s*\}""")
            .findAll(body).map {
                Check(
                    it.range.first,
                    it.groupValues[1],
                    it.groupValues[2].toIntOrNull() ?: 0,
                    it.groupValues[3],
                    it.groupValues[4].trim()
                )
            }.toList()
        val loopPos = Regex("""for\s*\(\s*\w+\s*=\s*${Regex.escape(opVar)}\.length\s*-\s*1""")
            .find(body)?.range?.first ?: body.length
        val dataVar = Regex("""var\s+(\w+)\s*=\s*\w+\.join\(\s*''\s*\)""")
            .find(body)?.groupValues?.get(1) ?: return null

        fun refLen(vref: String): Int = when (vref) {
            opVar -> opStr.length
            hashVar -> hashStr.length
            else -> 0
        }

        fun applyExpr(expr: String, cur: String): String? = when {
            expr.startsWith("atob") -> b64Binary(cur)
            expr.contains("reverse") -> cur.reversed()
            expr.contains("replace") && expr.contains("'0'") ->
                cur.map { if (it.isLetter()) '0' else it }.joinToString("")
            else -> null
        }

        for (c in checks.sortedBy { it.pos }) {
            if (c.pos >= loopPos || c.target != dataVar) continue
            if (refLen(c.vref) > c.thr) {
                data = applyExpr(c.expr, data) ?: continue
            }
        }

        var h = 0
        var x = 0
        for (i in hashStr.indices) {
            val e = hashStr[i].code
            h = (h * 37 + e) % 241
            x = (x + ((e shl 1) xor i)) and 255
        }
        val xorSeed = (h * 3 + x) % 256
        val xorStep = (x % 11) + 5
        var fy = ((x * 251 + h) % 65519) + 1

        for (i in opStr.length - 1 downTo 0) {
            when (val ch = opStr[i]) {
                '7' -> data = b64Binary(data) ?: return null
                '3' -> data = data.reversed()
                else -> {
                    val shift = (26 - ((ch.code - 96) % 26)) % 26
                    data = rotLetters(data, shift)
                }
            }
        }

        for (c in checks.sortedBy { it.pos }) {
            if (c.pos <= loopPos || c.target != dataVar) continue
            val ref = refLen(c.vref).takeIf { it > 0 } ?: data.length
            if (ref > c.thr) {
                data = applyExpr(c.expr, data) ?: continue
            }
        }

        val len = data.length
        val tbl = IntArray(len)
        for (b in len - 1 downTo 1) {
            fy = (fy * 97 + 41) % 65519
            tbl[b] = fy % (b + 1)
        }
        val arr = data.toCharArray()
        for (b in 1 until len) {
            val j = tbl[b]
            val t = arr[b]; arr[b] = arr[j]; arr[j] = t
        }
        data = String(arr)

        val sb = StringBuilder(data.length)
        var acc = xorSeed
        for (ch in data) {
            val e = ch.code
            acc = (acc * 5 + xorStep) % 256
            sb.append((e xor acc).toChar())
            acc = (acc + e) % 256
        }
        val out = sb.toString()
        Log.d(TAG, "stage2 out=${out.take(80)}")
        return out.takeIf { it.startsWith("http") }
    }

    private fun b64Binary(s: String): String? {
        val clean = s.replace('-', '+').replace('_', '/')
        val pad = (4 - clean.length % 4) % 4
        return runCatching {
            String(Base64.decode(clean + "=".repeat(pad), Base64.DEFAULT), Charsets.ISO_8859_1)
        }.getOrNull()
    }

    // ---- Subtitle extraction ----

    private suspend fun parseEmbedSubtitles(html: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit) {
        val seen = HashSet<String>()
        Regex(""""file"\s*:\s*"([^"]+\.vtt[^"]*)"[^}]*?"label"\s*:\s*"([^"]+)"""").findAll(html).forEach { m ->
            val rawUrl = m.groupValues[1]
            val lang = m.groupValues[2]
            val url = rawUrl.replace("\\/", "/").replace("\\u0026", "&").replace("\\", "")
            if (url.startsWith("http") && seen.add(url)) {
                subtitleCallback.invoke(
                    newSubtitleFile(lang = lang, url = url) {
                        headers = mapOf("Referer" to referer)
                    }
                )
            }
        }
    }

    private suspend fun parseM3u8Subtitles(m3u8Url: String, referer: String, subtitleCallback: (SubtitleFile) -> Unit) {
        val body = runCatching {
            app.get(m3u8Url, referer = referer, interceptor = interceptor, timeout = REQUEST_TIMEOUT_S).text
        }.getOrNull() ?: return
        Regex("""#EXT-X-MEDIA:TYPE=SUBTITLES[^#]*?URI="([^"]+)"[^#]*?LANGUAGE="([^"]+)"""").findAll(body).forEach { m ->
            val lang = m.groupValues[2]
            val rawUri = m.groupValues[1]
            val url = if (rawUri.startsWith("http")) rawUri
            else fixUrl("${m3u8Url.substringBeforeLast("/")}/$rawUri")
            subtitleCallback.invoke(
                newSubtitleFile(lang = lang, url = url) {
                    headers = mapOf("Referer" to referer)
                }
            )
        }
    }

    // ---- Embed (rapidrame) JS decoding ----

    private fun extractFunctionBody(js: String, fn: String): String? {
        val m = Regex(
            """(?:function\s+${Regex.escape(fn)}\s*\(|""" +
                """(?:var|let|const)\s+${Regex.escape(fn)}\s*=\s*function\s*\(|""" +
                """${Regex.escape(fn)}\s*=\s*function\s*\()"""
        ).find(js) ?: return null
        val openIdx = js.indexOf('{', m.range.last)
        if (openIdx < 0) return null
        var depth = 0
        var closeIdx = -1
        for (j in openIdx until js.length) {
            when (js[j]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) { closeIdx = j; break }
                }
            }
        }
        if (closeIdx == -1) return null
        return js.substring(openIdx, closeIdx + 1)
    }

    private fun runEmbedDecode(chunks: List<String>, fnBody: String): String? {
        var data = chunks.joinToString("").replace("\\/", "/").toByteArray(Charsets.ISO_8859_1)
        var pos = 0
        while (true) {
            val loopIdx = Regex("""for\s*\(\s*let\s*i""").find(fnBody, pos)?.range?.first ?: -1

            data class Op(val idx: Int, val kind: Int)

            val candidates = mutableListOf<Op>()
            listOf("atob(", "reverse(", "replace(/[a-zA-Z]/g").forEachIndexed { kindIdx, tok ->
                val i = fnBody.indexOf(tok, pos)
                if (i >= 0) candidates.add(Op(i, kindIdx))
            }
            if (candidates.isEmpty()) break
            val op = candidates.minByOrNull { it.idx } ?: break
            if (loopIdx >= 0 && op.idx > loopIdx) break
            pos = op.idx + 1

            when (op.kind) {
                0 -> data = b64(data) ?: return null
                1 -> data = data.reversedArray()
                else -> {
                    val shift = Regex("""base\s*\+\s*(\d+)\s*\)\s*%\s*26""").find(fnBody, pos - 1)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    data = rotLetters(String(data, Charsets.ISO_8859_1), shift).toByteArray(Charsets.ISO_8859_1)
                }
            }
        }

        val out = StringBuilder()
        if (fnBody.contains("^") && fnBody.contains("acc")) {
            val seed = Regex("""acc\s*=\s*(\d+)""").find(fnBody)?.groupValues?.get(1)?.toIntOrNull() ?: 109
            val step = Regex("""acc\s*=\s*\(\s*acc\s*\+\s*(\d+)\s*\)""").find(fnBody)?.groupValues?.get(1)?.toIntOrNull() ?: 9
            var acc = seed
            for (b0 in data) {
                val byte = b0.toInt() and 0xFF
                acc = (acc + step) % 256
                val plain = byte xor acc
                acc = (acc + byte) % 256
                out.append(plain.toChar())
            }
        } else {
            val seed = Regex("""(\d+)\s*%\s*\(\s*i""").find(fnBody)?.groupValues?.get(1)?.toIntOrNull() ?: 987647084
            val addend = Regex("""\(\s*i\s*\+\s*(\d+)\s*\)""").find(fnBody)?.groupValues?.get(1)?.toIntOrNull() ?: 18
            for (i in data.indices) {
                val delta = seed % (i + addend)
                val x = (data[i].toInt() and 0xFF) - delta
                out.append((((x % 256) + 256) % 256).toChar())
            }
        }
        return out.toString()
    }

    private fun b64(bytes: ByteArray): ByteArray? {
        val pad = (4 - (bytes.size % 4)) % 4
        val padded = if (pad == 0) bytes else bytes + ByteArray(pad) { '='.code.toByte() }
        return runCatching { Base64.decode(padded, Base64.DEFAULT) }.getOrNull()
    }

    private fun rotLetters(s: String, shift: Int): String {
        val sb = StringBuilder()
        for (c in s) {
            when {
                c in 'a'..'z' -> sb.append(((c.code - 'a'.code + shift).mod(26) + 'a'.code).toChar())
                c in 'A'..'Z' -> sb.append(((c.code - 'A'.code + shift).mod(26) + 'A'.code).toChar())
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun decodePackers(html: String): String {
        var out = html
        while (true) {
            val start = PACKER_START.find(out) ?: return out
            val startIdx = start.range.first
            var depth = 0
            var endIdx = -1
            for (j in startIdx until out.length) {
                when (out[j]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) { endIdx = j; break }
                    }
                }
            }
            if (endIdx == -1) return out
            val seg = out.substring(startIdx, endIdx + 1)
            val m = PACKER_ARGS.find(seg) ?: return out
            val p = m.groupValues[1]
            val a = m.groupValues[2].toInt()
            val keys = m.groupValues[4].split("|")
            val tokenToKey = HashMap<String, String>()
            for (idx in keys.indices) {
                tokenToKey[packerToken(idx, a)] = keys[idx]
            }
            var body = p
            for (idx in keys.size - 1 downTo 0) {
                val tok = packerToken(idx, a)
                val repl = tokenToKey[tok] ?: tok
                if (repl != tok && repl.isNotEmpty()) {
                    body = body.replace(Regex("\\b" + Regex.escape(tok) + "\\b"), repl)
                }
            }
            out = out.substring(0, startIdx) + body + out.substring(endIdx + 1)
        }
    }

    private fun packerToken(n: Int, a: Int): String {
        val prefix = if (n >= a) packerToken(n / a, a) else ""
        val r = n % a
        val last = if (r > 35) (r + 29).toChar().toString()
        else "0123456789abcdefghijklmnopqrstuvwxyz"[r].toString()
        return prefix + last
    }

    companion object {
        private const val TAG = "FilmHdCehennemiV2"

        private const val POSTER_SELECTOR = "a.poster[data-token], div.poster[data-token]"

        // Embed iframe'i hdfilmcehennemi.mobi host'unda. O host dogrudan document
        // (top-level) navigasyonunu Cloudflare ile 403'te engelliyor; ayni origin'de
        // iframe olarak yuklenince sayfa calisiyor ve /kn/ istegi HLS kaynagini veriyor.
        // WebView'i once bu kok sayfada aciyoruz (cf_clearance burada olusuyor),
        // sonra ayni origin'den iframe'i enjekte ediyoruz.
        private const val MOBI_ROOT = "https://hdfilmcehennemi.mobi/"

        // Embed sayfasindaki knF hash'inin sabit tuzu; HTML'den okunamazsa kullanilir.
        private const val KN_SALT = "1849e9f22fa6a302"

        // Her istek cloudflare ile kisitlanirken kisa timeout: takilma durumunda
        // CloudStream'in 120sn'lik istek basina zaman asimina girmeden donulur.
        // WebView HTML fallback'i de bu sure icinde bitmeli.
        private const val REQUEST_TIMEOUT_S = 45L

        // WebView HTML yakalama: sayfa ~2-5sn'de yukleniyor, 20sn ust sinir.
        private const val WEBVIEW_HTML_TIMEOUT_MS = 20_000L

        // sec-ch-ua* bilincli olarak gonderilmez: WebView'in gercek (Android/Chromium 109)
        // client-hint degerleri UA ile tutarli kalsin.
        private val BROWSER_HEADERS = mapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
            "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
            "X-Requested-With" to "XMLHttpRequest",
            "Upgrade-Insecure-Requests" to "1",
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "none",
            "Sec-Fetch-User" to "?1"
        )

        // "; wv" icermeyen duz Chrome Desktop UA - site WebView'i "uygulama" diye eleyebiliyor.
        // WebView'in gercek client-hint'lari (sec-ch-ua: Chromium/109, platform: Android)
        // ile TUTARLI olmali; UA Windows/131 iken site "Uygulama desteklenmiyor" diyor.
        private const val CHROME_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/109.0.5414.123 Mobile Safari/537.36"

        private const val CHALLENGE_PEEK_LIMIT = 64 * 1024L

        private val PACKER_START = Regex("""eval\(function\(p,a,c,k,e,d\)\{""")
        private val PACKER_ARGS = Regex(
            """\('(.+)',(\d+),(\d+),'(.+)'\.split\('\|'\),\s*0,\s*\{\}\)\)""",
            RegexOption.DOT_MATCHES_ALL
        )
        private val ASSIGN_REGEX = Regex(
            """var\s+(\w+)\s*=\s*(\w+)\s*\(\s*\[([^\]]*)\]"""
        )
    }
}
