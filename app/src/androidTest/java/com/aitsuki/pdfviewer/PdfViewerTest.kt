package com.aitsuki.pdfviewer

import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.aitsuki.pdfviewer.compose.PdfViewer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class)
@SdkSuppress(minSdkVersion = 26) // captureToImage uses PixelCopy.
class PdfViewerTest {
    @get:Rule
    val compose = createComposeRule()

    private val files = mutableListOf<File>()

    @After
    fun deleteFixtures() {
        files.forEach { it.delete() }
    }

    @Test
    fun switchingDocumentsDoesNotReuseTheSamePageIndex() {
        val red = tempFile().writePdf(Page(400, 600, AndroidColor.RED))
        val blue = tempFile().writePdf(Page(400, 600, AndroidColor.BLUE))
        val document = mutableStateOf(red)
        compose.setContent { PdfViewer(document.value, Modifier.size(240.dp, 360.dp)) }

        waitForPage(1)
        assertEquals(Color.Red, pageColor(1))
        compose.runOnIdle { document.value = blue }
        waitForPage(1)
        assertEquals(Color.Blue, pageColor(1))
    }

    @Test
    fun pagesStayDrawableWhenBitmapsExceedTheCacheLimit() {
        val file = tempFile().writePdf(
            Page(400, 100, AndroidColor.GREEN),
            Page(400, 100, AndroidColor.RED),
            Page(400, 100, AndroidColor.BLUE),
        )
        compose.setContent {
            PdfViewer(
                file, Modifier.size(240.dp, 360.dp),
                maxBitmapCacheBytes = 1024, placeholderPageRatio = 0.25f,
            )
        }

        waitForPage(3)
        assertEquals(Color.Green, pageColor(1))
        assertEquals(Color.Red, pageColor(2))
        assertEquals(Color.Blue, pageColor(3))
    }

    @Test
    fun landscapeAndPortraitPagesKeepTheirOwnAspectRatios() {
        val file = tempFile().writePdf(Page(400, 100), Page(400, 600))
        compose.setContent { PdfViewer(file, Modifier.size(200.dp, 430.dp)) }

        waitForPage(2)
        val landscape = page(1).getUnclippedBoundsInRoot()
        val portrait = page(2).getUnclippedBoundsInRoot()
        assertEquals(0.25f, landscape.height / landscape.width, 0.02f)
        assertEquals(1.5f, portrait.height / portrait.width, 0.02f)
    }

