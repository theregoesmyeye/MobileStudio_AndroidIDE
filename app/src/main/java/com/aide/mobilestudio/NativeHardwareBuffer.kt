package com.aide.mobilestudio

import android.util.Log
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * NativeHardwareBuffer - Extracts the native file descriptor (fd) of an Android AHardwareBuffer
 * via JNI for X11/DRI3 buffer sharing.
 *
 * A Wine/GLX client receiving this fd via SCM_RIGHTS in a DRI3 BufferFromPixmap request
 * can directly memory-map the Android hardware buffer.
 *
 * For minSdk 26 compatibility, AHardwareBuffer_getNativeHandle is resolved at runtime
 * from libandroid.so via dlopen/dlsym (handled in the JNI layer).
 */
object NativeHardwareBuffer {
    private const val TAG = "NativeHardwareBuffer"

    /* Library load state */
    @Volatile private var isLoaded = false

    /**
     * Loads the native library (libdri3_fd_export.so).
     * Called once at app startup.
     */
    fun load() {
        if (isLoaded) return
        try {
            System.loadLibrary("dri3_fd_export")
            isLoaded = true
            Log.i(TAG, "libdri3_fd_export.so loaded")
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "Failed to load libdri3_fd_export.so: ${e.message}")
            // Fallback: fd export will return -1 (dummy fd path)
        }
    }

    /**
     * Returns the native file descriptor of [hardwareBuffer].
     * Returns -1 if the library is not loaded or the fd cannot be extracted.
     */
    fun exportFd(hardwareBuffer: Any?): Int {
        if (!isLoaded || hardwareBuffer == null) return -1
        return exportFdNative(hardwareBuffer)
    }

    /* JNI native method declarations */
    private external fun exportFdNative(hardwareBuffer: Any): Int
}
