package com.aide.mobilestudio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground service that downloads + extracts build tools (JDK, Gradle, NDK,
 * SDK, Python, ARM64 tools, ...) with resume, so a download survives the app
 * losing focus.
 *
 * Why this exists: the old path (DownloadTask) downloaded on a bare coroutine
 * with an Activity-bound progress dialog, a 30 s read timeout and no resume —
 * switch apps or let the socket stall and the whole multi-hundred-MB download
 * errored out and restarted from zero. This service instead:
 *  - runs as a `dataSync` foreground service with a persistent low-importance
 *    notification (modelled on ModelDownloadService / GradleBuildService),
 *    so Android does not throttle or kill it when the app goes to background;
 *  - downloads through [ResumableDownloader] (Range resume + 3 attempts),
 *    keeping a stable `.part` file next to the target;
 *  - publishes progress to [DownloadCenter] so the existing Download Manager
 *    window keeps working unchanged, and mirrors it in the notification.
 *
 * The service owns no approval UI: callers still go through
 * DownloadCenter.confirm() first (or auto-approve headless, as before) and
 * only start the service once the download may begin.
 *
 * Honest ceiling (same as ModelDownloadService): a foreground service keeps
 * the download alive while the app is backgrounded, not after a force-stop
 * or a process kill — but the `.part` file survives those, so the next
 * explicit start resumes instead of restarting.
 */
class ToolchainDownloadForegroundService : Service() {

    /** One toolchain download job, as started by [start]. */
    data class DownloadRequest(
        val url: String,
        val targetDir: File,
        val kind: ToolchainManager.Kind?,
        val version: String?,
        val label: String,
        val totalBytes: Long = 0L,
        /** (downloaded, total, stage text) — invoked on the worker thread. */
        val onProgress: ((downloaded: Long, total: Long, stage: String) -> Unit)? = null,
        /** Invoked on the worker thread when the job finishes. */
        val onDone: ((Result<File>) -> Unit)? = null
    )

