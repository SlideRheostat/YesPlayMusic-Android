package com.litemusic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 封面取色边界测试：私人 FM 与桌面小组件共用 CoverPalette，这里覆盖
 * 纯色、高饱和、低饱和、透明、灰白背景混入鲜色等场景。
 */
class CoverPaletteTest {

    private fun solid(color: Int, count: Int = 1024) = IntArray(count) { color }

    private fun sat(color: Int): Float =
        CoverPalette.rgbToHsv(
            CoverPalette.red(color), CoverPalette.green(color), CoverPalette.blue(color)
        )[1]

    private fun value(color: Int): Float =
        CoverPalette.rgbToHsv(
            CoverPalette.red(color), CoverPalette.green(color), CoverPalette.blue(color)
        )[2]

    private fun hue(color: Int): Float =
        CoverPalette.rgbToHsv(
            CoverPalette.red(color), CoverPalette.green(color), CoverPalette.blue(color)
        )[0]

    @Test
    fun pureWhite_hasNoUsableColor() {
        assertNull(CoverPalette.extract(solid(0xFFFFFFFF.toInt()), 32, 32))
    }

    @Test
    fun pureBlack_hasNoUsableColor() {
        assertNull(CoverPalette.extract(solid(0xFF000000.toInt()), 32, 32))
    }

    @Test
    fun fullyTransparent_hasNoUsableColor() {
        assertNull(CoverPalette.extract(solid(0x00FF0000), 32, 32))
    }

    @Test
    fun emptyInput_returnsNull() {
        assertNull(CoverPalette.extract(IntArray(0), 0, 0))
        assertNull(CoverPalette.extract(IntArray(0), 32, 32))
    }

    @Test
    fun neutralGray_fallsBackToNeutralDarkGray() {
        val color = CoverPalette.extract(solid(0xFF808080.toInt()), 32, 32)
        assertNotNull(color)
        color!!
        assertEquals(0f, sat(color), 0.001f)
        assertEquals(0.34f, value(color), 0.03f)
        assertTrue(CoverPalette.whiteContrast(color) >= 3.0f)
    }

    @Test
    fun highSaturationRed_isClampedAndReadable() {
        val color = CoverPalette.extract(solid(0xFFFF0000.toInt()), 32, 32)
        assertNotNull(color)
        color!!
        assertTrue(sat(color) in 0.33f..0.79f)
        assertTrue(CoverPalette.whiteContrast(color) >= 3.0f)
        assertTrue(hue(color) < 10f || hue(color) > 350f)
    }

    @Test
    fun highSaturationBlue_isClampedAndReadable() {
        val color = CoverPalette.extract(solid(0xFF0000FF.toInt()), 32, 32)
        assertNotNull(color)
        color!!
        assertTrue(sat(color) in 0.33f..0.79f)
        assertTrue(CoverPalette.whiteContrast(color) >= 3.0f)
        assertTrue(hue(color) in 200f..260f)
    }

    @Test
    fun lowSaturationPastel_isTreatedAsColoredButReadable() {
        val color = CoverPalette.extract(solid(0xFFE0D0C0.toInt()), 32, 32)
        assertNotNull(color)
        color!!
        assertTrue(CoverPalette.whiteContrast(color) >= 3.0f)
        assertTrue(value(color) <= 0.68f)
    }

    @Test
    fun dominantVividColor_beatsGrayBackground() {
        val pixels = IntArray(1024)
        for (i in 0 until 1024) pixels[i] = if (i < 716) 0xFFE01020.toInt() else 0xFF808080.toInt()
        val color = CoverPalette.extract(pixels, 32, 32)
        assertNotNull(color)
        color!!
        assertTrue(sat(color) in 0.33f..0.79f)
        assertTrue(hue(color) < 20f || hue(color) > 340f)
    }

