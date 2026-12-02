package com.aitsuki.pdfviewer.compose

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

private const val TAG = "PdfViewer"
private const val MAX_PAGE_PIXELS = 3_000_000
private const val MAX_BITMAP_EDGE = 4096

/**
 * Displays a local, seekable PDF.
 *
 * @param maxBitmapCacheBytes Byte limit for cached bitmaps, not total viewer memory.
 * @param minTargetRenderWidthPx Lower bound for the render target width. The actual bitmap may
 * be narrower because of the per-page pixel budget and bitmap edge limit.
 * @param maxTargetRenderWidthPx Upper bound for the render target width, not the layout width.
 * @param placeholderPageRatio Height / width used until a page's dimensions are known.
 * @param maxZoom Maximum display scale relative to the initial size. Set to 1f to disable zoom.
 * @param loadingContent Shown while opening the document, not while rendering individual pages.
 * @param emptyContent Shown when the document opens successfully but has no pages.
 * @param pageErrorContent Shown inside a failed page. Receives a one-based page number, the
 * rendering error, and an action to retry that page only.
 * @param errorContent Shown when the document cannot be opened; receives a retry action.
 */
@Composable
fun PdfViewer(
    pdfFile: File,
    modifier: Modifier = Modifier,
    maxBitmapCacheBytes: Int = 32 * 1024 * 1024,
    minTargetRenderWidthPx: Int = 1080,
    maxTargetRenderWidthPx: Int = 1600,
    placeholderPageRatio: Float = sqrt(2f),
    maxZoom: Float = 3f,
    loadingContent: @Composable () -> Unit = { BasicText("Opening PDF…") },
    emptyContent: @Composable () -> Unit = { BasicText("This PDF has no pages.") },
    errorContent: @Composable (error: Throwable, retry: () -> Unit) -> Unit = { _, retry ->
        RetryText("Couldn't open PDF. Tap to retry.", retry)
    },
    pageErrorContent: @Composable (pageNumber: Int, error: Throwable, retry: () -> Unit) -> Unit =
        { pageNumber, _, retry ->
            RetryText(
                "Couldn't render page $pageNumber. Tap to retry.",
                retry
            )
        },
) {
    require(maxBitmapCacheBytes > 0)
    require(minTargetRenderWidthPx in 1..maxTargetRenderWidthPx)
    require(placeholderPageRatio.isFinite() && placeholderPageRatio > 0f)
    require(maxZoom.isFinite() && maxZoom >= 1f)

    var attempt by remember(pdfFile) { mutableIntStateOf(0) }
    key(pdfFile, attempt) {
        val document = remember { PdfDocument() }
        var state by remember { mutableStateOf<DocumentState>(DocumentState.Loading) }
        LaunchedEffect(document) {
            try {
                state = DocumentState.Ready(document.open(pdfFile))
                awaitCancellation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not open PDF", e)
                state = DocumentState.Failed(e)
            } finally {
                // Opening can finish after this effect is canceled; the session still owns it.
                withContext(NonCancellable) { document.close() }
            }
        }

        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when (val current = state) {
                DocumentState.Loading -> loadingContent()
                is DocumentState.Failed -> errorContent(current.error) { attempt++ }
                is DocumentState.Ready -> {
                    if (current.pageCount == 0) {
                        emptyContent()
                    } else {
                        PdfPages(
                            document,
                            current.pageCount,
                            maxBitmapCacheBytes,
                            minTargetRenderWidthPx,
                            maxTargetRenderWidthPx,
                            placeholderPageRatio,
                            maxZoom,
                            pageErrorContent,
                        )
                    }
                }
            }
        }
    }
}

private sealed interface DocumentState {
    data object Loading : DocumentState
    data class Ready(val pageCount: Int) : DocumentState
    data class Failed(val error: Throwable) : DocumentState
}

// This is the only owner of the renderer. Serialize open, openPage/render/closePage and close
// on a background dispatcher; one renderer can only have one open page at a time.
private class PdfDocument {
    private val mutex = Mutex()
    private var renderer: PdfRenderer? = null

    suspend fun open(file: File): Int = inBackground {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val opened = try {
            PdfRenderer(descriptor)
        } catch (e: Throwable) {
            // Ownership only transfers to the renderer if construction succeeds.
            runCatching { descriptor.close() }
            throw e
        }
        renderer = opened
        opened.pageCount
    }