    companion object {
        const val ACTION_START = "com.aide.mobilestudio.toolchain.DOWNLOAD_START"
        const val ACTION_CANCEL = "com.aide.mobilestudio.toolchain.DOWNLOAD_CANCEL"
        private const val EXTRA_ID = "download_id"
        private const val EXTRA_URL = "url"
        private const val EXTRA_TARGET_DIR = "target_dir"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_VERSION = "version"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_TOTAL_BYTES = "total_bytes"

        private const val CHANNEL_ID = "toolchain_downloads"
        private const val NOTIFICATION_ID = 4402

        /**
         * Starts a download in the foreground service and returns its id.
         * Throws if the service cannot be started (e.g. started from the
         * background on Android 12+); callers fall back to the in-thread
         * resumable download in that case.
         */
        fun start(context: Context, request: DownloadRequest): String {
            val id = UUID.randomUUID().toString()
            val intent = Intent(context, ToolchainDownloadForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ID, id)
                putExtra(EXTRA_URL, request.url)
                putExtra(EXTRA_TARGET_DIR, request.targetDir.absolutePath)
                putExtra(EXTRA_KIND, request.kind?.name ?: "")
                putExtra(EXTRA_VERSION, request.version ?: "")
                putExtra(EXTRA_LABEL, request.label)
                putExtra(EXTRA_TOTAL_BYTES, request.totalBytes)
            }
            ToolchainDownloadCompletion.register(id, request)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                ToolchainDownloadCompletion.fail(id, e)
                throw e
            }
            return id
        }

        /** Asks the running service to cancel the current download. */
        fun cancel(context: Context) {
            val intent = Intent(context, ToolchainDownloadForegroundService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }

    @Volatile private var stopRequested = false
    @Volatile private var activeId: String? = null
    private lateinit var notificationManager: NotificationManager
    private var lastNotifyAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        notificationManager = getSystemService(NotificationManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                // The worker notices on its next chunk and aborts via
                // DownloadCenter.cancel() (which also stops provisioning).
                stopRequested = true
                DownloadCenter.cancel()
                if (activeId == null) stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> Unit
            else -> return START_NOT_STICKY
        }

        val id = intent.getStringExtra(EXTRA_ID) ?: return START_NOT_STICKY
        if (activeId != null) {
            // Downloads are serialised by callers; fail fast rather than
            // queueing behind an unrelated job.
            ToolchainDownloadCompletion.complete(id, Result.failure(IllegalStateException("Another toolchain download is already running")))
            return START_NOT_STICKY
        }
        val request = DownloadRequest(
            url = intent.getStringExtra(EXTRA_URL).orEmpty(),
            targetDir = File(intent.getStringExtra(EXTRA_TARGET_DIR).orEmpty()),
            kind = intent.getStringExtra(EXTRA_KIND)?.takeIf { it.isNotEmpty() }?.let { runCatching { ToolchainManager.Kind.valueOf(it) }.getOrNull() },
            version = intent.getStringExtra(EXTRA_VERSION)?.takeIf { it.isNotEmpty() },
            label = intent.getStringExtra(EXTRA_LABEL).orEmpty(),
            totalBytes = intent.getLongExtra(EXTRA_TOTAL_BYTES, 0L),
            // Lambdas cannot travel in an Intent: take them from the
            // registry entry created by start().
            onProgress = ToolchainDownloadCompletion.request(id)?.onProgress,
            onDone = ToolchainDownloadCompletion.request(id)?.onDone
        )
        if (request.url.isBlank() || request.label.isBlank()) {
            ToolchainDownloadCompletion.complete(id, Result.failure(IllegalArgumentException("Toolchain download started without url/label")))
            return START_NOT_STICKY
        }

        stopRequested = false
        activeId = id
        // Must happen within seconds of startForegroundService.
        startForeground(NOTIFICATION_ID, buildNotification(request.label, 0L, request.totalBytes, "Starting…"))
        Thread {
            try {
                val produced = runToolchainDownload(
                    context = applicationContext,
                    request = request,
                    notify = { label, downloaded, total, stage -> updateNotification(label, downloaded, total, stage) },
                    // Deliberately NOT BuildCancellation.isCancelled here:
                    // that flag is only reset by the next provisioning
                    // begin(), so a stale cancel from an earlier run would
                    // abort a fresh ToolsActivity download instantly.
                    // User cancels arrive via stopRequested (notification)
                    // or DownloadCenter (window / confirm flow), both of
                    // which DownloadCenter.cancel() also forwards to
                    // BuildCancellation for the provisioning loop.
                    isCancelled = { stopRequested || DownloadCenter.isCancelled() }
                )
                ToolchainDownloadCompletion.complete(id, Result.success(produced))
            } catch (e: Exception) {
                ToolchainDownloadCompletion.complete(id, Result.failure(e))
            } finally {
                activeId = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }

    private fun updateNotification(label: String, downloaded: Long, total: Long, stage: String) {
        val now = System.currentTimeMillis()
        if (now - lastNotifyAt < 500L && downloaded < total) return
        lastNotifyAt = now
        notificationManager.notify(NOTIFICATION_ID, buildNotification(label, downloaded, total, stage))
    }

    private fun buildNotification(label: String, downloaded: Long, total: Long, stage: String): Notification {
        val pct = if (total > 0) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
        val text = if (total > 0) {
            "${formatMb(downloaded)} / ${formatMb(total)} ($pct%)"
        } else {
            "${formatMb(downloaded)} downloaded"
        }
        val cancelIntent = Intent(this, ToolchainDownloadForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this, 0, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading: $label")
            .setContentText(if (stage.isNotBlank() && stage != text) stage else text)
            .setProgress(if (total > 0) 100 else 0, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPending)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Toolchain downloads", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows build-tool download progress"
            }
        )
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024) "%.2f GB".format(mb / 1024.0) else "%.1f MB".format(mb)
    }
}

/**
 * Completion registry bridging the async service and the synchronous
 * [DownloadTask.downloadAndExtract] callers: the service completes the
 * future (and invokes the request's onDone) when its worker finishes, and
 * blocking callers await the future.
 */
