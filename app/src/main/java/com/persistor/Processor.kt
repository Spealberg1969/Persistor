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
import java.io.InputStream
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
    MOZJPEG("mozjpeg", R.string.camera_format_mozjpeg, "jpg", "image/jpeg"),
    WEBP("webp", R.string.camera_format_webp, "webp", "image/webp"),
    JPEG_XL("jpeg_xl", R.string.camera_format_jpeg_xl, "jxl", "image/jxl"),
    HEIF("heif", R.string.camera_format_heif, "heic", "image/heic"),
    AVIF("avif", R.string.camera_format_avif, "avif", "image/avif");

    val label: String get() = tr(labelRes)

    companion object {
        fun fromKey(key: String?): CompressionMethod = when (key) {
            "jpegli" -> ANDROID // legacy key after JPEGli removal
            else -> entries.firstOrNull { it.key == key } ?: ANDROID
        }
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
    return "${date}${categories}${if (sequence == 1) "" else "_${sequence}"}"
}

internal fun archiveZipName(folderName: String): String = "${folderName}.zip"

internal fun writeArchiveEntry(zip: ZipOutputStream, name: String, source: InputStream) {
    zip.putNextEntry(ZipEntry(name))
    source.use { it.copyTo(zip, 64 * 1024) }
    zip.closeEntry()
}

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

class Processor(private val context: Context) {
    private val resolver get() = context.contentResolver

    suspend fun run(
        images: List<ImageItem>,
        outputTree: Uri,
        archiveTree: Uri,
        settings: ProcessSettings,
        onProgress: (String, Int, Int) -> Unit,
    ): ProcessResult {
        val logFile = AppLogStore.create(context, AppLogType.PROCESSING, tr(R.string.x_run_start, images.size))
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val record: (String, String) -> Unit = { level, message -> AppLogStore.append(logFile, level, message) }
        return try {
            val result = withContext(Dispatchers.Default) {
                doRun(images, outputTree, archiveTree, settings, { message, current, total ->
                    record("INFO", tr(R.string.x_stage, message, current, total))
                    onProgress(message, current, total)
                }, record)
            }
            when (result) {
                is ProcessResult.Success -> record(
                    "INFO",
                    tr(R.string.x_run_ok, result.zipName, result.zipSize, result.files, android.os.SystemClock.elapsedRealtime() - startedAt),
                )
                is ProcessResult.Failure -> record(
                    "ERROR",
                    tr(R.string.x_run_err, result.reason, android.os.SystemClock.elapsedRealtime() - startedAt),
                )
            }
            result
        } catch (e: CancellationException) {
            record("WARN", tr(R.string.x_run_cancel, android.os.SystemClock.elapsedRealtime() - startedAt))
            throw e
        } catch (e: OutOfMemoryError) {
            record("ERROR", tr(R.string.camera_log_memory_error, e.message ?: e.javaClass.simpleName))
            ProcessResult.Failure(tr(R.string.x_mem_untouched))
        } catch (e: Exception) {
            record("ERROR", tr(R.string.camera_log_processing_error, e.message ?: e.javaClass.simpleName))
            ProcessResult.Failure(tr(R.string.x_err_untouched, e.message ?: e.javaClass.simpleName))
        }
    }

