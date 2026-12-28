package com.persistor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

private data class PdfPreviewState(
    val bitmap: Bitmap? = null,
    val pageCount: Int = 0,
    val error: String? = null,
)

@Composable
private fun JxlImagePreview(
    item: ImageItem,
    modifier: Modifier,
    contentScale: ContentScale,
    maxDimension: Int,
) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = item.uri, key2 = maxDimension) {
        value = withContext(Dispatchers.IO) {
            try {
                val decoded = context.contentResolver.openInputStream(item.uri)?.use { input ->
                    JxlEncoder.decode(input.readBytes())
                } ?: return@withContext null
                val edge = maxOf(decoded.width, decoded.height)
                if (edge <= maxDimension) decoded else {
                    val scale = maxDimension.toFloat() / edge
                    Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * scale).roundToInt().coerceAtLeast(1),
                        (decoded.height * scale).roundToInt().coerceAtLeast(1),
                        true,
                    ).also { if (it !== decoded) decoded.recycle() }
                }
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            }
        }
    }
    DisposableEffect(bitmap) {
        onDispose { bitmap?.takeUnless { it.isRecycled }?.recycle() }
    }
    if (bitmap != null && !bitmap!!.isRecycled) {
        Image(
            bitmap!!.asImageBitmap(),
            contentDescription = item.name,
            contentScale = contentScale,
            modifier = modifier,
        )
    } else {
        Box(modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF111111)), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(28.dp))
        }
    }
}

@Composable
fun FileThumbnail(
    item: ImageItem,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    if (item.isPdf) {
        Box(modifier.background(androidx.compose.ui.graphics.Color(0xFF182B46))) {
            PdfPagePreview(
                uri = item.uri,
                pageIndex = 0,
                maxDimension = 480,
                modifier = Modifier.fillMaxSize(),
            )
            Text(
                "PDF",
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                    .clip(RoundedCornerShape(4.dp)).background(androidx.compose.ui.graphics.Color(0xCC10243C)).padding(horizontal = 5.dp, vertical = 2.dp),
                color = androidx.compose.ui.graphics.Color.White,
                fontSize = 10.sp,
            )
        }
    } else if (item.isJxl) {
        JxlImagePreview(item, modifier, contentScale, maxDimension = 480)
    } else {
        AsyncImage(
            model = item.uri,
            contentDescription = item.name,
            contentScale = contentScale,
            modifier = modifier,
        )
    }
}

