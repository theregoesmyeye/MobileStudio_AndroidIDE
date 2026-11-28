package com.aide.mobilestudio

import android.content.Context
import kotlinx.coroutines.*
import java.io.File

/**
 * Toolchain downloads, routed through [ToolchainDownloadForegroundService].
 *
 * The old implementation downloaded on a bare coroutine with an
 * Activity-bound AlertDialog, a 30 s read timeout and no resume — switch
 * apps or stall the socket and a multi-hundred-MB download errored out and
 * restarted from zero. Downloads now run in a `dataSync` foreground service
 * with a persistent notification and resume via [ResumableDownloader], so
 * they survive the app losing focus and pick up where they stopped.
 *
 * Signatures are kept: [downloadAndExtract] still blocks until the download
 * finishes (provisioning threads already relied on that), and [start] is
 * still fire-and-forget with an onComplete callback (ToolsActivity). The
 * AlertDialog progress UI is gone — progress lives in the DownloadCenter
 * window and the service notification instead, neither of which is tied to
 * an Activity.
 *
 * If the foreground service cannot be started (e.g. started from the
 * background on Android 12+), the same resumable work runs in-thread as a
 * fallback — still strictly better than the old non-resumable loop.
 */
object DownloadTask {
    @Volatile
    var lastStatus: String = ""

    @Volatile
    private var currentDownloadId: String? = null

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var appContext: Context? = null

    fun isRunning(): Boolean =
        (currentDownloadId != null && ToolchainDownloadCompletion.isActive(currentDownloadId!!)) ||
            currentJob?.isActive == true

    fun cancel() {
        currentJob?.cancel()
        currentJob = null
        // The service observes the cancel via its stop flag / DownloadCenter
        // and completes the job as cancelled.
        appContext?.let { ctx ->
            runCatching { ToolchainDownloadForegroundService.cancel(ctx) }
        }
    }

    fun start(
        context: Context,
        label: String,
        url: String,
        targetDir: File,
        mode: String = "toolchain",
        kind: ToolchainManager.Kind? = null,
        version: String? = null,
        onComplete: (() -> Unit)? = null
    ) {
        if (isRunning()) return
        targetDir.mkdirs()
        appContext = context.applicationContext
        val request = ToolchainDownloadForegroundService.DownloadRequest(
            url = url,
            targetDir = targetDir,
            kind = kind,
            version = version,
            label = label,
            totalBytes = 0L,
            onDone = { result ->
                currentDownloadId = null
                lastStatus = if (result.isSuccess) "all_complete"
                else "failed: ${result.exceptionOrNull()?.message}"
                try {
                    onComplete?.invoke()
                } catch (_: Exception) {
                }
            }
        )
        val id = tryStartService(request)
        if (id != null) {
            currentDownloadId = id
        } else {
            // Service could not start: run the same resumable work on a
            // coroutine and report completion from there.
            currentJob = CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                try {
                    runToolchainDownload(
                        context = appContext,
                        request = request,
                        notify = null,
                        isCancelled = { DownloadCenter.isCancelled() }
                    )
                    request.onDone?.invoke(Result.success(request.targetDir))
                } catch (e: Exception) {
                    request.onDone?.invoke(Result.failure(e))
                }
            }
        }
    }

    /**
     * Blocking download + extract, as used by the provisioning thread
     * (BuildProvisioner) and the Studio UI (StudioShell). Signature kept:
     * returns only when the download finished, throws on failure/cancel.
     * Routes through the foreground service when a Context is available.
     */
    fun downloadAndExtract(
        url: String,
        targetDir: File,
        mode: String,
        kind: ToolchainManager.Kind?,
        version: String?,
        onProgress: (Int, String) -> Unit
    ) {
        val ctx = appContext
        if (ctx != null) {
            downloadAndExtract(ctx, url, targetDir, mode, kind, version, onProgress)
            return
        }
        // No Context (legacy caller): same resumable download, in-thread.
        try {
            runToolchainDownload(
                context = null,
                request = requestFor(url, targetDir, kind, version, onProgress),
                notify = null,
                isCancelled = { DownloadCenter.isCancelled() }
            )
            lastStatus = "all_complete"
        } catch (e: Exception) {
            lastStatus = "failed: ${e.message}"
            throw e
        }
    }

    /** Context overload: downloads through the foreground service. */
    fun downloadAndExtract(
        context: Context,
        url: String,
        targetDir: File,
        mode: String,
        kind: ToolchainManager.Kind?,
        version: String?,
        onProgress: (Int, String) -> Unit
    ) {
        appContext = context.applicationContext
        val request = requestFor(url, targetDir, kind, version, onProgress)
        val id = tryStartService(request)
        if (id == null) {
            // Service could not start: same resumable work, blocking, on
            // this (already background) thread.
            try {
                runToolchainDownload(
                    context = appContext,
                    request = request,
                    notify = null,
                    isCancelled = { DownloadCenter.isCancelled() }
                )
                lastStatus = "all_complete"
            } catch (e: Exception) {
                lastStatus = "failed: ${e.message}"
                throw e
            }
            return
        }
        currentDownloadId = id
        try {
            ToolchainDownloadCompletion.await(id).getOrThrow()
            lastStatus = "all_complete"
        } catch (e: Exception) {
            lastStatus = "failed: ${e.message}"
            throw e
        } finally {
            currentDownloadId = null
        }
    }

    /** Starts the service; null when it could not be started. */
    private fun tryStartService(request: ToolchainDownloadForegroundService.DownloadRequest): String? {
        val ctx = appContext ?: return null
        return try {
            ToolchainDownloadForegroundService.start(ctx, request)
        } catch (e: Exception) {
            null
        }
    }

    private fun requestFor(
        url: String,
        targetDir: File,
        kind: ToolchainManager.Kind?,
        version: String?,
        onProgress: (Int, String) -> Unit
    ): ToolchainDownloadForegroundService.DownloadRequest =
        ToolchainDownloadForegroundService.DownloadRequest(
            url = url,
            targetDir = targetDir,
            kind = kind,
            version = version,
            label = labelFor(kind, version, url),
            totalBytes = 0L,
            onProgress = { downloaded, total, stage ->
                val pct = if (total > 0) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                onProgress(pct, stage)
            }
        )

    private fun labelFor(kind: ToolchainManager.Kind?, version: String?, url: String): String =
        if (kind != null && version != null) "${kind.displayName} $version"
        else url.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "download"
}
