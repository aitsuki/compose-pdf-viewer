package com.aitsuki.pdfviewer.compose

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderSizeTest {
    @Test
    fun ordinaryPagesUseTheTargetWidthAndKeepThePageRatio() {
        assertEquals(IntSize(720, 960), renderSize(600, 800, 720))
        assertEquals(IntSize(720, 360), renderSize(800, 400, 720))
    }

    @Test
    fun largePagesAreConstrainedByThePixelBudget() {
        val size = renderSize(3_600, 4_800, 4_000)
        assertTrue(size.width * size.height <= 3_000_000)
        assertEquals(4f / 3, size.height.toFloat() / size.width, 0.01f)
    }

    @Test
    fun extremeAspectRatiosCannotProduceZeroOrOversizedBitmapDimensions() {
        assertEquals(IntSize(1, 4096), renderSize(1, 1_000_000, 720))
        assertEquals(IntSize(4096, 1), renderSize(1_000_000, 1, 100_000))
    }
}
