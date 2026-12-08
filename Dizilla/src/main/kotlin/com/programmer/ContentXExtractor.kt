// ! Bu araç @programmer tarafından.

package com.programmer

import android.util.Log
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.security.MessageDigest

open class ContentX : ExtractorApi() {
    override val name            = "ContentX"
    override val mainUrl         = "https://contentx.me"
    override val requiresReferer = true

    private val mapper by lazy {
        ObjectMapper().registerModule(KotlinModule.Builder().build()).apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }
    }

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val extRef   = referer ?: ""
        Log.d("Kekik_${this.name}", "url » $url")

        val iSource  = app.get(
            url,
            referer = extRef,
            headers = mapOf("User-Agent" to USER_AGENT)
        ).text

        // Yeni "NP" oynatıcı (four.pichive.online): window.NP_CONFIG = {...}
        if (parseNpConfig(iSource, subtitleCallback, callback)) return

        val iExtract = Regex("""window\.openPlayer\('([^']+)'""").find(iSource)?.groups?.get(1)?.value ?: run {
            Log.e("Kekik_${this.name}", "openPlayer ID not found")
            return
        }

        val subUrls = mutableSetOf<String>()

        fun parseSubLang(s: String): String = s
            .replace("\\u0131", "ı").replace("\\u0130", "İ")
            .replace("\\u00fc", "ü").replace("\\u00e7", "ç")
            .replace("\\u011f", "ğ").replace("\\u015f", "ş")
            .replace("\\u00f6", "ö").replace("\\u00f6", "ö")

        suspend fun addSubtitle(subUrl: String, subLang: String) {
            val cleanUrl = subUrl.replace("\\/", "/").replace("\\", "")
            if (cleanUrl in subUrls) return
            if (Regex("""\.m3u8|\.php""").containsMatchIn(cleanUrl)) {
                Log.d("Kekik_${this.name}", "Skipping non-subtitle (video URL): $subLang → $cleanUrl")
                return
            }
            if (Regex("""\d{3,4}p""").containsMatchIn(subLang)) {
                Log.d("Kekik_${this.name}", "Skipping non-subtitle (quality label): $subLang → $cleanUrl")
                return
            }
            subUrls.add(cleanUrl)
            Log.d("Kekik_${this.name}", "Subtitle added: $subLang → $cleanUrl")
            subtitleCallback.invoke(
                newSubtitleFile(
                    lang = parseSubLang(subLang),
                    url = fixUrl(cleanUrl)
                ) {
                    headers = mapOf(
                        "Referer" to url,
                        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                    )
                }
            )
        }

        suspend fun makeLink(linkName: String, videoUrl: String, quality: Int = Qualities.Unknown.value) {
            val cleanUrl = videoUrl.replace("\\/", "/").replace("\\", "")
            val m3uUrl = cleanUrl.replace("m.php", "master.m3u8")
            Log.d("Kekik_${this.name}", "Link: $linkName → $m3uUrl")
            callback.invoke(
                newExtractorLink(
                    source  = this.name,
                    name    = linkName,
                    url     = m3uUrl,
                    type    = ExtractorLinkType.M3U8
                ) {
                    this.referer = url
                    this.quality = quality
                }
            )
        }

        suspend fun extractSource(file: String, title: String) {
            val isDub = title.contains("dub", ignoreCase = true) || title.contains("dublaj", ignoreCase = true)
            val isSub = title.contains("alt", ignoreCase = true) || title.contains("sub", ignoreCase = true) || title.contains("orijinal", ignoreCase = true) || title.contains("original", ignoreCase = true)
            val sourceName = when {
                isDub -> "${this.name} - Türkçe Dublaj"
                isSub -> "${this.name} - Altyazılı"
                else -> title
            }
            val quality = Regex("""(\d{3,4})[pP]""").find(title)?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
            Log.d("Kekik_${this.name}", "JSON source: $sourceName → $file")
            makeLink(sourceName, file, quality)
        }

        // Subtitles from iframe page (matching DiziPal's approach)
        for (match in Regex(""""file":"((?:\\\\\"|[^"])+)","label":"((?:\\\\\"|[^"])+)"""").findAll(iSource)) {
            addSubtitle(match.groupValues[1], match.groupValues[2])
        }
        val tracksMatch = Regex("""tracks\s*:\s*\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL).find(iSource)
        if (tracksMatch != null) {
            val tracksBlock = tracksMatch.groupValues[1]
            for (match in Regex("""file\s*:\s*["']([^"']+)[^}]*?label\s*:\s*["']([^"']+)""").findAll(tracksBlock)) {
                addSubtitle(match.groupValues[1], match.groupValues[2])
            }
        }

        val vidSource  = app.get(
            "${mainUrl}/source2.php?v=${iExtract}",
            referer = extRef,
            headers = mapOf("User-Agent" to USER_AGENT)
        ).text
        Log.d("Kekik_${this.name}", "source2.php response length: ${vidSource.length}")

        var linksCreated = false

        // Try JSON parsing first
        try {
            val json = mapper.readTree(vidSource)
            Log.d("Kekik_${this.name}", "JSON keys: ${json.fieldNames().asSequence().joinToString()}")

            // Try playlist array (multiple sources)
            val playlist = json.get("playlist")
            if (playlist != null && playlist.isArray) {
                for (i in 0 until playlist.size()) {
                    val item = playlist.get(i)
                    // playlist[i].sources[j]
                    val sources = item.get("sources")
                    if (sources != null && sources.isArray) {
                        for (j in 0 until sources.size()) {
                            val s = sources.get(j)
                            val file = s.get("file")?.asText() ?: continue
                            val title = s.get("title")?.asText() ?: s.get("label")?.asText() ?: this.name
                            extractSource(file, title)
                            linksCreated = true
                        }
                    }
                    // playlist[i].file (flat)
                    val flatFile = item.get("file")?.asText()
                    if (flatFile != null) {
                        val title = item.get("title")?.asText() ?: item.get("label")?.asText() ?: this.name
                        extractSource(flatFile, title)
                        linksCreated = true
                    }
                }
            } else {
                Log.d("Kekik_${this.name}", "JSON has no playlist")
            }

            // Try top-level sources array
            if (!linksCreated) {
                val topSources = json.get("sources")
                if (topSources != null && topSources.isArray) {
                    for (i in 0 until topSources.size()) {
                        val s = topSources.get(i)
                        val file = s.get("file")?.asText() ?: continue
                        val title = s.get("title")?.asText() ?: s.get("label")?.asText() ?: this.name
                        extractSource(file, title)
                        linksCreated = true
                    }
                }
            }

            // Try top-level file (single source)
            if (!linksCreated) {
                val topFile = json.get("file")?.asText()
                if (topFile != null) {
                    val title = json.get("title")?.asText() ?: json.get("label")?.asText() ?: this.name
                    extractSource(topFile, title)
                    linksCreated = true
                }
            }

            // Try root-level array
            if (!linksCreated && json.isArray) {
                for (i in 0 until json.size()) {
                    val item = json.get(i)
                    val file = item.get("file")?.asText() ?: continue
                    val title = item.get("title")?.asText() ?: item.get("label")?.asText() ?: this.name
                    extractSource(file, title)
                    linksCreated = true
                }
            }

            // Tracks (subtitles)
            val tracks = json.get("tracks")
            if (tracks != null && tracks.isArray) {
                for (i in 0 until tracks.size()) {
                    val track = tracks.get(i)
                    val file = track.get("file")?.asText()
                    val label = track.get("label")?.asText()
                    if (file != null && label != null) {
                        Log.d("Kekik_${this.name}", "JSON track subtitle: $label → $file")
                        addSubtitle(file, label)
                    }
                }
            } else {
                Log.d("Kekik_${this.name}", "JSON has no tracks")
            }

            // Also check subtitle (top-level key)
            val subFile = json.get("subtitle")?.asText()
            val subLabel = json.get("sublang")?.asText() ?: json.get("language")?.asText()
            if (subFile != null && subLabel != null) {
                Log.d("Kekik_${this.name}", "JSON top-level subtitle: $subLabel → $subFile")
                addSubtitle(subFile, subLabel)
            }
        } catch (e: Exception) {
            Log.e("Kekik_${this.name}", "JSON parse error: ${e.message}")
        }

        // Always try regex subtitle extraction from source2.php
        for (match in Regex(""""file"\s*:\s*"([^"]+)"[^}]*"label"\s*:\s*"([^"]+)"""").findAll(vidSource)) {
            addSubtitle(match.groupValues[1], match.groupValues[2])
        }

        if (!linksCreated) {
            Log.d("Kekik_${this.name}", "JSON produced no links, using regex fallback")
            for (match in Regex("""file":"([^"]+)""").findAll(vidSource)) {
                val fileUrl = match.groupValues[1]
                if (fileUrl.contains(".m3u8") || fileUrl.contains("m3u8") || fileUrl.contains(".php")) {
                    makeLink(this.name, fileUrl)
                    linksCreated = true
                }
            }
            if (!linksCreated) {
                val fallbackMatch = Regex("""file":"([^"]+)""").find(vidSource)
                if (fallbackMatch != null) {
                    makeLink(this.name, fallbackMatch.groupValues[1])
                }
            }
        }

        // Try to extract subtitles from HLS master playlist
        if (subUrls.isEmpty()) {
            try {
                val m3uUrls = mutableSetOf<String>()
                // source2.php has m.php URLs, not .m3u8 — convert m.php to master.m3u8
                for (match in Regex("""https?://[^"'\s,}]+\.php[^"'\s,}]*""").findAll(vidSource)) {
                    m3uUrls.add(match.value.replace("\\/", "/").replace("\\", "").replace("m.php", "master.m3u8"))
                }
                for (match in Regex("""https?://[^"'\s,}]+\.m3u8[^"'\s,}]*""").findAll(vidSource)) {
                    m3uUrls.add(match.value.replace("\\/", "/").replace("\\", ""))
                }
                for (m3uUrl in m3uUrls) {
                    Log.d("Kekik_${this.name}", "Fetching M3U8 for subs: $m3uUrl")
                    val m3uBody = try {
                        app.get(m3uUrl, referer = extRef, headers = mapOf("User-Agent" to USER_AGENT)).text
                    } catch (e: Exception) { continue }
                    for (subMatch in Regex("""#EXT-X-MEDIA:TYPE=SUBTITLES[^#]*?URI="([^"]+)"[^#]*?LANGUAGE="([^"]+)"""").findAll(m3uBody)) {
                        val subUri = subMatch.groupValues[1]
                        val subLang = subMatch.groupValues[2]
                        val subFullUrl = if (subUri.startsWith("http")) subUri else
                            "${m3uUrl.substringBeforeLast("/")}/$subUri"
                        Log.d("Kekik_${this.name}", "M3U8 subtitle: $subLang → $subFullUrl")
                        addSubtitle(subFullUrl, subLang)
                    }
                }
            } catch (e: Exception) {
                Log.d("Kekik_${this.name}", "M3U8 subtitle extraction error: ${e.message}")
            }
        }
    }

    /**
     * four.pichive.online yeni oynatıcısı: iframe sayfasında window.NP_CONFIG = {...} gelir.
     * sources[].master (nm.php) ve subtitles[].url (nsub.php) yalnızca kendi origin'inden
     * gelen Referer ile cevap verir. Ayrıca window.NP_GATE proof-of-work token'ı "&p=" olarak
     * eklenmezse sunucu 404 döner.
     */
    private suspend fun parseNpConfig(
        iSource: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val marker = iSource.indexOf("window.NP_CONFIG")
        if (marker < 0) return false
        val brace = iSource.indexOf('{', marker)
        if (brace < 0) return false

        val config = runCatching { mapper.readTree(iSource.substring(brace)) }.getOrNull() ?: return false
        var created = false

        // NP gate: her master/altyazı URL'sine "&p=<token>" eklenmeli, yoksa sunucu 404 döner
        val gateNode = config.get("gate")
        val gateN = gateNode?.get("n")?.asText()?.trim()?.takeIf { it.isNotEmpty() }
        val gateB = gateNode?.get("b")?.asInt(12) ?: 12
        val gateToken = gateN?.let { computeGateToken(iSource, it, gateB) }
        val gateSuffix = if (gateToken != null) "&p=$gateToken" else ""
        Log.d("Kekik_${this.name}", "NP gate: n=$gateN b=$gateB token=$gateToken")

        val sources = config.get("sources")
        if (sources != null && sources.isArray) {
            for (node in sources) {
                val master = node.get("master")?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val playUrl = master + gateSuffix
                val title = node.get("title")?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: this.name
                val referer = originOf(playUrl)
                val quality = Regex("""(\d{3,4})[pP]""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
                Log.d("Kekik_${this.name}", "NP master: $title → $playUrl (referer $referer)")
                callback.invoke(
                    newExtractorLink(
                        source  = this.name,
                        name    = "${this.name} - $title",
                        url     = playUrl,
                        type    = ExtractorLinkType.M3U8
                    ) {
                        this.referer = referer
                        this.quality = quality
                        this.headers = mapOf(
                            "User-Agent" to USER_AGENT,
                            "Referer" to referer
                        )
                    }
                )
                created = true
            }
        }

        val subtitles = config.get("subtitles")
        if (subtitles != null && subtitles.isArray) {
            for (node in subtitles) {
                val subUrl = node.get("url")?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val playSubUrl = subUrl + gateSuffix
                val lang = node.get("lang")?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: "tr"
                val label = node.get("label")?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: lang
                Log.d("Kekik_${this.name}", "NP altyazı: $label → $playSubUrl")
                subtitleCallback.invoke(
                    newSubtitleFile(
                        lang = label,
                        url  = playSubUrl
                    ) {
                        headers = mapOf(
                            "Referer" to originOf(playSubUrl),
                            "User-Agent" to USER_AGENT
                        )
                    }
                )
            }
        }

        Log.d("Kekik_${this.name}", "NP oynatıcı: link=${if (created) "var" else "yok"}")
        return created
    }

    private fun originOf(url: String): String {
        val host = Regex("""^https?://([^/]+)""").find(url)?.groupValues?.getOrNull(1) ?: return ""
        return "https://$host/"
    }

    private fun sha256Words(input: String): IntArray {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return IntArray(8) { i ->
            val o = i * 4
            ((digest[o].toInt() and 0xff) shl 24) or
                    ((digest[o + 1].toInt() and 0xff) shl 16) or
                    ((digest[o + 2].toInt() and 0xff) shl 8) or
                    (digest[o + 3].toInt() and 0xff)
        }
    }

    private fun splitConcat(expr: String): List<String> {
        val parts = mutableListOf<String>()
        val sb = StringBuilder()
        var quote: Char? = null
        for (c in expr) {
            when {
                quote != null -> {
                    sb.append(c)
                    if (c == quote) quote = null
                }
                c == '\'' || c == '"' -> {
                    quote = c
                    sb.append(c)
                }
                c == '+' -> {
                    parts.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(c)
            }
        }
        parts.add(sb.toString())
        return parts.map { it.trim() }
    }

    private fun buildGateInput(
        parts: List<String>,
        tokenVar: String,
        token: String,
        paramVar: String,
        paramValue: String,
        saltVar: String,
        salt: String
    ): String? {
        val out = StringBuilder()
        for (p in parts) {
            when {
                p.length >= 2 && ((p.startsWith("'") && p.endsWith("'")) ||
                        (p.startsWith("\"") && p.endsWith("\""))) ->
                    out.append(p.substring(1, p.length - 1))
                p == tokenVar -> out.append(token)
                p == paramVar -> out.append(paramValue)
                p == saltVar -> out.append(salt)
                else -> return null
            }
        }
        return out.toString()
    }

    private fun gateIterations(bits: Int): Int {
        return minOf(MAX_GATE_ITERATIONS, (1L shl minOf(bits + 8, 30)).toInt())
    }

    // window.NP_GATE(gateN, ee) fonksiyonunu iframe HTML'inden çözüp token üretir
    private fun npGateToken(pageSource: String, gateN: String): String? {
        val start = pageSource.indexOf("NP_GATE")
        if (start < 0) return null
        val body = pageSource.substring(start)

        val saltMatch = GATE_SALT_REGEX.find(body) ?: return null
        val saltVar = saltMatch.groupValues[1]
        val salt = saltMatch.groupValues[2]
            .split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .map { it.toChar() }
            .joinToString("")

        val tokenMatch = GATE_TOKEN_REGEX.find(body) ?: return null
        val tokenVar = tokenMatch.groupValues[1]
        val base = tokenMatch.groupValues[2].toIntOrNull() ?: return null
        if (base !in 2..36) return null

        val condMatch = GATE_COND_REGEX.find(body) ?: return null
        val expr = condMatch.groupValues[1]
        val wordIndex = condMatch.groupValues[2].toIntOrNull() ?: return null
        val op = condMatch.groupValues[3]
        val opValue = condMatch.groupValues[4].toIntOrNull() ?: return null

        val paramMatch = GATE_PARAM_REGEX.find(body) ?: return null
        val paramVar = paramMatch.groupValues[1]

        val parts = splitConcat(expr)

        val isAnd = op == "&"
        val shift = opValue % 32
        val bits = if (isAnd) Integer.bitCount(opValue) else if (shift == 0) 32 else 32 - shift
        val cap = gateIterations(bits)

        for (n in 0 until cap) {
            val token = if (base == 10) n.toString() else Integer.toString(n, base)
            val input = buildGateInput(parts, tokenVar, token, paramVar, gateN, saltVar, salt)
                ?: return null
            val words = sha256Words(input)
            if (wordIndex !in words.indices) return null
            val unsigned = words[wordIndex].toLong() and 0xFFFFFFFFL
            val ok = if (isAnd) {
                (unsigned and opValue.toLong()) == 0L
            } else if (shift == 0) {
                unsigned == 0L
            } else {
                (unsigned shr shift) == 0L
            }
            if (ok) return token
        }
        return null
    }

    // np.js: NP_GATE yoksa fallback → ee(gateN + ":" + n)[0] >>> (32-b) === 0
    private fun fallbackGateToken(gateN: String, gateB: Int): String? {
        val b = gateB.coerceIn(0, 32)
        val shift = (32 - b) % 32
        val bits = if (shift == 0) 32 else 32 - shift
        val cap = gateIterations(bits)
        for (n in 0 until cap) {
            val unsigned = sha256Words("$gateN:$n")[0].toLong() and 0xFFFFFFFFL
            val ok = if (shift == 0) unsigned == 0L else (unsigned shr shift) == 0L
            if (ok) return n.toString()
        }
        return null
    }

    private fun computeGateToken(pageSource: String, gateN: String, gateB: Int): String? {
        val token = runCatching { npGateToken(pageSource, gateN) }.getOrNull()
        if (token != null) return token
        return runCatching { fallbackGateToken(gateN, gateB) }.getOrNull()
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val MAX_GATE_ITERATIONS = 100_000_000
        private val GATE_SALT_REGEX =
            Regex("""var\s+(\w+)\s*=\s*String\.fromCharCode\(([0-9,\s]+)\)""")
        private val GATE_TOKEN_REGEX =
            Regex("""var\s+(\w+)\s*=\s*\w+\.toString\((\d+)\)""")
        private val GATE_COND_REGEX =
            Regex("""\(\s*\w+\s*\(([^()]*)\)\s*\[\s*(\d+)\s*\]\s*(&|>>>)\s*(\d+)\s*\)\s*===\s*0""")
        private val GATE_PARAM_REGEX =
            Regex("""NP_GATE\s*=\s*function\s*\(\s*(\w+)""")
    }
}