    @Test
    fun deterministicForSameInput() {
        val pixels = IntArray(1024) { i ->
            if (i % 3 == 0) 0xFF2E7D32.toInt() else 0xFF1565C0.toInt()
        }
        val a = CoverPalette.extract(pixels, 32, 32)
        val b = CoverPalette.extract(pixels, 32, 32)
        assertEquals(a, b)
    }

    @Test
    fun gradient_topIsBrighterThanBottom() {
        val base = CoverPalette.extract(solid(0xFF3366CC.toInt()), 32, 32)!!
        val colors = CoverPalette.gradientColors(base)
        fun luma(c: Int) = CoverPalette.red(c) + CoverPalette.green(c) + CoverPalette.blue(c)
        assertTrue(luma(colors[0]) > luma(colors[1]))
    }

    @Test
    fun whiteContrast_matchesKnownExtremes() {
        assertTrue(CoverPalette.whiteContrast(0xFF000000.toInt()) > 20f)
        assertTrue(CoverPalette.whiteContrast(0xFFFFFFFF.toInt()) < 1.1f)
    }

    @Test
    fun luminance_extremes() {
        assertTrue(CoverPalette.luminance(0xFFFFFFFF.toInt()) > 0.99f)
        assertTrue(CoverPalette.luminance(0xFF000000.toInt()) < 0.001f)
        assertTrue(CoverPalette.contrastRatio(0xFFFFFFFF.toInt(), 0xFF000000.toInt()) > 20f)
    }

    @Test
    fun foregroundContrast_liftsColorOnDarkSurface() {
        val darkSurface = 0xFF141218.toInt()
        // 深蓝在黑色背景上几乎不可读，需要提亮
        val lifted = CoverPalette.ensureForegroundContrast(0xFF2233AA.toInt(), darkSurface)
        assertTrue(CoverPalette.contrastRatio(lifted, darkSurface) >= 4.5f)
        assertTrue(value(lifted) > value(0xFF2233AA.toInt()))
        assertEquals(hue(0xFF2233AA.toInt()), hue(lifted), 2f)
    }

    @Test
    fun foregroundContrast_darkensColorOnLightSurface() {
        val lightSurface = 0xFFFEF7FF.toInt()
        // 浅黄在白色背景上不可读，需要压暗
        val darkened = CoverPalette.ensureForegroundContrast(0xFFFFF2A0.toInt(), lightSurface)
        assertTrue(CoverPalette.contrastRatio(darkened, lightSurface) >= 4.5f)
        assertTrue(value(darkened) < value(0xFFFFF2A0.toInt()))
    }

    @Test
    fun foregroundContrast_keepsReadableColorUntouched() {
        val lightSurface = 0xFFFEF7FF.toInt()
        val readable = 0xFFB3261E.toInt()
        assertEquals(readable, CoverPalette.ensureForegroundContrast(readable, lightSurface))
    }

    @Test
    fun extractAccent_prefersVividMinorityOverDominantGray() {
        // 85% 深灰背景 + 15% 鲜蓝：主色接口取灰，强调色接口应取蓝
        val pixels = IntArray(1000)
        for (i in pixels.indices) {
            pixels[i] = if (i < 850) 0xFF3A3A3A.toInt() else 0xFF2B5BFF.toInt()
        }
        val dominant = CoverPalette.extract(pixels, 100, 10)
        val accent = CoverPalette.extractAccent(pixels, 100, 10)
        assertNotNull(dominant)
        assertNotNull(accent)
        assertTrue(sat(dominant!!) < 0.12f)
        assertTrue(sat(accent!!) > 0.4f)
        assertEquals(230f, hue(accent), 12f)
    }

    @Test
    fun extractAccent_fallsBackToNeutralOnMonochromeCover() {
        val accent = CoverPalette.extractAccent(solid(0xFF4A4A4A.toInt()), 32, 32)
        assertNotNull(accent)
        assertTrue(sat(accent!!) < 0.05f)
    }

    @Test
    fun extractAccent_rejectsEmptyInput() {
        assertNull(CoverPalette.extractAccent(IntArray(0), 0, 0))
    }
}
