package com.harness.subtitlelite

import kotlin.math.pow

/**
 * 原文/译文各自独立的字体键、字号与颜色（ARGB）。`fontKey` 为空表示系统 sans-serif-medium；
 * 非空只允许应用私有字体目录内的受控文件名，不保存外部绝对 URI。
 */
internal data class CaptionTextStyle(
    val fontKey: String = "",
    val fontSp: Int = 19,
    val colorArgb: Int = SOURCE_DEFAULT
) {
    companion object {
        const val MIN_FONT = 14
        const val MAX_FONT = 28
        const val SOURCE_DEFAULT = 0xFFFFFFFF.toInt()
        const val TRANSLATION_DEFAULT = 0xFFAAFFE3.toInt()
        val sourceDefault = CaptionTextStyle("", 19, SOURCE_DEFAULT)
        val translationDefault = CaptionTextStyle("", 19, TRANSLATION_DEFAULT)
    }
}

/**
 * 与 Alpha1 兼容的 v2 视觉设置；默认值（100/100、19sp、原白/译浅绿、系统动态色、无玻璃）不改变旧行为。
 * `heightProgress` 独立于旧 `heightPercent`：null 表示未设置（保留旧自适应/可重置），
 * 非 null 为 0..1000 的明确高度进度（0=当前字体所需高度，1000=半屏/安全区上限）。
 */
internal data class OverlayVisualStyle(
    val widthPercent: Int = 100,
    val heightPercent: Int = 100,
    val source: CaptionTextStyle = CaptionTextStyle.sourceDefault,
    val translation: CaptionTextStyle = CaptionTextStyle.translationDefault,
    /** 0=系统动态色（API31+；旧版回退品牌色），1=品牌浅色，2=品牌深色。 */
    val themeMode: Int = THEME_SYSTEM_DYNAMIC,
    /** 轻量半透明玻璃拟态预设；只改变 Drawable，不做真实模糊。 */
    val glass: Boolean = false,
    /** 0=保守（Alpha1 等价）、1=均衡（实验）、2=灵敏（实验）。仅影响下一次开始的会话。 */
    val boundaryProfile: Int = 0,
    /** 显式设置优先于旧 heightPercent，决定有字主窗高度上限。 */
    val heightProgress: Int? = null,
    /** 降低实时字幕条底色浓度，展开面板仍使用深底。不覆盖已有字号、颜色和字体文件。 */
    val lightStrips: Boolean = false
) {
    companion object {
        const val MIN_PERCENT = 50
        const val MAX_PERCENT = 100
        const val THEME_SYSTEM_DYNAMIC = 0
        const val THEME_BRAND_LIGHT = 1
        const val THEME_BRAND_DARK = 2
        val defaults = OverlayVisualStyle()
    }
}

internal object OverlayStyleRules {
    private val FONT_KEY = Regex("[A-Za-z0-9_-]{1,40}\\.(ttf|otf)")

    fun clampFontSp(value: Int) = value.coerceIn(CaptionTextStyle.MIN_FONT, CaptionTextStyle.MAX_FONT)
    fun clampPercent(value: Int) = value.coerceIn(OverlayVisualStyle.MIN_PERCENT, OverlayVisualStyle.MAX_PERCENT)
    fun clampTheme(value: Int) = value.coerceIn(OverlayVisualStyle.THEME_SYSTEM_DYNAMIC, OverlayVisualStyle.THEME_BRAND_DARK)
    fun clampBoundary(value: Int) = value.coerceIn(0, 2)
    fun clampHeightProgress(value: Int) = value.coerceIn(0, AdaptiveOverlaySizing.HEIGHT_PROGRESS_MAX)

    /** 偏好读取的纯逻辑：键不存在保持 null（旧自适应），存在才夹取为 0..1000，便于离线验证兼容读取。 */
    fun decodeHeightProgress(present: Boolean, stored: Int): Int? =
        if (present) clampHeightProgress(stored) else null

