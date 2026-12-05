package com.persistor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.content.ContentResolver
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

internal const val MAX_DECODED_IMAGE_PIXELS = 12_000_000L

/** Choose a power-of-two sample that keeps an untrusted JPEG within a bounded decoded area. */
internal fun bitmapSampleSize(width: Int, height: Int, maxPixels: Long = MAX_DECODED_IMAGE_PIXELS): Int {
    require(width > 0 && height > 0 && maxPixels > 0L)
    var sample = 1
    while ((width.toLong() / sample) * (height.toLong() / sample) > maxPixels) {
        require(sample <= (1 shl 29)) { "Image dimensions exceed supported bounds" }
        sample *= 2
    }
    return sample
}

internal fun decodeSampledBitmap(bytes: ByteArray, maxPixels: Long = MAX_DECODED_IMAGE_PIXELS): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Некорректные размеры изображения" }
    val options = BitmapFactory.Options().apply {
        inSampleSize = bitmapSampleSize(bounds.outWidth, bounds.outHeight, maxPixels)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        ?: error("Не удалось декодировать изображение")
}

internal fun decodeSampledBitmap(
    resolver: ContentResolver,
    uri: Uri,
    maxPixels: Long = MAX_DECODED_IMAGE_PIXELS,
): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        ?: error("Не удалось открыть изображение для чтения")
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Некорректные размеры изображения" }
    val options = BitmapFactory.Options().apply {
        inSampleSize = bitmapSampleSize(bounds.outWidth, bounds.outHeight, maxPixels)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: error("Не удалось декодировать изображение")
}

/** Поворот пикселей по EXIF (в результат EXIF не копируется). */
fun Bitmap.applyExifOrientation(o: Int): Bitmap {
    val m = Matrix()
    when (o) {
        ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(-90f); m.postScale(-1f, 1f) }
        else -> return this
    }
    val rotated = Bitmap.createBitmap(this, 0, 0, width, height, m, true)
    if (rotated !== this) recycle()
    return rotated
}

object PhotoProcessor {

    /**
     * Свой размер снимка: кадр поворачивается как надо, обрезается по центру до нужных пропорций
     * и уменьшается до targetW×targetH (больше, чем есть в кадре, не получится, увеличения нет).
     */
    fun cropResize(bytes: ByteArray, targetW: Int, targetH: Int, quality: Int = 95): ByteArray {
        require(targetW > 0 && targetH > 0) { "Размер результата должен быть положительным" }
        require(quality in 1..100) { "JPEG quality должен быть в диапазоне 1..100" }
        val orientation = ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        var current: Bitmap? = decodeSampledBitmap(bytes)
        try {
            current = current!!.applyExifOrientation(orientation)
            val source = current!!
            val aspect = targetW.toFloat() / targetH
            var cw = source.width
            var ch = (cw / aspect).roundToInt()
            if (ch > source.height) {
                ch = source.height
                cw = (ch * aspect).roundToInt()
            }
            cw = cw.coerceIn(1, source.width)
            ch = ch.coerceIn(1, source.height)
            val x = (source.width - cw) / 2
            val y = (source.height - ch) / 2
            val crop = Bitmap.createBitmap(source, x, y, cw, ch)
            if (crop !== source) {
                source.recycle()
                current = crop
            }

            var tw = targetW
            var th = targetH
            if (tw > cw || th > ch) {
                val k = minOf(cw.toFloat() / tw, ch.toFloat() / th)
                tw = (tw * k).roundToInt().coerceAtLeast(1)
                th = (th * k).roundToInt().coerceAtLeast(1)
            }

            while (current!!.width / 2 >= tw && current!!.height / 2 >= th) {
                val previous = current!!
                val scaled = Bitmap.createScaledBitmap(previous, previous.width / 2, previous.height / 2, true)
                if (scaled !== previous) previous.recycle()
                current = scaled
            }
            if (current!!.width != tw || current!!.height != th) {
                val previous = current!!
                val scaled = Bitmap.createScaledBitmap(previous, tw, th, true)
                if (scaled !== previous) previous.recycle()
                current = scaled
            }
            val out = ByteArrayOutputStream(512 * 1024)
            check(current!!.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "Android JPEG encoder failed" }
            return out.toByteArray()
        } finally {
            current?.let { if (!it.isRecycled) it.recycle() }
        }
    }
}
