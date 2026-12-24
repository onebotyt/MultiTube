package com.antigravity.multitube

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * Custom ViewGroup that keeps every instance card permanently attached to the window hierarchy.
 * Switching between List (1-col), Grid (2-col), Focus mode, and card heights only updates
 * measured coordinates via requestLayout() — never calling removeView()/addView() — so live
 * WebViews never detach or stop playing video.
 */
class InstanceGridLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    var gridMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    var cardHeightPx: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    var focusedCard: View? = null
        set(value) {
            if (field !== value) {
                field = value
                requestLayout()
            }
        }

    var focusedCardHeightPx: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    var headerFooterOverheadPx: Int = 0
    var itemGapPx: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalWidth = MeasureSpec.getSize(widthMeasureSpec)
        val innerWidth = (totalWidth - paddingLeft - paddingRight).coerceAtLeast(0)
        val gap = itemGapPx

        val focus = focusedCard
        if (focus != null && focus.parent === this) {
            var focusedTotalH = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child === focus) {
                    val wSpec = MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY)
                    val hSpec = MeasureSpec.makeMeasureSpec(
                        focusedCardHeightPx + headerFooterOverheadPx,
                        MeasureSpec.EXACTLY
                    )
                    child.measure(wSpec, hSpec)
                    focusedTotalH = child.measuredHeight
                } else {
                    // Keep non-focused cards measured at minimal non-zero bounds while off-canvas
                    // so Chromium keeps their surfaces initialized without tearing down playback.
                    val tinyW = MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY)
                    val tinyH = MeasureSpec.makeMeasureSpec(
                        (cardHeightPx + headerFooterOverheadPx).coerceAtLeast(2),
                        MeasureSpec.EXACTLY
                    )
                    child.measure(tinyW, tinyH)
                }
            }
            setMeasuredDimension(
                totalWidth,
                paddingTop + paddingBottom + focusedTotalH
            )
            return
        }

        val count = childCount
        if (count == 0) {
            setMeasuredDimension(totalWidth, paddingTop + paddingBottom)
            return
        }

        val cardTotalHeight = cardHeightPx + headerFooterOverheadPx
        if (gridMode) {
            val colWidth = ((innerWidth - gap) / 2).coerceAtLeast(1)
            val wSpec = MeasureSpec.makeMeasureSpec(colWidth, MeasureSpec.EXACTLY)
            val hSpec = MeasureSpec.makeMeasureSpec(cardTotalHeight, MeasureSpec.EXACTLY)
            for (i in 0 until count) {
                getChildAt(i).measure(wSpec, hSpec)
            }
            val rows = (count + 1) / 2
            val totalHeight = paddingTop + paddingBottom + rows * cardTotalHeight + (rows - 1) * gap
            setMeasuredDimension(totalWidth, totalHeight)
        } else {
            val wSpec = MeasureSpec.makeMeasureSpec(innerWidth, MeasureSpec.EXACTLY)
            val hSpec = MeasureSpec.makeMeasureSpec(cardTotalHeight, MeasureSpec.EXACTLY)
            for (i in 0 until count) {
                getChildAt(i).measure(wSpec, hSpec)
            }
            val totalHeight = paddingTop + paddingBottom + count * cardTotalHeight + (count - 1) * gap
            setMeasuredDimension(totalWidth, totalHeight)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val gap = itemGapPx
        val startX = paddingLeft
        val startY = paddingTop
        val innerWidth = ((r - l) - paddingLeft - paddingRight).coerceAtLeast(0)

        val focus = focusedCard
        if (focus != null && focus.parent === this) {
            // Place non-focused cards just below the focused card visually clipped out by
            // keeping them zero-alpha / untouchable and off to the right edge or below.
            val hiddenLeft = r - l + 10_000
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child === focus) {
                    child.alpha = 1f
                    child.isEnabled = true
                    child.layout(
                        startX,
                        startY,
                        startX + child.measuredWidth,
                        startY + child.measuredHeight
                    )
                } else {
                    child.alpha = 0f
                    child.isEnabled = false
                    child.layout(
                        hiddenLeft,
                        startY,
                        hiddenLeft + child.measuredWidth,
                        startY + child.measuredHeight
                    )
                }
            }
            return
        }

        if (gridMode) {
            val colWidth = ((innerWidth - gap) / 2).coerceAtLeast(1)
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                val row = i / 2
                val col = i % 2
                val x = startX + col * (colWidth + gap)
                val y = startY + row * (child.measuredHeight + gap)
                child.alpha = 1f
                child.isEnabled = true
                child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            }
        } else {
            var y = startY
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                child.alpha = 1f
                child.isEnabled = true
                child.layout(startX, y, startX + child.measuredWidth, y + child.measuredHeight)
                y += child.measuredHeight + gap
            }
        }
    }
}
