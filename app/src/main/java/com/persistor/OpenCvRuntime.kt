package com.persistor

import android.util.Log
import org.opencv.android.OpenCVLoader

/** Initializes the bundled OpenCV native library once; callers can fail open if unavailable. */
internal object OpenCvRuntime {
    private const val LOG_TAG = "PersistorOpenCV"

    @Volatile
    private var initialized: Boolean? = null

    fun ensureLoaded(): Boolean {
        initialized?.let { return it }
        return synchronized(this) {
            initialized ?: try {
                OpenCVLoader.initLocal().also { loaded ->
                    initialized = loaded
                    if (loaded) {
                        Log.i(LOG_TAG, "OpenCvRuntime.ensureLoaded()=true")
                    } else {
                        Log.e(LOG_TAG, "OpenCvRuntime.ensureLoaded()=false; OpenCVLoader.initLocal() returned false")
                    }
                }
            } catch (failure: RuntimeException) {
                initialized = false
                Log.e(LOG_TAG, "OpenCvRuntime.ensureLoaded()=false; OpenCV initialization threw", failure)
                false
            } catch (failure: LinkageError) {
                initialized = false
                Log.e(LOG_TAG, "OpenCvRuntime.ensureLoaded()=false; native library linkage failed", failure)
                false
            }
        }
    }
}
