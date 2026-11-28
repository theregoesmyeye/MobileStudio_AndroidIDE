package com.aide.mobilestudio

import android.system.Os
import com.aide.mobilestudio.ZstdInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Archive extraction for toolchain downloads. Moved verbatim out of
 * DownloadTask so the foreground download service can use it without
 * duplicating the logic.
 *
 * Semantics are unchanged from DownloadTask: tar/zip entries strip their
 * top-level directory, .deb files extract data.tar.xz with the Termux
 * prefix remapped.
 */
internal object ToolchainArchiveExtractor {

    fun isArchive(url: String): Boolean =
        url.endsWith(".tar.gz") || url.endsWith(".tgz") ||
            url.endsWith(".tar.xz") || url.endsWith(".tar.zst") ||
            url.endsWith(".zip") || url.endsWith(".deb")

    /** Extracts [archive] into [targetDir]; [onEntry] gets each member name. */
    fun extract(url: String, archive: File, targetDir: File, onEntry: ((String) -> Unit)? = null) {
        when {
            url.endsWith(".tar.gz") || url.endsWith(".tgz") -> {
                GZIPInputStream(archive.inputStream().buffered()).use { gzip ->
                    TarArchiveInputStream(gzip).use { tar -> extractTar(tar, targetDir, onEntry) }
                }
            }
            url.endsWith(".tar.xz") -> {
                XZInputStream(archive.inputStream().buffered()).use { xz ->
                    TarArchiveInputStream(xz).use { tar -> extractTar(tar, targetDir, onEntry) }
                }
            }
            url.endsWith(".tar.zst") -> {
                FileInputStream(archive).use { fileIn ->
                    ZstdInputStream(fileIn.buffered()).use { zstd ->
                        TarArchiveInputStream(zstd).use { tar -> extractTar(tar, targetDir, onEntry) }
                    }
                }
            }
            url.endsWith(".zip") -> {
                ZipInputStream(archive.inputStream().buffered()).use { zip -> extractZip(zip, targetDir, onEntry) }
            }
            url.endsWith(".deb") -> {
                extractDeb(archive, targetDir)
            }
            else -> error("Unsupported archive format: $url")
        }
    }

    private fun extractTar(tar: TarArchiveInputStream, targetDir: File, onEntry: ((String) -> Unit)? = null) {
        while (true) {
            val entry = tar.nextTarEntry ?: break
            val name = entry.name.substringAfter('/') // strip top-level dir
            if (name.isEmpty()) continue
            onEntry?.invoke(name)
            val outFile = File(targetDir, name)
            if (entry.isDirectory) {
                outFile.mkdirs()
            } else {
                outFile.parentFile?.mkdirs()
                FileOutputStream(outFile).use { output ->
                    tar.copyTo(output)
                }
                outFile.setExecutable(true, false)
            }
        }
    }

    private fun extractZip(zip: ZipInputStream, targetDir: File, onEntry: ((String) -> Unit)? = null) {
        while (true) {
            val entry = zip.nextEntry ?: break
            val name = entry.name.substringAfter('/') // strip top-level dir
            if (name.isEmpty()) { zip.closeEntry(); continue }
            onEntry?.invoke(name)
            val outFile = File(targetDir, name)
            if (entry.isDirectory) {
                outFile.mkdirs()
            } else {
                outFile.parentFile?.mkdirs()
                FileOutputStream(outFile).use { output ->
                    zip.copyTo(output)
                }
                outFile.setExecutable(true, false)
            }
            zip.closeEntry()
        }
    }

    private fun extractDeb(debFile: File, targetDir: File) {
        val dataTarXz = File(targetDir.parentFile ?: targetDir, "data.tar.xz")
        try {
            extractArMember(debFile, "data.tar.xz", dataTarXz)
            XZInputStream(dataTarXz.inputStream().buffered()).use { xz ->
                extractTarStreamRemap(
                    input = xz,
                    destDir = targetDir,
                    stripPrefix = "data/data/com.termux/files/usr"
                )
            }
        } finally {
            dataTarXz.delete()
        }
    }

    private fun extractArMember(arFile: File, memberName: String, dest: File) {
        arFile.inputStream().buffered().use { input ->
            val magic = ByteArray(8)
            input.read(magic)
            check(String(magic) == "!<arch>\n") { "Not a valid .deb file" }
            val hdrBuf = ByteArray(60)
            while (true) {
                val n = input.read(hdrBuf)
                if (n < 60) throw RuntimeException("DEB member not found: $memberName")
                val name = String(hdrBuf, 0, 16).trim().trimEnd('/')
                val size = String(hdrBuf, 48, 10).trim().toLong()
                if (name == memberName.trimEnd('/')) {
                    FileOutputStream(dest).use { out ->
                        var rem = size
                        val buf = ByteArray(32 * 1024)
                        while (rem > 0) {
                            val r = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                            if (r < 0) break
                            out.write(buf, 0, r)
                            rem -= r
                        }
                    }
                    return
                } else {
                    var rem = size + (size % 2)
                    val buf = ByteArray(4096)
                    while (rem > 0) {
                        val r = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (r < 0) break
                        rem -= r
                    }
                }
            }
        }
    }

    private fun extractTarStreamRemap(
        input: java.io.InputStream,
        destDir: File,
        stripPrefix: String
    ) {
        TarArchiveInputStream(input).use { tar ->
            while (true) {
                val entry = tar.nextTarEntry ?: break
                val name = entry.name
                if (name.startsWith(stripPrefix + "/") || name == stripPrefix) {
                    val relName = name.substring(stripPrefix.length).removePrefix("/")
                    val outFile = File(destDir, relName)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else if (entry.isSymbolicLink) {
                        outFile.parentFile?.mkdirs()
                        runCatching { if (outFile.exists()) outFile.delete() }
                        runCatching { Os.symlink(entry.linkName, outFile.absolutePath) }
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { output ->
                            tar.copyTo(output)
                        }
                        outFile.setReadable(true, false)
                        val executable = (entry.mode and 0b001_001_001) != 0 ||
                            outFile.parentFile?.name == "bin"
                        if (executable) outFile.setExecutable(true, false)
                        runCatching { Os.chmod(outFile.absolutePath, entry.mode and 0b111_111_111) }
                    }
                }
            }
        }
    }
}