    private suspend fun doRun(
        images: List<ImageItem>,
        outputTree: Uri,
        archiveTree: Uri,
        st: ProcessSettings,
        onProgress: (String, Int, Int) -> Unit,
        record: (String, String) -> Unit,
    ): ProcessResult {
        if (images.isEmpty()) return ProcessResult.Failure(tr(R.string.processing_no_files))
        record("INFO", tr(R.string.x_settings_log, st.compressionMethod.name, st.ssimTarget))

        val outRoot = DocumentFile.fromTreeUri(context, outputTree)
        val arcRoot = DocumentFile.fromTreeUri(context, archiveTree)
        if (outRoot == null || arcRoot == null || !outRoot.canWrite() || !arcRoot.canWrite()) {
            return ProcessResult.Failure(tr(R.string.processing_folder_access_failed))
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
            ?: return ProcessResult.Failure(tr(R.string.processing_create_folder_failed))
        record("INFO", tr(R.string.x_folder_made, folderName))

        // 1. Сжатие
        val written = mutableListOf<Pair<String, Long>>()
        val warnings = mutableListOf<String>()
        var originalBytes = 0L
        for ((index, img) in images.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress("${if (img.isPdf) tr(R.string.processing_copy_pdf) else tr(R.string.processing_compress)} ${index + 1}/${images.size}: ${img.name}", index, images.size)

            if (img.isPdf) {
                val (pdfName, pdfBytes) = copyPdfIntoOutput(img, folder)
                record("INFO", tr(R.string.x_pdf_log, img.name, pdfName, pdfBytes))
                written += pdfName to pdfBytes
                originalBytes += img.size
                continue
            }

            val imageStartedAt = android.os.SystemClock.elapsedRealtime()
            val encoded = compressOne(img.uri, img.name, st, warnings)
            record(
                "INFO",
                tr(R.string.x_img_log, img.name, encoded.bytes.size, encoded.extension, android.os.SystemClock.elapsedRealtime() - imageStartedAt),
            )
            var bytes = encoded.bytes
            val isJpegInput = img.name.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") }
            val jpegOutput = st.compressionMethod in setOf(
                CompressionMethod.ANDROID, CompressionMethod.MOZJPEG
            )
            if (jpegOutput && isJpegInput && bytes.size.toLong() >= img.size && img.size > 0) {
                // Пережатие не помогло — оставляем оригинальные байты
                bytes = resolver.openInputStream(img.uri)?.use { it.readBytes() } ?: bytes
                warnings += tr(R.string.processing_warning_unchanged, img.name)
            }

            val fileName = uniqueName(folder, img.name.substringBeforeLast('.') + ".${encoded.extension}")
            val doc = folder.createFile(encoded.mimeType, fileName)
                ?: return ProcessResult.Failure(tr(R.string.x_write_in, fileName, folderName))
            val out = resolver.openOutputStream(doc.uri)
                ?: return ProcessResult.Failure(tr(R.string.x_write, fileName))
            out.use { it.write(bytes) }
            written += (doc.name ?: fileName) to bytes.size.toLong()
            originalBytes += img.size
        }

        // 2. ZIP
        onProgress(tr(R.string.processing_create_archive), images.size, images.size)
        val zipStartedAt = android.os.SystemClock.elapsedRealtime()
        val zipName = archiveZipName(folderName)
        val zipDoc = arcRoot.createFile("application/zip", zipName)
            ?: return ProcessResult.Failure(tr(R.string.x_zip_create, zipName))
        var archiveVerified = false
        try {
            val zipStream = resolver.openOutputStream(zipDoc.uri)
                ?: error(tr(R.string.x_zip_write, zipName))
            ZipOutputStream(BufferedOutputStream(zipStream)).use { zip ->
                zip.setLevel(Deflater.NO_COMPRESSION) // JPEG всё равно не сжимается
                val files = folder.listFiles().filter { it.isFile }.sortedBy { it.name }
                for (f in files) {
                    currentCoroutineContext().ensureActive()
                    val input = resolver.openInputStream(f.uri)
                        ?: error(tr(R.string.x_zip_input, f.name))
                    writeArchiveEntry(zip, "${folderName}/${f.name}", input)
                }
            }
            record(
                "INFO",
                tr(R.string.x_zip_made, zipName, zipDoc.length(), android.os.SystemClock.elapsedRealtime() - zipStartedAt),
            )

            // 3. Проверка архива через ZipFile: наличие, размер и CRC каждого файла.
            // Архив SAF-каталога временно копируется в cache, а содержимое читается потоково.
            onProgress(tr(R.string.processing_verify_archive), images.size, images.size)
            val verifyStartedAt = android.os.SystemClock.elapsedRealtime()
            val activeContext = currentCoroutineContext()
            val verifyFile = File.createTempFile("persistor-verify-", ".zip", context.cacheDir)
            val verificationError = try {
                val zipIn = resolver.openInputStream(zipDoc.uri)
                    ?: error(tr(R.string.x_zip_check_open))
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

                val expected = written.associate { (name, size) -> "${folderName}/${name}" to size }
                ArchiveVerifier.verify(verifyFile, expected) { activeContext.ensureActive() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tr(R.string.x_zip_read, e.message ?: e.javaClass.simpleName)
            } finally {
                verifyFile.delete()
            }
            if (verificationError != null) {
                record("ERROR", tr(R.string.x_zip_bad, verificationError))
                return ProcessResult.Failure(
                    tr(R.string.x_zip_bad_long, verificationError, folderName)
                )
            }
            archiveVerified = true
            record("INFO", tr(R.string.x_zip_ok, android.os.SystemClock.elapsedRealtime() - verifyStartedAt))
        } finally {
            if (!archiveVerified) zipDoc.delete()
        }
        val zipSize = zipDoc.length()

        // 4. Очистка — только после успешной проверки
        val tempFolderDeleted = st.deleteTempFolder && folder.delete()
        var deleted = 0
        if (st.deleteOriginals) {
            for (img in images) {
                val ok2 = DocumentFile.fromSingleUri(context, img.uri)?.delete() == true
                if (ok2) deleted++ else warnings += tr(R.string.delete_file_failed, img.name)
            }
        }
        record(
            "INFO",
            tr(R.string.x_cleanup, tempFolderDeleted, deleted),
        )

        return ProcessResult.Success(zipName, zipDoc.uri, zipSize, written.size, originalBytes, deleted, warnings)
    }

    private fun copyPdfIntoOutput(item: ImageItem, outputFolder: DocumentFile): Pair<String, Long> {
        val requestedName = if (item.name.endsWith(".pdf", ignoreCase = true)) item.name else "${item.name}.pdf"
        val fileName = uniqueName(outputFolder, requestedName)
        val destination = outputFolder.createFile("application/pdf", fileName)
            ?: error(tr(R.string.x_create_file_named, fileName))
        try {
            var copied = 0L
            val input = resolver.openInputStream(item.uri) ?: error(tr(R.string.x_open, item.name))
            input.use { source ->
                val output = resolver.openOutputStream(destination.uri) ?: error(tr(R.string.x_write, fileName))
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
            check(copied > 0L) { tr(R.string.x_empty, item.name) }
            return (destination.name ?: fileName) to copied
        } catch (failure: Throwable) {
            destination.delete()
            throw failure
        }
    }

    private data class EncodedImage(val bytes: ByteArray, val extension: String, val mimeType: String)

    /** Подбирает минимальное качество кодека, при котором изображение достигает заданной цели SSIM. */
    private fun compressOne(uri: Uri, name: String, st: ProcessSettings, warnings: MutableList<String>): EncodedImage {
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            ?: error(tr(R.string.x_read, name))
        val bmp = decoded.applyOrientation(readOrientation(uri))
        try {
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
                warnings += tr(R.string.processing_warning_ssim, name)
                best = encode(bmp, 95, st.compressionMethod)
            }
            return EncodedImage(best, st.compressionMethod.extension, st.compressionMethod.mimeType)
        } finally {
            bmp.recycle()
        }
    }

    private fun encode(bmp: Bitmap, q: Int, method: CompressionMethod): ByteArray = when (method) {
        CompressionMethod.ANDROID -> {
            val out = ByteArrayOutputStream(512 * 1024)
            check(bmp.compress(Bitmap.CompressFormat.JPEG, q, out)) { "Android JPEG encoder failed" }
            out.toByteArray()
        }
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
            val c = if (ext.isEmpty()) "${base}_${i}" else "${base}_${i}.${ext}"
            if (dir.findFile(c) == null) return c
            i++
        }
    }
}
