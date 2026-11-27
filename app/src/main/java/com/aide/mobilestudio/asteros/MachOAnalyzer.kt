package com.aide.mobilestudio.asteros

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Mach-O binary analysis result.
 *
 * Three categories: Success (analyzed normally), Fail (file is corrupt or unreadable),
 * NotSupported (format is known but this analyzer does not handle it).
 * Nothing is executed or loaded, and the information in the result is read-only.
 */
sealed class MachOResult {

    /* Analysis succeeded - a valid 64-bit Mach-O slice */
    data class Success(
        val magic: String,
        val cputype: String,
        val cpusubtype: String,
        val filetype: String,
        val ncmds: Int,
        val fileSize: Long,
        val segments: List<SegmentInfo>,
        val dylibs: List<String>,
        val uuid: String?,
        /* Full list of architectures in the fat container. 1 for a single slice. */
        val architectures: List<String>,
        /* Recoverable anomalies (out-of-range segments, etc.). Not errors. */
        val warnings: List<String>,
    ) : MachOResult()

    /* File is corrupt or unreadable */
    data class Fail(val reason: String) : MachOResult()

    /* Unsupported format (32-bit, big-endian, unsupported CPU, ELF, etc.) */
    data class NotSupported(val reason: String) : MachOResult()
}

/* Summary of one LC_SEGMENT_64 */
data class SegmentInfo(
    val name: String,
    val vmaddr: Long,
    val vmsize: Long,
    val fileoff: Long,
    val filesize: Long,
    val sectionCount: Int,
)

/**
 * AsterOS Mach-O analyzer (Phase 1-B).
 *
 * What it does:
 * - Magic value validation (64-bit little-endian Mach-O, fat/universal containers)
 * - mach_header_64 field extraction (cputype, filetype, ncmds)
 * - Load command validation and parsing (LC_SEGMENT_64, LC_LOAD_DYLIB family, LC_UUID)
 * - Segment/section/dylib lists and range warnings collected
 *
 * What it does not do:
 * - Execute, load, install binaries, or verify signatures
 * - Modify the input file (all read-only access)
 *
 * Safety rules:
 * - All offsets, cmdsize, and ncmds are checked against the file size before use
 * - Only the header and load command area are read, so even multi-GB files are handled in near-constant time
 * - Malformed structures are not guessed at; they are returned as Fail/NotSupported
 */
object MachOAnalyzer {

    // ---- Magic values (compare uint32 as Long, unsigned) ------------------------
    private const val MH_MAGIC_64 = 0xFEEDFACFL    // 64-bit, little-endian
    private const val MH_CIGAM_64 = 0xCFFAEDFEL    // 64-bit, big-endian
    private const val MH_MAGIC_32 = 0xFEEDFACEL    // 32-bit, little-endian
    private const val MH_CIGAM_32 = 0xCEFAEDFEL    // 32-bit, big-endian
    private const val FAT_MAGIC = 0xCAFEBABEL      // fat headers are always big-endian
    private const val FAT_MAGIC_64 = 0xCAFEBABFL
    private const val ELF_MAGIC = 0x7F454C46L      // '\x7F''E''L''F'

    // ---- Sizes/Limits ----------------------------------------------------------
    private const val HEADER_SIZE_64 = 32
    private const val FAT_HEADER_SIZE = 8
    private const val FAT_ARCH_SIZE = 20
    private const val FAT_ARCH_64_SIZE = 32
    private const val MAX_FAT_ARCH = 64
    private const val MAX_NCMDS = 4096
    private const val MAX_COMMAND_BYTES = 16 * 1024 * 1024
    private const val SEG_COMMAND_SIZE = 72
    private const val SECTION_SIZE_64 = 80
    private const val DYLIB_MIN_SIZE = 24

    // ---- Load command types ----------------------------------------------------
    private const val LC_SYMTAB = 0x2L
    private const val LC_SEGMENT_64 = 0x19L
    private const val LC_UUID = 0x1BL
    private const val LC_LOAD_DYLIB = 0xCL
    private const val LC_ID_DYLIB = 0xDL
    private const val LC_LOAD_WEAK_DYLIB = 0x18L
    private const val LC_REEXPORT_DYLIB = 0x1FL
    private const val LC_LAZY_LOAD_DYLIB = 0x20L
    private const val LC_LOAD_UPWARD_DYLIB = 0x23L

