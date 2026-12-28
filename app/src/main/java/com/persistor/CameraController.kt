package com.persistor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.documentfile.provider.DocumentFile
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Размер снимка: Native — размер, который отдаёт сама камера; Custom — любой размер с обрезкой по центру. */
sealed interface Resolution {
    val width: Int
    val height: Int

    data class Native(override val width: Int, override val height: Int) : Resolution
    data class Custom(override val width: Int, override val height: Int) : Resolution

    fun encode(): String = (if (this is Native) "N" else "C") + "${width}x${height}"

    companion object {
        fun decode(s: String?): Resolution? {
            if (s == null || s.length < 4) return null
            val parts = s.substring(1).split("x")
            if (parts.size != 2) return null
            val w = parts[0].toIntOrNull() ?: return null
            val h = parts[1].toIntOrNull() ?: return null
            return when (s[0]) {
                'N' -> Native(w, h)
                'C' -> Custom(w, h)
                else -> null
            }
        }
    }
}

/** Объектив: openId — какую камеру открываем, physicalId — физический объектив внутри логической камеры. */
data class Lens(val label: String, val openId: String, val physicalId: String?, val eq: Double?)

data class CameraPlan(
    val previewSize: Size,
    val captureSize: Size,
    val outputSize: Size,
    val cropAspect: Float?,
    val resolution: Resolution,
    val sensorOrientation: Int,
    val flashAvailable: Boolean,
) {
    /** Соотношение сторон превью в вертикальном положении телефона (ширина / высота). */
    val uprightAspect: Float
        get() = if (sensorOrientation % 180 == 0)
            previewSize.width.toFloat() / previewSize.height
        else
            previewSize.height.toFloat() / previewSize.width
}

/**
 * Съёмка через Camera2: без расширений производителя (ночной режим, HDR, «улучшайзеры» не включаются).
 * Вспышка: выключена или постоянно включена (режим фонарика).
 */
