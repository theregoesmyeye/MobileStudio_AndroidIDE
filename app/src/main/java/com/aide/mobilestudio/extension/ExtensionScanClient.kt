package com.aide.mobilestudio.extension

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * ExtensionScanClient — GitHub Actions security check status integration.
 *
 *  - dispatchScan: triggers a security check via workflow_dispatch (called after a FIFO queue slot is assigned)
 *  - pollResult: reads scan-results/<id>/<version>.json (check result)
 *  - queueState: reads queue.json (queue / concurrent-run state)
 *
 * GitHub API calls use the PAT registered in GitHubPublisher (the token is never left in logs).
 */
class ExtensionScanClient private constructor(private val context: Context) {
    companion object {
        private const val TAG = "ExtensionScanClient"
        private const val OWNER = "MobileStudio-AndroidIDE"
        private const val REPO = "MobileStudio-Extensions"
        private const val WORKFLOW_FILE = "validate-extension.yml"

        /* Scan stages (same as ExtensionUploadQueue.SCAN_STAGES). */
        val SCAN_STAGES = listOf(
            "Package validation", "Metadata validation", "Static analysis",
            "Dependency scan", "Malware scan", "Permission analysis", "Final validation"
        )

        @Volatile private var instance: ExtensionScanClient? = null
        fun get(context: Context): ExtensionScanClient =
            instance ?: synchronized(this) { instance ?: ExtensionScanClient(context.applicationContext).also { instance = it } }
    }

    data class ScanResult(
        val extId: String,
        val version: String,
        val status: String,       // Passed | Warning | Failed
        val sha256: String,
        val stages: List<StageResult>,
        val note: String
    ) {
        data class StageResult(val stage: String, val status: String, val findings: List<String>)
    }

    /* GitHub API call (PAT is used only in the header, never left in logs). */
    private fun request(url: String, method: String = "GET", body: JSONObject? = null): Pair<Int, String?> {
        var conn: HttpURLConnection = URL(url).openConnection() as HttpURLConnection
        try {
            val token = GitHubPublisher.token(context)
            if (!token.isNullOrBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            if (body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            val text = if (code in 200..299) {
                conn.inputStream.bufferedReader().readText()
            } else {
                runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrNull()
            }
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Triggers a security check (workflow_dispatch). Returns the run URL on success.
     * Fails if the PAT lacks the workflow scope (shown clearly to the user).
     */
    fun dispatchScan(extId: String, version: String, downloadUrl: String, onDone: (ok: Boolean, runUrl: String?, err: String?) -> Unit) {
        Thread {
            try {
                val body = JSONObject()
                    .put("ref", "main")
                    .put("inputs", JSONObject()
                        .put("ext_id", extId)
                        .put("version", version)
                        .put("download_url", downloadUrl))
                val (code, resp) = request(
                    "https://api.github.com/repos/$OWNER/$REPO/actions/workflows/$WORKFLOW_FILE/dispatches",
                    "POST", body
                )
                if (code in 200..299) {
                    // dispatch response is 204 (empty response) — look up the run URL separately
                    onDone(true, "https://github.com/$OWNER/$REPO/actions", null)
                } else {
                    Log.w(TAG, "dispatch failed: HTTP $code (token needs 'workflow' scope)")
                    onDone(false, null, "HTTP $code (GitHub token needs the ‘workflow’ scope)")
                }
            } catch (e: Exception) {
                Log.e(TAG, "dispatchScan failed", e)
                onDone(false, null, e.message)
            }
        }.start()
    }

    /**
     * Reads the latest check result. If there is no result yet, (null, null) — keep polling.
     * Nothing is invented: if the result file does not exist, it is null.
     */
    fun pollResult(extId: String, version: String, onDone: (ScanResult?, String?) -> Unit) {
        Thread {
            var result: ScanResult? = null
            var error: String? = null
            try {
                val url = "https://raw.githubusercontent.com/$OWNER/$REPO/main/scan-results/$extId/$version.json"
                val (code, resp) = request(url)
                if (code == 200 && resp != null) {
                    result = parseScanResult(resp)
                } else if (code == 404) {
                    // No inspection result yet — normal (keep polling)
                } else {
                    error = "HTTP $code"
                }
            } catch (e: Exception) {
                error = e.message
            }
            val r = result
            val e2 = error
            android.os.Handler(context.mainLooper).post { onDone(r, e2) }
        }.start()
    }

    private fun parseScanResult(text: String): ScanResult? {
        return try {
            val o = JSONObject(text)
            val stages = mutableListOf<ScanResult.StageResult>()
            o.optJSONArray("stages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.getJSONObject(i)
                    val findings = mutableListOf<String>()
                    s.optJSONArray("findings")?.let { fa ->
                        for (j in 0 until fa.length()) findings.add(fa.getString(j))
                    }
                    stages.add(ScanResult.StageResult(s.optString("stage"), s.optString("status"), findings))
                }
            }
            ScanResult(
                extId = o.optString("extId"),
                version = o.optString("version"),
                status = o.optString("status", "Failed"),
                sha256 = o.optString("sha256"),
                stages = stages,
                note = o.optString("note")
            )
        } catch (e: Exception) {
            Log.w(TAG, "scan result parse failed", e)
            null
        }
    }

    /* Queue state (queue.json). Null if the file does not exist. */
    fun queueState(onDone: (JSONObject?, String?) -> Unit) {
        Thread {
            var result: JSONObject? = null
            var error: String? = null
            try {
                val url = "https://raw.githubusercontent.com/$OWNER/$REPO/main/queue.json"
                val (code, resp) = request(url)
                if (code == 200 && resp != null) result = JSONObject(resp)
                else if (code != 404) error = "HTTP $code"
            } catch (e: Exception) {
                error = e.message
            }
            val r = result
            val e2 = error
            android.os.Handler(context.mainLooper).post { onDone(r, e2) }
        }.start()
    }
}
