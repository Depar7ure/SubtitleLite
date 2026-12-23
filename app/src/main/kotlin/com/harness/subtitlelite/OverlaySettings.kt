package com.harness.subtitlelite

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings

/** 只保存显示选项。未选择过显示方式时，首次开始字幕会询问，但不会自动打开浮窗。 */
internal data class OverlaySettings(
    val enabled: Boolean,
    val fontSp: Int,
    val position: Int,
    val opacity: Int,
    val showTranslation: Boolean
) {
    companion object {
        const val TOP = 0
        const val CENTER = 1
        const val BOTTOM = 2
        const val MIN_FONT = 14
        const val MAX_FONT = 28
        const val MIN_OPACITY = 50
        const val MAX_OPACITY = 78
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
            OverlaySettings(
                getBoolean(ENABLED, false),
                getInt("font", 19).coerceIn(MIN_FONT, MAX_FONT),
                getInt("position", BOTTOM).coerceIn(TOP, BOTTOM),
                getInt("opacity", MAX_OPACITY).coerceIn(MIN_OPACITY, MAX_OPACITY),
                getBoolean("translation", true)
            )
        }
    }

    fun saveStyle(context: Context) {
        preferences(context).edit().putInt("font", fontSp).putInt("position", position)
            .putInt("opacity", opacity).putBoolean("translation", showTranslation).apply()
    }
}
