package org.autodroid.app.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.autodroid.app.R
import org.autodroid.app.core.*

/** Verde scuro e ambra dell'icona; rosso, blu e verde restano riservati ai tre tipi di blocco. */
private val Ink = Color(0xFF14201B); private val Pine = Color(0xFF1B3B30); private val Amber = Color(0xFFF2C14E)

private val light = lightColorScheme(
    primary = Pine, onPrimary = Color.White, primaryContainer = Amber, onPrimaryContainer = Color(0xFF2B2000), inversePrimary = Amber,
    secondary = Color(0xFF47594F), onSecondary = Color.White, secondaryContainer = Color(0xFFD9E4DC), onSecondaryContainer = Ink,
    tertiary = Color(0xFF7A5200), onTertiary = Color.White, tertiaryContainer = Color(0xFFFBE7B8), onTertiaryContainer = Color(0xFF3A2700),
    background = Color(0xFFF2F5F2), onBackground = Ink, surface = Color(0xFFF2F5F2), onSurface = Ink, surfaceVariant = Color(0xFFE1E8E3), onSurfaceVariant = Color(0xFF4C5A53),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFBFCFB), surfaceContainer = Color(0xFFEAEFEB), surfaceContainerHigh = Color(0xFFE4EAE6), surfaceContainerHighest = Color(0xFFDDE4DF),
    surfaceBright = Color.White, surfaceDim = Color(0xFFD6DDD8), surfaceTint = Pine, inverseSurface = Color(0xFF26332D), inverseOnSurface = Color(0xFFEEF3EF),
    outline = Color(0xFF75847B), outlineVariant = Color(0xFFC6D0C9), error = Color(0xFFA8261C), onError = Color.White, errorContainer = Color(0xFFFADAD5), onErrorContainer = Color(0xFF470A05),
)
private val dark = darkColorScheme(
    primary = Amber, onPrimary = Color(0xFF2B2000), primaryContainer = Amber, onPrimaryContainer = Color(0xFF2B2000), inversePrimary = Pine,
    secondary = Color(0xFFB4C6BB), onSecondary = Color(0xFF1E2C25), secondaryContainer = Color(0xFF2C3D35), onSecondaryContainer = Color(0xFFDCE8E0),
    tertiary = Color(0xFFE9C880), onTertiary = Color(0xFF3A2700), tertiaryContainer = Color(0xFF453512), onTertiaryContainer = Color(0xFFFBE7B8),
    background = Color(0xFF101815), onBackground = Color(0xFFE4EBE6), surface = Color(0xFF101815), onSurface = Color(0xFFE4EBE6), surfaceVariant = Color(0xFF2A3731), onSurfaceVariant = Color(0xFFA9B8B0),
    surfaceContainerLowest = Color(0xFF0B110F), surfaceContainerLow = Color(0xFF17211D), surfaceContainer = Color(0xFF1B2622), surfaceContainerHigh = Color(0xFF24302B), surfaceContainerHighest = Color(0xFF2E3B35),
    surfaceBright = Color(0xFF35433C), surfaceDim = Color(0xFF101815), surfaceTint = Amber, inverseSurface = Color(0xFFE4EBE6), inverseOnSurface = Color(0xFF1B2622),
    outline = Color(0xFF82938A), outlineVariant = Color(0xFF3A4942), error = Color(0xFFFFB0A5), onError = Color(0xFF5E130B), errorContainer = Color(0xFF6E1F16), onErrorContainer = Color(0xFFFFDAD4),
)

class Tone(val color: Color, val on: Color, val soft: Color)
class Palette(val trigger: Tone, val action: Tone, val constraint: Tone, val warn: Color, val ok: Color) {
    fun of(k: Kind) = when (k) { Kind.TRIGGER -> trigger; Kind.ACTION -> action; Kind.CONSTRAINT -> constraint }
}
private val lightPalette = Palette(Tone(Color(0xFFB8322A), Color.White, Color(0xFFF9E1DE)), Tone(Color(0xFF1D5BB0), Color.White, Color(0xFFDFE9F8)), Tone(Color(0xFF2B7440), Color.White, Color(0xFFDCEFE1)), Color(0xFF7A5200), Color(0xFF2B7440))
private val darkPalette = Palette(Tone(Color(0xFFFF9086), Color(0xFF3F0906), Color(0xFF43211E)), Tone(Color(0xFF93BDFF), Color(0xFF08254F), Color(0xFF1E3047)), Tone(Color(0xFF86D397), Color(0xFF0A3015), Color(0xFF1D3825)), Amber, Color(0xFF86D397))
val LocalPalette = staticCompositionLocalOf { lightPalette }

/** Cerchio = trigger, quadrato = azione, rombo = vincolo: la distinzione non dipende dal colore. */
private val Diamond = GenericShape { s, _ -> moveTo(s.width / 2, 0f); lineTo(s.width, s.height / 2); lineTo(s.width / 2, s.height); lineTo(0f, s.height / 2); close() }
val Kind.shape: Shape get() = when (this) { Kind.TRIGGER -> CircleShape; Kind.ACTION -> RoundedCornerShape(8.dp); Kind.CONSTRAINT -> Diamond }

private val Barlow = FontFamily(Font(R.font.barlow_regular), Font(R.font.barlow_medium, FontWeight.Medium), Font(R.font.barlow_semibold, FontWeight.SemiBold))
val Mono = FontFamily.Monospace
private fun ts(size: Int, line: Int, w: FontWeight = FontWeight.Normal, track: Double = 0.0) = TextStyle(fontFamily = Barlow, fontSize = size.sp, lineHeight = line.sp, fontWeight = w, letterSpacing = track.sp)
private val type = Typography(
    displaySmall = ts(34, 40, FontWeight.SemiBold, -0.3), headlineLarge = ts(30, 36, FontWeight.SemiBold, -0.2), headlineMedium = ts(26, 32, FontWeight.SemiBold, -0.2), headlineSmall = ts(23, 28, FontWeight.SemiBold),
    titleLarge = ts(21, 26, FontWeight.SemiBold), titleMedium = ts(17, 22, FontWeight.SemiBold), titleSmall = ts(15, 20, FontWeight.SemiBold),
    bodyLarge = ts(17, 24), bodyMedium = ts(15, 21), bodySmall = ts(13, 18, track = 0.1),
    labelLarge = ts(15, 20, FontWeight.SemiBold, 0.1), labelMedium = ts(13, 17, FontWeight.Medium, 0.1), labelSmall = ts(12, 16, FontWeight.Medium, 0.1),
)
private val shapes = Shapes(extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(10.dp), large = RoundedCornerShape(14.dp), extraLarge = RoundedCornerShape(20.dp))

@Composable fun darkWanted(): Boolean {
    val s by Store.settings.collectAsStateWithLifecycle()
    return when (s["theme"]) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
}

@Composable fun AutoDroidTheme(content: @Composable () -> Unit) {
    val s by Store.settings.collectAsStateWithLifecycle(); val night = darkWanted(); val c = LocalContext.current
    val colors = when {
        s["dynamic"] == "true" && Build.VERSION.SDK_INT >= 31 -> if (night) dynamicDarkColorScheme(c) else dynamicLightColorScheme(c)
        night -> dark
        else -> light
    }
    CompositionLocalProvider(LocalPalette provides if (night) darkPalette else lightPalette) { MaterialTheme(colors, shapes, type, content) }
}

fun applyLanguage() {
    Lang.italian = when (Store.setting("lang")) { "it" -> true; "en" -> false; else -> android.content.res.Resources.getSystem().configuration.locales[0]?.language == "it" }
}
