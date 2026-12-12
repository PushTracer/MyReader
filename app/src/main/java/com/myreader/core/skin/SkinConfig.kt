package com.myreader.core.skin

import androidx.compose.ui.graphics.Color
import kotlinx.serialization.Serializable

@Serializable
enum class EffectType(val displayName: String, val subtitle: String) {
    NONE("无特效", "极致纯净省电"),
    PAPER_GRAIN("宣纸肌理", "细腻纸纹与温柔暗角"),
    SAKURA("樱吹雪", "柔和花瓣随风飘落"),
    SNOW("初雪静谧", "景深微光雪花轻舞"),
    FIREFLIES("林间流萤", "暖色萤火呼吸漂浮"),
    STARLIGHT("星尘微芒", "深空十字星光闪烁"),
    AURORA("极光流影", "流体极光光幕渐变"),
    INK_MIST("水墨云岚", "淡墨烟岚轻缓流动")
}

@Serializable
enum class SkinFontStyle(val displayName: String) {
    SERIF("典雅衬线"),
    SANS("现代无衬线"),
    ROUNDED("温润圆体")
}

@Serializable
enum class SkinPerformance(val displayName: String) {
    AUTO("自动"), LITE("轻量"), BALANCED("均衡"), HIGH("高画质")
}

@Serializable
data class SkinConfig(
    val id: String,
    val name: String,
    val author: String = "MyReader",
    val description: String = "",
    val isBuiltIn: Boolean = false,
    val isDark: Boolean = false,
    // Core color tokens (ARGB hex Long)
    val backgroundColor: Long,
    val surfaceColor: Long,
    val surfaceVariantColor: Long,
    val primaryColor: Long,
    val secondaryColor: Long,
    val textPrimaryColor: Long,
    val textSecondaryColor: Long,
    val borderColor: Long,
    // Material & Shape customization
    val cardCornerRadiusDp: Float = 18f,
    val cardAlpha: Float = 0.94f,
    val fontStyle: SkinFontStyle = SkinFontStyle.SERIF,
    // Custom background image (file path inside app skins dir, optional)
    val backgroundImagePath: String? = null,
    val backgroundDimAlpha: Float = 0.25f,
    val backgroundBlurDp: Float = 0f,
    // Effects Engine
    val effectType: EffectType = EffectType.NONE,
    val effectIntensity: Float = 0.65f,
    val effectSpeed: Float = 0.6f,
    val effectColorOverride: Long? = null,
    val pauseEffectInReader: Boolean = true,
    val performance: SkinPerformance = SkinPerformance.AUTO
) {
    fun bgColor(): Color = Color(backgroundColor.toULong() shl 32)
    fun surfColor(): Color = Color(surfaceColor.toULong() shl 32)
    fun surfVarColor(): Color = Color(surfaceVariantColor.toULong() shl 32)
    fun primColor(): Color = Color(primaryColor.toULong() shl 32)
    fun secColor(): Color = Color(secondaryColor.toULong() shl 32)
    fun txtPrimColor(): Color = Color(textPrimaryColor.toULong() shl 32)
    fun txtSecColor(): Color = Color(textSecondaryColor.toULong() shl 32)
    fun brdColor(): Color = Color(borderColor.toULong() shl 32)
    fun effColor(): Color? = effectColorOverride?.let { Color(it.toULong() shl 32) }
}

fun argb(hex: Long): Color = Color(hex.toInt())

object BuiltInSkins {
    val InkPaper = SkinConfig(
        id = "builtin_ink_paper",
        name = "宣纸雅韵",
        author = "MyReader Studio",
        description = "温润米白宣纸与松烟墨韵，点缀朱砂印章红",
        isBuiltIn = true,
        isDark = false,
        backgroundColor = 0xFFF6F1E7,
        surfaceColor = 0xFFFCF9F2,
        surfaceVariantColor = 0xFFECE4D5,
        primaryColor = 0xFFB83B2A,
        secondaryColor = 0xFF7A5C3E,
        textPrimaryColor = 0xFF231F1B,
        textSecondaryColor = 0xFF6B6257,
        borderColor = 0x223A2E22,
        cardCornerRadiusDp = 16f,
        cardAlpha = 0.96f,
        fontStyle = SkinFontStyle.SERIF,
        effectType = EffectType.PAPER_GRAIN,
        effectIntensity = 0.55f,
        effectSpeed = 0.4f,
        pauseEffectInReader = false
    )