    @SuppressLint("UseKtx")
    suspend fun render(index: Int, targetWidth: Int): RenderedPage = inBackground {
        checkNotNull(renderer).openPage(index).use { page ->
            val size = renderSize(page.width, page.height, targetWidth)
            val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
            val scale =
                minOf(size.width.toFloat() / page.width, size.height.toFloat() / page.height)
            val matrix = Matrix().apply { setScale(scale, scale) }
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            RenderedPage(bitmap, page.height.toFloat() / page.width)
        }
    }

    suspend fun close() = inBackground {
        renderer?.close()
        renderer = null
    }

    private suspend fun <T> inBackground(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureActive()
            block()
        }
    }
}

internal fun renderSize(pageWidth: Int, pageHeight: Int, targetWidth: Int): IntSize {
    require(pageWidth > 0 && pageHeight > 0 && targetWidth > 0)
    val scale = minOf(
        targetWidth.toDouble() / pageWidth,
        sqrt(MAX_PAGE_PIXELS.toDouble() / pageWidth / pageHeight),
        MAX_BITMAP_EDGE.toDouble() / maxOf(pageWidth, pageHeight),
    )
    return IntSize(
        (pageWidth * scale).toInt().coerceAtLeast(1),
        (pageHeight * scale).toInt().coerceAtLeast(1),
    )
}

private data class PageKey(val index: Int, val targetWidth: Int)
private data class RenderedPage(val bitmap: Bitmap, val ratio: Float)

// Eviction only drops the cache's reference. A composed Image can still be drawing the bitmap.
private class BitmapCache(maxBytes: Int) : LruCache<PageKey, RenderedPage>(maxBytes) {
    override fun sizeOf(key: PageKey, value: RenderedPage): Int = value.bitmap.allocationByteCount
}

@Composable
private fun PdfPages(
    document: PdfDocument,
    pageCount: Int,
    cacheBytes: Int,
    minTargetRenderWidthPx: Int,
    maxTargetRenderWidthPx: Int,
    placeholderRatio: Float,
    maxZoom: Float,
    pageErrorContent: @Composable (pageNumber: Int, error: Throwable, retry: () -> Unit) -> Unit,
) {
    val cache = remember { BitmapCache(cacheBytes) }
    SideEffect { if (cache.maxSize() != cacheBytes) cache.resize(cacheBytes) }
    val pageRatios = remember { mutableMapOf<Int, Float>() }
    val listState = rememberLazyListState()

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .clipToBounds()
    ) {
        val viewport = IntSize(constraints.maxWidth, constraints.maxHeight)
        val viewportWidth = maxWidth
        val targetWidth = viewport.width.coerceIn(minTargetRenderWidthPx, maxTargetRenderWidthPx)
        val zoom = remember(viewport, maxZoom) { ViewportZoom() }
        val changes = remember(zoom) { Channel<ZoomChange>(Channel.BUFFERED) }

        // One consumer keeps gesture updates ordered and uses the list's scroll arbitration.
        // In particular, taking over for a pinch cancels a regular list fling.
        LaunchedEffect(changes) {
            for (change in changes) {
                val current = zoom.transform
                val (centroid, pan, scale) = when (change) {
                    is ZoomChange.Transform -> Triple(
                        change.centroid,
                        change.pan,
                        (current.scale * change.factor).coerceIn(1f, maxZoom),
                    )

                    is ZoomChange.DoubleTap -> Triple(
                        change.position, Offset.Zero, if (current.scale > 1f) 1f else maxZoom,
                    )
                }
                val anchored =
                    centroid + (current.offset - centroid) * (scale / current.scale) + pan
                val minX = viewport.width * (1f - scale)
                val minY = if (!listState.canScrollForward && !listState.canScrollBackward) {
                    val contentBottom = listState.layoutInfo.visibleItemsInfo.lastOrNull()
                        ?.let { it.offset + it.size } ?: 0
                    (viewport.height - contentBottom * scale).coerceAtMost(0f)
                } else {
                    viewport.height * (1f - scale)
                }
                // Prefer scrolling the list; at its ends, use the remaining layer translation.
                val baselineY = current.offset.y.coerceIn(minY, 0f)
                try {
                    listState.scroll(MutatePriority.UserInput) {
                        val scrolled = scrollBy((baselineY - anchored.y) / scale)
                        zoom.transform = ZoomTransform(
                            scale,
                            Offset(
                                anchored.x.coerceIn(minX, 0f),
                                (anchored.y + scrolled * scale).coerceIn(minY, 0f),
                            ),
                        )
                    }
                } catch (_: CancellationException) {
                    // A competing list scroll may interrupt this delta, not the gesture consumer.
                    currentCoroutineContext().ensureActive()
                }
            }
        }

        val gestureModifier = if (maxZoom == 1f) Modifier else Modifier
            .pointerInput(changes) {
                detectTapGestures(onDoubleTap = { changes.trySend(ZoomChange.DoubleTap(it)) })
            }
            .pointerInput(changes) {
                detectPdfTransforms({ zoom.transform.scale > 1f }) { changes.trySend(it) }
            }

        // Handle pointer coordinates on the stationary viewport, not on the transformed list.
        Box(
            Modifier
                .fillMaxSize()
                .then(gestureModifier)
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val transform = zoom.transform
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = transform.scale
                        scaleY = transform.scale
                        translationX = transform.offset.x
                        translationY = transform.offset.y
                    },
                verticalArrangement = Arrangement.spacedBy(5.dp),
                state = listState,
            ) {
                items(pageCount) { index ->
                    PdfPage(
                        index,
                        targetWidth,
                        viewportWidth,
                        placeholderRatio,
                        document,
                        cache,
                        pageRatios,
                        pageErrorContent,
                    )
                }
            }
        }
    }
}

