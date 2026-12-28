package com.persistor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class CompressionMethod(
    val key: String,
    val labelRes: Int,
    val extension: String,
    val mimeType: String,
) {
    ANDROID("android", R.string.camera_format_android, "jpg", "image/jpeg"),
    JPEGLI("jpegli", R.string.camera_format_jpegli, "jpg", "image/jpeg"),
    MOZJPEG("mozjpeg", R.string.camera_format_mozjpeg, "jpg", "image/jpeg"),
    WEBP("webp", R.string.camera_format_webp, "webp", "image/webp"),
    JPEG_XL("jpeg_xl", R.string.camera_format_jpeg_xl, "jxl", "image/jxl"),
    HEIF("heif", R.string.camera_format_heif, "heic", "image/heic"),
    AVIF("avif", R.string.camera_format_avif, "avif", "image/avif");

    companion object {
        fun fromKey(key: String?): CompressionMethod = entries.firstOrNull { it.key == key } ?: ANDROID
    }
}

data class ProcessSettings(
    val ssimTarget: Double = 0.95,
    val minQuality: Int = 40,              // нижняя граница Q: защита от нечитаемого текста
    val deleteTempFolder: Boolean = true,  // удалить папку со сжатыми файлами после архивации
    val deleteOriginals: Boolean = false,  // удалить исходные фото после успешной архивации
    val compressionMethod: CompressionMethod = CompressionMethod.ANDROID,
)

data class ProcessProgress(val running: Boolean = false, val message: String = "", val current: Int = 0, val total: Int = 0)

internal fun processedFolderName(date: String, includesJpeg: Boolean, includesPdf: Boolean, sequence: Int = 1): String {
    require(includesJpeg || includesPdf) { "At least one file category must be present" }
    require(sequence >= 1) { "Sequence must be positive" }
    val categories = when {
        includesJpeg && includesPdf -> "_jpeg_pdf"
        includesJpeg -> "_jpeg"
        else -> "_pdf"
    }
    return "$date$categories${if (sequence == 1) "" else "_$sequence"}"
}

internal fun archiveZipName(folderName: String): String = "$folderName.zip"

sealed interface ProcessResult {
    data class Success(
        val zipName: String,
        val zipUri: Uri,
        val zipSize: Long,
        val files: Int,
        val originalBytes: Long,
        val deletedOriginals: Int,
        val warnings: List<String>,
        val shareUri: Uri? = null,
        val createdAt: Long = System.currentTimeMillis(),
    ) : ProcessResult

    data class Failure(val reason: String) : ProcessResult
}

internal fun copiedSourceSizeError(copiedBytes: Long, expectedBytes: Long): String? = when {
    copiedBytes <= 0L -> "SOURCE_EMPTY"
    expectedBytes > 0L && copiedBytes != expectedBytes ->
        "SOURCE_SIZE_MISMATCH"
    else -> null
}

class Processor(private val context: Context) {
    private val resolver get() = context.contentResolver

