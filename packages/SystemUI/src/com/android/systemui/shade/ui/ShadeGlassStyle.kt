/*
 * Copyright (C) 2026 Udon OS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.shade.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.android.internal.graphics.ColorUtils
import com.android.systemui.common.shared.colors.SurfaceEffectColors
import java.util.function.Consumer

/**
 * Shared translucent frosted-glass tokens and optical light/shadow helpers for
 * Notification Shade, Quick Settings Control Center, Volume Dialog, and Freeform Sidebar.
 */
object ShadeGlassStyle {
    // Backdrop veil alpha (Notification Shade & QS Control Center behind scrim)
    const val SHADE_PANEL_WITH_SCRIM_ALPHA_LIGHT = 0x47 // ~28%
    const val SHADE_PANEL_WITH_SCRIM_ALPHA_DARK = 0x42 // ~26%
    const val SHADE_PANEL_NO_SCRIM_ALPHA_LIGHT = 0x3D // ~24%
    const val SHADE_PANEL_NO_SCRIM_ALPHA_DARK = 0x38 // ~22%

    // Rounded Notification Shade inner scrim alpha (stacked over behind scrim)
    const val NOTIF_SCRIM_ALPHA_LIGHT = 0x2E // ~18%
    const val NOTIF_SCRIM_ALPHA_DARK = 0x29 // ~16%

    // Bouncer backdrop alpha (denser for PIN/Pattern legibility over blurred lockscreen)
    const val BOUNCER_SURFACE_ALPHA_LIGHT = 0x8C // ~55%
    const val BOUNCER_SURFACE_ALPHA_DARK = 0x85 // ~52%

    // Notification card & footer pill alpha in unlocked blurred shade
    const val NOTIF_CARD_ALPHA_LIGHT = 0x5C // ~36%
    const val NOTIF_CARD_ALPHA_DARK = 0x52 // ~32%

    // Volume dialog pill & floating slider glass alpha
    const val VOLUME_DIALOG_ALPHA_LIGHT = 0x47 // ~28%
    const val VOLUME_DIALOG_ALPHA_DARK = 0x3D // ~24%

    // Freeform sidebar card & inner surface alpha
    const val SIDEBAR_CARD_ALPHA_LIGHT = 0x42 // ~26%
    const val SIDEBAR_CARD_ALPHA_DARK = 0x38 // ~22%
    const val SIDEBAR_INNER_ALPHA_LIGHT = 0x38 // ~22%
    const val SIDEBAR_INNER_ALPHA_DARK = 0x2E // ~18%

    // QS tile / brightness slider / footer Compose alphas
    const val QS_INACTIVE_ALPHA_LIGHT = 0.34f
    const val QS_INACTIVE_ALPHA_DARK = 0.30f
    const val QS_ACTIVE_ALPHA_LIGHT = 0.88f
    const val QS_ACTIVE_ALPHA_DARK = 0.86f

