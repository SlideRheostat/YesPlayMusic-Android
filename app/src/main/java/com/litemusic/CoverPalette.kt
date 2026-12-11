package com.litemusic

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 封面取色（私人 FM 卡片与桌面小组件共用同一套实现）。
 *
 * 逻辑与 HomeFragment 原实现逐行等价，但改为纯 JVM 运算（不依赖 android.graphics），
 * 以便对纯色、高饱和、低饱和、透明等边界场景做单元测试；两个调用方共用后，
 * 小组件与私人 FM 的取色结果不会再出现分叉。
 */
object CoverPalette {

    /** 近灰封面使用的明度（HSV 的 V） */
    private const val GRAY_VALUE = 0.34f

    /** 白字对比度下限（WCAG 相对亮度比） */
    private const val MIN_WHITE_CONTRAST = 3.0f

    fun alpha(color: Int): Int = (color ushr 24) and 0xFF

    fun red(color: Int): Int = (color ushr 16) and 0xFF

    fun green(color: Int): Int = (color ushr 8) and 0xFF

    fun blue(color: Int): Int = color and 0xFF

    fun rgb(r: Int, g: Int, b: Int): Int =
        0xFF000000.toInt() or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    /**
     * 从像素数组提取封面主色；返回已做明度/对比度适配的颜色，失败返回 null。
     * 与私人 FM 原算法一致：
     * 1) 过滤半透明、过亮、过暗像素；
     * 2) 按 4bit/通道分桶，综合面积与平均饱和度打分；
     * 3) 近灰封面落到中性深灰，其余限制饱和度与明度区间；
     * 4) 白字对比度不足时逐步压暗明度。
     */
    fun extract(pixels: IntArray, width: Int, height: Int): Int? {
        if (width <= 0 || height <= 0 || pixels.isEmpty()) return null

        val (counts, satSum) = bucketize(pixels)
        if (counts.isEmpty()) return null

        // 优先选择“面积足够 + 饱和度较高”的色块；避免大面积灰白背景压过少量鲜明主色
        var maxCount = 0
        for (c in counts.values) if (c > maxCount) maxCount = c
        val minCount = (maxCount * 0.18f).toInt().coerceAtLeast(1)
        var best = -1
        var bestScore = -1f
        for ((key, count) in counts) {
            if (count < minCount) continue
            val sat = (satSum[key] ?: 0f) / count
            val score = count * (0.15f + sat * 2.2f)
            if (score > bestScore) {
                bestScore = score
                best = key
            }
        }
        if (best < 0) return null

        val hsv = bucketColor(best)
        if (hsv[1] < 0.10f) {
            // 近灰封面：用中性深灰，避免强行染色产生怪异色相
            hsv[1] = 0f
            hsv[2] = GRAY_VALUE
        } else {
            hsv[1] = hsv[1].coerceIn(0.34f, 0.78f)
            hsv[2] = (hsv[2] * 0.75f + 0.25f).coerceIn(0.46f, 0.68f)
        }
        return ensureWhiteTextContrast(hsvToColor(hsv))
    }

    /**
     * 提取用作“页面前景色”（进度条、当前歌词行）的封面强调色：
     * 与 [extract] 不同，这里优先保证取到的颜色足够鲜明，避免黑白/灰底封面
     * 只取到大面积中性色导致强调色变成灰色；面积占比降到 2%，
     * 按“饱和度平方 × 面积”打分。仍取不到彩色时回落中性灰，交由调用方按背景适配。
     */
    fun extractAccent(pixels: IntArray, width: Int, height: Int): Int? {
        if (width <= 0 || height <= 0 || pixels.isEmpty()) return null
        val (counts, satSum) = bucketize(pixels)
        if (counts.isEmpty()) return null

        var total = 0
        for (c in counts.values) total += c
        val minCount = (total * 0.02f).toInt().coerceAtLeast(1)
        var best = -1
        var bestScore = -1f
        for ((key, count) in counts) {
            if (count < minCount) continue
            val sat = (satSum[key] ?: 0f) / count
            val score = count * (sat * sat * 4f + 0.01f)
            if (score > bestScore) {
                bestScore = score
                best = key
            }
        }
        if (best < 0) return null

        val hsv = bucketColor(best)
        if (hsv[1] < 0.12f) {
            hsv[1] = 0f
            hsv[2] = GRAY_VALUE
        } else {
            hsv[1] = hsv[1].coerceIn(0.42f, 0.85f)
            hsv[2] = hsv[2].coerceIn(0.35f, 0.75f)
        }
        return hsvToColor(hsv)
    }

    /** 过滤半透明/过亮/过暗像素后按 4bit/通道分桶，返回面积与饱和度累加 */
    private fun bucketize(pixels: IntArray): Pair<HashMap<Int, Int>, HashMap<Int, Float>> {
        val counts = HashMap<Int, Int>()
        val satSum = HashMap<Int, Float>()
        for (p in pixels) {
            if (alpha(p) < 200) continue
            val r = red(p)
            val g = green(p)
            val b = blue(p)
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val lum = 0.299f * r + 0.587f * g + 0.114f * b
            if (lum > 235f || lum < 15f) continue
            val sat = if (max == 0) 0f else (max - min) / max.toFloat()
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            counts[key] = (counts[key] ?: 0) + 1
            satSum[key] = (satSum[key] ?: 0f) + sat
        }
        return counts to satSum
    }