    /* Returns a classification for any path, including the case where the file does not exist at all. */
    fun analyze(filePath: String): MachOResult {
        val file = File(filePath)
        if (!file.exists()) return MachOResult.Fail("File does not exist: $filePath")
        if (!file.isFile) return MachOResult.Fail("Not a file: $filePath")
        val size = file.length()
        if (size == 0L) return MachOResult.Fail("File is empty")
        if (size < 4L) return MachOResult.Fail("File too small: ${size}byte")
        return try {
            RandomAccessFile(file, "r").use { raf -> classify(raf, size) }
        } catch (e: IOException) {
            MachOResult.Fail("Failed to read file: ${e.message}")
        }
    }

    /* Distinguishes the format by its magic value, then dispatches to the appropriate parser. */
    private fun classify(raf: RandomAccessFile, size: Long): MachOResult {
        val magicBytes = readAt(raf, 0, 4)
            ?: return MachOResult.Fail("Could not read the magic value")
        val le = u32le(magicBytes, 0)
        val be = u32be(magicBytes, 0)
        return when {
            le == MH_MAGIC_64 -> analyzeSlice(raf, 0, size)
            le == MH_CIGAM_64 -> MachOResult.NotSupported("Big-endian 64-bit Mach-O is not supported")
            le == MH_MAGIC_32 || le == MH_CIGAM_32 ->
                MachOResult.NotSupported("32-bit Mach-O is not supported (magic=0x${le.toHexString()})")
            be == FAT_MAGIC -> analyzeFat(raf, size, fat64 = false)
            be == FAT_MAGIC_64 -> analyzeFat(raf, size, fat64 = true)
            be == ELF_MAGIC -> MachOResult.NotSupported("ELF binary is not a Mach-O")
            else -> MachOResult.NotSupported(
                "Unsupported magic value: LE=0x${le.toHexString()} BE=0x${be.toHexString()}"
            )
        }
    }

