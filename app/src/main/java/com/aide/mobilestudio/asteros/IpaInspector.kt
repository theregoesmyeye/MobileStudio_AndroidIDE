package com.aide.mobilestudio.asteros

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipException
import java.util.zip.ZipFile

/* App bundle info read from the IPA. Missing values are null. */
data class IpaInfo(
    /* Payload/<name>.app folder name (e.g. "Demo.app") */
    val appFolderName: String?,
    val displayName: String?,
    val bundleId: String?,
    val version: String?,
    val buildVersion: String?,
    val minimumOsVersion: String?,
    val executableName: String?,
    val frameworks: List<String>,
    val appExtensions: List<String>,
    val hasCodeSignature: Boolean,
    val hasMobileProvision: Boolean,
    val deviceFamilies: List<Int>,
    val warnings: List<String>,
)

/**
 * Verdict on whether this IPA can run on this device.
 *
 * [runnable] is always false at the current stage: there is no run engine yet.
 * [cpuCompatible], when not null, only tells whether the CPU could handle it
 * "if there were an engine". The two values are kept separate to avoid confusion.
 */
data class IpaVerdict(
    val runnable: Boolean,
    val cpuCompatible: Boolean?,
    val reasons: List<String>,
    val notes: List<String>,
)

sealed class IpaResult {
    data class Success(
        val info: IpaInfo,
        val mainBinary: MachOResult?,
        val verdict: IpaVerdict,
    ) : IpaResult()

    data class Fail(val reason: String) : IpaResult()
}

/**
 * Opens an IPA (a compressed iOS app bundle) and judges runnability (AsterOS Phase 2-A).
 *
 * What it does:
 * - Reads the .app structure under Payload and Info.plist (XML/binary)
 * - Hands the main executable to the Mach-O analyzer to check architecture/dependent libraries
 * - Frameworks, app extensions (.appex under PlugIns), code signature, provisioning presence
 * - Runnability verdict: reports CPU compatibility and the reason it cannot run separately
 *
 * What it does not do:
 * - Unpack the whole archive (reads only the needed entries via streaming)
 * - Write to arbitrary paths (temp files are at a fixed location and deleted after use)
 * - Execute binaries
 */
object IpaInspector {

    /* Main binaries larger than this are not analyzed; only a warning is left. */
    private const val MAX_BINARY_BYTES = 256L * 1024 * 1024

    /* Info.plist is usually a few KB. Anything larger than this is treated as a suspicious file. */
    private const val MAX_INFO_PLIST_BYTES = 8L * 1024 * 1024

    fun inspect(ipaPath: String, maxBinaryBytes: Long = MAX_BINARY_BYTES): IpaResult {
        val file = File(ipaPath)
        if (!file.isFile) return IpaResult.Fail("Not a file: $ipaPath")
        if (file.length() < 4) return IpaResult.Fail("File too small: ${file.length()}byte")

        val magic = ByteArray(4)
        RandomAccessFile(file, "r").use { raf -> raf.readFully(magic) }
        if (!(magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
                magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte())
        ) {
            return IpaResult.Fail("Not an IPA (ZIP) file (magic=${magic.joinToString(" ") { "%02x".format(it) }})")
        }

        val zip = try {
            ZipFile(file)
        } catch (e: ZipException) {
            return IpaResult.Fail("Corrupted ZIP/IPA: ${e.message}")
        }

        zip.use { z ->
            //1) Internal path safety check + collect .app folder candidates
            val appFolders = LinkedHashSet<String>()
            val allNames = mutableListOf<String>()
            var sawUnsafe = false
            var unsafeName = ""
            val entries = z.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.startsWith("/") || name.contains("..") || name.contains('\\')) {
                    sawUnsafe = true
                    unsafeName = name
                    break
                }
                allNames.add(name)
                val m = Regex("""^Payload/([^/]+\.app)/""").find(name)
                if (m != null) appFolders.add(m.groupValues[1])
            }
            if (sawUnsafe) return IpaResult.Fail("Aborting: unsafe path inside the archive: $unsafeName")
            val appFolder = appFolders.firstOrNull()
                ?: return IpaResult.Fail("Payload/*.app folder not found")
            val appDir = "Payload/$appFolder/"

            //2) Info.plist
            val plistEntry = z.getEntry(appDir + "Info.plist")
                ?: return IpaResult.Fail("Info.plist not found: ${appDir}Info.plist")
            if (plistEntry.size > MAX_INFO_PLIST_BYTES) {
                return IpaResult.Fail("Info.plist is abnormally large: ${plistEntry.size}byte")
            }
            val plistBytes = z.getInputStream(plistEntry)?.use { it.readBytes() }
                ?: return IpaResult.Fail("Could not read Info.plist")
            val plist = Plist.parse(plistBytes)
                ?: return IpaResult.Fail("Could not parse Info.plist (XML/binary plist supported)")

            fun string(key: String): String? = (plist[key] as? String)?.takeIf { it.isNotEmpty() }

            val warnings = mutableListOf<String>()
            if (appFolders.size > 1) warnings.add("There are ${appFolders.size} app folders: only the first ($appFolder) is used")

            val executableName = string("CFBundleExecutable") ?: appFolder.removeSuffix(".app")

