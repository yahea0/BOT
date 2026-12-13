package com.yahea.bot.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object MonolithPalette {
    val PureBlack = Color(0xFF000000)
    val DeepObsidian = Color(0xFF070707)
    val GlassCarbon = Color(0xFF101010)
    val GlassSurfaceLow = Color(0x14FFFFFF)
    val GlassSurfaceMid = Color(0x20FFFFFF)
    val GlassSurfaceHigh = Color(0x30FFFFFF)
    val GlassUserBubble = Color(0x28FFFFFF)
    val GlassModelBubble = Color(0x12FFFFFF)

    val PureWhite = Color(0xFFFFFFFF)
    val SilverText = Color(0xFFD0D0D0)
    val MutedText = Color(0xFF8C8C8C)
    val SubtleText = Color(0xFF646464)

    val BorderBright = Color(0x5AFFFFFF)
    val BorderSoft = Color(0x26FFFFFF)
    val BorderDim = Color(0x16FFFFFF)

    val GlassBorderBrush = Brush.linearGradient(
        colors = listOf(
            Color(0x66FFFFFF),
            Color(0x18FFFFFF),
            Color(0x3DFFFFFF)
        )
    )
}

private val MonolithDarkColors = darkColorScheme(
    primary = MonolithPalette.PureWhite,
    onPrimary = MonolithPalette.PureBlack,
    primaryContainer = Color(0x28FFFFFF),
    onPrimaryContainer = MonolithPalette.PureWhite,
    secondary = MonolithPalette.SilverText,
    onSecondary = MonolithPalette.PureBlack,
    secondaryContainer = Color(0x18FFFFFF),
    onSecondaryContainer = MonolithPalette.PureWhite,
    background = MonolithPalette.PureBlack,
    onBackground = MonolithPalette.PureWhite,
    surface = MonolithPalette.DeepObsidian,
    onSurface = MonolithPalette.PureWhite,
    surfaceVariant = Color(0xFF141414),
    onSurfaceVariant = MonolithPalette.SilverText,
    outline = MonolithPalette.BorderSoft,
    outlineVariant = MonolithPalette.BorderDim,
    error = MonolithPalette.PureWhite,
    onError = MonolithPalette.PureBlack
)

@Composable
fun MonolithGlassTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MonolithDarkColors,
        content = content
    )
}

@Composable
fun MonochromeGlassCanvas(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MonolithPalette.PureBlack)
            .drawBehind {
                // إضاءات زجاجية بيضاء خافتة لإبراز انعكاس الألواح الزجاجية
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x1EFFFFFF), Color.Transparent),
                        center = Offset(size.width * 0.15f, size.height * 0.10f),
                        radius = size.width * 0.78f
                    ),
                    center = Offset(size.width * 0.15f, size.height * 0.10f),
                    radius = size.width * 0.78f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x15FFFFFF), Color.Transparent),
                        center = Offset(size.width * 0.88f, size.height * 0.48f),
                        radius = size.width * 0.65f
                    ),
                    center = Offset(size.width * 0.88f, size.height * 0.48f),
                    radius = size.width * 0.65f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x14FFFFFF), Color.Transparent),
                        center = Offset(size.width * 0.28f, size.height * 0.88f),
                        radius = size.width * 0.72f
                    ),
                    center = Offset(size.width * 0.28f, size.height * 0.88f),
                    radius = size.width * 0.72f
                )
            },
        content = content
    )
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    fillColor: Color = MonolithPalette.GlassSurfaceLow,
    borderBrush: Brush = MonolithPalette.GlassBorderBrush,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val glassBg = Brush.verticalGradient(
        colors = listOf(
            fillColor.copy(alpha = (fillColor.alpha + 0.05f).coerceAtMost(0.42f)),
            fillColor.copy(alpha = (fillColor.alpha * 0.65f).coerceAtLeast(0.05f))
        )
    )
    val baseModifier = modifier
        .clip(shape)
        .background(glassBg)
        .border(width = 0.9.dp, brush = borderBrush, shape = shape)
        .let { m ->
            if (onClick != null) m.clickable(onClick = onClick) else m
        }
        .padding(contentPadding)

    Box(modifier = baseModifier, content = content)
}

@Composable
fun GlassPillButton(
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
    content: @Composable BoxScope.() -> Unit
) {
    Surface(
        modifier = modifier.clip(RoundedCornerShape(50)),
        shape = RoundedCornerShape(50),
        color = if (selected) MonolithPalette.PureWhite else MonolithPalette.GlassSurfaceMid,
        contentColor = if (selected) MonolithPalette.PureBlack else MonolithPalette.PureWhite,
        border = BorderStroke(
            width = 0.9.dp,
            color = if (selected) MonolithPalette.PureWhite else MonolithPalette.BorderSoft
        ),
        onClick = onClick
    ) {
        Box(
            modifier = Modifier.padding(contentPadding),
            contentAlignment = Alignment.Center,
            content = content
        )
    }
}

@Composable
fun GlassCircleIcon(
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    active: Boolean = false,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(
                if (active) MonolithPalette.PureWhite else MonolithPalette.GlassSurfaceMid
            )
            .border(
                width = 0.9.dp,
                color = if (active) MonolithPalette.PureWhite else MonolithPalette.BorderSoft,
                shape = CircleShape
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(if (size >= 40.dp) 9.dp else 6.dp),
        contentAlignment = Alignment.Center,
        content = content
    )
}
