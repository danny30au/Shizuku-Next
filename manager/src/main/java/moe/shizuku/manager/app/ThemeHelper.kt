package moe.shizuku.manager.app

import android.content.Context
import android.os.Build
import android.util.TypedValue
import androidx.annotation.StyleRes
import com.google.android.material.snackbar.Snackbar
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.core.util.ResourceUtils

object ThemeHelper {

    private const val THEME_DEFAULT = "DEFAULT"
    private const val THEME_BLACK = "BLACK"
    private const val THEME_BLACK_BACKGROUND = "BLACK_BACKGROUND"

    @JvmStatic
    fun isBlackNightTheme(context: Context): Boolean =
        ShizukuSettings.getPreferences()
            .getBoolean(ShizukuSettings.Keys.KEY_BLACK_NIGHT_THEME, EnvironmentUtils.isWatch())

    @JvmStatic
    fun isAmoledBackgroundOnly(): Boolean =
        ShizukuSettings.getPreferences()
            .getBoolean(ShizukuSettings.Keys.KEY_AMOLED_BACKGROUND_ONLY, false)

    @JvmStatic
    fun isUsingSystemColor(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ShizukuSettings.getPreferences()
                .getBoolean(ShizukuSettings.Keys.KEY_USE_SYSTEM_COLOR, true)

    @JvmStatic
    fun getTheme(context: Context): String {
        if (isBlackNightTheme(context) && ResourceUtils.isNightMode(context.resources.configuration)) {
            return if (isAmoledBackgroundOnly()) THEME_BLACK_BACKGROUND else THEME_BLACK
        }
        return ShizukuSettings.getPreferences()
            .getString(ShizukuSettings.Keys.KEY_LIGHT_THEME, THEME_DEFAULT)
            ?: THEME_DEFAULT
    }

    @JvmStatic
    @StyleRes
    fun getThemeStyleRes(context: Context): Int = when (getTheme(context)) {
        THEME_BLACK -> R.style.ThemeOverlay_Black
        THEME_BLACK_BACKGROUND -> R.style.ThemeOverlay_Black_Background
        else -> R.style.ThemeOverlay
    }

    @JvmStatic
    fun applySnackbarTheme(context: Context, snackbar: Snackbar) {
        snackbar
            .setBackgroundTint(resolveColor(context, com.google.android.material.R.attr.colorPrimaryContainer))
            .setTextColor(resolveColor(context, com.google.android.material.R.attr.colorOnSurface))
            .setActionTextColor(resolveColor(context, android.R.attr.colorPrimary))
    }

    private fun resolveColor(context: Context, colorAttr: Int): Int {
        val typedValue = TypedValue()
        context.theme.resolveAttribute(colorAttr, typedValue, true)
        return typedValue.data
    }
}
