package com.myreader.core.skin

import kotlin.math.pow

internal object SkinContrast {
    private const val MIN_READABLE_RATIO = 4.5
    private const val BLACK = 0xFF000000L
    private const val WHITE = 0xFFFFFFFFL

    private data class Rgb(val r: Double, val g: Double, val b: Double)

    fun ratio(foreground: Long, background: Long): Double {
        val bg = rgb(background)
        val fg = compositeOver(foreground, bg)
        return contrastRatio(fg, bg)
    }

    fun score(skin: SkinConfig): Double {
        val bg = rgb(skin.backgroundColor)
        val surface = compositeOver(skin.surfaceColor, bg)
        val textOnBg = compositeOver(skin.textPrimaryColor, bg)
        val textOnSurface = compositeOver(skin.textPrimaryColor, surface)
        return minOf(
            contrastRatio(textOnBg, bg),
            contrastRatio(textOnSurface, surface)
        )
    }

    fun improve(skin: SkinConfig): SkinConfig {
        if (score(skin) >= MIN_READABLE_RATIO) return skin
        val darkText = skin.copy(textPrimaryColor = BLACK)
        val lightText = skin.copy(textPrimaryColor = WHITE)
        val darkScore = score(darkText)
        val lightScore = score(lightText)
        if (maxOf(lightScore, darkScore) <= score(skin)) return skin
        return if (lightScore > darkScore || (lightScore == darkScore && skin.isDark)) {
            lightText
        } else {
            darkText
        }
    }

    private fun contrastRatio(foreground: Rgb, background: Rgb): Double {
        val fgLuminance = luminance(foreground)
        val bgLuminance = luminance(background)
        val lighter = maxOf(fgLuminance, bgLuminance)
        val darker = minOf(fgLuminance, bgLuminance)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun compositeOver(foreground: Long, background: Rgb): Rgb {
        val a = alpha(foreground)
        val inv = 1.0 - a
        return Rgb(
            r = red(foreground) * a + background.r * inv,
            g = green(foreground) * a + background.g * inv,
            b = blue(foreground) * a + background.b * inv
        )
    }

    private fun luminance(color: Rgb): Double =
        0.2126 * linearize(color.r) +
            0.7152 * linearize(color.g) +
            0.0722 * linearize(color.b)

    private fun linearize(channel: Double): Double =
        if (channel <= 0.04045) {
            channel / 12.92
        } else {
            ((channel + 0.055) / 1.055).pow(2.4)
        }

    private fun rgb(argb: Long): Rgb = Rgb(
        r = red(argb),
        g = green(argb),
        b = blue(argb)
    )

    private fun alpha(argb: Long): Double = ((argb ushr 24) and 0xFFL) / 255.0
    private fun red(argb: Long): Double = ((argb ushr 16) and 0xFFL) / 255.0
    private fun green(argb: Long): Double = ((argb ushr 8) and 0xFFL) / 255.0
    private fun blue(argb: Long): Double = (argb and 0xFFL) / 255.0
}