    /**
     * Parses mach_header_64 + load commands.
     *
     * [base] is the slice start offset (in a fat container, the location of each architecture).
     * The command area is bounded by sizeofcmds and never read beyond that.
     */
    private fun analyzeSlice(raf: RandomAccessFile, base: Long, size: Long): MachOResult {
        if (base < 0 || base + HEADER_SIZE_64 > size) {
            return MachOResult.Fail("Header is truncated (mach_header_64 requires ${HEADER_SIZE_64}byte)")
        }
        val header = readAt(raf, base, HEADER_SIZE_64)
            ?: return MachOResult.Fail("Could not read the header")

        val magic = u32le(header, 0)
        if (magic != MH_MAGIC_64) {
            return MachOResult.NotSupported(
                "Slice magic is not 64-bit Mach-O: 0x${magic.toHexString()}"
            )
        }

        val cputype = u32le(header, 4)
        val cpu = cpuName(cputype)
            ?: return MachOResult.NotSupported("Unsupported CPU architecture: 0x${cputype.toHexString()}")
        val cpusubtype = u32le(header, 8)
        val filetype = u32le(header, 12)
        val ncmdsL = u32le(header, 16)
        val sizeofcmds = u32le(header, 20)

        // Validate ncmds: a real Mach-O has dozens of commands at most, and the minimum size is
        // 8 bytes, so ncmds*8 cannot exceed sizeofcmds.
        if (ncmdsL > MAX_NCMDS) {
            return MachOResult.Fail("ncmds is abnormal: $ncmdsL (limit $MAX_NCMDS)")
        }
        if (ncmdsL * 8 > sizeofcmds) {
            return MachOResult.Fail("ncmds ($ncmdsL) and sizeofcmds ($sizeofcmds) do not match")
        }
        if (sizeofcmds > MAX_COMMAND_BYTES) {
            return MachOResult.Fail("Load command area is abnormally large: ${sizeofcmds}byte")
        }
        if (base + HEADER_SIZE_64 + sizeofcmds > size) {
            return MachOResult.Fail(
                "Load commands exceed the file size (sizeofcmds=$sizeofcmds, file=${size}byte)"
            )
        }

        val commands = if (sizeofcmds == 0L) ByteArray(0)
        else readAt(raf, base + HEADER_SIZE_64, sizeofcmds.toInt())
            ?: return MachOResult.Fail("Could not read the load commands")

        val segments = mutableListOf<SegmentInfo>()
        val dylibs = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        var uuid: String? = null

        if (ncmdsL == 0L) warnings.add("No load commands (ncmds=0)")

        var offset = 0
        var seen = 0L
        while (seen < ncmdsL) {
            if (offset + 8 > commands.size) {
                return MachOResult.Fail("Load command ${seen + 1} was truncated")
            }
            val cmd = u32le(commands, offset)
            val cmdsize = u32le(commands, offset + 4)
            if (cmdsize < 8) {
                return MachOResult.Fail("Invalid cmdsize: $cmdsize (cmd=0x${cmd.toHexString()})")
            }
            if (offset + cmdsize > commands.size) {
                return MachOResult.Fail(
                    "Command extends beyond the command area (offset=$offset, cmdsize=$cmdsize)"
                )
            }
            // Exclude the LC_REQ_DYLD bit when determining the type.
            val baseCmd = cmd and 0x7FFFFFFFL
            when (baseCmd) {
                LC_SEGMENT_64 -> {
                    if (cmdsize < SEG_COMMAND_SIZE.toLong()) {
                        return MachOResult.Fail("LC_SEGMENT_64 is too short: ${cmdsize}byte")
                    }
                    val nsects = u32le(commands, offset + 64)
                    if (SEG_COMMAND_SIZE + nsects * SECTION_SIZE_64 > cmdsize) {
                        return MachOResult.Fail(
                            "Section count ($nsects) exceeds cmdsize ($cmdsize)"
                        )
                    }
                    val name = asciiString(commands, offset + 8, 16)
                    val vmaddr = u64le(commands, offset + 24)
                    val vmsize = u64le(commands, offset + 32)
                    val fileoff = u64le(commands, offset + 40)
                    val filesize = u64le(commands, offset + 48)
                    // A segment pointing to a location not present in the disk image is a sign of a broken
                    // file. It is not fatal, so leave it as a warning.
                    if (filesize > 0 && fileoff + filesize > size) {
                        warnings.add(
                            "Segment '$name' extends beyond the file range " +
                                "(fileoff=$fileoff, filesize=$filesize, file=${size}byte)"
                        )
                    }
                    segments.add(
                        SegmentInfo(name, vmaddr, vmsize, fileoff, filesize, nsects.toInt())
                    )
                }
                LC_UUID -> {
                    if (cmdsize >= 24L) uuid = uuidString(commands, offset + 8)
                    else warnings.add("LC_UUID command is too short: ${cmdsize}byte")
                }
                LC_LOAD_DYLIB, LC_ID_DYLIB, LC_LOAD_WEAK_DYLIB,
                LC_REEXPORT_DYLIB, LC_LAZY_LOAD_DYLIB, LC_LOAD_UPWARD_DYLIB -> {
                    if (cmdsize < DYLIB_MIN_SIZE.toLong()) {
                        warnings.add("dylib command is too short: ${cmdsize}byte")
                    } else {
                        val nameOffset = u32le(commands, offset + 8).toInt()
                        if (nameOffset < DYLIB_MIN_SIZE || nameOffset >= cmdsize) {
                            warnings.add("dylib name offset is out of range: $nameOffset")
                        } else {
                            val lib = asciiString(commands, offset + nameOffset, cmdsize.toInt() - nameOffset)
                            if (lib.isNotEmpty()) dylibs.add(lib)
                        }
                    }
                }
                LC_SYMTAB -> {
                    // Symbol table info is not shown on the current screen, but
                    // it means structure validation passed, so skip it as is.
                }
                else -> {
                    // Skip unsupported commands by cmdsize (normal processing path)
                }
            }
            offset += cmdsize.toInt()
            seen++
        }

        if (offset != commands.size) {
            warnings.add(
                "sizeofcmds differs from the actual total command size (sizeofcmds=${commands.size}, used=$offset)"
            )
        }

        return MachOResult.Success(
            magic = "0x${magic.toHexString()}",
            cputype = cpu,
            cpusubtype = "0x${cpusubtype.toHexString()}",
            filetype = filetypeName(filetype),
            ncmds = ncmdsL.toInt(),
            fileSize = size,
            segments = segments,
            dylibs = dylibs,
            uuid = uuid,
            architectures = listOf(cpu),
            warnings = warnings,
        )
    }

