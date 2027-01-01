package com.persistor

import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.appcompat.app.AppCompatActivity
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import java.io.File

private const val MAX_PDF_SESSION_PAGES = 100
private const val MAX_PDF_SESSION_BYTES = 256L * 1024L * 1024L

private fun pdfPageFile(page: Any): File = when (page) {
    is PdfJpegPage -> page.file
    is PdfCcittPage -> page.file
    else -> error("Unsupported PDF page type: ${page.javaClass.name}")
}

internal data class A4ThumbnailBounds(val width: Dp, val height: Dp)

internal fun fitA4ThumbnailBounds(
    availableWidth: Dp,
    availableHeight: Dp,
    landscape: Boolean,
): A4ThumbnailBounds {
    val aspect = if (landscape) 297f / 210f else 210f / 297f
    val width = minOf(availableWidth.value.coerceAtLeast(0f), availableHeight.value.coerceAtLeast(0f) * aspect)
    return A4ThumbnailBounds(width.dp, (width / aspect).dp)
}

internal fun cleanPortraitThumbnailBounds(
    screenWidthDp: Dp,
    contentHeightDp: Dp,
    previewAspect: Float,
    controlBarHeight: Dp = CLEAN_CAMERA_CONTROL_BAR_HEIGHT,
    topAligned: Boolean = false,
    reservedWidth: Dp = 200.dp,
): A4ThumbnailBounds {
    val availableWidth = (screenWidthDp.value - reservedWidth.value).coerceAtLeast(0f)
    val viewportHeight = (contentHeightDp - controlBarHeight).value.coerceAtLeast(0f)
    val safeAspect = previewAspect.takeIf { it.isFinite() && it > 0f } ?: 0.75f
    val previewHeight = minOf(viewportHeight, screenWidthDp.value / safeAspect)
    // Видоискатель прижат к верху, значит всё свободное место под ним достаётся миниатюре.
    val freeHeight = (viewportHeight - previewHeight).coerceAtLeast(0f)
    val lowerBlackSpace = if (topAligned) freeHeight else freeHeight / 2f
    return fitA4ThumbnailBounds(availableWidth.dp, (lowerBlackSpace + controlBarHeight.value).dp, landscape = false)
}

internal fun landscapeCameraRailWidth(screenWidthDp: Dp): Dp {
    val preferred = minOf(360.dp, maxOf(280.dp, screenWidthDp * 0.38f))
    val maximumWhileKeepingViewfinder = (screenWidthDp - 180.dp).coerceAtLeast(0.dp)
    return minOf(preferred, maximumWhileKeepingViewfinder)
}

internal val CLEAN_CAMERA_CONTROL_BAR_HEIGHT = 176.dp
internal val CLEAN_CAMERA_SHUTTER_DIAMETER = 112.dp
internal val CLEAN_CAMERA_CONTROL_GAP = 12.dp
internal val CLEAN_ORIENTATION_LOCK_SIZE = 48.dp

/** Размер круглых кнопок вспышки и фиксации: раскладка увеличивает их, где есть место. */
private val LocalRoundButtonSize = androidx.compose.runtime.compositionLocalOf { CLEAN_ORIENTATION_LOCK_SIZE }
internal val CLEAN_SETTINGS_TOUCH_TARGET = 48.dp

internal enum class CleanLandscapeControlsMode { SINGLE_ROW, LOCK_AND_SHUTTER_ROW, VERTICAL_STACK }

internal data class CleanLandscapeControlsLayout(
    val mode: CleanLandscapeControlsMode,
    val controlsHeight: Dp,
)

internal fun cleanLandscapeControlsLayout(
    availableWidth: Dp,
    shutterDiameter: Dp = CLEAN_CAMERA_SHUTTER_DIAMETER,
): CleanLandscapeControlsLayout {
    val mode = when {
        availableWidth >= 272.dp -> CleanLandscapeControlsMode.SINGLE_ROW
        availableWidth >= shutterDiameter + CLEAN_ORIENTATION_LOCK_SIZE + CLEAN_CAMERA_CONTROL_GAP ->
            CleanLandscapeControlsMode.LOCK_AND_SHUTTER_ROW
        else -> CleanLandscapeControlsMode.VERTICAL_STACK
    }
    val controlsHeight = when (mode) {
        CleanLandscapeControlsMode.SINGLE_ROW -> maxOf(
            shutterDiameter,
            CLEAN_ORIENTATION_LOCK_SIZE,
            CLEAN_SETTINGS_TOUCH_TARGET,
        )
        CleanLandscapeControlsMode.LOCK_AND_SHUTTER_ROW ->
            maxOf(shutterDiameter, CLEAN_ORIENTATION_LOCK_SIZE) + CLEAN_CAMERA_CONTROL_GAP + CLEAN_SETTINGS_TOUCH_TARGET
        CleanLandscapeControlsMode.VERTICAL_STACK ->
            shutterDiameter + CLEAN_CAMERA_CONTROL_GAP + CLEAN_ORIENTATION_LOCK_SIZE +
                CLEAN_CAMERA_CONTROL_GAP + CLEAN_SETTINGS_TOUCH_TARGET
    }
    return CleanLandscapeControlsLayout(mode, controlsHeight)
}

internal fun cleanPortraitCompactShutterDiameter(controlBarWidth: Dp): Dp = when {
    controlBarWidth < 160.dp -> 56.dp
    controlBarWidth < 176.dp -> 72.dp
    else -> 80.dp
}

/**
 * Камера Persistor. Экран вращается вместе с телефоном по датчику положения,
 * независимо от системной настройки автоповорота (screenOrientation = fullSensor).
 * Угол по датчику используется ещё и для ориентации самого снимка.
 */
class CameraActivity : AppCompatActivity() {
    private val angle = mutableIntStateOf(0)
    private var listener: OrientationEventListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ProcessingService.ensureStarted(this, resetManualStop = true)
        listener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                angle.intValue = ((orientation + 45) / 90 * 90) % 360
            }
        }
        val store = FolderStore(applicationContext)
        setContent {
            val mode by store.theme.collectAsState(initial = ThemeMode.LIGHT)
            val monet by store.monet.collectAsState(initial = false)
            PersistorTheme(mode, monet) {
                // Раскладка камеры всегда слева направо; настройки внутри неё следуют языку.
                val appDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
                androidx.compose.runtime.CompositionLocalProvider(
                    LocalAppDirection provides appDirection,
                    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
                ) { CameraScreen(angle) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) ProcessingService.ensureStarted(this)
        listener?.enable()
    }

    override fun onPause() {
        listener?.disable()
        super.onPause()
    }
}

private fun displayRotation(activity: ComponentActivity): Int =
    if (Build.VERSION.SDK_INT >= 30) activity.display?.rotation ?: Surface.ROTATION_0
    else legacyRotation(activity)

@Suppress("DEPRECATION")
private fun legacyRotation(activity: ComponentActivity): Int =
    activity.windowManager.defaultDisplay.rotation

/**
 * Поворот и масштаб превью под текущее положение экрана (схема из примера Camera2Basic).
 * В портрете поправок не нужно, в альбомном положении изображение поворачивается матрицей.
 */
private fun applyPreviewTransform(tv: TextureView, plan: CameraPlan, rotation: Int) {
    val vw = tv.width.toFloat()
    val vh = tv.height.toFloat()
    if (vw == 0f || vh == 0f) return
    val m = Matrix()
    val viewRect = RectF(0f, 0f, vw, vh)
    val cx = viewRect.centerX()
    val cy = viewRect.centerY()
    when (rotation) {
        Surface.ROTATION_90, Surface.ROTATION_270 -> {
            val pw = plan.previewSize.width.toFloat()
            val ph = plan.previewSize.height.toFloat()
            val bufferRect = RectF(0f, 0f, ph, pw)
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            m.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(vh / ph, vw / pw)
            m.postScale(scale, scale, cx, cy)
            m.postRotate(90f * (rotation - 2), cx, cy)
        }
        Surface.ROTATION_180 -> m.postRotate(180f, cx, cy)
    }
    tv.setTransform(m)
}

private fun ratioLabel(w: Int, h: Int): String {
    fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    val g = gcd(w, h)
    val rw = w / g
    val rh = h / g
    return if (rw <= 20 && rh <= 20) "${rw}:${rh}" else "%.2f:1".format(w.toFloat() / h)
}

