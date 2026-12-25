package com.sprecious.wakewall

import android.view.MotionEvent
import android.view.ViewConfiguration

// Recognizes stationary taps without consuming launcher gestures or scheduling background work.
internal class WallpaperGestureDetector(configuration: ViewConfiguration) {
    private val touchSlopSquared = configuration.scaledTouchSlop.toFloat().let { it * it }
    private val doubleTapSlopSquared = configuration.scaledDoubleTapSlop.toFloat().let { it * it }
    private val ids = IntArray(2)
    private val xs = FloatArray(2)
    private val ys = FloatArray(2)
    private var fingers = 0
    private var valid = false
    private var startedAt = 0L
    private var revision = 0
    private var firstTapUp = -1L
    private var firstTapX = 0f
    private var firstTapY = 0f
    private var firstTapRevision = 0

    fun reset() {
        valid = false
        fingers = 0
        firstTapUp = -1L
    }

    // Returns the library revision from the gesture's start, so another engine cannot double-advance it.
    fun onTouchEvent(event: MotionEvent, gesture: String, currentRevision: Int): Int? {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                valid = true
                fingers = 1
                startedAt = event.eventTime
                revision = currentRevision
                rememberPointer(event, 0, 0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                firstTapUp = -1L
                if (fingers == 1 && event.pointerCount == 2) {
                    rememberPointer(event, event.actionIndex, 1)
                    fingers = 2
                } else {
                    valid = false
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                reset()
                return null
            }
        }
        if (!valid) return null
        if (event.eventTime - startedAt !in 0L..ViewConfiguration.getLongPressTimeout().toLong() ||
            moved(event)) {
            reset()
            return null
        }
        if (event.actionMasked != MotionEvent.ACTION_UP) return null
        valid = false
        if (gesture == "twoFingerTap") {
            firstTapUp = -1L
            return revision.takeIf { fingers == 2 }
        }
        if (fingers != 1) {
            firstTapUp = -1L
            return null
        }
        val dx = xs[0] - firstTapX
        val dy = ys[0] - firstTapY
        if (firstTapUp >= 0 && startedAt - firstTapUp in 0L..ViewConfiguration.getDoubleTapTimeout().toLong() &&
            dx * dx + dy * dy <= doubleTapSlopSquared) {
            firstTapUp = -1L
            return firstTapRevision
        }
        firstTapUp = event.eventTime
        firstTapX = xs[0]
        firstTapY = ys[0]
        firstTapRevision = revision
        return null
    }

    private fun rememberPointer(event: MotionEvent, pointer: Int, slot: Int) {
        ids[slot] = event.getPointerId(pointer)
        xs[slot] = event.getX(pointer)
        ys[slot] = event.getY(pointer)
    }

    // Check batched motion too: a swipe that returns to its starting point is still not a tap.
    private fun moved(event: MotionEvent): Boolean {
        for (pointer in 0 until event.pointerCount) {
            val slot = (0 until fingers).firstOrNull { ids[it] == event.getPointerId(pointer) }
                ?: return true
            for (sample in 0..event.historySize) {
                val x = if (sample == event.historySize) event.getX(pointer) else event.getHistoricalX(pointer, sample)
                val y = if (sample == event.historySize) event.getY(pointer) else event.getHistoricalY(pointer, sample)
                val dx = x - xs[slot]
                val dy = y - ys[slot]
                if (dx * dx + dy * dy > touchSlopSquared) return true
            }
        }
        return false
    }
}
