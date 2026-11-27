package com.aide.mobilestudio

import android.util.Log

/**
 * NativeSocketFdSender - Passes a file descriptor to a remote peer (a Wine X11 client)
 * via SCM_RIGHTS ancillary data over a Unix domain socket.
 *
 * Java's Socket API does not support SCM_RIGHTS, so the fd is sent with
 * sendmsg() via JNI (libdri3_fd_send.so).
 *
 * Usage flow:
 *   1. When MiniXServer accepts a client connection, it registers the socket fd in the current thread context
 *   2. When handling a DRI3 BufferFromPixmap request, the fd obtained via exportFd()
 *      is passed to the client with sendFd(clientSocketFd, exportedFd)
 */
object NativeSocketFdSender {
    private const val TAG = "NativeSocketFdSender"

    @Volatile private var isLoaded = false

    fun load() {
        if (isLoaded) return
        try {
            System.loadLibrary("dri3_fd_send")
            isLoaded = true
            Log.i(TAG, "libdri3_fd_send.so loaded")
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "Failed to load libdri3_fd_send.so: ${e.message}")
        }
    }

    /**
     * Sends [fdToSend] via SCM_RIGHTS over the [targetSocket] socket.
     * Returns 0 on success, -1 on failure.
     */
    fun sendFd(targetSocket: Any?, fdToSend: Int): Int {
        if (!isLoaded || targetSocket == null) return -1
        return sendFdNative(targetSocket, fdToSend)
    }

    private external fun sendFdNative(targetSocket: Any, fdToSend: Int): Int
}