    @JvmStatic
    fun isNightMode(context: Context): Boolean {
        return (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    @JvmStatic
    fun notificationCardGlassColor(context: Context): Int {
        val base = SurfaceEffectColors.surfaceEffect1(context)
        val alpha = if (isNightMode(context)) NOTIF_CARD_ALPHA_DARK else NOTIF_CARD_ALPHA_LIGHT
        return ColorUtils.setAlphaComponent(base, alpha)
    }

    @JvmStatic
    fun volumeDialogGlassColor(context: Context): Int {
        val base = SurfaceEffectColors.surfaceEffect0(context)
        val alpha =
            if (isNightMode(context)) VOLUME_DIALOG_ALPHA_DARK else VOLUME_DIALOG_ALPHA_LIGHT
        return ColorUtils.setAlphaComponent(base, alpha)
    }

    @JvmStatic
    fun sidebarCardGlassColor(context: Context): Int {
        val base = ShadeColors.shadePanel(context, /* blurSupported= */ true, /* withScrim= */ true)
        val alpha =
            if (isNightMode(context)) SIDEBAR_CARD_ALPHA_DARK else SIDEBAR_CARD_ALPHA_LIGHT
        return ColorUtils.setAlphaComponent(base, alpha)
    }

    @JvmStatic
    fun sidebarInnerGlassColor(context: Context): Int {
        val base = SurfaceEffectColors.surfaceEffect1(context)
        val alpha =
            if (isNightMode(context)) SIDEBAR_INNER_ALPHA_DARK else SIDEBAR_INNER_ALPHA_LIGHT
        return ColorUtils.setAlphaComponent(base, alpha)
    }

    @JvmStatic
    fun glassRimStrokeColor(context: Context): Int {
        return if (isNightMode(context)) 0x38FFFFFF else 0x70FFFFFF
    }

    @JvmStatic
    fun glassInnerRimStrokeColor(context: Context): Int {
        return if (isNightMode(context)) 0x24FFFFFF else 0x52FFFFFF
    }

    fun qsInactiveAlpha(isDark: Boolean): Float =
        if (isDark) QS_INACTIVE_ALPHA_DARK else QS_INACTIVE_ALPHA_LIGHT

    fun qsActiveAlpha(isDark: Boolean): Float =
        if (isDark) QS_ACTIVE_ALPHA_DARK else QS_ACTIVE_ALPHA_LIGHT
}

/**
 * Observes [WindowManager.isCrossWindowBlurEnabled] reactively in Compose so QS tiles,
 * brightness slider, and footer buttons switch cleanly between translucent frosted glass
 * and opaque Material 3 fallbacks (e.g., during Battery Saver or blur disable).
 */
@Composable
fun rememberIsGlassBlurEnabled(): Boolean {
    val context = LocalContext.current
    val windowManager = remember(context) { context.getSystemService(WindowManager::class.java) }
    var blurEnabled by remember(windowManager) {
        mutableStateOf(windowManager?.isCrossWindowBlurEnabled == true)
    }
    DisposableEffect(windowManager, context) {
        if (windowManager == null) {
            onDispose {}
        } else {
            blurEnabled = windowManager.isCrossWindowBlurEnabled
            val listener = Consumer<Boolean> { enabled -> blurEnabled = enabled }
            windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
            onDispose { windowManager.removeCrossWindowBlurEnabledListener(listener) }
        }
    }
    return blurEnabled
}

/**
 * Adds a delicate optical top specular sheen and a crisp 1dp directional luminous glass rim
 * (brighter along the top edge, fading gently toward the bottom) to Compose glass surfaces.
 */
fun Modifier.glassOpticalOverlay(
    shape: Shape,
    isActive: Boolean,
    isDark: Boolean,
    enabled: Boolean,
): Modifier {
    if (!enabled) return this
    return drawWithContent {
        drawContent()
        if (size.width <= 0f || size.height <= 0f) return@drawWithContent

        val outline = shape.createOutline(size, layoutDirection, this)
        val strokePx = 1.5.dp.toPx()

        // Delicate upper specular highlight (non-milky, preserves text/icon contrast)
        val sheenTopAlpha =
            when {
                isActive -> 0.16f
                isDark -> 0.08f
                else -> 0.14f
            }
        val sheenBrush =
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = sheenTopAlpha),
                0.42f to Color.White.copy(alpha = 0f),
                startY = 0f,
                endY = size.height,
            )
        val composePath = androidx.compose.ui.graphics.Path().apply {
            when (outline) {
                is androidx.compose.ui.graphics.Outline.Rectangle -> addRect(outline.rect)
                is androidx.compose.ui.graphics.Outline.Rounded -> addRoundRect(outline.roundRect)
                is androidx.compose.ui.graphics.Outline.Generic -> addPath(outline.path)
            }
        }

        // Directional luminous inner glass rim: brighter at top, gentle falloff toward bottom
        val rimTopAlpha =
            when {
                isActive -> 0.52f
                isDark -> 0.28f
                else -> 0.52f
            }
        val rimMidAlpha =
            when {
                isActive -> 0.22f
                isDark -> 0.12f
                else -> 0.22f
            }
        val rimBottomAlpha =
            when {
                isActive -> 0.10f
                isDark -> 0.06f
                else -> 0.10f
            }
        val rimBrush =
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = rimTopAlpha),
                0.45f to Color.White.copy(alpha = rimMidAlpha),
                1.0f to Color.White.copy(alpha = rimBottomAlpha),
                startY = 0f,
                endY = size.height,
            )
        clipPath(composePath) {
            drawRect(brush = sheenBrush)
            drawOutline(
                outline = outline,
                brush = rimBrush,
                style = Stroke(width = strokePx),
            )
        }
    }
}

