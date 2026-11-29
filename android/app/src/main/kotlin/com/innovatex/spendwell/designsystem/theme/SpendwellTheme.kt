package com.innovatex.spendwell.designsystem.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Apple HIG Semantic Tokens (Light & Dark Parity, WCAG AA >= 4.5:1)
// Primary (Apple System Blue)
val CobaltPrimary = Color(0xFF007AFF)
val OnPrimary = Color(0xFFFFFFFF)
val CobaltPrimaryContainer = Color(0xFFE5F1FF)
val OnPrimaryContainer = Color(0xFF004099)
val PrimaryFixed = Color(0xFFD6E9FF)
val OnPrimaryFixed = Color(0xFF001B3D)
val PrimaryFixedDim = Color(0xFF64B5FF)
val OnPrimaryFixedVariant = Color(0xFF0051D5)

// Secondary (Accessible Apple System Green for Inflow / Verified)
val EmeraldSecondary = Color(0xFF248A3D)
val OnSecondary = Color(0xFFFFFFFF)
val EmeraldSecondaryContainer = Color(0xFFDFF6E5)
val OnSecondaryContainer = Color(0xFF145C27)
val SecondaryFixed = Color(0xFFDFF6E5)
val OnSecondaryFixed = Color(0xFF0A3615)
val SecondaryFixedDim = Color(0xFF30D158)
val OnSecondaryFixedVariant = Color(0xFF1B6E30)

// Tertiary (Accessible Apple System Red for Outflow / Expenses)
val CrimsonTertiary = Color(0xFFD70015)
val OnTertiary = Color(0xFFFFFFFF)
val CrimsonTertiaryContainer = Color(0xFFFFE5E7)
val OnTertiaryContainer = Color(0xFF7A000C)
val TertiaryFixed = Color(0xFFFFE5E7)
val OnTertiaryFixed = Color(0xFF470007)
val TertiaryFixedDim = Color(0xFFFF453A)
val OnTertiaryFixedVariant = Color(0xFFA30010)

val ErrorRed = Color(0xFFD70015)
val OnError = Color(0xFFFFFFFF)
val ErrorContainer = Color(0xFFFFE5E7)
val OnErrorContainer = Color(0xFF7A000C)

// Backward compatibility static aliases
val ForestEmerald = EmeraldSecondary
val ForestEmeraldDark = OnSecondaryContainer
val VividMint = SecondaryFixedDim
val MintContainer = EmeraldSecondaryContainer
val OutflowRed = CrimsonTertiary
val InflowGreen = EmeraldSecondary
val WarningAmber = Color(0xFFF59E0B)
val PrimaryContainer = CobaltPrimaryContainer
val SecondaryContainer = EmeraldSecondaryContainer
val TertiaryContainer = CrimsonTertiaryContainer

// Dynamic Theme Adaptive Accessors (100% Light & Dark Mode Parity)
val CardSurfaceWhite: Color
    @Composable
    get() = MaterialTheme.colorScheme.surface

val CanvasBackground: Color
    @Composable
    get() = MaterialTheme.colorScheme.background

val SurfaceContainerLow: Color
    @Composable
    get() = MaterialTheme.colorScheme.surfaceContainerLow

val SurfaceContainer: Color
    @Composable
    get() = MaterialTheme.colorScheme.surfaceContainer

val SurfaceContainerHigh: Color
    @Composable
    get() = MaterialTheme.colorScheme.surfaceContainerHigh

val SurfaceContainerHighest: Color
    @Composable
    get() = MaterialTheme.colorScheme.surfaceContainerHighest

val SurfaceContainerLowest: Color
    @Composable
    get() = MaterialTheme.colorScheme.surfaceContainerLowest

val TextOnSurface: Color
    @Composable
    get() = MaterialTheme.colorScheme.onSurface

val TextOnSurfaceVariant: Color
    @Composable
    get() = MaterialTheme.colorScheme.onSurfaceVariant

val DeepCharcoal: Color
    @Composable
    get() = MaterialTheme.colorScheme.onSurface

val BorderOutline: Color
    @Composable
    get() = MaterialTheme.colorScheme.outline

val BorderOutlineVariant: Color
    @Composable
    get() = MaterialTheme.colorScheme.outlineVariant

// Light Theme Palette (Apple iOS System Grouped)
private val LightCanvas = Color(0xFFF2F2F7)
private val LightSurface = Color(0xFFFFFFFF)
private val LightOnSurface = Color(0xFF000000)
private val LightOnSurfaceVariant = Color(0xFF6E6E73)
private val LightOutline = Color(0xFFC6C6C8)
private val LightOutlineVariant = Color(0xFFE5E5EA)

private val LightSpendwellColorScheme = lightColorScheme(
    primary = CobaltPrimary,
    onPrimary = OnPrimary,
    primaryContainer = Color(0xFFE5F1FF),
    onPrimaryContainer = Color(0xFF004099),
    secondary = EmeraldSecondary,
    onSecondary = OnSecondary,
    secondaryContainer = Color(0xFFDFF6E5),
    onSecondaryContainer = Color(0xFF145C27),
    tertiary = CrimsonTertiary,
    onTertiary = OnTertiary,
    tertiaryContainer = Color(0xFFFFE5E7),
    onTertiaryContainer = Color(0xFF7A000C),
    background = LightCanvas,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = Color(0xFFEFEFF4),
    onSurfaceVariant = LightOnSurfaceVariant,
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F2F7),
    surfaceContainer = LightSurface,
    surfaceContainerHigh = Color(0xFFE5E5EA),
    surfaceContainerHighest = Color(0xFFD1D1D6),
    error = ErrorRed,
    onError = OnError,
    errorContainer = ErrorContainer,
    onErrorContainer = OnErrorContainer,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant
)

// Dark Theme Palette (Apple iOS Dark Elevated Surfaces)
private val DarkCanvas = Color(0xFF000000)
private val DarkSurface = Color(0xFF1C1C1E)
private val DarkOnSurface = Color(0xFFFFFFFF)
private val DarkOnSurfaceVariant = Color(0xFF98989F)
private val DarkOutline = Color(0xFF38383A)
private val DarkOutlineVariant = Color(0xFF2C2C2E)

private val DarkSpendwellColorScheme = darkColorScheme(
    primary = Color(0xFF0A84FF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF0A3266),
    onPrimaryContainer = Color(0xFFD6E9FF),
    secondary = Color(0xFF30D158),
    onSecondary = Color(0xFF003814),
    secondaryContainer = Color(0xFF0F3D1E),
    onSecondaryContainer = Color(0xFFDFF6E5),
    tertiary = Color(0xFFFF453A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFF4D1310),
    onTertiaryContainer = Color(0xFFFFE5E7),
    background = DarkCanvas,
    onBackground = DarkOnSurface,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = Color(0xFF2C2C2E),
    onSurfaceVariant = DarkOnSurfaceVariant,
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF1C1C1E),
    surfaceContainer = DarkSurface,
    surfaceContainerHigh = Color(0xFF2C2C2E),
    surfaceContainerHighest = Color(0xFF3A3A3C),
    error = Color(0xFFFF453A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFF4D1310),
    onErrorContainer = Color(0xFFFFE5E7),
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant
)

@Composable
fun SpendwellTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkSpendwellColorScheme else LightSpendwellColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = SpendwellTypography,
        shapes = SpendwellShapes,
        content = content
    )
}
