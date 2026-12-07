package com.example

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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.toNewSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class PornhubProvider : MainAPI() {

    // To use a mirror (for example https://www.pornhub.org), change this address
    override var mainUrl = "https://www.pornhub.com"
    override var name = "Pornhub"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)

    // The path is added after the site address. Every list is paged with &page=N
    override val mainPage = mainPageOf(
        "video?o=ht" to "Hot / Trending",
        "video?o=mr" to "Newest",
        "video?o=tr" to "Top Rated",
        "video?o=mv" to "Most Viewed",
        "video?o=lg" to "Longest",
        "gay/video?o=mr" to "Gay (Newest)",
        "transgender?o=mr" to "Transgender (Newest)",
    )

    private val baseHeaders: Map<String, String>
        get() = mapOf("Referer" to "$mainUrl/")

    @Volatile
    private var categoryCache: List<Pair<String, String>> = DEFAULT_CATEGORIES

    @Volatile
    private var categoriesFetched = false

    // ============================== Helpers ==============================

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

    private fun parseListing(doc: Document): List<SearchResponse> {
        // Remove the "recommended" boxes, so only the real list is read
        try {
            doc.select(
                "div#recommendedVideosBox, div.recommendedVideos, section.recommendedVideos, " +
                    "div.videoSectionWrapper:has(h2:matches((?i)recommended)), div.featured-video",
            ).remove()
        } catch (_: Exception) {
        }

        val specific = doc.select(
            "ul#videoSearchResult li.pcVideoListItem[data-video-vkey], " +
                "ul#videoSearchResult li[data-video-id][data-video-vkey], " +
                "ul#videoSearchResult li.videoBox, " +
                "#searchVideos li[data-video-vkey], " +
                "div.searchPageVideos li.pcVideoListItem",
        )
        val elements = if (specific.isNotEmpty()) {
            specific
        } else {
            doc.select(
                "li.pcVideoListItem[data-video-vkey], " +
                    "li[data-video-id][data-video-vkey], " +
                    "li.pcVideoListItem, " +
                    "li.videoBox, " +
                    "li.js-popvideoblock, " +
                    "ul#videoSearchResult li, " +
                    "#searchVideos li",
            )
        }
        return parseVideoCards(elements)
    }

    private fun parseVideoCards(elements: Iterable<Element>): List<SearchResponse> =
        elements.mapNotNull { element ->
            val linkElement = element.selectFirst("a[href*='/view_video.php']")
                ?: element.selectFirst("a[href*='viewkey=']")
                ?: return@mapNotNull null
            val href = linkElement.attr("href")
            val key = VIEWKEY_REGEX.find(href)?.groupValues?.get(1)
            val url = if (key != null) "$mainUrl/view_video.php?viewkey=$key" else absUrl(href)

            val imageElement = element.selectFirst("img")

            val titleLink = element.selectFirst(
                ".vidTitleWrapper a[href*='/view_video.php'], " +
                    ".vidTitleWrapper a[href*='viewkey='], " +
                    "span.title a[href*='/view_video.php'], " +
                    "span.title a[href*='viewkey='], " +
                    "a.thumbnailTitle[href*='/view_video.php'], " +
                    "a.thumbnailTitle[href*='viewkey='], " +
                    ".vidTitleWrapper a, " +
                    "span.title a, " +
                    "a.thumbnailTitle",
            )
            val videoTitleAttrLink = element.selectFirst(
                "a[href*='/view_video.php'][title], a[href*='viewkey='][title]",
            )

            val title: String = titleLink?.attr("title")?.takeIf { it.isNotBlank() }
                ?: titleLink?.text()?.takeIf { it.isNotBlank() }
                ?: videoTitleAttrLink?.attr("title")?.takeIf { it.isNotBlank() }
                ?: imageElement?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: imageElement?.attr("title")?.takeIf { it.isNotBlank() }
                ?: linkElement.attr("title").takeIf { it.isNotBlank() }
                ?: linkElement.text().takeIf { it.isNotBlank() }
                ?: return@mapNotNull null

            val thumb: String? = if (imageElement == null) null else extractListingThumbnail(imageElement)

            newMovieSearchResponse(title.trim(), url, TvType.NSFW) {
                this.posterUrl = thumb
            }
        }.distinctBy { it.url }

    private fun extractListingThumbnail(image: Element): String? {
        stableThumbnailUrl(image.attr("data-path"))?.let { return it }

        return image.attr("abs:data-image")
            .ifEmpty { image.attr("abs:data-mediumthumb") }
            .ifEmpty { image.attr("abs:data-thumb_url") }
            .ifEmpty { image.attr("abs:data-src") }
            .ifEmpty { image.attr("abs:src") }
            .takeIf { it.isNotEmpty() && !it.startsWith("data:") && !it.contains("blank.gif") }
    }

    private fun stableThumbnailUrl(dataPath: String?): String? {
        if (dataPath.isNullOrBlank()) return null

        val normalized = dataPath.replace("{index}", "0")
        val absoluteUrl = when {
            normalized.startsWith("https://") -> normalized
            normalized.startsWith("//") -> "https:$normalized"
            normalized.startsWith("/") -> "$IMAGE_BASE_URL$normalized"
            else -> return null
        }

        val parsedUrl = absoluteUrl.toHttpUrlOrNull() ?: return null
        if (parsedUrl.host != IMAGE_HOST) return null

        val sourcePath = parsedUrl.encodedPath.substringBefore("/plain/")
        if (!STABLE_IMAGE_PATH_REGEX.matches(sourcePath)) return null

        return parsedUrl
            .newBuilder()
            .encodedPath(sourcePath)
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }

    private suspend fun fetchListing(url: String): List<SearchResponse> {
        return try {
            val res = app.get(url, headers = baseHeaders, cookies = AGE_COOKIES)
            parseListing(Jsoup.parse(res.text, url))
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ============================== Home page ==============================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "$mainUrl/${request.data}${separator}page=$page"
        val items = fetchListing(url)
        // Keep going until a page comes back empty, so lists never stop early
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    // ============================== Search ==============================

    private class Spec {
        var keywords = ""
        var sort = ""
        var production = ""
        var hd = false
        var orientation = ""
        var category = ""
        var section = "public"
        var profileType = ""
        var profileName = ""
    }

    private fun parseQuery(raw: String): Spec {
        val spec = Spec()
        var rest = raw.trim()

        val optionRegex = Regex("""(?i)(?:^|\s)(sort|prod|hd|orient|cat|section):(\S+)""")
        for (m in optionRegex.findAll(rest).toList()) {
            val key = m.groupValues[1].lowercase()
            val value = m.groupValues[2].lowercase()
            when (key) {
                "sort" -> spec.sort = when (value) {
                    "mr", "new", "newest", "recent" -> "mr"
                    "mv", "views", "viewed" -> "mv"
                    "tr", "rated", "top" -> "tr"
                    "ht", "hot", "trending" -> "ht"
                    "lg", "long", "longest" -> "lg"
                    "md", "discussed" -> "md"
                    else -> ""
                }
                "prod" -> spec.production = when (value) {
                    "pro", "professional" -> "professional"
                    "amateur", "homemade" -> "homemade"
                    else -> ""
                }
                "hd" -> spec.hd = value != "0"
                "orient" -> spec.orientation = when (value) {
                    "gay" -> "gay"
                    "trans", "transgender" -> "transgender"
                    else -> ""
                }
                "cat" -> spec.category = m.groupValues[2]
                "section" -> spec.section = if (value.startsWith("all")) "videos" else "public"
            }
        }
        rest = optionRegex.replace(rest, " ").replace(Regex("""\s+"""), " ").trim()

        val profile = Regex("""(?i)^(user|model|pornstar|channel)\s*:\s*(.+)$""").find(rest)
        if (profile != null) {
            spec.profileType = profile.groupValues[1].lowercase()
            spec.profileName = profile.groupValues[2].trim()
        } else {
            spec.keywords = rest.replace(Regex("""[/?#]"""), " ").replace(Regex("""\s+"""), " ").trim()
        }
        return spec
    }

    private fun normalizeName(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    private fun findCategoryId(list: List<Pair<String, String>>, wanted: String): String? {
        list.firstOrNull { normalizeName(it.first) == wanted }?.let { return it.second.ifEmpty { null } }
        list.firstOrNull { normalizeName(it.first).startsWith(wanted) }?.let { return it.second.ifEmpty { null } }
        list.firstOrNull { normalizeName(it.first).contains(wanted) }?.let { return it.second.ifEmpty { null } }
        return null
    }

    private suspend fun resolveCategoryId(input: String): String? {
        val wanted = normalizeName(input)
        if (wanted.isEmpty()) return null
        if (wanted.all { it.isDigit() }) return wanted
        findCategoryId(categoryCache, wanted)?.let { return it }

        if (!categoriesFetched) {
            categoriesFetched = true
            try {
                val res = app.get("$mainUrl/categories", headers = baseHeaders, cookies = AGE_COOKIES)
                val doc = Jsoup.parse(res.text, "$mainUrl/categories")
                val parsed = mutableListOf<Pair<String, String>>()
                for (element in doc.select("ul#categoriesWorldMenu li a, ul#categoriesListSection li a, div.category-wrapper a")) {
                    val catName = element.text().trim()
                    val href = element.attr("href")
                    val id = absUrl(href).toHttpUrlOrNull()?.queryParameter("c")
                        ?: href.substringAfter("c=", "").substringBefore('&')
                    if (catName.isNotEmpty() && id.isNotEmpty() && parsed.none { it.second == id }) {
                        parsed.add(catName to id)
                    }
                }
                if (parsed.size > 1) categoryCache = parsed
            } catch (_: Exception) {
            }
            findCategoryId(categoryCache, wanted)?.let { return it }
        }
        return null
    }

    private suspend fun buildSearchUrl(spec: Spec, page: Int): String? {
        // User / model / pornstar / channel video lists
        if (spec.profileType.isNotEmpty()) {
            val username = spec.profileName.trim().lowercase().replace(' ', '-')
            if (username.isBlank()) return null
            val subPath = when (spec.profileType) {
                "model" -> "model/$username/videos"
                "pornstar" -> "pornstar/$username/videos"
                "channel" -> "channels/$username/videos"
                else -> if (spec.section == "public") "users/$username/videos/public" else "users/$username/videos"
            }
            return "$mainUrl/$subPath".toHttpUrl().newBuilder().apply {
                addQueryParameter("page", page.toString())
                if (spec.sort.isNotBlank()) addQueryParameter("o", spec.sort)
            }.build().toString()
        }

        // Keyword search
        if (spec.keywords.isNotBlank()) {
            val searchPath = if (spec.orientation == "gay") "$mainUrl/gay/video/search" else "$mainUrl/video/search"
            return searchPath.toHttpUrl().newBuilder().apply {
                addQueryParameter("search", spec.keywords)
                addQueryParameter("page", page.toString())
                // Pornhub only accepts these sorts on the search page
                if (spec.sort in setOf("mr", "mv", "tr", "lg")) addQueryParameter("o", spec.sort)
                if (spec.production.isNotBlank()) addQueryParameter("p", spec.production)
                if (spec.hd) addQueryParameter("hd", "1")
            }.build().toString()
        }

        // No keywords: browse the catalog (category, sort, orientation, ...)
        val categoryId = if (spec.category.isNotBlank()) resolveCategoryId(spec.category) else null
        val baseCatalog = when (spec.orientation) {
            "gay" -> "$mainUrl/gay/video"
            "transgender" -> "$mainUrl/transgender"
            else -> "$mainUrl/video"
        }
        return baseCatalog.toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            if (!categoryId.isNullOrBlank()) addQueryParameter("c", categoryId)
            if (spec.sort.isNotBlank()) addQueryParameter("o", spec.sort)
            if (spec.production.isNotBlank()) addQueryParameter("p", spec.production)
            if (spec.hd) addQueryParameter("hd", "1")
        }.build().toString()
    }

    private suspend fun searchPage(query: String, page: Int): List<SearchResponse> {
        return try {
            val spec = parseQuery(query)
            val url = buildSearchUrl(spec, page) ?: return emptyList()
            fetchListing(url)
        } catch (e: Exception) {
            emptyList()
        }
    }

    // Older app versions use this one (first page only)
    override suspend fun search(query: String): List<SearchResponse>? = searchPage(query, 1)

    // Newer app versions use this one, so search results can be scrolled page after page
    override suspend fun search(query: String, page: Int): SearchResponseList? =
        searchPage(query, page).toNewSearchResponseList()

    // ============================== Details ==============================

    override suspend fun load(url: String): LoadResponse? {
        val key = VIEWKEY_REGEX.find(url)?.groupValues?.get(1)
        val pageUrl = if (key != null) "$mainUrl/view_video.php?viewkey=$key" else absUrl(url)

        val res = app.get(pageUrl, headers = baseHeaders, cookies = AGE_COOKIES)
        val html = res.text
        val doc = Jsoup.parse(html, pageUrl)
        val flash = parseFlashvarsObject(html)

        val title = doc.selectFirst("h1.title span.inlineFree, h1.title, .video-wrapper h1")?.text()?.takeIf { it.isNotBlank() }
            ?: flash?.optString("video_title")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: "Pornhub Video"

        val jsonLd = doc.selectFirst("script[type=application/ld+json]")?.data().orEmpty()
        val uploader: String? = JSON_LD_AUTHOR_REGEX.find(jsonLd)?.groupValues?.getOrNull(1)
            ?: doc.selectFirst("div.userInfo a.usernameWrap, a.bolded[href*='/users/'], a.bolded[href*='/model/']")?.text()

        val views = doc.selectFirst("div.ratingInfo div.views span.count, span.views .count")?.text().orEmpty()
        val rating = doc.selectFirst("span.percent")?.text().orEmpty()

        val poster: String? = doc.selectFirst("meta[name=twitter:image]")?.attr("content")?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotEmpty() }
            ?: flash?.optString("image_url")?.takeIf { it.isNotEmpty() }

        val plotText = buildString {
            if (!uploader.isNullOrBlank()) append("Uploader: ").append(uploader).append("\n")
            if (views.isNotEmpty()) append("Views: ").append(views).append("\n")
            if (rating.isNotEmpty()) append("Rating: ").append(rating).append("\n")
        }.trim()

        val tags = extractCategories(doc, html)
        val yearValue: Int? = PUBLISHED_DATE_REGEX.find(html)?.groupValues?.getOrNull(1)?.take(4)?.toIntOrNull()

        return newMovieLoadResponse(title, pageUrl, TvType.NSFW, pageUrl) {
            this.posterUrl = poster
            this.plot = plotText
            this.tags = tags
            this.year = yearValue
        }
    }

    private fun extractCategories(doc: Document, html: String): List<String> {
        val fromDom = doc.select("div.categoriesWrapper a[href*='/video?c='], div.tagsWrapper a.item")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (fromDom.isNotEmpty()) return fromDom

        val categories = CATEGORIES_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return emptyList()
        return categories.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    // ============================== Video links ==============================

    private class MediaDef(val format: String?, val quality: Int?, val videoUrl: String?)

    private fun qualityOf(o: JSONObject): Int? {
        val q = o.opt("quality")
        val fromQuality: Int? = when (q) {
            null -> null
            JSONObject.NULL -> null
            is JSONArray -> (0 until q.length())
                .mapNotNull { q.opt(it)?.toString()?.filter { c -> c.isDigit() }?.toIntOrNull() }
                .firstOrNull { it > 0 }
            else -> q.toString().filter { it.isDigit() }.toIntOrNull()
        }
        return fromQuality ?: o.optInt("height", 0).takeIf { it > 0 }
    }

    private fun parseFlashvarsObject(html: String): JSONObject? {
        for (m in FLASHVARS_REGEX.findAll(html)) {
            try {
                return JSONObject(m.groupValues[1])
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun parseMediaDefinitions(html: String): List<MediaDef> {
        val flash = parseFlashvarsObject(html) ?: return emptyList()
        val arr = flash.optJSONArray("mediaDefinitions") ?: return emptyList()
        val out = mutableListOf<MediaDef>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val fmt = if (o.isNull("format")) null else o.optString("format")
            val url = if (o.isNull("videoUrl")) null else o.optString("videoUrl")
            out.add(MediaDef(fmt, qualityOf(o), url))
        }
        return out
    }

    private suspend fun emitLink(
        label: String,
        url: String,
        quality: Int,
        type: ExtractorLinkType,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback(
            newExtractorLink(name, label, url, type) {
                this.referer = "$mainUrl/"
                this.quality = quality
                this.headers = mapOf("Referer" to "$mainUrl/")
            },
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val key = VIEWKEY_REGEX.find(data)?.groupValues?.get(1)
        val pageUrl = if (key != null) "$mainUrl/view_video.php?viewkey=$key" else absUrl(data)

        val res = try {
            app.get(pageUrl, headers = baseHeaders, cookies = AGE_COOKIES)
        } catch (e: Exception) {
            return false
        }
        val html = res.text
        val doc = Jsoup.parse(html, pageUrl)
        val defs = parseMediaDefinitions(html)

        val seen = HashSet<String>()
        var found = false

        // 1. MP4 files, from the site's media address
        val mediaEndpoint = defs.firstOrNull {
            it.format.equals("mp4", ignoreCase = true) && it.videoUrl?.contains("/video/get_media") == true
        }?.videoUrl
        if (mediaEndpoint != null) {
            try {
                val cookieMap = AGE_COOKIES + res.cookies
                val text = app.get(mediaEndpoint, headers = baseHeaders, cookies = cookieMap).text
                val arr = JSONArray(text)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("videoUrl").replace("&amp;", "&")
                    if (!url.startsWith("http")) continue
                    if (!url.substringBefore('?').endsWith(".mp4", ignoreCase = true)) continue
                    val q = qualityOf(o)
                        ?: RESOLUTION_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: continue
                    if (seen.add(url)) {
                        emitLink("${q}p (MP4)", url, q, ExtractorLinkType.VIDEO, callback)
                        found = true
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 2. MP4 files written directly in the page
        val metaUrls = doc.select("meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url], meta[name=twitter:player:stream]")
            .map { it.attr("content").trim() }
        val tagUrls = doc.select("video source[src*='.mp4'], video[src*='.mp4']")
            .map { it.attr("abs:src").ifEmpty { it.attr("src") }.trim() }
        for (raw in (metaUrls + tagUrls)) {
            val url = raw.replace("&amp;", "&")
            if (url.isEmpty() || !url.substringBefore('?').endsWith(".mp4", ignoreCase = true)) continue
            if (!seen.add(url)) continue
            val q = RESOLUTION_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
            emitLink(if (q != null) "${q}p (MP4)" else "Direct MP4", url, q ?: 0, ExtractorLinkType.VIDEO, callback)
            found = true
        }

        // 3. HLS streams (the main list, then every quality inside it)
        val hlsDefs = defs.filter { def ->
            val url = def.videoUrl.orEmpty()
            url.startsWith("http") &&
                !url.contains("/video/get_media") &&
                (def.format.equals("hls", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true))
        }
        for (def in hlsDefs) {
            val masterUrl = def.videoUrl ?: continue
            val q = def.quality ?: RESOLUTION_REGEX.find(masterUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()

            if (seen.add(masterUrl)) {
                emitLink(if (q != null) "${q}p (HLS)" else "HLS", masterUrl, q ?: 0, ExtractorLinkType.M3U8, callback)
                found = true
            }

            val master = try {
                app.get(masterUrl, headers = baseHeaders).text
            } catch (e: Exception) {
                null
            }
            if (master != null && master.contains("#EXT-X-STREAM-INF")) {
                val lines = master.lines()
                var i = 0
                while (i < lines.size) {
                    val line = lines[i].trim()
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        val height = HLS_HEIGHT_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        var j = i + 1
                        while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                        if (j < lines.size) {
                            val variant = masterUrl.toHttpUrlOrNull()?.resolve(lines[j].trim())?.toString()
                            if (variant != null && seen.add(variant)) {
                                emitLink(
                                    if (height != null) "${height}p (HLS)" else "HLS",
                                    variant,
                                    height ?: 0,
                                    ExtractorLinkType.M3U8,
                                    callback,
                                )
                                found = true
                            }
                        }
                        i = j
                    }
                    i++
                }
            }
        }

        return found
    }

    companion object {
        private const val IMAGE_BASE_URL = "https://ei.phncdn.com"
        private const val IMAGE_HOST = "ei.phncdn.com"

        private val AGE_COOKIES = mapOf(
            "accessAgeDisclaimerPH" to "1",
            "hasVisited" to "1",
            "age_verified" to "1",
            "platform" to "pc",
        )

        private val VIEWKEY_REGEX = Regex("""viewkey=([A-Za-z0-9]+)""")
        private val FLASHVARS_REGEX = Regex(
            """var\s+flashvars_\d+\s*=\s*(\{.*?\});""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val CATEGORIES_REGEX = Regex(
            """['"]categories_in_video['"]\s*:\s*['"]([^'"]+)['"]""",
        )
        private val PUBLISHED_DATE_REGEX = Regex(
            """['"]video_date_published['"]\s*:\s*['"](\d{8})['"]""",
        )
        private val JSON_LD_AUTHOR_REGEX = Regex(
            """"author"\s*:\s*"([^"]+)"""",
        )
        private val RESOLUTION_REGEX = Regex(
            """(?:^|[^0-9])(2160|1440|1080|720|480|360|240)[pP]?""",
            RegexOption.IGNORE_CASE,
        )
        private val HLS_HEIGHT_REGEX = Regex("""RESOLUTION=\d+x(\d+)""")
        private val STABLE_IMAGE_PATH_REGEX = Regex(
            """.*\.(?:jpe?g|png|webp)$""",
            RegexOption.IGNORE_CASE,
        )

        private val DEFAULT_CATEGORIES: List<Pair<String, String>> = listOf(
            "Amateur" to "3", "Anal" to "35", "Asian" to "1", "BBW" to "6", "Babysitter" to "89",
            "Behind The Scenes" to "141", "Big Ass" to "4", "Big Dick" to "8", "Big Tits" to "7",
            "Blonde" to "9", "Blowjob" to "13", "Bondage" to "10", "Brunette" to "11", "Casting" to "90",
            "Celebrity" to "12", "College" to "79", "Compilation" to "105", "Cosplay" to "201",
            "Creampie" to "15", "Cumshot" to "16", "Double Penetration" to "72", "Ebony" to "17",
            "Euro" to "59", "Exclusive" to "111", "Feet" to "93", "Fetish" to "18", "Fist" to "94",
            "For Women" to "73", "Funny" to "20", "Gangbang" to "80", "Hardcore" to "21",
            "HD Porn" to "38", "Hentai" to "36", "Interracial" to "25", "Japanese" to "108",
            "Korean" to "109", "Lesbian" to "27", "Massage" to "78", "Masturbation" to "22",
            "Mature" to "28", "MILF" to "29", "Muscular" to "562", "Music" to "205",
            "Old/Young" to "67", "Parody" to "84", "Party" to "81", "Pissing" to "24",
            "Pornstar" to "91", "POV" to "41", "Public" to "23", "Reality" to "43", "Redhead" to "42",
            "Roleplay" to "86", "Romantic" to "512", "Rough Sex" to "69", "School" to "88",
            "SFW" to "181", "Small Tits" to "53", "Solo" to "482", "Squirt" to "65",
            "Striptease" to "33", "Tattooed" to "542", "Teen" to "37", "Threesome" to "63",
            "Toys" to "492", "Transgender" to "83", "Verified Amateurs" to "138", "Vintage" to "48",
            "VR" to "103", "Webcams" to "61",
        )
    }
}
