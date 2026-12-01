package com.persistor

import android.graphics.Bitmap
import java.io.File
import java.io.ByteArrayOutputStream

/** Uses the same seven format encoders as post-processing for camera PHOTO captures. */
internal object CameraPhotoEncoder {
    fun encode(
        bitmap: Bitmap,
        format: CompressionMethod,
        quality: Int,
        cacheDir: File,
    ): ByteArray {
        val q = quality.coerceIn(1, 100)
        return when (format) {
            CompressionMethod.ANDROID -> ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)) { "Android JPEG encoder failed" }
                out.toByteArray()
            }
            CompressionMethod.JPEGLI -> JpegliEncoder.encode(bitmap, q)
            CompressionMethod.MOZJPEG -> NativeImageEncoder.encodeMozJpeg(bitmap, q)
            CompressionMethod.WEBP -> PlatformImageEncoder.encodeWebp(bitmap, q)
            CompressionMethod.JPEG_XL -> JxlEncoder.encode(bitmap, q)
            CompressionMethod.HEIF -> PlatformImageEncoder.encodeHeif(bitmap, q, cacheDir)
            CompressionMethod.AVIF -> PlatformImageEncoder.encodeAvif(bitmap, q, cacheDir)
        }
    }
}
