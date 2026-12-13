package com.yahea.bot.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object MonoColors {
    val PureBlack = Color(0xFF000000)
    val DeepObsidian = Color(0xFF0A0A0A)
    val GlassSmoke = Color(0xBD101010)
    val GlassFrostLight = Color(0x24FFFFFF)
    val GlassFrostMid = Color(0x16FFFFFF)
    val GlassFrostSubtle = Color(0x0CFFFFFF)
    val BorderBright = Color(0x52FFFFFF)
    val BorderSoft = Color(0x28FFFFFF)
    val BorderHairline = Color(0x18FFFFFF)
    val PureWhite = Color(0xFFFFFFFF)
    val WhiteSecondary = Color(0xB8FFFFFF)
    val WhiteMuted = Color(0x73FFFFFF)
}

private val MonochromeScheme = darkColorScheme(
    primary = MonoColors.PureWhite,
    onPrimary = MonoColors.PureBlack,
    secondary = MonoColors.WhiteSecondary,
    onSecondary = MonoColors.PureBlack,
    background = MonoColors.PureBlack,
    onBackground = MonoColors.PureWhite,
    surface = MonoColors.DeepObsidian,
    onSurface = MonoColors.PureWhite,
    surfaceVariant = Color(0xFF141414),
    onSurfaceVariant = MonoColors.WhiteSecondary,
    outline = MonoColors.BorderSoft
)

@Composable
fun MonolithGlassTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MonochromeScheme,
        content = content
    )
}

@Composable
fun MonolithGlassBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .background(MonoColors.PureBlack)
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x1EFFFFFF), Color.Transparent),
                        center = Offset(size.width * 0.15f, size.height * 0.08f),
                        radius = size.width * 0.85f
                    ),
                    radius = size.width * 0.85f,
                    center = Offset(size.width * 0.15f, size.height * 0.08f)
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x12FFFFFF), Color.Transparent),
                        center = Offset(size.width * 0.90f, size.height * 0.85f),
                        radius = size.width * 0.75f
                    ),
                    radius = size.width * 0.75f,
                    center = Offset(size.width * 0.90f, size.height * 0.85f)
                )
            },
        content = content
    )
}

@Composable
fun GlassContainer(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    brightVariant: Boolean = false,
    padding: Dp = 14.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val fillBrush = if (brightVariant) {
        Brush.linearGradient(
            listOf(Color(0x2BFFFFFF), Color(0x12FFFFFF), Color(0x1EFFFFFF))
        )
    } else {
        Brush.linearGradient(
            listOf(Color(0xE0111111), Color(0xC2090909), Color(0xD90E0E0E))
        )
    }

    val borderBrush = Brush.linearGradient(
        listOf(
            if (brightVariant) Color(0x6BFFFFFF) else Color(0x47FFFFFF),
            Color(0x14FFFFFF),
            Color(0x36FFFFFF)
        )
    )

    val clickMod = if (onClick != null) Modifier.clickable { onClick() } else Modifier

    Box(
        modifier = modifier
            .clip(shape)
            .background(fillBrush, shape)
            .border(width = 1.dp, brush = borderBrush, shape = shape)
            .then(clickMod)
            .padding(padding),
        content = content
    )
}

@Composable
fun GlassPrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 11.dp),
    content: @Composable () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MonoColors.PureWhite,
            contentColor = MonoColors.PureBlack,
            disabledContainerColor = Color(0x33FFFFFF),
            disabledContentColor = Color(0x88FFFFFF)
        ),
        contentPadding = contentPadding
    ) {
        content()
    }
}

@Composable
fun GlassSecondaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    content: @Composable () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MonoColors.BorderBright),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MonoColors.GlassFrostSubtle,
            contentColor = MonoColors.PureWhite,
            disabledContentColor = MonoColors.WhiteMuted
        ),
        contentPadding = contentPadding
    ) {
        content()
    }
}
