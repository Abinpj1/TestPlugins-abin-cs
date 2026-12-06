package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Headers
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class CinejoyProvider : MainAPI() {

    override var mainUrl = "https://cinejoy.pk"
    override var name = "Cinejoy"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // first = TMDB path, second = title shown in the app
    override val mainPage = mainPageOf(
        "trending/all/week" to "Trending",
        "movie/popular" to "Popular Movies",
        "tv/popular" to "Popular TV Shows",
        "movie/now_playing" to "Now Playing",
        "movie/top_rated" to "Top Rated Movies",
        "tv/top_rated" to "Top Rated TV Shows",
    )

    private val hlsServer by lazy { CinejoyHlsServer(app.baseClient) }

    private val baseHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
        )

    // ============================== TMDB helpers ==============================

    private fun JSONObject.str(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }

    private suspend fun tmdb(path: String, params: Map<String, String> = emptyMap()): JSONObject? {
        val sb = StringBuilder("$TMDB_URL/$path?api_key=$TMDB_KEY&include_adult=false")
        for ((k, v) in params) {
            sb.append("&").append(k).append("=").append(URLEncoder.encode(v, "UTF-8"))
        }
        return try {
            JSONObject(app.get(sb.toString()).text)
        } catch (e: Exception) {
            null
        }
    }

    private fun parseList(json: JSONObject?, defaultType: String?): List<SearchResponse> {
        val arr = json?.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optLong("id", 0L)
            if (id == 0L) continue
            val type = item.str("media_type") ?: defaultType ?: continue
            if (type != "movie" && type != "tv") continue
            val title = item.str("title") ?: item.str("name") ?: continue
            val poster = item.str("poster_path")?.let { "$IMG_URL$it" }
            val url = "$type/$id"
            if (type == "movie") {
                out.add(
                    newMovieSearchResponse(title, url, TvType.Movie) {
                        this.posterUrl = poster
                    },
                )
            } else {
                out.add(
                    newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                        this.posterUrl = poster
                    },
                )
            }
        }
        return out
    }

    // ============================== Home page ==============================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val json = tmdb(request.data, mapOf("page" to page.toString())) ?: return null
        val defaultType = when {
            request.data.startsWith("movie") -> "movie"
            request.data.startsWith("tv") -> "tv"
            else -> null
        }
        return newHomePageResponse(request.name, parseList(json, defaultType))
    }

    // ============================== Search ==============================

    override suspend fun search(query: String): List<SearchResponse>? {
        val json = tmdb("search/multi", mapOf("query" to query, "page" to "1")) ?: return null
        return parseList(json, null)
    }

    // ============================== Details ==============================

    override suspend fun load(url: String): LoadResponse? {
        // The app may add the site address in front of our link, so find "movie/123" or "tv/123" inside it
        val match = Regex("""(movie|tv)/(\d+)""").find(url) ?: return null
        val type = match.groupValues[1]
        val id = match.groupValues[2]
        val isTv = type == "tv"

        val details = tmdb("$type/$id") ?: return null

        val title = details.str("title") ?: details.str("name") ?: return null
        val poster = details.str("poster_path")?.let { "$IMG_URL$it" }
        val backdrop = details.str("backdrop_path")?.let { "$IMG_URL$it" }
        val year = (details.str("release_date") ?: details.str("first_air_date"))
            ?.take(4)?.toIntOrNull()

        val genres = mutableListOf<String>()
        val genreArr = details.optJSONArray("genres")
        if (genreArr != null) {
            for (i in 0 until genreArr.length()) {
                genreArr.optJSONObject(i)?.str("name")?.let { genres.add(it) }
            }
        }

        val plotText = buildString {
            val score = details.optDouble("vote_average", 0.0)
            if (score > 0.0) append("Rating: ${"%.1f".format(score)}/10\n\n")
            append(details.str("overview") ?: "")
        }.trim()

        if (!isTv) {
            return newMovieLoadResponse(title, "$type/$id", TvType.Movie, "movie|$id||") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plotText
                this.year = year
                this.tags = genres
            }
        }

        val episodes = mutableListOf<Episode>()
        val seasonArr = details.optJSONArray("seasons")
        if (seasonArr != null) {
            for (i in 0 until seasonArr.length()) {
                val seasonNum = seasonArr.optJSONObject(i)?.optInt("season_number", 0) ?: 0
                if (seasonNum <= 0) continue
                val seasonJson = tmdb("tv/$id/season/$seasonNum") ?: continue
                val epArr = seasonJson.optJSONArray("episodes") ?: continue
                for (j in 0 until epArr.length()) {
                    val ep = epArr.optJSONObject(j) ?: continue
                    val epNum = ep.optInt("episode_number", 0)
                    if (epNum <= 0) continue
                    val epName = ep.str("name") ?: "Episode $epNum"
                    val still = ep.str("still_path")?.let { "$IMG_URL$it" }
                    val overview = ep.str("overview")
                    episodes.add(
                        newEpisode("tv|$id|$seasonNum|$epNum") {
                            this.name = epName
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = still
                            this.description = overview
                        },
                    )
                }
            }
        }

        return newTvSeriesLoadResponse(title, "$type/$id", TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plotText
            this.year = year
            this.tags = genres
        }
    }

    // ============================== Video links ==============================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // The app may add the site address in front of our data, so search for the part we need
        val m = Regex("""(movie|tv)\|(\d+)\|(\d*)\|(\d*)""").find(data) ?: return false
        val mediaType = m.groupValues[1]
        val id = m.groupValues[2]
        val season = m.groupValues[3]
        val ep = m.groupValues[4]

        val servers = getActiveServers()
        val found = AtomicBoolean(false)

        coroutineScope {
            servers.map { server ->
                async(Dispatchers.IO) {
                    val ok = emitServer(mediaType, id, season, ep, server, callback)
                    if (ok) found.set(true)
                }
            }.awaitAll()
        }

        return found.get()
    }

    private suspend fun getActiveServers(): List<String> {
        return try {
            val text = app.get("$API_URL/servers", headers = baseHeaders).text
            val arr = JSONObject(text).optJSONArray("servers")
            val list = mutableListOf<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val n = s.str("name") ?: continue
                    if (s.str("status") == "ok" && n != "Canaias") list.add(n)
                }
            }
            list.ifEmpty { DEFAULT_SERVERS }
        } catch (e: Exception) {
            DEFAULT_SERVERS
        }
    }

    private suspend fun emitServer(
        mediaType: String,
        id: String,
        season: String,
        ep: String,
        server: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val streamUrl = resolveStreamUrl(mediaType, id, season, ep, server) ?: return false
        if (!streamUrl.startsWith("http")) return false

        val videoHeaders = baseHeaders
        val okHeaders = Headers.Builder().apply {
            videoHeaders.forEach { (k, v) -> set(k, v) }
        }.build()

        // Find the available qualities in the master playlist
        val heights = mutableListOf<Int>()
        if (streamUrl.contains(".m3u8", ignoreCase = true)) {
            val master = try {
                app.get(streamUrl, headers = videoHeaders).text
            } catch (e: Exception) {
                null
            }
            if (master != null && master.contains("#EXT-X-STREAM-INF")) {
                Regex("""RESOLUTION=\d+x(\d+)""").findAll(master).forEach { m ->
                    val h = m.groupValues[1].toIntOrNull()
                    if (h != null && h !in heights) heights.add(h)
                }
            }
        }
        heights.sortDescending()

        val autoUrl = hlsServer.proxyMasterUrl(streamUrl, okHeaders, "auto")
        callback(
            newExtractorLink(name, "$server Auto", autoUrl, ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.quality = heights.firstOrNull() ?: 0
                this.headers = videoHeaders
            },
        )

        for (h in heights) {
            val qUrl = hlsServer.proxyMasterUrl(streamUrl, okHeaders, h.toString())
            callback(
                newExtractorLink(name, "$server ${h}p", qUrl, ExtractorLinkType.M3U8) {
                    this.referer = "$mainUrl/"
                    this.quality = h
                    this.headers = videoHeaders
                },
            )
        }
        return true
    }

    // Runs the packed scraper page in a hidden WebView and waits for the stream URL
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun resolveStreamUrl(
        mediaType: String,
        id: String,
        season: String,
        ep: String,
        serverName: String,
    ): String? = withContext(Dispatchers.IO) {
        val ctx = appContext ?: return@withContext null
        val latch = CountDownLatch(1)
        val captured = AtomicReference<String?>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        val scraperHtml = SCRAPER_HTML
        val baseUrlLocal = mainUrl

        Handler(Looper.getMainLooper()).post {
            try {
                val wv = WebView(ctx)
                webViewRef.set(wv)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.databaseEnabled = true
                wv.settings.userAgentString = USER_AGENT

                wv.addJavascriptInterface(
                    object {
                        @android.webkit.JavascriptInterface
                        fun onSuccess(url: String) {
                            captured.set(url)
                            latch.countDown()
                        }

                        @android.webkit.JavascriptInterface
                        fun onError(err: String) {
                            latch.countDown()
                        }
                    },
                    "androidBridge",
                )

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val jsCall = "resolveStream('$mediaType', '$id', '$season', '$ep', '$serverName');"
                        view?.evaluateJavascript(jsCall, null)
                    }
                }

                wv.loadDataWithBaseURL(baseUrlLocal, scraperHtml, "text/html", "UTF-8", null)
            } catch (e: Exception) {
                latch.countDown()
            }
        }

        latch.await(15, TimeUnit.SECONDS)

        Handler(Looper.getMainLooper()).post {
            try {
                webViewRef.get()?.stopLoading()
                webViewRef.get()?.destroy()
            } catch (e: Exception) {
            }
        }

        captured.get()
    }

    companion object {
        // Set by CinejoyPlugin when the plugin loads
        @Volatile
        var appContext: Context? = null

        private const val TMDB_URL = "https://api.themoviedb.org/3"
        private const val TMDB_KEY = "8476a7ab80ad76f0936744df0430e67c"
        private const val IMG_URL = "https://image.tmdb.org/t/p/w500"
        private const val API_URL = "https://api.wing.st"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val DEFAULT_SERVERS = listOf("Lisbon", "Nebula", "Solara", "Athens")

        // The packed scraper still points at an old host; this redirects it to api.wing.st
        private val HOST_REWRITE_SHIM = """
            <script>
            (function () {
                var OLD_HOST = "api.shegu.st";
                var NEW_HOST = "api.wing.st";
                function rewrite(value) {
                    return typeof value === "string" ? value.split(OLD_HOST).join(NEW_HOST) : value;
                }
                var nativeFetch = window.fetch;
                if (typeof nativeFetch === "function") {
                    window.fetch = function (input, init) {
                        try {
                            if (typeof input === "string") {
                                input = rewrite(input);
                            } else if (input && typeof input.url === "string") {
                                input = rewrite(input.url);
                            }
                        } catch (e) {}
                        return nativeFetch.call(this, input, init);
                    };
                }
                var nativeOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function (method, url) {
                    try {
                        arguments[1] = rewrite(url);
                    } catch (e) {}
                    return nativeOpen.apply(this, arguments);
                };
            })();
            </script>
        """.trimIndent()

        private val SCRAPER_HTML: String by lazy {
            CinejoyScraper.HTML.replaceFirst("<head>", "<head>$HOST_REWRITE_SHIM")
        }
    }
}