    /** 分桶键（4bit/通道）还原为该桶中心的 HSV */
    private fun bucketColor(key: Int): FloatArray {
        val r = (((key shr 8) and 0xF) shl 4) + 8
        val g = (((key shr 4) and 0xF) shl 4) + 8
        val b = ((key and 0xF) shl 4) + 8
        return rgbToHsv(r.coerceAtMost(255), g.coerceAtMost(255), b.coerceAtMost(255))
    }


    /** 渐变两端颜色：左上偏亮、右下偏暗（私人 FM 与小组件共用） */
    fun gradientColors(base: Int): IntArray = intArrayOf(
        blend(base, 0xFFFFFFFF.toInt(), 0.18f),
        blend(base, 0xFF000000.toInt(), 0.16f),
    )

    /** 白字在背景上的对比度不足时，逐步降低明度（最多降到 0.30） */
    fun ensureWhiteTextContrast(color: Int): Int {
        val hsv = rgbToHsv(red(color), green(color), blue(color))
        var v = hsv[2]
        var c = color
        while (whiteContrast(c) < MIN_WHITE_CONTRAST && v > 0.30f) {
            v -= 0.02f
            hsv[2] = v
            c = hsvToColor(hsv)
        }
        return c
    }

    /** sRGB 单通道线性化（WCAG 相对亮度用） */
    private fun linear(channel: Int): Float {
        val s = channel / 255f
        return if (s <= 0.03928f) s / 12.92f else ((s + 0.055f) / 1.055f).let {
            Math.pow(it.toDouble(), 2.4).toFloat()
        }
    }

    /** WCAG 相对亮度（0..1） */
    fun luminance(color: Int): Float =
        0.2126f * linear(red(color)) + 0.7152f * linear(green(color)) + 0.0722f * linear(blue(color))

    /** 两色 WCAG 对比度（1..21） */
    fun contrastRatio(a: Int, b: Int): Float {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
    }

    /**
     * 把封面主色适配成“页面背景上的前景色”（进度条、当前歌词行）：
     * 深色背景提亮、浅色背景压暗，直到与背景的对比度达到 minContrast；
     * 优先只调整明度，明度到顶（或到底）仍不足时再降低饱和度向白色靠拢。
     */
    fun ensureForegroundContrast(color: Int, background: Int, minContrast: Float = 4.5f): Int {
        val hsv = rgbToHsv(red(color), green(color), blue(color))
        val lift = luminance(background) < 0.18f
        var v = hsv[2]
        var s = hsv[1]
        var c = color
        var guard = 0
        while (contrastRatio(c, background) < minContrast && guard++ < 80) {
            if (lift) {
                // 深色背景：先提亮，白色仍不足则去饱和
                if (v < 1f) v = (v + 0.02f).coerceAtMost(1f) else s = (s - 0.02f).coerceAtLeast(0f)
            } else {
                // 浅色背景：先压暗，纯黑已经是最暗
                if (v > 0f) v = (v - 0.02f).coerceAtLeast(0f) else break
            }
            hsv[1] = s
            hsv[2] = v
            c = hsvToColor(hsv)
            if (lift && v >= 1f && s <= 0f) break
        }
        return c
    }

    /** 与白色前景的 WCAG 对比度 */
    fun whiteContrast(color: Int): Float = 1.05f / (luminance(color) + 0.05f)

    /** 按比例线性混合两种颜色 */
    fun blend(from: Int, to: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        return rgb(
            (red(from) + (red(to) - red(from)) * k).roundToInt(),
            (green(from) + (green(to) - green(from)) * k).roundToInt(),
            (blue(from) + (blue(to) - blue(from)) * k).roundToInt(),
        )
    }

    /** 标准 RGB→HSV（H: 0..360，S/V: 0..1），与 android.graphics.Color.RGBToHSV 等价 */
    fun rgbToHsv(r: Int, g: Int, b: Int): FloatArray {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val max = maxOf(rf, gf, bf)
        val min = minOf(rf, gf, bf)
        val delta = max - min
        var h = when {
            delta == 0f -> 0f
            max == rf -> 60f * (((gf - bf) / delta) % 6f)
            max == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }
        if (h < 0f) h += 360f
        val s = if (max == 0f) 0f else delta / max
        return floatArrayOf(h, s, max)
    }

    /** 标准 HSV→RGB，与 android.graphics.Color.HSVToColor 等价（四舍五入到整数通道） */
    fun hsvToColor(hsv: FloatArray): Int {
        val h = ((hsv[0] % 360f) + 360f) % 360f
        val s = hsv[1].coerceIn(0f, 1f)
        val v = hsv[2].coerceIn(0f, 1f)
        if (s == 0f) {
            val c = (v * 255f).roundToInt().coerceIn(0, 255)
            return rgb(c, c, c)
        }
        val sector = h / 60f
        val i = floor(sector).toInt()
        val f = sector - i
        val p = v * (1f - s)
        val q = v * (1f - s * f)
        val t = v * (1f - s * (1f - f))
        val (rf, gf, bf) = when (i % 6) {
            0 -> Triple(v, t, p)
            1 -> Triple(q, v, p)
            2 -> Triple(p, v, t)
            3 -> Triple(p, q, v)
            4 -> Triple(t, p, v)
            else -> Triple(v, p, q)
        }
        return rgb(
            (rf * 255f).roundToInt().coerceIn(0, 255),
            (gf * 255f).roundToInt().coerceIn(0, 255),
            (bf * 255f).roundToInt().coerceIn(0, 255),
        )
    }

}
