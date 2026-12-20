package com.liquidglass.messages.ui.glass

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightStyle
import com.kyant.backdrop.shadow.Shadow
import com.liquidglass.messages.ui.theme.LiquidColors
import com.liquidglass.messages.ui.theme.LiquidTheme

/*
 * Liquid Glass, built on Kyant's backdrop library
 * (https://github.com/Kyant0/AndroidLiquidGlass, Apache-2.0).
 *
 * A screen marks the content that glass should see with [backdropSource]
 * (Kyant's `layerBackdrop`: the content is recorded once per frame into a
 * GraphicsLayer and drawn normally). Every glass element then redraws that
 * layer, positioned under itself, through three stacked layers of material:
 *
 *  1. Blur + saturation — not a plain blur: colours behind the glass are
 *     boosted (~180%) so they stay alive instead of turning muddy.
 *  2. A lens (AGSL, API 33+) that bends the content near the rim, the tell-tale
 *     refraction of Liquid Glass, plus a specular rim highlight that is bright
 *     toward the top-left and fades toward the bottom-right.
 *  3. A wide, faint ambient shadow that lifts the element off the canvas.
 *
 * Below API 31 (no RenderEffect) or without a backdrop it degrades to a frosted
 * translucent fill with the same rim, so it still reads as glass.
 */

/** A recorded backdrop that glass elements refract. */
typealias GlassBackdrop = LayerBackdrop

@Composable
fun rememberBackdrop(): GlassBackdrop = rememberLayerBackdrop()

/** The backdrop glass elements refract; null = plain frosted fallback. */
val LocalBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * Backdrop for message bubbles: only the conversation background (wallpaper or
 * photo), never the message list itself. Null when the background is a plain
 * colour, where received bubbles stay solid (glass over a flat fill looks the
 * same and costs a blur per bubble).
 */
val LocalBubbleBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/** Records this node's drawing into [backdrop] (and still draws it normally). */
fun Modifier.backdropSource(backdrop: GlassBackdrop): Modifier = this.layerBackdrop(backdrop)

/** Tunables of the glass material. Defaults match iOS 26 floating controls. */
@Immutable
data class GlassStyle(
    val blur: Dp = 12.dp,
    /** How far in from the rim the lens bends the content. */
    val refractionHeight: Dp = 16.dp,
    /** Maximum displacement at the rim. */
    val refractionAmount: Dp = 28.dp,
    /** Chromatic dispersion at the rim (three lens samples per pixel: off by default for speed). */
    val dispersion: Boolean = false,
    /** Colour boost behind the glass (1.8 = CSS saturate(180%)). */
    val saturation: Float = 1.8f,
    /** Extra tint laid over the glass (theme default when null). */
    val tint: Color? = null,
    /** Menus/popovers: frosted enough that text behind never competes with the rows. */
    val menu: Boolean = false,
    /** The soft ambient drop shadow under the element. */
    val shadow: Boolean = true,
) {
    companion object {
        /** iOS 26 menu material: heavy blur, gentle lens, denser tint. */
        val Menu = GlassStyle(blur = 26.dp, refractionHeight = 20.dp, refractionAmount = 16.dp, dispersion = false, menu = true)

        /** Chrome that sits over moving text (header pill, composer): a bit more frost. */
        val Chrome = GlassStyle(blur = 18.dp)
    }
}

/**
 * Switches for the glass renderer. [refraction] exists for JVM screenshot
 * tests: Robolectric's bundled Skia cannot compile the AGSL lens shader
 * (`content.eval`), so it is off there. Real devices keep it on.
 */
object LiquidGlassDefaults {
    @Volatile
    var refraction: Boolean = Build.FINGERPRINT != "robolectric"
}

/**
 * Paints this element as Liquid Glass of [shape] over the current
 * [LocalBackdrop]. Content of the element (icons, text) draws on top and is
 * clipped to [shape].
 */
