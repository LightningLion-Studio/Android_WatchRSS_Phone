package com.lightningstudio.watchrss.phone.ui.reader

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.lightningstudio.watchrss.phone.data.reader.ReaderPreset
import com.lightningstudio.watchrss.phone.ui.theme.BrandPrimary
import com.lightningstudio.watchrss.phone.ui.theme.DarkPrimary
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderControlColorsTest {
    @Test fun pageSelectsTheMaterialPaletteEvenWhenTheContentAccentChanges() {
        val night = darkColorScheme(primary = DarkPrimary)
        val day = lightColorScheme(primary = BrandPrimary)
        for ((page, expected) in listOf(ReaderPreset.darkDefault() to night, ReaderPreset.lightDefault() to day)) {
            for (accent in listOf(0xFFFF5A36L, 0xFF7553F6L)) {
                val colors = readerColorScheme(page.copy(accentColorArgb = accent)) { if (it) night else day }
                assertEquals(expected.primary, colors.primary)
                assertEquals(expected.onPrimary, colors.onPrimary)
                assertEquals(expected.surface, colors.surface)
                assertEquals(Color(page.background.colorArgb), colors.background)
            }
        }
    }

    @Test fun pageKeepsUsableDynamicColorsAndReplacesAnInvisibleOne() {
        val page = ReaderPreset.darkDefault()
        val dynamic = darkColorScheme(primary = Color.Cyan, onPrimary = Color.Black)
        assertEquals(Color.Cyan, readerColorScheme(page) { dynamic }.primary)
        val faint = dynamic.copy(primary = Color(page.background.colorArgb))
        val colors = readerColorScheme(page) { faint }
        assertEquals(Color(page.body.colorArgb).copy(alpha = 1f), colors.primary)
        assertEquals(Color.Black, colors.onPrimary)
    }
}
