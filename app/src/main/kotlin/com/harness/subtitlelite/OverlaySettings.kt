package com.harness.subtitlelite

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings

/** 只保存显示选项。Alpha1 的 font/position/opacity/translation 键仍可读取并迁移为 v2 视觉设置。 */
internal data class OverlaySettings(
    val enabled: Boolean,
    val position: Int,
    val opacity: Int,
    val showTranslation: Boolean,
    val moveMode: Int = DIRECT,
    val visual: OverlayVisualStyle = OverlayVisualStyle()
) {
    /** 兼容旧调用；Alpha2 起原文/译文分别使用 `visual.source.fontSp` 与 `visual.translation.fontSp`。 */
    val fontSp: Int get() = visual.source.fontSp

    companion object {
        const val TOP = 0
        const val CENTER = 1
        const val BOTTOM = 2
        const val MIN_FONT = CaptionTextStyle.MIN_FONT
        const val MAX_FONT = CaptionTextStyle.MAX_FONT
        const val MIN_OPACITY = 50
        const val MAX_OPACITY = 78
        const val DIRECT = 0
        const val BUTTON = 1
        const val MOVE_MODE = "move_mode"
        const val BOUNDARY_PROFILE = "boundary_profile"
        /** 新高度进度 0..1000；键缺失=未设置，继续使用旧 height_percent 自适应。 */
        const val HEIGHT_PROGRESS = "height_progress"
        private const val ENABLED = "enabled"

        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences("subtitle_overlay", Context.MODE_PRIVATE)

        fun hasChoice(context: Context) = preferences(context).contains(ENABLED)

        fun setEnabled(context: Context, enabled: Boolean) {
            preferences(context).edit().putBoolean(ENABLED, enabled).apply()
        }

        fun allowed(context: Context): Boolean = try {
            Settings.canDrawOverlays(context)
        } catch (_: RuntimeException) {
            false
        }

        fun read(context: Context): OverlaySettings = with(preferences(context)) {
            val legacyFont = getInt("font", 19)
            val visual = OverlayStyleRules.normalize(
                OverlayVisualStyle(
                    widthPercent = getInt("width_percent", 100),
                    heightPercent = getInt("height_percent", 100),
                    source = CaptionTextStyle(
                        fontKey = getString("font_source_key", "") ?: "",
                        fontSp = getInt("font_source_sp", legacyFont),
                        colorArgb = getInt("source_color", CaptionTextStyle.SOURCE_DEFAULT)
                    ),
                    translation = CaptionTextStyle(
                        fontKey = getString("font_translation_key", "") ?: "",
                        fontSp = getInt("font_translation_sp", legacyFont),
                        colorArgb = getInt("translation_color", CaptionTextStyle.TRANSLATION_DEFAULT)
                    ),
                    themeMode = getInt("theme_mode", OverlayVisualStyle.THEME_SYSTEM_DYNAMIC),
                    glass = getBoolean("glass_style", false),
                    lightStrips = getBoolean("light_strips", false),
                    boundaryProfile = getInt(BOUNDARY_PROFILE, 0),
                    heightProgress = OverlayStyleRules.decodeHeightProgress(
                        contains(HEIGHT_PROGRESS), getInt(HEIGHT_PROGRESS, 0)
                    )
                )
            )
            OverlaySettings(
                getBoolean(ENABLED, false),
                getInt("position", BOTTOM).coerceIn(TOP, BOTTOM),
                getInt("opacity", MAX_OPACITY).coerceIn(MIN_OPACITY, MAX_OPACITY),
                getBoolean("translation", true),
                getInt(MOVE_MODE, DIRECT).coerceIn(DIRECT, BUTTON),
                visual
            )
        }
    }

    fun saveStyle(context: Context) {
        val v = OverlayStyleRules.normalize(visual)
        val editor = preferences(context).edit()
            .putInt("font", v.source.fontSp)
            .putInt("position", position)
            .putInt("opacity", opacity.coerceIn(MIN_OPACITY, MAX_OPACITY))
            .putBoolean("translation", showTranslation)
            .putInt(MOVE_MODE, moveMode.coerceIn(DIRECT, BUTTON))
            .putInt("width_percent", v.widthPercent)
            .putInt("height_percent", v.heightPercent)
            .putString("font_source_key", v.source.fontKey)
            .putInt("font_source_sp", v.source.fontSp)
            .putInt("source_color", v.source.colorArgb)
            .putString("font_translation_key", v.translation.fontKey)
            .putInt("font_translation_sp", v.translation.fontSp)
            .putInt("translation_color", v.translation.colorArgb)
            .putInt("theme_mode", v.themeMode)
            .putBoolean("glass_style", v.glass)
            .putBoolean("light_strips", v.lightStrips)
            .putInt(BOUNDARY_PROFILE, v.boundaryProfile)
        // 未设置/重置推荐时删除新键，让旧 height_percent 自适应重新生效；旧键仍按原格式写入。
        val progress = v.heightProgress
        if (progress != null) editor.putInt(HEIGHT_PROGRESS, progress) else editor.remove(HEIGHT_PROGRESS)
        editor.apply()
    }
}
