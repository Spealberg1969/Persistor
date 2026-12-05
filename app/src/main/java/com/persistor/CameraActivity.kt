package com.persistor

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import java.io.File

private const val MAX_PDF_SESSION_PAGES = 100
private const val MAX_PDF_SESSION_BYTES = 256L * 1024L * 1024L

internal data class A4ThumbnailBounds(val width: Dp, val height: Dp)

internal data class PortraitSettingsLayoutBounds(
    val topPanelHeight: Dp,
    val bottomPanelHeight: Dp,
    val shutterDiameter: Dp,
)

internal fun portraitSettingsLayoutBounds(availableHeight: Dp): PortraitSettingsLayoutBounds {
    val height = availableHeight.value.coerceAtLeast(0f)
    val shutterDiameter = minOf(
        if (height >= 480f) 104.dp else 72.dp,
        maxOf(48.dp, (height * 0.35f).dp),
    )
    val topPanelHeight = height * 0.24f
    return PortraitSettingsLayoutBounds(
        topPanelHeight = topPanelHeight.dp,
        bottomPanelHeight = minOf(height - topPanelHeight, maxOf(56f, height * 0.44f)).dp,
        shutterDiameter = shutterDiameter,
    )
}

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
): A4ThumbnailBounds {
    // Keep a compact, tappable last-shot target even when the normal left-side slot cannot fit.
    val availableWidth = maxOf(48f, (screenWidthDp.value - 32f - 160f - 8f).coerceAtLeast(0f))
    val viewportHeight = (contentHeightDp - controlBarHeight).value.coerceAtLeast(0f)
    val safeAspect = previewAspect.takeIf { it.isFinite() && it > 0f } ?: 0.75f
    val previewHeight = minOf(viewportHeight, screenWidthDp.value / safeAspect)
    val lowerBlackSpace = (viewportHeight - previewHeight).coerceAtLeast(0f) / 2f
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

/**
 * Камера Persistor. Экран вращается вместе с телефоном по датчику положения,
 * независимо от системной настройки автоповорота (screenOrientation = fullSensor).
 * Угол по датчику используется ещё и для ориентации самого снимка.
 */
class CameraActivity : ComponentActivity() {
    private val angle = mutableIntStateOf(0)
    private var listener: OrientationEventListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        listener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                angle.intValue = ((orientation + 45) / 90 * 90) % 360
            }
        }
        val store = FolderStore(applicationContext)
        setContent {
            val mode by store.theme.collectAsState(initial = ThemeMode.LIGHT)
            PersistorTheme(mode) { CameraScreen(angle) }
        }
    }

    override fun onResume() {
        super.onResume()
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
    return if (rw <= 20 && rh <= 20) "$rw:$rh" else "%.2f:1".format(w.toFloat() / h)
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
    val cameraPhotoFormat by store.cameraPhotoFormat.collectAsState(initial = CompressionMethod.ANDROID)
    var captureMode by remember { mutableStateOf(CameraOutputMode.PHOTO) }
    val target: Uri? = if (captureMode.isPdf) cameraPdfFolder else cameraJpgFolder

    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasPermission = it }
    LaunchedEffect(Unit) { if (!hasPermission) permLauncher.launch(Manifest.permission.CAMERA) }

    var errorText by remember { mutableStateOf<String?>(null) }
    var cameraRetryToken by remember { mutableIntStateOf(0) }
    var cameraRetryUsed by remember { mutableStateOf(false) }
    var savedCount by remember { mutableIntStateOf(0) }
    var lastSaved by remember { mutableStateOf<String?>(null) }
    val shots = remember { mutableStateListOf<ImageItem>() }
    var reviewIdx by remember { mutableStateOf<Int?>(null) }
    var torch by remember { mutableStateOf(false) }
    var clean by remember { mutableStateOf(true) }
    var cameraSettingsVisible by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var showResDialog by remember { mutableStateOf(false) }
    var showCustomDialog by remember { mutableStateOf(false) }
    var showOverlayDialog by remember { mutableStateOf(false) }
    var showCaptureModeMenu by remember { mutableStateOf(false) }
    var showPhotoFormatMenu by remember { mutableStateOf(false) }
    var showPdfSettings by remember { mutableStateOf(false) }
    var showDocumentProfileMenu by remember { mutableStateOf(false) }
    var pdfCodec by remember { mutableStateOf(PdfJpegCodec.ANDROID_JPEG) }
    var pdfQuality by remember { mutableIntStateOf(90) }
    val pdfPages = remember { mutableStateListOf<PdfJpegPage>() }
    var isFinalizingPdf by remember { mutableStateOf(false) }
    var showExitPdfPrompt by remember { mutableStateOf(false) }
    var showDiscardPdfPrompt by remember { mutableStateOf(false) }
    val pdfSessionDir = remember {
        File(appCtx.cacheDir, "persistor-pdf-${System.nanoTime()}").apply { mkdirs() }
    }
    val latestTarget = rememberUpdatedState(target)
    val latestPdfCodec = rememberUpdatedState(pdfCodec)
    val latestPdfQuality = rememberUpdatedState(pdfQuality)
    var overlayPreviewTime by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var lensIdx by remember { mutableIntStateOf(-1) }
    var lensMenu by remember { mutableStateOf(false) }
    var focusMark by remember { mutableStateOf<Offset?>(null) }
    var documentFrame by remember { mutableStateOf<DocumentFrame?>(null) }
    var frameResetToken by remember { mutableIntStateOf(0) }
    var autoDocumentProfile by remember { mutableStateOf(DocumentCaptureProfile.STANDARD) }
    var densityCandidateProfile by remember { mutableStateOf<DocumentCaptureProfile?>(null) }
    var densityCandidateFrames by remember { mutableIntStateOf(0) }
    var textEstimate by remember { mutableStateOf<DocumentTextEstimate?>(null) }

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
            onCameraFailure = { msg ->
                activity.runOnUiThread {
                    errorText = msg
                    if (!cameraRetryUsed) {
                        cameraRetryUsed = true
                        cameraRetryToken++
                    }
                }
            },
            onSaved = { name, uri ->
                activity.runOnUiThread {
                    savedCount++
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
            onPdfCaptured = { bytes, mode, isCaptureCurrent, complete ->
                val folder = latestTarget.value
                val selectedCodec = latestPdfCodec.value
                val selectedQuality = latestPdfQuality.value
                scope.launch {
                    var temporaryPage: File? = null
                    var retainPage = false
                    var temporaryPdf: File? = null
                    try {
                        val outputFolder = folder ?: error("Папка для PDF не выбрана")
                        val pageFile = File(pdfSessionDir, "page-${System.nanoTime()}.jpg")
                        temporaryPage = pageFile
                        val page = withContext(Dispatchers.IO) {
                            PdfPageCompressor.encode(bytes, pageFile, selectedCodec, selectedQuality)
                        }
                        check(isCaptureCurrent()) { "Съёмка отменена" }
                        when (mode) {
                            CameraOutputMode.PDF_SINGLE_PAGE -> {
                                val outputPdf = File(pdfSessionDir, "single-${System.nanoTime()}.pdf")
                                temporaryPdf = outputPdf
                                val saved = withContext(Dispatchers.IO) {
                                    PdfDocumentWriter.write(listOf(page), outputPdf)
                                    check(isCaptureCurrent()) { "Съёмка отменена" }
                                    savePdfToTree(appCtx, outputFolder, outputPdf).also { result ->
                                        if (!isCaptureCurrent()) {
                                            androidx.documentfile.provider.DocumentFile.fromSingleUri(appCtx, result.second)?.delete()
                                            error("Съёмка отменена")
                                        }
                                    }
                                }
                                if (!isCaptureCurrent()) return@launch
                                repo.item(saved.second)?.let { item ->
                                    shots.removeAll { it.uri == item.uri }
                                    shots.add(0, item)
                                }
                                lastSaved = "PDF: ${saved.first}"
                                errorText = null
                                savedCount++
                                documentFrame = null
                                frameResetToken++
                            }
                            CameraOutputMode.PDF_MULTI_PAGE -> {
                                if (!isCaptureCurrent()) return@launch
                                val existingBytes = pdfPages.sumOf { it.file.length() }
                                require(pdfPages.size < MAX_PDF_SESSION_PAGES) {
                                    "Достигнут лимит $MAX_PDF_SESSION_PAGES страниц в одном PDF"
                                }
                                require(existingBytes + page.file.length() <= MAX_PDF_SESSION_BYTES) {
                                    "Добавление этой страницы превысит ограничение PDF-сессии в 256 МБ"
                                }
                                pdfPages.add(page)
                                retainPage = true
                                lastSaved = "Страница добавлена в PDF · ${pdfPages.size}"
                                errorText = null
                                documentFrame = null
                                frameResetToken++
                            }
                            CameraOutputMode.PHOTO -> error("Неизвестный режим съёмки PDF")
                        }
                    } catch (failure: OutOfMemoryError) {
                        if (isCaptureCurrent()) errorText = "Не хватило памяти для сжатия страницы PDF."
                    } catch (failure: Exception) {
                        if (isCaptureCurrent()) errorText = "Не удалось сохранить страницу PDF: ${failure.message ?: failure.javaClass.simpleName}"
                    } finally {
                        if (!retainPage) temporaryPage?.delete()
                        temporaryPdf?.delete()
                        complete()
                    }
                }
            },
        )
    }
    val activeDocumentProfile = if (documentSettings.autoResolution) autoDocumentProfile else documentSettings.profile
    val activeDocumentSettings = remember(documentSettings, activeDocumentProfile) {
        documentSettings.copy(profile = activeDocumentProfile)
    }
    SideEffect {
        controller.saveDir = target
        controller.overlaySettings = overlaySettings
        controller.documentSettings = activeDocumentSettings
        controller.documentFrame = documentFrame
        controller.photoFormat = cameraPhotoFormat
        controller.updateDeviceAngle(angleState.intValue)
        controller.outputMode = captureMode
    }
    DisposableEffect(Unit) {
        onDispose {
            orientationLocked = false
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            controller.release()
            pdfSessionDir.deleteRecursively()
        }
    }

    // Объективы: по умолчанию основной (около 23 мм)
    val lenses = remember { runCatching { controller.lenses() }.getOrDefault(emptyList()) }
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
    ) {
        if (!documentSettings.enabled) preferredResolution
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

    LaunchedEffect(torch) { controller.setTorch(torch) }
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
    LaunchedEffect(documentSettings.enabled, documentSettings.autoResolution, hasPermission, plan) {
        densityCandidateProfile = null
        densityCandidateFrames = 0
        if (!documentSettings.enabled || !documentSettings.autoResolution || !hasPermission || plan == null) return@LaunchedEffect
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
        cameraRetryUsed = false
        controller.close()
        openCamera.value()
    }
    LaunchedEffect(controller.cameraReady) {
        if (controller.cameraReady) cameraRetryUsed = false
    }
    LaunchedEffect(cameraRetryToken) {
        if (cameraRetryToken > 0 && hasPermission) {
            delay(700)
            if (!controller.cameraReady) openCamera.value()
        }
    }
    DisposableEffect(Unit) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_PAUSE) controller.close()
            if (e == Lifecycle.Event.ON_RESUME) openCamera.value()
        }
        activity.lifecycle.addObserver(obs)
        onDispose { activity.lifecycle.removeObserver(obs) }
    }

    BackHandler(enabled = showDiag) { showDiag = false }
    BackHandler(enabled = reviewIdx != null) { reviewIdx = null }
    BackHandler(enabled = showExitPdfPrompt) { showExitPdfPrompt = false }
    BackHandler(enabled = showDiscardPdfPrompt) { showDiscardPdfPrompt = false }
    BackHandler(enabled = pdfPages.isNotEmpty() && reviewIdx == null && !showExitPdfPrompt && !showDiscardPdfPrompt && !isFinalizingPdf) {
        if (controller.busy) errorText = "Дождитесь завершения обработки текущей страницы PDF."
        else showExitPdfPrompt = true
    }
    BackHandler(enabled = controller.busy || isFinalizingPdf) {
        errorText = "Дождитесь завершения сохранения текущего кадра."
    }

    if (showDiag) {
        DiagScreen(onBack = { showDiag = false })
        return
    }

    fun discardPdfSession() {
        pdfPages.forEach { it.file.delete() }
        pdfPages.clear()
        if (lastSaved?.startsWith("Страница добавлена в PDF") == true) lastSaved = null
        showExitPdfPrompt = false
        showDiscardPdfPrompt = false
    }

    fun finishPdfSession(exitAfterSave: Boolean = false) {
        if (pdfPages.isEmpty() || isFinalizingPdf) return
        val outputFolder = target
        if (outputFolder == null) {
            errorText = "Выберите папку для сохранения PDF."
            return
        }
        val pagesToWrite = pdfPages.toList()
        val temporaryPdf = File(pdfSessionDir, "multipage-${System.nanoTime()}.pdf")
        isFinalizingPdf = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    PdfDocumentWriter.write(pagesToWrite, temporaryPdf)
                    savePdfToTree(appCtx, outputFolder, temporaryPdf)
                }
                repo.item(saved.second)?.let { item ->
                    shots.removeAll { it.uri == item.uri }
                    shots.add(0, item)
                }
                lastSaved = "PDF: ${saved.first}"
                errorText = null
                savedCount++
                pagesToWrite.forEach { it.file.delete() }
                pdfPages.clear()
                showExitPdfPrompt = false
                if (exitAfterSave) activity.finish()
            } catch (failure: OutOfMemoryError) {
                errorText = "Не хватило памяти для сборки PDF. Страницы сохранены как черновик."
            } catch (failure: Exception) {
                errorText = "Не удалось сохранить PDF: ${failure.message ?: failure.javaClass.simpleName}"
            } finally {
                temporaryPdf.delete()
                isFinalizingPdf = false
            }
        }
    }

    val pdfSessionLimitReached = captureMode == CameraOutputMode.PDF_MULTI_PAGE &&
        (pdfPages.size >= MAX_PDF_SESSION_PAGES || pdfPages.sumOf { it.file.length() } >= MAX_PDF_SESSION_BYTES)
    val ready = target != null && plan != null && hasPermission && controller.cameraReady &&
        !controller.busy && !isFinalizingPdf && !pdfSessionLimitReached

    // ---- Элементы управления ----
    val closeBtn: @Composable () -> Unit = {
        PButton(
            onClick = { if (pdfPages.isNotEmpty()) showExitPdfPrompt = true else activity.finish() },
            enabled = !controller.busy && !isFinalizingPdf,
        ) { Text("✕ Закрыть", color = Color.White) }
    }
    val captureModeBtn: @Composable () -> Unit = {
        Box {
            PButton(onClick = { showCaptureModeMenu = true }, enabled = !controller.busy && !isFinalizingPdf) {
                Text("Режим: ${captureMode.title}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = showCaptureModeMenu, onDismissRequest = { showCaptureModeMenu = false }) {
                CameraOutputMode.entries.forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(mode.title) },
                        enabled = (pdfPages.isEmpty() && !isFinalizingPdf) || mode == captureMode,
                        onClick = { captureMode = mode; showCaptureModeMenu = false },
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
                    Text(if (documentSettings.enabled) "Скан: вкл" else "Скан: выкл", color = Color.White)
                }
                if (documentSettings.enabled && !documentSettings.autoResolution) {
                    Box {
                        PButton(onClick = { showDocumentProfileMenu = true }) {
                            Text("Профиль: ${documentSettings.profile.title.substringBefore("·").trim()}", color = Color.White)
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
            if (documentSettings.enabled) {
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
                    PText("Автоподбор разрешения", color = Color.White)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = documentSettings.cleanupPaper,
                        onCheckedChange = { enabled -> scope.launch { store.setPaperCleanup(enabled) } },
                    )
                    Spacer(Modifier.width(6.dp))
                    PText("Очистка фона бумаги", color = Color.White)
                }
            }
        }
    }
    val photoFormatBtn: @Composable () -> Unit = {
        if (captureMode == CameraOutputMode.PHOTO) {
            Box {
                PButton(onClick = { showPhotoFormatMenu = true }, enabled = !controller.busy && !isFinalizingPdf) {
                    Text("Формат: ${cameraPhotoFormat.label}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(expanded = showPhotoFormatMenu, onDismissRequest = { showPhotoFormatMenu = false }) {
                    CompressionMethod.entries.forEach { format ->
                        val supported = when (format) {
                            CompressionMethod.HEIF -> Build.VERSION.SDK_INT >= 29
                            CompressionMethod.AVIF -> Build.VERSION.SDK_INT >= 34
                            else -> true
                        }
                        DropdownMenuItem(
                            text = { Text(format.label + if (supported) "" else " · Android старше нужен") },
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
            ) { Text("Сжатие PDF: ${pdfCodec.title}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
    val pdfSessionControls: @Composable () -> Unit = {
        if (captureMode == CameraOutputMode.PDF_MULTI_PAGE) {
            PText("Страниц в документе: ${pdfPages.size}", color = Color.White, style = MaterialTheme.typography.bodySmall)
            if (pdfSessionLimitReached) {
                PText("Достигнут лимит PDF-сессии. Завершите документ или сбросьте черновик.", color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PButton(onClick = { finishPdfSession() }, enabled = pdfPages.isNotEmpty() && !isFinalizingPdf && !controller.busy) {
                    Text(if (isFinalizingPdf) "Собираю PDF…" else "Завершить PDF", color = Color.White)
                }
                PButton(onClick = { showDiscardPdfPrompt = true }, enabled = pdfPages.isNotEmpty() && !isFinalizingPdf && !controller.busy) {
                    Text("Сбросить", color = Color(0xFFFF8A80))
                }
            }
        }
    }
    val diagBtn: @Composable () -> Unit = {
        PButton(onClick = { showDiag = true }) { Text("Диагностика", color = Color.White) }
    }
    val settingsVisibilityBtn: @Composable () -> Unit = {
        PButton(
            onClick = { cameraSettingsVisible = !cameraSettingsVisible },
            modifier = Modifier.semantics {
                contentDescription = if (cameraSettingsVisible) "Скрыть настройки камеры" else "Показать настройки камеры"
                role = Role.Button
            },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                if (cameraSettingsVisible) "Скрыть" else "Настройки",
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
    }
    val overlayBtn: @Composable () -> Unit = {
        PButton(onClick = { showOverlayDialog = true }) {
            Text(if (overlaySettings.enabled) "Надпись: вкл" else "Надпись: выкл", color = Color.White)
        }
    }
    val lensBtn: @Composable () -> Unit = {
        Box {
            PButton(onClick = { lensMenu = true }) {
                Text(lens?.label ?: "нет камер", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = lensMenu, onDismissRequest = { lensMenu = false }) {
                lenses.forEachIndexed { i, l ->
                    DropdownMenuItem(text = { Text(l.label) }, onClick = { lensIdx = i; lensMenu = false })
                }
            }
        }
    }
    val flashBtn: @Composable () -> Unit = {
        if (plan?.flashAvailable == true) {
            PButton(onClick = { torch = !torch }) {
                Text(
                    if (torch) "Вспышка: вкл" else "Вспышка: выкл",
                    color = if (torch) Color(0xFFFFD54F) else Color.White,
                )
            }
        }
    }
    val focusBtn: @Composable () -> Unit = {
        if (controller.manualFocus) {
            PButton(onClick = { controller.resetFocus() }) { Text("Фокус: ручной ✕", color = Color(0xFFFFD54F)) }
        }
    }
    val cleanSw: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = clean, onCheckedChange = { clean = it })
            Spacer(Modifier.width(6.dp))
            PText("Качество камеры", color = Color.White)
        }
    }
    val infoTexts: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (plan != null && !documentSettings.enabled) {
                val (width, height) = plan.outputDimensionsForDeviceAngle(angleState.intValue)
                val mp = width.toLong() * height / 1_000_000.0
                val crop = if (plan.cropAspect != null) ", кроп" else ""
                // Нажатие на размер открывает список разрешений
                PText(
                    "Снимок: ${width}×${height} (${"%.1f".format(mp)} Мп$crop) ▾",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable(role = Role.Button) { showResDialog = true }
                        .semantics {
                            contentDescription = "Выбрать разрешение снимка: ${width} на ${height}"
                            role = Role.Button
                        },
                )
            }
            if (documentSettings.enabled) {
                val profile = activeDocumentProfile
                val captureSize = plan?.captureSize?.let { "${it.width}×${it.height}" } ?: "—"
                PText(
                    "Снимок $captureSize → ${profile.maxLongEdge} px · ${if (captureMode.isPdf) "страница PDF" else "≤${profile.maxBytes / 1024} КБ"}",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                )
                PText(
                    if (documentSettings.autoResolution) {
                        textEstimate?.let { "Авто: ${profile.title.substringBefore("·").trim()} · мелкий текст ${"%.1f".format(it.medianGlyphHeightPx)} px" }
                            ?: "Авто: анализ текста в зелёной рамке · профиль по умолчанию Обычный"
                    } else "Профиль: ${profile.title}",
                    color = if (documentSettings.autoResolution) Color(0xFF9CCC65) else Color.LightGray,
                    style = MaterialTheme.typography.bodySmall,
                )
                PText(
                    "Внутри рамки — документ. Правый нижний угол меняет масштаб от центра; нижняя метка меняет высоту.",
                    color = Color.LightGray,
                    style = MaterialTheme.typography.bodySmall,
                )
                controller.documentStatus?.let {
                    PText(it, color = Color(0xFFFFD180), style = MaterialTheme.typography.bodySmall)
                }
            }
            PText(
                if (target != null) {
                    "Папка ${if (captureMode.isPdf) "PDF" else "фото"}: ${repo.folderName(target)}"
                } else "Папка для ${if (captureMode.isPdf) "PDF" else "фото"} не выбрана: откройте Настройки Persistor",
                color = Color.LightGray,
                style = MaterialTheme.typography.bodySmall,
            )
            lastSaved?.let {
                PText("Сохранено: $it · всего: $savedCount", color = Color(0xFF9CCC65), style = MaterialTheme.typography.bodySmall)
            }
            errorText?.let { PText(it, color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodySmall) }
        }
    }
    val shutter: @Composable (Dp) -> Unit = { diameter ->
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
                .semantics {
                    contentDescription = "Сделать снимок"
                    role = Role.Button
                }
        )
    }
    val orientationLockBtn: @Composable () -> Unit = {
        Surface(
            onClick = { if (orientationLocked) unlockCameraOrientation() else lockCameraOrientation() },
            enabled = !controller.busy && !isFinalizingPdf,
            modifier = Modifier.size(CLEAN_ORIENTATION_LOCK_SIZE).semantics {
                contentDescription = if (orientationLocked) "Фиксация ориентации включена" else "Фиксация ориентации выключена"
            },
            shape = CircleShape,
            color = if (orientationLocked) Color(0xFF2E7D32) else Color(0xFFEF6C00),
            contentColor = Color.White,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (orientationLocked) "ON" else "OFF", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    val thumb: @Composable (Dp, Dp) -> Unit = { thumbnailWidth, thumbnailHeight ->
        val last = shots.firstOrNull()
        Box(
            Modifier.size(width = thumbnailWidth, height = thumbnailHeight).clip(RoundedCornerShape(8.dp)).background(Color.DarkGray)
                .framed(RoundedCornerShape(8.dp))
                .clickable(enabled = last != null, role = Role.Button) { reviewIdx = 0 }
                .semantics {
                    contentDescription = if (last != null) "Открыть последний снимок" else "Последних снимков пока нет"
                    role = Role.Button
                }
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
        val overlayHeight = if (shots.isNotEmpty()) maxOf(cleanControlBarHeight, thumbnailBounds.height) else cleanControlBarHeight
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
                            contentDescription = if (cameraSettingsVisible) "Скрыть настройки камеры" else "Показать настройки камеры"
                            role = Role.Button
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
                    shutter(when {
                        controlBarWidth < 160.dp -> 56.dp
                        controlBarWidth < 176.dp -> 72.dp
                        else -> 80.dp
                    })
                }
            } else {
                Row(
                    Modifier.align(Alignment.BottomEnd).height(cleanControlBarHeight).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Box(
                        Modifier.fillMaxHeight().width(CLEAN_ORIENTATION_LOCK_SIZE)
                            .padding(bottom = (cleanShutterDiameter - CLEAN_ORIENTATION_LOCK_SIZE) / 2),
                        contentAlignment = Alignment.BottomCenter,
                    ) { orientationLockBtn() }
                    Spacer(Modifier.width(16.dp))
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP),
                    ) {
                        settingsVisibilityBtn()
                        shutter(cleanShutterDiameter)
                    }
                }
            }
        }
    }

    // ---- Превью: всегда в одном месте дерева, поэтому при повороте не пересоздаётся ----
    val preview: @Composable () -> Unit = {
        when {
            !hasPermission -> Text("Нужно разрешение на камеру", color = Color.White)
            plan == null -> Text(planError ?: "Камеры не найдены", color = Color.White)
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
            val availableCameraWidth = maxWidth
            val cleanLandscapeRailWidth = landscapeCameraRailWidth(availableCameraWidth)
            val portraitSettingsBounds = portraitSettingsLayoutBounds(maxHeight)
            val portraitThumbnailBounds = cleanPortraitThumbnailBounds(
                screenWidthDp = availableCameraWidth,
                contentHeightDp = maxHeight,
                previewAspect = documentViewportAspect ?: 0.75f,
                controlBarHeight = cleanControlBarHeight,
            )
            Box(
                Modifier.fillMaxSize().then(
                    when {
                        cameraSettingsVisible && landscape -> Modifier
                        cameraSettingsVisible -> Modifier.padding(
                            top = portraitSettingsBounds.topPanelHeight,
                            bottom = portraitSettingsBounds.bottomPanelHeight,
                        )
                        landscape -> Modifier.padding(end = cleanLandscapeRailWidth)
                        else -> Modifier.padding(bottom = cleanControlBarHeight)
                    },
                ),
                contentAlignment = if (landscape) Alignment.CenterStart else Alignment.Center,
            ) { preview() }

            if (landscape) {
                if (cameraSettingsVisible) {
                    Column(
                        Modifier.align(Alignment.CenterEnd).width(230.dp).fillMaxHeight()
                            .background(Color.Black.copy(alpha = 0.6f)).padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(
                            Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            closeBtn()
                            settingsVisibilityBtn()
                            diagBtn()
                            lensBtn()
                            flashBtn()
                            focusBtn()
                            overlayBtn()
                            captureModeBtn()
                            photoFormatBtn()
                            documentControls()
                            pdfSettingsBtn()
                            pdfSessionControls()
                            cleanSw()
                            Spacer(Modifier.height(8.dp))
                            infoTexts()
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            thumb(56.dp, 56.dp)
                            Spacer(Modifier.width(2.dp))
                            orientationLockBtn()
                            Spacer(Modifier.width(2.dp))
                            shutter(104.dp)
                        }
                    }
                } else {
                    BoxWithConstraints(
                        Modifier.align(Alignment.CenterEnd).width(cleanLandscapeRailWidth).fillMaxHeight()
                            .background(Color.Black.copy(alpha = 0.24f)).padding(8.dp),
                    ) {
                        val landscapeShutterDiameter = minOf(
                            CLEAN_CAMERA_SHUTTER_DIAMETER,
                            maxOf(CLEAN_ORIENTATION_LOCK_SIZE, maxWidth),
                        )
                        val landscapeControls = cleanLandscapeControlsLayout(maxWidth, landscapeShutterDiameter)
                        val controlHeight = landscapeControls.controlsHeight
                        val thumbnailReservedHeight = controlHeight + 8.dp + if (shots.isNotEmpty()) 12.dp else 0.dp
                        val thumbnailBounds = fitA4ThumbnailBounds(
                            availableWidth = maxWidth,
                            availableHeight = (maxHeight - thumbnailReservedHeight).coerceAtLeast(0.dp),
                            landscape = true,
                        )
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Spacer(Modifier.weight(1f))
                            if (shots.isNotEmpty()) {
                                thumb(thumbnailBounds.width, thumbnailBounds.height)
                                Spacer(Modifier.height(12.dp))
                            }
                            when (landscapeControls.mode) {
                                CleanLandscapeControlsMode.SINGLE_ROW -> Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    orientationLockBtn()
                                    shutter(landscapeShutterDiameter)
                                    settingsVisibilityBtn()
                                }
                                CleanLandscapeControlsMode.LOCK_AND_SHUTTER_ROW -> Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP),
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP), verticalAlignment = Alignment.CenterVertically) {
                                        orientationLockBtn()
                                        shutter(landscapeShutterDiameter)
                                    }
                                    settingsVisibilityBtn()
                                }
                                CleanLandscapeControlsMode.VERTICAL_STACK -> Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(CLEAN_CAMERA_CONTROL_GAP),
                                ) {
                                    shutter(landscapeShutterDiameter)
                                    orientationLockBtn()
                                    settingsVisibilityBtn()
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            } else {
                if (cameraSettingsVisible) {
                    Column(
                        Modifier.align(Alignment.TopCenter).fillMaxWidth()
                            .heightIn(max = portraitSettingsBounds.topPanelHeight)
                            .background(Color.Black.copy(alpha = 0.5f))
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            closeBtn()
                            Spacer(Modifier.weight(1f))
                            settingsVisibilityBtn()
                            diagBtn()
                        }
                        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) { lensBtn() }
                            flashBtn()
                        }
                        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            focusBtn()
                            Spacer(Modifier.width(8.dp))
                            overlayBtn()
                        }
                    }
                    Column(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .heightIn(max = portraitSettingsBounds.bottomPanelHeight)
                            .background(Color.Black.copy(alpha = 0.5f)).padding(4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val compactShutter = portraitSettingsBounds.shutterDiameter
                        val footerHeight = maxOf(compactShutter, 48.dp)
                        Column(
                            Modifier.fillMaxWidth()
                                .heightIn(max = (portraitSettingsBounds.bottomPanelHeight - footerHeight - 8.dp).coerceAtLeast(0.dp))
                                .verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            cleanSw()
                            infoTexts()
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) { captureModeBtn() }
                                if (captureMode == CameraOutputMode.PHOTO) {
                                    Spacer(Modifier.width(6.dp))
                                    photoFormatBtn()
                                } else {
                                    Spacer(Modifier.width(6.dp))
                                    pdfSettingsBtn()
                                }
                            }
                            documentControls()
                            pdfSessionControls()
                            if (availableCameraWidth < 240.dp) orientationLockBtn()
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            thumb(48.dp, 48.dp)
                            Spacer(Modifier.width(8.dp))
                            if (availableCameraWidth >= 240.dp) {
                                orientationLockBtn()
                                Spacer(Modifier.width(8.dp))
                            }
                            Spacer(Modifier.weight(1f))
                            shutter(compactShutter)
                        }
                    }
                } else {
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) { cleanBottomBar(portraitThumbnailBounds) }
                }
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
                    runCatching { DocumentFile.fromSingleUri(ctx, item.uri)?.delete() }
                    val i = shots.indexOf(item)
                    shots.remove(item)
                    reviewIdx = if (shots.isEmpty()) null else i.coerceIn(0, shots.lastIndex)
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
            onName = { scope.launch { store.setCameraOverlayName(it) } },
            onPosition = { scope.launch { store.setCameraOverlayPosition(it) } },
            onFontSize = { scope.launch { store.setCameraOverlayFontSize(it) } },
            onDismiss = { showOverlayDialog = false },
        )
    }
    if (showPdfSettings) {
        PdfSettingsDialog(
            codec = pdfCodec,
            quality = pdfQuality,
            locked = (captureMode == CameraOutputMode.PDF_MULTI_PAGE && pdfPages.isNotEmpty()) || controller.busy || isFinalizingPdf,
            onCodec = { pdfCodec = it },
            onQuality = { pdfQuality = it },
            onDismiss = { showPdfSettings = false },
        )
    }
    if (showDiscardPdfPrompt) {
        AlertDialog(
            onDismissRequest = { showDiscardPdfPrompt = false },
            title = { Text("Удалить черновик PDF?") },
            text = { Text("Будут удалены все ${pdfPages.size} временных страниц. Файл PDF создан не будет.") },
            confirmButton = {
                PButton(onClick = { discardPdfSession() }) { Text("Удалить страницы", color = Color(0xFFFF8A80)) }
            },
            dismissButton = { PButton(onClick = { showDiscardPdfPrompt = false }) { Text("Продолжить") } },
        )
    }
    if (showExitPdfPrompt) {
        AlertDialog(
            onDismissRequest = { showExitPdfPrompt = false },
            title = { Text("PDF ещё не сохранён") },
            text = { Text("В документе ${pdfPages.size} страниц. Перед выходом сохраните его или удалите черновик.") },
            confirmButton = {
                PButton(onClick = { showExitPdfPrompt = false; finishPdfSession(exitAfterSave = true) }) {
                    Text("Сохранить и выйти")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PButton(onClick = { showExitPdfPrompt = false }) { Text("Остаться") }
                    PButton(onClick = { discardPdfSession(); activity.finish() }) {
                        Text("Удалить и выйти", color = Color(0xFFFF8A80))
                    }
                }
            },
        )
    }
}

