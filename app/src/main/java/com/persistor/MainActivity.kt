package com.persistor

import android.Manifest
import android.app.TimePickerDialog
import android.content.Context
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.core.os.LocaleListCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val s by vm.state.collectAsState()
            PersistorTheme(s.theme) {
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
        vm.refreshImages()   // подхватываем снимки, сделанные камерой
    }

    /** Нажатие «Отправить в Gmail» в уведомлении. */
    private fun handleSend(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_SEND, false) == true) {
            i.removeExtra(EXTRA_SEND)
            if (!vm.sendLast(this)) {
                Toast.makeText(
                    this,
                    getString(R.string.archive_notification_unavailable),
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
    val store = remember(ctx.applicationContext) { FolderStore(ctx.applicationContext) }
    val savedLanguage by store.language.collectAsState(initial = "")
    val languageReady = savedLanguage != ""
    val scope = rememberCoroutineScope()
    var showLanguagePicker by remember { mutableStateOf(false) }
    val needsLanguageChoice = languageReady && savedLanguage == null

    val pickSource = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::addSource) }
    val pickCameraJpg = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setCameraJpgFolder) }
    val pickCameraPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setCameraPdfFolder) }
    val pickOutput = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setOutput) }
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setArchive) }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    var expanded by remember { mutableStateOf(false) }
    var showStats by rememberSaveable { mutableStateOf(false) }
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
    BackHandler(enabled = previewIndex >= 0 && !showStats) { previewIndex = -1 }

    // Разрешение на уведомления (Android 13+): нужно, чтобы видеть ход обработки
    LaunchedEffect(languageReady, needsLanguageChoice) {
        if (!languageReady || needsLanguageChoice) return@LaunchedEffect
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
                        ctx.getString(R.string.timer_scheduled, timerDateFormat.format(Date(at))),
                        Toast.LENGTH_LONG,
                    ).show()
                } catch (failure: Exception) {
                    Toast.makeText(ctx, ctx.getString(R.string.timer_schedule_failed), Toast.LENGTH_LONG).show()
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

    LaunchedEffect(savedLanguage) {
        if (!savedLanguage.isNullOrBlank()) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(savedLanguage))
        }
    }

    // Автоматически открыть Gmail, когда обработка закончилась и приложение на экране
    LaunchedEffect(s.result) {
        val r = s.result
        if (r is ProcessResult.Success && r.shareUri != null && s.mail.autoOpen && s.mail.selected.isNotEmpty() &&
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
    } else {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp)) {

            Row(verticalAlignment = Alignment.CenterVertically) {
                PText("Persistor", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                val pad = PaddingValues(horizontal = 8.dp)
                if (expanded) {
                    PButton(onClick = { showStats = true }, contentPadding = pad) { Text(stringResource(R.string.statistics)) }
                    Spacer(Modifier.width(4.dp))
                }
                PButton(onClick = { expanded = !expanded }, contentPadding = pad) {
                    Text(stringResource(if (expanded) R.string.hide_settings else R.string.settings))
                }
            }

            if (expanded) {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    PText(stringResource(R.string.source_folders), style = MaterialTheme.typography.titleSmall)
                    s.sources.forEach { uri ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PText(vm.repo.folderName(uri), Modifier.weight(1f))
                            PButton(onClick = { vm.removeSource(uri) }) { Text(stringResource(R.string.remove)) }
                        }
                    }
                    POutlinedButton(onClick = { pickSource.launch(null) }) { Text(stringResource(R.string.add_folder)) }

                    Spacer(Modifier.height(8.dp))
                    PText(stringResource(R.string.capture_folders), style = MaterialTheme.typography.titleSmall)
                    FolderRow(stringResource(R.string.camera_photo_folder), s.cameraJpgFolder?.let(vm.repo::folderName)) { pickCameraJpg.launch(null) }
                    FolderRow(stringResource(R.string.camera_pdf_folder), s.cameraPdfFolder?.let(vm.repo::folderName)) { pickCameraPdf.launch(null) }
                    Text(
                        stringResource(R.string.camera_folders_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(8.dp))
                    FolderRow(stringResource(R.string.compressed_folder), s.output?.let(vm.repo::folderName)) { pickOutput.launch(null) }
                    Spacer(Modifier.height(4.dp))
                    FolderRow(stringResource(R.string.zip_folder), s.archive?.let(vm.repo::folderName)) { pickArchive.launch(null) }

                    Spacer(Modifier.height(8.dp))
                    PText(stringResource(R.string.image_format), style = MaterialTheme.typography.titleSmall)
                    Box {
                        OutlinedButton(onClick = { formatMenuExpanded = true }, enabled = !running) {
                            Text(s.settings.compressionMethod.localizedLabel())
                        }
                        DropdownMenu(
                            expanded = formatMenuExpanded,
                            onDismissRequest = { formatMenuExpanded = false },
                        ) {
                            CompressionMethod.entries.forEach { method ->
                                DropdownMenuItem(
                                    text = { Text(method.localizedLabel()) },
                                    onClick = {
                                        vm.setCompressionMethod(method)
                                        formatMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    val formatHint = when (s.settings.compressionMethod) {
                        CompressionMethod.HEIF -> stringResource(R.string.format_hint_heif)
                        CompressionMethod.AVIF -> stringResource(R.string.format_hint_avif)
                        CompressionMethod.JPEG_XL -> stringResource(R.string.format_hint_jpeg_xl)
                        else -> stringResource(R.string.format_hint_ssim)
                    }
                    Text(
                        formatHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(8.dp))
                    var sl by remember(s.settings.ssimTarget) { mutableFloatStateOf(s.settings.ssimTarget.toFloat()) }
                    PText(stringResource(R.string.target_ssim, sl), style = MaterialTheme.typography.titleSmall)
                    Slider(
                        value = sl,
                        onValueChange = { sl = it },
                        onValueChangeFinished = { vm.setSsim((sl * 100).roundToInt() / 100.0) },
                        valueRange = 0.90f..0.99f,
                        steps = 8,
                    )
                    PText(stringResource(R.string.ui_ssim_presets), style = MaterialTheme.typography.bodySmall)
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
                    SwitchRow(stringResource(R.string.ui_delete_the_folder_with_compressed), s.settings.deleteTempFolder, vm::setDeleteTemp)
                    SwitchRow(stringResource(R.string.ui_delete_original_photos_and_pdfs_af), s.settings.deleteOriginals, vm::setDeleteOriginals)

                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    PText(stringResource(R.string.ui_start_processing_by_timer), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.ui_one_time_launch_in_local_time_when),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when (timerSnapshot.phase) {
                        ProcessingTimerPhase.NONE -> PText(stringResource(R.string.ui_timer_not_assigned), style = MaterialTheme.typography.bodySmall)
                        ProcessingTimerPhase.SCHEDULED -> PText(
                            stringResource(
                                R.string.timer_scheduled,
                                timerSnapshot.scheduledAtMillis?.let { timerDateFormat.format(Date(it)) } ?: "—",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        ProcessingTimerPhase.COUNTDOWN -> {
                            val remaining = (((timerSnapshot.countdownEndsAtMillis ?: 0L) - System.currentTimeMillis() + 999L) / 1000L).coerceAtLeast(0L)
                            PText(stringResource(R.string.timer_countdown, remaining), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        POutlinedButton(
                            onClick = ::openProcessingTimePicker,
                            enabled = !running && s.output != null && s.archive != null,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                stringResource(
                                    if (timerSnapshot.phase == ProcessingTimerPhase.NONE) R.string.choose_time else R.string.change_time,
                                ),
                            )
                        }
                        if (timerSnapshot.phase != ProcessingTimerPhase.NONE) {
                            PButton(onClick = {
                                ScheduledProcessingAlarm.cancel(ctx)
                                timerSnapshot = ScheduledProcessingAlarm.snapshot(ctx)
                            }) { Text(stringResource(R.string.ui_cancel)) }
                        }
                    }
                    Text(
                        stringResource(
                            R.string.timer_permission_status,
                            stringResource(if (timerNotificationsAvailable) R.string.permission_allowed else R.string.permission_denied),
                            stringResource(if (exactAlarmAllowed) R.string.permission_allowed else R.string.permission_denied),
                            stringResource(if (fullScreenIntentAllowed) R.string.permission_allowed else R.string.permission_denied),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!timerNotificationsAvailable || !exactAlarmAllowed || !fullScreenIntentAllowed) {
                        POutlinedButton(onClick = ::requestTimerPermissions) {
                            Text(
                                stringResource(
                                    if (!fullScreenIntentAllowed) R.string.allow_lock_screen else R.string.request_missing_permissions,
                                ),
                            )
                        }
                    }
                    Text(
                        stringResource(R.string.ui_when_full_screen_access_is_allowed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(
                            if (s.settings.deleteOriginals) R.string.timer_originals_enabled
                            else R.string.timer_originals_disabled,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (s.settings.deleteOriginals) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(8.dp))
                    PText(stringResource(R.string.ui_theme), style = MaterialTheme.typography.titleSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ThemeMode.entries.forEach { mode ->
                            Row(
                                Modifier.clickable { vm.setTheme(mode) }.padding(end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = s.theme == mode, onClick = { vm.setTheme(mode) })
                                PText(
                                    stringResource(
                                        when (mode) {
                                            ThemeMode.LIGHT -> R.string.theme_light
                                            ThemeMode.DARK -> R.string.theme_dark
                                            ThemeMode.AMOLED -> R.string.theme_amoled
                                        },
                                    ),
                                )
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PText(stringResource(R.string.language_setting), Modifier.weight(1f))
                        POutlinedButton(onClick = { showLanguagePicker = true }) {
                            Text(languageDisplayName(savedLanguage))
                        }
                    }

                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    PText(stringResource(R.string.ui_send_by_mail_gmail), style = MaterialTheme.typography.titleSmall)
                    s.mail.recipients.forEach { email ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = email in s.mail.selected,
                                onCheckedChange = { vm.setRecipientSelected(email, it) },
                            )
                            PText(email, Modifier.weight(1f))
                            PButton(onClick = { vm.removeRecipient(email) }) { Text(stringResource(R.string.remove)) }
                        }
                    }
                    val validEmail = Patterns.EMAIL_ADDRESS.matcher(newEmail.trim()).matches()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newEmail,
                            onValueChange = { newEmail = it },
                            label = { Text(stringResource(R.string.ui_recipient_s_email)) },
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
                        value = subjectEdit ?: s.mail.subject,
                        onValueChange = { subjectEdit = it; vm.setSubject(it) },
                        label = { Text(stringResource(R.string.email_subject_hint)) },
                        singleLine = true,
                        colors = themedFieldColors(),
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    SwitchRow(stringResource(R.string.ui_open_gmail_after_archiving), s.mail.autoOpen, vm::setAutoMail)
                }
            }

            if (expanded) {
                Spacer(Modifier.height(8.dp))
                PText(stringResource(R.string.file_count, s.images.size, s.selected.size))
                val jpegCount = s.images.count { it.isJpeg }
                val pdfCount = s.images.count { it.isPdf }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    POutlinedButton(
                        onClick = { vm.selectCategory(pdf = false) },
                        enabled = !running && jpegCount > 0,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.only_jpeg, jpegCount), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    POutlinedButton(
                        onClick = { vm.selectCategory(pdf = true) },
                        enabled = !running && pdfCount > 0,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.only_pdf, pdfCount), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                Text(
                    stringResource(R.string.ui_the_jpeg_button_selects_jpg_jpeg_f),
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
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).size(84.dp).framedCircle(),
                    shape = androidx.compose.foundation.shape.CircleShape,
                ) { Text("📷", fontSize = 24.sp) }
                if (s.images.isEmpty()) {
                    Text(
                        stringResource(R.string.no_files),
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
                PText(stringResource(R.string.process_background), style = MaterialTheme.typography.bodySmall)
            }

            if (expanded) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val allSelected = s.images.isNotEmpty() && s.selected.size == s.images.size
                    POutlinedButton(onClick = { if (allSelected) vm.clearSelection() else vm.selectAll() }, enabled = !running) {
                        Text(stringResource(if (allSelected) R.string.deselect_all else R.string.select_all))
                    }
                    PFilledButton(
                        onClick = { if (s.settings.deleteOriginals) confirmDelete = true else vm.process() },
                        enabled = !running && s.selected.isNotEmpty() && s.output != null && s.archive != null,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.process_selected, s.selected.size)) }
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
                    Toast.makeText(ctx, ctx.getString(R.string.delete_file_failed, item.name), Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.ui_delete_source_files)) },
            text = { Text(stringResource(R.string.ui_once_the_archive_is_created_and_ve)) },
            confirmButton = { PButton(onClick = { confirmDelete = false; vm.process() }) { Text(stringResource(R.string.ui_continue)) } },
            dismissButton = { PButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }

    if (needsLanguageChoice || showLanguagePicker) {
        AlertDialog(
            onDismissRequest = {
                if (!needsLanguageChoice) showLanguagePicker = false
            },
            title = { Text(stringResource(R.string.choose_language)) },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                    supportedLanguages.forEach { (tag, displayNameRes) ->
                        TextButton(
                            onClick = {
                                scope.launch {
                                    store.setLanguage(tag)
                                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                                    showLanguagePicker = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(displayNameRes), modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = {},
        )
    }

    s.result?.let { r ->
        val canSend = r is ProcessResult.Success && r.shareUri != null
        AlertDialog(
            onDismissRequest = vm::dismissResult,
            title = { Text(stringResource(if (r is ProcessResult.Success) R.string.ui_done else R.string.error_title)) },
            text = { Text(resultText(ctx, r)) },
            confirmButton = { PButton(onClick = vm::dismissResult) { Text(stringResource(R.string.ok)) } },
            dismissButton = if (canSend) {
                { PButton(onClick = { vm.sendLast(ctx) }) { Text(stringResource(R.string.ui_send_to_gmail)) } }
            } else null,
        )
    }
}

private val supportedLanguages = listOf(
    "ru" to R.string.language_name_ru,
    "uk" to R.string.language_name_uk,
    "en" to R.string.language_name_en,
    "de" to R.string.language_name_de,
    "fr" to R.string.language_name_fr,
    "es" to R.string.language_name_es,
    "it" to R.string.language_name_it,
    "pt" to R.string.language_name_pt,
    "zh" to R.string.language_name_zh,
)

@Composable
private fun languageDisplayName(tag: String?): String =
    stringResource(supportedLanguages.firstOrNull { it.first == tag }?.second ?: R.string.language_name_en)

@Composable
private fun StatsScreen(history: List<HistoryEntry>, onBack: () -> Unit, onClear: () -> Unit) {
    var confirmClear by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    Column(Modifier.fillMaxSize().systemBarsPadding().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PButton(onClick = onBack) { Text(stringResource(R.string.back)) }
            Spacer(Modifier.weight(1f))
            PButton(onClick = { confirmClear = true }, enabled = history.isNotEmpty()) { Text(stringResource(R.string.clear)) }
        }
        PText(stringResource(R.string.ui_statistics), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(4.dp))
        val total = history.sumOf { it.sizeBytes }
        val opened = history.count { it.gmailOpenedAt != null }
        PText(stringResource(R.string.archive_stats, history.size, mb(total), opened))
        Spacer(Modifier.height(8.dp))

        if (history.isEmpty()) {
            PText(stringResource(R.string.ui_empty_for_now_entries_will_appear))
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(history, key = { it.id }) { e ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).framed().padding(8.dp)) {
                        Text("${fmt.format(Date(e.id))} · ${e.zipName}", style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.archive_size, mb(e.sizeBytes), e.files))
                        Text(stringResource(R.string.archive_recipient, e.to.joinToString().ifEmpty {
                            stringResource(R.string.recipient_not_specified)
                        }))
                        val sent = e.gmailOpenedAt
                        Text(
                            if (sent != null) {
                                stringResource(R.string.gmail_opened_at, fmt.format(Date(sent)))
                            } else stringResource(R.string.gmail_not_sent),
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
            title = { Text(stringResource(R.string.ui_clear_statistics)) },
            text = { Text(stringResource(R.string.ui_all_entries_will_be_deleted_the_ar)) },
            confirmButton = { PButton(onClick = { confirmClear = false; onClear() }) { Text(stringResource(R.string.ui_clear)) } },
            dismissButton = { PButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

private fun resultText(ctx: Context, r: ProcessResult): String = when (r) {
    is ProcessResult.Success -> buildString {
        appendLine(ctx.getString(R.string.stats_archive_name, r.zipName))
        appendLine(ctx.getString(R.string.stats_file_count, r.files))
        appendLine(ctx.getString(R.string.stats_size_change, mb(r.originalBytes), mb(r.zipSize)))
        if (r.deletedOriginals > 0) appendLine(ctx.getString(R.string.stats_deleted_originals, r.deletedOriginals))
        if (r.zipSize > 17L * 1048576) appendLine(ctx.getString(R.string.stats_gmail_limit_warning))
        r.warnings.forEach { appendLine("• $it") }
    }.trim()
    is ProcessResult.Failure -> r.reason
}

@Composable
private fun FolderRow(label: String, name: String?, onPick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            PText(label, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(2.dp))
            PText(name ?: stringResource(R.string.not_selected), style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        POutlinedButton(onClick = onPick) { Text(stringResource(R.string.choose_folder)) }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        PText(label, Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
