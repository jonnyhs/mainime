package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import com.yausername.ffmpeg.FFmpeg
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
            // Extracts libffmpeg.zip.so next to the yt-dlp runtime; without this the
            // ffmpeg binary yt-dlp spawns for remux/merge cannot run.
            FFmpeg.getInstance().init(context.applicationContext)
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
        val baseName = "yt-dlp-${UUID.randomUUID()}"
        val processId = "anikku-${UUID.randomUUID()}"
        try {
            logcat { "Starting yt-dlp video download" }
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            val request = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-part")
                // Keep stderr limited to real errors: the download-error notification
                // otherwise shows only the long WARNING preamble (old-version and
                // ffmpeg-location notices) and truncates the actual ERROR line.
                addOption("--no-warnings")
                addOption("--newline")
                addOption("--socket-timeout", "30")
                addOption("--retries", "3")
                addOption("--fragment-retries", "3")
                addOption("--remux-video", "mkv")
                // Let yt-dlp choose the final extension (remux target or native format)
                // and locate the produced file by prefix afterwards.
                addOption("--output", File(context.cacheDir, "$baseName.%(ext)s").absolutePath)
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
                    val result = YoutubeDL.getInstance().execute(request, processId) { progress, _, line ->
                        if (progress.isFinite() && progress >= 0f) {
                            onProgress(progress.toInt().coerceIn(0, 100))
                        }
                        if ("[Merger]" in line || "[VideoRemuxer]" in line || line.contains("[ffmpeg]")) {
                            logcat { "yt-dlp post-processing: $line" }
                        }
                    }
                    if (result.exitCode != 0) {
                        throw IllegalStateException(result.err.toUserErrorMessage() ?: "yt-dlp exited with code ${result.exitCode}")
                    }
                    val producedFile = context.cacheDir.listFiles()
                        ?.firstOrNull { it.name.startsWith(baseName) && it.length() > 0L && !it.name.endsWith(".part") }
                        ?: throw IllegalStateException("yt-dlp did not create a video file")
                    destination.openOutputStream().use { output -> producedFile.inputStream().copyTo(output) }
                    logcat { "yt-dlp video copied to download destination (${producedFile.length()} bytes)" }
                    if (continuation.isActive) continuation.resume(Unit)
                } catch (error: Exception) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException(error.message.toUserErrorMessage() ?: error.message ?: "yt-dlp download failed", error),
                        )
                    }
                }
            }
        } finally {
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith(baseName) }
                ?.forEach { it.delete() }
        }
    }

    /**
     * yt-dlp reports failures as one multi-line stderr blob starting with WARNING lines
     * (outdated-version and ffmpeg-location notices are printed there too). Download
     * notifications truncate long texts, so they would only ever show those warnings.
     * Keep the full text in logcat and surface only the ERROR lines to the user.
     */
    private fun String?.toUserErrorMessage(): String? {
        val raw = this?.trim().orEmpty()
        if (raw.isEmpty()) return null
        logcat(LogPriority.ERROR) { "yt-dlp output:\n$raw" }
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // Python tracebacks (e.g. yt-dlp crashing in its ffmpeg post-processor) put the
        // useful "File ..., line ..." context before the final error line; keep the tail.
        if (lines.any { it.startsWith("Traceback (most recent call last)") || it.contains("AttributeError") }) {
            return lines.takeLast(8).joinToString("\n").ifBlank { null }
        }
        val errors = lines.filter { it.startsWith("ERROR:", ignoreCase = true) }
        if (errors.isNotEmpty()) {
            return errors.takeLast(3).joinToString("\n") { it.removePrefix("ERROR:").trim() }
        }
        val meaningful = lines.filterNot { it.startsWith("WARNING:", ignoreCase = true) }
        return (meaningful.ifEmpty { lines }).takeLast(3).joinToString("\n").ifBlank { null }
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