@Composable
private fun PdfSettingsDialog(
    codec: PdfJpegCodec,
    quality: Int,
    locked: Boolean,
    onCodec: (PdfJpegCodec) -> Unit,
    onQuality: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var codecMenu by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Сжатие страниц PDF") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Страницы сохраняются как стандартный JPEG внутри PDF. Выберите кодек и качество; это не меняет обычный режим фото.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Box {
                    PButton(onClick = { codecMenu = true }, enabled = !locked) {
                        Text("Кодек: ${codec.title}", color = Color.White)
                    }
                    DropdownMenu(expanded = codecMenu, onDismissRequest = { codecMenu = false }) {
                        PdfJpegCodec.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.title) },
                                onClick = { onCodec(option); codecMenu = false },
                                enabled = !locked,
                            )
                        }
                    }
                }
                Text("Качество: $quality", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = quality.toFloat(),
                    onValueChange = { onQuality((it + 0.5f).toInt().coerceIn(60, 100)) },
                    valueRange = 60f..100f,
                    steps = 39,
                    enabled = !locked,
                )
                if (locked) {
                    Text("Параметры зафиксированы до завершения текущего многостраничного PDF.", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { PButton(onClick = onDismiss) { Text("Готово") } },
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
    onName: (String) -> Unit,
    onPosition: (CameraOverlayPosition) -> Unit,
    onFontSize: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var positionMenu by remember { mutableStateOf(false) }
    var fontSize by remember(settings.fontSizeSp) { mutableFloatStateOf(settings.fontSizeSp.toFloat()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Надпись на снимке") },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Впечатывать в фото", modifier = Modifier.weight(1f))
                    Switch(checked = settings.enabled, onCheckedChange = onEnabled)
                }
                Text(
                    "При включении текст становится частью изображения и останется на снимке после сжатия или отправки.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(Modifier.padding(vertical = 2.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Дата и время", modifier = Modifier.weight(1f))
                    Checkbox(checked = settings.showDateTime, onCheckedChange = onDateTime)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Добавить имя и фамилию", modifier = Modifier.weight(1f))
                    Checkbox(checked = settings.showName, onCheckedChange = onNameEnabled)
                }
                if (settings.showName) {
                    OutlinedTextField(
                        value = settings.name,
                        onValueChange = onName,
                        label = { Text("Имя и фамилия") },
                        singleLine = true,
                        supportingText = { Text("Имя хранится локально; при включённой надписи оно будет видно на снимках.") },
                        colors = themedFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text("Расположение", style = MaterialTheme.typography.titleSmall)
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
                Text("Размер шрифта: ${fontSize.toInt()} sp", style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = fontSize,
                    onValueChange = { fontSize = it },
                    onValueChangeFinished = { onFontSize(fontSize.toInt().coerceIn(12, 36)) },
                    valueRange = 12f..36f,
                    steps = 23,
                )
                Text("Эти настройки применяются к новым снимкам встроенной камеры.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { PButton(onClick = onDismiss) { Text("Готово") } },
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
        title = { Text("Разрешение снимка") },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp)) {
                item {
                    Row(Modifier.fillMaxWidth().clickable(onClick = onCustom).padding(vertical = 14.dp)) {
                        Text(
                            "Свой размер… (любые пропорции)" + if (current is Resolution.Custom) "  ✓ ${current.width}×${current.height}" else "",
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
        confirmButton = { PButton(onClick = onDismiss) { Text("Закрыть") } },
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
        title = { Text("Свой размер") },
        text = {
            Column {
                Text(
                    "Кадр обрезается по центру до нужных пропорций и уменьшается до размера. Больше, чем есть в кадре, не получится.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Row {
                    OutlinedTextField(
                        value = w, onValueChange = { w = it.filter(Char::isDigit).take(4) },
                        label = { Text("Ширина") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = themedFieldColors(), modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedTextField(
                        value = h, onValueChange = { h = it.filter(Char::isDigit).take(4) },
                        label = { Text("Высота") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = themedFieldColors(), modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("Пропорции (длинная сторона сохраняется):", style = MaterialTheme.typography.bodySmall)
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
            PButton(onClick = { onApply(wi!!, hi!!) }, enabled = valid) { Text("Применить") }
        },
        dismissButton = { PButton(onClick = onDismiss) { Text("Отмена") } },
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
            PButton(onClick = onClose) { Text("← Назад", color = Color.White) }
            Spacer(Modifier.weight(1f))
            PText("${index + 1}/${shots.size} · $sizeKb КБ", color = Color.White, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            PButton(onClick = { confirm = true }) { Text("Удалить", color = Color(0xFFFF8A80)) }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.5f)).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PButton(onClick = { onIndex(index - 1) }, enabled = index > 0) { Text("◀", color = Color.White) }
            Spacer(Modifier.weight(1f))
            PText("Свайп: листать · двойное касание: увеличить", color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            PButton(onClick = { onIndex(index + 1) }, enabled = index < shots.lastIndex) { Text("▶", color = Color.White) }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Удалить снимок?") },
            text = { Text("Файл будет удалён из папки.") },
            confirmButton = { PButton(onClick = { confirm = false; onDelete(uri) }) { Text("Удалить") } },
            dismissButton = { PButton(onClick = { confirm = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun DiagScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val report = remember { CameraDiagnostics.report(ctx) }
    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PButton(onClick = onBack) { Text("← Назад", color = Color.White) }
            Spacer(Modifier.weight(1f))
            PButton(onClick = {
                val cm = ctx.getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("camera report", report))
                Toast.makeText(ctx, "Скопировано", Toast.LENGTH_SHORT).show()
            }) { Text("Копировать", color = Color.White) }
        }
        PText("Диагностика камер", style = MaterialTheme.typography.titleMedium, color = Color.White)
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