fun Modifier.liquidGlass(
    shape: Shape,
    style: GlassStyle = GlassStyle(),
): Modifier = composed {
    val backdrop = LocalBackdrop.current
    val colors = LiquidTheme.colors
    if (backdrop == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        return@composed this.frostedFallback(shape, style, colors)
    }
    val tint = style.tint ?: glassTint(style, colors)
    val lensShape = shape is CornerBasedShape
    val rimAlpha = if (colors.isDark) 0.55f else 1f
    val shadowColor = if (colors.isDark) Color.Black.copy(alpha = 0.32f) else Color.Black.copy(alpha = 0.12f)
    this.drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        effects = {
            colorControls(brightness = if (colors.isDark) 0f else 0.04f, saturation = style.saturation)
            blur(style.blur.toPx())
            if (lensShape && LiquidGlassDefaults.refraction && style.refractionHeight > 0.dp) {
                lens(
                    refractionHeight = style.refractionHeight.toPx(),
                    refractionAmount = style.refractionAmount.toPx(),
                    depthEffect = true,
                    chromaticAberration = style.dispersion,
                )
            }
        },
        highlight = {
            Highlight(
                width = 1.dp,
                blurRadius = 0.5.dp,
                alpha = rimAlpha,
                style = HighlightStyle.Default(angle = 45f),
            )
        },
        shadow = if (style.shadow) {
            {
                Shadow(
                    radius = if (style.menu) 32.dp else 20.dp,
                    offset = DpOffset(0.dp, if (style.menu) 8.dp else 4.dp),
                    color = shadowColor,
                )
            }
        } else {
            null
        },
        onDrawSurface = { drawRect(tint) },
    )
}

/**
 * Frosted glass for message bubbles: a heavy blur of the conversation
 * background with an automatic light/dark veil on top, so text keeps its
 * contrast on any wallpaper. No lens (the bubble silhouette is not a rounded
 * rectangle) and no shadow (bubbles sit on the canvas, they don't float).
 */
/**
 * True when received bubbles sit on art (a wallpaper) without a bubble
 * backdrop: they are drawn as a translucent veil instead of a solid fill.
 */
val LocalBubbleTranslucent = staticCompositionLocalOf { false }

fun Modifier.frostedBubble(
    shape: Shape,
    veil: Color,
): Modifier = composed {
    val backdrop = LocalBubbleBackdrop.current
    val dark = LiquidTheme.colors.isDark
    if (backdrop == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
        // Over a smooth gradient wallpaper a blur changes nothing visible, so
        // skip the per-bubble backdrop pass: translucent veil + hairline rim.
        if (LocalBubbleTranslucent.current) {
            val rim = if (dark) Color(0x26FFFFFF) else Color(0x99FFFFFF)
            return@composed this.background(veil, shape).border(0.5.dp, rim, shape)
        }
        return@composed this.background(veil.copy(alpha = 1f), shape)
    }
    this.drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        effects = {
            colorControls(saturation = 1.8f)
            blur(26.dp.toPx())
        },
        highlight = { Highlight(width = 0.5.dp, alpha = if (dark) 0.35f else 0.8f, style = HighlightStyle.Plain()) },
        shadow = null,
        onDrawSurface = { drawRect(veil) },
    )
}

private fun glassTint(style: GlassStyle, colors: LiquidColors): Color = when {
    style.menu && colors.isDark -> Color(0x9E1C1C1E)
    style.menu -> Color(0xA6FFFFFF)
    colors.glassTinted && colors.isDark -> Color(0xA61C1C1E)
    colors.glassTinted -> Color(0xC2F7F7F9)
    colors.isDark -> Color(0x381C1C1E)
    else -> Color(0x4DFFFFFF)
}

/** No RenderEffect / no backdrop: translucent fill + the same specular rim. */
private fun Modifier.frostedFallback(shape: Shape, style: GlassStyle, colors: LiquidColors): Modifier {
    val fill = if (style.menu) colors.glassFillStrong else colors.glassFill
    val rim = Brush.linearGradient(
        colors = if (colors.isDark) {
            listOf(Color(0x66FFFFFF), Color(0x14FFFFFF), Color(0x0AFFFFFF), Color(0x40FFFFFF))
        } else {
            listOf(Color(0xF2FFFFFF), Color(0x55FFFFFF), Color(0x26FFFFFF), Color(0xCCFFFFFF))
        },
        start = Offset.Zero,
        end = Offset.Infinite,
    )
    return this
        .then(
            if (style.shadow) {
                Modifier.shadow(if (style.menu) 16.dp else 8.dp, shape, ambientColor = colors.glassShadow, spotColor = colors.glassShadow)
            } else {
                Modifier
            },
        )
        .background(fill, shape)
        .border(1.dp, rim, shape)
}
