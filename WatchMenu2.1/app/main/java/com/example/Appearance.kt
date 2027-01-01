package com.example

import android.content.Context
import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material3.Icon
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext

enum class ThemeMode(val label: String, val icon: ImageVector) {
    LIGHT("Light", Icons.Filled.LightMode),
    GRAY("Gray", Icons.Filled.Contrast),
    DARK("Dark", Icons.Filled.DarkMode),
    DYNAMIC("Dynamic", Icons.Filled.AutoAwesome)
}

data class NPalette(
    val isLight: Boolean,
    val bg: Color,
    val card: Color,
    val cardHi: Color,
    val row: Color,
    val line: Color,
    val text: Color,
    val dim: Color,
    val accent: Color = Color(0xFFD71921),
    val onAccent: Color = Color.White,
    val green: Color = Color(0xFF6FD08C)
)

/** The phone app's theme choice and the colors that go with it. */
object Appearance {
    private const val PREFS = "appearance"
    private const val KEY_MODE = "mode"

    private val dark = NPalette(
        isLight = false,
        bg = Color(0xFF000000), card = Color(0xFF161618), cardHi = Color(0xFF262629), row = Color(0xFF1C1C1E),
        line = Color(0xFF303033), text = Color.White, dim = Color(0xFF8E8E93)
    )
    private val gray = NPalette(
        isLight = false,
        bg = Color(0xFF2B2B2E), card = Color(0xFF38383C), cardHi = Color(0xFF48484D), row = Color(0xFF3A3A3E),
        line = Color(0xFF55555A), text = Color.White, dim = Color(0xFFB4B4BA)
    )
    private val light = NPalette(
        isLight = true,
        bg = Color(0xFFF2F2F4), card = Color.White, cardHi = Color(0xFFE4E4E8), row = Color.White,
        line = Color(0xFFD0D0D5), text = Color(0xFF111113), dim = Color(0xFF66666C), green = Color(0xFF1E7F45)
    )

    var mode by mutableStateOf(ThemeMode.DARK)
        private set
    var palette by mutableStateOf(dark)

    fun load(context: Context) {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MODE, null)
        mode = ThemeMode.entries.firstOrNull { it.name == saved } ?: ThemeMode.DARK
    }

    fun select(context: Context, value: ThemeMode) {
        mode = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODE, value.name).apply()
    }

    /** Dynamic takes the wallpaper colors and follows the phone's light/dark setting (Android 12 and newer). */
    fun paletteFor(context: Context, mode: ThemeMode, systemDark: Boolean): NPalette = when (mode) {
        ThemeMode.LIGHT -> light
        ThemeMode.GRAY -> gray
        ThemeMode.DARK -> dark
        ThemeMode.DYNAMIC -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val s = if (systemDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            NPalette(
                isLight = !systemDark,
                bg = s.surface, card = s.surfaceContainer, cardHi = s.surfaceContainerHighest, row = s.surfaceContainerHigh,
                line = s.outlineVariant, text = s.onSurface, dim = s.onSurfaceVariant,
                accent = s.primary, onAccent = s.onPrimary,
                green = if (systemDark) dark.green else light.green
            )
        } else if (systemDark) dark else light
    }
}

@Composable
fun AppearancePage() {
    val context = LocalContext.current
    SGroup(*ThemeMode.entries.map { option ->
        @Composable {
            SRow(option.label, option.icon, onClick = { Appearance.select(context, option) }, chevron = false) {
                if (Appearance.mode == option) Icon(Icons.Filled.Check, "Selected", tint = NColors.Red)
            }
        }
    }.toTypedArray())
}
