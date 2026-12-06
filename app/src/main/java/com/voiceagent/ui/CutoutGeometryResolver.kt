package com.voiceagent.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.DisplayCutout
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.roundToInt

enum class CutoutType {
    CENTER_PUNCH_HOLE,
    LEFT_CUTOUT,
    RIGHT_CUTOUT,
    WIDE_NOTCH,
    NO_CUTOUT,
    LANDSCAPE_OR_FULLSCREEN
}

enum class IslandAnchorGravity {
    TOP_CENTER,
    TOP_LEFT,
    TOP_RIGHT
}

data class CutoutRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
)

data class CutoutGeometry(
    val type: CutoutType,
    val shouldHide: Boolean,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val bubbleTopYPx: Int,
    val expandedTopYPx: Int,
    val centerGapWidthDp: Int,
    val bubbleWidthDp: Int,
    val bubbleHeightDp: Int,
    val pillWidthDp: Int,
    val cardWidthDp: Int,
    val horizontalOffsetPx: Int,
    val anchorGravity: IslandAnchorGravity
)

object CutoutGeometryResolver {

    fun resolve(context: Context, config: Configuration? = null): CutoutGeometry {
        val res = context.resources
        val effectiveConfig = config ?: res.configuration
        val dm = res.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        var screenWidthPx = dm.widthPixels
        var screenHeightPx = dm.heightPixels
        var cutout: DisplayCutout? = null
        var statusBarTopPx = queryFallbackStatusBarHeightPx(context, density)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = runCatching { wm.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                screenWidthPx = metrics.bounds.width().coerceAtLeast(1)
                screenHeightPx = metrics.bounds.height().coerceAtLeast(1)
                val insets = metrics.windowInsets
                cutout = insets.displayCutout
                val statusBarInsets = insets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())
                if (statusBarInsets.top > 0) {
                    statusBarTopPx = statusBarInsets.top
                }
            }
            if (cutout == null) {
                val dmSys = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                @Suppress("DEPRECATION")
                cutout = dmSys?.getDisplay(Display.DEFAULT_DISPLAY)?.cutout ?: wm.defaultDisplay?.cutout
            }
        } else {
            val realMetrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay?.getRealMetrics(realMetrics)
            if (realMetrics.widthPixels > 0 && realMetrics.heightPixels > 0) {
                screenWidthPx = realMetrics.widthPixels
                screenHeightPx = realMetrics.heightPixels
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val dmSys = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                @Suppress("DEPRECATION")
                cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    dmSys?.getDisplay(Display.DEFAULT_DISPLAY)?.cutout ?: wm.defaultDisplay?.cutout
                } else {
                    wm.defaultDisplay?.cutout
                }
            }
        }

        val isLandscape = effectiveConfig.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            screenWidthPx > screenHeightPx

        val topRects = extractTopCutoutRects(cutout, statusBarTopPx)
        val safeInsetTopPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cutout?.safeInsetTop ?: 0
        } else {
            0
        }

        return resolveFromMetrics(
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            density = density,
            isLandscape = isLandscape,
            statusBarTopPx = statusBarTopPx,
            topCutoutRects = topRects,
            safeInsetTopPx = safeInsetTopPx
        )
    }

    private fun extractTopCutoutRects(cutout: DisplayCutout?, statusBarTopPx: Int): List<CutoutRect> {
        if (cutout == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptyList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val topRect: Rect = cutout.boundingRectTop
            if (!topRect.isEmpty && topRect.width() > 0 && topRect.height() > 0) {
                return listOf(CutoutRect(topRect.left, topRect.top, topRect.right, topRect.bottom))
            }
        }
        val thresholdBottom = (statusBarTopPx * 2).coerceAtLeast(120)
        return cutout.boundingRects
            .filter { !it.isEmpty && it.top <= thresholdBottom && it.width() > 0 && it.height() > 0 }
            .map { CutoutRect(it.left, it.top, it.right, it.bottom) }
    }

    private fun queryFallbackStatusBarHeightPx(context: Context, density: Float): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val px = if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
        return if (px > 0) px else (28f * density).roundToInt()
    }

    fun resolveFromMetrics(
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        isLandscape: Boolean,
        statusBarTopPx: Int,
        topCutoutRects: List<CutoutRect>,
        safeInsetTopPx: Int = 0
    ): CutoutGeometry {
        val safeDensity = density.coerceAtLeast(1f)
        fun dpToPx(dp: Int): Int = (dp * safeDensity).roundToInt()

        val safeWidthPx = screenWidthPx.coerceAtLeast(320)
        val safeHeightPx = screenHeightPx.coerceAtLeast(320)
        val screenWidthDp = (safeWidthPx / safeDensity).roundToInt().coerceAtLeast(320)
        val pillWidthDp = (screenWidthDp - 24).coerceIn(260, 336)
        val cardWidthDp = (screenWidthDp - 16).coerceIn(280, 356)
        val bubbleHeightDp = 34
        val bubbleHeightPx = dpToPx(bubbleHeightDp)
        val defaultStatusCenteredY = if (statusBarTopPx > bubbleHeightPx) {
            ((statusBarTopPx - bubbleHeightPx) / 2).coerceAtLeast(dpToPx(2))
        } else {
            dpToPx(6)
        }

        if (isLandscape || safeWidthPx > safeHeightPx) {
            return CutoutGeometry(
                type = CutoutType.LANDSCAPE_OR_FULLSCREEN,
                shouldHide = true,
                screenWidthPx = safeWidthPx,
                screenHeightPx = safeHeightPx,
                bubbleTopYPx = dpToPx(6),
                expandedTopYPx = dpToPx(12),
                centerGapWidthDp = 0,
                bubbleWidthDp = 96,
                bubbleHeightDp = bubbleHeightDp,
                pillWidthDp = pillWidthDp,
                cardWidthDp = cardWidthDp,
                horizontalOffsetPx = 0,
                anchorGravity = IslandAnchorGravity.TOP_CENTER
            )
        }

        val validTopRects = topCutoutRects.filter { it.right > it.left && it.bottom > it.top }
        if (validTopRects.isEmpty()) {
            return CutoutGeometry(
                type = CutoutType.NO_CUTOUT,
                shouldHide = false,
                screenWidthPx = safeWidthPx,
                screenHeightPx = safeHeightPx,
                bubbleTopYPx = defaultStatusCenteredY,
                expandedTopYPx = maxOf(dpToPx(8), statusBarTopPx + dpToPx(4)),
                centerGapWidthDp = 0,
                bubbleWidthDp = 96,
                bubbleHeightDp = bubbleHeightDp,
                pillWidthDp = pillWidthDp,
                cardWidthDp = cardWidthDp,
                horizontalOffsetPx = 0,
                anchorGravity = IslandAnchorGravity.TOP_CENTER
            )
        }

        val rect = validTopRects.maxBy { it.right - it.left }
        val cutoutW = (rect.right - rect.left).coerceAtLeast(0)
        val cutoutWidthDp = cutoutW / safeDensity
        val cutoutCenterX = (rect.left + rect.right) / 2f
        val screenCenterX = safeWidthPx / 2f
        val centerTolerancePx = safeWidthPx * 0.12f
        val clampedBottom = rect.bottom.coerceIn(dpToPx(16), dpToPx(56))
        val safeTop = maxOf(clampedBottom, safeInsetTopPx.coerceAtMost(dpToPx(56)))

        if (cutoutWidthDp >= 100f || cutoutW >= safeWidthPx * 0.28f) {
            val belowNotchY = safeTop + dpToPx(4)
            return CutoutGeometry(
                type = CutoutType.WIDE_NOTCH,
                shouldHide = false,
                screenWidthPx = safeWidthPx,
                screenHeightPx = safeHeightPx,
                bubbleTopYPx = belowNotchY,
                expandedTopYPx = belowNotchY,
                centerGapWidthDp = 0,
                bubbleWidthDp = 96,
                bubbleHeightDp = bubbleHeightDp,
                pillWidthDp = pillWidthDp,
                cardWidthDp = cardWidthDp,
                horizontalOffsetPx = 0,
                anchorGravity = IslandAnchorGravity.TOP_CENTER
            )
        }

        if (abs(cutoutCenterX - screenCenterX) <= centerTolerancePx) {
            val cutoutCenterY = (rect.top + rect.bottom) / 2
            val bubbleTopY = (cutoutCenterY - bubbleHeightPx / 2).coerceIn(dpToPx(2), dpToPx(24))
            val centerGapWidthDp = (cutoutWidthDp + 16f).roundToInt().coerceIn(32, 64)
            val bubbleWidthDp = (centerGapWidthDp + 94).coerceIn(126, 176)
            return CutoutGeometry(
                type = CutoutType.CENTER_PUNCH_HOLE,
                shouldHide = false,
                screenWidthPx = safeWidthPx,
                screenHeightPx = safeHeightPx,
                bubbleTopYPx = bubbleTopY,
                expandedTopYPx = safeTop + dpToPx(4),
                centerGapWidthDp = centerGapWidthDp,
                bubbleWidthDp = bubbleWidthDp,
                bubbleHeightDp = bubbleHeightDp,
                pillWidthDp = pillWidthDp,
                cardWidthDp = cardWidthDp,
                horizontalOffsetPx = (cutoutCenterX - screenCenterX).roundToInt(),
                anchorGravity = IslandAnchorGravity.TOP_CENTER
            )
        }

        val sideType = if (cutoutCenterX < screenCenterX) {
            CutoutType.LEFT_CUTOUT
        } else {
            CutoutType.RIGHT_CUTOUT
        }
        val sideBubbleWidthDp = 96
        val sideBubbleHalfPx = dpToPx(sideBubbleWidthDp) / 2
        val clearancePx = dpToPx(8)
        val centerBubbleLeft = screenCenterX - sideBubbleHalfPx
        val centerBubbleRight = screenCenterX + sideBubbleHalfPx
        val maxShiftPx = (safeWidthPx / 2 - sideBubbleHalfPx - dpToPx(12)).coerceAtLeast(0)
        val sideHorizontalOffset = when {
            sideType == CutoutType.LEFT_CUTOUT && (rect.right + clearancePx) > centerBubbleLeft -> {
                ((rect.right + clearancePx) - centerBubbleLeft).roundToInt().coerceIn(0, maxShiftPx)
            }
            sideType == CutoutType.RIGHT_CUTOUT && (rect.left - clearancePx) < centerBubbleRight -> {
                -((centerBubbleRight - (rect.left - clearancePx)).roundToInt().coerceIn(0, maxShiftPx))
            }
            else -> 0
        }
        return CutoutGeometry(
            type = sideType,
            shouldHide = false,
            screenWidthPx = safeWidthPx,
            screenHeightPx = safeHeightPx,
            bubbleTopYPx = defaultStatusCenteredY,
            expandedTopYPx = safeTop + dpToPx(4),
            centerGapWidthDp = 0,
            bubbleWidthDp = sideBubbleWidthDp,
            bubbleHeightDp = bubbleHeightDp,
            pillWidthDp = pillWidthDp,
            cardWidthDp = cardWidthDp,
            horizontalOffsetPx = sideHorizontalOffset,
            anchorGravity = IslandAnchorGravity.TOP_CENTER
        )
    }
}