    /** 只接受私有目录内的安全文件名；任何路径分隔符、空白、未知扩展名都回退系统字体。 */
    fun sanitizeFontKey(key: String): String = key.trim().takeIf { FONT_KEY.matches(it) } ?: ""

    private fun normalizeText(style: CaptionTextStyle, fallback: Int): CaptionTextStyle {
        // 颜色强制不透明；透明字色会让字幕消失。非法/全透明回退该行默认色。
        val rgb = style.colorArgb and 0xFFFFFF
        val color = if ((style.colorArgb ushr 24) == 0) fallback else (0xFF000000.toInt() or rgb)
        return CaptionTextStyle(sanitizeFontKey(style.fontKey), clampFontSp(style.fontSp), color)
    }

    fun normalize(style: OverlayVisualStyle): OverlayVisualStyle = style.copy(
        widthPercent = clampPercent(style.widthPercent),
        heightPercent = clampPercent(style.heightPercent),
        source = normalizeText(style.source, CaptionTextStyle.SOURCE_DEFAULT),
        translation = normalizeText(style.translation, CaptionTextStyle.TRANSLATION_DEFAULT),
        themeMode = clampTheme(style.themeMode),
        boundaryProfile = clampBoundary(style.boundaryProfile),
        heightProgress = style.heightProgress?.let { clampHeightProgress(it) }
    )

    fun parseHexColor(text: String): Int? {
        val hex = text.trim().removePrefix("#")
        if (!hex.matches(Regex("[0-9a-fA-F]{6}"))) return null
        return 0xFF000000.toInt() or hex.toInt(16)
    }

    fun formatHexColor(argb: Int): String = "#%06X".format(argb and 0xFFFFFF)

