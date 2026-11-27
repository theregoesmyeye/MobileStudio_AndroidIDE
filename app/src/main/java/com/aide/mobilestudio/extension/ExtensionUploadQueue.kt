package com.aide.mobilestudio.extension

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * ExtensionUploadQueue — extension upload/check queue.
 *
 * Policies (always enforced):
 *  - FIFO: the extension uploaded first is checked first
 *  - At most [MAX_CONCURRENT] = 5 concurrent checks
 *  - State machine: Uploading → Uploaded → Waiting → Scanning → Passed/Warning/Failed
 *    → (Failed/Warning → Manual Review) → Approved → Published / Rejected / Cancelled
 *
 * Progress/estimated time:
 *  - Queue position/estimated wait: calculated from the actual queue state (marked "estimated" if uncertain)
 *  - Check elapsed/estimated remaining time: based on measured average check time (never invented;
 *    shown as "unknown" if there is no measurement)
 *
 * State is updated in real time via the local queue file + listener callbacks.
 */
class ExtensionUploadQueue private constructor(private val context: Context) {
    companion object {
        private const val TAG = "ExtensionUploadQueue"
        private const val MAX_CONCURRENT = 5
        private const val PREFS = "extension_upload_queue"

        /* Scan stages (same as the GitHub Actions pipeline stages). */
        val SCAN_STAGES = listOf(
            "Package validation",
            "Metadata validation",
            "Static analysis",
            "Dependency scan",
            "Malware scan",
            "Permission analysis",
            "Final validation"
        )

        @Volatile private var instance: ExtensionUploadQueue? = null
        fun get(context: Context): ExtensionUploadQueue =
            instance ?: synchronized(this) { instance ?: ExtensionUploadQueue(context.applicationContext).also { instance = it } }
    }

    /* Upload/check state machine. */
    enum class Status { Uploading, Uploaded, Waiting, Scanning, Passed, Warning, Failed, ManualReview, Approved, Rejected, Published, Cancelled }

    data class UploadItem(
        val id: String,
        val name: String,
        val version: String,
        val author: String,
        var downloadUrl: String,
        var status: Status,
        var queuedAtMs: Long = 0L,
        var scanStartedAtMs: Long = 0L,
        var progressPercent: Int = 0,
        var currentStage: Int = 0,
        var message: String = ""
    )

    /* Measured average check time (ms) — used only to calculate the estimated remaining time. -1 if there is no measurement. */
    @Volatile private var measuredAvgScanMs: Long = -1L

    private val handler = Handler(Looper.getMainLooper())
    private val items = mutableListOf<UploadItem>()
    private val scanningCount = AtomicInteger(0)
    private var listener: ((UploadItem) -> Unit)? = null

    fun setOnUpdate(l: ((UploadItem) -> Unit)?) { listener = l }

    private fun notify_(item: UploadItem) {
        val snapshot = item.copy()
        persist()
        handler.post { listener?.invoke(snapshot) }
    }

    // ------------------------- enqueue -------------------------

    /**
     * Registers an upload in the queue. Duplicates (same id + version) are rejected.
     * Slots are assigned in queue order (queuedAtMs ascending).
     */
    fun enqueue(item: UploadItem): String? {
        if (items.any { it.id == item.id && it.version == item.version &&
                it.status != Status.Cancelled && it.status != Status.Rejected }) {
            return "This version has already been uploaded: ${item.id} v${item.version}"
        }
        val copy = item.copy(status = Status.Uploading, queuedAtMs = 0L)
        items.add(copy)
        notify_(copy)
        return null
    }

    /* Upload complete → Waiting slot assignment (FIFO). */
    fun markUploaded(id: String, version: String, downloadUrl: String) {
        val item = items.lastOrNull { it.id == id && it.version == version } ?: return
        item.status = Status.Uploaded
        item.downloadUrl = downloadUrl
        item.queuedAtMs = System.currentTimeMillis()
        assignSlots()
        notify_(item)
    }

    fun cancel(id: String, version: String) {
        val item = items.lastOrNull { it.id == id && it.version == version } ?: return
        if (item.status in listOf(Status.Scanning)) {
            // Cancelling mid-inspection requires cancelling the GitHub Actions run — record the state only
            item.message = "Cancellation requested (cancelling the inspection run is handled separately)"
        }
        val wasScanning = item.status == Status.Scanning
        item.status = Status.Cancelled
        if (wasScanning) {
            scanningCount.decrementAndGet()
            assignSlots()
        }
        notify_(item)
    }

