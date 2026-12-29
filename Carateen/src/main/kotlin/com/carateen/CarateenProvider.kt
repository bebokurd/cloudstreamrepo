package com.carateen

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val UA =
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

// The site's JS wraps API replies in AES-256-CBC with this key.
private const val AES_KEY = "7annaba3l_loves_crypto_safe_key!"
private const val PAGE_SIZE = 30
private const val CACHE_TTL_MS = 15 * 60_000L

class CarateenProvider : MainAPI() {
    override var name = "كراتين"
    override var mainUrl = "https://carateen.tv"
    override var lang = "ar"
    override val supportedTypes =
        setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.Live)
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "sp" to "سبيستون غو",
        "tg" to "كرتون أيام زمان",
        "live" to "البث المباشر",
    )

    private val json = Json { ignoreUnknownKeys = true }

    private val cache = ConcurrentHashMap<String, List<JsonObject>>()
    private val cacheTimes = ConcurrentHashMap<String, Long>()

    // Required by the site's frontend for API calls (especially POST /api/sp/episode/link).
    private val requestHeaders get() = mapOf(
        "User-Agent" to UA,
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
        "X-Cartoony-Client" to "web-frontend-v1",
        "Accept" to "application/json, text/plain, */*",
    )

    private val playbackHeaders get() = mapOf(
        "User-Agent" to UA,
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == "live") {
            val items = getChannels().mapNotNull { it.toLiveSearch() }
            return newHomePageResponse(listOf(HomePageList(request.name, items)), hasNext = false)
        }

        val shows = getShows(request.data).let { list ->
            if (request.data == "sp") {
                list.sortedByDescending { it.str("updated_at") ?: it.str("created_at") ?: "" }
            } else {
                list.sortedByDescending {
                    it.str("created_at") ?: it.str("order_id")?.padStart(6, '0') ?: ""
                }
            }
        }
        val start = (page - 1) * PAGE_SIZE
        val items = shows.drop(start).take(PAGE_SIZE).mapNotNull { it.toSearch(request.data) }
        return newHomePageResponse(
            listOf(HomePageList(request.name, items)),
            hasNext = start + PAGE_SIZE < shows.size,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = normalize(query)
        if (q.isBlank()) return emptyList()

        val results = LinkedHashMap<String, SearchResponse>()
        fun add(item: SearchResponse?) {
            if (item != null) results.putIfAbsent(item.url, item)
        }

        for (kind in listOf("sp", "tg")) {
            val scored = getShows(kind).mapNotNull { show ->
                val title = normalize(show.title(kind) ?: return@mapNotNull null)
                val plot = normalize(show.plot(kind) ?: "")
                val tags = normalize(show.tags(kind) ?: "")
                val rank = when {
                    title == q -> 0
                    title.startsWith(q) -> 1
                    title.contains(q) -> 2
                    plot.contains(q) || tags.contains(q) -> 3
                    else -> return@mapNotNull null
                }
                rank to show
            }.sortedBy { it.first }

            scored.take(60).forEach { (_, show) -> add(show.toSearch(kind)) }
        }

        getChannels()
            .filter { normalize(it.str("name") ?: "").contains(q) }
            .forEach { add(it.toLiveSearch()) }

        return results.values.toList()
    }

    override suspend fun load(url: String): LoadResponse? {
        // CloudStream prepends mainUrl to data strings (fixUrl), so strip it back off.
        val parts = url.substringAfter("$mainUrl/").split("|")
        val kind = parts.getOrNull(0) ?: return null
        val showId = parts.getOrNull(1) ?: return null

        if (kind == "live") {
            val channel = getChannels().firstOrNull { it.str("id") == showId } ?: return null
            val channelName = channel.str("name") ?: return null
            return newLiveStreamLoadResponse(channelName, url, url) {
                this.posterUrl = channel.posterUrl()
            }
        }
        if (kind != "sp" && kind != "tg") return null

        val show = getShows(kind).firstOrNull { it.str("id") == showId } ?: return null
        val title = show.title(kind) ?: return null
        val poster = show.poster(kind)
        val plot = show.plot(kind)
        val score = show.str("rating")?.toDoubleOrNull()?.takeIf { it > 0 }?.let { Score.from5(it) }
        val tags = listOfNotNull(show.tags(kind))

        if (show.isMovie(kind)) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.score = score
                this.tags = tags
                this.year = show.year(kind)
            }
        }

        val episodes = fetchEpisodes(kind, showId).mapIndexedNotNull { index, ep ->
            val epId = ep.episodeId(kind) ?: return@mapIndexedNotNull null
            val number = ep.str(if (kind == "sp") "number" else "order_id")?.toIntOrNull()
                ?.takeIf { it > 0 } ?: index + 1
            val name = if (kind == "sp") ep.str("pref")
            else ep.str("title")?.takeIf { it.isNotBlank() && it != "اضغط للمشاهدة" }
                ?: "الحلقة $number"
            newEpisode("$kind|$showId|$epId") {
                this.name = name
                this.episode = number
                this.season = ep.str("season")?.toIntOrNull()?.takeIf { it > 0 } ?: 1
                this.posterUrl = ep.episodePoster(kind) ?: poster
                if (kind == "sp") this.description = ep.str("season")
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.Cartoon, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.score = score
            this.tags = tags
            this.year = show.year(kind)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parts = data.substringAfter("$mainUrl/").split("|")
        val kind = parts.getOrNull(0) ?: return false
        val showId = parts.getOrNull(1) ?: return false

        if (kind == "live") {
            val channel = getChannels().firstOrNull { it.str("id") == showId } ?: return false
            val streamUrl = channel.str("url") ?: return false
            val link = if (streamUrl.startsWith("http")) streamUrl else "$mainUrl$streamUrl"
            // Legacy CDNs reject the carateen referer; the site's own proxy requires it.
            val headers = if (channel.str("isLegacy") == "true") mapOf("User-Agent" to UA)
            else playbackHeaders + ("X-Cartoony-Client" to "web-frontend-v1")
            callback(
                newExtractorLink(name, channel.str("name") ?: name, link, ExtractorLinkType.M3U8) {
                    this.headers = headers
                },
            )
            return true
        }

        // Movie data has no episode id: emit one link per part (some "movies" ship as 2+ files).
        val targets: List<Pair<String, String?>> = parts.getOrNull(2)?.let { listOf(it to null) }
            ?: fetchEpisodes(kind, showId).mapNotNull { ep ->
                val epId = ep.episodeId(kind) ?: return@mapNotNull null
                epId to ep.str(if (kind == "sp") "number" else "order_id")
            }

        var found = false
        for ((epId, number) in targets) {
            val link = if (kind == "sp") spLink(epId) else tgLink(epId, showId)
            if (link == null) continue
            val label = if (targets.size > 1 && number != null) "$name - $number" else name
            val type = when {
                link.contains(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
                link.contains(".mp4", ignoreCase = true) -> ExtractorLinkType.VIDEO
                else -> ExtractorLinkType.M3U8
            }
            val stream = if (type == ExtractorLinkType.M3U8) resolveBestHlsVariant(link) else link
            callback(
                newExtractorLink(name, label, stream, type) {
                    this.headers = playbackHeaders
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                },
            )
            found = true
        }
        return found
    }

    private suspend fun getShows(kind: String): List<JsonObject> {
        val cached = cache[kind]
        val loadedAt = cacheTimes[kind] ?: 0L
        if (cached != null && System.currentTimeMillis() - loadedAt < CACHE_TTL_MS) return cached
        val path = if (kind == "sp") "/api/sp/tvshows" else "/api/tvshows"
        val list = (get(path) as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        if (list.isNotEmpty()) {
            cache[kind] = list
            cacheTimes[kind] = System.currentTimeMillis()
        }
        return list
    }

    private suspend fun getChannels(): List<JsonObject> {
        val cached = cache["live"]
        val loadedAt = cacheTimes["live"] ?: 0L
        if (cached != null && System.currentTimeMillis() - loadedAt < CACHE_TTL_MS) return cached
        val list = ((get("/api/sp/live") as? JsonObject)?.get("channels") as? JsonArray)
            ?.mapNotNull { it as? JsonObject } ?: emptyList()
        if (list.isNotEmpty()) {
            cache["live"] = list
            cacheTimes["live"] = System.currentTimeMillis()
        }
        return list
    }

    private suspend fun fetchEpisodes(kind: String, showId: String): List<JsonObject> {
        val path = if (kind == "sp") "/api/sp/episodes?id=$showId" else "/api/episodes?id=$showId"
        return (get(path) as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    }

    private suspend fun spLink(episodeId: String): String? = try {
        val envelope = app.post(
            "$mainUrl/api/sp/episode/link",
            headers = requestHeaders,
            json = mapOf("episodeId" to episodeId),
        ).text
        (decode(envelope) as? JsonObject)?.str("link")
    } catch (e: Exception) {
        logError(e)
        null
    }

    private suspend fun tgLink(episodeId: String, showId: String): String? =
        (get("/api/episode?episodeId=$episodeId&showId=$showId") as? JsonObject)?.str("streamUrl")

    private suspend fun get(path: String): JsonElement? = try {
        decode(app.get("$mainUrl$path", headers = requestHeaders).text)
    } catch (e: Exception) {
        logError(e)
        null
    }

    /** Unwraps the AES envelope; plain JSON is returned as is. */
    private fun decode(text: String): JsonElement? = try {
        val envelope = json.parseToJsonElement(text) as? JsonObject
        val iv = envelope?.str("iv")
        val encrypted = envelope?.str("encryptedData")
        when {
            envelope == null -> null
            iv == null || encrypted == null -> envelope
            else -> {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
                    IvParameterSpec(unhex(iv)),
                )
                json.parseToJsonElement(String(cipher.doFinal(unhex(encrypted)), Charsets.UTF_8))
            }
        }
    } catch (e: Exception) {
        logError(e)
        null
    }

    private fun unhex(hex: String) =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun normalize(value: String): String = value
        .trim()
        .lowercase()
        .replace(Regex("[أإآٱ]"), "ا")
        .replace("ة", "ه")
        .replace("ى", "ي")
        .replace(Regex("[ًٌٍَُِّْ]"), "")

    private suspend fun resolveBestHlsVariant(master: String): String {
        if (!master.contains(".m3u8", ignoreCase = true)) return master
        return try {
            val text = app.get(master, headers = playbackHeaders).text
            if (!text.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return master
            val regex = Regex("""#EXT-X-STREAM-INF:[^\n]*?BANDWIDTH=(\d+)[^\n]*\n\s*(\S+)""")
            val best = regex.findAll(text)
                .map { (it.groupValues[1].toLongOrNull() ?: 0L) to it.groupValues[2].trim() }
                .maxByOrNull { it.first } ?: return master
            val child = best.second
            when {
                child.startsWith("https://") || child.startsWith("http://") -> child
                child.startsWith("//") -> "https:$child"
                else -> master.substringBeforeLast('/') + "/" + child
            }
        } catch (_: Exception) {
            master
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }

    private fun JsonObject.title(kind: String) = str(if (kind == "sp") "name" else "title")

    private fun JsonObject.poster(kind: String) =
        if (kind == "sp") str("cover_full_path") ?: str("trailer_cover_full_path")
        else str("poster_cover")?.let { "$mainUrl/assets/img/posters/$it" }

    private fun JsonObject.plot(kind: String) = str(if (kind == "sp") "pref" else "description")

    private fun JsonObject.tags(kind: String) =
        if (kind == "sp") listOfNotNull(str("planet_name"), str("tags")).joinToString(", ").ifBlank { null }
        else str("category")

    private fun JsonObject.year(kind: String) =
        if (kind == "sp") null else str("release_year")?.take(4)?.toIntOrNull()

    private fun JsonObject.isMovie(kind: String) =
        if (kind == "sp") str("is_movie") == "1"
        else str("episodes_count") == "1" || str("category")?.contains("فيلم", ignoreCase = true) == true

    private fun JsonObject.episodeId(kind: String) =
        if (kind == "sp") str("slug") ?: str("id") else str("id")

    private fun JsonObject.episodePoster(kind: String) =
        if (kind == "sp") str("cover_full_path")
        else str("thumbnail")?.let { "$mainUrl/assets/img/thumbnails/$it" }

    private fun JsonObject.posterUrl(): String? = str("logo")?.let {
        when {
            it.startsWith("http") -> it
            it.startsWith("//") -> "https:$it"
            else -> "$mainUrl$it"
        }
    }

    private fun JsonObject.toSearch(kind: String): SearchResponse? {
        val id = str("id") ?: return null
        val title = title(kind) ?: return null
        val poster = poster(kind)
        val score = str("rating")?.toDoubleOrNull()?.takeIf { it > 0 }?.let { Score.from5(it) }
        val data = "$kind|$id"
        return if (isMovie(kind)) {
            newMovieSearchResponse(title, data, TvType.Movie) {
                this.posterUrl = poster
                this.score = score
            }
        } else {
            newTvSeriesSearchResponse(title, data, TvType.Cartoon) {
                this.posterUrl = poster
                this.score = score
            }
        }
    }

    private fun JsonObject.toLiveSearch(): SearchResponse? {
        val id = str("id") ?: return null
        val channelName = str("name") ?: return null
        return newLiveSearchResponse(channelName, "live|$id") {
            this.posterUrl = posterUrl()
        }
    }
}
