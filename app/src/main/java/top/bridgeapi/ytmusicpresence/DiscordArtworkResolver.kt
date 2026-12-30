package top.bridgeapi.ytmusicpresence

import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Resolves public HTTPS artwork URLs and clickable Discord Rich Presence links:
 *  - YouTube Music: YouTube Music InnerTube (WEB_REMIX) songs search, falling back to YouTube search / iTunes.
 *  - YouTube: YouTube InnerTube search (thumbnail + watch link + channel link).
 *  - Lark Player: iTunes Search API (600x600 cover + track/artist/album links).
 *  - Fallback (only when needsArtwork is true): uploads the scaled local cover bitmap to Catbox.
 */
internal class DiscordArtworkResolver {
    data class ResolvedArtwork(
        val url: String? = null,
        val source: Playback.ArtworkSource? = null,
        val detailsUrl: String? = null,
        val stateUrl: String? = null,
        val largeUrl: String? = null
    )

    private data class TrackLookupResult(
        val artworkUrl: String? = null,
        val detailsUrl: String? = null,
        val stateUrl: String? = null,
        val largeUrl: String? = null
    )

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ytm-discord-artwork").apply { isDaemon = true }
    }

    private val trackCache = object : LinkedHashMap<String, ResolvedArtwork?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedArtwork?>?): Boolean = size > 64
    }

    private val bitmapUploadCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 64
    }

    fun resolve(
        player: MediaPlayerSource,
        title: String,
        artist: String,
        album: String,
        durationMs: Long?,
        bitmap: Bitmap?,
        needsArtwork: Boolean = true,
        needsLinks: Boolean = true,
        onResolved: (ResolvedArtwork?) -> Unit
    ) {
        if (!needsArtwork && !needsLinks) {
            onResolved(null)
            return
        }

        val cacheKey = listOf(
            player.prefValue,
            normalizeText(title),
            normalizeText(artist),
            normalizeText(album)
        ).joinToString("|")

        // Snapshot JPEG bytes up front only when artwork is actually needed.
        val jpegBytes = if (needsArtwork) bitmap?.let(::compressBitmapToJpeg) else null

        executor.execute {
            val cached = synchronized(trackCache) {
                if (trackCache.containsKey(cacheKey)) true to trackCache[cacheKey] else false to null
            }
            if (cached.first) {
                val hit = cached.second
                val missingArtwork = needsArtwork && hit?.url.isNullOrBlank() && jpegBytes != null
                val missingLinks = needsLinks && hit?.detailsUrl.isNullOrBlank() && hit?.stateUrl.isNullOrBlank()
                if (!missingArtwork && !missingLinks) {
                    onResolved(hit)
                    return@execute
                }
            }

            var lookupResult: TrackLookupResult? = when (player) {
                MediaPlayerSource.YOUTUBE ->
                    lookupYouTubeVideo(title, artist, durationMs, forMusic = false)
                MediaPlayerSource.YOUTUBE_MUSIC -> {
                    lookupYouTubeMusicTrack(title, artist, album, durationMs)
                        ?: lookupYouTubeVideo(title, artist, durationMs, forMusic = true)
                }
                MediaPlayerSource.LARK_PLAYER ->
                    lookupItunesTrack(title, artist, album, durationMs)
            }

            var resolvedUrl = lookupResult?.artworkUrl
            var resolvedSource = if (!resolvedUrl.isNullOrBlank()) Playback.ArtworkSource.REMOTE_LOOKUP else null

            if (needsArtwork && resolvedUrl.isNullOrBlank() && player == MediaPlayerSource.YOUTUBE_MUSIC) {
                val itunes = lookupItunesTrack(title, artist, album, durationMs)
                if (!itunes?.artworkUrl.isNullOrBlank()) {
                    resolvedUrl = itunes!!.artworkUrl
                    resolvedSource = Playback.ArtworkSource.REMOTE_LOOKUP
                }
            }

            if (needsArtwork && resolvedUrl.isNullOrBlank() && jpegBytes != null) {
                val uploadedUrl = uploadBitmapFallback(jpegBytes)
                if (uploadedUrl != null) {
                    Log.i(TAG, "Resolved Discord artwork via bitmap upload fallback for ${player.displayName}")
                    resolvedUrl = uploadedUrl
                    resolvedSource = Playback.ArtworkSource.UPLOADED_ARTWORK
                }
            }

            val result = if (resolvedUrl != null ||
                lookupResult?.detailsUrl != null ||
                lookupResult?.stateUrl != null ||
                lookupResult?.largeUrl != null
            ) {
                Log.i(
                    TAG,
                    "Resolved metadata for ${player.displayName}: artwork=${resolvedUrl != null} " +
                        "detailsUrl=${lookupResult?.detailsUrl != null} stateUrl=${lookupResult?.stateUrl != null} " +
                        "largeUrl=${lookupResult?.largeUrl != null}"
                )
                ResolvedArtwork(
                    url = resolvedUrl,
                    source = resolvedSource,
                    detailsUrl = lookupResult?.detailsUrl,
                    stateUrl = lookupResult?.stateUrl,
                    largeUrl = lookupResult?.largeUrl
                )
            } else {
                null
            }

            synchronized(trackCache) {
                trackCache[cacheKey] = result
            }
            onResolved(result)
        }
    }

    fun close() {
        executor.shutdownNow()
    }

    private fun lookupYouTubeMusicTrack(
        title: String,
        artist: String,
        album: String,
        durationMs: Long?
    ): TrackLookupResult? {
        val queryText = listOf(title.trim(), artist.trim()).filter(String::isNotBlank).joinToString(" ")
        if (queryText.isBlank()) return null

        val payload = JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", "1.20261201.01.00")
                    put("hl", "en")
                    put("gl", "US")
                })
            })
            put("query", queryText)
            put("params", YOUTUBE_MUSIC_SONGS_PARAMS)
        }.toString().toByteArray(Charsets.UTF_8)

        val responseJson = httpPostJson(YOUTUBE_MUSIC_INNERTUBE_SEARCH_URL, payload) ?: return null
        return parseYouTubeMusicSearchJson(responseJson, title, artist, album, durationMs)
    }

    private fun parseYouTubeMusicSearchJson(
        jsonText: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long?
    ): TrackLookupResult? {
        val expectedTitle = normalizeText(title)
        val expectedBaseTitle = normalizeText(stripParenthetical(title))
        val expectedArtist = normalizeText(artist)
        val expectedAlbum = normalizeText(album)
        val expectedDurationSec = durationMs?.takeIf { it > 0L }?.let { (it / 1000L).toInt() }

        var bestResult: TrackLookupResult? = null
        var bestScore = 0

        runCatching {
            val root = JSONObject(jsonText)
            val sectionContents = root
                .optJSONObject("contents")
                ?.optJSONObject("tabbedSearchResultsRenderer")
                ?.optJSONArray("tabs")
                ?.optJSONObject(0)
                ?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents")
                ?: return null

            var inspected = 0
            for (s in 0 until sectionContents.length()) {
                val shelfItems = sectionContents.optJSONObject(s)
                    ?.optJSONObject("musicShelfRenderer")
                    ?.optJSONArray("contents") ?: continue
                for (i in 0 until shelfItems.length()) {
                    val renderer = shelfItems.optJSONObject(i)
                        ?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                    inspected++
                    if (inspected > 12) break

                    val flexColumns = renderer.optJSONArray("flexColumns") ?: continue
                    val col0Runs = flexColumns.optJSONObject(0)
                        ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")
                        ?.optJSONArray("runs") ?: continue

                    var videoId: String? = null
                    val titleBuilder = StringBuilder()
                    for (r in 0 until col0Runs.length()) {
                        val run = col0Runs.optJSONObject(r) ?: continue
                        titleBuilder.append(run.optString("text"))
                        if (videoId == null) {
                            val candId = run.optJSONObject("navigationEndpoint")
                                ?.optJSONObject("watchEndpoint")
                                ?.optString("videoId")
                                ?.trim()
                                .orEmpty()
                            if (YOUTUBE_VIDEO_ID.matches(candId)) {
                                videoId = candId
                            }
                        }
                    }
                    val matchedVideoId = videoId ?: continue
                    val candidateTitle = normalizeText(titleBuilder.toString())
                    val candidateBaseTitle = normalizeText(stripParenthetical(titleBuilder.toString()))

                    val col1Text = flexColumns.optJSONObject(1)
                        ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")
                    val col1Runs = col1Text?.optJSONArray("runs")

                    var artistText = ""
                    var artistBrowseId: String? = null
                    var albumText = ""
                    var albumBrowseId: String? = null
                    var candidateDurationSec: Int? = null
                    val rawSubtitle = StringBuilder()

                    if (col1Runs != null) {
                        for (r in 0 until col1Runs.length()) {
                            val run = col1Runs.optJSONObject(r) ?: continue
                            val text = run.optString("text")
                            rawSubtitle.append(text)
                            val trimmed = text.trim()
                            val browse = run.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
                            val browseId = browse?.optString("browseId")?.trim().orEmpty()
                            val pageType = browse
                                ?.optJSONObject("browseEndpointContextSupportedConfigs")
                                ?.optJSONObject("browseEndpointContextMusicConfig")
                                ?.optString("pageType")
                                .orEmpty()

                            when {
                                artistBrowseId == null && (pageType == "MUSIC_PAGE_TYPE_ARTIST" || browseId.startsWith("UC")) -> {
                                    artistBrowseId = browseId.takeIf { it.startsWith("UC") }
                                    artistText = trimmed
                                }
                                albumBrowseId == null && (pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPRE")) -> {
                                    albumBrowseId = browseId.takeIf { it.startsWith("MPRE") }
                                    albumText = trimmed
                                }
                                candidateDurationSec == null && DURATION_PATTERN.matches(trimmed) -> {
                                    candidateDurationSec = parseDurationSeconds(trimmed)
                                }
                            }
                        }
                    }

                    if (artistText.isBlank()) {
                        artistText = rawSubtitle.toString().substringBefore("•").trim()
                    }

                    val candidateArtist = normalizeText(artistText)
                    val candidateAlbum = normalizeText(albumText)

                    val titleScore = when {
                        expectedTitle.isBlank() || candidateTitle.isBlank() -> 0
                        candidateTitle == expectedTitle -> 60
                        expectedBaseTitle.isNotBlank() && candidateBaseTitle == expectedBaseTitle -> 50
                        candidateTitle.contains(expectedTitle) || expectedTitle.contains(candidateTitle) -> 35
                        tokenOverlapRatio(expectedTitle, candidateTitle) >= 0.6 -> 30
                        else -> 0
                    }
                    if (titleScore < 30) continue

                    val artistMatched = expectedArtist.isBlank() || (candidateArtist.isNotBlank() &&
                        (candidateArtist == expectedArtist ||
                            candidateArtist.contains(expectedArtist) ||
                            expectedArtist.contains(candidateArtist) ||
                            tokenOverlapRatio(expectedArtist, candidateArtist) >= 0.5))
                    if (!artistMatched) continue

                    var score = titleScore + if (expectedArtist.isNotBlank()) 40 else 0
                    if (expectedAlbum.isNotBlank() && candidateAlbum.isNotBlank() &&
                        (candidateAlbum == expectedAlbum ||
                            candidateAlbum.contains(expectedAlbum) ||
                            expectedAlbum.contains(candidateAlbum))
                    ) {
                        score += 25
                    }
                    if (expectedDurationSec != null && candidateDurationSec != null &&
                        abs(expectedDurationSec - candidateDurationSec) <= 5
                    ) {
                        score += 20
                    }

                    val threshold = if (expectedArtist.isNotBlank()) 65 else 50
                    if (score >= threshold && score > bestScore) {
                        val detailsUrl = "https://music.youtube.com/watch?v=$matchedVideoId"
                            .takeIf(::isValidDiscordLinkUrl)
                        val stateUrl = artistBrowseId?.let { "https://music.youtube.com/channel/$it" }
                            ?.takeIf(::isValidDiscordLinkUrl)
                        val largeUrl = albumBrowseId?.let { "https://music.youtube.com/browse/$it" }
                            ?.takeIf(::isValidDiscordLinkUrl)
                            ?: detailsUrl
                        val thumbUrl = extractBestThumbnailUrl(
                            renderer.optJSONObject("thumbnail")
                                ?.optJSONObject("musicThumbnailRenderer")
                                ?.optJSONObject("thumbnail")
                                ?.optJSONArray("thumbnails")
                        )

                        bestScore = score
                        bestResult = TrackLookupResult(
                            artworkUrl = thumbUrl,
                            detailsUrl = detailsUrl,
                            stateUrl = stateUrl,
                            largeUrl = largeUrl
                        )
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to parse YouTube Music search results", it)
        }

        return bestResult
    }

    private fun lookupYouTubeVideo(
        title: String,
        channel: String,
        durationMs: Long?,
        forMusic: Boolean
    ): TrackLookupResult? {
        val queryText = listOf(title.trim(), channel.trim()).filter(String::isNotBlank).joinToString(" ")
        if (queryText.isBlank()) return null

        val innerTubeJson = fetchYouTubeInnerTubeSearch(queryText)
        if (innerTubeJson != null) {
            parseYouTubeSearchJson(innerTubeJson, title, channel, durationMs, forMusic)?.let { return it }
        }

        // Secondary fallback: desktop YouTube search HTML.
        val encoded = URLEncoder.encode(queryText, "UTF-8")
        val html = httpGet(
            urlText = "https://www.youtube.com/results?search_query=$encoded&hl=en",
            extraHeaders = mapOf(
                "Accept-Language" to "en-US,en;q=0.9",
                "User-Agent" to DESKTOP_USER_AGENT
            )
        ) ?: return null
        val jsonText = extractYtInitialData(html) ?: return null
        return parseYouTubeSearchJson(jsonText, title, channel, durationMs, forMusic)
    }

    private fun fetchYouTubeInnerTubeSearch(queryText: String): String? {
        val payload = JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB")
                    put("clientVersion", "2.20261201.00.00")
                    put("hl", "en")
                    put("gl", "US")
                })
            })
            put("query", queryText)
        }.toString().toByteArray(Charsets.UTF_8)

        return httpPostJson(YOUTUBE_INNERTUBE_SEARCH_URL, payload)
    }

    private fun parseYouTubeSearchJson(
        jsonText: String,
        title: String,
        channel: String,
        durationMs: Long?,
        forMusic: Boolean
    ): TrackLookupResult? {
        val expectedTitle = normalizeText(title)
        val expectedChannel = normalizeText(channel)
        val expectedDurationSec = durationMs?.takeIf { it > 0L }?.let { (it / 1000L).toInt() }

        var bestResult: TrackLookupResult? = null
        var bestScore = 0

        runCatching {
            val root = JSONObject(jsonText)
            val sections = root
                .optJSONObject("contents")
                ?.optJSONObject("twoColumnSearchResultsRenderer")
                ?.optJSONObject("primaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents")
                ?: return null

            var inspected = 0
            for (s in 0 until sections.length()) {
                val items = sections.optJSONObject(s)
                    ?.optJSONObject("itemSectionRenderer")
                    ?.optJSONArray("contents") ?: continue
                for (i in 0 until items.length()) {
                    val renderer = items.optJSONObject(i)?.optJSONObject("videoRenderer") ?: continue
                    inspected++
                    if (inspected > 12) break
                    val videoId = renderer.optString("videoId").trim()
                    if (!YOUTUBE_VIDEO_ID.matches(videoId)) continue

                    val candidateTitle = normalizeText(extractRunsText(renderer.optJSONObject("title")))
                    val candidateChannel = normalizeText(
                        extractRunsText(renderer.optJSONObject("ownerText"))
                            .ifBlank { extractRunsText(renderer.optJSONObject("longBylineText")) }
                    )
                    val candidateDurationSec = parseDurationSeconds(
                        renderer.optJSONObject("lengthText")?.optString("simpleText").orEmpty()
                    )

                    var score = 0
                    val channelMatched = expectedChannel.isNotBlank() && candidateChannel.isNotBlank() &&
                        (candidateChannel == expectedChannel ||
                            candidateChannel.contains(expectedChannel) ||
                            expectedChannel.contains(candidateChannel))
                    if (channelMatched) score += 50

                    val titleMatched = when {
                        expectedTitle.isBlank() || candidateTitle.isBlank() -> 0
                        candidateTitle == expectedTitle -> 60
                        candidateTitle.contains(expectedTitle) || expectedTitle.contains(candidateTitle) -> 40
                        tokenOverlapRatio(expectedTitle, candidateTitle) >= 0.6 -> 30
                        else -> 0
                    }
                    score += titleMatched

                    val durationMatched = expectedDurationSec != null && candidateDurationSec != null &&
                        abs(expectedDurationSec - candidateDurationSec) <= 5
                    if (durationMatched) score += 40

                    // Require a strong match: either title+channel, channel+duration, or exact title+duration.
                    val confident = (channelMatched && (titleMatched >= 30 || durationMatched)) ||
                        (titleMatched >= 60 && (expectedChannel.isBlank() || durationMatched))
                    if (confident && score > bestScore) {
                        val browseEndpoint = renderer.optJSONObject("ownerText")
                            ?.optJSONArray("runs")
                            ?.optJSONObject(0)
                            ?.optJSONObject("navigationEndpoint")
                            ?.optJSONObject("browseEndpoint")
                            ?: renderer.optJSONObject("longBylineText")
                                ?.optJSONArray("runs")
                                ?.optJSONObject(0)
                                ?.optJSONObject("navigationEndpoint")
                                ?.optJSONObject("browseEndpoint")
                        val browseId = browseEndpoint?.optString("browseId")?.trim().orEmpty()
                        val canonicalBaseUrl = browseEndpoint?.optString("canonicalBaseUrl")?.trim().orEmpty()

                        val channelUrl = if (forMusic) {
                            if (browseId.startsWith("UC")) "https://music.youtube.com/channel/$browseId" else null
                        } else {
                            when {
                                CANONICAL_CHANNEL_PATH.matches(canonicalBaseUrl) ->
                                    "https://www.youtube.com$canonicalBaseUrl"
                                browseId.startsWith("UC") ->
                                    "https://www.youtube.com/channel/$browseId"
                                else -> null
                            }
                        }?.takeIf(::isValidDiscordLinkUrl)

                        val watchHost = if (forMusic) "music.youtube.com" else "www.youtube.com"
                        val watchUrl = "https://$watchHost/watch?v=$videoId".takeIf(::isValidDiscordLinkUrl)
                        val thumbUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                            .takeIf(::isValidHttpsImageUrl)

                        bestScore = score
                        bestResult = TrackLookupResult(
                            artworkUrl = thumbUrl,
                            detailsUrl = watchUrl,
                            stateUrl = channelUrl,
                            largeUrl = watchUrl
                        )
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to parse YouTube search results for lookup", it)
        }

        return bestResult
    }

    private fun lookupItunesTrack(
        title: String,
        artist: String,
        album: String,
        durationMs: Long?
    ): TrackLookupResult? {
        val queryText = listOf(title.trim(), artist.trim()).filter(String::isNotBlank).joinToString(" ")
        if (queryText.isBlank()) return null

        val encoded = URLEncoder.encode(queryText, "UTF-8")
        val body = httpGet(
            urlText = "https://itunes.apple.com/search?term=$encoded&media=music&entity=song&limit=6",
            extraHeaders = mapOf("User-Agent" to APP_USER_AGENT)
        ) ?: return null

        val expectedTitle = normalizeText(title)
        val expectedBaseTitle = normalizeText(stripParenthetical(title))
        val expectedArtist = normalizeText(artist)
        val expectedAlbum = normalizeText(album)

        var bestResult: TrackLookupResult? = null
        var bestScore = 0

        runCatching {
            val results: JSONArray = JSONObject(body).optJSONArray("results") ?: return null
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val rawArt = item.optString("artworkUrl100").trim()
                if (rawArt.isBlank()) continue

                val candTitle = normalizeText(item.optString("trackName"))
                val candBaseTitle = normalizeText(stripParenthetical(item.optString("trackName")))
                val candArtist = normalizeText(item.optString("artistName"))
                val candAlbum = normalizeText(item.optString("collectionName"))
                val candDurationMs = item.optLong("trackTimeMillis", 0L)

                val titleScore = when {
                    expectedTitle.isBlank() || candTitle.isBlank() -> 0
                    candTitle == expectedTitle -> 60
                    expectedBaseTitle.isNotBlank() && candBaseTitle == expectedBaseTitle -> 50
                    candTitle.contains(expectedTitle) || expectedTitle.contains(candTitle) -> 35
                    else -> 0
                }
                if (titleScore == 0) continue

                val artistMatched = expectedArtist.isBlank() || (candArtist.isNotBlank() &&
                    (candArtist == expectedArtist ||
                        candArtist.contains(expectedArtist) ||
                        expectedArtist.contains(candArtist) ||
                        tokenOverlapRatio(expectedArtist, candArtist) >= 0.5))
                if (!artistMatched) continue

                var score = titleScore + if (expectedArtist.isNotBlank()) 40 else 0
                if (expectedAlbum.isNotBlank() && candAlbum.isNotBlank() &&
                    (candAlbum == expectedAlbum || candAlbum.contains(expectedAlbum) || expectedAlbum.contains(candAlbum))
                ) {
                    score += 25
                }
                if (durationMs != null && durationMs > 0L && candDurationMs > 0L &&
                    abs(durationMs - candDurationMs) <= 10_000L
                ) {
                    score += 20
                }

                if (score > bestScore) {
                    val artworkUrl = rawArt.replace("100x100bb", "600x600bb")
                        .takeIf(::isValidHttpsImageUrl)
                    val trackUrl = item.optString("trackViewUrl").trim().takeIf(::isValidDiscordLinkUrl)
                    val artistUrl = item.optString("artistViewUrl").trim().takeIf(::isValidDiscordLinkUrl)
                    val albumUrl = item.optString("collectionViewUrl").trim().takeIf(::isValidDiscordLinkUrl)
                        ?: trackUrl

                    bestScore = score
                    bestResult = TrackLookupResult(
                        artworkUrl = artworkUrl,
                        detailsUrl = trackUrl,
                        stateUrl = artistUrl,
                        largeUrl = albumUrl
                    )
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to parse iTunes Search response", it)
        }

        val threshold = if (expectedArtist.isNotBlank()) 75 else 60
        return if (bestScore >= threshold) bestResult else null
    }

    private fun extractBestThumbnailUrl(thumbnails: JSONArray?): String? {
        if (thumbnails == null || thumbnails.length() == 0) return null
        var bestUrl: String? = null
        var bestWidth = -1
        for (i in 0 until thumbnails.length()) {
            val thumb = thumbnails.optJSONObject(i) ?: continue
            val url = thumb.optString("url").trim()
            if (!isValidHttpsImageUrl(url)) continue
            val width = thumb.optInt("width", 0)
            if (width >= bestWidth) {
                bestWidth = width
                bestUrl = url
            }
        }
        return bestUrl
    }

    private fun uploadBitmapFallback(jpegBytes: ByteArray): String? {
        val hash = sha256(jpegBytes)
        synchronized(bitmapUploadCache) {
            bitmapUploadCache[hash]?.let { return it }
        }

        val boundary = "----YTMusicPresence${System.currentTimeMillis()}"
        var connection: HttpURLConnection? = null
        return runCatching {
            connection = (URL(CATBOX_UPLOAD_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = UPLOAD_TIMEOUT_MS
                readTimeout = UPLOAD_TIMEOUT_MS
                setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            DataOutputStream(connection!!.outputStream).use { out ->
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"reqtype\"\r\n\r\n")
                out.writeBytes("fileupload\r\n")

                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"fileToUpload\"; filename=\"cover.jpg\"\r\n")
                out.writeBytes("Content-Type: image/jpeg\r\n\r\n")
                out.write(jpegBytes)
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }

            val code = connection!!.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Fallback artwork upload failed with HTTP $code")
                return null
            }
            val responseText = connection!!.inputStream.bufferedReader().use { it.readText() }.trim()
            if (responseText.startsWith("https://files.catbox.moe/") && isValidHttpsImageUrl(responseText)) {
                synchronized(bitmapUploadCache) {
                    bitmapUploadCache[hash] = responseText
                }
                responseText
            } else {
                Log.w(TAG, "Fallback artwork upload returned unexpected response")
                null
            }
        }.onFailure {
            Log.w(TAG, "Fallback artwork upload failed", it)
        }.also {
            connection?.disconnect()
        }.getOrNull()
    }

    private fun compressBitmapToJpeg(bitmap: Bitmap): ByteArray? = runCatching {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val largest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (largest > MAX_UPLOAD_DIMENSION) {
            val scale = MAX_UPLOAD_DIMENSION.toFloat() / largest.toFloat()
            val w = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val h = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, w, h, true)
        } else {
            bitmap
        }
        try {
            val out = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)) return null
            val bytes = out.toByteArray()
            if (bytes.isEmpty() || bytes.size > MAX_UPLOAD_BYTES) null else bytes
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }.getOrNull()

    private fun httpPostJson(urlText: String, payload: ByteArray): String? {
        var connection: HttpURLConnection? = null
        return runCatching {
            connection = (URL(urlText).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = LOOKUP_TIMEOUT_MS
                readTimeout = LOOKUP_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("User-Agent", DESKTOP_USER_AGENT)
            }
            connection!!.outputStream.use { out ->
                out.write(payload)
                out.flush()
            }
            val code = connection!!.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "InnerTube search returned HTTP $code for $urlText")
                return null
            }
            connection!!.inputStream.bufferedReader().use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                var total = 0
                while (true) {
                    val count = reader.read(buf)
                    if (count < 0) break
                    total += count
                    if (total > MAX_RESPONSE_CHARS) break
                    sb.append(buf, 0, count)
                }
                sb.toString()
            }
        }.onFailure {
            Log.w(TAG, "InnerTube search request failed for $urlText", it)
        }.also {
            connection?.disconnect()
        }.getOrNull()
    }

    private fun httpGet(urlText: String, extraHeaders: Map<String, String>): String? {
        var connection: HttpURLConnection? = null
        return runCatching {
            connection = (URL(urlText).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = LOOKUP_TIMEOUT_MS
                readTimeout = LOOKUP_TIMEOUT_MS
                instanceFollowRedirects = true
                extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = connection!!.responseCode
            if (code !in 200..299) return null
            connection!!.inputStream.bufferedReader().use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                var total = 0
                while (true) {
                    val count = reader.read(buf)
                    if (count < 0) break
                    total += count
                    if (total > MAX_RESPONSE_CHARS) break
                    sb.append(buf, 0, count)
                }
                sb.toString()
            }
        }.onFailure {
            Log.w(TAG, "Artwork lookup HTTP GET failed", it)
        }.also {
            connection?.disconnect()
        }.getOrNull()
    }

    private fun extractYtInitialData(html: String): String? {
        val marker = "var ytInitialData = "
        val start = html.indexOf(marker)
        if (start < 0) return null
        val jsonStart = start + marker.length
        val end = html.indexOf(";</script>", jsonStart)
        if (end <= jsonStart) return null
        return html.substring(jsonStart, end)
    }

    private fun extractRunsText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString()
    }

    private fun parseDurationSeconds(text: String): Int? {
        val parts = text.trim().split(':').mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun stripParenthetical(text: String): String =
        text.replace(Regex("\\s*[(\\[].*?[)\\]]"), " ").trim()

    private fun normalizeText(text: String): String =
        text.lowercase(Locale.ROOT)
            .replace(Regex("[’‘`´]"), "'")
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun tokenOverlapRatio(a: String, b: String): Double {
        val ta = a.split(' ').filter { it.length >= 2 }.toSet()
        val tb = b.split(' ').filter { it.length >= 2 }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val overlap = ta.intersect(tb).size
        return overlap.toDouble() / minOf(ta.size, tb.size).toDouble()
    }

    private fun isValidHttpsImageUrl(value: String): Boolean {
        if (value.length !in 1..300 || value.any { it.isWhitespace() || Character.isISOControl(it) }) return false
        return runCatching {
            val uri = Uri.parse(value)
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                !uri.authority.orEmpty().contains('@')
        }.getOrDefault(false)
    }

    private fun isValidDiscordLinkUrl(value: String): Boolean {
        if (value.length !in 2..256 || value.any { it.isWhitespace() || Character.isISOControl(it) }) return false
        return runCatching {
            val uri = Uri.parse(value)
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                !uri.authority.orEmpty().contains('@')
        }.getOrDefault(false)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private const val YOUTUBE_INNERTUBE_SEARCH_URL = "https://www.youtube.com/youtubei/v1/search"
        private const val YOUTUBE_MUSIC_INNERTUBE_SEARCH_URL = "https://music.youtube.com/youtubei/v1/search"
        private const val YOUTUBE_MUSIC_SONGS_PARAMS = "EgWKAQIIAWoMEAMQBBAJEAoQBRAV"
        private const val CATBOX_UPLOAD_URL = "https://catbox.moe/user/api.php"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val APP_USER_AGENT = "Media-Presence/2.1"
        private const val LOOKUP_TIMEOUT_MS = 6_000
        private const val UPLOAD_TIMEOUT_MS = 10_000
        private const val MAX_UPLOAD_DIMENSION = 512
        private const val MAX_UPLOAD_BYTES = 1_500_000
        private const val MAX_RESPONSE_CHARS = 3_000_000
        private val YOUTUBE_VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
        private val DURATION_PATTERN = Regex("^\\d+:\\d{2}(:\\d{2})?$")
        private val CANONICAL_CHANNEL_PATH = Regex("^/(?:@|(?:channel|user|c)/)[^/]+/?$")
        private const val TAG = "YTMusicPresence"
    }
}
