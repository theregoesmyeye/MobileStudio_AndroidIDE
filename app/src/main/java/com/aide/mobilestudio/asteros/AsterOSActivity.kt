package com.aide.mobilestudio.asteros

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import com.aide.mobilestudio.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AsterOS default screen (Phase 1-A).
 *
 * Rules:
 * - Binary selection uses only the Android-safe document picker API (ACTION_OPEN_DOCUMENT).
 * - The selected file is copied to the cache before analysis and never executed under any circumstances.
 * - If it has ZIP magic, it is treated as an IPA and judged on app bundle info and runnability.
 * - Mach-O analysis runs only on a background thread (never block the UI thread).
 * - Analysis results show read-only information only.
 */
class AsterOSActivity : Activity() {

    private var pickedPath: String? = null
    @Volatile private var analyzing = false

    private lateinit var statusView: TextView
    private lateinit var pathView: TextView
    private lateinit var analyzeButton: Button
    private lateinit var resultView: TextView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.asteros_activity)

        statusView = findViewById(R.id.asteros_status)
        pathView = findViewById(R.id.asteros_file_path)
        analyzeButton = findViewById(R.id.asteros_analyze_button)
        resultView = findViewById(R.id.asteros_result)
        logView = findViewById(R.id.asteros_log)

        analyzeButton.text = "Select and Analyze File"
        analyzeButton.setOnClickListener { onAnalyzeClick() }

        appendLog("AsterOS ready (read-only Mach-O analysis)")
    }

    private fun onAnalyzeClick() {
        if (analyzing) {
            appendLog("Analysis in progress")
            return
        }
        openFilePicker()
    }

    /* Only the safe document picker is used. No external launcher is invoked. */
    private fun openFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQUEST_PICK)
            appendLog("Opening the file picker")
        } catch (e: Exception) {
            statusView.text = "Cannot open the file picker"
            appendLog("File picker failed: ${e.javaClass.simpleName}")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK) return
        if (resultCode != RESULT_OK) {
            appendLog("File selection was cancelled")
            return
        }
        val uri = data?.data
        if (uri == null) {
            appendLog("No file was selected")
            return
        }
        copyToCache(uri)
    }

    /** A content:// URI cannot be passed to the analyzer as a path, so it is copied to the cache. */
    private fun copyToCache(uri: Uri) {
        val target = File(cacheDir, "asteros_picked.bin")
        val stream = try {
            contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        }
        if (stream == null) {
            statusView.text = "Could not open the file"
            appendLog("No input stream: $uri")
            return
        }
        val copied = try {
            stream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
            true
        } catch (e: Exception) {
            statusView.text = "File copy failed"
            appendLog("Copy failed: ${e.javaClass.simpleName} ${e.message}")
            false
        }
        if (!copied) return
        pickedPath = target.absolutePath
        pathView.text = pickedPath
        appendLog("Cache copy complete: ${target.length()}byte")
        analyze(target.absolutePath)
    }

    private fun analyze(path: String) {
        analyzing = true
        analyzeButton.isEnabled = false
        statusView.text = "Analyzing..."
        resultView.text = "Analyzing..."
        appendLog("Analysis started: $path")
        Thread {
            val started = System.currentTimeMillis()
            val isIpa = isZipFile(path)
            val result: Any = if (isIpa) IpaInspector.inspect(path) else MachOAnalyzer.analyze(path)
            val elapsed = System.currentTimeMillis() - started
            runOnUiThread {
                analyzing = false
                analyzeButton.isEnabled = true
                when (result) {
                    is IpaResult -> renderIpa(result, elapsed)
                    is MachOResult -> render(result, elapsed)
                }
            }
        }.start()
    }

    /* Judges IPA (ZIP) status by magic instead of extension (the extension is lost after copying). */
    private fun isZipFile(path: String): Boolean = try {
        java.io.RandomAccessFile(path, "r").use { raf ->
            if (raf.length() < 4) false
            else {
                val b = ByteArray(4)
                raf.readFully(b)
                b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() &&
                    b[2] == 0x03.toByte() && b[3] == 0x04.toByte()
            }
        }
    } catch (e: Exception) {
        false
    }

    private fun renderIpa(result: IpaResult, elapsedMs: Long) {
        when (result) {
            is IpaResult.Fail -> {
                statusView.text = "Failed to open IPA"
                resultView.text = "Failed to open IPA: ${result.reason}"
                appendLog("IPA failed: ${result.reason}")
            }
            is IpaResult.Success -> {
                val info = result.info
                val verdict = result.verdict
                statusView.text = "IPA analysis complete (${elapsedMs}ms) — Run: not possible"
                resultView.text = buildString {
                    appendLine("== App Info ==")
                    info.displayName?.let { appendLine("Name: $it") }
                    info.bundleId?.let { appendLine("Bundle ID: $it") }
                    info.version?.let { appendLine("Version: $it (${info.buildVersion ?: "?"})") }
                    appendLine("App folder: ${info.appFolderName}")
                    info.minimumOsVersion?.let { appendLine("Minimum iOS: $it") }
                    if (info.deviceFamilies.isNotEmpty()) {
                        val fam = info.deviceFamilies.joinToString { if (it == 1) "iPhone" else if (it == 2) "iPad" else "Device ($it)" }
                        appendLine("Target devices: $fam")
                    }
                    appendLine("Executable: ${info.executableName}")
                    appendLine("Frameworks: ${info.frameworks.size}" + if (info.frameworks.isNotEmpty()) " (${info.frameworks.joinToString()})" else "")
                    if (info.appExtensions.isNotEmpty()) {
                        appendLine("App extensions: ${info.appExtensions.joinToString()}")
                    }
                    appendLine("Code signature: ${if (info.hasCodeSignature) "present" else "absent"} / Provisioning: ${if (info.hasMobileProvision) "present" else "absent"}")

                    appendLine()
                    appendLine("== Main Binary ==")
                    when (val mb = result.mainBinary) {
                        is MachOResult.Success -> {
                            appendLine("cpu: ${mb.cputype} / filetype: ${mb.filetype} / ncmds: ${mb.ncmds}")
                            if (mb.architectures.size > 1) {
                                appendLine("fat architectures: ${mb.architectures.joinToString()}")
                            }
                            appendLine("Size: ${mb.fileSize}byte / Segments ${mb.segments.size} / dylib ${mb.dylibs.size}")
                        }
                        is MachOResult.Fail -> appendLine("Analysis failed: ${mb.reason}")
                        is MachOResult.NotSupported -> appendLine("Unsupported format: ${mb.reason}")
                        null -> appendLine("(None)")
                    }

                    appendLine()
                    appendLine("== Run Verdict ==")
                    appendLine("Runnable: No" + if (verdict.cpuCompatible == true) " (CPU architecture matches)" else "")
                    verdict.reasons.forEach { appendLine(" - Reason: $it") }
                    verdict.notes.forEach { appendLine(" - Note: $it") }

                    if (info.warnings.isNotEmpty()) {
                        appendLine()
                        appendLine("== Warnings ==")
                        info.warnings.forEach { appendLine(" ! $it") }
                    }
                }
                appendLog(
                    "IPA complete: ${info.bundleId ?: "?"} / Frameworks ${info.frameworks.size} / " +
                        "Run verdict unavailable"
                )
            }
        }
    }

    private fun render(result: MachOResult, elapsedMs: Long) {
        when (result) {
            is MachOResult.Success -> {
                statusView.text = "Analysis complete (${elapsedMs}ms)"
                resultView.text = buildString {
                    appendLine("magic: ${result.magic}")
                    appendLine("cpu: ${result.cputype} (subtype ${result.cpusubtype})")
                    appendLine("filetype: ${result.filetype}")
                    appendLine("ncmds: ${result.ncmds}")
                    appendLine("file size: ${result.fileSize}byte")
                    if (result.architectures.size > 1) {
                        appendLine("fat architectures: ${result.architectures.joinToString()}")
                    }
                    result.uuid?.let { appendLine("uuid: $it") }
                    appendLine("segments (${result.segments.size}):")
                    for (s in result.segments) {
                        appendLine(
                            " - ${s.name} vmaddr=0x${s.vmaddr.toString(16)} vmsize=${s.vmsize}" +
                                " fileoff=${s.fileoff} filesize=${s.filesize} sections=${s.sectionCount}"
                        )
                    }
                    if (result.dylibs.isNotEmpty()) {
                        appendLine("dylibs (${result.dylibs.size}):")
                        for (lib in result.dylibs) appendLine(" - $lib")
                    }
                    if (result.warnings.isNotEmpty()) {
                        appendLine("warnings (${result.warnings.size}):")
                        for (w in result.warnings) appendLine(" ! $w")
                    }
                }
                appendLog(
                    "Analysis complete: ${result.segments.size} segments, ${result.dylibs.size} dylibs, " +
                        "${result.warnings.size} warnings"
                )
            }
            is MachOResult.Fail -> {
                statusView.text = "Analysis failed"
                resultView.text = "Analysis failed: ${result.reason}"
                appendLog("Failed: ${result.reason}")
            }
            is MachOResult.NotSupported -> {
                statusView.text = "Unsupported file"
                resultView.text = "Unsupported format: ${result.reason}"
                appendLog("Unsupported: ${result.reason}")
            }
        }
    }

    private fun appendLog(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
        logView.text = "$stamp $line\n" + logView.text
    }

    companion object {
        private const val REQUEST_PICK = 1001
    }
}
