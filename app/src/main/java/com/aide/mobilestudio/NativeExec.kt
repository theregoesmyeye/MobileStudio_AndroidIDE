package com.aide.mobilestudio

import android.content.Context
import android.util.Log

/**
 * JNI interface to libgradle_exec.so
 *
 * The three exec strategies implemented by gradle_exec.c:
 *   1. Direct execve()           — Termux java / rooted devices
 *   2. memfd_create + fexecve  — bypasses noexec mounts (Android kernel 3.17+)
 *   3. codeCacheDir copy + execve — last resort
 *
 * Usage:
 *   val handle = NativeExec.start(javaBin, codeCacheDir, args, envp, cwd)
 *   while (true) { val line = NativeExec.readLine(handle) ?: break; ... }
 *   val code = NativeExec.waitFor(handle)
 *   NativeExec.free(handle)
 */
object NativeExec {

    private const val TAG = "NativeExec"

    init {
        System.loadLibrary("gradle_exec")
    }

    // ?? raw JNI (private) ??????????????????????????????????????????????????

    @JvmStatic
    private external fun nativeStart(
        javaBin:       String,
        codeCacheDir:  String,
        nativeLibDir:  String,
        args:          Array<String>,
        envp:          Array<String>,
        cwd:           String
    ): Long   // 0 = failure, otherwise an ExecHandle

    @JvmStatic
    private external fun nativeReadLine(handle: Long): String?

    @JvmStatic
    private external fun nativeReadLineTimeout(handle: Long, timeoutMs: Int): String?

    @JvmStatic
    private external fun nativeReadChunkTimeout(handle: Long, timeoutMs: Int): String?

    @JvmStatic
    private external fun nativeWait(handle: Long): Int

    @JvmStatic
    private external fun nativeKill(handle: Long)

    @JvmStatic
    private external fun nativeFree(handle: Long)

    @JvmStatic
    private external fun nativeCheckExecStrategy(javaBin: String): String

    @JvmStatic
    private external fun nativeGetLastError(): String

    // Public API

    /**
     * Starts a java process.
     *
     * @param javaBin      Path to the java binary
     * @param codeCacheDir context.codeCacheDir.absolutePath
     * @param args         Full argv (args[0] = java path)
     * @param envp         Environment variable array in "KEY=VALUE" form
     * @param cwd          Process working directory
     * @return Handle (0 on failure)
     */
    fun start(
        javaBin:      String,
        codeCacheDir: String,
        nativeLibDir: String,
        args:         List<String>,
        envp:         List<String>,
        cwd:          String
    ): Long {
        Log.d(TAG, "start: java=$javaBin cwd=$cwd args=${args.size}")
        val handle = nativeStart(
            javaBin, codeCacheDir, nativeLibDir,
            args.toTypedArray(), envp.toTypedArray(), cwd
        )
        if (handle == 0L) Log.e(TAG, "nativeStart returned 0 → all exec strategies failed")
        return handle
    }

    /**
     * Reads a line from the pipe (blocking).
     * Returns null on EOF or process exit.
     */
    fun readLine(handle: Long): String? {
        if (handle == 0L) return null
        return nativeReadLine(handle)
    }

    /**
     * Reads a line from the pipe (timeout).
     * - Returns an empty string ("") if there is no output within the timeout
     * - Returns null on EOF/process exit
     */
    fun readLine(handle: Long, timeoutMs: Int): String? {
        if (handle == 0L) return null
        return nativeReadLineTimeout(handle, timeoutMs)
    }

    /**
     * Waits for output from the pipe (timeout).
     * - Returns an empty string ("") if there is no output within the timeout
     * - Returns null on EOF/process exit
     */
    fun readChunk(handle: Long, timeoutMs: Int): String? {
        if (handle == 0L) return null
        return nativeReadChunkTimeout(handle, timeoutMs)
    }

    /**
     * Returns the exit code after the process exits (blocking).
     * Returns immediately if the process has already exited.
     */
    fun waitFor(handle: Long): Int {
        if (handle == 0L) return -1
        return nativeWait(handle)
    }

    /* Forcibly terminates the process (SIGKILL). */
    fun kill(handle: Long) {
        if (handle == 0L) return
        nativeKill(handle)
    }

    /**
     * Frees the handle. Must be called after waitFor() or kill().
     * Using the handle after freeing it is undefined behavior.
     */
    fun free(handle: Long) {
        if (handle == 0L) return
        nativeFree(handle)
    }

    /**
     * Checks which exec strategy is available (debug output).
     * Example: "direct_execve=NO memfd_fexecve=YES"
     */
    fun checkExecStrategy(javaBin: String): String =
        nativeCheckExecStrategy(javaBin)

    fun getLastError(): String = nativeGetLastError()

    // --- Virtual Runtime Engine (libvirtual_runtime.so) native methods ---

    init {
        try {
            System.loadLibrary("virtual_runtime")
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load virtual_runtime", e)
        }
    }

    @JvmStatic
    external fun nativeInitialize(runtimeDir: String, nativeLibDir: String, codeCacheDir: String): Long

    @JvmStatic
    external fun nativeShutdown(handle: Long)

    @JvmStatic
    external fun nativeExecute(
        handle: Long,
        executable: String,
        args: Array<String>,
        envVars: Array<String>,
        cwd: String,
        timeoutMs: Int,
        createProcessGroup: Boolean
    ): Long

    @JvmStatic
    external fun nativeReadStdout(processHandle: Long, timeoutMs: Int): String?

    @JvmStatic
    external fun nativeReadStderr(processHandle: Long, timeoutMs: Int): String?

    @JvmStatic
    external fun nativeWaitTimeout(processHandle: Long, timeoutMs: Int): Int

    @JvmStatic
    external fun nativeKillGroup(processHandle: Long)

    @JvmStatic
    external fun nativeFreeProcess(processHandle: Long)

    @JvmStatic
    external fun nativeResolveDependencies(handle: Long, executable: String): String?

    @JvmStatic
    external fun nativeAnalyzeElf(executable: String): String?

    @JvmStatic
    external fun nativeFindExecutable(handle: Long, name: String): String?

    @JvmStatic
    external fun nativeAddSearchPath(handle: Long, path: String)

    @JvmStatic
    external fun nativeIsArm64Elf(path: String): Int

    @JvmStatic
    external fun nativeGetSearchPaths(handle: Long): String?

    @JvmStatic
    external fun nativeVfsAddMapping(handle: Long, virtualPath: String, realPath: String): Int

    @JvmStatic
    external fun nativeVfsResolvePath(handle: Long, path: String): String?

    @JvmStatic
    external fun nativeGetLinkerInfo(executable: String): String?

    @JvmStatic
    external fun nativeCheckPathSecurity(handle: Long, path: String, root: String?): String?
}
