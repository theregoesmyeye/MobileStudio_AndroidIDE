package com.aide.mobilestudio

import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Resumable HTTPS download with retries — the shared primitive for every
 * on-device toolchain download.
 *
 * The old download loops (DownloadTask, ToolchainArchiveInstaller,
 * AndroidHostedLlvmInstaller, ClangToolsDownloader) all had the same three
 * defects: a short read timeout with no retry, no Range support, and a
 * truncated/throwaway partial file — so any stall or focus loss meant
 * "start the 2 GB download over from zero".
 *
 * This downloader instead:
 *  - keeps a stable `.part` file (or appends in place when the destination
 *    itself is the part file, e.g. the Gradle launcher jar) and resumes from
 *    its current length with `Range: bytes=<existing>-`, exactly like
 *    JreGradleInstaller and ShellJobService already did;
 *  - treats a 200 response to a Range request (server ignored Range) as
 *    "restart cleanly": the part file is deleted first, never appended to;
 *  - treats 416 (part longer than the server's file) the same way;
 *  - retries transient failures (socket timeout, IO errors, truncated reads)
 *    up to [MAX_ATTEMPTS] with a short backoff, keeping the partial file;
 *  - follows redirects manually so the Range header is re-applied per hop;
 *  - checks the cancellation supplier between chunks and throws
 *    [ProvisioningCancelled] — callers delete the part file on cancel (see
 *    [BuildCancellation]: a cancelled run restarts clean, a failed run
 *    resumes).
 *
 * HTTPS enforcement is opt-in via [requireHttps]: the Android LLVM installer
 * refuses non-HTTPS redirects, and this preserves that policy.
 */
object ResumableDownloader {

    const val MAX_ATTEMPTS = 3
    private val BACKOFF_MS = longArrayOf(2_000L, 5_000L)
    private const val CONNECT_TIMEOUT_MS = 30_000
    /** Generous on purpose: a stalled socket should retry, not fail fast. */
    private const val READ_TIMEOUT_MS = 120_000
    private const val MAX_REDIRECTS = 5

    /**
     * Downloads [url] into [partFile], resuming from its current length when
     * the server honours Range requests. Returns the final byte count.
     *
     * When [totalBytes] is known (e.g. probed via DownloadCenter) and the
     * part file already holds that many bytes, the download is skipped and
     * [totalBytes] is returned — the caller's extraction/verification step
     * still validates the result.
     *
     * [onProgress] is invoked per chunk with (downloaded, total). It runs on
     * the calling thread; callers that touch the UI must post to main.
     */
    fun download(
        url: String,
        partFile: File,
        totalBytes: Long = 0L,
        requireHttps: Boolean = false,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { DownloadCenter.isCancelled() || BuildCancellation.isCancelled }
    ): Long {
        if (totalBytes > 0 && partFile.exists() && partFile.length() >= totalBytes) {
            onProgress(totalBytes, totalBytes)
            return totalBytes
        }
        var lastError: Exception? = null
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                return downloadOnce(url, partFile, totalBytes, requireHttps, onProgress, isCancelled)
            } catch (e: ProvisioningCancelled) {
                throw e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                lastError = e
                // Transient failure: keep the .part file so the next attempt
                // resumes instead of starting over.
                if (attempt < MAX_ATTEMPTS - 1) {
                    try {
                        Thread.sleep(BACKOFF_MS.getOrElse(attempt) { 5_000L })
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ie
                    }
                }
            }
        }
        throw lastError ?: IOException("Download failed: $url")
    }

    private fun downloadOnce(
        url: String,
        partFile: File,
        totalBytes: Long,
        requireHttps: Boolean,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean
    ): Long {
        var currentUrl = url
        var redirects = 0
        while (true) {
            if (requireHttps) {
                require(URL(currentUrl).protocol == "https") {
                    "Refusing non-HTTPS download URL: $currentUrl"
                }
            }
            val existing = if (partFile.exists()) partFile.length() else 0L
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                // Redirects are followed manually so the Range header is
                // re-applied on every hop (HttpURLConnection drops it).
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
                connect()
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("Redirect without Location: $currentUrl")
                    if (++redirects > MAX_REDIRECTS) throw IOException("Too many redirects: $url")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code == 416) {
                    // Part file is longer than the server's file (stale):
                    // discard and restart cleanly.
                    partFile.delete()
                    continue
                }
                if (code != 200 && code != 206) {
                    throw IOException("HTTP $code while downloading $currentUrl")
                }
                val isResume = code == 206
                val remaining = conn.contentLengthLong
                val total = when {
                    isResume -> existing + remaining
                    remaining > 0 -> remaining
                    else -> totalBytes
                }
                if (!isResume && existing > 0) {
                    // Server ignored our Range request: restart cleanly,
                    // never append a full file onto a partial prefix.
                    partFile.delete()
                }
                var downloaded = if (isResume) existing else 0L
                partFile.parentFile?.mkdirs()
                conn.inputStream.use { input ->
                    FileOutputStream(partFile, isResume).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            if (isCancelled()) throw ProvisioningCancelled()
                            val n = input.read(buf)
                            if (n == -1) break
                            out.write(buf, 0, n)
                            downloaded += n
                            onProgress(downloaded, total)
                        }
                    }
                }
                if (total > 0 && downloaded < total) {
                    throw EOFException("Download incomplete: $downloaded / $total bytes received")
                }
                if (downloaded == 0L) throw IOException("Download failed (0 bytes): $url")
                return downloaded
            } finally {
                conn.disconnect()
            }
        }
    }
}