    suspend fun run(
        images: List<ImageItem>,
        outputTree: Uri,
        archiveTree: Uri,
        settings: ProcessSettings,
        onProgress: (String, Int, Int) -> Unit,
    ): ProcessResult = withContext(Dispatchers.Default) {
        try {
            doRun(images, outputTree, archiveTree, settings, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            ProcessResult.Failure(context.getString(R.string.processing_failed_memory))
        } catch (e: Exception) {
            ProcessResult.Failure(context.getString(R.string.processing_failed_generic))
        }
    }

    private suspend fun doRun(
        images: List<ImageItem>,
        outputTree: Uri,
        archiveTree: Uri,
        st: ProcessSettings,
        onProgress: (String, Int, Int) -> Unit,
    ): ProcessResult {
        if (images.isEmpty()) return ProcessResult.Failure(context.getString(R.string.processing_no_files))

        val outRoot = runCatching { DocumentFile.fromTreeUri(context, outputTree) }.getOrNull()
        val arcRoot = runCatching { DocumentFile.fromTreeUri(context, archiveTree) }.getOrNull()
        val persistedWrites = context.contentResolver.persistedUriPermissions
            .filter { it.isWritePermission }.map { it.uri }.toSet()
        if (outRoot == null || arcRoot == null || outputTree !in persistedWrites || archiveTree !in persistedWrites ||
            !outRoot.isDirectory || !arcRoot.isDirectory || !outRoot.canWrite() || !arcRoot.canWrite()
        ) {
            return ProcessResult.Failure(
                context.getString(R.string.processing_folder_access_failed)
            )
        }

        // Имя папки отражает обработанные типы файлов; повторные запуски получают _2, _3...
        val date = SimpleDateFormat("dd.MM.yyyy", Locale.US).format(Date())
        val includesJpeg = images.any { !it.isPdf }
        val includesPdf = images.any { it.isPdf }
        var n = 1
        fun nameFor(i: Int) = processedFolderName(date, includesJpeg, includesPdf, i)
        while (outRoot.findFile(nameFor(n)) != null || arcRoot.findFile(archiveZipName(nameFor(n))) != null) n++
        val folderName = nameFor(n)

        val folder = outRoot.createDirectory(folderName)
            ?: return ProcessResult.Failure(context.getString(R.string.processing_create_folder_failed))

        var committed = false
        try {
        // 1. Сжатие
        val written = mutableListOf<Pair<String, Long>>()
        val warnings = mutableListOf<String>()
        var originalBytes = 0L
        for ((index, img) in images.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress("${if (img.isPdf) context.getString(R.string.processing_copy_pdf) else context.getString(R.string.processing_compress)} ${index + 1}/${images.size}: ${img.name}", index, images.size)

            if (img.isPdf) {
                val (pdfName, pdfBytes) = copyPdfIntoOutput(img, folder)
                written += pdfName to pdfBytes
                originalBytes += img.size
                continue
            }

            val encoded = compressOne(img.uri, img.name, st, warnings)
            val isJpegInput = img.name.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") }
            val jpegOutput = st.compressionMethod in setOf(
                CompressionMethod.ANDROID, CompressionMethod.JPEGLI, CompressionMethod.MOZJPEG
            )
            val copyOriginal = jpegOutput && isJpegInput && encoded.bytes.size.toLong() >= img.size && img.size > 0
            if (copyOriginal) {
                // Пережатие не помогло — копируем исходный JPEG потоково, не создавая ещё один большой массив.
                warnings += context.getString(R.string.processing_warning_unchanged, img.name)
            }

            val fileName = uniqueName(folder, img.name.substringBeforeLast('.') + ".${encoded.extension}")
            val doc = folder.createFile(encoded.mimeType, fileName)
                ?: return ProcessResult.Failure(context.getString(R.string.processing_create_file_failed))
            val outputBytes = if (copyOriginal) {
                copyUriToDocument(img.uri, doc.uri, img.size, img.name)
            } else {
                val out = resolver.openOutputStream(doc.uri)
                    ?: error("OUTPUT_STREAM_OPEN_FAILED")
                out.use { it.write(encoded.bytes) }
                encoded.bytes.size.toLong()
            }
            written += (doc.name ?: fileName) to outputBytes
            originalBytes += img.size
        }

        // 2. ZIP
        onProgress(context.getString(R.string.processing_create_archive), images.size, images.size)
        val zipName = archiveZipName(folderName)
        val zipDoc = arcRoot.createFile("application/zip", zipName)
            ?: return ProcessResult.Failure(context.getString(R.string.processing_create_zip_failed))
        var archiveVerified = false
        try {
            val zipStream = resolver.openOutputStream(zipDoc.uri)
                ?: error("ARCHIVE_OUTPUT_STREAM_OPEN_FAILED")
            ZipOutputStream(BufferedOutputStream(zipStream)).use { zip ->
                zip.setLevel(Deflater.NO_COMPRESSION) // JPEG всё равно не сжимается
                val files = folder.listFiles().filter { it.isFile }.sortedBy { it.name }
                for (f in files) {
                    currentCoroutineContext().ensureActive()
                    zip.putNextEntry(ZipEntry("$folderName/${f.name}"))
                    val source = resolver.openInputStream(f.uri)
                        ?: error("OUTPUT_FILE_READ_FAILED")
                    source.use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }

            // 3. Проверка архива через ZipFile: наличие, размер и CRC каждого файла.
            // Архив SAF-каталога временно копируется в cache, а содержимое читается потоково.
            onProgress(context.getString(R.string.processing_verify_archive), images.size, images.size)
            val activeContext = currentCoroutineContext()
            val verifyFile = File.createTempFile("persistor-verify-", ".zip", context.cacheDir)
            val verificationError = try {
                val zipIn = resolver.openInputStream(zipDoc.uri)
                    ?: error("ARCHIVE_VERIFY_STREAM_OPEN_FAILED")
                zipIn.use { input ->
                    verifyFile.outputStream().buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            activeContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count > 0) output.write(buffer, 0, count)
                        }
                    }
                }

                val expected = written.associate { (name, size) -> "$folderName/$name" to size }
                ArchiveVerifier.verify(verifyFile, expected) { activeContext.ensureActive() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "ARCHIVE_VERIFY_FAILED:${e.javaClass.simpleName}"
            } finally {
                verifyFile.delete()
            }
            if (verificationError != null) {
                return ProcessResult.Failure(context.getString(R.string.processing_archive_verification_failed))
            }
            archiveVerified = true
        } finally {
            if (!archiveVerified) zipDoc.delete()
        }
        val zipSize = zipDoc.length()

        // 4. Очистка — только после успешной проверки
        if (st.deleteTempFolder && !folder.delete()) {
            warnings += context.getString(R.string.processing_warning_temp_folder, folderName)
        }
        var deleted = 0
        if (st.deleteOriginals) {
            for (img in images) {
                val ok2 = runCatching { DocumentFile.fromSingleUri(context, img.uri)?.delete() == true }
                    .getOrDefault(false)
                if (ok2) deleted++ else warnings += context.getString(R.string.processing_warning_delete_original, img.name)
            }
        }

        committed = true
        return ProcessResult.Success(zipName, zipDoc.uri, zipSize, written.size, originalBytes, deleted, warnings)
        } finally {
            // Folder is unique to this run. Never leave partial data behind after a failure/cancellation.
            if (!committed) runCatching { folder.delete() }
        }
    }

