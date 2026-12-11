package jiannlee22.funnytool

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF5BE6BC), onPrimary = Color(0xFF002C22),
    secondary = Color(0xFFFFB49E), background = Color(0xFF101D2D),
    surface = Color(0xFF142335), surfaceContainer = Color(0xFF1B2B3E),
    surfaceContainerHigh = Color(0xFF24364B), onBackground = Color(0xFFE4EDF5),
    onSurface = Color(0xFFE4EDF5), onSurfaceVariant = Color(0xFFAFBAC8),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF006B54), onPrimary = Color.White,
    primaryContainer = Color(0xFFA3F3D7), onPrimaryContainer = Color(0xFF002C22),
    secondary = Color(0xFF8E4938), secondaryContainer = Color(0xFFFFDBD0),
    onSecondaryContainer = Color(0xFF370D03), tertiary = Color(0xFF2C608A),
    background = Color(0xFFF5F8FC), onBackground = Color(0xFF162435),
    surface = Color(0xFFFBFCFF), onSurface = Color(0xFF162435),
    surfaceVariant = Color(0xFFE1E9F2), onSurfaceVariant = Color(0xFF48596B),
    surfaceContainer = Color(0xFFEAF0F7), surfaceContainerHigh = Color(0xFFE2EAF4),
    outline = Color(0xFF6F8092), outlineVariant = Color(0xFFBBC8D6),
)

@Composable
internal fun FunnyTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors, content = content)
}
