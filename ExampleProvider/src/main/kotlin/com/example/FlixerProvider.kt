package com.example

import android.util.Base64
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
import com.lagradost.cloudstream3.toNewSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class FlixerProvider : MainAPI() {

    override var mainUrl = "https://flixer.gd"
    override var name = "Flixer"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val apiBaseUrl = "https://plsdontscrapemelove.flixer.gd/api/tmdb"

    // The path is added after the API address. Every list is paged with &page=N
    override val mainPage = mainPageOf(
        "trending/all/day" to "Trending",
        "discover/movie?sort_by=popularity.desc" to "Popular Movies",
        "discover/tv?sort_by=popularity.desc" to "Popular TV Shows",
        "discover/movie?sort_by=primary_release_date.desc&vote_count.gte=10" to "Latest Movies",
        "discover/movie?sort_by=vote_average.desc&vote_count.gte=500" to "Top Rated Movies",
        "discover/tv?sort_by=vote_average.desc&vote_count.gte=300" to "Top Rated TV Shows",
    )

    private val hlsServer by lazy { FlixerHlsServer(app.baseClient) }

    private val apiHeaders: Map<String, String>
        get() = mapOf(
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "Accept" to "application/json, text/plain, */*",
        )

    // Headers for the video service API (lower case names replace the app's own defaults)
    private val vidrockHeaders: Map<String, String>
        get() = mapOf(
            "user-agent" to USER_AGENT,
            "referer" to "https://vidrock.net/",
            "origin" to "https://vidrock.net",
            "accept" to "application/json, text/plain, */*",
        )

    // The video servers refuse a normal browser name and any vidrock Referer,
    // so the first try uses a blank name and no Referer. The second try is the old way.
    private val bareHeaders: Map<String, String>
        get() = mapOf("user-agent" to " ")

    private val refererHeaders: Map<String, String>
        get() = mapOf(
            "user-agent" to USER_AGENT,
            "referer" to "https://vidrock.net/",
            "origin" to "https://vidrock.net",
        )

    // ============================== Helpers ==============================

    private fun JSONObject.str(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }

    private suspend fun api(pathAndQuery: String): JSONObject? {
        return try {
            JSONObject(app.get("$apiBaseUrl/$pathAndQuery", headers = apiHeaders).text)
        } catch (e: Exception) {
            null
        }
    }

    private fun parseResults(json: JSONObject?): List<SearchResponse> {
        val arr = json?.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optLong("id", 0L)
            if (id == 0L) continue
            val mediaType = item.str("media_type")
            if (mediaType == "person") continue
            val titleValue = item.str("title")
            val isMovie = mediaType == "movie" || (titleValue != null && mediaType != "tv")
            val displayTitle = titleValue ?: item.str("name") ?: continue
            val imagePath = item.str("poster_path") ?: item.str("backdrop_path")
            val poster = imagePath?.let { "$TMDB_IMAGE_BASE$it" }
            if (isMovie) {
                out.add(newMovieSearchResponse(displayTitle, "movie/$id", TvType.Movie) { this.posterUrl = poster })
            } else {
                out.add(newTvSeriesSearchResponse(displayTitle, "tv/$id", TvType.TvSeries) { this.posterUrl = poster })
            }
        }
        return out
    }

    private fun hasNextPage(json: JSONObject?, page: Int, count: Int): Boolean {
        val total = json?.optInt("total_pages", 0) ?: 0
        return if (total > 0) page < total else count > 0
    }

    // ============================== Home page ==============================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val separator = if (request.data.contains("?")) "&" else "?"
        val json = api("${request.data}${separator}page=$page") ?: return null
        val items = parseResults(json)
        return newHomePageResponse(request.name, items, hasNext = hasNextPage(json, page, items.size))
    }

    // ============================== Search ==============================

    // Search words:  type:movie  type:tv  sort:date  sort:rating  sort:title  genre:action,comedy
    // Words without a colon are the title. With no title, the list is browsed by those options.
    private suspend fun searchPage(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        var mediaType = "trending"
        var sortBy = "popularity.desc"
        val genreIds = mutableListOf<String>()

        val optionRegex = Regex("""(?i)(?:^|\s)(type|sort|genre):(\S+)""")
        for (m in optionRegex.findAll(query).toList()) {
            val key = m.groupValues[1].lowercase()
            val value = m.groupValues[2].lowercase()
            when (key) {
                "type" -> mediaType = when (value) {
                    "movie", "movies" -> "movie"
                    "tv", "show", "shows", "series" -> "tv"
                    else -> "trending"
                }
                "sort" -> sortBy = when (value) {
                    "date", "release", "new" -> "primary_release_date.desc"
                    "rating", "rated", "top" -> "vote_average.desc"
                    "title", "name" -> "original_title.asc"
                    else -> "popularity.desc"
                }
                "genre" -> for (g in value.split(",")) {
                    val id = GENRES.entries.firstOrNull { it.key.replace(" ", "").startsWith(g.replace("-", "").replace("_", "")) }?.value
                    if (id != null && id !in genreIds) genreIds.add(id)
                }
            }
        }
        val keywords = optionRegex.replace(query, " ").replace(Regex("""\s+"""), " ").trim()

        val path = if (keywords.isNotBlank()) {
            "search/multi?query=${URLEncoder.encode(keywords, "UTF-8")}&page=$page"
        } else {
            val genreParam = if (genreIds.isNotEmpty()) "&with_genres=${genreIds.joinToString(",")}" else ""
            when (mediaType) {
                "movie" -> "discover/movie?page=$page&sort_by=$sortBy$genreParam"
                "tv" -> "discover/tv?page=$page&sort_by=$sortBy$genreParam"
                else -> "trending/all/day?page=$page"
            }
        }
        val json = api(path)
        val items = parseResults(json)
        return Pair(items, hasNextPage(json, page, items.size))
    }

    // Older app versions use this one (first page only)
    override suspend fun search(query: String): List<SearchResponse>? = searchPage(query, 1).first

    // Newer app versions use this one, so search results can be scrolled page after page
    override suspend fun search(query: String, page: Int): SearchResponseList? =
        searchPage(query, page).first.toNewSearchResponseList()

    // ============================== Details ==============================

    override suspend fun load(url: String): LoadResponse? {
        // The app may add the site address in front of our link, so find "movie/123" or "tv/123" inside it
        val match = Regex("""(movie|tv)/(\d+)""").find(url) ?: return null
        val type = match.groupValues[1]
        val id = match.groupValues[2]
        val isMovie = type == "movie"

        val details = api("$type/$id") ?: return null

        val title = details.str("title") ?: details.str("name") ?: return null
        val imagePath = details.str("poster_path") ?: details.str("backdrop_path")
        val poster = imagePath?.let { "$TMDB_IMAGE_BASE$it" }
        val backdrop = details.str("backdrop_path")?.let { "$TMDB_IMAGE_BASE$it" }
        val yearValue: Int? = (details.str("release_date") ?: details.str("first_air_date"))
            ?.take(4)?.toIntOrNull()
        val plotText: String = details.str("overview") ?: ""

        val genres = mutableListOf<String>()
        val genreArr = details.optJSONArray("genres")
        if (genreArr != null) {
            for (i in 0 until genreArr.length()) {
                genreArr.optJSONObject(i)?.str("name")?.let { genres.add(it) }
            }
        }

        if (isMovie) {
            return newMovieLoadResponse(title, "movie/$id", TvType.Movie, "movie|$id||") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plotText
                this.year = yearValue
                this.tags = genres
            }
        }

        val episodes = mutableListOf<Episode>()
        val seasonArr = details.optJSONArray("seasons")
        val seasonList = mutableListOf<Pair<Int, Int>>() // season number to episode count
        if (seasonArr != null) {
            for (i in 0 until seasonArr.length()) {
                val s = seasonArr.optJSONObject(i) ?: continue
                seasonList.add(Pair(s.optInt("season_number", 0), s.optInt("episode_count", 0)))
            }
        }
        val validSeasons = seasonList.filter { it.first > 0 && it.second > 0 }
            .ifEmpty { seasonList.filter { it.second > 0 } }

        for ((seasonNum, count) in validSeasons) {
            var loaded = false
            val seasonJson = api("tv/$id/season/$seasonNum")
            val epArr = seasonJson?.optJSONArray("episodes")
            if (epArr != null && epArr.length() > 0) {
                for (j in 0 until epArr.length()) {
                    val ep = epArr.optJSONObject(j) ?: continue
                    val epNum = ep.optInt("episode_number", 0)
                    if (epNum <= 0) continue
                    val epName = ep.str("name") ?: "Episode $epNum"
                    val still = ep.str("still_path")?.let { "$TMDB_IMAGE_BASE$it" }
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
                    loaded = true
                }
            }
            if (!loaded) {
                for (epNum in 1..count) {
                    episodes.add(
                        newEpisode("tv|$id|$seasonNum|$epNum") {
                            this.name = "Episode $epNum"
                            this.season = seasonNum
                            this.episode = epNum
                        },
                    )
                }
            }
        }

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode("tv|$id|1|1") {
                    this.name = "Episode 1"
                    this.season = 1
                    this.episode = 1
                },
            )
        }

        return newTvSeriesLoadResponse(title, "tv/$id", TvType.TvSeries, episodes.distinctBy { it.data }) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plotText
            this.year = yearValue
            this.tags = genres
        }
    }

    // ============================== Video links ==============================

    private fun decryptVidrock(b64url: String): String {
        return runCatching {
            val decoded = Base64.decode(b64url, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (decoded.size < 28) return@runCatching ""
            val iv = decoded.copyOfRange(0, 12)
            val ciphertextAndTag = decoded.copyOfRange(12, decoded.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val keySpec = SecretKeySpec(VIDROCK_AES_KEY, "AES")
            val gcmSpec = GCMParameterSpec(128, iv)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
            val plaintext = cipher.doFinal(ciphertextAndTag)
            String(plaintext, Charsets.UTF_8)
        }.getOrDefault("")
    }

    private suspend fun addSubtitles(arrayText: String, preferFile: Boolean, subtitleCallback: (SubtitleFile) -> Unit) {
        val arr = JSONArray(arrayText)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val file = o.str("file")
            val url = o.str("url")
            val subUrl = (if (preferFile) file ?: url else url ?: file) ?: continue
            val label = o.str("display") ?: o.str("label") ?: o.str("language") ?: "Subtitle"
            subtitleCallback(newSubtitleFile(label, subUrl))
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // The app may add the site address in front of our data, so search for the part we need
        val m = Regex("""(movie|tv)\|(\d+)\|(\d*)\|(\d*)""").find(data) ?: return false
        val isMovie = m.groupValues[1] == "movie"
        val id = m.groupValues[2]
        val season = m.groupValues[3].ifBlank { "1" }
        val ep = m.groupValues[4].ifBlank { "1" }
        val path = if (isMovie) "movie/$id" else "tv/$id/$season/$ep"

        // Subtitles
        try {
            val wyzieUrl = if (isMovie) {
                "https://vidfast.pro/wyzie?id=$id"
            } else {
                "https://vidfast.pro/wyzie?id=$id&season=$season&episode=$ep"
            }
            val text = app.get(wyzieUrl, headers = apiHeaders + mapOf("Referer" to "https://vidfast.pro/")).text
            addSubtitles(text, false, subtitleCallback)
        } catch (_: Exception) {
        }
        try {
            val text = app.get("https://sub.vdrk.site/v2/$path", headers = apiHeaders + mapOf("Referer" to "https://vidrock.ru/")).text
            addSubtitles(text, true, subtitleCallback)
        } catch (_: Exception) {
        }

        // Servers
        val dbg = java.util.Collections.synchronizedList(mutableListOf<String>())
        var found = false

        var serversFound: JSONObject? = null
        for (base in VIDROCK_BASES) {
            try {
                val res = app.get(
                    "$base/api/$path",
                    headers = vidrockHeaders + mapOf("referer" to "$base/", "origin" to base),
                )
                val text = res.text.trim()
                if (text.startsWith("{")) {
                    serversFound = JSONObject(text)
                    dbg.add("$base api=${res.code} ok")
                    break
                }
                dbg.add("$base api=${res.code} not json: ${text.take(30).replace("\n", " ")}")
            } catch (e: Exception) {
                dbg.add("$base err=${e.message?.take(40)}")
            }
        }
        val servers = serversFound

        if (servers != null) {
            val names = mutableListOf<String>()
            val keys = servers.keys()
            while (keys.hasNext()) names.add(keys.next())

            val results = coroutineScope {
                names.map { serverName ->
                    async(Dispatchers.IO) {
                        try {
                            val dto = servers.optJSONObject(serverName)
                            val encrypted = dto?.str("url")
                            if (encrypted == null) {
                                dbg.add("$serverName: no url")
                                false
                            } else {
                                val streamUrl = decryptVidrock(encrypted)
                                if (streamUrl.isBlank()) {
                                    dbg.add("$serverName: decrypt failed len=${encrypted.length}")
                                    false
                                } else {
                                    val ok = emitServer(serverName, streamUrl, callback, dbg)
                                    dbg.add("$serverName: ok=$ok")
                                    ok
                                }
                            }
                        } catch (e: Exception) {
                            dbg.add("$serverName err=${e.message?.take(40)}")
                            false
                        }
                    }
                }.awaitAll()
            }
            if (results.any { it }) found = true
        }

        // VidSrc (best effort)
        try {
            var got = false
            loadExtractor("https://vidsrc.to/embed/$path", "https://vidsrc.to/", subtitleCallback) {
                got = true
                callback(it)
            }
            if (got) found = true
            dbg.add("vidsrc=$got")
        } catch (e: Exception) {
            dbg.add("vidsrc err=${e.message?.take(40)}")
        }

        val hidden = dbg.filter { it.startsWith("FAIL ") }
        if (found && hidden.isNotEmpty()) {
            // Tells which servers were hidden and why (not a playable link)
            callback(
                newExtractorLink(name, "Info: hidden servers ${hidden.joinToString(" | ") { it.removePrefix("FAIL ") }}", "https://example.com/info.m3u8", ExtractorLinkType.M3U8) {
                    this.quality = 0
                },
            )
        }

        if (!found) {
            // Nothing worked: show a note in the link list so we can see why
            callback(
                newExtractorLink(name, "DEBUG ${dbg.joinToString(" | ")}", "https://example.com/debug.m3u8", ExtractorLinkType.M3U8) {
                    this.quality = 0
                },
            )
            found = true
        }
        return found
    }

    private fun isFileUrl(url: String): Boolean {
        val lower = url.substringBefore('?').lowercase()
        return lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm")
    }

    private class LaneFetch(val text: String?, val headers: Map<String, String>?, val note: String)

    // Header sets to try, in order: blank name (what the servers want), normal name, and the old way
    private val headerSets: List<Pair<String, Map<String, String>>>
        get() = listOf(
            "blank" to bareHeaders,
            "ua" to mapOf("user-agent" to USER_AGENT),
            "ref" to refererHeaders,
        )

    // Checks the first address inside a playlist, so a server that opens its playlist but refuses its video is found
    private suspend fun probeFirstUri(masterUrl: String, text: String, h: Map<String, String>): String? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("#EXTM3U")) return null
        val uri = trimmed.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return null
        val full = masterUrl.toHttpUrlOrNull()?.resolve(uri)?.toString() ?: return null
        return try {
            val r = app.get(full, headers = h + mapOf("range" to "bytes=0-0"))
            if (r.code in 200..299) "ok" else "HTTP ${r.code}"
        } catch (e: Exception) {
            "err ${e.message?.take(20)}"
        }
    }

    private suspend fun fetchLane(url: String): LaneFetch {
        val notes = mutableListOf<String>()
        for ((label, h) in headerSets) {
            try {
                val r = app.get(url, headers = h)
                if (r.code !in 200..299 || r.text.isBlank()) {
                    notes.add("$label:HTTP ${r.code}")
                    continue
                }
                val probe = probeFirstUri(url, r.text, h)
                if (probe == null || probe == "ok") return LaneFetch(r.text, h, "$label ok")
                notes.add("$label:list ok, video $probe")
            } catch (e: Exception) {
                notes.add("$label:err ${e.message?.take(20)}")
            }
        }
        return LaneFetch(null, null, notes.joinToString(", "))
    }

    private fun toOkHeaders(map: Map<String, String>): Headers =
        Headers.Builder().apply { map.forEach { (k, v) -> set(k, v) } }.build()

    // HLS (also covers streams with a disguised file ending): play it through the local proxy
    private suspend fun emitHls(
        serverName: String,
        url: String,
        headerMap: Map<String, String>,
        master: String?,
        callback: (ExtractorLink) -> Unit,
    ) {
        val okHeaders = toOkHeaders(headerMap)
        val heights = mutableListOf<Int>()
        if (master != null && master.contains("#EXT-X-STREAM-INF")) {
            Regex("""RESOLUTION=\d+x(\d+)""").findAll(master).forEach { mm ->
                val h = mm.groupValues[1].toIntOrNull()
                if (h != null && h !in heights) heights.add(h)
            }
        }
        heights.sortDescending()

        callback(
            newExtractorLink(name, "$serverName Auto", hlsServer.proxyMasterUrl(url, okHeaders, "auto"), ExtractorLinkType.M3U8) {
                this.quality = heights.firstOrNull() ?: 0
            },
        )
        for (h in heights) {
            callback(
                newExtractorLink(name, "$serverName ${h}p", hlsServer.proxyMasterUrl(url, okHeaders, h.toString()), ExtractorLinkType.M3U8) {
                    this.quality = h
                },
            )
        }
    }

    private suspend fun emitServer(
        serverName: String,
        streamUrl: String,
        callback: (ExtractorLink) -> Unit,
        dbg: MutableList<String>,
    ): Boolean {
        // A plain video file
        if (isFileUrl(streamUrl)) {
            callback(
                newExtractorLink(name, "$serverName Direct", streamUrl, ExtractorLinkType.VIDEO) {
                    this.quality = 0
                    this.headers = bareHeaders
                },
            )
            return true
        }

        val lane = fetchLane(streamUrl)
        if (lane.text == null || lane.headers == null) {
            // This server cannot be opened from the app, so it is not shown as a link
            dbg.add("FAIL $serverName (${lane.note})")
            return false
        }
        val text = lane.text.trim()
        val usedHeaders = lane.headers

        // A list of files with their sizes: [{"resolution":720,"url":"..."}]
        if (text.startsWith("[")) {
            var any = false
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.str("url") ?: continue
                val res = o.optInt("resolution", 0)
                val label = if (res > 0) "$serverName ${res}p" else serverName
                if (isFileUrl(url)) {
                    callback(
                        newExtractorLink(name, label, url, ExtractorLinkType.VIDEO) {
                            this.quality = res
                            this.headers = usedHeaders
                        },
                    )
                } else {
                    callback(
                        newExtractorLink(name, label, hlsServer.proxyMasterUrl(url, toOkHeaders(usedHeaders), null), ExtractorLinkType.M3U8) {
                            this.quality = res
                        },
                    )
                }
                any = true
            }
            return any
        }

        emitHls(serverName, streamUrl, usedHeaders, text, callback)
        return true
    }

    companion object {
        private const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p/w500"

        // The service moved to vidrock.net; the old address is kept as a second try
        private val VIDROCK_BASES = listOf("https://vidrock.net", "https://vidrock.ru")
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val VIDROCK_AES_KEY = "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        // Genre names (no spaces, lower case) to TMDB genre ids
        private val GENRES = mapOf(
            "action" to "28", "adventure" to "12", "animation" to "16", "comedy" to "35",
            "crime" to "80", "documentary" to "99", "drama" to "18", "family" to "10751",
            "fantasy" to "14", "history" to "36", "horror" to "27", "music" to "10402",
            "mystery" to "9648", "romance" to "10749", "sciencefiction" to "878", "scifi" to "878",
            "tvmovie" to "10770", "thriller" to "53", "war" to "10752", "western" to "37",
        )
    }
}
