package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class NepuProvider : MainAPI() {

    override var mainUrl = "https://nepu.io"
    override var name = "Nepu"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "popular" to "Popular",
        "newest" to "Latest",
    )

    // Solves the Cloudflare check when the site asks for it
    private val cfKiller = CloudflareKiller()

    // Short note about the last video search, shown in the app when nothing is found
    @Volatile
    private var lastDebug = ""

    private val refererHeaders: Map<String, String>
        get() = mapOf("Referer" to "$mainUrl/")

    private val proxy by lazy {
        NepuLocalProxy(
            app.baseClient.newBuilder().addInterceptor(cfKiller).build(),
            mainUrl,
            USER_AGENT,
        ) { getBestCookie() }
    }

    private fun getBestCookie(): String = try {
        val cm = CookieManager.getInstance()
        cm.getCookie(mainUrl) ?: cm.getCookie("$mainUrl/") ?: ""
    } catch (_: Exception) {
        ""
    }

    // Makes a relative link into a full link
    private fun absUrl(url: String): String {
        val u = url.trim()
        return when {
            u.isEmpty() -> ""
            u.startsWith("http") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> mainUrl + u
            else -> "$mainUrl/$u"
        }
    }

    // ============================== Lists ==============================

    private fun Element.extractImageUrl(): String {
        val imageElements = select("[data-src], [data-lazy-src], [src]")
        for (el in imageElements) {
            val src = el.attr("data-src")
                .ifEmpty { el.attr("data-lazy-src") }
                .ifEmpty { el.attr("src") }
            if (src.isNotEmpty() && !src.contains("sprite.svg") && !src.endsWith(".js") && !src.endsWith(".css")) {
                return src
            }
        }
        val styleElement = selectFirst("[style*='url(']")
        if (styleElement != null) {
            val style = styleElement.attr("style")
            val url = Regex("""url\(\s*['"]?([^'")\s>]+)""").find(style)?.groupValues?.get(1)
            if (!url.isNullOrBlank()) {
                return url.replace("&quot;", "").replace(" ", "%20").trim()
            }
        }
        return ""
    }

    private fun toSearchResult(element: Element): SearchResponse? {
        val link = if (element.tagName() == "a") element else element.selectFirst("a") ?: element
        val href = link.attr("href").takeIf { it.isNotBlank() } ?: return null
        val title = element.selectFirst(".list-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: element.selectFirst(".jws-post-title, h2, h3, .title, .name")?.text()?.takeIf { it.isNotBlank() }
            ?: element.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: link.attr("title").takeIf { it.isNotBlank() }
            ?: return null
        val url = absUrl(href)
        val poster = element.extractImageUrl().takeIf { it.isNotBlank() }?.let { absUrl(it) }
        return if (url.contains("/movie/")) {
            newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
        }
    }

    private fun parseItems(doc: org.jsoup.nodes.Document): List<SearchResponse> =
        doc.select(".list-movie, .list-episode").mapNotNull { toSearchResult(it) }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val filter = if (request.data == "newest") """{"sorting":"newest"}""" else "null"
        val doc = app.get(
            "$mainUrl/discovery",
            params = mapOf("filter" to filter, "page" to page.toString()),
            headers = refererHeaders,
            interceptor = cfKiller,
        ).document
        return newHomePageResponse(request.name, parseItems(doc))
    }

    // ============================== Search ==============================

    override suspend fun search(query: String): List<SearchResponse>? {
        val home = app.get(mainUrl, headers = refererHeaders, interceptor = cfKiller)
        val token = home.document.selectFirst("input[name=_TOKEN]")?.attr("value") ?: return null
        val res = app.post(
            "$mainUrl/search",
            data = mapOf("_TOKEN" to token, "_ACTION" to "search", "q" to query),
            headers = mapOf("Origin" to mainUrl, "Referer" to "$mainUrl/"),
            cookies = home.cookies,
            interceptor = cfKiller,
        )
        return parseItems(res.document)
            .sortedByDescending { diceCoefficient(it.name.lowercase(), query.lowercase()) }
    }

    // ============================== Details ==============================

    private fun isEpisodeHref(href: String): Boolean =
        href.contains("/episode/") || href.contains("/serie/") || href.contains("/show/") || href.contains("/movie/")

    private fun parseEpisodeNumber(text: String): Int? =
        Regex("""(?i)(?:Episode|Ep|E|Vol|Temporada)\.?\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()

    override suspend fun load(url: String): LoadResponse? {
        val doc = org.jsoup.Jsoup.parse(app.get(url, headers = refererHeaders, interceptor = cfKiller).text, url)

        val sheader = doc.selectFirst("div.sheader, div.detail-content, .detail-header, .app-section")
        val title = sheader?.selectFirst("div.data > h1, div.caption h1, h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1.title, .entry-title, .m-title, .jws-post-title, h1")?.text()?.takeIf { it.isNotBlank() }
            ?: return null

        val descEl = doc.selectFirst("div#info p, .description, .entry-content p, .storyline, #edit-2, div.detail div.text, meta[name='description'], meta[property='og:description']")
        val description: String? = if (descEl == null) {
            null
        } else if (descEl.tagName() == "meta") {
            descEl.attr("content")
        } else {
            descEl.text()
        }
        val tags = doc.select("div.sgeneros a, .genres a, .entry-content .genre a, .ganre-wrapper a, div.video-attr:contains(Genre) a").map { it.text() }
        val posterRaw = sheader?.extractImageUrl()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
            ?: ""
        val poster = posterRaw.takeIf { it.isNotBlank() }?.let { absUrl(it) }

        if (url.contains("/movie/")) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
            }
        }

        val episodes = mutableListOf<Episode>()

        var seasons = doc.select("div.season-list div.tab-pane, div#seasons > div, div.tab-pane")
        if (seasons.isEmpty()) seasons = doc.select("div.episodes")

        var seasonIndex = 0
        for (season in seasons) {
            seasonIndex++
            val seasonId = season.attr("id")
            var seasonName = (
                if (seasonId.isNotEmpty()) {
                    doc.selectFirst("a[href='#$seasonId']")?.text()
                        ?: doc.selectFirst("button[data-bs-target='#$seasonId']")?.text()
                        ?: doc.selectFirst("button[data-target='#$seasonId']")?.text()
                } else {
                    null
                }
                )
                ?: season.selectFirst(".se-q .title")?.text()
                ?: season.selectFirst("span.title")?.text()
                ?: season.selectFirst("span.se-t")?.text()
                ?: season.selectFirst("h2, h3, .season-title")?.text()
                ?: ""
            seasonName = seasonName.trimEnd('/').trim()
            val seasonNum = Regex("""\d+""").find(seasonName)?.value?.toIntOrNull() ?: seasonIndex

            var counter = 0
            for (element in season.select("a").filter { isEpisodeHref(it.attr("href")) }) {
                counter++
                val epTitle = (element.selectFirst("span, .name, .ep-title, .episode")?.text() ?: element.text()).trim()
                val epName = epTitle.ifEmpty { "Episode $counter" }
                val epNum = parseEpisodeNumber(epName) ?: counter
                val thumb = element.extractImageUrl().takeIf { it.isNotBlank() }?.let { absUrl(it) }
                val desc = element.selectFirst(".storyline, .description, .summary, .plot, .ep-desc, .ep-story, p:not(.date)")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() && it != epName && it != epTitle }
                val data = element.absUrl("href").ifEmpty { absUrl(element.attr("href")) }
                episodes.add(
                    newEpisode(data) {
                        this.name = epName
                        this.season = seasonNum
                        this.episode = epNum
                        this.posterUrl = thumb
                        this.description = desc
                    },
                )
            }
        }

        if (episodes.isEmpty()) {
            val links = doc.select(".episodes.tab-content a, .tab-pane a, ul.episodios li a, .list-episodes a, .ep-item, .episode-item, a[href*='/episode/'], a[href*='/serie/'], a[href*='/show/']")
                .filter { isEpisodeHref(it.attr("href")) }
            var counter = 0
            for (element in links) {
                counter++
                val epTitle = (element.selectFirst("span, .name, .ep-title, .episode")?.text() ?: element.text()).trim()
                val epName = epTitle.ifEmpty { "Episode $counter" }
                val data = element.absUrl("href").ifEmpty { absUrl(element.attr("href")) }
                episodes.add(
                    newEpisode(data) {
                        this.name = epName
                        this.season = 1
                        this.episode = parseEpisodeNumber(epName) ?: counter
                    },
                )
            }
        }

        val unique = episodes.distinctBy { it.data }

        if (unique.isEmpty()) {
            // Movie fallback: use the play button, or the page itself
            val playButton = doc.selectFirst("a[href*='/episode/'], a[href*='/movie/'], a[href*='/serie/'], a[href*='/show/'], a.btn-play, a.watch-now, .play-btn a")
            val playUrl = playButton?.attr("href")?.takeIf { it.isNotBlank() }?.let { absUrl(it) } ?: url
            return newMovieLoadResponse(title, url, TvType.Movie, playUrl) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, unique) {
            this.posterUrl = poster
            this.plot = description
            this.tags = tags
        }
    }

    // ============================== Video links ==============================

    private fun buildVideoHeaders(videoUrl: String, refererUrl: String): Map<String, String> {
        val referer = refererUrl.takeIf { it.startsWith("http") } ?: "$mainUrl/"
        val origin = try {
            val parsed = referer.toHttpUrl()
            "${parsed.scheme}://${parsed.host}"
        } catch (_: Exception) {
            mainUrl
        }
        val map = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to referer,
            "Origin" to origin,
            "Accept" to "*/*",
        )
        val onBase = try {
            videoUrl.toHttpUrl().host.endsWith(mainUrl.toHttpUrl().host)
        } catch (_: Exception) {
            false
        }
        if (onBase) {
            val cookie = getBestCookie()
            if (cookie.isNotBlank()) map["Cookie"] = cookie
        }
        return map
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = absUrl(data)

        // 1. Fast way: ask the site directly. Every server is asked at the same time, with a time limit,
        //    and links are handed over as soon as each one is ready.
        var emittedAny = false
        val trackedCallback: (ExtractorLink) -> Unit = {
            emittedAny = true
            callback(it)
        }
        val direct = withTimeoutOrNull(14000L) { extractFromPage(pageUrl, subtitleCallback, trackedCallback) } ?: false
        if (direct || emittedAny) return true

        // 2. Slow way: open the page in a hidden browser and catch the video address
        val captured = withContext(Dispatchers.IO) { extractVideoUrlsViaWebView(pageUrl) }
        lastDebug += " webview=${captured.size}"
        var found = false
        for (raw in captured) {
            if (emitUrl(raw, pageUrl, subtitleCallback, callback)) found = true
        }
        if (!found) {
            // Nothing worked: show a note in the link list so we can see why
            callback(
                newExtractorLink(name, "DEBUG $lastDebug", "https://example.com/debug.m3u8", ExtractorLinkType.M3U8) {
                    this.quality = 0
                },
            )
            found = true
        }
        return found
    }

    private suspend fun emitUrl(
        rawUrl: String,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val isDirect = rawUrl.contains(".m3u8") || rawUrl.contains(".mp4") || rawUrl.contains("/ajax/hls") || rawUrl.contains("/hls")
        if (isDirect) {
            val queryT = try {
                rawUrl.toHttpUrl().queryParameter("t")
            } catch (_: Exception) {
                null
            }
            if (!queryT.isNullOrEmpty()) tToken = queryT

            val videoHeaders = buildVideoHeaders(rawUrl, refererUrl)
            val needsProxy = rawUrl.contains("nepu.io") || rawUrl.contains("vr-cdn.com") || rawUrl.contains("/_nepu_hls/") || rawUrl.contains("/ajax/hls")
            if (needsProxy) {
                val okHeaders = Headers.Builder().apply {
                    videoHeaders.forEach { (k, v) -> set(k, v) }
                }.build()
                val proxied = proxy.getProxyUrl(rawUrl, okHeaders)
                callback(
                    newExtractorLink(name, "Nepu", proxied, ExtractorLinkType.M3U8) {
                        this.referer = refererUrl
                        this.quality = 0
                    },
                )
            } else {
                val type = if (rawUrl.contains(".mp4")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
                callback(
                    newExtractorLink(name, "Nepu", rawUrl, type) {
                        this.referer = refererUrl
                        this.quality = 0
                        this.headers = videoHeaders
                    },
                )
            }
            return true
        }

        // Known video hosts (Dood, Filemoon, Voe, ...) are handled by CloudStream itself
        var got = false
        try {
            loadExtractor(rawUrl, refererUrl, subtitleCallback) {
                got = true
                callback(it)
            }
        } catch (_: Exception) {
        }
        return got
    }

    private suspend fun extractFromPage(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = false
        val response = try {
            app.get(pageUrl, headers = refererHeaders, interceptor = cfKiller)
        } catch (e: Exception) {
            return false
        }
        val document = org.jsoup.Jsoup.parse(response.text, pageUrl)
        lastDebug = "page=${pageUrl.substringAfter(mainUrl).take(40)} title=${document.title().take(30)}"

        val embedIds = document.select("a#videoSource, .btn-service, [data-embed], .server, .servers li, .play-server, [data-id]")
            .mapNotNull {
                val id = it.attr("data-embed").ifEmpty { it.attr("data-id") }.trim()
                id.takeIf { s -> s.isNotEmpty() }
            }.distinct()

        lastDebug += " embeds=${embedIds.size}"

        // Ask every server at the same time (each one gets at most 9 seconds)
        val resolved = coroutineScope {
            embedIds.map { embedId ->
                async(Dispatchers.IO) {
                    withTimeoutOrNull(9000L) {
                        try {
                            resolveEmbed(embedId, pageUrl, response.cookies)
                        } catch (e: Exception) {
                            lastDebug += " err=${e.message?.take(40)}"
                            null
                        }
                    }
                }
            }.awaitAll()
        }.filterNotNull()

        for (r in resolved) {
            r.file?.let { hlsFile = it }
            r.nonce?.let { playerNonce = it }
        }

        // Turn every address into links at the same time (each one gets at most 12 seconds)
        val emitted = coroutineScope {
            resolved.map { r ->
                async(Dispatchers.IO) {
                    withTimeoutOrNull(12000L) {
                        try {
                            emitUrl(r.servedUrl, pageUrl, subtitleCallback, callback)
                        } catch (e: Exception) {
                            false
                        }
                    } ?: false
                }
            }.awaitAll()
        }
        if (emitted.any { it }) found = true

        // Players placed directly in the page. Only looked at when the servers gave nothing,
        // because pages also hold adverts, and checking those is slow.
        if (!found) {
            val iframes = document.select("div#player iframe, .embed-code iframe, div.source-box iframe, .player-iframe, iframe[src*='embed'], iframe")
            lastDebug += " iframes=${iframes.size}"
            val iframeUrls = iframes.mapNotNull { iframe ->
                val rawSrc = iframe.attr("src").ifEmpty { iframe.attr("data-src") }
                if (rawSrc.isNotBlank() && !rawSrc.contains("index.html") && !rawSrc.startsWith("about:") && !rawSrc.startsWith("javascript:")) {
                    absUrl(rawSrc)
                } else {
                    null
                }
            }.distinct().take(4)
            val results = coroutineScope {
                iframeUrls.map { src ->
                    async(Dispatchers.IO) {
                        withTimeoutOrNull(10000L) {
                            try {
                                emitUrl(src, src, subtitleCallback, callback)
                            } catch (e: Exception) {
                                false
                            }
                        } ?: false
                    }
                }.awaitAll()
            }
            if (results.any { it }) found = true
        }

        return found
    }

    private class EmbedResult(val servedUrl: String, val file: String?, val nonce: String?)

    // Asks one server for its video address
    private suspend fun resolveEmbed(embedId: String, pageUrl: String, cookies: Map<String, String>): EmbedResult? {
        val body = app.post(
                    "$mainUrl/ajax/embed",
                    data = mapOf("id" to embedId),
                    headers = mapOf(
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to pageUrl,
                        "Origin" to mainUrl,
                    ),
                    cookies = cookies,
                    interceptor = cfKiller,
                ).text

                lastDebug += " len=${body.length}"

                val servedUrlRegex = Regex("""(?:var|let|const)\s+(?:relayManifestUrl|servedUrl|plainManifestUrl|opaqueManifestUrl|manifestUrl)\s*=\s*["']([^"']+)["']""")
                var rawServedUrl = servedUrlRegex.find(body)?.groupValues?.get(1)

                if (rawServedUrl.isNullOrEmpty()) {
                    rawServedUrl = Regex("""["']?(?:file|embed_url|link|url)["']?\s*:\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)
                }

                if (rawServedUrl.isNullOrEmpty()) {
                    val fileVarMatch = Regex("""file\s*:\s*\[\s*\{\s*["']?file["']?\s*:\s*([a-zA-Z0-9_]+)""").find(body)
                    if (fileVarMatch != null) {
                        val varName = fileVarMatch.groupValues[1]
                        rawServedUrl = Regex("""(?:var|let|const)\s+$varName\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)
                    }
                }

                if (rawServedUrl.isNullOrEmpty()) {
                    val embedDoc = org.jsoup.Jsoup.parse(body, pageUrl)
                    rawServedUrl = embedDoc.selectFirst("iframe")?.attr("abs:src")?.takeIf { it.isNotEmpty() }
                        ?: embedDoc.selectFirst("iframe")?.attr("src")?.takeIf { it.isNotEmpty() }
                        ?: embedDoc.selectFirst("video source")?.attr("abs:src")?.takeIf { it.isNotEmpty() }
                        ?: embedDoc.selectFirst("video source")?.attr("src")
                }

                if (rawServedUrl.isNullOrEmpty()) return null

        val cleanUrl = rawServedUrl.replace("\\u0026", "&").replace("\\/", "/").trim()
        val servedUrl = absUrl(cleanUrl)
        val file = Regex("""var hlsFileName\s*=\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
        val nonce = Regex("""var playerNonce\s*=\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
        return EmbedResult(servedUrl, file, nonce)
    }

    private val videoUrlPatterns = listOf(
        ".m3u8", ".mp4", "/ajax/hls", "/hls", "/_nepu_hls/", "manifest", "maho-cdn",
        "dood", "filemoon", "fmoon", "vidmoly", "vidhide", "guccihide",
        "streamhide", "voe", "streamtape", "vr-cdn.com",
    )

    private fun isVideoUrl(url: String): Boolean = videoUrlPatterns.any { url.contains(it, ignoreCase = true) }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun extractVideoUrlsViaWebView(pageUrl: String): List<String> {
        val ctx = appContext ?: return emptyList()
        val capturedUrls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val latch = CountDownLatch(1)
        val handler = Handler(Looper.getMainLooper())
        val webViewRef = AtomicReference<WebView?>(null)

        handler.post {
            try {
                val wv = WebView(ctx)
                webViewRef.set(wv)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.databaseEnabled = true
                wv.settings.mediaPlaybackRequiresUserGesture = false
                wv.settings.userAgentString = USER_AGENT

                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(wv, true)

                wv.addJavascriptInterface(
                    object {
                        @android.webkit.JavascriptInterface
                        fun onData(url: String, data: String) {
                            try {
                                val servedUrlRegex = Regex("""(?:var|let|const)\s+(?:relayManifestUrl|servedUrl|plainManifestUrl|opaqueManifestUrl|manifestUrl)\s*=\s*["']([^"']+)["']""")
                                var rawUrl = servedUrlRegex.find(data)?.groupValues?.get(1)
                                if (rawUrl.isNullOrEmpty()) {
                                    rawUrl = Regex("""["']?(?:file|embed_url|link|url)["']?\s*:\s*["']([^"']+)["']""").find(data)?.groupValues?.get(1)
                                }
                                if (!rawUrl.isNullOrEmpty()) {
                                    val cleanUrl = rawUrl.replace("\\u0026", "&").replace("\\/", "/").trim()
                                    capturedUrls.add(absUrl(cleanUrl))
                                    latch.countDown()
                                }
                                Regex("""var hlsFileName\s*=\s*"([^"]+)"""").find(data)?.let { hlsFile = it.groupValues[1] }
                                Regex("""var playerNonce\s*=\s*"([^"]+)"""").find(data)?.let { playerNonce = it.groupValues[1] }
                            } catch (_: Exception) {
                            }
                        }
                    },
                    "androidBridge",
                )

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val url = request?.url?.toString() ?: return null
                        if (isVideoUrl(url) && !url.startsWith("blob:")) {
                            capturedUrls.add(url)
                            latch.countDown()
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        val currentTitle = view?.title ?: ""
                        if (currentTitle.contains("Just a moment", ignoreCase = true) || url?.contains("__cf_chl") == true) {
                            return
                        }

                        val jsHook = """
                            (function() {
                                if (window.__hooked) return;
                                window.__hooked = true;
                                var origOpen = XMLHttpRequest.prototype.open;
                                var origSend = XMLHttpRequest.prototype.send;
                                XMLHttpRequest.prototype.open = function(m, u) {
                                    this.__url = u;
                                    return origOpen.apply(this, arguments);
                                };
                                XMLHttpRequest.prototype.send = function() {
                                    this.addEventListener('load', function() {
                                        if (this.__url && (this.__url.indexOf('ajax/embed') !== -1 || this.__url.indexOf('ajax/hls') !== -1)) {
                                            try { window.androidBridge.onData(this.__url, this.responseText); } catch(e) {}
                                        }
                                    });
                                    return origSend.apply(this, arguments);
                                };
                                var origFetch = window.fetch;
                                if (origFetch) {
                                    window.fetch = function() {
                                        var args = arguments;
                                        var u = (args[0] && args[0].url) || args[0] || '';
                                        return origFetch.apply(this, args).then(function(res) {
                                            if (typeof u === 'string' && (u.indexOf('ajax/embed') !== -1 || u.indexOf('ajax/hls') !== -1)) {
                                                res.clone().text().then(function(txt) {
                                                    try { window.androidBridge.onData(u, txt); } catch(e) {}
                                                }).catch(function() {});
                                            }
                                            return res;
                                        });
                                    };
                                }
                                var btn = document.querySelector('a#videoSource, .btn-service.active, .btn-service, [data-embed]');
                                if (btn) { try { btn.click(); } catch(e) {} }
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(jsHook, null)

                        val jsExtract = """
                            (function() {
                                var f = (typeof hlsFileName !== 'undefined') ? hlsFileName : '';
                                var n = (typeof playerNonce !== 'undefined') ? playerNonce : '';
                                var u = (typeof relayManifestUrl !== 'undefined') ? relayManifestUrl : ((typeof servedUrl !== 'undefined') ? servedUrl : ((typeof plainManifestUrl !== 'undefined') ? plainManifestUrl : ''));
                                var src = '';
                                var iframe = document.querySelector('iframe');
                                if (iframe) src = iframe.src || '';
                                var video = document.querySelector('video source, video');
                                if (video) src = video.src || '';
                                return JSON.stringify({ f: f, n: n, u: u, src: src });
                            })()
                        """.trimIndent()

                        view?.evaluateJavascript(jsExtract) { resultJson ->
                            try {
                                if (!resultJson.isNullOrBlank() && resultJson != "null") {
                                    val cleanJson = if (resultJson.startsWith("\"") && resultJson.endsWith("\"")) {
                                        org.json.JSONTokener(resultJson).nextValue().toString()
                                    } else {
                                        resultJson
                                    }
                                    val obj = JSONObject(cleanJson)
                                    val f = obj.optString("f")
                                    val n = obj.optString("n")
                                    val u = obj.optString("u")
                                    val src = obj.optString("src")

                                    if (f.isNotEmpty()) hlsFile = f
                                    if (n.isNotEmpty()) playerNonce = n
                                    if (u.isNotEmpty()) {
                                        val cleanU = u.replace("\\u0026", "&").replace("\\/", "/").trim()
                                        capturedUrls.add(absUrl(cleanU))
                                    }
                                    if (src.isNotEmpty() && !src.contains("about:") && !src.contains("javascript:")) {
                                        capturedUrls.add(absUrl(src))
                                    }
                                }
                            } catch (_: Exception) {
                            }
                            if (capturedUrls.isNotEmpty()) {
                                latch.countDown()
                            } else {
                                handler.postDelayed({ latch.countDown() }, 3500)
                            }
                        }
                    }
                }

                wv.loadUrl(pageUrl)
            } catch (e: Exception) {
                latch.countDown()
            }
        }

        latch.await(14, TimeUnit.SECONDS)

        handler.post {
            try {
                webViewRef.get()?.stopLoading()
                webViewRef.get()?.destroy()
            } catch (_: Exception) {
            }
        }

        return capturedUrls.distinct()
    }

    // ============================== Utils ==============================

    private fun diceCoefficient(s1: String, s2: String): Double {
        val n1 = s1.length
        val n2 = s2.length
        if (n1 == 0 || n2 == 0) return 0.0
        val bigrams1 = HashSet<String>()
        for (i in 0 until n1 - 1) bigrams1.add(s1.substring(i, i + 2))
        var intersection = 0
        for (i in 0 until n2 - 1) {
            val bigram = s2.substring(i, i + 2)
            if (bigrams1.contains(bigram)) intersection++
        }
        return (2.0 * intersection) / (n1 + n2 - 2).coerceAtLeast(1)
    }

    companion object {
        // Set by ExamplePlugin when the plugin loads
        @Volatile
        var appContext: Context? = null

        val m3u8Cache = java.util.concurrent.ConcurrentHashMap<String, String>()

        @Volatile
        var hlsFile = ""

        @Volatile
        var playerNonce = ""

        @Volatile
        var tToken = ""

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}