internal object ToolchainDownloadCompletion {
    private data class Entry(
        val future: CompletableFuture<Result<File>>,
        val request: ToolchainDownloadForegroundService.DownloadRequest
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    fun register(id: String, request: ToolchainDownloadForegroundService.DownloadRequest): CompletableFuture<Result<File>> {
        val future = CompletableFuture<Result<File>>()
        entries[id] = Entry(future, request)
        return future
    }

    fun request(id: String): ToolchainDownloadForegroundService.DownloadRequest? =
        entries[id]?.request

    fun isActive(id: String): Boolean = entries.containsKey(id)

    fun complete(id: String, result: Result<File>) {
        val entry = entries.remove(id) ?: return
        entry.future.complete(result)
        runCatching { entry.request.onDone?.invoke(result) }
    }

    /**
     * Completes the future with a failure WITHOUT invoking onDone: used when
     * the service itself could not be started, so the caller falls back to
     * running the work itself and reports completion from there.
     */
    fun fail(id: String, error: Exception) {
        entries.remove(id)?.future?.complete(Result.failure(error))
    }

    /** Blocks until the service finishes the download with [id]. */
    fun await(id: String): Result<File> {
        val entry = entries[id]
            ?: return Result.failure(IllegalStateException("Toolchain download $id was never started"))
        return try {
            entry.future.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Result.failure(e)
        } catch (e: java.util.concurrent.ExecutionException) {
            Result.failure(e.cause ?: e)
        }
    }
}

/**
 * The actual download + extract work, shared by the foreground service and
 * the in-thread fallback in [DownloadTask] (used when the service cannot be
 * started, e.g. from the background on Android 12+).
 *
 * Runs on the calling thread. Publishes progress/stage/done/fail to
 * [DownloadCenter] and mirrors it to the request's onProgress listener.
 * [notify] additionally mirrors progress into the foreground notification
 * (null in the fallback path).
 *
 * Returns the produced file: the target dir for archives, the downloaded
 * file for plain (non-archive) URLs.
 */
internal fun runToolchainDownload(
    context: Context?,
    request: ToolchainDownloadForegroundService.DownloadRequest,
    notify: ((label: String, downloaded: Long, total: Long, stage: String) -> Unit)?,
    isCancelled: () -> Boolean
): File {
    val url = request.url
    val targetDir = request.targetDir
    val label = request.label
    val fileName = url.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "download.bin"
    val isArchive = ToolchainArchiveExtractor.isArchive(url)

    ensureDownloadCenterTask(label, url, targetDir, fileName, request.totalBytes)

    // Stable part file per URL, so a later retry resumes instead of
    // restarting — and a different URL never resumes into another file.
    val partFile: File
    val destFile: File
    if (isArchive) {
        val parent = targetDir.parentFile ?: targetDir
        partFile = File(parent, ".download_${Integer.toUnsignedString(url.hashCode(), 16)}.part")
        destFile = partFile
        cleanupStaleParts(parent, partFile)
    } else {
        destFile = File(targetDir, fileName)
        partFile = destFile
    }

    fun publish(downloaded: Long, total: Long, stage: String) {
        DownloadCenter.progress(downloaded, total)
        if (stage.isNotBlank()) DownloadCenter.stage(stage)
        request.onProgress?.invoke(downloaded, total, stage)
        notify?.invoke(label, downloaded, total, stage)
    }

    try {
        targetDir.mkdirs()
        val downloaded = ResumableDownloader.download(
            url = url,
            partFile = partFile,
            totalBytes = request.totalBytes,
            onProgress = { done, total ->
                val pct = if (total > 0) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                val mb = done / 1024 / 1024
                val totalMb = if (total > 0) " / ${total / 1024 / 1024} MB" else ""
                publish(done, total, "$mb MB$totalMb ($pct%)")
            },
            isCancelled = isCancelled
        )
        if (isArchive) {
            publish(downloaded, downloaded, "Extracting archive...")
            try {
                ToolchainArchiveExtractor.extract(url, partFile, targetDir) { name ->
                    val detail = "Extracting: $name"
                    DownloadCenter.stageDetail(detail)
                    request.onProgress?.invoke(downloaded, downloaded, detail)
                    notify?.invoke(label, downloaded, downloaded, detail)
                }
            } catch (e: Exception) {
                // Corrupt or incomplete archive: never resume into it.
                partFile.delete()
                throw e
            }
            partFile.delete()
            DownloadCenter.done("$label installed")
            if (context != null && request.kind != null && request.version != null) {
                runCatching { ToolchainManager(context).setActiveVersion(request.kind, request.version) }
            }
            return targetDir
        } else {
            DownloadCenter.done("$label installed")
            if (context != null && request.kind != null && request.version != null) {
                runCatching { ToolchainManager(context).setActiveVersion(request.kind, request.version) }
            }
            return destFile
        }
    } catch (e: Exception) {
        if (e is ProvisioningCancelled || isCancelled()) {
            // User cancelled: drop the partial file (BuildCancellation
            // contract — a cancelled run restarts clean, a failed run
            // resumes). DownloadCenter.cancel() also stops provisioning.
            partFile.delete()
            DownloadCenter.cancel()
            throw ProvisioningCancelled()
        }
        DownloadCenter.fail(e.message ?: "Download failed")
        throw e
    }
}

/** Keeps the Task confirm()/begin() already created; never clobbers it. */
private fun ensureDownloadCenterTask(
    label: String,
    url: String,
    targetDir: File,
    fileName: String,
    totalBytes: Long
) {
    val current = DownloadCenter.state.value
    if (current != null && current.url == url &&
        current.status != DownloadCenter.Status.DONE &&
        current.status != DownloadCenter.Status.FAILED &&
        current.status != DownloadCenter.Status.CANCELLED
    ) {
        return
    }
    DownloadCenter.begin(label, url, targetDir.absolutePath, fileName, totalBytes)
}

/** Deletes stale `.part` files for other URLs in the same directory. */
private fun cleanupStaleParts(parent: File, keep: File) {
    runCatching {
        parent.listFiles()
            ?.filter { it.name.startsWith(".download_") && it.name.endsWith(".part") && it != keep }
            ?.forEach { it.delete() }
    }
}
