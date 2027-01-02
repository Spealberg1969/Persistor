package com.persistor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

/**
 * Постоянный foreground-сервис Persistor:
 * - держит уведомление в строке состояния и шторке, пока пользователь не нажмёт «Выход»;
 * - показывает режим съёмки (JPEG/PDF), количество отснятых кадров JPEG/PDF и кнопку выхода;
 * - во время пакетной/таймерной обработки удерживает WakeLock (для Matrix-лога и сжатия),
 *   а после завершения снова переходит в тихий фоновый режим без WakeLock.
 */
class ProcessingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var isForeground = false
    @Volatile private var isProcessing = false
    @Volatile private var observingStatus = false
    @Volatile private var processingJob: Job? = null
    @Volatile private var activeWakeLock: PowerManager.WakeLock? = null
    @Volatile private var serviceLogFile: File? = null
    @Volatile private var currentProgressText: String = ""
    @Volatile private var currentProgressValue: Int = 0
    @Volatile private var currentProgressTotal: Int = 0

    private val nm get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    private val mailSignal = Channel<Unit>(Channel.CONFLATED)

    override fun onCreate() {
        super.onCreate()
        scope.launch(Dispatchers.IO) {
            while (true) {
                val retry = runCatching { Outbox.flush(applicationContext) }
                    .onFailure { logFailure("outbox failed", it) }
                    .getOrDefault(false)
                if (retry) withTimeoutOrNull(120_000L) { mailSignal.receive() } else mailSignal.receive()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        Log.i(TAG, "onStartCommand: startId=$startId action=$action flags=$flags api=${Build.VERSION.SDK_INT} fg=$isForeground processing=$isProcessing")
        try {
            createChannels()
        } catch (failure: Throwable) {
            Log.e(TAG, "createChannels failed", failure)
        }

        if (action == ACTION_STOP_AND_EXIT) {
            handleStopAndExit()
            return START_NOT_STICKY
        }

        val scheduled = action == ACTION_RUN_SCHEDULED
        val runNow = action == ACTION_RUN_NOW || (action == null && ProcessingState.job != null)

        if (!scheduled && !runNow && ProcessingState.manuallyStopped) {
            Log.i(TAG, "manuallyStopped=true; ignoring action=$action")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (scheduled || runNow) {
            ProcessingState.manuallyStopped = false
        }

        val forceStartForeground = !isForeground ||
            action == ACTION_KEEP_ALIVE ||
            action == ACTION_REFRESH_NOTIFICATION ||
            scheduled ||
            runNow
        if (!promoteOrUpdateForeground(forceStartForeground, scheduled, startId)) {
            return START_NOT_STICKY
        }

        startStatusObservers()
        mailSignal.trySend(Unit)

        if (scheduled || runNow) {
            if (isProcessing) {
                logStage("processing already running; keeping active job")
            } else {
                startProcessingJob(scheduled)
            }
        } else if (!ProcessingState.countsInitialized) {
            refreshFolderCountsAsync()
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!ProcessingState.manuallyStopped) {
            Log.i(TAG, "onTaskRemoved: keeping persistent foreground service alive")
            promoteOrUpdateForeground(forceStartForeground = true, scheduled = false, startId = -1)
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy: fg=$isForeground processing=$isProcessing manuallyStopped=${ProcessingState.manuallyStopped}")
        isForeground = false
        isRunningInForeground = false
        isProcessing = false
        processingJob = null
        releaseActiveWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun promoteOrUpdateForeground(forceStartForeground: Boolean, scheduled: Boolean, startId: Int): Boolean {
        val notification = buildCurrentNotification(scheduled)
        return if (forceStartForeground || !isForeground) {
            try {
                ServiceCompat.startForeground(this, ID_FOREGROUND, notification, fgsType())
                isForeground = true
                isRunningInForeground = true
                true
            } catch (failure: Throwable) {
                isForeground = false
                isRunningInForeground = false
                Log.e(TAG, "startForeground failed: ${failure.message ?: failure.javaClass.simpleName}", failure)
                if (scheduled) logFailure("startForeground failed", failure)
                if (startId >= 0) stopSelf(startId) else stopSelf()
                false
            }
        } else {
            runCatching { nm.notify(ID_FOREGROUND, notification) }
                .onFailure { Log.e(TAG, "notification update failed", it) }
            true
        }
    }

    private fun startStatusObservers() {
        if (observingStatus) return
        observingStatus = true
        val store = FolderStore(applicationContext)
        scope.launch {
            store.cameraOutputMode
                .distinctUntilChanged()
                .collect { mode ->
                    ProcessingState.updateCaptureMode(mode)
                }
        }
        scope.launch {
            ProcessingState.foregroundStatus
                .collect { status ->
                    if (isForeground && !isProcessing && !ProcessingState.manuallyStopped) {
                        runCatching { nm.notify(ID_FOREGROUND, idleNotification(status)) }
                            .onFailure { Log.e(TAG, "idle notification update failed", it) }
                    }
                }
        }
    }

    private fun refreshFolderCountsAsync() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val store = FolderStore(applicationContext)
                val sourceTrees = store.sources.first() + listOfNotNull(
                    store.cameraJpgFolder.first(),
                    store.cameraPdfFolder.first(),
                )
                val items = ImageRepository(applicationContext).list(sourceTrees)
                val pdf = items.count { it.isPdf }
                val jpeg = items.size - pdf
                ProcessingState.updateCounts(jpeg = jpeg, pdf = pdf)
            }.onFailure { failure ->
                Log.w(TAG, "refreshFolderCounts failed: ${failure.message ?: failure.javaClass.simpleName}")
            }
        }
    }

    private fun startProcessingJob(scheduled: Boolean) {
        val initialJob = ProcessingState.job
        if (initialJob == null && !scheduled) {
            Log.i(TAG, "no in-memory job and not scheduled; staying in persistent idle mode")
            return
        }

        serviceLogFile = runCatching {
            AppLogStore.create(applicationContext, AppLogType.PROCESSING, tr(R.string.x_fgs_start))
        }.onFailure { Log.e(TAG, tr(R.string.x_fgs_log_fail), it) }.getOrNull()

        val progressImportance = if (Build.VERSION.SDK_INT >= 26) nm.getNotificationChannel(CH_STATUS)?.importance else null
        logStage("startProcessingJob: scheduled=$scheduled api=${Build.VERSION.SDK_INT} notificationsEnabled=${NotificationManagerCompat.from(this).areNotificationsEnabled()} POST_NOTIFICATIONS=${hasNotificationPermission()} channelImportance=$progressImportance")

        val runId = ProcessingState.runState.value.runId + 1L
        val startText = if (scheduled) tr(R.string.processing_scheduled_preparing) else tr(R.string.processing_starting)
        val totalCount = initialJob?.images?.size ?: 0
        currentProgressText = startText
        currentProgressValue = 0
        currentProgressTotal = totalCount
        isProcessing = true
        ProcessingState.runState.value = ProcessingRunState(runId = runId, running = true)
        publishProgress(startText, 0, totalCount)

        if (scheduled) {
            ProcessingState.result.value = null
            ProcessingState.progress.value = ProcessProgress(true, startText, 0, 0)
        }

        val wakeLock = runCatching {
            val lock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "persistor:process")
            lock.setReferenceCounted(false)
            lock.acquire(2 * 60 * 60 * 1000L)
            logStage("WAKE_LOCK acquired; held=${lock.isHeld}")
            lock
        }.onFailure { logFailure("WAKE_LOCK acquire failed; processing continues without explicit wake lock", it) }
            .getOrNull()
        activeWakeLock = wakeLock

        processingJob = scope.launch {
            var activeJob: ProcessJob? = initialJob
            val scheduledLogFile = serviceLogFile
            var cancelledByUser = false
            val finalResult: ProcessResult? = try {
                logStage("processing coroutine entered; scheduled=$scheduled")
                val job = activeJob ?: buildScheduledJob().also {
                    activeJob = it
                    ProcessingState.job = it
                    ProcessingState.progress.value = ProcessProgress(true, tr(R.string.processing_starting), 0, it.images.size)
                    publishProgress(tr(R.string.processing_starting), 0, it.images.size)
                    logStage("scheduled job built: images=${it.images.size}")
                }
                logStage("Processor.run begin: images=${job.images.size}")
                Processor(applicationContext).run(
                    job.images,
                    job.outputTree,
                    job.archiveTree,
                    job.settings,
                ) { message, current, total ->
                    ProcessingState.progress.value = ProcessProgress(true, message, current, total)
                    publishProgress(message, current, total)
                }.let { result ->
                    logStage("Processor.run finished: ${result.javaClass.simpleName}")
                    if (result is ProcessResult.Success) {
                        val share = try { prepareShareUri(result) } catch (failure: Throwable) {
                            logFailure("prepareShareUri failed", failure)
                            null
                        }
                        result.copy(shareUri = share)
                    } else result
                }
            } catch (_: CancellationException) {
                cancelledByUser = true
                logStage("processing cancelled by user exit")
                null
            } catch (failure: Throwable) {
                logFailure("processing coroutine failed", failure)
                AppLogStore.append(
                    scheduledLogFile,
                    "ERROR",
                    tr(R.string.x_prepare_fail, failure.message ?: failure.javaClass.simpleName),
                )
                ProcessResult.Failure(tr(R.string.x_error, failure.message ?: failure.javaClass.simpleName))
            } finally {
                releaseActiveWakeLock()
                logStage("processing finally reached")
            }

            if (cancelledByUser || ProcessingState.manuallyStopped) {
                ProcessingState.progress.value = ProcessProgress()
                ProcessingState.job = null
                isProcessing = false
                processingJob = null
                ProcessingState.runState.value = ProcessingRunState(runId, running = false, result = null)
                return@launch
            }

            val resultToReport = finalResult ?: return@launch
            val completedJob = activeJob
            if (resultToReport is ProcessResult.Success && completedJob != null) {
                ProcessingState.lastSuccess = resultToReport
                ProcessingState.lastPlan = completedJob.mail
                val plan = completedJob.mail
                if (plan != null) {
                    runCatching {
                        if (FolderStore(applicationContext).mail.first().autoSend) {
                            Outbox.enqueue(applicationContext, resultToReport, plan)
                        }
                    }.onFailure { logFailure("auto send enqueue failed", it) }
                }
                try {
                    FolderStore(applicationContext).addHistory(
                        HistoryEntry(
                            id = resultToReport.createdAt,
                            zipName = resultToReport.zipName,
                            sizeBytes = resultToReport.zipSize,
                            files = resultToReport.files,
                            to = completedJob.mail?.to.orEmpty(),
                            gmailOpenedAt = null,
                        ),
                    )
                } catch (failure: Throwable) {
                    logFailure("history update failed (non-fatal)", failure)
                }
            }

            ProcessingState.progress.value = ProcessProgress()
            ProcessingState.result.value = resultToReport
            mailSignal.trySend(Unit) // после записи в статистику
            runCatching { postFinalNotification(resultToReport) }
                .onFailure { logFailure("final notification failed", it) }
            ProcessingState.job = null
            isProcessing = false
            processingJob = null
            ProcessingState.runState.value = ProcessingRunState(runId, running = false, result = resultToReport)
            logStage("processing completed; result=${resultToReport.javaClass.simpleName}; returning to persistent foreground mode")

            refreshFolderCountsAsync()
            if (!ProcessingState.manuallyStopped && isForeground) {
                runCatching { nm.notify(ID_FOREGROUND, idleNotification(ProcessingState.foregroundStatus.value)) }
                    .onFailure { logFailure("restore idle notification failed", it) }
            }
        }
    }

    private fun handleStopAndExit() {
        Log.i(TAG, "ACTION_STOP_AND_EXIT received; stopping foreground service and exiting app")
        ProcessingState.manuallyStopped = true
        isForeground = false
        isRunningInForeground = false
        isProcessing = false
        processingJob?.cancel()
        processingJob = null
        releaseActiveWakeLock()
        ProcessingState.job = null
        if (ProcessingState.progress.value.running) {
            ProcessingState.progress.value = ProcessProgress()
        }
        val runState = ProcessingState.runState.value
        if (runState.running) {
            ProcessingState.runState.value = runState.copy(running = false)
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { Log.e(TAG, "stopForeground on exit failed", it) }
        runCatching { nm.cancel(ID_FOREGROUND) }
        PersistorApp.finishAllActivities()
        stopSelf()
    }

    private fun releaseActiveWakeLock() {
        val lock = activeWakeLock
        activeWakeLock = null
        if (lock != null) {
            runCatching { if (lock.isHeld) lock.release() }
                .onFailure { logFailure("WAKE_LOCK release failed", it) }
        }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun logStage(message: String) {
        Log.i(TAG, message)
        runCatching { AppLogStore.append(serviceLogFile, "INFO", "FGS: $message") }
    }

    private fun logFailure(stage: String, failure: Throwable) {
        Log.e(TAG, "FGS: $stage: ${failure.message ?: failure.javaClass.simpleName}", failure)
        runCatching {
            AppLogStore.append(
                serviceLogFile,
                "ERROR",
                "FGS: $stage: ${failure.javaClass.simpleName}: ${failure.message ?: "no message"}",
            )
        }
    }

    private fun publishProgress(message: String, current: Int, total: Int) {
        currentProgressText = message
        currentProgressValue = current
        currentProgressTotal = total
        runCatching { nm.notify(ID_FOREGROUND, progressNotification(message, current, total)) }
            .onFailure { logFailure("progress notification update failed", it) }
    }

    /** Read durable SAF folders and the latest deletion/compression settings at run time. */
    private suspend fun buildScheduledJob(): ProcessJob {
        val store = FolderStore(applicationContext)
        val sourceTrees = store.sources.first() + listOfNotNull(
            store.cameraJpgFolder.first(),
            store.cameraPdfFolder.first(),
        )
        val images = ImageRepository(applicationContext).list(sourceTrees)
        check(images.isNotEmpty()) { tr(R.string.x_no_supported) }
        val output = store.output.first() ?: error(tr(R.string.processing_output_folder_missing))
        val archive = store.archive.first() ?: error(tr(R.string.processing_archive_folder_missing))
        val settings = store.settings.first()
        val mailSettings = store.mail.first()
        val mailPlan = mailSettings.selected.takeIf { it.isNotEmpty() }
            ?.let { MailPlan(it.sorted(), localizedSubject(mailSettings.subject)) }
        return ProcessJob(images, output, archive, settings, mailPlan)
    }

    /** Copy the archive into app cache so Gmail can reliably consume its URI. */
    private fun prepareShareUri(result: ProcessResult.Success): Uri? {
        val directory = File(cacheDir, "share")
        directory.deleteRecursively()
        directory.mkdirs()
        val file = File(directory, result.zipName)
        val input = contentResolver.openInputStream(result.zipUri) ?: return null
        input.use { source -> file.outputStream().use { source.copyTo(it) } }
        return FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
    }

    private fun fgsType(): Int =
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            // Удаляем старый низкоприоритетный канал, чтобы в настройках оставался актуальный.
            runCatching { nm.deleteNotificationChannel(CH_LEGACY_PROGRESS) }
            val statusChannel = NotificationChannel(
                CH_STATUS,
                tr(R.string.notification_channel_status),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = tr(R.string.notification_channel_status_desc)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(statusChannel)
            nm.createNotificationChannel(
                NotificationChannel(CH_DONE, tr(R.string.processing_channel_result), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
    }

    private fun appIntent(requestCode: Int, send: Boolean): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (send) intent.putExtra(MainActivity.EXTRA_SEND, true)
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun exitPendingIntent(): PendingIntent =
        PendingIntent.getService(
            this,
            REQ_EXIT,
            Intent(this, ProcessingService::class.java).setAction(ACTION_STOP_AND_EXIT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun refreshPendingIntent(): PendingIntent =
        PendingIntent.getService(
            this,
            REQ_REFRESH,
            Intent(this, ProcessingService::class.java).setAction(ACTION_REFRESH_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun modeLabel(status: ForegroundStatus): String = when (status.captureMode) {
        CameraOutputMode.PHOTO -> tr(R.string.notification_mode_jpeg)
        CameraOutputMode.PDF_SINGLE_PAGE -> tr(R.string.notification_mode_pdf_single)
        CameraOutputMode.PDF_MULTI_PAGE -> if (status.pendingPdfPages > 0) {
            tr(R.string.notification_mode_pdf_multi_draft, status.pendingPdfPages)
        } else {
            tr(R.string.notification_mode_pdf_multi)
        }
    }

    private fun buildCurrentNotification(scheduled: Boolean): Notification = when {
        isProcessing -> progressNotification(currentProgressText, currentProgressValue, currentProgressTotal)
        scheduled -> progressNotification(
            tr(R.string.processing_scheduled_preparing),
            0,
            ProcessingState.job?.images?.size ?: 0,
        )
        else -> idleNotification(ProcessingState.foregroundStatus.value)
    }

    private fun idleNotification(status: ForegroundStatus): Notification {
        val mode = modeLabel(status)
        val summary = tr(R.string.notification_idle_summary, mode, status.jpegCount, status.pdfCount)
        val expanded = tr(R.string.notification_idle_expanded, mode, status.jpegCount, status.pdfCount)
        return NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_stat_persistor)
            .setContentTitle(tr(R.string.notification_idle_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(appIntent(REQ_APP, false))
            .setDeleteIntent(refreshPendingIntent())
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                tr(R.string.notification_action_exit),
                exitPendingIntent(),
            )
            .build()
    }

    private fun progressNotification(text: String, current: Int, total: Int): Notification {
        val status = ProcessingState.foregroundStatus.value
        val mode = modeLabel(status)
        val bigText = tr(
            R.string.notification_processing_status,
            text,
            current,
            total,
            mode,
            status.jpegCount,
            status.pdfCount,
        )
        return NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(tr(R.string.notification_processing_title))
            .setContentText(text)
            .setProgress(total, current, total == 0)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setContentIntent(appIntent(REQ_APP, false))
            .setDeleteIntent(refreshPendingIntent())
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                tr(R.string.notification_action_exit),
                exitPendingIntent(),
            )
            .build()
    }

    private fun postFinalNotification(result: ProcessResult) {
        val builder = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(appIntent(REQ_APP, false))
            .setAutoCancel(true)
        when (result) {
            is ProcessResult.Success -> {
                builder.setContentTitle(tr(R.string.notification_ready_title, result.zipName))
                builder.setContentText(tr(R.string.notification_ready_text, mb(result.zipSize), result.files))
                if (result.shareUri != null) {
                    builder.addAction(0, tr(R.string.ui_send_to_gmail), appIntent(REQ_SEND, true))
                }
            }
            is ProcessResult.Failure -> {
                builder.setContentTitle(tr(R.string.notification_error_title))
                builder.setContentText(result.reason)
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(result.reason))
            }
        }
        nm.notify(ID_RESULT, builder.build())
    }

    companion object {
        const val ACTION_KEEP_ALIVE = "com.persistor.action.KEEP_ALIVE"
        const val ACTION_RUN_NOW = "com.persistor.action.RUN_PROCESSING"
        const val ACTION_RUN_SCHEDULED = "com.persistor.action.RUN_SCHEDULED_PROCESSING"
        const val ACTION_REFRESH_NOTIFICATION = "com.persistor.action.REFRESH_NOTIFICATION"
        const val ACTION_STOP_AND_EXIT = "com.persistor.action.STOP_AND_EXIT"

        private const val TAG = "PersistorFGS"
        private const val CH_LEGACY_PROGRESS = "persistor_progress"
        private const val CH_STATUS = "persistor_status"
        private const val CH_DONE = "persistor_done"
        private const val ID_FOREGROUND = 1
        private const val ID_RESULT = 2
        private const val REQ_APP = 0
        private const val REQ_SEND = 1
        private const val REQ_EXIT = 2
        private const val REQ_REFRESH = 3

        @Volatile
        private var isRunningInForeground = false

        /** Запускает постоянный foreground-сервис, если приложение не было закрыто вручную. */
        fun ensureStarted(context: Context, resetManualStop: Boolean = false) {
            if (resetManualStop) ProcessingState.manuallyStopped = false
            if (ProcessingState.manuallyStopped) return
            val intent = Intent(context, ProcessingService::class.java).setAction(ACTION_KEEP_ALIVE)
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { failure ->
                Log.e(TAG, "ensureStarted failed: ${failure.message ?: failure.javaClass.simpleName}", failure)
            }
        }

        /** Запускает пакетную обработку через уже работающий или новый foreground-сервис. */
        fun startProcessing(context: Context) {
            ProcessingState.manuallyStopped = false
            val intent = Intent(context, ProcessingService::class.java).setAction(ACTION_RUN_NOW)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Обновляет уведомление (например, после выдачи POST_NOTIFICATIONS или смены языка). */
        fun refreshNotification(context: Context) {
            if (ProcessingState.manuallyStopped || !isRunningInForeground) return
            val intent = Intent(context, ProcessingService::class.java).setAction(ACTION_REFRESH_NOTIFICATION)
            runCatching { context.startService(intent) }
                .onFailure { Log.w(TAG, "refreshNotification failed: ${it.message ?: it.javaClass.simpleName}") }
        }
    }
}
