package com.persistor

import androidx.appcompat.app.AppCompatActivity
import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Patterns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogStore.cleanupAll(applicationContext)
        ProcessingService.ensureStarted(this, resetManualStop = true)
        setContent {
            val s by vm.state.collectAsState()
            PersistorTheme(s.theme, s.monet) {
                Surface(Modifier.fillMaxSize()) { MainScreen(vm) }
            }
        }
        if (savedInstanceState == null) handleSend(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSend(intent)
    }

    override fun onResume() {
        super.onResume()
        ScheduledProcessingAlarm.restoreIfPending(this)
        if (!isFinishing) ProcessingService.ensureStarted(this)
        vm.refreshImages()   // подхватываем снимки, сделанные камерой
    }

    /** Нажатие «Отправить в Gmail» в уведомлении. */
    private fun handleSend(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_SEND, false) == true) {
            i.removeExtra(EXTRA_SEND)
            if (!vm.sendLast(this)) {
                Toast.makeText(
                    this,
                    tr(R.string.archive_notification_unavailable),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    companion object {
        const val EXTRA_SEND = "persistor.send_last"
    }
}

@Composable
fun MainScreen(vm: MainViewModel) {
    val s by vm.state.collectAsState()
    val running = s.progress.running
    val ctx = LocalContext.current
    val activity = ctx as ComponentActivity

    val pickSource = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::addSource) }
    val pickCameraJpg = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setCameraJpgFolder) }
    val pickCameraPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setCameraPdfFolder) }
    val pickOutput = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setOutput) }
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setArchive) }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            ProcessingService.ensureStarted(ctx)
            ProcessingService.refreshNotification(ctx)
        }
    }

    var expanded by remember { mutableStateOf(false) }
    var showLanguagePicker by remember { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val needsLanguage = !languageChosen()
    var showStats by rememberSaveable { mutableStateOf(false) }
    var showProcessingLogs by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var newEmail by remember { mutableStateOf("") }
    var subjectEdit by remember { mutableStateOf<String?>(null) }
    var formatMenuExpanded by remember { mutableStateOf(false) }
    var previewIndex by rememberSaveable { mutableIntStateOf(-1) }
    var timerSnapshot by remember { mutableStateOf(ScheduledProcessingAlarm.snapshot(ctx)) }
    var timerNotificationsAvailable by remember { mutableStateOf(ScheduledProcessingAlarm.notificationsAvailable(ctx)) }
    var exactAlarmAllowed by remember { mutableStateOf(ScheduledProcessingAlarm.canScheduleExactAlarms(ctx)) }
    var fullScreenIntentAllowed by remember { mutableStateOf(ScheduledProcessingAlarm.canUseFullScreenIntent(ctx)) }
    val timerDateFormat = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    BackHandler(enabled = showStats) { showStats = false }
    BackHandler(enabled = showProcessingLogs) { showProcessingLogs = false }
    BackHandler(enabled = previewIndex >= 0 && !showStats) { previewIndex = -1 }

    if (showProcessingLogs) {
        AppLogScreen(AppLogType.PROCESSING) { showProcessingLogs = false }
        return
    }

    // Разрешение на уведомления (Android 13+): нужно, чтобы видеть ход обработки
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LaunchedEffect(Unit) {
        while (true) {
            timerSnapshot = ScheduledProcessingAlarm.snapshot(ctx)
            timerNotificationsAvailable = ScheduledProcessingAlarm.notificationsAvailable(ctx)
            exactAlarmAllowed = ScheduledProcessingAlarm.canScheduleExactAlarms(ctx)
            fullScreenIntentAllowed = ScheduledProcessingAlarm.canUseFullScreenIntent(ctx)
            delay(1000)
        }
    }

    fun requestTimerPermissions() {
        if (!ScheduledProcessingAlarm.notificationsAvailable(ctx)) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                val intent = if (Build.VERSION.SDK_INT >= 26) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                }
                runCatching { activity.startActivity(intent) }
            }
            return
        }
        if (!ScheduledProcessingAlarm.canScheduleExactAlarms(ctx) && Build.VERSION.SDK_INT >= 31) {
            val intent = Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${ctx.packageName}"),
            )
            runCatching { activity.startActivity(intent) }
            return
        }
        if (Build.VERSION.SDK_INT >= 34 && !ScheduledProcessingAlarm.canUseFullScreenIntent(ctx)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                Uri.parse("package:${ctx.packageName}"),
            )
            runCatching { activity.startActivity(intent) }
        }
    }

    fun openProcessingTimePicker() {
        if (!ScheduledProcessingAlarm.notificationsAvailable(ctx) ||
            !ScheduledProcessingAlarm.canScheduleExactAlarms(ctx)
        ) {
            requestTimerPermissions()
            return
        }
        val now = Calendar.getInstance()
        TimePickerDialog(
            ctx,
            { _, hour, minute ->
                try {
                    val at = ScheduledProcessingAlarm.schedule(ctx, hour, minute)
                    timerSnapshot = ScheduledProcessingAlarm.snapshot(ctx)
                    Toast.makeText(
                        ctx,
                        tr(R.string.timer_scheduled, timerDateFormat.format(Date(at))),
                        Toast.LENGTH_LONG,
                    ).show()
                } catch (failure: Exception) {
                    Toast.makeText(ctx, failure.message ?: tr(R.string.timer_schedule_failed), Toast.LENGTH_LONG).show()
                }
            },
            now.get(Calendar.HOUR_OF_DAY),
            now.get(Calendar.MINUTE),
            DateFormat.is24HourFormat(ctx),
        ).show()
    }

    LaunchedEffect(s.images.size) {
        if (previewIndex >= s.images.size) previewIndex = -1
    }

    // Автоматически открыть Gmail, когда обработка закончилась и приложение на экране
    LaunchedEffect(s.result) {
        val r = s.result
        if (r is ProcessResult.Success && r.shareUri != null && s.mail.autoOpen && !s.mail.autoSend && s.mail.selected.isNotEmpty() &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && vm.consumeAutoSend(r)
        ) {
            vm.sendLast(ctx)
        }
    }

    if (showStats) {
        StatsScreen(
            history = s.history,
            onBack = { showStats = false },
            onClear = vm::clearHistory,
        )
    } else if (showSettings) {
        SettingsScreen(
            title = tr(R.string.settings),
            onClose = { showSettings = false },
            groups = listOf(
                    listOf(
                        SettingsItem(R.drawable.ic_set_folder, Tone.BLUE, tr(R.string.cat_folders)) {
                    PText(tr(R.string.source_folders), style = MaterialTheme.typography.titleSmall)
                    s.sources.forEach { uri ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PText(vm.repo.folderName(uri), Modifier.weight(1f))
                            PButton(onClick = { vm.removeSource(uri) }) { Text(tr(R.string.remove)) }
                        }
                    }
                    POutlinedButton(onClick = { pickSource.launch(null) }) { Text(tr(R.string.add_folder)) }

                    Spacer(Modifier.height(8.dp))
                    PText(tr(R.string.capture_folders), style = MaterialTheme.typography.titleSmall)
                    FolderRow(tr(R.string.camera_photo_folder), s.cameraJpgFolder?.let(vm.repo::folderName)) { pickCameraJpg.launch(null) }
                    FolderRow(tr(R.string.camera_pdf_folder), s.cameraPdfFolder?.let(vm.repo::folderName)) { pickCameraPdf.launch(null) }
                    Text(
                        tr(R.string.camera_folders_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(8.dp))
                    FolderRow(tr(R.string.compressed_folder), s.output?.let(vm.repo::folderName)) { pickOutput.launch(null) }
                    Spacer(Modifier.height(4.dp))
                    FolderRow(tr(R.string.zip_folder), s.archive?.let(vm.repo::folderName)) { pickArchive.launch(null) }
                        },
                        SettingsItem(R.drawable.ic_set_image, Tone.BLUE, tr(R.string.cat_compression)) {
                    PText(tr(R.string.image_format), style = MaterialTheme.typography.titleSmall)
                    Box {
                        OutlinedButton(onClick = { formatMenuExpanded = true }, enabled = !running) {
                            Text(s.settings.compressionMethod.label)
                        }
                        DropdownMenu(
                            expanded = formatMenuExpanded,
                            onDismissRequest = { formatMenuExpanded = false },
                        ) {
                            CompressionMethod.entries.forEach { method ->
                                DropdownMenuItem(
                                    text = { Text(method.label) },
                                    onClick = {
                                        vm.setCompressionMethod(method)
                                        formatMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    val formatHint = when (s.settings.compressionMethod) {
                        CompressionMethod.HEIF -> tr(R.string.format_hint_heif)
                        CompressionMethod.AVIF -> tr(R.string.format_hint_avif)
                        CompressionMethod.JPEG_XL -> tr(R.string.format_hint_jpeg_xl)
                        else -> tr(R.string.format_hint_ssim)
                    }
                    val pdfHint = if (s.images.any { it.isPdf }) {
                        " " + tr(R.string.x_pdf_copied)
                    } else ""
                    Text(
                        formatHint + pdfHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(8.dp))
                    var sl by remember(s.settings.ssimTarget) { mutableFloatStateOf(s.settings.ssimTarget.toFloat()) }
                    PText(tr(R.string.target_ssim, "%.2f".format(sl)), style = MaterialTheme.typography.titleSmall)
                    Slider(
                        value = sl,
                        onValueChange = { sl = it },
                        onValueChangeFinished = { vm.setSsim((sl * 100).roundToInt() / 100.0) },
                        valueRange = 0.90f..0.99f,
                        steps = 8,
                    )
                    PText(tr(R.string.ui_ssim_presets), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0.92, 0.95, 0.98).forEach { preset ->
                            FilterChip(
                                selected = (sl * 100).roundToInt() == (preset * 100).roundToInt(),
                                onClick = {
                                    sl = preset.toFloat()
                                    vm.setSsim(preset)
                                },
                                label = { Text("%.2f".format(preset)) },
                            )
                        }
                    }
                    SwitchRow(tr(R.string.ui_delete_the_folder_with_compressed), s.settings.deleteTempFolder, vm::setDeleteTemp)
                    SwitchRow(tr(R.string.ui_delete_original_photos_and_pdfs_af), s.settings.deleteOriginals, vm::setDeleteOriginals)
                        },
                        SettingsItem(R.drawable.ic_set_clock, Tone.RED, tr(R.string.cat_timer)) {
                    PText(tr(R.string.ui_start_processing_by_timer), style = MaterialTheme.typography.titleSmall)
                    Text(
                        tr(R.string.ui_one_time_launch_in_local_time_when),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SwitchRow(tr(R.string.x_matrix), s.matrixLogOnLockScreen, vm::setMatrixLogOnLockScreen)
                    Text(
                        tr(R.string.x_matrix_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when (timerSnapshot.phase) {
                        ProcessingTimerPhase.NONE -> PText(tr(R.string.ui_timer_not_assigned), style = MaterialTheme.typography.bodySmall)
                        ProcessingTimerPhase.SCHEDULED -> PText(
                            tr(R.string.timer_scheduled, timerSnapshot.scheduledAtMillis?.let { timerDateFormat.format(Date(it)) } ?: "—"),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        ProcessingTimerPhase.COUNTDOWN -> {
                            val remaining = (((timerSnapshot.countdownEndsAtMillis ?: 0L) - System.currentTimeMillis() + 999L) / 1000L).coerceAtLeast(0L)
                            PText(tr(R.string.timer_countdown, remaining), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        POutlinedButton(
                            onClick = ::openProcessingTimePicker,
                            enabled = !running && s.output != null && s.archive != null,
                            modifier = Modifier.weight(1f),
                        ) { Text(if (timerSnapshot.phase == ProcessingTimerPhase.NONE) tr(R.string.choose_time) else tr(R.string.change_time)) }
                        if (timerSnapshot.phase != ProcessingTimerPhase.NONE) {
                            PButton(onClick = {
                                ScheduledProcessingAlarm.cancel(ctx)
                                timerSnapshot = ScheduledProcessingAlarm.snapshot(ctx)
                            }) { Text(tr(R.string.cancel)) }
                        }
                    }
                    Text(
                        tr(R.string.timer_permission_status, if (timerNotificationsAvailable) tr(R.string.permission_allowed) else tr(R.string.permission_denied), if (exactAlarmAllowed) tr(R.string.permission_allowed) else tr(R.string.permission_denied), if (fullScreenIntentAllowed) tr(R.string.permission_allowed) else tr(R.string.permission_denied)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!timerNotificationsAvailable || !exactAlarmAllowed || !fullScreenIntentAllowed) {
                        POutlinedButton(onClick = ::requestTimerPermissions) {
                            Text(if (!fullScreenIntentAllowed) tr(R.string.allow_lock_screen) else tr(R.string.request_missing_permissions))
                        }
                    }
                    Text(
                        tr(R.string.ui_when_full_screen_access_is_allowed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (s.settings.deleteOriginals) {
                            tr(R.string.timer_originals_enabled)
                        } else {
                            tr(R.string.timer_originals_disabled)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (s.settings.deleteOriginals) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                        },
                        SettingsItem(R.drawable.ic_set_mail, Tone.RED, tr(R.string.cat_mail)) {
                    PText(tr(R.string.ui_send_by_mail_gmail), style = MaterialTheme.typography.titleSmall)
                    s.mail.recipients.forEach { email ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = email in s.mail.selected,
                                onCheckedChange = { vm.setRecipientSelected(email, it) },
                            )
                            PText(email, Modifier.weight(1f))
                            PButton(onClick = { vm.removeRecipient(email) }) { Text(tr(R.string.remove)) }
                        }
                    }
                    val validEmail = Patterns.EMAIL_ADDRESS.matcher(newEmail.trim()).matches()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newEmail,
                            onValueChange = { newEmail = it },
                            label = { Text(tr(R.string.ui_recipient_s_email)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            colors = themedFieldColors(),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        PFilledButton(
                            onClick = { vm.addRecipient(newEmail.trim()); newEmail = "" },
                            enabled = validEmail,
                        ) { Text("+") }
                    }
                    OutlinedTextField(
                        value = subjectEdit ?: localizedSubject(s.mail.subject),
                        onValueChange = { subjectEdit = it; vm.setSubject(it) },
                        label = { Text(tr(R.string.email_subject_hint)) },
                        singleLine = true,
                        colors = themedFieldColors(),
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    SwitchRow(tr(R.string.auto_send_switch), s.mail.autoSend, vm::setAutoSend)
                    if (s.mail.autoSend) {
                        AutoSendAccount()
                    } else {
                        SwitchRow(tr(R.string.ui_open_gmail_after_archiving), s.mail.autoOpen, vm::setAutoMail)
                    }
                                        },
                    ),
                    listOf(
                        SettingsItem(R.drawable.ic_set_palette, Tone.YELLOW, tr(R.string.cat_appearance)) {
                    PText(tr(R.string.ui_theme), style = MaterialTheme.typography.titleSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ThemeMode.entries.forEach { mode ->
                            Row(
                                Modifier.clickable { vm.setTheme(mode) }.padding(end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = s.theme == mode, onClick = { vm.setTheme(mode) })
                                PText(mode.title)
                            }
                        }
                    }
                    if (monetSupported()) SwitchRow("Material You (Monet)", s.monet, vm::setMonet)
                        },
                        SettingsItem(R.drawable.ic_set_globe, Tone.YELLOW, tr(R.string.language_setting), onClick = { showLanguagePicker = true }),
                    ),
                    listOf(
                        SettingsItem(R.drawable.ic_set_stats, Tone.GREEN, tr(R.string.statistics), onClick = { showStats = true }),
                        SettingsItem(R.drawable.ic_set_list, Tone.GREEN, tr(R.string.processing_logs), onClick = { showProcessingLogs = true }),
                    ),
                    listOf(
                        SettingsItem(R.drawable.ic_set_info, Tone.BLUE, tr(R.string.about_title)) { AboutContent() },
                    ),
                ),
        )
    } else {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp)) {

            Row(verticalAlignment = Alignment.CenterVertically) {
                PText("Persistor", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                val pad = PaddingValues(horizontal = 8.dp)
                PButton(onClick = { expanded = !expanded }, contentPadding = pad) {
                    Text(if (expanded) tr(R.string.cancel) else tr(R.string.select_files))
                }
                Spacer(Modifier.width(4.dp))
                PButton(onClick = { showSettings = true }, contentPadding = pad) { Text(tr(R.string.settings)) }
            }

            if (!expanded) {
                val pdfTotal = s.images.count { it.isPdf }
                val photos = tr(R.string.photo_count, s.images.size - pdfTotal)
                PText(
                    if (pdfTotal > 0) "$photos · PDF: $pdfTotal" else photos,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }

            if (expanded) {
                Spacer(Modifier.height(8.dp))
                PText(tr(R.string.file_count, s.images.size, s.selected.size))
                val jpegCount = s.images.count { it.isJpeg }
                val pdfCount = s.images.count { it.isPdf }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    POutlinedButton(
                        onClick = { vm.selectCategory(pdf = false) },
                        enabled = !running && jpegCount > 0,
                        modifier = Modifier.weight(1f),
                    ) { Text(tr(R.string.only_jpeg, jpegCount), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    POutlinedButton(
                        onClick = { vm.selectCategory(pdf = true) },
                        enabled = !running && pdfCount > 0,
                        modifier = Modifier.weight(1f),
                    ) { Text(tr(R.string.only_pdf, pdfCount), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                Text(
                    tr(R.string.ui_the_jpeg_button_selects_jpg_jpeg_f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
            }

            // Сетка миниатюр, поверх неё в правом нижнем углу круглая кнопка камеры
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(110.dp),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    itemsIndexed(s.images, key = { _, item -> item.uri.toString() }) { index, img ->
                        Box(Modifier.aspectRatio(1f).clickable { previewIndex = index }) {
                            FileThumbnail(
                                item = img,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (expanded) {
                                Checkbox(
                                    checked = img.uri in s.selected,
                                    onCheckedChange = { vm.toggle(img.uri) },
                                    modifier = Modifier.align(Alignment.TopEnd),
                                )
                            }
                        }
                    }
                }
                FloatingActionButton(
                    onClick = { ctx.startActivity(Intent(ctx, CameraActivity::class.java)) },
                    // Всегда справа внизу, в том числе на языках с письмом справа налево.
                    modifier = Modifier.align(androidx.compose.ui.AbsoluteAlignment.BottomRight).padding(8.dp).size(84.dp).framedCircle(),
                    shape = androidx.compose.foundation.shape.CircleShape,
                ) { Text("📷", fontSize = 24.sp) }
                if (s.images.isEmpty()) {
                    Text(
                        tr(R.string.no_files),
                        modifier = Modifier.align(Alignment.Center).fillMaxWidth().padding(24.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (running) {
                Spacer(Modifier.height(8.dp))
                PText(s.progress.message, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(
                    progress = { if (s.progress.total == 0) 0f else s.progress.current.toFloat() / s.progress.total },
                    modifier = Modifier.fillMaxWidth(),
                )
                PText(tr(R.string.process_background), style = MaterialTheme.typography.bodySmall)
            }

            if (expanded) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val allSelected = s.images.isNotEmpty() && s.selected.size == s.images.size
                    POutlinedButton(onClick = { if (allSelected) vm.clearSelection() else vm.selectAll() }, enabled = !running) {
                        Text(if (allSelected) tr(R.string.deselect_all) else tr(R.string.select_all))
                    }
                    PFilledButton(
                        onClick = { if (s.settings.deleteOriginals) confirmDelete = true else vm.process() },
                        enabled = !running && s.selected.isNotEmpty() && s.output != null && s.archive != null,
                        modifier = Modifier.weight(1f),
                    ) { Text(tr(R.string.process_selected, s.selected.size)) }
                }
            }
        }
    }

    if (!showStats && previewIndex in s.images.indices) {
        FullScreenMediaViewer(
            items = s.images,
            index = previewIndex,
            onIndex = { previewIndex = it.coerceIn(0, s.images.lastIndex) },
            onClose = { previewIndex = -1 },
            onDelete = { item ->
                val itemCount = s.images.size
                val deletedIndex = s.images.indexOfFirst { it.uri == item.uri }
                val deleted = runCatching {
                    DocumentFile.fromSingleUri(ctx, item.uri)?.delete() == true
                }.getOrDefault(false)
                if (deleted) {
                    vm.removeImage(item.uri)
                    previewIndex = reviewIndexAfterDeleting(deletedIndex, itemCount) ?: -1
                } else {
                    Toast.makeText(ctx, tr(R.string.delete_file_failed, item.name), Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(tr(R.string.ui_delete_source_files)) },
            text = { Text(tr(R.string.ui_once_the_archive_is_created_and_ve)) },
            confirmButton = { PButton(onClick = { confirmDelete = false; vm.process() }) { Text(tr(R.string.ui_continue)) } },
            dismissButton = { PButton(onClick = { confirmDelete = false }) { Text(tr(R.string.cancel)) } },
        )
    }

    if (needsLanguage || showLanguagePicker) {
        LanguagePicker(required = needsLanguage) { showLanguagePicker = false }
    }

    s.result?.let { r ->
        val canSend = r is ProcessResult.Success && r.shareUri != null
        AlertDialog(
            onDismissRequest = vm::dismissResult,
            title = { Text(if (r is ProcessResult.Success) tr(R.string.ui_done) else tr(R.string.error_title)) },
            text = { Text(resultText(r)) },
            confirmButton = { PButton(onClick = vm::dismissResult) { Text("OK") } },
            dismissButton = if (canSend) {
                { PButton(onClick = { vm.sendLast(ctx) }) { Text(tr(R.string.ui_send_to_gmail)) } }
            } else null,
        )
    }
}

@Composable
private fun StatsScreen(history: List<HistoryEntry>, onBack: () -> Unit, onClear: () -> Unit) {
    var confirmClear by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PButton(onClick = onBack) { Text(tr(R.string.back)) }
            Spacer(Modifier.weight(1f))
            PButton(onClick = { confirmClear = true }, enabled = history.isNotEmpty()) { Text(tr(R.string.clear)) }
        }
        PText(tr(R.string.statistics), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(4.dp))
        val total = history.sumOf { it.sizeBytes }
        val opened = history.count { it.gmailOpenedAt != null }
        PText(tr(R.string.archive_stats, history.size, mb(total), opened))
        Spacer(Modifier.height(8.dp))

        if (history.isEmpty()) {
            PText(tr(R.string.ui_empty_for_now_entries_will_appear))
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(history, key = { it.id }) { e ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).framed().padding(8.dp)) {
                        Text("${fmt.format(Date(e.id))} · ${e.zipName}", style = MaterialTheme.typography.titleSmall)
                        Text(tr(R.string.archive_size, mb(e.sizeBytes), e.files))
                        Text(tr(R.string.archive_recipient, e.to.joinToString().ifEmpty { tr(R.string.recipient_not_specified) }))
                        val sent = e.gmailOpenedAt
                        Text(
                            if (sent != null) tr(R.string.gmail_opened_at, fmt.format(Date(sent))) else tr(R.string.gmail_not_sent),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(tr(R.string.ui_clear_statistics)) },
            text = { Text(tr(R.string.ui_all_entries_will_be_deleted_the_ar)) },
            confirmButton = { PButton(onClick = { confirmClear = false; onClear() }) { Text(tr(R.string.clear)) } },
            dismissButton = { PButton(onClick = { confirmClear = false }) { Text(tr(R.string.cancel)) } },
        )
    }
}

private fun resultText(r: ProcessResult): String = when (r) {
    is ProcessResult.Success -> buildString {
        appendLine(tr(R.string.stats_archive_name, r.zipName))
        appendLine(tr(R.string.stats_file_count, r.files))
        appendLine(tr(R.string.stats_size_change, mb(r.originalBytes), mb(r.zipSize)))
        if (r.deletedOriginals > 0) appendLine(tr(R.string.stats_deleted_originals, r.deletedOriginals))
        if (r.zipSize > 17L * 1048576) appendLine("\n" + tr(R.string.stats_gmail_limit_warning))
        r.warnings.forEach { appendLine("• ${it}") }
    }.trim()
    is ProcessResult.Failure -> r.reason
}

@Composable
private fun FolderRow(label: String, name: String?, onPick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            PText(label, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(2.dp))
            PText(name ?: tr(R.string.not_selected), style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        POutlinedButton(onClick = onPick) { Text(tr(R.string.choose_folder)) }
    }
}

@Composable
internal fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        PText(label, Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
