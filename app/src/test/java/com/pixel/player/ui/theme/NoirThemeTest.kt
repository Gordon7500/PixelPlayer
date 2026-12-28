package com.pixel.player.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.pixel.player.data.preferences.ThemePreset
import com.pixel.player.presentation.viewmodel.ColorSchemePair
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NoirThemeTest {
    private val nowPlaying = ColorSchemePair(
        light = lightColorScheme(primary = Color(0xFFAA5522)),
        dark = darkColorScheme(primary = Color(0xFFFFAA66), secondary = Color(0xFFEECCAA)),
    )

    @Test
    fun `NOIR dark pins the design tokens with the violet accent`() {
        val result = resolveNoirColorScheme(null, darkTheme = true)
        assertEquals(Color(0xFF050506), result.background)
        assertEquals(Color(0xFF050506), result.surface)
        assertEquals(Color(0xFF121216), result.surfaceContainer)
        assertEquals(Color(0xFF1B1B22), result.surfaceContainerHigh)
        assertEquals(Color(0xFFB99AFF), result.primary)
        assertEquals(Color(0xFFF5F2FA), result.onSurface)
        assertEquals(Color(0xFF96939F), result.onSurfaceVariant)
    }

    @Test
    fun `NOIR dark keeps artwork accents on pinned surfaces`() {
        val result = resolveNoirColorScheme(nowPlaying, darkTheme = true)
        assertEquals(nowPlaying.dark.primary, result.primary)
        assertEquals(nowPlaying.dark.secondary, result.secondary)
        assertEquals(Color(0xFF050506), result.background)
        assertEquals(Color(0xFF121216), result.surfaceContainer)
        assertEquals(Color(0xFFF5F2FA), result.onSurface)
    }

    @Test
    fun `NOIR light uses the matching violet scheme`() {
        val result = resolveNoirColorScheme(null, darkTheme = false)
        assertEquals(NoirLightColorScheme.background, result.background)
        assertEquals(NoirLightColorScheme.primary, result.primary)
    }

    @Test
    fun `only the NOIR preset is NOIR`() {
        assertTrue(isNoirThemePreset(ThemePreset.NOIR))
        assertFalse(isNoirThemePreset(ThemePreset.AMOLED))
        assertEquals(ThemePreset.NOIR, ThemePreset.sanitize("noir"))
    }
}
