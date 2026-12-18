package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import logcat.LogPriority
import okhttp3.Headers
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Uses FFmpeg for direct and adaptive media, with yt-dlp for extractor pages and as a fallback.
 *
 * yt-dlp can only write to a filesystem path, while downloads may be stored through SAF. The
 * temporary file is therefore written to the app cache and copied to [destination] only after a
 * successful yt-dlp run.
 */
class ExternalDownloadEngine(
    private val context: Context,
) {

    suspend fun download(
        url: String,
        headers: Headers,
        cookies: String?,
        destination: UniFile,
        onProgress: (Int) -> Unit,
        ffmpegDownload: suspend () -> Unit,
    ) {
        // ANK -->
        if (url.isAdaptiveStream() || url.isDirectVideoFile()) {
            try {
                ffmpegDownload()
            } catch (ffmpegError: Exception) {
                if (ffmpegError is CancellationException) throw ffmpegError
                logcat(LogPriority.WARN, ffmpegError) { "FFmpeg failed for adaptive stream; trying yt-dlp" }
                try {
                    downloadWithYoutubeDl(url, headers, cookies, destination, onProgress)
                } catch (youtubeDlError: Exception) {
                    if (youtubeDlError is CancellationException) throw youtubeDlError
                    youtubeDlError.addSuppressed(ffmpegError)
                    throw youtubeDlError
                }
            }
        } else {
            downloadWithYoutubeDl(url, headers, cookies, destination, onProgress)
        }
        // ANK <--
    }

    suspend fun updateYoutubeDl() {
        YoutubeDL.getInstance().apply {
            init(context.applicationContext)
            updateYoutubeDL(context.applicationContext)
        }
    }

    private suspend fun downloadWithYoutubeDl(
        url: String,
        headers: Headers,
        cookies: String?,
        destination: UniFile,
        onProgress: (Int) -> Unit,
    ) {
        val outputFile = File(context.cacheDir, "yt-dlp-${UUID.randomUUID()}.mkv")
        val processId = "anikku-${UUID.randomUUID()}"
        try {
            logcat { "Starting yt-dlp video download" }
            YoutubeDL.getInstance().init(context.applicationContext)
            val request = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-part")
                addOption("--newline")
                addOption("--socket-timeout", "30")
                addOption("--retries", "3")
                addOption("--fragment-retries", "3")
                addOption("--remux-video", "mkv")
                addOption("--output", outputFile.absolutePath)
                headers.forEach { header ->
                    if (!header.first.equals("Cookie", ignoreCase = true)) {
                        addOption("--add-header", "${header.first}: ${header.second}")
                    }
                }
                cookies?.takeIf(String::isNotBlank)?.let { addOption("--add-header", "Cookie: $it") }
            }

            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    YoutubeDL.getInstance().destroyProcessById(processId)
                }
                try {
                    val result = YoutubeDL.getInstance().execute(request, processId) { progress, _, _ ->
                        if (progress.isFinite() && progress >= 0f) {
                            onProgress(progress.toInt().coerceIn(0, 100))
                        }
                    }
                    if (result.exitCode != 0) {
                        throw IllegalStateException(result.err.ifBlank { "yt-dlp exited with code ${result.exitCode}" })
                    }
                    if (outputFile.length() == 0L) {
                        throw IllegalStateException("yt-dlp did not create a video file")
                    }
                    destination.openOutputStream().use { output -> outputFile.inputStream().copyTo(output) }
                    logcat { "yt-dlp video copied to download destination (${outputFile.length()} bytes)" }
                    if (continuation.isActive) continuation.resume(Unit)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        } finally {
            outputFile.delete()
        }
    }

    private fun String.isAdaptiveStream(): Boolean {
        val path = substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".mpd")
    }

    private fun String.isDirectVideoFile(): Boolean {
        val path = substringBefore('?').substringBefore('#').lowercase()
        return listOf(".mp4", ".m4v", ".mkv", ".mov", ".webm").any(path::endsWith)
    }
}
