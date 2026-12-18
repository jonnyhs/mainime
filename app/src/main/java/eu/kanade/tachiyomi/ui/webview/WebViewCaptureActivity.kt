package eu.kanade.tachiyomi.ui.webview

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.presentation.webview.WebViewScreenContent
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.anime.interactor.GetAnime
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.episode.interactor.GetEpisode
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.CustomMangaRepository
import tachiyomi.i18n.MR
import tachiyomi.i18n.ank.AMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException

// ANK -->
private val videoResolutionRegex = Regex("""(?i)(?<!\d)(\d{3,4})p(?!\d)""")
private val hlsResolutionRegex = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
private val episodeTitleSuffixRegex = Regex("""(?i)\s*(?:[-|–]\s*)?(?:episode|epis[oó]dio|ep\.?)\s*#?\s*\d+.*$""")
private val releaseTitleSuffixRegex = Regex("""(?i)\s*[-|–]\s*(?:dublado|legendado|dub|sub).*?$""")
// ANK <--

/** WebView fallback for extensions that cannot resolve an episode's video URLs. */
class WebViewCaptureActivity : ComponentActivity() {
    private val captures = mutableStateListOf<CapturedVideo>()
    private val parsedManifests = mutableSetOf<String>()

    // ANK -->
    private var pendingDownloadAction: (() -> Unit)? = null
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingDownloadAction
        pendingDownloadAction = null
        action?.invoke()
        if (!granted) {
            toast(this@WebViewCaptureActivity.stringResource(AMR.strings.download_notifications_disabled))
        }
    }
    // ANK <--

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val url = intent.getStringExtra(URL_KEY) ?: return finish()
        val animeId = intent.getLongExtra(ANIME_ID_KEY, -1)
        val episodeId = intent.getLongExtra(EPISODE_ID_KEY, -1)
        val customEntry = intent.getBooleanExtra(CUSTOM_ENTRY_KEY, false)
        val customTitle = intent.getStringExtra(CUSTOM_TITLE_KEY).orEmpty()
        val customCover = intent.getStringExtra(CUSTOM_COVER_KEY).orEmpty()
        CookieManager.getInstance().setAcceptCookie(true)
        setContent {
            TachiyomiTheme {
                // ANK -->
                var season by remember { mutableStateOf("1") }
                var episodeNumber by remember { mutableStateOf("1") }
                var currentUrl by remember { mutableStateOf(url) }
                var detectedAnimeTitle by remember { mutableStateOf(customTitle) }
                var detectedCoverUrl by remember { mutableStateOf(customCover) }
                var searchedAniListTitle by remember { mutableStateOf("") }
                var showDownloadConfirmation by remember { mutableStateOf(false) }
                var selectedCapture by remember { mutableStateOf<CapturedVideo?>(null) }
                val qualityOptions = (captures.filterNot { it.isExtractorPage }.ifEmpty { captures })
                    .distinctBy { it.resolution ?: it.url }
                    .sortedByDescending { it.resolution ?: 0 }
                LaunchedEffect(qualityOptions) {
                    if (selectedCapture == null || qualityOptions.none { it.url == selectedCapture?.url }) {
                        selectedCapture = qualityOptions.firstOrNull()
                    }
                }
                WebViewScreenContent(
                    onNavigateUp = { finish() },
                    initialTitle = detectedAnimeTitle.takeIf { customEntry },
                    url = url,
                    onShare = this@WebViewCaptureActivity::shareWebpage,
                    onOpenInBrowser = this@WebViewCaptureActivity::openInBrowser,
                    onClearCookies = this@WebViewCaptureActivity::clearCookies,
                    onUrlChange = { currentUrl = it },
                    captureVideos = true,
                    onVideoDetected = this@WebViewCaptureActivity::capture,
                    onVideoPageDetected = this@WebViewCaptureActivity::capturePage,
                    onPageMetadata = { pageUrl, pageTitle, pageCover ->
                        if (customEntry) {
                            val animeTitle = pageTitle.toAnimeTitle(pageUrl)
                            if (animeTitle.isNotBlank()) {
                                detectedAnimeTitle = animeTitle
                                if (pageCover.isNotBlank()) detectedCoverUrl = pageCover
                                if (searchedAniListTitle != animeTitle) {
                                    searchedAniListTitle = animeTitle
                                    searchAniList(animeTitle) { match ->
                                        if (detectedAnimeTitle == animeTitle && detectedCoverUrl.isBlank()) {
                                            detectedCoverUrl = match.cover_url
                                        }
                                    }
                                }
                            }
                        }
                    },
                    captureOverlay = {
                        if (captures.isNotEmpty()) {
                            Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                                BadgedBox(
                                    badge = {
                                        Badge { Text(qualityOptions.size.toString()) }
                                    },
                                ) {
                                    FloatingActionButton(
                                        onClick = {
                                            selectedCapture = qualityOptions.firstOrNull()
                                            showDownloadConfirmation = true
                                        },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Download,
                                            contentDescription = stringResource(AMR.strings.webview_capture_open_detected),
                                        )
                                    }
                                }
                            }
                        }
                        if (showDownloadConfirmation) {
                            AlertDialog(
                                onDismissRequest = { showDownloadConfirmation = false },
                                title = { Text(stringResource(AMR.strings.webview_capture_download_title)) },
                                text = {
                                    Column(
                                        modifier = Modifier
                                            .heightIn(max = 420.dp)
                                            .verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(stringResource(AMR.strings.webview_capture_download_message))
                                        if (customEntry && detectedAnimeTitle.isNotBlank()) {
                                            Text(stringResource(AMR.strings.add_by_url_detected_title, detectedAnimeTitle))
                                        } else if (customEntry) {
                                            Text(stringResource(AMR.strings.add_by_url_title_not_detected))
                                        }
                                        if (customEntry) {
                                            OutlinedTextField(
                                                value = season,
                                                onValueChange = { season = it.filter(Char::isDigit).take(3) },
                                                label = { Text(stringResource(AMR.strings.custom_episode_season)) },
                                                modifier = Modifier.fillMaxWidth(),
                                                singleLine = true,
                                            )
                                            OutlinedTextField(
                                                value = episodeNumber,
                                                onValueChange = { episodeNumber = it.filter(Char::isDigit).take(4) },
                                                label = { Text(stringResource(AMR.strings.custom_episode_number)) },
                                                modifier = Modifier.fillMaxWidth(),
                                                singleLine = true,
                                            )
                                        }
                                        if (qualityOptions.size > 1) {
                                            Text(
                                                text = stringResource(AMR.strings.webview_capture_choose_quality),
                                                style = MaterialTheme.typography.titleSmall,
                                            )
                                            qualityOptions.forEachIndexed { index, capture ->
                                                val fallback = stringResource(AMR.strings.webview_capture_stream_option, index + 1)
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clickable { selectedCapture = capture },
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    RadioButton(
                                                        selected = selectedCapture?.url == capture.url,
                                                        onClick = { selectedCapture = capture },
                                                    )
                                                    Column(Modifier.weight(1f)) {
                                                        Text(capture.qualityLabel(fallback))
                                                        Text(
                                                            text = capture.fileName(),
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            style = MaterialTheme.typography.bodySmall,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                },
                                confirmButton = {
                                    TextButton(
                                        onClick = {
                                            requestNotificationPermissionThen {
                                                selectedCapture?.let { capture ->
                                                    download(
                                                        capture = capture,
                                                        animeId = animeId,
                                                        episodeId = episodeId,
                                                        customEntry = customEntry,
                                                        title = detectedAnimeTitle,
                                                        coverUrl = detectedCoverUrl,
                                                        siteUrl = currentUrl,
                                                        season = season.toIntOrNull(),
                                                        episodeNumber = episodeNumber.toIntOrNull(),
                                                    )
                                                }
                                                showDownloadConfirmation = false
                                            }
                                        },
                                        enabled = selectedCapture != null &&
                                            (
                                                !customEntry ||
                                                    (
                                                        detectedAnimeTitle.isNotBlank() &&
                                                            season.toIntOrNull()?.let { it > 0 } == true &&
                                                            episodeNumber.toIntOrNull()?.let { it > 0 } == true
                                                        )
                                                ),
                                    ) {
                                        Text(stringResource(AMR.strings.action_download_captured_video))
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showDownloadConfirmation = false }) {
                                        Text(stringResource(MR.strings.action_cancel))
                                    }
                                },
                            )
                        }
                    },
                )
                // ANK <--
            }
        }
    }

    // ANK -->
    private fun requestNotificationPermissionThen(downloadAction: () -> Unit) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadAction = downloadAction
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            toast(stringResource(AMR.strings.download_notifications_disabled))
        }
        downloadAction()
    }

    private fun String.toAnimeTitle(pageUrl: String): String {
        val host = pageUrl.toUri().host.orEmpty()
            .removePrefix("www.")
            .substringBefore('.')
            .normalizeTitle()
        val parts = split(Regex("\\s+(?:\\||[-–—])\\s+"))
        val title = parts.firstOrNull { part ->
            val candidate = part.replace(episodeTitleSuffixRegex, "")
                .replace(releaseTitleSuffixRegex, "")
                .trim(' ', '-', '–', '|')
            val normalized = candidate.normalizeTitle()
            candidate.length >= 3 &&
                normalized !in setOf("anime", "home", "homepage", "watchanime", "animeonline", "welcome") &&
                !normalized.isSiteBrand(host)
        }.orEmpty()
        return title.replace(episodeTitleSuffixRegex, "")
            .replace(releaseTitleSuffixRegex, "")
            .trim(' ', '-', '–', '|')
    }

    private fun String.normalizeTitle(): String = lowercase().filter(Char::isLetterOrDigit)

    private fun String.isSiteBrand(host: String): Boolean {
        if (host.isBlank()) return false
        return this == host || this in setOf(host + "anime", host + "online", host + "tv", host + "home")
    }

    private fun searchAniList(title: String, onResult: (TrackSearch) -> Unit) {
        lifecycleScope.launch {
            try {
                Injekt.get<TrackerManager>().aniList.searchPublic(title).firstOrNull()?.let(onResult)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Failed to match WebView title on AniList" }
            }
        }
    }

    private fun shareWebpage(url: String) {
        try {
            startActivity(url.toUri().toShareIntent(this, type = "text/plain"))
        } catch (e: Exception) {
            toast(e.message)
        }
    }

    private fun openInBrowser(url: String) {
        openInBrowser(url, forceDefaultBrowser = true)
    }

    private fun clearCookies(url: String) {
        val cleared = Injekt.get<NetworkHelper>().cookieJar.remove(url.toHttpUrl())
        logcat { "Cleared $cleared cookies for: $url" }
    }
    // ANK <--

    // ANK -->
    private fun capture(url: String, referer: String?, userAgent: String) {
        if (!isVideoUrl(url) || isAdvertisement(url)) return
        runOnUiThread {
            val cookies = CookieManager.getInstance().getCookie(url).orEmpty()
            if (captures.none { it.url == url }) {
                captures.removeAll { it.isExtractorPage }
                captures += CapturedVideo(url, referer.orEmpty(), userAgent, cookies)
            }
            if (url.substringBefore('?').endsWith(".m3u8", ignoreCase = true) && parsedManifests.add(url)) {
                lifecycleScope.launch {
                    try {
                        val variants = withContext(Dispatchers.IO) {
                            loadHlsVariants(url, referer.orEmpty(), userAgent, cookies)
                        }
                        if (variants.isNotEmpty()) {
                            captures.removeAll { it.url == url || it.isExtractorPage }
                            variants.forEach { variant ->
                                if (captures.none { it.url == variant.url }) captures += variant
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logcat(LogPriority.WARN, error) { "Failed to read HLS quality variants" }
                    }
                }
            }
        }
    }

    private fun loadHlsVariants(
        url: String,
        referer: String,
        userAgent: String,
        cookies: String,
    ): List<CapturedVideo> {
        val request = Request.Builder()
            .url(url)
            .apply {
                if (referer.isNotBlank()) header("Referer", referer)
                if (userAgent.isNotBlank()) header("User-Agent", userAgent)
                if (cookies.isNotBlank()) header("Cookie", cookies)
            }
            .build()
        return Injekt.get<NetworkHelper>().client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Failed to read HLS manifest: HTTP ${response.code}")
            val manifest = response.body.string()
            parseHlsVariants(response.request.url, manifest, referer, userAgent, cookies)
        }
    }

    private fun parseHlsVariants(
        masterUrl: HttpUrl,
        manifest: String,
        referer: String,
        userAgent: String,
        cookies: String,
    ): List<CapturedVideo> {
        val variants = mutableListOf<CapturedVideo>()
        var expectingVariantUrl = false
        var resolution: Int? = null
        manifest.lineSequence().map(String::trim).forEach { line ->
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                expectingVariantUrl = true
                resolution = hlsResolutionRegex.find(line)?.groupValues?.getOrNull(2)?.toIntOrNull()
            } else if (expectingVariantUrl && line.isNotEmpty() && !line.startsWith("#")) {
                val resolvedUrl = masterUrl.resolve(line)
                if (resolvedUrl != null) {
                    val variantUrl = if (resolvedUrl.host == masterUrl.host && resolvedUrl.encodedQuery == null && masterUrl.encodedQuery != null) {
                        resolvedUrl.newBuilder().encodedQuery(masterUrl.encodedQuery).build()
                    } else {
                        resolvedUrl
                    }
                    variants += CapturedVideo(
                        url = variantUrl.toString(),
                        referer = referer,
                        userAgent = userAgent,
                        cookies = cookies,
                        resolutionOverride = resolution ?: videoResolutionRegex.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull(),
                    )
                }
                expectingVariantUrl = false
                resolution = null
            }
        }
        return variants.distinctBy { it.resolution ?: it.url }.sortedByDescending { it.resolution ?: 0 }
    }

    private fun capturePage(url: String, referer: String?, userAgent: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (isAdvertisement(url)) return
        runOnUiThread {
            if (captures.none { !it.isExtractorPage } && captures.none { it.url == url }) {
                val cookies = CookieManager.getInstance().getCookie(url).orEmpty()
                captures += CapturedVideo(url, referer.orEmpty(), userAgent, cookies, isExtractorPage = true)
            }
        }
    }
    // ANK <--

    private fun isVideoUrl(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        // ANK -->
        return path.endsWith(".m3u8") || path.endsWith(".mpd") ||
            listOf(".mp4", ".m4v", ".mkv", ".mov", ".webm").any(path::endsWith)
        // ANK <--
    }

    private fun isAdvertisement(url: String): Boolean = listOf("doubleclick", "googlesyndication", "adservice", "popads", "trafficjunky")
        .any { it in url.lowercase() }

    private fun download(
        capture: CapturedVideo,
        animeId: Long,
        episodeId: Long,
        customEntry: Boolean = false,
        title: String = "",
        coverUrl: String = "",
        siteUrl: String = "",
        season: Int? = null,
        episodeNumber: Int? = null,
    ) = lifecycleScope.launch {
        if (!customEntry) {
            val anime = Injekt.get<GetAnime>().await(animeId) ?: return@launch
            val episode = Injekt.get<GetEpisode>().await(episodeId) ?: return@launch
            val useExternalDownloader = Injekt.get<DownloadPreferences>().useExternalDownloader().get()
            Injekt.get<DownloadManager>().downloadEpisodes(
                anime,
                listOf(episode),
                altDownloader = useExternalDownloader,
                video = capture.toVideo(),
            )
            return@launch
        }

        val seasonValue = season?.takeIf { it > 0 } ?: return@launch
        val numberValue = episodeNumber?.takeIf { it > 0 } ?: return@launch
        try {
            val anime = Injekt.get<NetworkToLocalManga>().invoke(
                Manga.create().copy(
                    source = LocalSource.ID,
                    url = "webview://${title.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-")}-${siteUrl.hashCode()}",
                    ogTitle = title,
                    favorite = true,
                    initialized = true,
                ),
            )
            Injekt.get<CustomMangaRepository>().set(
                CustomMangaInfo(
                    id = anime.id,
                    title = title,
                    thumbnailUrl = coverUrl.takeIf(String::isNotBlank),
                ),
            )
            val episodeName = "S${seasonValue.toString().padStart(2, '0')}E${numberValue.toString().padStart(2, '0')}"
            val episode = Injekt.get<ChapterRepository>().addAll(
                listOf(
                    Chapter.create().copy(
                        mangaId = anime.id,
                        url = "$siteUrl#season-$seasonValue-episode-$numberValue",
                        name = episodeName,
                        dateUpload = System.currentTimeMillis(),
                        chapterNumber = numberValue.toDouble(),
                        sourceOrder = numberValue.toLong(),
                    ),
                ),
            ).single()
            val useExternalDownloader = Injekt.get<DownloadPreferences>().useExternalDownloader().get()
            Injekt.get<DownloadManager>().downloadEpisodes(
                anime,
                listOf(episode),
                altDownloader = useExternalDownloader,
                video = capture.toVideo(),
            )
            Toast.makeText(
                this@WebViewCaptureActivity,
                this@WebViewCaptureActivity.stringResource(AMR.strings.custom_episode_queued),
                Toast.LENGTH_SHORT,
            ).show()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Toast.makeText(
                this@WebViewCaptureActivity,
                error.message ?: this@WebViewCaptureActivity.stringResource(AMR.strings.custom_episode_failed),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private data class CapturedVideo(
        val url: String,
        val referer: String,
        val userAgent: String,
        val cookies: String,
        val resolutionOverride: Int? = null,
        val isExtractorPage: Boolean = false,
    ) {
        val resolution: Int?
            get() = resolutionOverride ?: videoResolutionRegex.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()

        fun qualityLabel(fallback: String): String = resolution?.let { "${it}p" } ?: fallback

        fun fileName(): String = url.substringBefore('?').substringAfterLast('/').ifBlank { url }

        fun toVideo() = Video(
            videoUrl = url,
            videoTitle = qualityLabel("WebView capture"),
            resolution = resolution,
            headers = Headers.Builder().apply {
                if (referer.isNotBlank()) add("Referer", referer)
                if (userAgent.isNotBlank()) add("User-Agent", userAgent)
                if (cookies.isNotBlank()) add("Cookie", cookies)
            }.build(),
            initialized = true,
        )
    }

    companion object {
        private const val URL_KEY = "url"
        private const val ANIME_ID_KEY = "anime_id"
        private const val EPISODE_ID_KEY = "episode_id"
        private const val CUSTOM_ENTRY_KEY = "custom_entry"
        private const val CUSTOM_TITLE_KEY = "custom_title"
        private const val CUSTOM_COVER_KEY = "custom_cover"
        fun newIntent(context: Context, url: String, animeId: Long, episodeId: Long) = Intent(context, WebViewCaptureActivity::class.java).apply {
            putExtra(URL_KEY, url)
            putExtra(ANIME_ID_KEY, animeId)
            putExtra(EPISODE_ID_KEY, episodeId)
        }
        fun newCustomIntent(context: Context, url: String) =
            Intent(context, WebViewCaptureActivity::class.java).apply {
                putExtra(URL_KEY, url)
                putExtra(CUSTOM_ENTRY_KEY, true)
            }
    }
}