    val ObsidianSilk = SkinConfig(
        id = "builtin_obsidian_silk",
        name = "深邃暗夜",
        author = "MyReader Studio",
        description = "OLED 柔黑丝绒质感，冷月银字与微光星尘",
        isBuiltIn = true,
        isDark = true,
        backgroundColor = 0xFF0C0E14,
        surfaceColor = 0xFF151923,
        surfaceVariantColor = 0xFF1E2432,
        primaryColor = 0xFF74A0FF,
        secondaryColor = 0xFFA68BFF,
        textPrimaryColor = 0xFFEAEFF7,
        textSecondaryColor = 0xFF8E99AD,
        borderColor = 0x26FFFFFF,
        cardCornerRadiusDp = 20f,
        cardAlpha = 0.90f,
        fontStyle = SkinFontStyle.SANS,
        effectType = EffectType.STARLIGHT,
        effectIntensity = 0.50f,
        effectSpeed = 0.45f,
        pauseEffectInReader = true
    )

    val SageMist = SkinConfig(
        id = "builtin_sage_mist",
        name = "林间雾绿",
        author = "MyReader Studio",
        description = "低饱和莫兰迪森绿，护眼舒缓与林间萤火",
        isBuiltIn = true,
        isDark = false,
        backgroundColor = 0xFFEBF1EC,
        surfaceColor = 0xFFF5F9F6,
        surfaceVariantColor = 0xFFDCE7DF,
        primaryColor = 0xFF2F6F54,
        secondaryColor = 0xFF6C8C74,
        textPrimaryColor = 0xFF1A2921,
        textSecondaryColor = 0xFF566B60,
        borderColor = 0x201E3A2C,
        cardCornerRadiusDp = 18f,
        cardAlpha = 0.94f,
        fontStyle = SkinFontStyle.SANS,
        effectType = EffectType.FIREFLIES,
        effectIntensity = 0.55f,
        effectSpeed = 0.45f,
        effectColorOverride = 0xFFD4A843,
        pauseEffectInReader = true
    )

    val SakuraBreeze = SkinConfig(
        id = "builtin_sakura_breeze",
        name = "樱吹雪",
        author = "MyReader Studio",
        description = "轻透落樱柔粉，伴随微风拂过的半透明花瓣",
        isBuiltIn = true,
        isDark = false,
        backgroundColor = 0xFFFDF3F6,
        surfaceColor = 0xFFFFFAFB,
        surfaceVariantColor = 0xFFF6E3E9,
        primaryColor = 0xFFD25B7E,
        secondaryColor = 0xFFE698AE,
        textPrimaryColor = 0xFF2F1E25,
        textSecondaryColor = 0xFF7D5D69,
        borderColor = 0x24C45175,
        cardCornerRadiusDp = 22f,
        cardAlpha = 0.90f,
        fontStyle = SkinFontStyle.ROUNDED,
        effectType = EffectType.SAKURA,
        effectIntensity = 0.65f,
        effectSpeed = 0.55f,
        pauseEffectInReader = true
    )

    val AuroraGlass = SkinConfig(
        id = "builtin_aurora_glass",
        name = "极光流影",
        author = "MyReader Studio",
        description = "深空流体极光背景，半透明毛玻璃卡片与冷光",
        isBuiltIn = true,
        isDark = true,
        backgroundColor = 0xFF070B16,
        surfaceColor = 0xFF121A2E,
        surfaceVariantColor = 0xFF1B2742,
        primaryColor = 0xFF4BE3D4,
        secondaryColor = 0xFF9F7AEA,
        textPrimaryColor = 0xFFF0F6FF,
        textSecondaryColor = 0xFF94A7C6,
        borderColor = 0x337CEEFF,
        cardCornerRadiusDp = 22f,
        cardAlpha = 0.76f,
        fontStyle = SkinFontStyle.SANS,
        effectType = EffectType.AURORA,
        effectIntensity = 0.75f,
        effectSpeed = 0.50f,
        pauseEffectInReader = true
    )

    val ParchmentGold = SkinConfig(
        id = "builtin_parchment_gold",
        name = "羊皮古卷",
        author = "MyReader Studio",
        description = "复古暖棕手稿质感，沉静水墨云岚意境",
        isBuiltIn = true,
        isDark = false,
        backgroundColor = 0xFFF0E4CE,
        surfaceColor = 0xFFF8F0DF,
        surfaceVariantColor = 0xFFE3D2B4,
        primaryColor = 0xFF8C5828,
        secondaryColor = 0xFFA67C52,
        textPrimaryColor = 0xFF2B2016,
        textSecondaryColor = 0xFF6E5B48,
        borderColor = 0x28543B20,
        cardCornerRadiusDp = 14f,
        cardAlpha = 0.95f,
        fontStyle = SkinFontStyle.SERIF,
        effectType = EffectType.INK_MIST,
        effectIntensity = 0.50f,
        effectSpeed = 0.35f,
        pauseEffectInReader = true
    )