    @Test
    fun invalidPdfShowsAnErrorAndCanBeRetriedAtTheSamePath() {
        val file = tempFile().apply { writeText("Not a PDF") }
        compose.setContent { PdfViewer(file, Modifier.size(240.dp, 360.dp)) }

        val message = "Couldn't open PDF. Tap to retry."
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithText(message).assertExists() }.isSuccess
        }
        file.writePdf(Page(400, 600, AndroidColor.GREEN))
        compose.onNodeWithText(message).performClick()
        waitForPage(1)
        assertEquals(Color.Green, pageColor(1))
    }

    @Test
    fun documentLoadingAndEmptyContentCanBeReplaced() {
        val file = tempFile().writePdfWithMediaBoxes()
        val loadingShown = AtomicBoolean()
        compose.setContent {
            PdfViewer(
                pdfFile = file,
                loadingContent = {
                    SideEffect { loadingShown.set(true) }
                    BasicText("Custom loading")
                },
                emptyContent = { BasicText("Custom empty") },
            )
        }

        compose.waitUntilAtLeastOneExists(hasText("Custom empty"), 10_000)
        assertTrue(loadingShown.get())
    }

    @Test
    fun customDocumentErrorContentCanStillBePassedAsATrailingLambda() {
        val file = tempFile().apply { writeText("Not a PDF") }
        val message = "Custom document retry"
        compose.setContent {
            PdfViewer(pdfFile = file) { _, retry ->
                BasicText(message, Modifier.clickable(onClick = retry))
            }
        }

        compose.waitUntilAtLeastOneExists(hasText(message), 10_000)
        file.writePdf(Page(400, 600, AndroidColor.BLUE))
        compose.onNodeWithText(message).performClick()
        waitForPage(1)
        assertEquals(Color.Blue, pageColor(1))
    }

    @Test
    fun pageErrorContentReceivesThePageNumberAndCanRetryJustThatPage() {
        // The sub-point page opens but its integer dimensions cannot be rasterized.
        val file = tempFile().writePdfWithMediaBoxes("0 0 400 100", "0 0 0.1 0.1")
        val errors = AtomicInteger()
        val message = "Custom retry for page 2"
        compose.setContent {
            PdfViewer(
                file, Modifier.size(240.dp, 360.dp), placeholderPageRatio = 0.25f,
                pageErrorContent = { pageNumber, error, retry ->
                    LaunchedEffect(error) { errors.incrementAndGet() }
                    BasicText("Custom retry for page $pageNumber", Modifier.clickable(onClick = retry))
                },
            )
        }

        compose.waitUntilAtLeastOneExists(hasText(message), 10_000)
        page(1).assertExists()
        compose.onNodeWithText(message).performClick()
        compose.waitUntil(10_000) { errors.get() == 2 }
        page(1).assertExists()
    }

    @Test
    fun doubleTapAndPinchZoomAndSingleFingerSwipeStillScrolls() {
        val firstPage = Page(400, 800, AndroidColor.RED, rightColor = AndroidColor.BLUE)
        val file = tempFile().writePdf(firstPage, *Array(7) { Page(400, 800, AndroidColor.BLUE) })
        compose.setContent { PdfViewer(file, Modifier.size(240.dp, 360.dp), maxZoom = 2f) }

        waitForPage(1)
        // The red/blue boundary moves from 50% to 75% when zooming 2x around x=25%.
        assertEquals(Color.Blue, pageColor(1, xFraction = 0.65f))
        page(1).performTouchInput { doubleClick(Offset(width * 0.25f, centerY)) }
        assertEquals(Color.Red, pageColor(1, xFraction = 0.65f))
        assertEquals(Color.Blue, pageColor(1, xFraction = 0.85f))
        page(1).performTouchInput { doubleClick(Offset(width * 0.25f, centerY)) }
        assertEquals(Color.Blue, pageColor(1, xFraction = 0.65f))

        page(1).performTouchInput {
            val focalPoint = Offset(width * 0.25f, centerY)
            pinch(
                focalPoint - Offset(20f, 0f), focalPoint + Offset(20f, 0f),
                focalPoint - Offset(70f, 0f), focalPoint + Offset(70f, 0f),
            )
        }
        assertEquals(Color.Red, pageColor(1, xFraction = 0.65f))
        page(1).performTouchInput {
            swipe(Offset(width * 0.8f, centerY), Offset(width * 0.35f, centerY))
        }
        assertEquals(Color.Blue, pageColor(1, xFraction = 0.65f))
        page(1).performTouchInput { doubleClick(Offset(width * 0.25f, centerY)) }
        page(1).performTouchInput { swipeUp() }
        compose.waitUntil(10_000) { page(2).isDisplayed() }
    }

    private val DpRect.width get() = right - left
    private val DpRect.height get() = bottom - top

    private fun page(number: Int) = compose.onNodeWithContentDescription("PDF Page $number")

    private fun waitForPage(number: Int) =
        compose.waitUntilAtLeastOneExists(hasContentDescription("PDF Page $number"), 10_000)

    private fun pageColor(number: Int, xFraction: Float = 0.5f): Color =
        page(number).captureToImage().toPixelMap().let {
            it[(it.width * xFraction).toInt(), it.height / 2]
        }

    private fun tempFile(): File {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        return File.createTempFile("viewer-test-", ".pdf", cacheDir).also { files += it }
    }

    private fun File.writePdf(vararg specs: Page): File {
        val document = PdfDocument()
        try {
            specs.forEachIndexed { index, spec ->
                val info = PdfDocument.PageInfo.Builder(spec.width, spec.height, index + 1).create()
                val page = document.startPage(info)
                page.canvas.drawColor(spec.color)
                spec.rightColor?.let { right ->
                    page.canvas.drawRect(
                        spec.width / 2f, 0f, spec.width.toFloat(), spec.height.toFloat(),
                        Paint().apply { color = right },
                    )
                }
                document.finishPage(page)
            }
            outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        return this
    }

    // Android's PdfDocument writer can't emit zero pages or fractional page dimensions.
    private fun File.writePdfWithMediaBoxes(vararg mediaBoxes: String): File = apply {
        val kids = mediaBoxes.indices.joinToString(" ") { "${it + 3} 0 R" }
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [$kids] /Count ${mediaBoxes.size} >>",
        ) + mediaBoxes.map { "<< /Type /Page /Parent 2 0 R /MediaBox [$it] /Resources << >> >>" }
        val pdf = StringBuilder("%PDF-1.4\n")
        val offsets = objects.mapIndexed { index, body ->
            pdf.length.also { pdf.append("${index + 1} 0 obj\n$body\nendobj\n") }
        }
        val xref = pdf.length
        pdf.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { pdf.append("${it.toString().padStart(10, '0')} 00000 n \n") }
        pdf.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        writeText(pdf.toString(), Charsets.US_ASCII)
    }

    private data class Page(
        val width: Int,
        val height: Int,
        val color: Int = AndroidColor.WHITE,
        val rightColor: Int? = null,
    )
}
