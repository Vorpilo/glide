package io.github.vorpilo.glide

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp

/** The same colours as web/shared/base.css. */
@Immutable
class Palette(
    val water: Brush, // behind everything
    val surface: Color,
    val ink: Color,
    val soft: Color,
    val line: Color,
    val link: Color,
    val good: Color,
    val bad: Color,
    val header: Brush,
    val mine: Brush,
)

private val light = Palette(
    water = Brush.linearGradient(listOf(Color(0xFFF5E4F1), Color(0xFFEACEE7), Color(0xFFF2D6DF))),
    surface = Color(0xFFFBF1F8),
    ink = Color(0xFF2A0F1F),
    soft = Color(0xFF654656),
    line = Color(0xFFDCBFD2),
    link = Color(0xFF85358F),
    good = Color(0xFF0A7040),
    bad = Color(0xFFB8281F),
    header = Brush.linearGradient(listOf(Color(0xFF431631), Color(0xFF5F1A3A), Color(0xFF57201C))),
    mine = Brush.linearGradient(listOf(Color(0xFF7D2F78), Color(0xFF8A2748))),
)

private val dark = Palette(
    water = SolidColor(Color(0xFF1F0F15)),
    surface = Color(0xFF372129),
    ink = Color.White,
    soft = Color(0xFFCBB6BD),
    line = Color(0xFF573B46),
    link = Color(0xFFD591E1),
    good = Color(0xFFA5E39B),
    bad = Color(0xFFFFA39A),
    header = Brush.linearGradient(listOf(Color(0xFF431631), Color(0xFF44152A), Color(0xFF371211))),
    mine = Brush.linearGradient(listOf(Color(0xFF65285F), Color(0xFF702140))),
)

val Accent = Color(0xFFD591E1)
val AccentInk = Color(0xFF2A0D30)
val Red = Color(0xFFC62828)
val Online = Color(0xFFA5E39B)

/** The corners of every button, and of everything larger. */
val Corner = RoundedCornerShape(8.dp)
val Round = RoundedCornerShape(12.dp)

/** A see-through button takes its colour from the letters around it. */
fun keyFill(ink: Color) = ink.copy(alpha = 0.08f)
fun keyLine(ink: Color) = BorderStroke(1.dp, ink.copy(alpha = 0.11f))

private val LocalPalette = staticCompositionLocalOf { light }

val palette: Palette
    @Composable get() = LocalPalette.current

@Composable
fun GlideTheme(isDark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val palette = if (isDark) dark else light
    val scheme = (if (isDark) darkColorScheme() else lightColorScheme()).copy(
        primary = palette.link,
        onBackground = palette.ink,
        surface = palette.surface,
        onSurface = palette.ink,
        onSurfaceVariant = palette.soft,
        error = palette.bad,
    )
    CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
