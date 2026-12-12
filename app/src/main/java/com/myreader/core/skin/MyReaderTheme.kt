package com.myreader.core.skin

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

val LocalSkinConfig = staticCompositionLocalOf { BuiltInSkins.InkPaper }

@Composable
fun MyReaderTheme(
    skin: SkinConfig = BuiltInSkins.InkPaper,
    content: @Composable () -> Unit
) {
    SkinThemeContent(skin, updateSystemBars = true, content = content)
}

@Composable
internal fun SkinThemeContent(
    skin: SkinConfig,
    updateSystemBars: Boolean,
    content: @Composable () -> Unit
) {
    val bg = argb(skin.backgroundColor)
    val surface = argb(skin.surfaceColor).copy(alpha = skin.cardAlpha.coerceIn(0.45f, 1f))
    val surfaceVariant = argb(skin.surfaceVariantColor).copy(alpha = (skin.cardAlpha * 0.96f).coerceIn(0.4f, 1f))
    val primary = argb(skin.primaryColor)
    val secondary = argb(skin.secondaryColor)
    val textPrimary = argb(skin.textPrimaryColor)
    val textSecondary = argb(skin.textSecondaryColor)
    val border = argb(skin.borderColor)

    fun foreground(color: Color) = if (color.luminance() > 0.179f) Color.Black else Color.White

    val colorScheme = if (skin.isDark) {
        darkColorScheme(
            primary = primary,
            onPrimary = foreground(primary),
            secondary = secondary,
            onSecondary = foreground(secondary),
            background = bg,
            onBackground = textPrimary,
            surface = surface,
            onSurface = textPrimary,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = textSecondary,
            outline = border,
            outlineVariant = border.copy(alpha = 0.5f)
        )
    } else {
        lightColorScheme(
            primary = primary,
            onPrimary = foreground(primary),
            secondary = secondary,
            onSecondary = foreground(secondary),
            background = bg,
            onBackground = textPrimary,
            surface = surface,
            onSurface = textPrimary,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = textSecondary,
            outline = border,
            outlineVariant = border.copy(alpha = 0.5f)
        )
    }

    val fontFamily = when (skin.fontStyle) {
        SkinFontStyle.SERIF -> FontFamily.Serif
        SkinFontStyle.SANS -> FontFamily.SansSerif
        SkinFontStyle.ROUNDED -> FontFamily.SansSerif
    }

    val typography = Typography(
        displaySmall = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 28.sp,
            lineHeight = 36.sp,
            letterSpacing = (-0.25).sp
        ),
        headlineMedium = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 22.sp,
            lineHeight = 30.sp
        ),
        titleLarge = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 18.sp,
            lineHeight = 25.sp
        ),
        titleMedium = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 15.sp,
            lineHeight = 22.sp
        ),
        bodyLarge = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 15.sp,
            lineHeight = 24.sp
        ),
        bodyMedium = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 13.5.sp,
            lineHeight = 20.sp
        ),
        labelLarge = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 13.sp,
            lineHeight = 18.sp
        ),
        labelSmall = TextStyle(
            fontFamily = fontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            lineHeight = 14.sp
        )
    )

    val r = skin.cardCornerRadiusDp.coerceIn(6f, 28f)
    val shapes = Shapes(
        small = RoundedCornerShape((r * 0.55f).dp),
        medium = RoundedCornerShape(r.dp),
        large = RoundedCornerShape((r * 1.25f).coerceAtMost(32f).dp)
    )

    val view = LocalView.current
    if (updateSystemBars && !view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !skin.isDark
            insetsController.isAppearanceLightNavigationBars = !skin.isDark
        }
    }

    CompositionLocalProvider(LocalSkinConfig provides skin) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            shapes = shapes,
            content = content
        )
    }
}