    /**
     * Parses a fat/universal container.
     *
     * Reads only the header and the architecture table (big-endian), picks one
     * supported slice, and passes it to [analyzeSlice]. Unsupported slices are skipped.
     */
    private fun analyzeFat(raf: RandomAccessFile, size: Long, fat64: Boolean): MachOResult {
        if (size < FAT_HEADER_SIZE + 4L) {
            return MachOResult.Fail("fat header was truncated")
        }
        val head = readAt(raf, 0, FAT_HEADER_SIZE)
            ?: return MachOResult.Fail("Could not read fat header")
        val nfat = u32be(head, 4)
        if (nfat == 0L || nfat > MAX_FAT_ARCH) {
            return MachOResult.Fail("nfat_arch is invalid: $nfat")
        }
        val entrySize = if (fat64) FAT_ARCH_64_SIZE else FAT_ARCH_SIZE
        if (FAT_HEADER_SIZE + nfat * entrySize > size) {
            return MachOResult.Fail("fat architecture table extends beyond the file size")
        }
        val table = readAt(raf, FAT_HEADER_SIZE.toLong(), (nfat * entrySize).toInt())
            ?: return MachOResult.Fail("Could not read fat architecture table")

        val archs = mutableListOf<String>()
        val candidates = mutableListOf<Long>()
        for (i in 0 until nfat.toInt()) {
            val e = i * entrySize
            val ct = u32be(table, e)
            val name = cpuName(ct) ?: "unknown(0x${ct.toHexString()})"
            archs.add(name)
            val sliceOff = if (fat64) u64be(table, e + 8) else u32be(table, e + 8)
            val sliceSize = if (fat64) u64be(table, e + 16) else u32be(table, e + 12)
            // Only treat a slice as a candidate when it lies inside the file and its header is readable.
            if (sliceOff < 0 || sliceOff + HEADER_SIZE_64 > size) continue
            if (sliceSize > 0 && sliceOff + sliceSize > size) continue
            candidates.add(sliceOff)
        }

        var firstFail: MachOResult.Fail? = null
        for (off in candidates) {
            val sliceHead = readAt(raf, off, 8) ?: continue
            if (u32le(sliceHead, 0) != MH_MAGIC_64) continue
            val ct = u32le(sliceHead, 4)
            if (cpuName(ct) == null) continue // Unsupported architecture slice
            when (val result = analyzeSlice(raf, off, size)) {
                is MachOResult.Success -> return result.copy(architectures = archs)
                is MachOResult.Fail -> if (firstFail == null) firstFail = result
                is MachOResult.NotSupported -> { /* Try the next slice */ }
            }
        }
        firstFail?.let { return it }
        return MachOResult.NotSupported(
            "No supported Mach-O slice in fat container: ${archs.joinToString()}"
        )
    }

    // ---- Parsing helpers ----------------------------------------------------------

    private fun cpuName(cputype: Long): String? = when (cputype) {
        0x00000007L -> "x86"        // CPU_TYPE_X86
        0x0000000CL -> "arm"        // CPU_TYPE_ARM
        0x01000007L -> "x86_64"     // CPU_TYPE_X86_64
        0x0100000CL -> "arm64"      // CPU_TYPE_ARM64
        0x0200000CL -> "arm64_32"   // CPU_TYPE_ARM64_32
        else -> null
    }

    private fun filetypeName(filetype: Long): String = when (filetype) {
        0x1L -> "OBJECT"
        0x2L -> "EXECUTE"
        0x5L -> "DYLIB"
        0x6L -> "BUNDLE"
        0x8L -> "DSYM"
        0x9L -> "KEXT_BUNDLE"
        else -> "unknown($filetype)"
    }

    /* Reads only a length that stays within the given range. Returns null on failure. */
    private fun readAt(raf: RandomAccessFile, offset: Long, len: Int): ByteArray? {
        if (offset < 0 || len < 0) return null
        if (offset + len > raf.length()) return null
        val buf = ByteArray(len)
        raf.seek(offset)
        raf.readFully(buf)
        return buf
    }

    private fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun u32be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun u64le(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    private fun u64be(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    /* NUL-terminated ASCII field (segment name, dylib path). */
    private fun asciiString(buf: ByteArray, off: Int, maxLen: Int): String {
        if (off < 0 || off >= buf.size) return ""
        val end = minOf(buf.size, off + maxLen)
        var i = off
        while (i < end && buf[i] != 0.toByte()) i++
        return String(buf, off, i - off, Charsets.US_ASCII)
    }

    private fun uuidString(b: ByteArray, off: Int): String {
        val sb = StringBuilder(36)
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
            sb.append(String.format(java.util.Locale.US, "%02x", b[off + i]))
        }
        return sb.toString()
    }
}