@Composable
fun FullScreenMediaViewer(
    items: List<ImageItem>,
    index: Int,
    onIndex: (Int) -> Unit,
    onClose: () -> Unit,
    onDelete: ((ImageItem) -> Unit)? = null,
) {
    if (items.isEmpty() || index !in items.indices) return
    val item = items[index]
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    var scale by remember(item.uri) { mutableFloatStateOf(1f) }
    var offset by remember(item.uri) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    var pdfPageIndex by remember(item.uri) { mutableIntStateOf(0) }
    var pdfPageCount by remember(item.uri) { mutableIntStateOf(1) }
    var confirmDelete by remember(item.uri) { mutableStateOf(false) }
    val currentScale = rememberUpdatedState(scale)
    val density = LocalDensity.current
    val previewWidthPx = with(density) { configuration.screenWidthDp.dp.roundToPx().coerceIn(640, 2048) }
    val previewHeightPx = with(density) { configuration.screenHeightDp.dp.roundToPx().coerceIn(960, 3072) }
    val swipeThresholdPx = with(density) { 56.dp.toPx() }
    val touchSlop = LocalViewConfiguration.current.touchSlop

    BackHandler { onClose() }

    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black).systemBarsPadding()) {
        val previewModifier = Modifier.fillMaxSize()
            .pointerInput(item.uri) {
                detectTapGestures(onDoubleTap = {
                    scale = if (scale > 1f) 1f else 3f
                    offset = androidx.compose.ui.geometry.Offset.Zero
                })
            }
            .pointerInput(item.uri, index, items.size) {
                awaitEachGesture {
                    val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                    var movement = androidx.compose.ui.geometry.Offset.Zero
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
                        movement += change.position - change.previousPosition
                        if (abs(movement.y) > touchSlop && abs(movement.y) > abs(movement.x)) {
                            horizontalSwipeAllowed = false
                        }
                        if (!pageChanged && horizontalSwipeAllowed && currentScale.value <= 1.01f &&
                            abs(movement.x) >= swipeThresholdPx && abs(movement.x) > abs(movement.y) * 1.2f
                        ) {
                            val next = if (movement.x < 0f) index + 1 else index - 1
                            if (next in items.indices) onIndex(next)
                            pageChanged = true
                        }
                    }
                }
            }
            .pointerInput(item.uri) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 8f)
                    offset = if (scale > 1f) offset + pan else androidx.compose.ui.geometry.Offset.Zero
                }
            }
            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y)

        if (item.isPdf) {
            PdfPagePreview(
                uri = item.uri,
                pageIndex = pdfPageIndex,
                maxDimension = 2400,
                onPageCount = { pdfPageCount = it.coerceAtLeast(1) },
                modifier = previewModifier,
            )
        } else if (item.isJxl) {
            JxlImagePreview(
                item = item,
                modifier = previewModifier,
                contentScale = ContentScale.Fit,
                maxDimension = maxOf(previewWidthPx, previewHeightPx),
            )
        } else {
            AsyncImage(
                model = ImageRequest.Builder(context).data(item.uri).size(previewWidthPx, previewHeightPx).allowHardware(false).build(),
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                modifier = previewModifier,
            )
        }

        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.58f)).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PButton(onClick = onClose) { Text(stringResource(R.string.back), color = androidx.compose.ui.graphics.Color.White) }
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text(item.name, color = androidx.compose.ui.graphics.Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(R.string.camera_photo_viewer_details, index + 1, items.size, item.size / 1024),
                    color = androidx.compose.ui.graphics.Color.LightGray,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (onDelete != null) PButton(onClick = { confirmDelete = true }) {
                Text(stringResource(R.string.delete), color = androidx.compose.ui.graphics.Color(0xFFFF8A80))
            }
        }

        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.62f)).padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (item.isPdf) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PButton(onClick = { pdfPageIndex = (pdfPageIndex - 1).coerceAtLeast(0) }, enabled = pdfPageIndex > 0) {
                        Text(stringResource(R.string.ui_page), color = androidx.compose.ui.graphics.Color.White)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(stringResource(R.string.preview_pdf_page, pdfPageIndex + 1, pdfPageCount), color = androidx.compose.ui.graphics.Color.White, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.weight(1f))
                    PButton(onClick = { pdfPageIndex = (pdfPageIndex + 1).coerceAtMost(pdfPageCount - 1) }, enabled = pdfPageIndex < pdfPageCount - 1) {
                        Text(stringResource(R.string.ui_page_2), color = androidx.compose.ui.graphics.Color.White)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PreviewFileArrow(isPrevious = true, enabled = index > 0) { onIndex(index - 1) }
                Spacer(Modifier.weight(1f))
                Text(stringResource(R.string.ui_swipe_scroll_through_files_double), color = androidx.compose.ui.graphics.Color.LightGray, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                PreviewFileArrow(isPrevious = false, enabled = index < items.lastIndex) { onIndex(index + 1) }
            }
        }
    }

    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_file_title)) },
            text = { Text(stringResource(R.string.delete_file_message, item.name)) },
            confirmButton = { PButton(onClick = { confirmDelete = false; onDelete(item) }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { PButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PreviewFileArrow(
    isPrevious: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    PButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).semantics {
            contentDescription = context.getString(if (isPrevious) R.string.preview_previous_file else R.string.preview_next_file)
        },
        enabled = enabled,
        contentPadding = PaddingValues(0.dp),
    ) {
        Canvas(Modifier.size(24.dp)) {
            val tint = androidx.compose.ui.graphics.Color.White.copy(alpha = if (enabled) 1f else 0.35f)
            val middleY = size.height / 2f
            val tipX = size.width * if (isPrevious) 0.2f else 0.8f
            val shaftStartX = size.width * if (isPrevious) 0.88f else 0.12f
            val headBaseX = size.width * 0.52f
            val strokeWidth = 2.dp.toPx()
            drawLine(
                color = tint,
                start = Offset(shaftStartX, middleY),
                end = Offset(tipX, middleY),
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = tint,
                start = Offset(tipX, middleY),
                end = Offset(headBaseX, size.height * 0.22f),
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = tint,
                start = Offset(tipX, middleY),
                end = Offset(headBaseX, size.height * 0.78f),
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun PdfPagePreview(
    uri: android.net.Uri,
    pageIndex: Int,
    maxDimension: Int,
    modifier: Modifier = Modifier,
    onPageCount: (Int) -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val latestPageCount = rememberUpdatedState(onPageCount)
    val bitmapOwner = remember(uri, pageIndex, maxDimension) { AtomicReference<Bitmap?>(null) }
    val state by produceState<PdfPreviewState?>(null, uri, pageIndex, maxDimension) {
        value = null
        try {
            val rendered = withContext(Dispatchers.IO) {
                renderPdfPage(context, uri, pageIndex, maxDimension) { bitmapOwner.set(it) }
            }
            currentCoroutineContext().ensureActive()
            value = rendered
            bitmapOwner.compareAndSet(rendered.bitmap, null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (memory: OutOfMemoryError) {
            value = PdfPreviewState(error = context.getString(R.string.preview_pdf_low_memory))
        } catch (_: Exception) {
            value = PdfPreviewState(error = context.getString(R.string.preview_pdf_open_failed))
        } finally {
            bitmapOwner.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
        }
    }
    DisposableEffect(state?.bitmap) {
        val bitmap = state?.bitmap
        onDispose { if (bitmap != null && !bitmap.isRecycled) bitmap.recycle() }
    }
    LaunchedEffect(state?.pageCount) {
        state?.pageCount?.takeIf { it > 0 }?.let { latestPageCount.value(it) }
    }

    Box(modifier.background(androidx.compose.ui.graphics.Color.White), contentAlignment = Alignment.Center) {
        val bitmap = state?.bitmap
        when {
            bitmap != null -> Image(bitmap.asImageBitmap(), contentDescription = context.getString(R.string.preview_pdf_page_content), contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            state?.error != null -> Text(
                "${stringResource(R.string.preview_pdf_label)}\n${state?.error}",
                color = androidx.compose.ui.graphics.Color.DarkGray,
                modifier = Modifier.padding(12.dp),
            )
            else -> CircularProgressIndicator()
        }
    }
}

private fun renderPdfPage(
    context: Context,
    uri: android.net.Uri,
    pageIndex: Int,
    maxDimension: Int,
    onBitmapCreated: (Bitmap) -> Unit,
): PdfPreviewState {
    val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
        ?: error("PDF_OPEN_FAILED")
    descriptor.use { pfd ->
        val renderer = PdfRenderer(pfd)
        try {
            val count = renderer.pageCount
            require(count > 0) { "PDF_EMPTY" }
            val safeIndex = pageIndex.coerceIn(0, count - 1)
            val page = renderer.openPage(safeIndex)
            try {
                val maxSide = maxOf(page.width, page.height).coerceAtLeast(1)
                val scale = (maxDimension.toFloat() / maxSide).coerceAtMost(1f)
                val width = (page.width * scale).roundToInt().coerceAtLeast(1)
                val height = (page.height * scale).roundToInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                onBitmapCreated(bitmap)
                try {
                    bitmap.eraseColor(AndroidColor.WHITE)
                    page.render(bitmap, Rect(0, 0, width, height), null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return PdfPreviewState(bitmap = bitmap, pageCount = count)
                } catch (failure: Throwable) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    throw failure
                }
            } finally {
                page.close()
            }
        } finally {
            renderer.close()
        }
    }
}
