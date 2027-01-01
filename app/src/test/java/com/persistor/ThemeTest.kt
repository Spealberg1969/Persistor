package com.persistor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class ThemeTest {
    @Test
    fun logForegroundContrastsWithSurfaceInEveryTheme() {
        ThemeMode.entries.forEach { mode ->
            val colors = themeColorScheme(mode)
            val surfaceLuminance = colors.surface.luminance()
            val textLuminance = colors.onSurface.luminance()
            val contrast = (max(surfaceLuminance, textLuminance) + 0.05f) /
                (min(surfaceLuminance, textLuminance) + 0.05f)
            assertTrue(
                "$mode onSurface/surface contrast must exceed 7:1",
                contrast > 7f,
            )
        }

        assertEquals(Color.Black, themeColorScheme(ThemeMode.AMOLED).surface)
    }
}
