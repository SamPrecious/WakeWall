package com.sprecious.wakewall

import android.view.MotionEvent
import android.view.ViewConfiguration
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WallpaperGestureDetectorTest {
    private lateinit var detector: WallpaperGestureDetector
    private var gesture = "doubleTap"

    @Before fun setUp() {
        detector = WallpaperGestureDetector(ViewConfiguration.get(RuntimeEnvironment.getApplication()))
    }

    @Test fun doubleTapFiresOnSecondReleaseAndUsesFirstTapsRevision() {
        assertNull(tap(1000, revision = 7))
        assertNull(event(MotionEvent.ACTION_DOWN, 1150, revision = 8))
        assertEquals(7, event(MotionEvent.ACTION_UP, 1200, revision = 8))
        assertNull(tap(1250)) // A triple tap must not trigger twice.
    }

    @Test fun slowOrDistantTapsDoNotPair() {
        tap(1000)
        assertNull(tap(2000))
        assertNull(tap(2150, x = 1000f))
    }

    @Test fun swipesAndLongPressesCancelTheDoubleTap() {
        tap(1000)
        event(MotionEvent.ACTION_DOWN, 1150)
        event(MotionEvent.ACTION_MOVE, 1170, x = 500f)
        assertNull(event(MotionEvent.ACTION_UP, 1200))
        tap(2000)
        event(MotionEvent.ACTION_DOWN, 2150)
        assertNull(event(MotionEvent.ACTION_UP, 2150L + ViewConfiguration.getLongPressTimeout() + 1))
    }

    @Test fun cancellationAndResetDiscardPartialGestures() {
        tap(1000)
        event(MotionEvent.ACTION_CANCEL, 1100)
        assertNull(tap(1150))
        detector.reset()
        assertNull(tap(1300))
    }

    @Test fun twoFingerTapFiresOnlyWhenBothFingersAreReleased() {
        gesture = "twoFingerTap"
        assertNull(event(MotionEvent.ACTION_DOWN, 1000, revision = 4))
        assertNull(event(pointerDown, 1020, two = true))
        assertNull(event(pointerUp, 1050, two = true))
        assertEquals(4, event(MotionEvent.ACTION_UP, 1080))
        assertNull(tap(1200))
    }

    @Test fun pinchAndHeldTwoFingerGesturesAreRejected() {
        gesture = "twoFingerTap"
        event(MotionEvent.ACTION_DOWN, 1000)
        event(pointerDown, 1020, two = true)
        event(MotionEvent.ACTION_MOVE, 1040, two = true, secondX = 1000f)
        event(pointerUp, 1050, two = true)
        assertNull(event(MotionEvent.ACTION_UP, 1080))
        event(MotionEvent.ACTION_DOWN, 2000)
        event(pointerDown, 2020, two = true)
        event(pointerUp, 2030, two = true)
        assertNull(event(MotionEvent.ACTION_UP, 2000L + ViewConfiguration.getLongPressTimeout() + 1))
    }

    @Test fun threeFingersCannotBecomeATwoFingerTap() {
        gesture = "twoFingerTap"
        event(MotionEvent.ACTION_DOWN, 1000)
        event(pointerDown, 1020, two = true)
        // An additional pointer down, including replacing a lifted finger, invalidates the gesture.
        event(pointerDown, 1030, two = true)
        event(pointerUp, 1050, two = true)
        assertNull(event(MotionEvent.ACTION_UP, 1080))
    }

    @Test fun twoFingerTapNeverCountsAsDoubleTap() {
        tap(1000)
        event(MotionEvent.ACTION_DOWN, 1150)
        event(pointerDown, 1170, two = true)
        event(pointerUp, 1190, two = true)
        assertNull(event(MotionEvent.ACTION_UP, 1210))
        assertNull(tap(1300))
    }

    @Test fun batchedOutAndBackMotionIsStillASwipe() {
        gesture = "twoFingerTap"
        event(MotionEvent.ACTION_DOWN, 1000)
        event(pointerDown, 1020, two = true)
        val motion = MotionEvent.obtain(1000, 1030, MotionEvent.ACTION_MOVE, 500f, 100f, 0)
        motion.addBatch(1040, 100f, 100f, 1f, 1f, 0)
        detector.onTouchEvent(motion, gesture, 0)
        motion.recycle()
        event(pointerUp, 1050, two = true)
        assertNull(event(MotionEvent.ACTION_UP, 1080))
    }

    private fun tap(time: Long, revision: Int = 0, x: Float = 100f): Int? {
        event(MotionEvent.ACTION_DOWN, time, revision, x = x)
        return event(MotionEvent.ACTION_UP, time + 50, revision, x = x)
    }

    private fun event(action: Int, time: Long, revision: Int = 0, x: Float = 100f,
                      two: Boolean = false, secondX: Float = 200f): Int? {
        val count = if (two) 2 else 1
        val properties = Array(count) { id -> MotionEvent.PointerProperties().apply { this.id = id } }
        val positions = Array(count) { id -> MotionEvent.PointerCoords().apply {
            this.x = if (id == 0) x else secondX
            y = 100f
        } }
        val event = MotionEvent.obtain(time, time, action, count, properties, positions,
            0, 0, 1f, 1f, 0, 0, 0, 0)
        return try { detector.onTouchEvent(event, gesture, revision) } finally { event.recycle() }
    }

    private val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    private val pointerUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
}
