package com.kurdmaxtv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import java.net.URLEncoder

class KurdMaxTvProvider : MainAPI() {
    override var name = "KurdMaxTv"
    override var mainUrl = "https://kurdishserie.com"
    override var lang = "ku"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        )

    private val mediaUrlRegex = Regex(
        """https?://[^\s"'<>\\]+?\.(?:mp4|m3u8)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )

    override val mainPage = mainPageOf(
        "$mainUrl/@KurdMaxTv" to "KurdMaxTv Latest",
        "$mainUrl/videos/latest" to "Latest Episodes",
        "$mainUrl/videos/trending" to "Trending",
        "$mainUrl/videos/top" to "Top Videos"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = buildPagedUrl(request.data, page)
        val doc = app.get(url, headers = defaultHeaders, timeout = 12).document
        val items = doc.select("div.video-list.video-wrapper").mapNotNull { it.toVideoSearchResponse() }

        return newHomePageResponse(
            listOf(HomePageList(request.name, items)),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/search?keyword=$encoded", headers = defaultHeaders, timeout = 12).document
        return doc.select("div.video-list.video-wrapper").mapNotNull { it.toVideoSearchResponse() }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = if (page <= 1) {
            "$mainUrl/search?keyword=$encoded"
        } else {
            "$mainUrl/search?keyword=$encoded&page_id=$page"
        }
        val doc = app.get(url, headers = defaultHeaders, timeout = 12).document
        val items = doc.select("div.video-list.video-wrapper").mapNotNull { it.toVideoSearchResponse() }
        return newSearchResponseList(items, hasNext = items.isNotEmpty())
    }

    override suspend fun load(url: String): LoadResponse? {
        val fullUrl = fixUrl(url)
        val doc = app.get(fullUrl, headers = defaultHeaders).document

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }

        val playlistItems = doc.select("div.videos-list.play-list-cont div.side-barlist-wrapper")
        if (fullUrl.contains("/list/") || playlistItems.isNotEmpty()) {
            val seriesTitle = doc.selectFirst("div.next-video .video-title, div.vid_play_list_viddetails h4, div.vid_play_list_viddetails a")
                ?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?: doc.selectFirst("h1[itemprop=title]")?.text()?.trim()
                ?: return null

            val episodes = playlistItems.mapIndexedNotNull { index, el ->
                val epLink = el.selectFirst("div.video-title a[href], div.video-thumb a[href]")?.attr("href")
                    ?: return@mapIndexedNotNull null
                val epTitle = el.attr("title").takeIf { it.isNotBlank() }
                    ?: el.selectFirst("div.video-title a")?.text()?.trim()
                    ?: "Episode ${index + 1}"
                val epThumb = el.selectFirst("div.video-thumb img")?.let { img ->
                    img.attr("data-src").ifBlank { img.attr("src") }
                }?.let { fixUrlNull(it) }

                newEpisode(fixUrl(epLink)) {
                    this.name = epTitle
                    this.episode = index + 1
                    this.posterUrl = epThumb
                }
            }

            return newTvSeriesLoadResponse(seriesTitle, fullUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        val title = doc.selectFirst("h1[itemprop=title]")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null

        return newMovieLoadResponse(title, fullUrl, TvType.Movie, fullUrl) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val fullUrl = fixUrl(data)
        val response = app.get(fullUrl, headers = defaultHeaders)
        val html = response.text
        val doc = response.document

        val emitted = LinkedHashSet<String>()
        var found = false

        fun unwrapArchiveUrl(url: String): String {
            val m = Regex("""https?://web\.archive\.org/web/\d+(?:[a-z_]+)?/(https?://.+)""", RegexOption.IGNORE_CASE)
                .find(url)
            return m?.groupValues?.getOrNull(1) ?: url
        }

        suspend fun emitMedia(rawUrl: String, label: String) {
            val cleaned = unwrapArchiveUrl(rawUrl.trim())
            val mediaUrl = fixUrl(cleaned)
            if (mediaUrl.isBlank() || !emitted.add(mediaUrl)) return
            val isHls = mediaUrl.contains(".m3u8", ignoreCase = true)
            val quality = extractQuality(label, mediaUrl)
            val pageReferer = if (fullUrl.contains("web.archive.org", ignoreCase = true)) "$mainUrl/" else fullUrl
            val linkHeaders = if (mediaUrl.contains("kurdishserie.com", ignoreCase = true) ||
                mediaUrl.contains("kurdmax.tv", ignoreCase = true) ||
                mediaUrl.contains("live.kurdishserie.com", ignoreCase = true)
            ) {
                mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to pageReferer,
                    "Origin" to mainUrl
                )
            } else {
                mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to pageReferer
                )
            }

            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = if (isHls) "$name HLS" else name,
                    url = mediaUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = pageReferer
                    this.quality = quality
                    this.headers = linkHeaders
                }
            )
            found = true
        }

        doc.select("video[src], video source[src], source[src]").forEach { src ->
            val url = src.attr("src")
            if (url.isNotBlank()) {
                val label = src.attr("data-res").ifBlank { src.attr("size") }.ifBlank { src.attr("label") }
                emitMedia(url, label)
            }
        }

        mediaUrlRegex.findAll(html).forEach { match ->
            emitMedia(match.value, "")
        }

        Regex("""(?i)(?:file|source|src|video_url|video_src)\s*[:=]\s*["']([^"']+\.(?:mp4|m3u8)[^"']*)["']""")
            .findAll(html)
            .forEach { m -> emitMedia(m.groupValues[1], "") }

        doc.select("meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url]").forEach { meta ->
            val content = meta.attr("content")
            if (content.isNotBlank()) emitMedia(content, "")
        }

        doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
            val src = iframe.attr("src").ifBlank { iframe.attr("data-src") }.takeIf { it.isNotBlank() } ?: return@forEach
            val fixedSrc = fixUrl(src)
            if (loadExtractor(fixedSrc, "$mainUrl/", subtitleCallback, callback)) {
                found = true
            }
        }

        if (!found && html.contains("subscription is required to watch this video", ignoreCase = true)) {
            throw RuntimeException("This video requires a kurdishserie.com subscription/login.")
        }

        return found
    }

    private fun buildPagedUrl(baseUrl: String, page: Int): String {
        if (page <= 1) return baseUrl
        val sep = if (baseUrl.contains("?")) "&" else "?"
        return "$baseUrl${sep}page_id=$page"
    }

    private fun Element.toPlaylistSearchResponse(): SearchResponse? {
        val anchor = selectFirst("div.avatar a[href]") ?: return null
        val href = anchor.attr("href").takeIf { it.isNotBlank() } ?: return null
        val title = selectFirst("div.plist-name h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: anchor.selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val poster = anchor.selectFirst("img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }
        }?.let { fixUrlNull(it) }

        return newTvSeriesSearchResponse(title, fixUrl(href), TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    private fun Element.toVideoSearchResponse(): SearchResponse? {
        val anchor = selectFirst("div.video-list-image a[href]") ?: return null
        val href = anchor.attr("href").takeIf { it.isNotBlank() } ?: return null
        val titleEl = selectFirst("div.video-list-title h4")
        val title = titleEl?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: titleEl?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: anchor.selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val poster = anchor.selectFirst("img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("src") }
        }?.let { fixUrlNull(it) }

        return newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
            this.posterUrl = poster
        }
    }

    private fun extractQuality(label: String, url: String): Int {
        val text = "$label $url"
        return when {
            text.contains("2160") || text.contains("4k", true) -> Qualities.P2160.value
            text.contains("1080") -> Qualities.P1080.value
            text.contains("720") -> Qualities.P720.value
            text.contains("480") -> Qualities.P480.value
            text.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }
}
