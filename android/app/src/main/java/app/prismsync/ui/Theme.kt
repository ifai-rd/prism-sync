package app.prismsync.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Colours that mean the same thing on every platform. */
object PrismColors {
    val ok = Color(0xFF1FB85C)
    val warn = Color(0xFFFF9F0A)
    val offline = Color(0xFF9A9AA0)
}

// Fallback palette for Android 10/11 (no dynamic colour): warm, matching the design review.
private val Light = lightColorScheme(
    primary = Color(0xFF8A4B1C), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDBC8), onPrimaryContainer = Color(0xFF341100),
    secondaryContainer = Color(0xFFF3E6D8),
    background = Color(0xFFFDF8F2), surface = Color(0xFFFDF8F2),
    surfaceContainer = Color(0xFFF3ECE4), surfaceContainerHigh = Color(0xFFEDE5DC),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFFFB68D), onPrimary = Color(0xFF532200),
    primaryContainer = Color(0xFF6E3709), secondaryContainer = Color(0xFF3A2E25),
    background = Color(0xFF15110E), surface = Color(0xFF15110E),
    surfaceContainer = Color(0xFF221C18), surfaceContainerHigh = Color(0xFF2D2621),
)

@Composable
fun PrismTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme: ColorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> Dark
        else -> Light
    }
    val base = Typography()
    val typography = base.copy(
        displaySmall = base.displaySmall.copy(fontWeight = FontWeight.Bold, fontSize = 32.sp, letterSpacing = (-0.5).sp),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    )
    MaterialTheme(colorScheme = scheme, typography = typography, content = content)
}

val ScreenTitle = TextStyle(fontSize = 32.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
