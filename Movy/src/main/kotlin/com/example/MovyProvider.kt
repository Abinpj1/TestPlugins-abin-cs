package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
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
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.toNewSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@CloudstreamPlugin
class MovyPlugin : Plugin() {
    override fun load(context: Context) {
        MovyProvider.appContext = context.applicationContext
        registerMainAPI(MovyProvider())
    }
}

class MovyProvider : MainAPI() {

    override var mainUrl = "https://www.movy.sx"
    override var name = "Movy"
    override var lang = "en"
    // Vidy is the documented embed player that Movy uses: /movie/TMDBid and /tv/TMDBid/season/episode
    private val embedBase = "https://www.vidy.st"

    // Small helper on the phone that lets one quality play together with its sound
    private val hlsServer by lazy { MovyHlsServer(app.baseClient) }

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

    private fun hasNextPage(json: JSONObject?, page: Int, count: Int): Boolean {
        val total = json?.optInt("total_pages", 0) ?: 0
        return if (total > 0) page < total else count > 0
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val json = tmdb(request.data, mapOf("page" to page.toString())) ?: return null
        val defaultType = when {
            request.data.startsWith("movie") -> "movie"
            request.data.startsWith("tv") -> "tv"
            else -> null
        }
        val items = parseList(json, defaultType)
        return newHomePageResponse(request.name, items, hasNext = hasNextPage(json, page, items.size))
    }

    // ============================== Search ==============================

    private suspend fun searchPage(query: String, page: Int): List<SearchResponse> {
        val json = tmdb("search/multi", mapOf("query" to query, "page" to page.toString()))
        return parseList(json, null)
    }

    // Older app versions use this one (first page only)
    override suspend fun search(query: String): List<SearchResponse>? = searchPage(query, 1)

    // Newer app versions use this one, so search results can be scrolled page after page
    override suspend fun search(query: String, page: Int): SearchResponseList? =
        searchPage(query, page).toNewSearchResponseList()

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
            prefetch(embedUrlFor("movie", id, "", ""))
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

        // Get episode 1 ready in the background
        episodes.firstOrNull()?.data?.let { first ->
            Regex("""tv\|(\d+)\|(\d+)\|(\d+)""").find(first)?.let { fm ->
                prefetch(embedUrlFor("tv", fm.groupValues[1], fm.groupValues[2], fm.groupValues[3]))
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

    private val playHeaders: Map<String, String>
        get() = mapOf(
            "user-agent" to USER_AGENT,
            "referer" to "$embedBase/",
            "origin" to embedBase,
        )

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
        val season = m.groupValues[3].ifBlank { "1" }
        val ep = m.groupValues[4].ifBlank { "1" }

        val embedUrl = embedUrlFor(mediaType, id, season, ep)

        // Uses the result from the early start or from memory when there is one
        var captured = withContext(Dispatchers.IO) { getCaptured(embedUrl) }

        // A remembered result may have gone stale. Check its first playlist, and capture again if it fails
        if (System.currentTimeMillis() - captured.time > 15000L) {
            val first = captured.streams.firstOrNull { it.substringBefore('?').lowercase().endsWith(".m3u8") }
            if (first != null && probeUrl(first, playHeaders, false).first !in 200..299) {
                cache.remove(embedUrl)
                captured = withContext(Dispatchers.IO) { getCaptured(embedUrl) }
            }
        }
        val ageSeconds = (System.currentTimeMillis() - captured.time) / 1000
        val streams = captured.streams
        val subs = captured.subs

        var found = false

        // Look inside every playlist the player asked for. Only a "master" playlist (the one that
        // lists the picture qualities together with the sound) is a real source. The small playlists
        // inside it carry only picture or only sound, so playing one alone gives a black screen
        // or no sound. Those are skipped.
        val playlistUrls = streams.distinct().filter { it.substringBefore('?').lowercase().endsWith(".m3u8") }
        val probed = coroutineScope {
            playlistUrls.map { u ->
                async(Dispatchers.IO) {
                    val text = try {
                        app.get(u, headers = playHeaders).text
                    } catch (e: Exception) {
                        null
                    }
                    Pair(u, text)
                }
            }.awaitAll()
        }
        val masters = probed.filter { it.second?.contains("#EXT-X-STREAM-INF") == true }

        var index = 0
        val seenMasters = HashSet<String>()
        for ((url, text) in masters) {
            if (text == null || !seenMasters.add(url)) continue
            index++
            val label = if (index == 1) "Movy" else "Movy $index"

            val variants = mutableListOf<Pair<String, Int>>()
            val lines = text.lines()
            var i = 0
            while (i < lines.size) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    var j = i + 1
                    while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                    if (j < lines.size) {
                        val variant = url.toHttpUrlOrNull()?.resolve(lines[j].trim())?.toString()
                        if (variant != null) variants.add(Pair(variant, height))
                    }
                    i = j
                }
                i++
            }

            // Try the header sets until one opens the playlist, a quality and its first piece of video
            val probe = probeHeaders(url, variants)
            val useHeaders = probe.first
            val note = if (probe.second.isEmpty()) "" else " (${probe.second} age${ageSeconds}s)"

            callback(
                newExtractorLink(name, "$label Auto$note", url, ExtractorLinkType.M3U8) {
                    this.referer = "$embedBase/"
                    this.quality = variants.maxOfOrNull { it.second } ?: 0
                    this.headers = useHeaders
                },
            )
            found = true

            // When the sound comes as a separate track, a single quality would play without sound,
            // so the separate qualities are only listed for streams that carry both together
            val separateAudio = text.contains("TYPE=AUDIO")
            if (separateAudio) {
                // Each quality is played through the helper, which keeps the sound track with it
                val okHeaders = Headers.Builder().apply {
                    useHeaders.forEach { (k, v) -> set(k, v) }
                }.build()
                for (height in variants.map { it.second }.filter { it > 0 }.distinct().sortedDescending()) {
                    callback(
                        newExtractorLink(
                            name,
                            "$label ${height}p",
                            hlsServer.proxyMasterUrl(url, okHeaders, height.toString()),
                            ExtractorLinkType.M3U8,
                        ) {
                            this.quality = height
                        },
                    )
                }
            } else {
                for ((variantUrl, height) in variants.distinctBy { it.first }) {
                    callback(
                        newExtractorLink(name, "$label ${height}p", variantUrl, ExtractorLinkType.M3U8) {
                            this.referer = "$embedBase/"
                            this.quality = height
                            this.headers = useHeaders
                        },
                    )
                }
            }
        }