private class ViewportZoom {
    var transform by mutableStateOf(ZoomTransform(1f, Offset.Zero))
}

private data class ZoomTransform(val scale: Float, val offset: Offset)

private sealed interface ZoomChange {
    data class DoubleTap(val position: Offset) : ZoomChange
    data class Transform(val centroid: Offset, val pan: Offset, val factor: Float) : ZoomChange
}

private suspend fun PointerInputScope.detectPdfTransforms(
    isZoomed: () -> Boolean,
    onTransform: (ZoomChange.Transform) -> Unit,
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var ownsGesture = false
        var pan = Offset.Zero
        var zoom = 1f
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.changes.any { it.isConsumed }) break
            val multiTouch = event.changes.count { it.pressed && it.previousPressed } > 1
            if (ownsGesture || multiTouch || isZoomed()) {
                val panChange = event.calculatePan()
                val zoomChange = event.calculateZoom()
                if (!ownsGesture) {
                    pan += panChange
                    zoom *= zoomChange
                    val zoomMotion =
                        abs(1f - zoom) * event.calculateCentroidSize(useCurrent = false)
                    ownsGesture = maxOf(zoomMotion, pan.getDistance()) > viewConfiguration.touchSlop
                }
                if (ownsGesture && (panChange != Offset.Zero || zoomChange != 1f)) {
                    onTransform(
                        ZoomChange.Transform(
                            event.calculateCentroid(false),
                            panChange,
                            zoomChange
                        )
                    )
                    event.changes.forEach { if (it.position != it.previousPosition) it.consume() }
                }
            }
        } while (event.changes.any { it.pressed })
    }
}

@Composable
private fun PdfPage(
    index: Int,
    targetWidth: Int,
    viewportWidth: Dp,
    placeholderRatio: Float,
    document: PdfDocument,
    cache: BitmapCache,
    pageRatios: MutableMap<Int, Float>,
    pageErrorContent: @Composable (pageNumber: Int, error: Throwable, retry: () -> Unit) -> Unit,
) {
    val pageKey = PageKey(index, targetWidth)
    var page by remember { mutableStateOf(cache.get(pageKey)) }
    var renderError by remember(pageKey) { mutableStateOf<Throwable?>(null) }
    var attempt by remember(pageKey) { mutableIntStateOf(0) }
    LaunchedEffect(pageKey, attempt) {
        renderError = null
        try {
            val rendered = cache.get(pageKey) ?: document.render(index, targetWidth).also {
                cache.put(pageKey, it)
            }
            pageRatios[index] = rendered.ratio
            page = rendered
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not render PDF page ${index + 1}", e)
            renderError = e
        }
    }

    val ratio = page?.ratio ?: pageRatios[index] ?: placeholderRatio
    // Compose uses packed pixel constraints. Keep pathological page ratios measurable.
    val maxLayoutHeight = with(LocalDensity.current) { 16_000.toDp() }
    Box(
        Modifier
            .size(viewportWidth, (viewportWidth * ratio).coerceAtMost(maxLayoutHeight))
            .background(Color.White),
        contentAlignment = Alignment.Center,
    ) {
        val error = renderError
        if (error != null) {
            pageErrorContent(index + 1, error) { attempt++ }
        } else {
            page?.let { rendered ->
                val bitmap = remember(rendered) { rendered.bitmap.asImageBitmap() }
                Image(
                    bitmap,
                    "PDF Page ${index + 1}",
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )
            }
        }
    }
}

@Composable
private fun RetryText(text: String, retry: () -> Unit) {
    BasicText(
        text,
        Modifier
            .clickable(role = Role.Button, onClick = retry)
            .padding(16.dp),
        color = { Color.DarkGray })
}