    private fun copyPdfIntoOutput(item: ImageItem, outputFolder: DocumentFile): Pair<String, Long> {
        val requestedName = if (item.name.endsWith(".pdf", ignoreCase = true)) item.name else "${item.name}.pdf"
        val fileName = uniqueName(outputFolder, requestedName)
        val destination = outputFolder.createFile("application/pdf", fileName)
            ?: error("OUTPUT_FILE_CREATE_FAILED")
        try {
            var copied = 0L
            val input = resolver.openInputStream(item.uri)
                ?: error("SOURCE_STREAM_OPEN_FAILED:${item.uri}")
            input.use { source ->
                val output = resolver.openOutputStream(destination.uri) ?: error("OUTPUT_STREAM_OPEN_FAILED")
                output.use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            sink.write(buffer, 0, count)
                            copied += count
                        }
                    }
                }
            }
            copiedSourceSizeError(copied, item.size)?.let { error("${item.name}: $it") }
            return (destination.name ?: fileName) to copied
        } catch (failure: Throwable) {
            destination.delete()
            throw failure
        }
    }

    private fun copyUriToDocument(sourceUri: Uri, destinationUri: Uri, expectedBytes: Long, name: String): Long {
        try {
            val input = resolver.openInputStream(sourceUri)
                ?: error("SOURCE_STREAM_OPEN_FAILED:$sourceUri")
            var copied = 0L
            input.use { source ->
                val output = resolver.openOutputStream(destinationUri)
                    ?: error("OUTPUT_STREAM_OPEN_FAILED")
                output.use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            sink.write(buffer, 0, count)
                            copied += count
                        }
                    }
                }
            }
            copiedSourceSizeError(copied, expectedBytes)?.let { error("$name: $it") }
            return copied
        } catch (failure: Throwable) {
            DocumentFile.fromSingleUri(context, destinationUri)?.delete()
            throw failure
        }
    }

    private data class EncodedImage(val bytes: ByteArray, val extension: String, val mimeType: String)

    /** Подбирает минимальное качество кодека, при котором изображение достигает заданной цели SSIM. */
    private fun compressOne(uri: Uri, name: String, st: ProcessSettings, warnings: MutableList<String>): EncodedImage {
        val decoded = try {
            decodeSampledBitmap(resolver, uri)
        } catch (failure: Exception) {
            throw IllegalStateException(
                "SOURCE_IMAGE_READ_FAILED:$uri",
                failure,
            )
        }
        var oriented: Bitmap? = null
        try {
            val bmp = decoded.applyOrientation(readOrientation(uri))
            oriented = bmp
            var lo = st.minQuality
            var hi = 95
            var best: ByteArray? = null
            var iter = 0
            while (lo <= hi && iter < 8) {
                iter++
                val mid = (lo + hi) / 2
                val bytes = encode(bmp, mid, st.compressionMethod)
                if (ssimOf(bmp, bytes, st.compressionMethod) >= st.ssimTarget) {
                    best = bytes
                    hi = mid - 1   // качество достаточное — пробуем сжать сильнее
                } else {
                    lo = mid + 1
                }
            }
            if (best == null) {
                warnings += context.getString(R.string.processing_warning_ssim, name)
                best = encode(bmp, 95, st.compressionMethod)
            }
            return EncodedImage(best, st.compressionMethod.extension, st.compressionMethod.mimeType)
        } finally {
            oriented?.let { if (!it.isRecycled) it.recycle() }
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun encode(bmp: Bitmap, q: Int, method: CompressionMethod): ByteArray = when (method) {
        CompressionMethod.ANDROID -> {
            val out = ByteArrayOutputStream(512 * 1024)
            check(bmp.compress(Bitmap.CompressFormat.JPEG, q, out)) { "Android JPEG encoder failed" }
            out.toByteArray()
        }
        CompressionMethod.JPEGLI -> JpegliEncoder.encode(bmp, q)
        CompressionMethod.MOZJPEG -> NativeImageEncoder.encodeMozJpeg(bmp, q)
        CompressionMethod.WEBP -> PlatformImageEncoder.encodeWebp(bmp, q)
        CompressionMethod.JPEG_XL -> JxlEncoder.encode(bmp, q)
        CompressionMethod.HEIF -> PlatformImageEncoder.encodeHeif(bmp, q, context.cacheDir)
        CompressionMethod.AVIF -> PlatformImageEncoder.encodeAvif(bmp, q, context.cacheDir)
    }

    private fun ssimOf(orig: Bitmap, bytes: ByteArray, method: CompressionMethod): Double {
        val dec = if (method == CompressionMethod.JPEG_XL) {
            JxlEncoder.decode(bytes)
        } else {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
            ?: error("Android could not decode the encoded image for SSIM validation; the device may not support this codec")
        try {
            return Ssim.compute(orig, dec)
        } finally {
            dec.recycle()
        }
    }

    private fun readOrientation(uri: Uri): Int =
        resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

    /** Физически поворачиваем пиксели по EXIF, потому что в результат EXIF не копируется. */
    private fun Bitmap.applyOrientation(o: Int): Bitmap {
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

    private fun uniqueName(dir: DocumentFile, name: String): String {
        if (dir.findFile(name) == null) return name
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "")
        var i = 2
        while (true) {
            val c = if (ext.isEmpty()) "${base}_$i" else "${base}_$i.$ext"
            if (dir.findFile(c) == null) return c
            i++
        }
    }
}