@Composable
fun CameraScreen(angleState: MutableIntState) {
    val ctx = LocalContext.current
    val activity = ctx as ComponentActivity
    val appCtx = ctx.applicationContext
    val scope = rememberCoroutineScope()

    val config = LocalConfiguration.current
    val landscape = config.screenWidthDp > config.screenHeightDp
    val cleanControlBarHeight = CLEAN_CAMERA_CONTROL_BAR_HEIGHT
    val cleanShutterDiameter = CLEAN_CAMERA_SHUTTER_DIAMETER
    val rotation = displayRotation(activity)
    var orientationLocked by remember { mutableStateOf(false) }
    var lockedCaptureAngle by remember { mutableIntStateOf(angleState.intValue) }

    fun lockCameraOrientation() {
        lockedCaptureAngle = angleState.intValue
        orientationLocked = true
        activity.requestedOrientation = requestedOrientationForRotation(rotation)
    }

    fun unlockCameraOrientation() {
        orientationLocked = false
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
    }

    LaunchedEffect(landscape, rotation, angleState.intValue) {
        if (!orientationLocked) {
            delay(2_000)
            // Lock whichever interface orientation has stabilized, including the initial portrait screen.
            autoLockRequestedOrientation(rotation, orientationLocked)?.let { requested ->
                lockedCaptureAngle = angleState.intValue
                orientationLocked = true
                activity.requestedOrientation = requested
            }
        }
    }

    val store = remember { FolderStore(appCtx) }
    val repo = remember { ImageRepository(appCtx) }
    val cameraJpgFolder by store.cameraJpgFolder.collectAsState(initial = null)
    val cameraPdfFolder by store.cameraPdfFolder.collectAsState(initial = null)
    val overlaySettings by store.cameraOverlay.collectAsState(initial = CameraOverlaySettings())
    val documentSettings by store.documentCapture.collectAsState(initial = DocumentCaptureSettings())
    val bwPdfResolution by store.bwPdfResolution.collectAsState(initial = BwPdfResolutionSettings())
    val cameraPhotoFormat by store.cameraPhotoFormat.collectAsState(initial = CompressionMethod.ANDROID)
    val captureMode by store.cameraOutputMode.collectAsState(initial = CameraOutputMode.PHOTO)
    val torch by store.cameraTorch.collectAsState(initial = false)
    val clean by store.cameraClean.collectAsState(initial = true)
    var cameraSettingsVisible by rememberSaveable { mutableStateOf(false) }
    val storedLensIdx by store.cameraLensIndex.collectAsState(initial = -1)
    val bwPdfMode = captureMode.isPdf
    val target: Uri? = if (captureMode.isPdf) cameraPdfFolder else cameraJpgFolder

    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasPermission = it }
    LaunchedEffect(Unit) { if (!hasPermission) permLauncher.launch(Manifest.permission.CAMERA) }

    var errorText by remember { mutableStateOf<String?>(null) }
    var savedCount by remember { mutableIntStateOf(0) }
    var lastSaved by remember { mutableStateOf<String?>(null) }
    val shots = remember { mutableStateListOf<ImageItem>() }
    var reviewIdx by remember { mutableStateOf<Int?>(null) }
    var showDiag by remember { mutableStateOf(false) }
    var showCameraLogs by remember { mutableStateOf(false) }
    var openCvAvailable by remember { mutableStateOf<Boolean?>(null) }
    var showResDialog by remember { mutableStateOf(false) }
    var showCustomDialog by remember { mutableStateOf(false) }
    var showOverlayDialog by remember { mutableStateOf(false) }
    var showCaptureModeMenu by remember { mutableStateOf(false) }
    var showPhotoFormatMenu by remember { mutableStateOf(false) }
    var showPdfSettings by remember { mutableStateOf(false) }
    var showDocumentProfileMenu by remember { mutableStateOf(false) }
    var showBwPdfProfileMenu by remember { mutableStateOf(false) }
    val pdfPages = remember { mutableStateListOf<Any>() }
    var multiPageLogFile by remember { mutableStateOf<File?>(null) }
    var isFinalizingPdf by remember { mutableStateOf(false) }
    var showExitPdfPrompt by remember { mutableStateOf(false) }
    var showDiscardPdfPrompt by remember { mutableStateOf(false) }
    val pdfSessionDir = remember {
        File(appCtx.cacheDir, "persistor-pdf-${System.nanoTime()}").apply { mkdirs() }
    }
    val latestTarget = rememberUpdatedState(target)
    LaunchedEffect(captureMode) {
        ProcessingState.updateCaptureMode(captureMode)
    }
    LaunchedEffect(pdfPages.size) {
        ProcessingState.updatePendingPdfPages(pdfPages.size)
    }
    LaunchedEffect(Unit) {
        openCvAvailable = withContext(Dispatchers.IO) { OpenCvRuntime.ensureLoaded() }
    }
    var overlayPreviewTime by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var lensMenu by remember { mutableStateOf(false) }
    var focusMark by remember { mutableStateOf<Offset?>(null) }
    var documentFrame by remember { mutableStateOf<DocumentFrame?>(null) }
    var frameResetToken by remember { mutableIntStateOf(0) }
    var autoDocumentProfile by remember { mutableStateOf(DocumentCaptureProfile.STANDARD) }
    var densityCandidateProfile by remember { mutableStateOf<DocumentCaptureProfile?>(null) }
    var densityCandidateFrames by remember { mutableIntStateOf(0) }
    var textEstimate by remember { mutableStateOf<DocumentTextEstimate?>(null) }
    val latestPdfSettings = rememberUpdatedState(
        PdfCaptureSettings(
            cleanupPaper = documentSettings.cleanupPaper,
            maxLongEdge = if (bwPdfResolution.autoResolution) {
                BwPdfResolutionProfile.fromDocumentProfile(autoDocumentProfile).maxLongEdge
            } else bwPdfResolution.profile.maxLongEdge,
        ),
    )

    LaunchedEffect(target) {
        reviewIdx = null
        shots.clear()
        val folder = target ?: return@LaunchedEffect
        val existing = repo.list(setOf(folder))
        if (target == folder) {
            val capturedWhileLoading = shots.toList()
            shots.clear()
            shots.addAll((capturedWhileLoading + existing).distinctBy { it.uri.toString() })
        }
    }

    val controller = remember {
        CameraController(
            appCtx,
            onError = { msg -> activity.runOnUiThread { errorText = msg } },
            onSaved = { name, uri ->
                activity.runOnUiThread {
                    savedCount++
                    ProcessingState.incrementJpeg()
                    lastSaved = name
                    errorText = null
                    documentFrame = null
                    frameResetToken++
                    repo.item(uri)?.let { item ->
                        shots.removeAll { it.uri == uri }
                        shots.add(0, item)
                    }
                }
            },
            onPdfBitmapCaptured = { bitmap, mode, captureLogFile, complete ->
                val folder = latestTarget.value
                val selectedSettings = latestPdfSettings.value
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    var temporaryPage: File? = null
                    var retainPage = false
                    var temporaryPdf: File? = null
                    try {
                        withContext(Dispatchers.Main.immediate) { }
                        val outputFolder = folder ?: error(tr(R.string.camera_pdf_folder_not_selected))
                        val extension = "g4"
                        val pageFile = File(pdfSessionDir, "page-${System.nanoTime()}.${extension}")
                        temporaryPage = pageFile
                        AppLogStore.append(captureLogFile, "INFO", tr(R.string.camera_log_pdf_page_encoding_started, extension))
                        val pageEncodingStartedAt = android.os.SystemClock.elapsedRealtime()
                        val page: Any = withContext(Dispatchers.IO) {
                            PdfPageEncoder.encodeBwPage(bitmap, selectedSettings, pageFile, captureLogFile)
                        }
                        AppLogStore.append(
                            captureLogFile,
                            "INFO",
                            tr(R.string.camera_log_pdf_page_encoded, pageFile.length(), android.os.SystemClock.elapsedRealtime() - pageEncodingStartedAt),
                        )
                        when (mode) {
                            CameraOutputMode.PDF_SINGLE_PAGE -> {
                                val outputPdf = File(pdfSessionDir, "single-${System.nanoTime()}.pdf")
                                temporaryPdf = outputPdf
                                AppLogStore.append(captureLogFile, "INFO", tr(R.string.camera_log_single_pdf_assembly_started))
                                val pdfWriteStartedAt = android.os.SystemClock.elapsedRealtime()
                                val saved = withContext(Dispatchers.IO) {
                                    PdfDocumentWriter.writeMixed(listOf(page), outputPdf)
                                    savePdfToTree(appCtx, outputFolder, outputPdf)
                                }
                                AppLogStore.append(
                                    captureLogFile,
                                    "INFO",
                                    tr(R.string.camera_log_pdf_saved, saved.first, outputPdf.length(), android.os.SystemClock.elapsedRealtime() - pdfWriteStartedAt),
                                )
                                repo.item(saved.second)?.let { item ->
                                    shots.removeAll { it.uri == item.uri }
                                    shots.add(0, item)
                                }
                                lastSaved = "PDF: ${saved.first}"
                                errorText = null
                                savedCount++
                                ProcessingState.incrementPdf()
                                documentFrame = null
                                frameResetToken++
                            }
                            CameraOutputMode.PDF_MULTI_PAGE -> {
                                val existingBytes = pdfPages.sumOf { pdfPageFile(it).length() }
                                require(pdfPages.size < MAX_PDF_SESSION_PAGES) {
                                    tr(R.string.camera_pdf_page_limit, MAX_PDF_SESSION_PAGES)
                                }
                                require(existingBytes + pdfPageFile(page).length() <= MAX_PDF_SESSION_BYTES) {
                                    tr(R.string.camera_pdf_size_limit)
                                }
                                pdfPages.add(page)
                                if (multiPageLogFile == null) multiPageLogFile = captureLogFile
                                AppLogStore.append(
                                    captureLogFile,
                                    "INFO",
                                    tr(R.string.camera_log_pdf_page_added, pdfPages.size),
                                )
                                retainPage = true
                                lastSaved = tr(R.string.camera_pdf_page_added, pdfPages.size)
                                errorText = null
                                documentFrame = null
                                frameResetToken++
                            }
                            CameraOutputMode.PHOTO -> error(tr(R.string.camera_error_invalid_pdf_mode))
                        }
                    } catch (failure: OutOfMemoryError) {
                        AppLogStore.append(captureLogFile, "ERROR", tr(R.string.camera_log_pdf_memory_encoding))
                        errorText = tr(R.string.camera_pdf_memory_encoding)
                    } catch (failure: Exception) {
                        AppLogStore.append(
                            captureLogFile,
                            "ERROR",
                            tr(R.string.camera_log_pdf_page_save_failed, failure.message ?: failure.javaClass.simpleName),
                        )
                        errorText = tr(R.string.camera_log_pdf_page_save_failed, failure.message ?: failure.javaClass.simpleName)
                    } finally {
                        if (!retainPage) temporaryPage?.delete()
                        temporaryPdf?.delete()
                        if (!bitmap.isRecycled) bitmap.recycle()
                        complete()
                    }
                }
            },
        )
    }
    val activeDocumentProfile = when {
        captureMode.isPdf -> DocumentCaptureProfile.PRINT
        documentSettings.autoResolution -> autoDocumentProfile
        else -> documentSettings.profile
    }
    val activeDocumentSettings = remember(documentSettings, activeDocumentProfile) {
        documentSettings.copy(profile = activeDocumentProfile)
    }
    SideEffect {
        controller.saveDir = target
        controller.overlaySettings = overlaySettings
        controller.documentSettings = activeDocumentSettings
        controller.pdfCaptureSettings = latestPdfSettings.value
        controller.documentFrame = documentFrame
        controller.photoFormat = cameraPhotoFormat
        controller.updateDeviceAngle(angleState.intValue)
        controller.outputMode = captureMode
    }
    DisposableEffect(Unit) {
        onDispose {
            orientationLocked = false
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            ProcessingState.updatePendingPdfPages(0)
            controller.release()
            pdfSessionDir.deleteRecursively()
        }
    }

    // Объективы: по умолчанию основной (около 23 мм)
    val lenses = remember { runCatching { controller.lenses() }.getOrDefault(emptyList()) }
    val cameraListIndices = remember(lenses) { lenses.indices.toSet() }
    val lensIdx = storedLensIdx.takeIf { it in cameraListIndices } ?: -1
    val mainIdx = remember(lenses) {
        lenses.indexOfFirst { (it.eq ?: 0.0) in 20.0..40.0 }.let { if (it < 0) 0 else it }
    }
    val lens = lenses.getOrNull(if (lensIdx < 0) mainIdx else lensIdx)

    // Разрешение: по умолчанию 1600×1200, если камера отдаёт такой размер напрямую
    val nativeSizes = remember(lens) {
        lens?.let { runCatching { controller.nativeSizes(it) }.getOrDefault(emptyList()) }.orEmpty()
    }
    val resRaw by store.cameraRes.collectAsState(initial = null)
    val preferredResolution: Resolution = remember(resRaw, nativeSizes) {
        Resolution.decode(resRaw)
            ?: if (nativeSizes.any { it.width == 1600 && it.height == 1200 }) Resolution.Native(1600, 1200)
            else Resolution.Custom(1600, 1200)
    }
    val resolution: Resolution = remember(
        preferredResolution,
        nativeSizes,
        documentSettings.enabled,
        documentSettings.cleanupPaper,
        activeDocumentProfile,
        bwPdfMode,
    ) {
        if (bwPdfMode) {
            maximumAvailableCaptureSize(nativeSizes.map { DocumentCaptureSize(it.width, it.height) })
                ?.let { Resolution.Native(it.width, it.height) }
                ?: preferredResolution
        } else if (!documentSettings.enabled) preferredResolution
        else activeDocumentProfile.selectCaptureSize(
            nativeSizes.map { DocumentCaptureSize(it.width, it.height) },
            paperCleanupEnabled = documentSettings.cleanupPaper,
        )?.let { Resolution.Native(it.width, it.height) } ?: preferredResolution
    }

    val planResult = remember(lens, resolution) { lens?.let { runCatching { controller.plan(it, resolution) } } }
    val plan = planResult?.getOrNull()
    val planError = planResult?.exceptionOrNull()?.message
    val previewDeviceAngle = if (orientationLocked) lockedCaptureAngle else angleState.intValue
    val documentViewportAspect = remember(plan, orientationLocked, lockedCaptureAngle, angleState.intValue, landscape) {
        when {
            plan == null -> null
            plan.resolution is Resolution.Custom -> plan.outputDimensionsForDeviceAngle(previewDeviceAngle)
                .let { (width, height) -> width.toFloat() / height }
            landscape -> 1f / plan.uprightAspect
            else -> plan.uprightAspect
        }
    }
    SideEffect { controller.documentViewportAspect = documentViewportAspect }

    LaunchedEffect(controller.cameraReady, torch) {
        if (controller.cameraReady) controller.setTorch(torch)
    }
    LaunchedEffect(clean) { controller.setClean(clean) }
    LaunchedEffect(overlaySettings.enabled, overlaySettings.showDateTime) {
        if (overlaySettings.enabled && overlaySettings.showDateTime) {
            while (true) {
                overlayPreviewTime = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    LaunchedEffect(focusMark) {
        if (focusMark != null) {
            delay(1200)
            focusMark = null
        }
    }

    // Превью и жизненный цикл камеры
    val tvRef = remember { mutableStateOf<TextureView?>(null) }
    val planHolder = rememberUpdatedState(plan)
    val rotationHolder = rememberUpdatedState(rotation)
    val currentFrame = rememberUpdatedState(documentFrame)
    LaunchedEffect(documentSettings.enabled, documentSettings.autoResolution, bwPdfResolution.autoResolution, bwPdfMode, hasPermission, plan) {
        densityCandidateProfile = null
        densityCandidateFrames = 0
        val autoDensityEnabled = if (bwPdfMode) bwPdfResolution.autoResolution else documentSettings.autoResolution
        if (!documentSettings.enabled || !autoDensityEnabled || !hasPermission || plan == null) {
            return@LaunchedEffect
        }
        while (true) {
            val textureView = tvRef.value
            val frame = currentFrame.value
            if (!controller.busy && frame != null && textureView?.isAvailable == true && textureView.width >= 64 && textureView.height >= 64) {
                val scale = minOf(1f, 480f / maxOf(textureView.width, textureView.height))
                val bitmap = runCatching {
                    textureView.getBitmap(
                        (textureView.width * scale).toInt().coerceAtLeast(64),
                        (textureView.height * scale).toInt().coerceAtLeast(64),
                    )
                }.getOrNull()
                if (bitmap != null) {
                    val estimate = try {
                        withContext(Dispatchers.Default) { DocumentTextDensityEstimator.estimate(bitmap, frame) }
                    } catch (_: Exception) {
                        null
                    } finally {
                        bitmap.recycle()
                    }
                    textEstimate = estimate
                    val suggested = estimate?.recommendedProfile
                    if (suggested == null) {
                        densityCandidateProfile = null
                        densityCandidateFrames = 0
                    } else if (suggested == densityCandidateProfile) {
                        densityCandidateFrames++
                        if (densityCandidateFrames >= 3 && suggested != autoDocumentProfile) {
                            autoDocumentProfile = suggested
                        }
                    } else {
                        densityCandidateProfile = suggested
                        densityCandidateFrames = 1
                    }
                }
            }
            delay(900)
        }
    }
    val openCamera = rememberUpdatedState<() -> Unit>({
        val tv = tvRef.value
        val st = tv?.surfaceTexture
        if (hasPermission && lens != null && plan != null && tv != null && tv.isAvailable && st != null) {
            controller.open(lens, plan, st)
        }
    })
    LaunchedEffect(lens, plan, hasPermission) {
        controller.close()
        openCamera.value()
    }
    // After lock/unlock ON_RESUME often arrives before SurfaceTexture is available again.
    // Retry a few times so preview does not stay frozen on a stale frame.
    DisposableEffect(Unit) {
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val resumeAttempts = ArrayList<Runnable>(4)
        fun cancelResumeAttempts() {
            resumeAttempts.forEach { mainHandler.removeCallbacks(it) }
            resumeAttempts.clear()
        }
        fun scheduleResumeAttempts() {
            cancelResumeAttempts()
            for (delayMs in longArrayOf(0L, 80L, 250L, 600L)) {
                val r = Runnable { openCamera.value() }
                resumeAttempts.add(r)
                mainHandler.postDelayed(r, delayMs)
            }
        }
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_PAUSE) {
                cancelResumeAttempts()
                controller.close()
            }
            if (e == Lifecycle.Event.ON_RESUME) {
                scheduleResumeAttempts()
            }
        }
        activity.lifecycle.addObserver(obs)
        onDispose {
            cancelResumeAttempts()
            activity.lifecycle.removeObserver(obs)
        }
    }

    BackHandler(enabled = showDiag) { showDiag = false }
    BackHandler(enabled = showCameraLogs) { showCameraLogs = false }
    BackHandler(enabled = reviewIdx != null) { reviewIdx = null }
    BackHandler(enabled = showExitPdfPrompt) { showExitPdfPrompt = false }
    BackHandler(enabled = showDiscardPdfPrompt) { showDiscardPdfPrompt = false }
    BackHandler(enabled = pdfPages.isNotEmpty() && reviewIdx == null && !showExitPdfPrompt && !showDiscardPdfPrompt && !isFinalizingPdf) {
        if (controller.busy) errorText = tr(R.string.camera_wait_page_processing)
        else showExitPdfPrompt = true
    }
    BackHandler(enabled = controller.busy || isFinalizingPdf) {
        errorText = tr(R.string.camera_wait_capture_processing)
    }

    if (showDiag) {
        DiagScreen(onBack = { showDiag = false })
        return
    }
    if (showCameraLogs) {
        AppLogScreen(AppLogType.CAMERA) { showCameraLogs = false }
        return
    }

    fun discardPdfSession() {
        AppLogStore.append(multiPageLogFile, "WARN", tr(R.string.camera_log_pdf_draft_discarded, pdfPages.size))
        pdfPages.forEach { pdfPageFile(it).delete() }
        pdfPages.clear()
        multiPageLogFile = null
        if (lastSaved?.startsWith(tr(R.string.camera_pdf_page_added_prefix)) == true) lastSaved = null
        showExitPdfPrompt = false
        showDiscardPdfPrompt = false
    }

    fun finishPdfSession(exitAfterSave: Boolean = false) {
        if (pdfPages.isEmpty() || isFinalizingPdf) return
        val outputFolder = target
        if (outputFolder == null) {
            errorText = tr(R.string.x_pick_pdf_folder)
            return
        }
        val pagesToWrite = pdfPages.toList()
        val sessionLogFile = multiPageLogFile
        AppLogStore.append(sessionLogFile, "INFO", tr(R.string.camera_log_multipage_assembly_started, pagesToWrite.size))
        val temporaryPdf = File(pdfSessionDir, "multipage-${System.nanoTime()}.pdf")
        val pdfWriteStartedAt = android.os.SystemClock.elapsedRealtime()
        isFinalizingPdf = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    PdfDocumentWriter.writeMixed(pagesToWrite, temporaryPdf)
                    savePdfToTree(appCtx, outputFolder, temporaryPdf)
                }
                AppLogStore.append(
                    sessionLogFile,
                    "INFO",
                    tr(R.string.camera_log_multipage_pdf_saved, saved.first, temporaryPdf.length(), android.os.SystemClock.elapsedRealtime() - pdfWriteStartedAt),
                )
                repo.item(saved.second)?.let { item ->
                    shots.removeAll { it.uri == item.uri }
                    shots.add(0, item)
                }
                lastSaved = "PDF: ${saved.first}"
                errorText = null
                savedCount++
                ProcessingState.incrementPdf()
                pagesToWrite.forEach { pdfPageFile(it).delete() }
                pdfPages.clear()
                multiPageLogFile = null
                showExitPdfPrompt = false
                if (exitAfterSave) activity.finish()
            } catch (failure: OutOfMemoryError) {
                AppLogStore.append(sessionLogFile, "ERROR", tr(R.string.camera_log_pdf_memory_assembly))
                errorText = tr(R.string.camera_pdf_build_memory)
            } catch (failure: Exception) {
                AppLogStore.append(
                    sessionLogFile,
                    "ERROR",
                    tr(R.string.camera_log_multipage_pdf_save_failed, failure.message ?: failure.javaClass.simpleName),
                )
                errorText = tr(R.string.camera_pdf_save_failed, failure.message ?: failure.javaClass.simpleName)
            } finally {
                temporaryPdf.delete()
                isFinalizingPdf = false
            }
        }
    }

    val pdfSessionLimitReached = captureMode == CameraOutputMode.PDF_MULTI_PAGE &&
        (pdfPages.size >= MAX_PDF_SESSION_PAGES || pdfPages.sumOf { pdfPageFile(it).length() } >= MAX_PDF_SESSION_BYTES)
    val ready = target != null && plan != null && hasPermission && controller.cameraReady &&
        !controller.busy && !isFinalizingPdf && !pdfSessionLimitReached

    // ---- Элементы управления ----
    val closeBtn: @Composable () -> Unit = {
        PButton(
            onClick = { if (pdfPages.isNotEmpty()) showExitPdfPrompt = true else activity.finish() },
            enabled = !controller.busy && !isFinalizingPdf,
        ) { Text("✕ " + tr(R.string.close), color = Color.White) }
    }
    val captureModeBtn: @Composable () -> Unit = {
        Box {
            PButton(onClick = { showCaptureModeMenu = true }, enabled = !controller.busy && !isFinalizingPdf) {
                Text(tr(R.string.camera_mode_label, captureMode.title), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = showCaptureModeMenu, onDismissRequest = { showCaptureModeMenu = false }) {
                CameraOutputMode.entries.forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(mode.title) },
                        enabled = (pdfPages.isEmpty() && !isFinalizingPdf) || mode == captureMode,
                        onClick = {
                            scope.launch { store.setCameraOutputMode(mode) }
                            showCaptureModeMenu = false
                        },
                    )
                }
            }
        }
    }
    val documentControls: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                PButton(
                    onClick = { scope.launch { store.setDocumentScanEnabled(!documentSettings.enabled) } },
                    enabled = !controller.busy && !isFinalizingPdf,
                ) {
                    Text(if (documentSettings.enabled) tr(R.string.camera_scan_enabled) else tr(R.string.camera_scan_disabled), color = Color.White)
                }
                if (documentSettings.enabled && !documentSettings.autoResolution && !bwPdfMode) {
                    Box {
                        PButton(onClick = { showDocumentProfileMenu = true }) {
                            Text(tr(R.string.camera_profile_label, documentSettings.profile.title.substringBefore("·").trim()), color = Color.White)
                        }
                        DropdownMenu(
                            expanded = showDocumentProfileMenu,
                            onDismissRequest = { showDocumentProfileMenu = false },
                        ) {
                            DocumentCaptureProfile.entries.forEach { profile ->
                                DropdownMenuItem(
                                    text = { Text(profile.title) },
                                    onClick = {
                                        scope.launch { store.setDocumentCaptureProfile(profile) }
                                        showDocumentProfileMenu = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (bwPdfMode) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = bwPdfResolution.autoResolution,
                        enabled = !controller.busy && !isFinalizingPdf && (captureMode != CameraOutputMode.PDF_MULTI_PAGE || pdfPages.isEmpty()),
                        onCheckedChange = { enabled ->
                            densityCandidateProfile = null
                            densityCandidateFrames = 0
                            if (enabled) autoDocumentProfile = DocumentCaptureProfile.STANDARD
                            scope.launch { store.setBwPdfAutoResolution(enabled) }
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                    PText(tr(R.string.x_bw_auto), color = Color.White)
                }
                if (!bwPdfResolution.autoResolution) {
                    Box {
                        PButton(
                            onClick = { showBwPdfProfileMenu = true },
                            enabled = !controller.busy && !isFinalizingPdf && (captureMode != CameraOutputMode.PDF_MULTI_PAGE || pdfPages.isEmpty()),
                        ) {
                            Text(tr(R.string.x_resolution, bwPdfResolution.profile.title, bwPdfResolution.profile.maxLongEdge), color = Color.White)
                        }
                        DropdownMenu(expanded = showBwPdfProfileMenu, onDismissRequest = { showBwPdfProfileMenu = false }) {
                            BwPdfResolutionProfile.entries.forEach { selected ->
                                DropdownMenuItem(
                                    text = { Text("${selected.title} · ${selected.maxLongEdge} px") },
                                    onClick = {
                                        scope.launch { store.setBwPdfResolutionProfile(selected) }
                                        showBwPdfProfileMenu = false
                                    },
                                )
                            }
                        }
                    }
                }
            } else if (documentSettings.enabled) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = documentSettings.autoResolution,
                        onCheckedChange = { enabled ->
                            densityCandidateProfile = null
                            densityCandidateFrames = 0
                            if (enabled) autoDocumentProfile = DocumentCaptureProfile.STANDARD
                            scope.launch { store.setDocumentAutoResolution(enabled) }
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                    PText(tr(R.string.ui_automatic_resolution_selection), color = Color.White)
                }
            }
            if (documentSettings.enabled) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = documentSettings.cleanupPaper,
                        onCheckedChange = { enabled -> scope.launch { store.setPaperCleanup(enabled) } },
                    )
                    Spacer(Modifier.width(6.dp))
                    PText(tr(R.string.ui_cleaning_paper_background), color = Color.White)
                }
            }
        }
    }
    val photoFormatBtn: @Composable () -> Unit = {
        if (captureMode == CameraOutputMode.PHOTO) {
            Box {
                PButton(onClick = { showPhotoFormatMenu = true }, enabled = !controller.busy && !isFinalizingPdf) {
                    Text(tr(R.string.camera_format_label, cameraPhotoFormat.label), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(expanded = showPhotoFormatMenu, onDismissRequest = { showPhotoFormatMenu = false }) {
                    CompressionMethod.entries.forEach { format ->
                        val supported = when (format) {
                            CompressionMethod.HEIF -> Build.VERSION.SDK_INT >= 29
                            CompressionMethod.AVIF -> Build.VERSION.SDK_INT >= 34
                            else -> true
                        }
                        DropdownMenuItem(
                            text = { Text(format.label + if (supported) "" else " · " + tr(R.string.camera_android_version_required)) },
                            enabled = supported,
                            onClick = {
                                scope.launch { store.setCameraPhotoFormat(format) }
                                showPhotoFormatMenu = false
                            },
                        )
                    }
                }
            }
        }
    }
    val pdfSettingsBtn: @Composable () -> Unit = {
        if (captureMode.isPdf) {
            PButton(
                onClick = { showPdfSettings = true },
                enabled = !isFinalizingPdf && (captureMode != CameraOutputMode.PDF_MULTI_PAGE || pdfPages.isEmpty()),
            ) { Text(tr(R.string.camera_pdf_g4), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
    val pdfSessionControls: @Composable () -> Unit = {
        if (captureMode == CameraOutputMode.PDF_MULTI_PAGE) {
            PText(tr(R.string.camera_pdf_page_count, pdfPages.size), color = Color.White, style = MaterialTheme.typography.bodySmall)
            if (pdfSessionLimitReached) {
                PText(tr(R.string.ui_pdf_session_limit_reached_complete), color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PButton(onClick = { finishPdfSession() }, enabled = pdfPages.isNotEmpty() && !isFinalizingPdf && !controller.busy) {
                    Text(if (isFinalizingPdf) tr(R.string.camera_pdf_finalizing) else tr(R.string.camera_pdf_finish), color = Color.White)
                }
                PButton(onClick = { showDiscardPdfPrompt = true }, enabled = pdfPages.isNotEmpty() && !isFinalizingPdf && !controller.busy) {
                    Text(tr(R.string.ui_reset), color = Color(0xFFFF8A80))
                }
            }
        }
    }
    val diagBtn: @Composable () -> Unit = {
        PButton(onClick = { showDiag = true }) { Text(tr(R.string.ui_diagnostics), color = Color.White) }
    }
    val cameraLogsBtn: @Composable () -> Unit = {
        PButton(onClick = { showCameraLogs = true }) { Text(tr(R.string.camera_logs), color = Color.White) }
    }
    val settingsVisibilityBtn: @Composable () -> Unit = {
        PButton(
            onClick = { cameraSettingsVisible = !cameraSettingsVisible },
            modifier = Modifier.semantics {
                contentDescription = if (cameraSettingsVisible) tr(R.string.camera_hide_settings) else tr(R.string.camera_show_settings)
            },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                if (cameraSettingsVisible) tr(R.string.x_hide) else tr(R.string.settings),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
    }
    val overlayBtn: @Composable () -> Unit = {
        PButton(onClick = { showOverlayDialog = true }) {
            Text(if (overlaySettings.enabled) tr(R.string.camera_stamp_enabled) else tr(R.string.camera_stamp_disabled), color = Color.White)
        }
    }
    val lensBtn: @Composable () -> Unit = {
        Box {
            PButton(onClick = { lensMenu = true }) {
                Text(lens?.label ?: tr(R.string.x_no_cameras), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = lensMenu, onDismissRequest = { lensMenu = false }) {
                lenses.forEachIndexed { i, l ->
                    DropdownMenuItem(
                        text = { Text(l.label) },
                        onClick = {
                            scope.launch { store.setCameraLensIndex(i) }
                            lensMenu = false
                        },
                    )
                }
            }
        }
    }
    // Круглая кнопка вспышки на главном экране камеры, того же размера, что и фиксация ориентации.
    val flashBtn: @Composable () -> Unit = {
        if (plan?.flashAvailable == true) {
            Surface(
                onClick = { scope.launch { store.setCameraTorch(!torch) } },
                modifier = Modifier.size(LocalRoundButtonSize.current).framedCircle().semantics {
                    contentDescription = if (torch) tr(R.string.camera_flash_enabled) else tr(R.string.camera_flash_disabled)
                },
                shape = CircleShape,
                color = if (torch) Color(0xFFFFD54F) else Color(0xFF424242),
                contentColor = if (torch) Color.Black else Color.White,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.Icon(
                        androidx.compose.ui.res.painterResource(if (torch) R.drawable.ic_flash_on else R.drawable.ic_flash_off),
                        contentDescription = null,
                        modifier = Modifier.size(LocalRoundButtonSize.current / 2),
                    )
                }
            }
        }
    }
    val focusBtn: @Composable () -> Unit = {
        if (controller.manualFocus) {
            PButton(onClick = { controller.resetFocus() }) { Text(tr(R.string.ui_focus_manual), color = Color(0xFFFFD54F)) }
        }
    }
    val cleanSw: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = clean, onCheckedChange = { enabled ->
                scope.launch { store.setCameraClean(enabled) }
            })
            Spacer(Modifier.width(6.dp))
            PText(tr(R.string.ui_camera_quality), color = Color.White)
        }
    }
    val infoTexts: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (plan != null && !documentSettings.enabled) {
                val (width, height) = plan.outputDimensionsForDeviceAngle(angleState.intValue)
                val mp = width.toLong() * height / 1_000_000.0
                val crop = if (plan.cropAspect != null) tr(R.string.camera_crop_label) else ""
                PText(
                    if (bwPdfMode) {
                        tr(R.string.camera_bw_photo_size, width, height, "%.1f".format(mp), crop)
                    } else {
                        tr(R.string.camera_photo_size, width, height, "%.1f".format(mp), crop)
                    },
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = if (bwPdfMode) Modifier else Modifier.clickable { showResDialog = true },
                )
            }
            if (documentSettings.enabled) {
                val profile = activeDocumentProfile
                val captureSize = plan?.captureSize?.let { "${it.width}×${it.height}" } ?: "—"
                val targetLongEdge = when {
                    captureMode.isPdf -> latestPdfSettings.value.maxLongEdge
                    else -> profile.maxLongEdge
                }
                PText(
                    tr(R.string.camera_document_output, captureSize, targetLongEdge, if (captureMode.isPdf) tr(R.string.camera_pdf_page) else tr(R.string.camera_max_file_size, profile.maxBytes / 1024)),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                )
                PText(
                    when {
                        captureMode.isPdf -> if (bwPdfResolution.autoResolution) {
                            tr(R.string.x_bw_auto_line, BwPdfResolutionProfile.fromDocumentProfile(autoDocumentProfile).title, targetLongEdge)
                        } else {
                            tr(R.string.x_bw_line, bwPdfResolution.profile.title, targetLongEdge)
                        }
                        documentSettings.autoResolution -> {
                            textEstimate?.let { tr(R.string.camera_auto_profile_estimate, profile.title.substringBefore("·").trim(), "%.1f".format(it.medianGlyphHeightPx)) }
                                ?: tr(R.string.camera_auto_profile_default)
                        }
                        else -> tr(R.string.camera_profile_label, profile.title)
                    },
                    color = if (documentSettings.autoResolution && !bwPdfMode) Color(0xFF9CCC65) else Color.LightGray,
                    style = MaterialTheme.typography.bodySmall,
                )
                PText(
                    tr(R.string.ui_inside_the_frame_is_a_document_the),
                    color = Color.LightGray,
                    style = MaterialTheme.typography.bodySmall,
                )
                controller.documentStatus?.let {
                    PText(it, color = Color(0xFFFFD180), style = MaterialTheme.typography.bodySmall)
                }
            }
            PText(
                if (target != null) {
                    tr(if (captureMode.isPdf) R.string.camera_pdf_folder_label else R.string.camera_photo_folder_label, repo.folderName(target))
                } else tr(if (captureMode.isPdf) R.string.camera_pdf_folder_not_selected else R.string.camera_photo_folder_not_selected),
                color = Color.LightGray,
                style = MaterialTheme.typography.bodySmall,
            )
            PText(
                "OpenCV: ${openCvAvailable?.toString() ?: "…"}",
                color = Color.LightGray,
                style = MaterialTheme.typography.bodySmall,
            )
            lastSaved?.let {
                PText(tr(R.string.camera_saved_count, it, savedCount), color = Color(0xFF9CCC65), style = MaterialTheme.typography.bodySmall)
            }
            errorText?.let { PText(it, color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall) }
        }
    }
    val shutterButton: @Composable (Dp) -> Unit = { diameter ->
        Box(
            Modifier.size(diameter).clip(CircleShape)
                .background(if (ready) Color.White else Color.Gray)
                .framedCircle()
                .clickable(enabled = ready) {
                    controller.takePicture(
                        deviceAngle = angleState.intValue,
                        lockedAngle = lockedCaptureAngle.takeIf { orientationLocked },
                        onLockConsumed = {
                            activity.runOnUiThread {
                                if (orientationLocked) unlockCameraOrientation()
                            }
                        },
                    )
                }
        )
    }
    val shutter: @Composable () -> Unit = { shutterButton(104.dp) }
    val orientationLockBtn: @Composable () -> Unit = {
        Surface(
            onClick = { if (orientationLocked) unlockCameraOrientation() else lockCameraOrientation() },
            enabled = !controller.busy && !isFinalizingPdf,
            modifier = Modifier.size(LocalRoundButtonSize.current).semantics {
                contentDescription = if (orientationLocked) tr(R.string.camera_orientation_lock_enabled) else tr(R.string.camera_orientation_lock_disabled)
            },
            shape = CircleShape,
            color = if (orientationLocked) Color(0xFF2E7D32) else Color(0xFFEF6C00),
            contentColor = Color.White,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(tr(if (orientationLocked) R.string.camera_on else R.string.camera_off),
                    style = if (LocalRoundButtonSize.current > 56.dp) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
    val thumb: @Composable (Dp, Dp) -> Unit = { thumbnailWidth, thumbnailHeight ->
        val last = shots.firstOrNull()
        Box(
            Modifier.size(width = thumbnailWidth, height = thumbnailHeight).clip(RoundedCornerShape(8.dp)).background(Color.DarkGray)
                .framed(RoundedCornerShape(8.dp))
                .clickable(enabled = last != null) { reviewIdx = 0 }
        ) {
            if (last != null) {
                FileThumbnail(
                    item = last,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    val cleanBottomBar: @Composable (A4ThumbnailBounds) -> Unit = { thumbnailBounds ->
        // Высокая колонка помещается, когда под видоискателем хватает места на четыре кнопки.
        val tallColumn = thumbnailBounds.height >= 280.dp
        val overlayHeight = if (shots.isNotEmpty() || tallColumn) {
            maxOf(cleanControlBarHeight, thumbnailBounds.height)
        } else cleanControlBarHeight
        BoxWithConstraints(Modifier.fillMaxWidth().height(overlayHeight)) {
            val controlBarWidth = maxWidth
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(cleanControlBarHeight)
                    .background(Color.Black.copy(alpha = 0.62f)),
            )
            if (shots.isNotEmpty()) {
                Box(Modifier.align(Alignment.BottomStart).padding(start = if (controlBarWidth < 240.dp) 4.dp else 16.dp)) {
                    val compactThumbnailWidth = if (controlBarWidth < 240.dp) minOf(48.dp, thumbnailBounds.width) else thumbnailBounds.width
                    val compactThumbnailHeight = if (controlBarWidth < 240.dp) compactThumbnailWidth * (297f / 210f) else thumbnailBounds.height
                    thumb(compactThumbnailWidth, compactThumbnailHeight)
                }
            }
            if (controlBarWidth < 240.dp) {
                val compactSettingsButton: @Composable () -> Unit = {
                    PButton(
                        onClick = { cameraSettingsVisible = !cameraSettingsVisible },
                        modifier = Modifier.size(48.dp).semantics {
                            contentDescription = if (cameraSettingsVisible) tr(R.string.camera_hide_settings) else tr(R.string.camera_show_settings)
                        },
                        contentPadding = PaddingValues(0.dp),
                    ) { Text("⚙", color = Color.White, style = MaterialTheme.typography.titleMedium) }
                }
                Column(
                    Modifier.align(Alignment.BottomEnd).height(cleanControlBarHeight).padding(end = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP, Alignment.CenterVertically),
                ) {
                    if (controlBarWidth < 160.dp) compactSettingsButton() else settingsVisibilityBtn()
                    shutterButton(cleanPortraitCompactShutterDiameter(controlBarWidth))
                }
            } else if (tallColumn) {
                // Колонка между краем превью и краем экрана: «Настройки» у видоискателя, спуск внизу.
                Column(
                    Modifier.align(Alignment.BottomEnd)
                        .width((controlBarWidth - 16.dp - thumbnailBounds.width).coerceAtLeast(cleanShutterDiameter))
                        .height(thumbnailBounds.height),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    settingsVisibilityBtn()
                    shutterButton(cleanShutterDiameter)
                    val columnWidth = controlBarWidth - 16.dp - thumbnailBounds.width
                    androidx.compose.runtime.CompositionLocalProvider(
                        LocalRoundButtonSize provides ((columnWidth - 24.dp) / 2).coerceIn(CLEAN_ORIENTATION_LOCK_SIZE, 72.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            flashBtn()
                            orientationLockBtn()
                        }
                    }
                }
            } else {
                // Низкий экран. Две строки с общими колонками: вспышка на одной линии с «Настройки».
                Column(
                    Modifier.align(Alignment.BottomEnd).height(cleanControlBarHeight).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP, Alignment.Bottom),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(CLEAN_ORIENTATION_LOCK_SIZE), contentAlignment = Alignment.Center) { flashBtn() }
                        Spacer(Modifier.width(16.dp))
                        Box(Modifier.width(cleanShutterDiameter), contentAlignment = Alignment.Center) { settingsVisibilityBtn() }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(width = CLEAN_ORIENTATION_LOCK_SIZE, height = cleanShutterDiameter),
                            contentAlignment = Alignment.Center,
                        ) { orientationLockBtn() }
                        Spacer(Modifier.width(16.dp))
                        shutterButton(cleanShutterDiameter)
                    }
                }
            }
        }
    }

    // ---- Превью: всегда в одном месте дерева, поэтому при повороте не пересоздаётся ----
    val preview: @Composable () -> Unit = {
        when {
            !hasPermission -> Text(tr(R.string.ui_camera_permission_required), color = Color.White)
            plan == null -> Text(planError ?: tr(R.string.camera_no_cameras), color = Color.White)
            else -> {
                val previewDeviceAngle = lockedCaptureAngle.takeIf { orientationLocked } ?: angleState.intValue
                val outputDimensions = plan.outputDimensionsForDeviceAngle(previewDeviceAngle)
                val previewCropAspect = if (plan.resolution is Resolution.Custom) {
                    outputDimensions.first.toFloat() / outputDimensions.second
                } else {
                    plan.cropAspect
                }
                val aspect = if (plan.resolution is Resolution.Custom) previewCropAspect!!
                    else if (landscape) 1f / plan.uprightAspect else plan.uprightAspect
                BoxWithConstraints(Modifier.aspectRatio(aspect)) {
                    val previewWidthPx = with(LocalDensity.current) { maxWidth.toPx().coerceAtLeast(1f) }
                    val previewHeightPx = with(LocalDensity.current) { maxHeight.toPx().coerceAtLeast(1f) }
                    val currentFrameState = rememberUpdatedState(documentFrame)
                    var previousFrameViewportAspect by remember { mutableFloatStateOf(0f) }
                    LaunchedEffect(documentSettings.enabled, previewWidthPx, previewHeightPx, frameResetToken) {
                        if (!documentSettings.enabled) return@LaunchedEffect
                        val newAspect = previewWidthPx / previewHeightPx
                        val previousAspect = previousFrameViewportAspect
                        val existing = documentFrame
                        documentFrame = when {
                            existing == null -> defaultDocumentFrame(previewWidthPx.roundToInt(), previewHeightPx.roundToInt())
                            previousAspect > 0f && abs(previousAspect - newAspect) > 0.01f -> {
                                reflowDocumentFrameForViewport(existing, previousAspect, newAspect)
                            }
                            else -> existing
                        }
                        previousFrameViewportAspect = newAspect
                    }
                    AndroidView(
                        factory = { c ->
                            TextureView(c).apply {
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                        planHolder.value?.let { applyPreviewTransform(this@apply, it, rotationHolder.value) }
                                        openCamera.value()
                                    }

                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                        planHolder.value?.let { applyPreviewTransform(this@apply, it, rotationHolder.value) }
                                    }

                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        controller.closeIfTexture(st)
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                }
                                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                                    planHolder.value?.let { applyPreviewTransform(v as TextureView, it, rotationHolder.value) }
                                }
                                tvRef.value = this
                            }
                        },
                        update = { tv -> applyPreviewTransform(tv, plan, rotation) },
                        modifier = Modifier.fillMaxSize(),
                    )
                    // Поверх: рамка обрезки (для своего размера), маркер фокуса, нажатие = фокус
                    Canvas(
                        Modifier.fillMaxSize().pointerInput(Unit) {
                            detectTapGestures { off ->
                                focusMark = off
                                controller.focusAt(off.x / size.width, off.y / size.height, rotationHolder.value)
                            }
                        }
                    ) {
                        val ca = previewCropAspect
                        if (ca != null) {
                            val w = size.width
                            val h = size.height
                            val rw: Float
                            val rh: Float
                            if (ca > w / h) { rw = w; rh = w / ca } else { rh = h; rw = h * ca }
                            val left = (w - rw) / 2f
                            val top = (h - rh) / 2f
                            val dim = Color.Black.copy(alpha = 0.55f)
                            drawRect(dim, Offset(0f, 0f), Size(w, top))
                            drawRect(dim, Offset(0f, top + rh), Size(w, h - top - rh))
                            drawRect(dim, Offset(0f, top), Size(left, rh))
                            drawRect(dim, Offset(left + rw, top), Size(w - left - rw, rh))
                            drawRect(Color.White.copy(alpha = 0.8f), Offset(left, top), Size(rw, rh), style = Stroke(2.dp.toPx()))
                        }
                        if (documentSettings.enabled) {
                            documentFrame?.let { frame ->
                                val left = frame.left * size.width
                                val top = frame.top * size.height
                                val right = frame.right * size.width
                                val bottom = frame.bottom * size.height
                                val dim = Color.Black.copy(alpha = 0.32f)
                                drawRect(dim, Offset.Zero, Size(size.width, top))
                                drawRect(dim, Offset(0f, bottom), Size(size.width, size.height - bottom))
                                drawRect(dim, Offset(0f, top), Size(left, bottom - top))
                                drawRect(dim, Offset(right, top), Size(size.width - right, bottom - top))
                                drawRect(
                                    Color(0xFF76FF03),
                                    Offset(left, top),
                                    Size(right - left, bottom - top),
                                    style = Stroke(1.25.dp.toPx()),
                                )
                            }
                        }
                        focusMark?.let {
                            drawCircle(Color(0xFFFFD54F), radius = 36.dp.toPx(), center = it, style = Stroke(3.dp.toPx()))
                        }
                    }
                    if (documentSettings.enabled) {
                        documentFrame?.let { frame ->
                            Box(
                                Modifier.offset(
                                    x = maxWidth * frame.right - 24.dp,
                                    y = maxHeight * frame.bottom - 24.dp,
                                ).size(48.dp)
                                    .pointerInput(previewWidthPx, previewHeightPx) {
                                        detectDragGestures { change, amount ->
                                            change.consume()
                                            val current = currentFrameState.value ?: return@detectDragGestures
                                            documentFrame = resizeDocumentFrameFromLowerRight(
                                                current,
                                                current.right + amount.x / previewWidthPx,
                                                current.bottom + amount.y / previewHeightPx,
                                            )
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(Modifier.size(10.dp).background(Color(0xFF76FF03), CircleShape))
                            }
                            Box(
                                Modifier.offset(
                                    x = maxWidth * frame.centerX - 24.dp,
                                    y = maxHeight * frame.bottom - 24.dp,
                                ).size(48.dp)
                                    .pointerInput(previewHeightPx) {
                                        detectDragGestures { change, amount ->
                                            change.consume()
                                            val current = currentFrameState.value ?: return@detectDragGestures
                                            documentFrame = dragDocumentFrameBottom(
                                                current,
                                                current.bottom + amount.y / previewHeightPx,
                                            )
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(Modifier.width(24.dp).height(4.dp).background(Color(0xFF76FF03), RoundedCornerShape(2.dp)))
                            }
                        }
                    }
                    if (overlaySettings.enabled) {
                        val stampLines = CameraOverlayRenderer.lines(overlaySettings, overlayPreviewTime)
                        if (stampLines.isNotEmpty()) {
                            val ca = previewCropAspect
                            val viewAspect = maxWidth.value / maxHeight.value
                            val cropWidth = if (ca == null || ca > viewAspect) maxWidth else maxHeight * ca
                            val cropHeight = if (ca == null || ca <= viewAspect) maxHeight else maxWidth / ca
                            Box(
                                Modifier.offset((maxWidth - cropWidth) / 2, (maxHeight - cropHeight) / 2)
                                    .size(cropWidth, cropHeight),
                                contentAlignment = overlaySettings.position.previewAlignment(),
                            ) {
                                val stampFontSize = overlaySettings.fontSizeSp.sp
                                val stampLineHeight = (overlaySettings.fontSizeSp * 1.2f).sp
                                val outlineWidth = with(LocalDensity.current) {
                                    CameraOverlayRenderer.outlineStrokeWidth(stampFontSize.toPx())
                                }
                                Column(
                                    Modifier.padding(8.dp).widthIn(max = (cropWidth - 16.dp).coerceAtLeast(24.dp))
                                ) {
                                    stampLines.forEach { line ->
                                        Box {
                                            Text(
                                                line,
                                                color = Color.Black,
                                                fontSize = stampFontSize,
                                                lineHeight = stampLineHeight,
                                                fontFamily = FontFamily.SansSerif,
                                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                                style = androidx.compose.ui.text.TextStyle(
                                                    drawStyle = Stroke(width = outlineWidth),
                                                ),
                                            )
                                            Text(
                                                line,
                                                color = Color.White,
                                                fontSize = stampFontSize,
                                                lineHeight = stampLineHeight,
                                                fontFamily = FontFamily.SansSerif,
                                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
            val cleanLandscapeRailWidth = landscapeCameraRailWidth(maxWidth)
            var previewWidthPx by remember { mutableIntStateOf(0) }
            val portraitThumbnailBounds = cleanPortraitThumbnailBounds(
                screenWidthDp = maxWidth,
                contentHeightDp = maxHeight,
                previewAspect = documentViewportAspect ?: 0.75f,
                controlBarHeight = cleanControlBarHeight,
                topAligned = true,
                // Поля 16 + 16, зазор 8 и колонки кнопок: вспышка/фиксация, отступ, спуск.
                reservedWidth = 16.dp + 8.dp + 16.dp + cleanShutterDiameter + 16.dp + CLEAN_ORIENTATION_LOCK_SIZE,
            )
            Box(
                Modifier.fillMaxSize().then(
                    when {
                        landscape -> Modifier.padding(end = cleanLandscapeRailWidth)
                        else -> Modifier.padding(bottom = cleanControlBarHeight)
                    },
                ),
                contentAlignment = if (landscape) Alignment.CenterStart else Alignment.TopCenter,
            ) { Box(Modifier.onSizeChanged { previewWidthPx = it.width }) { preview() } }

            if (landscape) {
                // Панель занимает всё место справа от видоискателя.
                val previewWidth = with(LocalDensity.current) { previewWidthPx.toDp() }
                val railOuterWidth = if (previewWidthPx > 0) {
                    maxOf(cleanLandscapeRailWidth, maxWidth - previewWidth)
                } else cleanLandscapeRailWidth
                BoxWithConstraints(
                        Modifier.align(Alignment.CenterEnd).width(railOuterWidth).fillMaxHeight()
                            .background(Color.Black.copy(alpha = 0.24f)).padding(end = 8.dp, bottom = 8.dp),
                    ) {
                        val landscapeShutterDiameter = minOf(
                            CLEAN_CAMERA_SHUTTER_DIAMETER,
                            maxOf(CLEAN_ORIENTATION_LOCK_SIZE, maxWidth),
                        )
                        val landscapeControls = cleanLandscapeControlsLayout(maxWidth, landscapeShutterDiameter)
                        val railWidth = maxWidth
                        val controlHeight = landscapeControls.controlsHeight
                        // Миниатюра: на всю ширину панели, вплотную к видоискателю.
                        val thumbnailHeight = (maxHeight - controlHeight - 16.dp).coerceAtLeast(0.dp)
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Spacer(Modifier.weight(1f))
                            if (shots.isNotEmpty()) {
                                // Альбомный А4 максимальной высоты, по центру панели.
                                // Отступ слева равен правому отступу панели, чтобы поля по бокам совпадали.
                                val a4 = fitA4ThumbnailBounds(railWidth - 8.dp, thumbnailHeight, landscape = true)
                                Box(Modifier.fillMaxWidth().padding(start = 8.dp), contentAlignment = Alignment.Center) {
                                    thumb(a4.width, a4.height)
                                }
                                Spacer(Modifier.height(8.dp))
                            }
                            when (landscapeControls.mode) {
                                CleanLandscapeControlsMode.SINGLE_ROW -> Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // Место, свободное от спуска и «Настроек», делят две круглые кнопки.
                                    androidx.compose.runtime.CompositionLocalProvider(
                                        LocalRoundButtonSize provides ((railWidth - landscapeShutterDiameter - 130.dp) / 2)
                                            .coerceIn(CLEAN_ORIENTATION_LOCK_SIZE, 68.dp),
                                    ) {
                                    if (railWidth >= 290.dp) {
                                        flashBtn()
                                        orientationLockBtn()
                                    } else {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            flashBtn()
                                            orientationLockBtn()
                                        }
                                    }
                                    shutterButton(landscapeShutterDiameter)
                                    settingsVisibilityBtn()
                                    }
                                }
                                CleanLandscapeControlsMode.LOCK_AND_SHUTTER_ROW -> Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP),
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP), verticalAlignment = Alignment.CenterVertically) {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            flashBtn()
                                            orientationLockBtn()
                                        }
                                        shutterButton(landscapeShutterDiameter)
                                    }
                                    settingsVisibilityBtn()
                                }
                                CleanLandscapeControlsMode.VERTICAL_STACK -> Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP),
                                ) {
                                    shutterButton(landscapeShutterDiameter)
                                    flashBtn()
                                    orientationLockBtn()
                                    settingsVisibilityBtn()
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                    }
            } else {
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) { cleanBottomBar(portraitThumbnailBounds) }
            }
        }

        if (cameraSettingsVisible) {
            val monetContext = if (LocalMonet.current) androidx.compose.ui.platform.LocalContext.current else null
            MaterialTheme(colorScheme = themeColorScheme(ThemeMode.AMOLED, monetContext)) {
                SettingsScreen(
                    title = tr(R.string.camera_settings_title),
                    onClose = { cameraSettingsVisible = false },
                    groups = listOf(
                        listOfNotNull(
                            SettingsItem(R.drawable.ic_set_camera, Tone.BLUE, tr(R.string.cat_mode)) {
                                captureModeBtn()
                                photoFormatBtn()
                                pdfSettingsBtn()
                                cleanSw()
                            },
                            SettingsItem(R.drawable.ic_set_document, Tone.BLUE, tr(R.string.cat_scan)) { documentControls() },
                            SettingsItem(R.drawable.ic_set_image, Tone.BLUE, tr(R.string.cat_camera)) {
                                lensBtn()
                                focusBtn()
                                overlayBtn()
                            },
                            if (captureMode == CameraOutputMode.PDF_MULTI_PAGE) {
                                SettingsItem(R.drawable.ic_set_document, Tone.RED, tr(R.string.cat_pdf_draft)) { pdfSessionControls() }
                            } else null,
                        ),
                        listOf(
                            SettingsItem(R.drawable.ic_set_info, Tone.YELLOW, tr(R.string.cat_info)) { infoTexts() },
                        ),
                        listOf(
                            SettingsItem(R.drawable.ic_set_list, Tone.GREEN, tr(R.string.camera_logs), onClick = { showCameraLogs = true }),
                            SettingsItem(R.drawable.ic_set_info, Tone.GREEN, tr(R.string.ui_diagnostics), onClick = { showDiag = true }),
                        ),
                    ),
                )
            }
        } else {
            // Ошибки, ручной фокус и кнопки многостраничного PDF видны прямо в видоискателе.
            Column(
                Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Код 3 приходит после блокировки экрана, камера потом открывается сама.
                // Поэтому в видоискателе его нет: он остаётся в «Разрешении и сведениях».
                val lockScreenError = tr(
                    R.string.camera_error_camera_code,
                    android.hardware.camera2.CameraDevice.StateCallback.ERROR_CAMERA_DISABLED,
                )
                errorText?.takeIf { it != lockScreenError }?.let {
                    PText(it, color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall)
                }
                focusBtn()
                pdfSessionControls()
            }
        }

        val ri = reviewIdx
        if (ri != null && ri in shots.indices) {
            FullScreenMediaViewer(
                items = shots,
                index = ri,
                onIndex = { reviewIdx = it.coerceIn(0, shots.lastIndex) },
                onClose = { reviewIdx = null },
                onDelete = { item ->
                    val deleted = runCatching { DocumentFile.fromSingleUri(ctx, item.uri)?.delete() == true }.getOrDefault(false)
                    if (deleted) {
                        ProcessingState.decrementForItem(item.isPdf)
                        val i = shots.indexOf(item)
                        shots.remove(item)
                        reviewIdx = if (shots.isEmpty()) null else i.coerceIn(0, shots.lastIndex)
                    } else {
                        Toast.makeText(ctx, tr(R.string.delete_file_failed, item.name), Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }

    if (showResDialog) {
        ResolutionDialog(
            sizes = nativeSizes,
            current = resolution,
            onPick = { r ->
                scope.launch { store.setCameraRes(r.encode()) }
                showResDialog = false
            },
            onCustom = { showResDialog = false; showCustomDialog = true },
            onDismiss = { showResDialog = false },
        )
    }
    if (showCustomDialog) {
        CustomResolutionDialog(
            initialW = resolution.width,
            initialH = resolution.height,
            onApply = { w, h ->
                scope.launch { store.setCameraRes(Resolution.Custom(w, h).encode()) }
                showCustomDialog = false
            },
            onDismiss = { showCustomDialog = false },
        )
    }
    if (showOverlayDialog) {
        CameraOverlayDialog(
            settings = overlaySettings,
            onEnabled = { scope.launch { store.setCameraOverlayEnabled(it) } },
            onDateTime = { scope.launch { store.setCameraOverlayDateTime(it) } },
            onNameEnabled = { scope.launch { store.setCameraOverlayNameEnabled(it) } },
            onName = { store.setCameraOverlayName(it) },
            onPosition = { scope.launch { store.setCameraOverlayPosition(it) } },
            onFontSize = { scope.launch { store.setCameraOverlayFontSize(it) } },
            onDismiss = { showOverlayDialog = false },
        )
    }
    if (showPdfSettings) {
        PdfSettingsDialog(
            locked = (captureMode == CameraOutputMode.PDF_MULTI_PAGE && pdfPages.isNotEmpty()) || controller.busy || isFinalizingPdf,
            onDismiss = { showPdfSettings = false },
        )
    }
    if (showDiscardPdfPrompt) {
        AlertDialog(
            onDismissRequest = { showDiscardPdfPrompt = false },
            title = { Text(tr(R.string.ui_delete_draft_pdf)) },
            text = { Text(tr(R.string.camera_pdf_discard_message, pdfPages.size)) },
            confirmButton = {
                PButton(onClick = { discardPdfSession() }) { Text(tr(R.string.ui_delete_pages), color = Color(0xFFFF8A80)) }
            },
            dismissButton = { PButton(onClick = { showDiscardPdfPrompt = false }) { Text(tr(R.string.ui_continue)) } },
        )
    }
    if (showExitPdfPrompt) {
        AlertDialog(
            onDismissRequest = { showExitPdfPrompt = false },
            title = { Text(tr(R.string.ui_pdf_not_saved_yet)) },
            text = { Text(tr(R.string.camera_pdf_exit_message, pdfPages.size)) },
            confirmButton = {
                PButton(onClick = { showExitPdfPrompt = false; finishPdfSession(exitAfterSave = true) }) {
                    Text(tr(R.string.ui_save_and_exit))
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PButton(onClick = { showExitPdfPrompt = false }) { Text(tr(R.string.x_stay)) }
                    PButton(onClick = { discardPdfSession(); activity.finish() }) {
                        Text(tr(R.string.ui_delete_and_exit), color = Color(0xFFFF8A80))
                    }
                }
            },
        )
    }
}

@Composable
private fun PdfSettingsDialog(
    locked: Boolean,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(R.string.camera_pdf_settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr(R.string.camera_bw_g4_label), style = MaterialTheme.typography.bodyMedium)
                Text(
                    tr(R.string.x_bw_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (locked) {
                    Text(tr(R.string.ui_the_settings_are_frozen_until_the), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { PButton(onClick = onDismiss) { Text(tr(R.string.ui_done)) } },
    )
}

private fun CameraOverlayPosition.previewAlignment(): Alignment = when (this) {
    CameraOverlayPosition.TOP_LEFT -> Alignment.TopStart
    CameraOverlayPosition.TOP_CENTER -> Alignment.TopCenter
    CameraOverlayPosition.TOP_RIGHT -> Alignment.TopEnd
    CameraOverlayPosition.CENTER_LEFT -> Alignment.CenterStart
    CameraOverlayPosition.CENTER -> Alignment.Center
    CameraOverlayPosition.CENTER_RIGHT -> Alignment.CenterEnd
    CameraOverlayPosition.BOTTOM_LEFT -> Alignment.BottomStart
    CameraOverlayPosition.BOTTOM_CENTER -> Alignment.BottomCenter
    CameraOverlayPosition.BOTTOM_RIGHT -> Alignment.BottomEnd
}

@Composable
private fun CameraOverlayDialog(
    settings: CameraOverlaySettings,
    onEnabled: (Boolean) -> Unit,
    onDateTime: (Boolean) -> Unit,
    onNameEnabled: (Boolean) -> Unit,
    onName: suspend (String) -> Unit,
    onPosition: (CameraOverlayPosition) -> Unit,
    onFontSize: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var positionMenu by remember { mutableStateOf(false) }
    var fontSize by remember(settings.fontSizeSp) { mutableFloatStateOf(settings.fontSizeSp.toFloat()) }
    // Local buffer: writing every keystroke to DataStore causes Flow recomposition and cursor jumps.
    var nameText by remember { mutableStateOf(settings.name) }
    var isEditing by remember { mutableStateOf(false) }
    LaunchedEffect(settings.name) {
        if (!isEditing && settings.name != nameText) nameText = settings.name
    }
    val nameSaveScope = rememberCoroutineScope()
    var nameSaveJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun saveAndDismiss() {
        nameSaveJob?.cancel()
        val textToSave = nameText
        nameSaveScope.launch {
            if (textToSave != settings.name) onName(textToSave)
            onDismiss()
        }
    }

    AlertDialog(
        onDismissRequest = { saveAndDismiss() },
        title = { Text(tr(R.string.ui_caption_on_the_photo)) },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.ui_stamp_into_photo), modifier = Modifier.weight(1f))
                    Switch(checked = settings.enabled, onCheckedChange = onEnabled)
                }
                Text(
                    tr(R.string.ui_when_enabled_the_text_becomes_part),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.padding(vertical = 2.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.ui_date_and_time), modifier = Modifier.weight(1f))
                    Checkbox(checked = settings.showDateTime, onCheckedChange = onDateTime)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.ui_add_first_and_last_name), modifier = Modifier.weight(1f))
                    Checkbox(checked = settings.showName, onCheckedChange = onNameEnabled)
                }
                if (settings.showName) {
                    OutlinedTextField(
                        value = nameText,
                        onValueChange = { next ->
                            isEditing = true
                            nameText = next
                            nameSaveJob?.cancel()
                            val job = nameSaveScope.launch {
                                try {
                                    delay(350)
                                    onName(next)
                                } finally {
                                    withContext(kotlinx.coroutines.NonCancellable) {
                                        if (nameSaveJob == coroutineContext[Job]) {
                                            isEditing = false
                                        }
                                    }
                                }
                            }
                            nameSaveJob = job
                        },
                        label = { Text(tr(R.string.ui_first_and_last_name)) },
                        singleLine = true,
                        supportingText = { Text(tr(R.string.ui_the_name_is_stored_locally_when_th)) },
                        colors = themedFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(tr(R.string.ui_location), style = MaterialTheme.typography.titleSmall)
                Box {
                    OutlinedButton(onClick = { positionMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(settings.position.title)
                    }
                    DropdownMenu(expanded = positionMenu, onDismissRequest = { positionMenu = false }) {
                        CameraOverlayPosition.entries.forEach { position ->
                            DropdownMenuItem(
                                text = { Text(position.title) },
                                onClick = { onPosition(position); positionMenu = false },
                            )
                        }
                    }
                }
                Text(tr(R.string.camera_caption_font_size, fontSize.toInt()), style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = fontSize,
                    onValueChange = { fontSize = it },
                    onValueChangeFinished = { onFontSize(fontSize.toInt().coerceIn(12, 36)) },
                    valueRange = 12f..36f,
                    steps = 23,
                )
                Text(tr(R.string.ui_these_settings_apply_to_new_photos), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { PButton(onClick = { saveAndDismiss() }) { Text(tr(R.string.ui_done)) } },
    )
}

@Composable
private fun ResolutionDialog(
    sizes: List<android.util.Size>,
    current: Resolution,
    onPick: (Resolution) -> Unit,
    onCustom: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(R.string.ui_image_resolution)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp)) {
                item {
                    Row(Modifier.fillMaxWidth().clickable(onClick = onCustom).padding(vertical = 14.dp)) {
                        Text(
                            tr(R.string.ui_custom_size_any_proportions) + if (current is Resolution.Custom) "  ✓ ${current.width}×${current.height}" else "",
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    HorizontalDivider()
                }
                items(sizes) { s ->
                    val selected = current is Resolution.Native && current.width == s.width && current.height == s.height
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(Resolution.Native(s.width, s.height)) }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${s.width} × ${s.height}", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Text(ratioLabel(s.width, s.height), style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.width(8.dp))
                        RadioButton(selected = selected, onClick = null)
                    }
                }
            }
        },
        confirmButton = { PButton(onClick = onDismiss) { Text(tr(R.string.close)) } },
    )
}

@Composable
private fun CustomResolutionDialog(
    initialW: Int,
    initialH: Int,
    onApply: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var w by remember { mutableStateOf(initialW.toString()) }
    var h by remember { mutableStateOf(initialH.toString()) }
    val ratios = listOf("1:1" to (1 to 1), "3:2" to (3 to 2), "2:3" to (2 to 3), "4:3" to (4 to 3),
        "16:9" to (16 to 9), "9:16" to (9 to 16), "9:26" to (9 to 26))
    val wi = w.toIntOrNull()
    val hi = h.toIntOrNull()
    val valid = wi != null && hi != null && wi in 16..4096 && hi in 16..4096

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(R.string.ui_custom_size)) },
        text = {
            Column {
                Text(
                    tr(R.string.ui_the_frame_is_cropped_in_the_center),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Row {
                    OutlinedTextField(
                        value = w, onValueChange = { w = it.filter(Char::isDigit).take(4) },
                        label = { Text(tr(R.string.ui_width)) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = themedFieldColors(), modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedTextField(
                        value = h, onValueChange = { h = it.filter(Char::isDigit).take(4) },
                        label = { Text(tr(R.string.ui_height)) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = themedFieldColors(), modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(tr(R.string.ui_proportions_long_side_preserved), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ratios.forEach { (label, r) ->
                        POutlinedButton(
                            onClick = {
                                val longSide = maxOf(wi ?: initialW, hi ?: initialH).coerceIn(16, 3072)
                                if (r.first >= r.second) {
                                    w = longSide.toString()
                                    h = (longSide * r.second / r.first).coerceAtLeast(16).toString()
                                } else {
                                    h = longSide.toString()
                                    w = (longSide * r.first / r.second).coerceAtLeast(16).toString()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp),
                        ) { Text(label) }
                    }
                }
            }
        },
        confirmButton = {
            PButton(onClick = { onApply(wi!!, hi!!) }, enabled = valid) { Text(tr(R.string.ui_apply)) }
        },
        dismissButton = { PButton(onClick = onDismiss) { Text(tr(R.string.cancel)) } },
    )
}

@Composable
private fun ReviewScreen(
    shots: List<Uri>,
    index: Int,
    onIndex: (Int) -> Unit,
    onClose: () -> Unit,
    onDelete: (Uri) -> Unit,
) {
    val ctx = LocalContext.current
    val uri = shots[index]
    var scale by remember(uri) { mutableFloatStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }
    var confirm by remember { mutableStateOf(false) }
    val currentScale = rememberUpdatedState(scale)
    val swipeThresholdPx = with(LocalDensity.current) { 56.dp.toPx() }
    val sizeKb = remember(uri) { (DocumentFile.fromSingleUri(ctx, uri)?.length() ?: 0L) / 1024 }

    Box(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
        AsyncImage(
            model = ImageRequest.Builder(ctx).data(uri).size(2048, 3072).allowHardware(false).build(),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
                .pointerInput(uri) {
                    detectTapGestures(onDoubleTap = {
                        scale = if (scale > 1f) 1f else 3f
                        offset = Offset.Zero
                    })
                }
                .pointerInput(uri, index, shots.size) {
                    awaitEachGesture {
                        val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                        var movement = Offset.Zero
                        var horizontalSwipeAllowed = currentScale.value <= 1.01f
                        var pageChanged = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size != 1) {
                                horizontalSwipeAllowed = false
                                continue
                            }
                            val change = pressed.firstOrNull { it.id == down.id }
                            if (change == null) {
                                horizontalSwipeAllowed = false
                                continue
                            }
                            val delta = change.position - change.previousPosition
                            movement += delta
                            if (abs(movement.y) > viewConfiguration.touchSlop && abs(movement.y) > abs(movement.x)) {
                                horizontalSwipeAllowed = false
                            }
                            if (!pageChanged && horizontalSwipeAllowed && currentScale.value <= 1.01f &&
                                abs(movement.x) >= swipeThresholdPx && abs(movement.x) > abs(movement.y) * 1.2f
                            ) {
                                reviewIndexAfterHorizontalSwipe(index, shots.size, movement.x)?.let(onIndex)
                                pageChanged = true
                            }
                        }
                    }
                }
                .pointerInput(uri) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 8f)
                        offset = if (scale > 1f) offset + pan else Offset.Zero
                    }
                }
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
        )
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PButton(onClick = onClose) { Text(tr(R.string.back), color = Color.White) }
            Spacer(Modifier.weight(1f))
            PText(tr(R.string.camera_photo_viewer_details, index + 1, shots.size, sizeKb), color = Color.White, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            PButton(onClick = { confirm = true }) { Text(tr(R.string.delete), color = Color(0xFFFF8A80)) }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.5f)).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PButton(onClick = { onIndex(index - 1) }, enabled = index > 0) { Text("◀", color = Color.White) }
            Spacer(Modifier.weight(1f))
            PText(tr(R.string.ui_swipe_scroll_double_tap_zoom), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            PButton(onClick = { onIndex(index + 1) }, enabled = index < shots.lastIndex) { Text("▶", color = Color.White) }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(tr(R.string.ui_delete_the_photo)) },
            text = { Text(tr(R.string.ui_the_file_will_be_deleted_from_the)) },
            confirmButton = { PButton(onClick = { confirm = false; onDelete(uri) }) { Text(tr(R.string.delete)) } },
            dismissButton = { PButton(onClick = { confirm = false }) { Text(tr(R.string.cancel)) } },
        )
    }
}

@Composable
private fun DiagScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val report = remember { CameraDiagnostics.report(ctx) }
    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PButton(onClick = onBack) { Text(tr(R.string.back), color = Color.White) }
            Spacer(Modifier.weight(1f))
            PButton(onClick = {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("camera report", report))
                Toast.makeText(ctx, tr(R.string.log_copied), Toast.LENGTH_SHORT).show()
            }) { Text(tr(R.string.ui_copy), color = Color.White) }
        }
        PText(tr(R.string.ui_camera_diagnostics), style = MaterialTheme.typography.titleMedium, color = Color.White)
        Spacer(Modifier.height(8.dp))
        Text(
            report,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = Color.White,
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
        )
    }
}
