package com.aide.mobilestudio

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File

/**
 * Maps packaged versioned libraries named lib<name>_<version>.so to
 * filesDir/usr/lib/lib<name>.so.<version> for tools that expect SONAME files.
 */
object NativeLibSetup {

    private const val TAG = "NativeLibSetup"

    @Volatile private var cachedLibDir: File? = null

    /* Maps the lib<base>_<ver>.so pattern to lib<base>.so.<ver> */
    private val PATTERN = Regex("""^(lib.+)_(\d+)\.so$""")

    /**
     * Called only once at startup. Later calls are a no-op.
     * @return Directory to prepend to LD_LIBRARY_PATH
     */
    fun ensureVersionedLibs(context: Context): File {
        cachedLibDir?.let { return it }

        synchronized(this) {
            cachedLibDir?.let { return it }

            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            val outDir = File(context.filesDir, "usr/lib").apply { mkdirs() }

            nativeDir.listFiles()?.forEach { f ->
                val m = PATTERN.matchEntire(f.name) ?: return@forEach
                val (base, ver) = m.destructured
                val link = File(outDir, "$base.so.$ver")

                // Skip if the file already exists
                if (link.exists()) {
                    if (sameTarget(link, f)) return@forEach
                    link.delete()
                }

                try {
                    Os.symlink(f.absolutePath, link.absolutePath)
                    Log.i(TAG, "symlink: ${link.name} -> ${f.name}")
                } catch (e: ErrnoException) {
                    // If symlink fails, copy the file to the device instead
                    try {
                        f.copyTo(link, overwrite = true)
                        Log.w(TAG, "copied (symlink failed): ${link.name}")
                    } catch (e2: Exception) {
                        Log.e(TAG, "Copy failed: ${link.name}", e2)
                    }
                }
            }

            cachedLibDir = outDir
            return outDir
        }
    }

    fun getLibDir(context: Context): File =
        cachedLibDir ?: ensureVersionedLibs(context)

    /* Helper function that builds the LD_LIBRARY_PATH string directly */
    fun ldLibraryPath(context: Context): String {
        val lib = getLibDir(context).absolutePath
        val native = context.applicationInfo.nativeLibraryDir
        return "$lib:$native"
    }

    private fun sameTarget(link: File, expected: File): Boolean {
        return try {
            // If a symlink, readlink; otherwise just check it exists
            val target = Os.readlink(link.absolutePath)
            target == expected.absolutePath
        } catch (_: Exception) {
            link.length() == expected.length()
        }
    }
}