        if (masters.isEmpty()) {
            // No master playlist: use a single playlist, or a plain video file
            val single = probed.firstOrNull { it.second?.contains("#EXTINF") == true }
            val mp4 = streams.distinct().firstOrNull { it.substringBefore('?').lowercase().endsWith(".mp4") }
            if (single != null) {
                callback(
                    newExtractorLink(name, "Movy", single.first, ExtractorLinkType.M3U8) {
                        this.referer = "$embedBase/"
                        this.quality = 0
                        this.headers = playHeaders
                    },
                )
                found = true
            } else if (mp4 != null) {
                callback(
                    newExtractorLink(name, "Movy MP4", mp4, ExtractorLinkType.VIDEO) {
                        this.referer = "$embedBase/"
                        this.quality = 0
                        this.headers = playHeaders
                    },
                )
                found = true
            }
        }

        var subIndex = 0
        for (sub in subs.distinct()) {
            subIndex++
            val code = Regex("""[/_.\-]([a-zA-Z]{2,3})\.(?:vtt|srt)""").find(sub.substringBefore('?'))?.groupValues?.getOrNull(1)
            try {
                subtitleCallback(newSubtitleFile(code ?: "Subtitle $subIndex", sub))
            } catch (_: Exception) {
            }
        }

        if (!found) {
            // Nothing worked: show a note in the link list so we can see why
            callback(
                newExtractorLink(
                    name,
                    "DEBUG streams=${streams.size} subs=${subs.size} context=${appContext != null}",
                    "https://example.com/debug.m3u8",
                    ExtractorLinkType.M3U8,
                ) {
                    this.quality = 0
                },
            )
            found = true
        }
        return found
    }

    // ============================== Checking the links ==============================

    private suspend fun probeUrl(url: String, headers: Map<String, String>, range: Boolean): Pair<Int, String> {
        return try {
            val h = if (range) headers + mapOf("range" to "bytes=0-1023") else headers
            val r = app.get(url, headers = h)
            Pair(r.code, if (range) "" else r.text)
        } catch (e: Exception) {
            Pair(-1, "")
        }
    }

    // Tries a few header sets. For each one it opens the playlist, the best quality and its first piece of video.
    // Gives back the first set where all three open. If none does, it gives back the usual set and a short note.
    private suspend fun probeHeaders(
        masterUrl: String,
        variants: List<Pair<String, Int>>,
    ): Pair<Map<String, String>, String> {
        val candidates = listOf(
            "full" to playHeaders,
            "no-ua" to mapOf("referer" to "$embedBase/", "origin" to embedBase),
            "no-origin" to mapOf("user-agent" to USER_AGENT, "referer" to "$embedBase/"),
            "plain" to emptyMap<String, String>(),
        )
        var firstNote = ""
        for ((label, h) in candidates) {
            val m = probeUrl(masterUrl, h, false)
            var v = Pair(0, "")
            var seg = 0
            if (m.first in 200..299) {
                val variantUrl = variants.maxByOrNull { it.second }?.first
                if (variantUrl != null) {
                    v = probeUrl(variantUrl, h, false)
                    if (v.first in 200..299) {
                        val segLine = v.second.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        val segUrl = if (segLine != null) variantUrl.toHttpUrlOrNull()?.resolve(segLine)?.toString() else null
                        seg = if (segUrl != null) probeUrl(segUrl, h, true).first else 200
                    }
                } else {
                    v = Pair(200, "")
                    seg = 200
                }
            }
            if (m.first in 200..299 && v.first in 200..299 && seg in 200..299) {
                return Pair(h, "")
            }
            if (firstNote.isEmpty()) firstNote = "m${m.first} v${v.first} s$seg"
        }
        return Pair(playHeaders, firstNote.ifEmpty { "check" })
    }

    // ============================== Early start and memory ==============================

    private class Captured(val time: Long, val streams: List<String>, val subs: List<String>)

    // Vidy's documented embed addresses
    private fun embedUrlFor(mediaType: String, id: String, season: String, ep: String): String {
        val options = "autoplay=true"
        return if (mediaType == "movie") {
            "$embedBase/movie/$id?$options"
        } else {
            "$embedBase/tv/$id/${season.ifBlank { "1" }}/${ep.ifBlank { "1" }}?$options"
        }
    }

    // Gives the captured addresses: from memory if fresh, from a capture already running, or by capturing now
    private fun getCaptured(embedUrl: String): Captured {
        val now = System.currentTimeMillis()
        cache[embedUrl]?.let { if (now - it.time < CACHE_MS) return it }
        return runCapture(embedUrl)
    }

    private fun runCapture(embedUrl: String): Captured {
        val myLatch = CountDownLatch(1)
        val running = inflight.putIfAbsent(embedUrl, myLatch)
        if (running != null) {
            // Someone already started this one, so wait for it
            running.await(25, TimeUnit.SECONDS)
            return cache[embedUrl] ?: Captured(0L, emptyList(), emptyList())
        }
        try {
            val streams = java.util.Collections.synchronizedList(mutableListOf<String>())
            val subs = java.util.Collections.synchronizedList(mutableListOf<String>())
            captureWithWebView(embedUrl, streams, subs)
            val result = Captured(System.currentTimeMillis(), streams.distinct(), subs.distinct())
            if (result.streams.isNotEmpty()) cache[embedUrl] = result
            return result
        } finally {
            inflight.remove(embedUrl)
            myLatch.countDown()
        }
    }

    // Starts finding the video in the background, so it is ready when play is pressed
    private fun prefetch(embedUrl: String) {
        val fresh = cache[embedUrl]?.let { System.currentTimeMillis() - it.time < CACHE_MS } == true
        if (fresh || inflight.containsKey(embedUrl)) return
        Thread {
            try {
                runCapture(embedUrl)
            } catch (_: Exception) {
            }
        }.start()
    }

    // Opens the Vidy player page in a hidden browser and notes the video and subtitle addresses it asks for
    @SuppressLint("SetJavaScriptEnabled")
    private fun captureWithWebView(
        pageUrl: String,
        streams: MutableList<String>,
        subs: MutableList<String>,
    ) {
        val ctx = appContext ?: return
        val latch = CountDownLatch(1)
        val handler = Handler(Looper.getMainLooper())
        val settled = AtomicBoolean(false)
        val webViewHolder = arrayOfNulls<WebView>(1)

        handler.post {
            try {
                val wv = WebView(ctx)
                webViewHolder[0] = wv
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.mediaPlaybackRequiresUserGesture = false
                wv.settings.userAgentString = USER_AGENT
                wv.settings.blockNetworkImage = true
                wv.settings.loadsImagesAutomatically = false

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val url = request?.url?.toString() ?: return null
                        val path = url.substringBefore('?').lowercase()
                        if (path.endsWith(".m3u8") || path.endsWith(".mp4")) {
                            streams.add(url)
                            // Wait a moment for the other qualities, then finish
                            if (settled.compareAndSet(false, true)) {
                                handler.postDelayed({ latch.countDown() }, 1500)
                            }
                        } else if (path.endsWith(".vtt") || path.endsWith(".srt")) {
                            subs.add(url)
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        // Press play in case the player waits for it
                        val clickPlay = """
                            (function() {
                                var v = document.querySelector('video');
                                if (v) { v.muted = true; v.play(); }
                                var b = document.querySelector('button[aria-label*="lay" i], .play-button, .vjs-big-play-button, .plyr__control--overlaid');
                                if (b) { b.click(); }
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(clickPlay, null)
                        for (delay in longArrayOf(1000L, 2000L, 3500L, 5500L, 8000L)) {
                            handler.postDelayed({ view?.evaluateJavascript(clickPlay, null) }, delay)
                        }
                    }
                }

                wv.loadUrl(pageUrl, mapOf("Referer" to "$mainUrl/"))
            } catch (e: Exception) {
                latch.countDown()
            }
        }

        latch.await(22, TimeUnit.SECONDS)

        handler.post {
            try {
                webViewHolder[0]?.stopLoading()
                webViewHolder[0]?.destroy()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        // Set by ExamplePlugin when the plugin loads
        @Volatile
        var appContext: Context? = null

        // Results are kept for a few minutes, because video addresses stop working after a while
        private const val CACHE_MS = 4 * 60 * 1000L
        private val cache = java.util.concurrent.ConcurrentHashMap<String, Captured>()
        private val inflight = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()

        // If movie lists ever stop loading, replace this with your own free key from themoviedb.org
        private const val TMDB_URL = "https://api.themoviedb.org/3"
        private const val TMDB_KEY = "8476a7ab80ad76f0936744df0430e67c"
        private const val IMG_URL = "https://image.tmdb.org/t/p/w500"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}