/**
 * View-side frosted glass card drawable with translucent fill, subtle upper specular highlight,
 * and directional 1dp luminous glass rim (used by FreeformSidebarController).
 */
class OpticalGlassCardDrawable(
    private val cornerRadiusPx: Float,
    private val strokeWidthPx: Float,
    private var isNightMode: Boolean,
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }
    private val rectF = RectF()
    private val rimRectF = RectF()
    private val clipPath = Path()
    private var drawOpticalFinish = true
    private var alphaValue = 255
    private var baseFillAlpha = 255

    fun configure(fillColor: Int, nightMode: Boolean, opticalFinish: Boolean) {
        baseFillAlpha = android.graphics.Color.alpha(fillColor)
        fillPaint.color = fillColor
        fillPaint.alpha = (baseFillAlpha * alphaValue) / 255
        val needsShaderUpdate = isNightMode != nightMode
        isNightMode = nightMode
        drawOpticalFinish = opticalFinish
        if (needsShaderUpdate) {
            rebuildShaders(bounds)
        }
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rectF.set(bounds)
        val halfStroke = strokeWidthPx * 0.5f
        rimRectF.set(
            rectF.left + halfStroke,
            rectF.top + halfStroke,
            rectF.right - halfStroke,
            rectF.bottom - halfStroke,
        )
        clipPath.reset()
        clipPath.addRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        rebuildShaders(bounds)
    }

    private fun rebuildShaders(bounds: Rect) {
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            sheenPaint.shader = null
            rimPaint.shader = null
            return
        }
        val top = bounds.top.toFloat()
        val bottom = bounds.bottom.toFloat()
        val sheenEnd = top + bounds.height() * 0.40f
        sheenPaint.shader =
            LinearGradient(
                0f,
                top,
                0f,
                sheenEnd,
                intArrayOf(if (isNightMode) 0x1AFFFFFF else 0x2AFFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        rimPaint.shader =
            LinearGradient(
                0f,
                top,
                0f,
                bottom,
                if (isNightMode) {
                    intArrayOf(0x40FFFFFF, 0x18FFFFFF, 0x0DFFFFFF)
                } else {
                    intArrayOf(0x78FFFFFF, 0x30FFFFFF, 0x1AFFFFFF)
                },
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )
    }

    override fun draw(canvas: Canvas) {
        if (rectF.isEmpty) return
        canvas.drawRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, fillPaint)
        if (!drawOpticalFinish) return
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(rectF, sheenPaint)
        canvas.restore()
        val rimRadius = (cornerRadiusPx - strokeWidthPx * 0.5f).coerceAtLeast(0f)
        canvas.drawRoundRect(rimRectF, rimRadius, rimRadius, rimPaint)
    }

    override fun setAlpha(alpha: Int) {
        alphaValue = alpha
        fillPaint.alpha = (baseFillAlpha * alpha) / 255
        sheenPaint.alpha = alpha
        rimPaint.alpha = alpha
        invalidateSelf()
    }

    override fun getAlpha(): Int = alphaValue

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
