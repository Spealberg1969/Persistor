package com.persistor

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class AppLogType(val directory: String, val titleRes: Int) {
    CAMERA("logs_camera", R.string.camera_logs),
    PROCESSING("logs_processing", R.string.processing_logs);

    val title: String get() = tr(titleRes)

}

internal data class AppLogEntry(
    val file: File,
    val createdAt: Long,
    val content: String,
)

internal object AppLogStore {
    private const val MAX_AGE_MILLIS = 24 * 60 * 60 * 1000L
    private val lock = Any()
    private val revision = MutableStateFlow(0L)
    val updates: StateFlow<Long> = revision

    fun create(context: Context, type: AppLogType, title: String): File {
        cleanup(context, type)
        val directory = directory(context, type)
        val file = synchronized(lock) {
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            var suffix = 1
            var candidate = File(directory, "${stamp}.txt")
            while (candidate.exists()) {
                suffix++
                candidate = File(directory, "${stamp}_${suffix}.txt")
            }
            check(candidate.createNewFile()) { tr(R.string.log_create_failed, candidate.name) }
            candidate
        }
        append(file, "INFO", title)
        return file
    }

    fun append(file: File?, level: String, message: String) {
        if (file == null) return
        synchronized(lock) {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val singleLineMessage = message.replace('\n', ' ').replace('\r', ' ')
            file.appendText("[${stamp}] [${level.uppercase(Locale.ROOT)}] ${singleLineMessage}\n")
            revision.value += 1L
        }
    }

    fun appendLatest(context: Context, type: AppLogType, level: String, message: String) {
        val latestFile = synchronized(lock) {
            directory(context, type).listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension.equals("txt", ignoreCase = true) }
                .maxByOrNull(File::lastModified)
        }
        checkNotNull(latestFile) { tr(R.string.log_latest_missing, type.title) }
        append(latestFile, level, message)
    }

    fun list(context: Context, type: AppLogType): List<AppLogEntry> {
        cleanup(context, type)
        return synchronized(lock) {
            directory(context, type).listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension.equals("txt", ignoreCase = true) }
                .sortedByDescending { createdAt(it) }
                .map { file ->
                    AppLogEntry(
                        file = file,
                        createdAt = createdAt(file),
                        content = file.readText(),
                    )
                }
        }
    }

    fun latestContent(context: Context, type: AppLogType, maxCharacters: Int = 12_000): String =
        synchronized(lock) {
            val latestFile = directory(context, type).listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension.equals("txt", ignoreCase = true) }
                .maxByOrNull(File::lastModified)
                ?: return@synchronized ""
            val length = latestFile.length()
            val start = (length - maxCharacters * 4L).coerceAtLeast(0L)
            val bytes = RandomAccessFile(latestFile, "r").use { file ->
                file.seek(start)
                ByteArray((length - start).toInt()).also(file::readFully)
            }
            val content = String(bytes, StandardCharsets.UTF_8)
            (if (start == 0L) content else content.substringAfter('\n', "")).takeLast(maxCharacters)
        }

    fun cleanupAll(context: Context) {
        AppLogType.entries.forEach { cleanup(context, it) }
    }

    fun cleanup(context: Context, type: AppLogType) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MILLIS
        synchronized(lock) {
            directory(context, type).listFiles()
                .orEmpty()
                .filter { it.isFile && createdAt(it) < cutoff }
                .forEach { file ->
                    check(file.delete()) { tr(R.string.log_delete_failed, file.name) }
                }
        }
    }

    fun deleteAll(context: Context, type: AppLogType) {
        synchronized(lock) {
            directory(context, type).listFiles()
                .orEmpty()
                .filter { it.isFile }
                .forEach { file ->
                    check(file.delete()) { tr(R.string.log_delete_failed, file.name) }
                }
        }
    }

    fun outputFileName(file: File): String = file.name

    private fun createdAt(file: File): Long {
        val name = file.nameWithoutExtension
        val stamp = name.take(19)
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).parse(stamp)?.time
        }.getOrNull() ?: file.lastModified()
    }

    private fun directory(context: Context, type: AppLogType): File =
        File(context.filesDir, type.directory).also { directory ->
            check(directory.isDirectory || directory.mkdirs()) {
                tr(R.string.log_directory_failed, directory.absolutePath)
            }
        }
}
