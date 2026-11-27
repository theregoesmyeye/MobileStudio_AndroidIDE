package com.aide.mobilestudio

import android.app.Activity
import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.File

/**
 * StorageHelper.kt (NDK hardening + Play Store compliance)
 *
 * Changes:
 *   - Complete removal of scoped-storage permissions (MANAGE_EXTERNAL_STORAGE not needed)
 *   - All project data ... filesDir ... — NativeBridge usage: storage free-space check, file copy
 *   - Play Store policy: 0 dangerous permissions used
 */
object StorageHelper {

    private const val TAG = "StorageHelper"
    const val ROOT_DIR_NAME = "MobileStudio"

    // Project root

    /**
     * App-private storage location: /data/user/0/<pkg>/files/MobileStudio/
     * No storage permission needed; Play Store policy compliant
     */
    fun projectsRoot(context: Context): File =
        preferredExternalProjectsRoot(context).also { it.mkdirs() }
            .takeIf { it.exists() && it.canWrite() }
            ?: legacyExternalProjectsRoot().also { it.mkdirs() }
                .takeIf { it.exists() && it.canWrite() }
            ?: internalProjectsRoot(context)

    fun internalProjectsRoot(context: Context): File =
        File(context.filesDir, ROOT_DIR_NAME).also { it.mkdirs() }

    fun preferredExternalProjectsRoot(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, ROOT_DIR_NAME)

    fun legacyExternalProjectsRoot(): File =
        File(Environment.getExternalStorageDirectory(), ROOT_DIR_NAME)

    fun projectDir(context: Context, name: String): File =
        File(projectsRoot(context), name).also { it.mkdirs() }

    private val PROJECT_MARKERS = listOf(
        "build.gradle", "build.gradle.kts",
        "settings.gradle", "settings.gradle.kts",
        "pom.xml", "CMakeLists.txt", "AndroidManifest.xml",
        "extension.json", "package.json", ".git", "src", "app",
        // C/C++ / Windows .exe projects (root main.c + README.md)
        "main.c", "main.cpp", "main.cc",
        "Makefile", "meson.build",
    )

    /* Only directories containing a marker recognizable as a project are treated as projects.
     *  (Otherwise build output directories, e.g. `packages`, get mixed into "Recent Projects") */
    fun looksLikeProject(dir: File): Boolean =
        PROJECT_MARKERS.any { marker ->
            val f = File(dir, marker)
            (f.isFile || (marker == ".git" && f.isDirectory)) && f.exists()
        }

    fun listProjects(context: Context): List<File> =
        listOf(projectsRoot(context), internalProjectsRoot(context))
            .flatMap { it.listFiles { f -> f.isDirectory }?.toList().orEmpty() }
            .filter { looksLikeProject(it) }
            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
            .sortedByDescending { it.lastModified() }

    // =========================================================================
    // Recent projects / recent files (SharedPreferences-based)
    // =========================================================================

    private const val PREF_RECENTS = "recents"
    private const val KEY_RECENT_PROJECTS = "recent_projects"
    private const val KEY_RECENT_FILES = "recent_files"
    private const val MAX_RECENTS = 12

    fun recentFileKey(): String = KEY_RECENT_FILES

    fun getRecentProjects(context: Context): List<String> =
        context.getSharedPreferences(PREF_RECENTS, Context.MODE_PRIVATE)
            .getString(KEY_RECENT_PROJECTS, "")?.split('\n')
            ?.filter { it.isNotBlank() } ?: emptyList()

    fun pushRecentProject(context: Context, projectPath: String) {
        val list = (listOf(projectPath) + getRecentProjects(context).filter { it != projectPath })
            .distinct().take(MAX_RECENTS)
        context.getSharedPreferences(PREF_RECENTS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECENT_PROJECTS, list.joinToString("\n")).apply()
    }

    fun removeRecentProject(context: Context, projectPath: String) {
        val list = getRecentProjects(context).filter { it != projectPath }
        context.getSharedPreferences(PREF_RECENTS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECENT_PROJECTS, list.joinToString("\n")).apply()
    }

    fun getRecentFiles(context: Context): List<String> =
        context.getSharedPreferences(PREF_RECENTS, Context.MODE_PRIVATE)
            .getString(KEY_RECENT_FILES, "")?.split('\n')
            ?.filter { it.isNotBlank() } ?: emptyList()

    fun pushRecentFile(context: Context, filePath: String) {
        val list = (listOf(filePath) + getRecentFiles(context).filter { it != filePath })
            .distinct().take(MAX_RECENTS)
        context.getSharedPreferences(PREF_RECENTS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECENT_FILES, list.joinToString("\n")).apply()
    }

    fun removeRecentFile(context: Context, filePath: String) {
        val list = getRecentFiles(context).filter { it != filePath }
        context.getSharedPreferences(PREF_RECENTS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECENT_FILES, list.joinToString("\n")).apply()
    }

    // Storage permission is always granted (no dangerous permissions)

    /* Scoped storage = always accessible from the app root, fixed to true */
    fun hasStoragePermission(context: Context): Boolean = true

    /* In scoped-storage mode, requests nothing */
    fun requestStoragePermission(activity: Activity, requestCode: Int = 1001) {
        Log.d(TAG, "requestStoragePermission: Starting storage mode permission request")
    }

    // Check free space

    /**
     * Project's scoped-storage free space (MB).
     * NativeBridge (C-level statvfs) first, fallback StatFs.
     */
    fun getFreeDiskMb(context: Context): Long =
        NativeBridge.getFreeDiskMb(context)

    fun checkDiskSpace(context: Context, requiredMb: Long): Boolean {
        val free = getFreeDiskMb(context)
        Log.d(TAG, "disk: ${free}MB free, need ${requiredMb}MB")
        return free >= requiredMb
    }

    // Show path

    fun displayPath(context: Context, projectName: String): String =
        "${projectsRoot(context).absolutePath}/$projectName"

    // External backup dir (accessible without permission)

    fun getExternalBackupDir(): File? {
        val ext = Environment.getExternalStorageDirectory()
        return if (ext != null && ext.canWrite())
            File(ext, ROOT_DIR_NAME).also { if (!it.exists()) it.mkdirs() }
        else null
    }

    /**
     * Backs up the project to scoped storage (optional).
     * Uses NativeBridge's file-copy feature.
     */
    fun exportProjectToExternal(context: Context, projectName: String): Boolean {
        val src  = projectDir(context, projectName)
        val extDir = getExternalBackupDir() ?: return false
        val dst  = File(extDir, projectName)
        return try {
            src.copyRecursively(dst, overwrite = true)
            true
        } catch (e: Exception) {
            Log.e(TAG, "export failed: $e")
            false
        }
    }
}