    val Porcelain = InkPaper.copy(
        id = "builtin_porcelain", name = "雨过天青", description = "青瓷釉色与远山淡墨，留一页清静",
        backgroundColor = 0xFFE8F1F0, surfaceColor = 0xFFF8FCFA, surfaceVariantColor = 0xFFD6E6E5,
        primaryColor = 0xFF286264, secondaryColor = 0xFF526F78, textPrimaryColor = 0xFF193538,
        textSecondaryColor = 0xFF4A6568, borderColor = 0x30245657,
        effectType = EffectType.INK_MIST, effectIntensity = 0.32f, pauseEffectInReader = true
    )

    val MoonSnow = ObsidianSilk.copy(
        id = "builtin_moon_snow", name = "月落松雪", description = "靛蓝暮色里，一场轻雪悄然落下",
        backgroundColor = 0xFF101D2C, surfaceColor = 0xFF1B2B3C, surfaceVariantColor = 0xFF263A50,
        primaryColor = 0xFFB1D7EC, secondaryColor = 0xFFD4BE93, textPrimaryColor = 0xFFEAF3FA,
        textSecondaryColor = 0xFFB2C5D6, borderColor = 0x33B1D7EC,
        effectType = EffectType.SNOW, effectIntensity = 0.38f, effectSpeed = 0.32f
    )

    val RoseTea = InkPaper.copy(
        id = "builtin_rose_tea", name = "胭脂茶笺", description = "素笺微粉，干燥玫瑰与红茶的暖色",
        backgroundColor = 0xFFF6EBE6, surfaceColor = 0xFFFFF9F6, surfaceVariantColor = 0xFFEEDAD2,
        primaryColor = 0xFF883F50, secondaryColor = 0xFF785243, textPrimaryColor = 0xFF392627,
        textSecondaryColor = 0xFF73575A, borderColor = 0x33883F50,
        cardCornerRadiusDp = 12f, effectIntensity = 0.42f
    )

    val AmberNight = ObsidianSilk.copy(
        id = "builtin_amber_night", name = "琥珀书灯", description = "乌木书桌与暖金灯火，适合夜读",
        backgroundColor = 0xFF201B18, surfaceColor = 0xFF2D2621, surfaceVariantColor = 0xFF40352C,
        primaryColor = 0xFFEBC087, secondaryColor = 0xFFCCACA1, textPrimaryColor = 0xFFF5E9D7,
        textSecondaryColor = 0xFFCBB9A4, borderColor = 0x36EBC087,
        fontStyle = SkinFontStyle.SERIF, effectType = EffectType.FIREFLIES,
        effectIntensity = 0.34f, effectSpeed = 0.25f
    )

    val PureBlack = ObsidianSilk.copy(
        id = "builtin_oled_black", name = "息墨", description = "OLED 纯黑底色，关闭动效与光晕",
        backgroundColor = 0xFF000000, surfaceColor = 0xFF090909, surfaceVariantColor = 0xFF191919,
        primaryColor = 0xFFB2DBD3, secondaryColor = 0xFFCABEA5,
        textPrimaryColor = 0xFFE6E7E4, textSecondaryColor = 0xFFACB3AE,
        effectType = EffectType.NONE, cardAlpha = 1f
    )

    val Simple = InkPaper.copy(
        id = "builtin_simple", name = "留白", description = "清爽素面，纯色卡片与无衬线字体",
        backgroundColor = 0xFFF9FAFB, surfaceColor = 0xFFFFFFFF, surfaceVariantColor = 0xFFEFF1F4,
        primaryColor = 0xFF304F77, secondaryColor = 0xFF476173,
        textPrimaryColor = 0xFF1E2631, textSecondaryColor = 0xFF53606E,
        cardCornerRadiusDp = 10f, cardAlpha = 1f, effectType = EffectType.NONE, fontStyle = SkinFontStyle.SANS
    )

    val all: List<SkinConfig> = listOf(
        InkPaper,
        ObsidianSilk,
        SageMist,
        SakuraBreeze,
        AuroraGlass,
        ParchmentGold,
        Porcelain,
        MoonSnow,
        RoseTea,
        AmberNight,
        PureBlack,
        Simple
    )
}

internal fun SkinConfig.normalized(): SkinConfig = copy(
    name = name.trim().take(60).ifBlank { "自制皮肤" },
    author = author.take(80),
    description = description.take(240),
    cardCornerRadiusDp = cardCornerRadiusDp.bounded(6f, 28f, 18f),
    cardAlpha = cardAlpha.bounded(0.5f, 1f, 0.94f),
    backgroundDimAlpha = backgroundDimAlpha.bounded(0f, 0.85f, 0.25f),
    backgroundBlurDp = backgroundBlurDp.bounded(0f, 24f, 0f),
    effectIntensity = effectIntensity.bounded(0f, 1f, 0.65f),
    effectSpeed = effectSpeed.bounded(0.15f, 1.4f, 0.6f)
)

private fun Float.bounded(min: Float, max: Float, fallback: Float) =
    if (isFinite()) coerceIn(min, max) else fallback
