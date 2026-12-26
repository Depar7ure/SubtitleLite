package com.harness.subtitlelite

import android.content.Context
import android.content.res.Configuration
import android.os.Build

/**
 * Material You 风格角色读取：API 31+ 默认读取系统提供的 Monet 动态色资源（由系统从壁纸生成）；
 * API 29–30 或用户选择品牌色时回退到固定品牌浅/深色。不尝试读取壁纸或重建官方色板。
 */
internal object AppTheme {
    private fun night(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun roles(context: Context, mode: Int = OverlaySettings.read(context).visual.themeMode): ThemeRoles {
        val dark = when (mode) {
            OverlayVisualStyle.THEME_BRAND_LIGHT -> false
            OverlayVisualStyle.THEME_BRAND_DARK -> true
            else -> night(context)
        }
        if (mode == OverlayVisualStyle.THEME_SYSTEM_DYNAMIC && Build.VERSION.SDK_INT >= 31) {
            fun c(id: Int): Int = context.getColor(id)
            return if (!dark) ThemeRoles(
                isDark = false, dynamic = true,
                primary = c(android.R.color.system_accent1_600),
                onPrimary = c(android.R.color.system_accent1_0),
                secondaryContainer = c(android.R.color.system_accent1_100),
                onSecondaryContainer = c(android.R.color.system_accent1_900),
                surface = c(android.R.color.system_neutral1_50),
                onSurface = c(android.R.color.system_neutral1_900),
                surfaceVariant = c(android.R.color.system_neutral2_100),
                onSurfaceVariant = c(android.R.color.system_neutral2_700),
                outline = c(android.R.color.system_neutral2_500),
                card = c(android.R.color.system_neutral1_0),
                error = ThemeRules.brandLight.error, onError = ThemeRules.brandLight.onError
            ) else ThemeRoles(
                isDark = true, dynamic = true,
                primary = c(android.R.color.system_accent1_200),
                onPrimary = c(android.R.color.system_accent1_900),
                secondaryContainer = c(android.R.color.system_accent1_700),
                onSecondaryContainer = c(android.R.color.system_accent1_100),
                surface = c(android.R.color.system_neutral1_900),
                onSurface = c(android.R.color.system_neutral1_100),
                surfaceVariant = c(android.R.color.system_neutral2_800),
                onSurfaceVariant = c(android.R.color.system_neutral2_200),
                outline = c(android.R.color.system_neutral2_500),
                card = c(android.R.color.system_neutral1_800),
                error = ThemeRules.brandDark.error, onError = ThemeRules.brandDark.onError
            )
        }
        return (if (dark) ThemeRules.brandDark else ThemeRules.brandLight).copy(dynamic = false)
    }

    fun overlayColors(context: Context, glass: Boolean): OverlayColors =
        ThemeRules.overlayColors(roles(context), glass)
}