    /**
     * FIFO slot assignment: assigns check slots to Waiting items in queuedAtMs ascending order
     * (at most [MAX_CONCURRENT] concurrent runs). Whatever was uploaded first is always checked first.
     */
    private fun assignSlots() {
        val waiting = items.filter { it.status == Status.Uploaded || it.status == Status.Waiting }
            .sortedBy { if (it.queuedAtMs == 0L) Long.MAX_VALUE else it.queuedAtMs }
        var free = MAX_CONCURRENT - scanningCount.get()
        for (item in waiting) {
            if (free <= 0) {
                if (item.status == Status.Uploaded) {
                    item.status = Status.Waiting
                    notify_(item)
                }
                continue
            }
            item.status = Status.Scanning
            item.scanStartedAtMs = System.currentTimeMillis()
            item.progressPercent = 0
            item.currentStage = 0
            scanningCount.incrementAndGet()
            free--
            notify_(item)
            // Inspection trigger (GitHub Actions workflow_dispatch + status polling)
            triggerScan(item)
        }
    }

    private fun triggerScan(item: UploadItem) {
        try {
            val client = ExtensionScanClient.get(context)
            val who = DeveloperProfile.get(context)
            if (who == null || !GitHubPublisher.hasToken(context)) {
                // Without a PAT, GitHub Actions cannot be triggered — go to manual review state
                item.status = Status.ManualReview
                item.message = "No GitHub token, so automated inspection cannot be triggered"
                scanningCount.decrementAndGet()
                assignSlots()
                notify_(item)
                return
            }
            client.dispatchScan(item.id, item.version, item.downloadUrl) { ok, runUrl, err ->
                handler.post {
                    if (ok) {
                        item.message = runUrl ?: ""
                        pollScan(item)
                    } else {
                        item.status = Status.Failed
                        item.message = "Failed to trigger inspection: ${err ?: "unknown"}"
                        scanningCount.decrementAndGet()
                        assignSlots()
                        notify_(item)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "triggerScan failed", e)
            item.status = Status.Failed
            item.message = "Error triggering inspection: ${e.message}"
            scanningCount.decrementAndGet()
            assignSlots()
            notify_(item)
        }
    }

    /* Check status polling + progress update (measurement-based; shown as unknown if there is no measurement). */
    private fun pollScan(item: UploadItem) {
        val client = ExtensionScanClient.get(context)
        client.pollResult(item.id, item.version) { result, err ->
            handler.post {
                when {
                    err != null -> {
                        // Transient polling error — retry (increase the polling interval with no max limit)
                        handler.postDelayed({ if (item.status == Status.Scanning) pollScan(item) }, 15_000)
                    }
                    result != null -> {
                        applyResult(item, result)
                    }
                    else -> {
                        // No result yet — stay on Scanning, estimate progress from elapsed time
                        item.progressPercent = estimatedProgress(item)
                        notify_(item)
                        handler.postDelayed({ if (item.status == Status.Scanning) pollScan(item) }, 10_000)
                    }
                }
            }
        }
    }

    private fun applyResult(item: UploadItem, result: ExtensionScanClient.ScanResult) {
        item.progressPercent = 100
        item.currentStage = ExtensionScanClient.SCAN_STAGES.size
        item.status = when {
            result.status == "Failed" -> Status.Failed
            result.status == "Warning" -> Status.ManualReview
            else -> Status.Passed
        }
        val elapsed = if (item.scanStartedAtMs > 0) System.currentTimeMillis() - item.scanStartedAtMs else -1L
        if (elapsed > 0) recordScanDuration(elapsed)
        item.message = "Inspection ${result.status} (SHA-256: ${result.sha256.take(12)}…)"
        scanningCount.decrementAndGet()
        assignSlots()
        notify_(item)
    }

    /* Records the measured check time (moving average of recent values). */
    private fun recordScanDuration(ms: Long) {
        measuredAvgScanMs = if (measuredAvgScanMs < 0) ms else (measuredAvgScanMs + ms) / 2
    }

    // ------------------------- progress / estimates -------------------------

    private fun estimatedProgress(item: UploadItem): Int {
        if (item.scanStartedAtMs <= 0) return 0
        val elapsed = System.currentTimeMillis() - item.scanStartedAtMs
        val expected = if (measuredAvgScanMs > 0) measuredAvgScanMs else 8 * 60 * 1000L // Default estimate
        return ((elapsed * 100) / expected).toInt().coerceIn(0, 95)
    }

    /* Queue position (1-based). Null if not in the queue. */
    fun queuePosition(id: String, version: String): Int? {
        val waiting = items.filter { it.status == Status.Waiting }
            .sortedBy { if (it.queuedAtMs == 0L) Long.MAX_VALUE else it.queuedAtMs }
        val idx = waiting.indexOfFirst { it.id == id && it.version == version }
        return if (idx >= 0) idx + 1 else null
    }

    /* Estimated wait time (minutes). Null if measurements are insufficient (shown as "Estimated time: unknown"). */
    fun estimatedWaitMinutes(id: String, version: String): Int? {
        val pos = queuePosition(id, version) ?: return null
        val avg = if (measuredAvgScanMs > 0) measuredAvgScanMs else return null
        val ahead = pos - 1 + scanningCount.get()
        return ((ahead * avg) / 60000L).toInt().coerceAtLeast(1)
    }

    /**
     * User-facing status text. Values that cannot be measured are not invented;
     * they are clearly marked "estimated"/"unknown".
     */
    fun statusText(item: UploadItem): String = buildString {
        append("Status: ${item.status}")
        when (item.status) {
            Status.Waiting -> {
                queuePosition(item.id, item.version)?.let { append("\nQueue position: $it") }
                estimatedWaitMinutes(item.id, item.version)?.let {
                    append("\nEstimated wait: $it min")
                } ?: append("\nEstimated wait: unknown")
            }
            Status.Scanning -> {
                val stage = SCAN_STAGES.getOrNull(item.currentStage) ?: "Scanning"
                append("\nStage: $stage")
                append("\nProgress: ${item.progressPercent}% (estimated)")
                if (item.scanStartedAtMs > 0) {
                    val elapsed = System.currentTimeMillis() - item.scanStartedAtMs
                    append("\nElapsed: ${elapsed / 60000}m ${(elapsed % 60000) / 1000}s")
                    if (measuredAvgScanMs > 0) {
                        val remaining = (measuredAvgScanMs - elapsed).coerceAtLeast(0)
                        append("\nEstimated remaining: ${remaining / 60000}m ${(remaining % 60000) / 1000}s")
                    } else {
                        append("\nEstimated remaining: unknown")
                    }
                }
            }
            else -> if (item.message.isNotBlank()) append("\n${item.message}")
        }
    }

    // ------------------------- queries / persistence -------------------------

    fun items(): List<UploadItem> = items.toList()

    fun myUploads(author: String): List<UploadItem> = items.filter { it.author == author }

    private fun queueFile(): File = File(context.filesDir, "extensions/upload_queue.json")

    private fun persist() {
        try {
            val arr = JSONArray()
            for (it in items) {
                arr.put(JSONObject()
                    .put("id", it.id).put("name", it.name).put("version", it.version)
                    .put("author", it.author).put("downloadUrl", it.downloadUrl)
                    .put("status", it.status.name).put("queuedAtMs", it.queuedAtMs)
                    .put("scanStartedAtMs", it.scanStartedAtMs)
                    .put("progressPercent", it.progressPercent)
                    .put("currentStage", it.currentStage)
                    .put("message", it.message))
            }
            queueFile().parentFile?.mkdirs()
            queueFile().writeText(arr.toString(2))
        } catch (e: Exception) {
            Log.w(TAG, "persist failed", e)
        }
    }

    /* Restored on app restart. Items that were in progress (Scanning) switch to manual review. */
    fun restore() {
        try {
            val f = queueFile()
            if (!f.isFile) return
            val arr = JSONArray(f.readText())
            items.clear()
            scanningCount.set(0)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val status = runCatching { Status.valueOf(o.optString("status")) }.getOrDefault(Status.Uploaded)
                val item = UploadItem(
                    id = o.optString("id"), name = o.optString("name"),
                    version = o.optString("version"), author = o.optString("author"),
                    downloadUrl = o.optString("downloadUrl"),
                    status = if (status == Status.Scanning) Status.ManualReview else status,
                    queuedAtMs = o.optLong("queuedAtMs"),
                    scanStartedAtMs = o.optLong("scanStartedAtMs"),
                    progressPercent = o.optInt("progressPercent"),
                    currentStage = o.optInt("currentStage"),
                    message = o.optString("message")
                )
                items.add(item)
            }
        } catch (e: Exception) {
            Log.w(TAG, "restore failed", e)
        }
    }
}