    private fun linear(channel: Int): Double {
        val c = (channel and 0xFF) / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    fun relativeLuminance(argb: Int): Double =
        0.2126 * linear(argb shr 16) + 0.7152 * linear(argb shr 8) + 0.0722 * linear(argb)

    fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    fun mix(a: Int, b: Int, fractionOfB: Double): Int {
        val t = fractionOfB.coerceIn(0.0, 1.0)
        fun channel(shift: Int): Int {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * t).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /**
     * 在给定面板底色上保证大字幕可读：已达标返回原色；否则保持色相向最近的黑/白混合，
     * 直到对比度达到 minimum（默认 3:1，WCAG 大字阈值）。仅影响渲染，不改写用户保存的原色。
     */
    fun readable(argb: Int, background: Int, minimum: Double = 3.0): Int {
        val opaque = 0xFF000000.toInt() or (argb and 0xFFFFFF)
        if (contrastRatio(opaque, background) >= minimum) return opaque
        val towardLight = mix(opaque, 0xFFFFFFFF.toInt(), 0.0)
        val towardDark = mix(opaque, 0xFF000000.toInt(), 0.0)
        var light = opaque
        var dark = opaque
        for (step in 1..20) {
            light = mix(opaque, 0xFFFFFFFF.toInt(), step / 20.0)
            dark = mix(opaque, 0xFF000000.toInt(), step / 20.0)
            val lightOk = contrastRatio(light, background) >= minimum
            val darkOk = contrastRatio(dark, background) >= minimum
            if (lightOk || darkOk) {
                val lightRatio = contrastRatio(light, background)
                val darkRatio = contrastRatio(dark, background)
                return when {
                    lightOk && darkOk -> if (lightRatio >= darkRatio) light else dark
                    lightOk -> light
                    else -> dark
                }
            }
        }
        return if (contrastRatio(towardLight, background) >= contrastRatio(towardDark, background)) 0xFFFFFFFF.toInt()
        else 0xFF000000.toInt()
    }

    /** 面板与用户字色做对比校正后的最终显示颜色；测试与视图共用。 */
    fun displayColor(preferredArgb: Int, panelBackground: Int): Int = readable(preferredArgb, panelBackground, 3.0)
}

/** Material 风格角色的纯数据映射；Android 层只负责从系统动态色或品牌色填入。 */
internal data class ThemeRoles(
    val isDark: Boolean,
    val dynamic: Boolean,
    val primary: Int,
    val onPrimary: Int,
    val secondaryContainer: Int,
    val onSecondaryContainer: Int,
    val surface: Int,
    val onSurface: Int,
    val surfaceVariant: Int,
    val onSurfaceVariant: Int,
    val outline: Int,
    val card: Int,
    val error: Int,
    val onError: Int
)

internal data class OverlayColors(
    val panelTop: Int,
    val panelBottom: Int,
    val stroke: Int,
    val hint: Int,
    val accent: Int,
    val chipBg: Int,
    val controlBg: Int,
    val controlText: Int,
    val controlTextMuted: Int
) {
    val contrastBase: Int get() = if (panelTop != panelBottom)
        OverlayStyleRules.mix(panelTop, panelBottom, 0.5) else panelBottom
}

internal object ThemeRules {
    val brandLight = ThemeRoles(
        isDark = false, dynamic = false,
        primary = 0xFF11675D.toInt(), onPrimary = 0xFFFFFFFF.toInt(),
        secondaryContainer = 0xFFDEF1EC.toInt(), onSecondaryContainer = 0xFF152E30.toInt(),
        surface = 0xFFF3F7F6.toInt(), onSurface = 0xFF152E30.toInt(),
        surfaceVariant = 0xFFE8F4F1.toInt(), onSurfaceVariant = 0xFF506566.toInt(),
        outline = 0xFFB4C4C1.toInt(), card = 0xFFFFFFFF.toInt(),
        error = 0xFF9C3727.toInt(), onError = 0xFFFFFFFF.toInt()
    )
    val brandDark = ThemeRoles(
        isDark = true, dynamic = false,
        primary = 0xFF8DD5C7.toInt(), onPrimary = 0xFF003630.toInt(),
        secondaryContainer = 0xFF264844.toInt(), onSecondaryContainer = 0xFFB9F0E5.toInt(),
        surface = 0xFF0A1212.toInt(), onSurface = 0xFFE1EBE8.toInt(),
        surfaceVariant = 0xFF1E2A29.toInt(), onSurfaceVariant = 0xFFB2C4C0.toInt(),
        outline = 0xFF647673.toInt(), card = 0xFF14201F.toInt(),
        error = 0xFFFFB4AB.toInt(), onError = 0xFF690005.toInt()
    )

    /** 浮窗始终使用深色底板以衬托可自选字色；动态色仅给底板轻微染色，不改用户字色偏好。 */
    fun overlayColors(roles: ThemeRoles, glass: Boolean): OverlayColors {
        val base = 0xFF081013.toInt()
        val panel = OverlayStyleRules.mix(base, roles.primary, 0.16)
        val top = if (glass) OverlayStyleRules.mix(panel, 0xFFFFFFFF.toInt(), 0.22) else panel
        val bottom = if (glass) OverlayStyleRules.mix(panel, 0xFF000000.toInt(), 0.18) else panel
        val contrastBase = if (glass) OverlayStyleRules.mix(top, bottom, 0.5) else bottom
        val stroke = if (glass) OverlayStyleRules.mix(panel, 0xFFFFFFFF.toInt(), 0.55) else bottom
        val hint = OverlayStyleRules.readable(OverlayStyleRules.mix(panel, 0xFFFFFFFF.toInt(), 0.62), contrastBase, 4.5)
        val accent = OverlayStyleRules.readable(OverlayStyleRules.mix(panel, roles.primary, 0.78), contrastBase, 4.5)
        val chipBg = OverlayStyleRules.mix(panel, roles.primary, 0.22)
        val controlBg = if (glass) OverlayStyleRules.mix(panel, 0xFFFFFFFF.toInt(), 0.14) else panel
        val controlText = OverlayStyleRules.readable(0xFFFFFFFF.toInt(), controlBg, 4.5)
        val mutedText = OverlayStyleRules.readable(OverlayStyleRules.mix(controlBg, 0xFFFFFFFF.toInt(), 0.65), controlBg, 4.5)
        return OverlayColors(top, bottom, stroke, hint, accent, chipBg, controlBg, controlText, mutedText)
    }
}
