package com.persistor

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

data class MailSettings(
    val recipients: List<String> = emptyList(),
    val selected: Set<String> = emptySet(),
    val subject: String = tr(R.string.subject_default),
    val autoOpen: Boolean = true,
    val autoSend: Boolean = false,
)

data class MailPlan(val to: List<String>, val subject: String)

data class ProcessJob(
    val images: List<ImageItem>,
    val outputTree: Uri,
    val archiveTree: Uri,
    val settings: ProcessSettings,
    val mail: MailPlan?,
)

data class ProcessingRunState(
    val runId: Long = 0L,
    val running: Boolean = false,
    val result: ProcessResult? = null,
)

/** Актуальный статус для постоянного уведомления foreground-сервиса. */
data class ForegroundStatus(
    val captureMode: CameraOutputMode = CameraOutputMode.PHOTO,
    val jpegCount: Int = 0,
    val pdfCount: Int = 0,
    val pendingPdfPages: Int = 0,
)

/**
 * Запись статистики об одном архиве.
 * id = время создания архива (мс). gmailOpenedAt = когда архив был передан в Gmail
 * (сам факт отправки Gmail приложению не сообщает).
 */
data class HistoryEntry(
    val id: Long,
    val zipName: String,
    val sizeBytes: Long,
    val files: Int,
    val to: List<String>,
    val gmailOpenedAt: Long?,
)

/** Общее состояние между сервисом обработки и интерфейсом. */
object ProcessingState {
    val progress = MutableStateFlow(ProcessProgress())
    val result = MutableStateFlow<ProcessResult?>(null)
    val runState = MutableStateFlow(ProcessingRunState())
    val foregroundStatus = MutableStateFlow(ForegroundStatus())
    @Volatile var job: ProcessJob? = null
    @Volatile var lastSuccess: ProcessResult.Success? = null
    @Volatile var lastPlan: MailPlan? = null
    @Volatile var manuallyStopped: Boolean = false
    @Volatile var countsInitialized: Boolean = false

    fun updateCaptureMode(mode: CameraOutputMode) {
        foregroundStatus.update { it.copy(captureMode = mode) }
    }

    fun updateCounts(jpeg: Int, pdf: Int) {
        countsInitialized = true
        val safeJpeg = jpeg.coerceAtLeast(0)
        val safePdf = pdf.coerceAtLeast(0)
        foregroundStatus.update { it.copy(jpegCount = safeJpeg, pdfCount = safePdf) }
    }

    fun incrementJpeg() {
        foregroundStatus.update { it.copy(jpegCount = it.jpegCount + 1) }
    }

    fun incrementPdf() {
        foregroundStatus.update { it.copy(pdfCount = it.pdfCount + 1) }
    }

    fun decrementForItem(isPdf: Boolean) {
        foregroundStatus.update {
            if (isPdf) it.copy(pdfCount = (it.pdfCount - 1).coerceAtLeast(0))
            else it.copy(jpegCount = (it.jpegCount - 1).coerceAtLeast(0))
        }
    }

    fun updatePendingPdfPages(pages: Int) {
        foregroundStatus.update { it.copy(pendingPdfPages = pages.coerceAtLeast(0)) }
    }
}
