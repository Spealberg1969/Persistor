package com.persistor

import org.opencv.android.OpenCVLoader

/** Initializes the bundled OpenCV native library once; callers can fail open if unavailable. */
internal object OpenCvRuntime {
    @Volatile
    private var initialized: Boolean? = null

    fun ensureLoaded(): Boolean {
        initialized?.let { return it }
        return synchronized(this) {
            initialized ?: runCatching { OpenCVLoader.initLocal() }
                .getOrDefault(false)
                .also { initialized = it }
        }
    }
}