            //3) List-type info
            val fwPrefix = appDir + "Frameworks/"
            val frameworks = allNames.mapNotNull { name ->
                if (!name.startsWith(fwPrefix)) return@mapNotNull null
                val rest = name.removePrefix(fwPrefix)
                val folder = rest.substringBefore('/')
                if (folder.endsWith(".framework") && rest.length > folder.length) {
                    folder.removeSuffix(".framework")
                } else null
            }.distinct()
            val exPrefix = appDir + "PlugIns/"
            val extensions = allNames.mapNotNull { name ->
                if (!name.startsWith(exPrefix)) return@mapNotNull null
                val rest = name.removePrefix(exPrefix)
                val folder = rest.substringBefore('/')
                if (folder.endsWith(".appex") && rest.length > folder.length) {
                    folder.removeSuffix(".appex")
                } else null
            }.distinct()
            val hasSignature = z.entries().asSequence().any { it.name.startsWith(appDir + "_CodeSignature/") }
            val hasProvision = z.getEntry(appDir + "embedded.mobileprovision") != null
            val deviceFamilies = (plist["UIDeviceFamily"] as? List<*>)
                ?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()

            //4) Main executable analysis (moved to a temp file, analyzed, then deleted immediately)
            var mainBinary: MachOResult? = null
            val binaryEntry = z.getEntry(appDir + executableName)
            if (binaryEntry == null) {
                warnings.add("Main executable not found: $appDir$executableName")
            } else if (binaryEntry.size > maxBinaryBytes) {
                warnings.add("Main executable is ${binaryEntry.size}byte, too large, so analysis was skipped")
            } else {
                val tmp = File.createTempFile("asteros-ipa-main", ".bin")
                try {
                    var extracted = true
                    z.getInputStream(binaryEntry)?.use { ins ->
                        tmp.outputStream().use { outs ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > maxBinaryBytes) { extracted = false; break }
                                outs.write(buf, 0, n)
                            }
                        }
                    }
                    if (extracted) {
                        mainBinary = MachOAnalyzer.analyze(tmp.absolutePath)
                    } else {
                        warnings.add("Main executable extraction exceeded the ${maxBinaryBytes}byte limit, so analysis was skipped")
                    }
                } finally {
                    tmp.delete()
                }
            }

            val info = IpaInfo(
                appFolderName = appFolder,
                displayName = string("CFBundleDisplayName") ?: string("CFBundleName"),
                bundleId = string("CFBundleIdentifier"),
                version = string("CFBundleShortVersionString"),
                buildVersion = string("CFBundleVersion"),
                minimumOsVersion = string("MinimumOSVersion"),
                executableName = executableName,
                frameworks = frameworks,
                appExtensions = extensions,
                hasCodeSignature = hasSignature,
                hasMobileProvision = hasProvision,
                deviceFamilies = deviceFamilies,
                warnings = warnings,
            )
            return IpaResult.Success(info, mainBinary, judge(info, mainBinary))
        }
    }

    /**
     * Runnability verdict.
     *
     * The fact that "there is no run engine" is a structural
     * constraint common to every IPA, and on top of that the parts that differ per IPA (CPU, dependent libraries)
     * are reported separately. A matching CPU is never written up as runnable.
     */
    private fun judge(info: IpaInfo, mainBinary: MachOResult?): IpaVerdict {
        val reasons = mutableListOf<String>()
        val notes = mutableListOf<String>()
        var cpuCompatible: Boolean? = null

        reasons.add("AsterOS has no execution engine: the Android kernel only loads ELF, and there is no Mach-O loader or dyld translation")
        reasons.add("No iOS system runtime: cannot provide UIKit/CoreFoundation/libSystem (.dylib/.framework)")

        when (mainBinary) {
            is MachOResult.Success -> {
                val archs = mainBinary.architectures
                cpuCompatible = archs.any { it == "arm64" || it == "arm64_32" }
                if (cpuCompatible == true) {
                    notes.add("It has an arm64 slice, so it matches this device's CPU architecture (only meaningful if there were an engine)")
                } else {
                    reasons.add("Main executable has no arm64 slice: ${archs.joinToString()} — cannot run natively on ARM devices")
                }
                if (mainBinary.filetype != "EXECUTE") {
                    notes.add("Main binary filetype is ${mainBinary.filetype} (not EXECUTE)")
                }
                if (mainBinary.dylibs.isNotEmpty()) {
                    notes.add("${mainBinary.dylibs.size} dependent libraries: ${mainBinary.dylibs.take(3).joinToString()}${if (mainBinary.dylibs.size > 3) " ..." else ""}")
                }
                mainBinary.warnings.forEach { notes.add("Mach-O warning: $it") }
            }
            is MachOResult.Fail -> reasons.add("Could not analyze the main executable: ${mainBinary.reason}")
            is MachOResult.NotSupported -> reasons.add("Could not handle the main executable format: ${mainBinary.reason}")
            null -> reasons.add("Main executable is not in the IPA, so CPU compatibility cannot be checked")
        }

        info.minimumOsVersion?.let { notes.add("This app requires at least iOS ${it}") }
        if (!info.hasCodeSignature) notes.add("No code signature (_CodeSignature)")
        if (info.frameworks.isNotEmpty()) notes.add("${info.frameworks.size} bundled frameworks: ${info.frameworks.joinToString()}")
        if (info.appExtensions.isNotEmpty()) notes.add("${info.appExtensions.size} app extensions: ${info.appExtensions.joinToString()}")

        return IpaVerdict(runnable = false, cpuCompatible = cpuCompatible, reasons = reasons, notes = notes)
    }
}
