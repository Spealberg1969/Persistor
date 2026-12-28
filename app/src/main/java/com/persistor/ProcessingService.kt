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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

/** Background processing runs under a visible dataSync foreground-service notification. */
class ProcessingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wakeLockGuard = Any()
    @Volatile private var serviceWakeLock: PowerManager.WakeLock? = null
    @Volatile private var running = false

    private val nm get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
        if (running) return START_NOT_STICKY

        val scheduled = intent?.action == ACTION_RUN_SCHEDULED
        val initialJob = ProcessingState.job
        if (initialJob == null && !scheduled) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (scheduled) {
            ProcessingState.result.value = null
            ProcessingState.progress.value = ProcessProgress(true, getString(R.string.processing_scheduled_preparing), 0, 0)
        }
        // startForeground must be called immediately; scheduled jobs are rebuilt asynchronously below.
        try {
            ServiceCompat.startForeground(
                this,
                ID_PROGRESS,
                progressNotification(
                    getString(if (scheduled) R.string.processing_scheduled_preparing else R.string.processing_starting),
                    0,
                    initialJob?.images?.size ?: 0,
                ),
                fgsType(),
            )
        } catch (_: Exception) {
            failStart(startId, getString(R.string.processing_failed_start))
            return START_NOT_STICKY
        }

        val wakeLock = try {
            val created = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "persistor:process")
            created.acquire(30 * 60 * 1000L)
            synchronized(wakeLockGuard) { serviceWakeLock = created }
            created
        } catch (_: Exception) {
            failStart(startId, getString(R.string.processing_failed_start))
            return START_NOT_STICKY
        }
        running = true

        scope.launch {
            var activeJob: ProcessJob? = initialJob
            val finalResult: ProcessResult = try {
                val job = activeJob ?: buildScheduledJob().also {
                    activeJob = it
                    ProcessingState.job = it
                    val starting = getString(R.string.processing_starting)
                    ProcessingState.progress.value = ProcessProgress(true, starting, 0, it.images.size)
                    nm.notify(ID_PROGRESS, progressNotification(starting, 0, it.images.size))
                }
                Processor(applicationContext).run(
                    job.images,
                    job.outputTree,
                    job.archiveTree,
                    job.settings,
                ) { message, current, total ->
                    ProcessingState.progress.value = ProcessProgress(true, message, current, total)
                    nm.notify(ID_PROGRESS, progressNotification(message, current, total))
                }.let { result ->
                    if (result is ProcessResult.Success) {
                        val share = try { prepareShareUri(result) } catch (_: Exception) { null }
                        result.copy(shareUri = share)
                    } else result
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                ProcessResult.Failure(getString(R.string.processing_failed_generic))
            } finally {
                releaseWakeLock(wakeLock)
            }

            val completedJob = activeJob
            if (finalResult is ProcessResult.Success && completedJob != null) {
                ProcessingState.lastSuccess = finalResult
                ProcessingState.lastPlan = completedJob.mail
                try {
                    FolderStore(applicationContext).addHistory(
                        HistoryEntry(
                            id = finalResult.createdAt,
                            zipName = finalResult.zipName,
                            sizeBytes = finalResult.zipSize,
                            files = finalResult.files,
                            to = completedJob.mail?.to.orEmpty(),
                            gmailOpenedAt = null,
                        ),
                    )
                } catch (_: Exception) {
                    // Statistics must not break the archive workflow.
                }
            }

            ProcessingState.progress.value = ProcessProgress()
            ProcessingState.result.value = finalResult
            stopForeground(STOP_FOREGROUND_REMOVE)
            postFinalNotification(finalResult)
            ProcessingState.job = null
            running = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        if (running) {
            ProcessingState.progress.value = ProcessProgress()
            ProcessingState.job = null
        }
        running = false
        super.onDestroy()
    }

    private fun releaseWakeLock(expected: PowerManager.WakeLock? = null) {
        synchronized(wakeLockGuard) {
            val held = serviceWakeLock ?: return
            if (expected != null && expected !== held) return
            runCatching { if (held.isHeld) held.release() }
            serviceWakeLock = null
        }
    }

    private fun failStart(startId: Int, reason: String) {
        ProcessingState.job = null
        ProcessingState.progress.value = ProcessProgress()
        ProcessingState.result.value = ProcessResult.Failure(reason)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { postFinalNotification(ProcessResult.Failure(reason)) }
        running = false
        stopSelf(startId)
    }

    /** Read durable SAF folders and the latest deletion/compression settings at run time. */
    private suspend fun buildScheduledJob(): ProcessJob {
        val store = FolderStore(applicationContext)
        val sourceTrees = store.sources.first() + listOfNotNull(
            store.cameraJpgFolder.first(),
            store.cameraPdfFolder.first(),
        )
        val images = ImageRepository(applicationContext).list(sourceTrees)
        check(images.isNotEmpty()) { getString(R.string.processing_no_files) }
        val output = store.output.first() ?: error(getString(R.string.processing_output_folder_missing))
        val archive = store.archive.first() ?: error(getString(R.string.processing_archive_folder_missing))
        val settings = store.settings.first()
        val mailSettings = store.mail.first()
        val mailPlan = mailSettings.selected.takeIf { it.isNotEmpty() }
            ?.let { MailPlan(it.sorted(), mailSettings.subject) }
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
        return FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    }

    private fun fgsType(): Int =
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CH_PROGRESS, getString(R.string.processing_channel_progress), NotificationManager.IMPORTANCE_LOW),
            )
            nm.createNotificationChannel(
                NotificationChannel(CH_DONE, getString(R.string.processing_channel_result), NotificationManager.IMPORTANCE_DEFAULT),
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

    private fun progressNotification(text: String, current: Int, total: Int): Notification =
        NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.notification_processing_title))
            .setContentText(text)
            .setProgress(total, current, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(appIntent(0, false))
            .build()

    private fun postFinalNotification(result: ProcessResult) {
        val builder = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(appIntent(0, false))
            .setAutoCancel(true)
        when (result) {
            is ProcessResult.Success -> {
                builder.setContentTitle(getString(R.string.notification_ready_title, result.zipName))
                builder.setContentText(getString(R.string.notification_ready_text, mb(result.zipSize), result.files))
                if (result.shareUri != null) {
                    builder.addAction(0, getString(R.string.notification_send_gmail), appIntent(1, true))
                }
            }
            is ProcessResult.Failure -> {
                builder.setContentTitle(getString(R.string.notification_error_title))
                builder.setContentText(result.reason)
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(result.reason))
            }
        }
        nm.notify(ID_RESULT, builder.build())
    }

    companion object {
        const val ACTION_RUN_SCHEDULED = "com.persistor.action.RUN_SCHEDULED_PROCESSING"
        private const val CH_PROGRESS = "persistor_progress"
        private const val CH_DONE = "persistor_done"
        private const val ID_PROGRESS = 1
        private const val ID_RESULT = 2
    }
}