class CameraController(
    private val context: Context,
    private val onError: (String) -> Unit,
    private val onSaved: (String, Uri) -> Unit,
    private val onPdfBitmapCaptured: (Bitmap, CameraOutputMode, File?, () -> Unit) -> Unit,
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("persistor-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val imageProcessingExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "PersistorImageProcessing").apply { priority = Thread.NORM_PRIORITY }
    }

    @Volatile var saveDir: Uri? = null
    var busy by mutableStateOf(false)
        private set
    var cameraReady by mutableStateOf(false)
        private set
    var manualFocus by mutableStateOf(false)
        private set
    var documentStatus by mutableStateOf<String?>(null)
        private set

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var chars: CameraCharacteristics? = null
    private var planInUse: CameraPlan? = null
    private var lensInUse: Lens? = null
    private var textureInUse: SurfaceTexture? = null
    private var active = false
    private var gen = 0

    @Volatile var outputMode: CameraOutputMode = CameraOutputMode.PHOTO
    @Volatile var documentSettings: DocumentCaptureSettings = DocumentCaptureSettings()
    @Volatile var pdfCaptureSettings: PdfCaptureSettings = PdfCaptureSettings()
    @Volatile var documentFrame: DocumentFrame? = null
    @Volatile var documentViewportAspect: Float? = null
    @Volatile var photoFormat: CompressionMethod = CompressionMethod.ANDROID
    @Volatile private var torch = false
    @Volatile private var clean = true
    @Volatile private var latestDeviceAngle = 0
    @Volatile private var pendingAngle = 0
    @Volatile private var pendingAngleLocked = false
    @Volatile private var pendingOutputDimensions: Pair<Int, Int>? = null
    @Volatile private var pendingOutputMode: CameraOutputMode = CameraOutputMode.PHOTO
    @Volatile private var pendingPdfCaptureSettings: PdfCaptureSettings = PdfCaptureSettings()
    @Volatile private var pendingDocumentFrame: DocumentFrame? = null
    @Volatile private var pendingPhotoFormat: CompressionMethod = CompressionMethod.ANDROID
    @Volatile var overlaySettings: CameraOverlaySettings = CameraOverlaySettings()
    @Volatile private var pendingOverlaySettings = CameraOverlaySettings()
    @Volatile private var pendingCaptureTime = 0L
    @Volatile private var activeCaptureLogFile: File? = null
    @Volatile private var pendingOrientationUnlock: (() -> Unit)? = null
    @Volatile private var waitingLock = false
    @Volatile private var focusRect: MeteringRectangle? = null

    // ---------- Список объективов ----------

    private data class Cand(val lens: Lens, val sensor: String)

    /**
     * Задние объективы: перечисленные системой и «скрытые» ID 2..9, которые Motorola не показывает в списке,
     * но которые открываются. Дубликаты (тот же объектив под другим ID) отбрасываются.
     */
    fun lenses(): List<Lens> {
        val cands = mutableListOf<Cand>()
        val listed = manager.cameraIdList.toSet()

        fun add(id: String, physical: String?, c: CameraCharacteristics, logical: Boolean = false) {
            val eq = eqMm(c)
            val sz = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val label = context.getString(
                R.string.camera_lens_label,
                physical ?: id,
                mmText(eq),
                if (logical) context.getString(R.string.camera_lens_logical_suffix) else "",
            )
            cands += Cand(Lens(label, id, physical, eq), "${eq?.roundToInt()}|${sz?.width}|${sz?.height}")
        }

        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) continue
            val phys = c.physicalCameraIds
            add(id, null, c, logical = phys.isNotEmpty())
            for (p in phys.sorted()) {
                val pc = runCatching { manager.getCameraCharacteristics(p) }.getOrNull() ?: continue
                add(id, p, pc)
            }
        }
        for (n in 2..9) {
            val id = n.toString()
            if (id in listed) continue
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) continue
            add(id, null, c)
        }

        val seen = HashSet<String>()
        val unique = cands.filter { seen.add(it.sensor) }.map { it.lens }
        return unique.sortedBy { it.eq ?: 999.0 }
    }

    private fun eqMm(c: CameraCharacteristics): Double? {
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sz = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return f.toDouble() * 43.27 / hypot(sz.width.toDouble(), sz.height.toDouble())
    }

    private fun mmText(eq: Double?): String {
        if (eq == null) return context.getString(R.string.camera_lens_focal_length_unknown)
        val type = when {
            eq < 20 -> R.string.camera_lens_type_ultrawide
            eq < 40 -> R.string.camera_lens_type_main
            else -> R.string.camera_lens_type_tele
        }
        return context.getString(R.string.camera_lens_focal_length, eq.roundToInt(), context.getString(type))
    }

    // ---------- Размеры и план съёмки ----------

    /** Все размеры JPEG, которые камера отдаёт напрямую (как список в TimeStamp Camera). */
    fun nativeSizes(lens: Lens): List<Size> {
        val c = manager.getCameraCharacteristics(lens.physicalId ?: lens.openId)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        return map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            .sortedWith(compareByDescending<Size> { it.width }.thenByDescending { it.height })
    }

    fun plan(lens: Lens, res: Resolution): CameraPlan {
        val sizeChars = manager.getCameraCharacteristics(lens.physicalId ?: lens.openId)
        val openChars = manager.getCameraCharacteristics(lens.openId)
        val map = sizeChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error(context.getString(R.string.camera_error_size_list_unavailable))
        fun area(s: Size) = s.width.toLong() * s.height

        val jpeg = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        require(jpeg.isNotEmpty()) { context.getString(R.string.camera_error_jpeg_sizes_unavailable) }
        val base43 = jpeg.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f }
            .maxByOrNull(::area) ?: jpeg.maxByOrNull(::area)!!

        val capture: Size
        val output: Size
        val crop: Float?
        when (res) {
            is Resolution.Native -> {
                val reqAspect = res.width.toFloat() / res.height
                val reqArea = res.width.toLong() * res.height
                capture = jpeg.firstOrNull { it.width == res.width && it.height == res.height }
                    ?: jpeg.filter { abs(it.width.toFloat() / it.height - reqAspect) < 0.02f }
                        .minByOrNull { abs(area(it) - reqArea) }
                    ?: base43
                output = capture
                crop = null
            }
            is Resolution.Custom -> {
                capture = base43
                output = Size(res.width, res.height)
                crop = res.width.toFloat() / res.height
            }
        }

        // Превью подбираем под пропорции снимка, чтобы кадр на экране совпадал с кадром на фото
        val ratio = capture.width.toFloat() / capture.height
        val previews = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        require(previews.isNotEmpty()) { context.getString(R.string.camera_error_preview_sizes_unavailable) }
        val preview = previews.filter { it.width <= 1920 }
            .sortedWith(
                compareBy<Size> { (abs(it.width.toFloat() / it.height - ratio) * 100).roundToInt() }
                    .thenByDescending { area(it) }
            ).firstOrNull() ?: previews.first()

        return CameraPlan(
            previewSize = preview,
            captureSize = capture,
            outputSize = output,
            cropAspect = crop,
            resolution = res,
            sensorOrientation = sizeChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            flashAvailable = openChars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
        )
    }

    // ---------- Открытие и закрытие ----------

    @SuppressLint("MissingPermission")
    fun open(lens: Lens, plan: CameraPlan, texture: SurfaceTexture) {
        // Skip only when the same surface is already streaming. After lock/unlock
        // cameraReady may be false while the guard fields still match — reopen then.
        if (active && cameraReady && textureInUse === texture && lensInUse == lens && planInUse == plan) return
        close()
        active = true
        val g = ++gen
        planInUse = plan
        lensInUse = lens
        textureInUse = texture
        try {
            chars = manager.getCameraCharacteristics(lens.openId)
            manager.openCamera(lens.openId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (g != gen) { device.close(); return }
                    camera = device
                    startSession(device, lens, plan, texture, g)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (g == gen) {
                        camera = null
                        cameraReady = false
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (g == gen) {
                        camera = null
                        cameraReady = false
                        onError(context.getString(R.string.camera_error_camera_code, error))
                    }
                }
            }, handler)
        } catch (e: Exception) {
            onError(context.getString(R.string.camera_error_open_camera, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun startSession(device: CameraDevice, lens: Lens, plan: CameraPlan, texture: SurfaceTexture, g: Int) {
        try {
            texture.setDefaultBufferSize(plan.previewSize.width, plan.previewSize.height)
            val surface = Surface(texture)
            previewSurface = surface
            val r = ImageReader.newInstance(plan.captureSize.width, plan.captureSize.height, ImageFormat.JPEG, 2)
            r.setOnImageAvailableListener({ onImage(it) }, handler)
            reader = r

            val outs = listOf(OutputConfiguration(surface), OutputConfiguration(r.surface))
            if (lens.physicalId != null) outs.forEach { it.setPhysicalCameraId(lens.physicalId) }

            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (g != gen) { s.close(); return }
                        session = s
                        try {
                            startPreview(device, surface)
                            cameraReady = true
                        } catch (e: Exception) {
                            cameraReady = false
                            onError(context.getString(R.string.camera_error_start_preview, e.message ?: e.javaClass.simpleName))
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (g == gen) {
                            cameraReady = false
                            onError(context.getString(R.string.camera_error_configure_camera))
                        }
                    }
                }
            )
            device.createCaptureSession(cfg)
        } catch (e: Exception) {
            onError(context.getString(R.string.camera_error_create_session, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun startPreview(device: CameraDevice, surface: Surface) {
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(surface)
        applyCommon(b)
        previewBuilder = b
        session?.setRepeatingRequest(b.build(), previewCallback, handler)
    }

    fun close() {
        active = false
        cameraReady = false
        gen++
        handler.removeCallbacks(afTimeout)
        waitingLock = false
        busy = false
        completePendingOrientationLock()
        manualFocus = false
        focusRect = null
        runCatching { session?.close() }
        session = null
        runCatching { camera?.close() }
        camera = null
        runCatching { reader?.close() }
        reader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        previewBuilder = null
        textureInUse = null
    }

    /** Закрывает камеру, только если уничтожена именно та текстура, на которую она сейчас выводит превью. */
    fun closeIfTexture(t: SurfaceTexture) {
        if (textureInUse === t) close()
    }

    fun release() {
        close()
        imageProcessingExecutor.shutdown()
        thread.quitSafely()
    }

    // ---------- Настройки ----------

    fun setTorch(on: Boolean) { torch = on; updateRepeating() }
    fun setClean(on: Boolean) { clean = on; updateRepeating() }

    private fun updateRepeating() {
        val b = previewBuilder ?: return
        val s = session ?: return
        try {
            applyCommon(b)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            // сессия могла закрыться — игнорируем
        }
    }

    private fun CameraCharacteristics.has(key: CameraCharacteristics.Key<IntArray>, v: Int): Boolean =
        get(key)?.contains(v) == true

    /** Общие параметры для превью и снимка. «Чистая» обработка просит у камеры минимум шумодава и резкости. */
    private fun applyCommon(b: CaptureRequest.Builder) {
        val c = chars ?: return
        val afModes = CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
        val rect = focusRect
        if (manualFocus && rect != null && c.has(afModes, CameraMetadata.CONTROL_AF_MODE_AUTO)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            if ((c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
            }
            if ((c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) {
                b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            }
        } else if (c.has(afModes, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_EFFECT_MODE, CameraMetadata.CONTROL_EFFECT_MODE_OFF)
        b.set(
            CaptureRequest.FLASH_MODE,
            if (torch && planInUse?.flashAvailable == true) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        )
        if (c.has(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        if (clean) {
            val nr = CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
            when {
                c.has(nr, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) ->
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
                c.has(nr, CameraMetadata.NOISE_REDUCTION_MODE_OFF) ->
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            }
            if (c.has(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CameraMetadata.EDGE_MODE_OFF)) {
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            }
            if (c.has(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)) {
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF)
            }
        }
    }

    // ---------- Фокус по касанию ----------

    /**
     * u, v: точка касания в видимом превью (0..1, от левого верхнего угла).
     * displayRotation: Surface.ROTATION_* текущего экрана. Касание пересчитывается в координаты сенсора.
     */
    fun focusAt(u: Float, v: Float, displayRotation: Int) {
        val b = previewBuilder ?: return
        val s = session ?: return
        val c = chars ?: return
        val plan = planInUse ?: return
        val act = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val rotDeg = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        // Поворот, который нужно применить к кадру сенсора, чтобы получить картинку на экране
        val t = ((plan.sensorOrientation - rotDeg) % 360 + 360) % 360
        val (sx, sy) = when (t) {
            0 -> u to v
            90 -> v to (1f - u)
            180 -> (1f - u) to (1f - v)
            else -> (1f - v) to u
        }
        // Видимая часть сенсора: поток может быть обрезан по центру под другие пропорции
        val arAct = act.width().toFloat() / act.height()
        val arStream = plan.previewSize.width.toFloat() / plan.previewSize.height
        var fw = 1f
        var fh = 1f
        if (arStream > arAct) fh = arAct / arStream else if (arStream < arAct) fw = arStream / arAct
        val ax = (1f - fw) / 2f + sx.coerceIn(0f, 1f) * fw
        val ay = (1f - fh) / 2f + sy.coerceIn(0f, 1f) * fh

        val half = (minOf(act.width(), act.height()) * 0.08f).toInt().coerceAtLeast(8)
        val cx = (ax * act.width()).toInt()
        val cy = (ay * act.height()).toInt()
        val x = (cx - half).coerceIn(0, (act.width() - 2 * half).coerceAtLeast(0))
        val y = (cy - half).coerceIn(0, (act.height() - 2 * half).coerceAtLeast(0))
        focusRect = MeteringRectangle(x, y, 2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        manualFocus = true

        try {
            applyCommon(b)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), previewCallback, handler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            onError(context.getString(R.string.camera_error_focus, e.message ?: e.javaClass.simpleName))
        }
    }

    /** Возврат к непрерывному автофокусу. */
    fun resetFocus() {
        manualFocus = false
        focusRect = null
        try {
            val dev = camera
            val sf = previewSurface
            if (dev != null && sf != null) startPreview(dev, sf)
        } catch (e: Exception) {
            // игнорируем
        }
    }

    // ---------- Съёмка ----------

    private val afTimeout = Runnable {
        if (waitingLock) {
            waitingLock = false
            captureStill()
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (!waitingLock) return
            val af = result.get(CaptureResult.CONTROL_AF_STATE)
            if (af == null ||
                af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            ) {
                waitingLock = false
                handler.removeCallbacks(afTimeout)
                captureStill()
            }
        }
    }

    /** deviceAngle: положение телефона по датчику (0/90/180/270), не зависит от автоповорота экрана. */
    fun updateDeviceAngle(deviceAngle: Int) {
        latestDeviceAngle = deviceAngle.mod(360)
    }

    fun takePicture(deviceAngle: Int, lockedAngle: Int? = null, onLockConsumed: () -> Unit = {}) {
        if (busy) return
        val s = session
        val b = previewBuilder
        if (s == null || b == null) {
            if (lockedAngle != null) onLockConsumed()
            return
        }
        busy = true
        pendingOutputMode = outputMode
        pendingPdfCaptureSettings = pdfCaptureSettings
        pendingDocumentFrame = documentFrame
        pendingPhotoFormat = photoFormat
        val captureLogFile = AppLogStore.create(context, AppLogType.CAMERA, context.getString(R.string.camera_log_capture_started))
        activeCaptureLogFile = captureLogFile
        AppLogStore.append(
            captureLogFile,
            "INFO",
            context.getString(
                R.string.camera_log_capture_metadata,
                pendingOutputMode.name,
                pendingPdfCaptureSettings.style.name,
                OpenCvRuntime.ensureLoaded(),
                "${planInUse?.captureSize?.width}x${planInUse?.captureSize?.height}",
            ),
        )
        updateDeviceAngle(deviceAngle)
        synchronized(this) {
            pendingAngleLocked = lockedAngle != null
            pendingAngle = captureAngle(latestDeviceAngle, lockedAngle)
            pendingOrientationUnlock = onLockConsumed.takeIf { lockedAngle != null }
        }
        pendingOutputDimensions = planInUse?.outputDimensionsForDeviceAngle(pendingAngle)
        pendingOverlaySettings = overlaySettings
        pendingCaptureTime = System.currentTimeMillis()
        waitingLock = true
        AppLogStore.append(captureLogFile, "INFO", context.getString(R.string.camera_log_focus_started, pendingAngle))
        try {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), previewCallback, handler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            handler.postDelayed(afTimeout, 2000)
        } catch (e: Exception) {
            AppLogStore.append(captureLogFile, "ERROR", context.getString(R.string.camera_log_focus_failed, e.message ?: e.javaClass.simpleName))
            busy = false
            waitingLock = false
            completePendingOrientationLock()
            onError(context.getString(R.string.camera_error_focus, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun captureStill() {
        val dev = camera
        val s = session
        val r = reader
        if (dev == null || s == null || r == null) {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_camera_unavailable))
            busy = false
            completePendingOrientationLock()
            return
        }
        try {
            // Keep a locked one-shot angle throughout autofocus; otherwise use the latest sensor angle.
            if (!pendingAngleLocked) pendingAngle = latestDeviceAngle
            pendingOutputDimensions = planInUse?.outputDimensionsForDeviceAngle(pendingAngle)
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(r.surface)
            applyCommon(b)
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientationDegrees(planInUse?.sensorOrientation ?: 90, pendingAngle))
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    unlockFocus()
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_capture_failed, failure.reason))
                    busy = false
                    completePendingOrientationLock()
                    onError(context.getString(R.string.camera_error_capture_code, failure.reason))
                    unlockFocus()
                }
            }, handler)
        } catch (e: Exception) {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_take_photo_failed, e.message ?: e.javaClass.simpleName))
            busy = false
            completePendingOrientationLock()
            onError(context.getString(R.string.camera_error_take_photo, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun unlockFocus() {
        val b = previewBuilder ?: return
        val s = session ?: return
        try {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            s.capture(b.build(), previewCallback, handler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            // сессия могла закрыться — игнорируем
        }
    }

    private fun onImage(r: ImageReader) {
        val image = try { r.acquireNextImage() } catch (e: Exception) { null }
        if (image == null) {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_frame_unavailable))
            busy = false
            completePendingOrientationLock()
            return
        }
        val bytes = try {
            val buf = image.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } catch (failure: Throwable) {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_read_frame_failed, failure.message ?: failure.javaClass.simpleName))
            busy = false
            completePendingOrientationLock()
            onError(context.getString(R.string.camera_error_read_frame, failure.message ?: failure.javaClass.simpleName))
            return
        } finally {
            image.close()
        }
        AppLogStore.append(activeCaptureLogFile, "INFO", context.getString(R.string.camera_log_frame_received, bytes.size))
        val captureLogFile = activeCaptureLogFile
        try {
            imageProcessingExecutor.execute { processCapturedImage(bytes, captureLogFile) }
        } catch (failure: Exception) {
            AppLogStore.append(captureLogFile, "ERROR", context.getString(R.string.camera_log_processing_start_failed, failure.message ?: failure.javaClass.simpleName))
            busy = false
            completePendingOrientationLock()
            onError(context.getString(R.string.camera_error_start_processing, failure.message ?: failure.javaClass.simpleName))
        }
    }

    private fun processCapturedImage(bytes: ByteArray, captureLogFile: File?) {
        var deferredBusyReset = false
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            val plan = planInUse
            if (pendingOutputMode.isPdf) {
                AppLogStore.append(captureLogFile, "INFO", context.getString(R.string.camera_log_pdf_bitmap_start))
                val bitmap = preparePdfBitmap(bytes, plan, documentSettings, captureLogFile)
                AppLogStore.append(captureLogFile, "INFO", context.getString(R.string.camera_log_pdf_bitmap_ready, bitmap.width, bitmap.height))
                deferredBusyReset = true
                try {
                    onPdfBitmapCaptured(bitmap, pendingOutputMode, captureLogFile) {
                        AppLogStore.append(
                            captureLogFile,
                            "INFO",
                            context.getString(R.string.camera_log_capture_completed, android.os.SystemClock.elapsedRealtime() - startedAt),
                        )
                        busy = false
                    }
                } catch (failure: Throwable) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    deferredBusyReset = false
                    throw failure
                }
            } else {
                AppLogStore.append(captureLogFile, "INFO", context.getString(R.string.camera_log_photo_processing_started))
                val outputFormat = pendingPhotoFormat
                val output = if (documentSettings.enabled) {
                    try {
                        val result = DocumentImageProcessor.processJpeg(
                            jpeg = bytes,
                            profile = documentSettings.profile,
                            stamp = pendingOverlaySettings,
                            timestampMillis = pendingCaptureTime,
                            fitByteTarget = true,
                            frame = pendingDocumentFrame,
                            manualViewportAspect = documentViewportAspect,
                            cleanupPaper = documentSettings.cleanupPaper,
                            outputFormat = outputFormat,
                            cacheDir = context.cacheDir,
                        )
                        val cleanupMessage = if (documentSettings.cleanupPaper && !result.cleanupApplied) {
                            context.getString(R.string.camera_status_paper_not_cleaned)
                        } else ""
                        val targetMessage = if (result.targetReached == false) {
                            context.getString(R.string.camera_status_size_target_missed)
                        } else ""
                        documentStatus = context.getString(
                            R.string.camera_status_document,
                            result.width,
                            result.height,
                            result.bytes.size / 1024,
                            context.getString(outputFormat.labelRes),
                            cleanupMessage,
                            targetMessage,
                        )
                        result.bytes
                    } catch (failure: OutOfMemoryError) {
                        documentStatus = context.getString(R.string.camera_status_memory_fallback)
                        if (outputFormat == CompressionMethod.ANDROID) {
                            CameraOverlayRenderer.applyToJpeg(bytes, pendingOverlaySettings, pendingCaptureTime)
                        } else {
                            processOrdinaryPhoto(bytes, plan, outputFormat)
                        }
                    } catch (failure: Exception) {
                        documentStatus = context.getString(R.string.camera_status_scan_failed)
                        onError(context.getString(R.string.camera_error_process_document, failure.message ?: failure.javaClass.simpleName))
                        processOrdinaryPhoto(bytes, plan, outputFormat)
                    }
                } else {
                    processOrdinaryPhoto(bytes, plan, outputFormat)
                }
                if (!save(output, outputFormat)) return
                AppLogStore.append(
                    captureLogFile,
                    "INFO",
                    context.getString(R.string.camera_log_photo_saved, output.size, android.os.SystemClock.elapsedRealtime() - startedAt),
                )
            }
        } catch (e: OutOfMemoryError) {
            AppLogStore.append(captureLogFile, "ERROR", context.getString(R.string.camera_log_memory_error, e.message ?: e.javaClass.simpleName))
            onError(
                context.getString(
                    if (pendingOutputMode.isPdf) R.string.camera_pdf_memory_encoding else R.string.camera_error_memory_photo,
                ),
            )
        } catch (e: Exception) {
            AppLogStore.append(captureLogFile, "ERROR", context.getString(R.string.camera_log_processing_error, e.message ?: e.javaClass.simpleName))
            onError(
                context.getString(
                    if (pendingOutputMode.isPdf) R.string.camera_pdf_save_failed else R.string.camera_error_process_photo,
                    e.message ?: e.javaClass.simpleName,
                ),
            )
        } finally {
            if (!deferredBusyReset) busy = false
            completePendingOrientationLock()
        }
    }

    private fun preparePdfBitmap(
        jpeg: ByteArray,
        plan: CameraPlan?,
        scanSettings: DocumentCaptureSettings,
        captureLogFile: File?,
    ): Bitmap {
        val pdfSettings = pendingPdfCaptureSettings.takeIf { pendingOutputMode.isPdf }
        val bwPdfMode = pdfSettings != null
        val pdfMaxLongEdge = BW_PDF_LONG_EDGE.takeIf { bwPdfMode }
        val orientation = ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
        var bitmap: Bitmap? = BitmapFactory.decodeByteArray(
            jpeg,
            0,
            jpeg.size,
            BitmapFactory.Options().apply { inMutable = true },
        )         ?: error(context.getString(R.string.camera_pdf_decode_failed))

        fun replaceBitmap(next: Bitmap) {
            val previous = requireNotNull(bitmap)
            bitmap = next
            if (previous !== next && !previous.isRecycled) previous.recycle()
        }

        try {
            replaceBitmap(requireNotNull(bitmap).applyExifOrientation(orientation))
            if (scanSettings.enabled) {
                val source = requireNotNull(bitmap)
                val viewportAspect = documentViewportAspect
                    ?.takeIf { it.isFinite() && it > 0f }
                    ?: source.width.toFloat() / source.height
                val viewportFrame = pendingDocumentFrame ?: defaultDocumentFrame(
                    viewportWidth = (viewportAspect * 10_000f).roundToInt().coerceAtLeast(1),
                    viewportHeight = 10_000,
                )
                val sourceFrame = mapViewportFrameToSource(
                    viewportFrame,
                    sourceAspect = source.width.toFloat() / source.height,
                    viewportAspect = viewportAspect,
                )
                val crop = documentFrameToPixelRect(sourceFrame, source.width, source.height)
                replaceBitmap(Bitmap.createBitmap(source, crop.left, crop.top, crop.width, crop.height))
                val maxLongEdge = pdfMaxLongEdge ?: scanSettings.profile.maxLongEdge
                val beforeScale = requireNotNull(bitmap)
                val beforeWidth = beforeScale.width
                val beforeHeight = beforeScale.height
                val downscaleStartedAt = android.os.SystemClock.elapsedRealtime()
                replaceBitmap(scaleToLongEdge(beforeScale, maxLongEdge))
                if (pdfMaxLongEdge != null) {
                    AppLogStore.append(
                        captureLogFile,
                        "INFO",
                        "downscale=${android.os.SystemClock.elapsedRealtime() - downscaleStartedAt}ms " +
                            "${beforeWidth}x$beforeHeight→${requireNotNull(bitmap).width}x${requireNotNull(bitmap).height}",
                    )
                }
                if (scanSettings.cleanupPaper && !bwPdfMode) {
                    replaceBitmap(DocumentPaperCleanup.clean(requireNotNull(bitmap)))
                }
            } else if (pdfMaxLongEdge != null) {
                val beforeScale = requireNotNull(bitmap)
                val beforeWidth = beforeScale.width
                val beforeHeight = beforeScale.height
                val downscaleStartedAt = android.os.SystemClock.elapsedRealtime()
                replaceBitmap(scaleToLongEdge(beforeScale, pdfMaxLongEdge))
                AppLogStore.append(
                    captureLogFile,
                    "INFO",
                    "downscale=${android.os.SystemClock.elapsedRealtime() - downscaleStartedAt}ms " +
                        "${beforeWidth}x$beforeHeight→${requireNotNull(bitmap).width}x${requireNotNull(bitmap).height}",
                )
            } else if (plan?.resolution is Resolution.Custom) {
                val dimensions = pendingOutputDimensions ?: (plan.outputSize.width to plan.outputSize.height)
                replaceBitmap(cropResizeBitmap(requireNotNull(bitmap), dimensions.first, dimensions.second))
            }

            var prepared = requireNotNull(bitmap)
            if (pendingOverlaySettings.enabled && CameraOverlayRenderer.lines(
                    pendingOverlaySettings,
                    pendingCaptureTime,
                ).isNotEmpty()
            ) {
                if (!prepared.isMutable) {
                    val mutable = prepared.copy(Bitmap.Config.ARGB_8888, true)
                        ?: error(context.getString(R.string.camera_pdf_bitmap_failed))
                    replaceBitmap(mutable)
                    prepared = mutable
                }
                CameraOverlayRenderer.drawOnBitmap(prepared, pendingOverlaySettings, pendingCaptureTime)
            }
            val cleanupMessage = if (scanSettings.enabled && scanSettings.cleanupPaper) {
                context.getString(R.string.camera_status_paper_cleaned)
            } else ""
            documentStatus = context.getString(
                R.string.camera_status_pdf_page,
                prepared.width,
                prepared.height,
                cleanupMessage,
            )
            bitmap = null
            return prepared
        } finally {
            bitmap?.takeIf { !it.isRecycled }?.recycle()
        }
    }

    private fun scaleToLongEdge(source: Bitmap, maxLongEdge: Int): Bitmap {
        val scale = minOf(1f, maxLongEdge.toFloat() / maxOf(source.width, source.height))
        val width = (source.width * scale).roundToInt().coerceAtLeast(1)
        val height = (source.height * scale).roundToInt().coerceAtLeast(1)
        if (width == source.width && height == source.height) return source
        return Bitmap.createScaledBitmap(source, width, height, true)
    }

    private fun cropResizeBitmap(source: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap {
        require(targetWidth > 0 && targetHeight > 0) { context.getString(R.string.camera_error_custom_pdf_size) }
        val targetAspect = targetWidth.toFloat() / targetHeight
        var cropWidth = source.width
        var cropHeight = (cropWidth / targetAspect).roundToInt()
        if (cropHeight > source.height) {
            cropHeight = source.height
            cropWidth = (cropHeight * targetAspect).roundToInt()
        }
        cropWidth = cropWidth.coerceIn(1, source.width)
        cropHeight = cropHeight.coerceIn(1, source.height)
        val left = (source.width - cropWidth) / 2
        val top = (source.height - cropHeight) / 2
        val cropped = Bitmap.createBitmap(source, left, top, cropWidth, cropHeight)
        if (cropped !== source) source.recycle()

        var outputWidth = targetWidth
        var outputHeight = targetHeight
        if (outputWidth > cropWidth || outputHeight > cropHeight) {
            val factor = minOf(cropWidth.toFloat() / outputWidth, cropHeight.toFloat() / outputHeight)
            outputWidth = (outputWidth * factor).roundToInt().coerceAtLeast(1)
            outputHeight = (outputHeight * factor).roundToInt().coerceAtLeast(1)
        }
        if (outputWidth == cropped.width && outputHeight == cropped.height) return cropped
        return Bitmap.createScaledBitmap(cropped, outputWidth, outputHeight, true).also {
            if (it !== cropped) cropped.recycle()
        }
    }

    private fun processOrdinaryPhoto(bytes: ByteArray, plan: CameraPlan?, format: CompressionMethod): ByteArray {
        val sourceBytes = if (plan != null && plan.resolution is Resolution.Custom) {
            val (targetWidth, targetHeight) = pendingOutputDimensions ?: (plan.outputSize.width to plan.outputSize.height)
            PhotoProcessor.cropResize(bytes, targetWidth, targetHeight, quality = 100)
        } else bytes
        if (format == CompressionMethod.ANDROID) {
            return CameraOverlayRenderer.applyToJpeg(sourceBytes, pendingOverlaySettings, pendingCaptureTime)
        }

        val exifOrientation = ExifInterface(ByteArrayInputStream(sourceBytes)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
        val decoded = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size)
            ?: error(context.getString(R.string.camera_error_decode_format, context.getString(format.labelRes)))
        val oriented = decoded.applyExifOrientation(exifOrientation)
        val mutable = if (oriented.isMutable) oriented else
            oriented.copy(Bitmap.Config.ARGB_8888, true)
                ?: error(context.getString(R.string.camera_error_prepare_format, context.getString(format.labelRes)))
        try {
            CameraOverlayRenderer.drawOnBitmap(mutable, pendingOverlaySettings, pendingCaptureTime)
            return CameraPhotoEncoder.encode(mutable, format, quality = 95, cacheDir = context.cacheDir)
        } finally {
            if (mutable !== oriented && !mutable.isRecycled) mutable.recycle()
            if (!oriented.isRecycled) oriented.recycle()
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun completePendingOrientationLock() {
        val callback = synchronized(this) {
            pendingAngleLocked = false
            pendingOrientationUnlock.also { pendingOrientationUnlock = null }
        }
        callback?.invoke()
    }

    private fun save(bytes: ByteArray, format: CompressionMethod): Boolean {
        val dirUri = saveDir ?: run {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_photo_folder_missing))
            onError(context.getString(R.string.camera_photo_folder_not_selected))
            return false
        }
        val dir = DocumentFile.fromTreeUri(context, dirUri) ?: run {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_photo_folder_open_failed))
            onError(context.getString(R.string.camera_error_open_photo_folder))
            return false
        }
        val base = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var name = "$base.${format.extension}"
        var i = 2
        while (dir.findFile(name) != null) { name = "${base}_$i.${format.extension}"; i++ }
        val file = dir.createFile(format.mimeType, name) ?: run {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_photo_file_create_failed, name))
            onError(context.getString(R.string.camera_error_create_photo_file, name))
            return false
        }
        val out = context.contentResolver.openOutputStream(file.uri) ?: run {
            AppLogStore.append(activeCaptureLogFile, "ERROR", context.getString(R.string.camera_log_photo_file_open_failed, name))
            onError(context.getString(R.string.camera_error_write_photo_file, name))
            return false
        }
        out.use { it.write(bytes) }
        onSaved(file.name ?: name, file.uri)
        return true
    }
}
