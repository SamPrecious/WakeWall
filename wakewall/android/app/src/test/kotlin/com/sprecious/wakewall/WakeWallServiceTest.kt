package com.sprecious.wakewall

import android.app.KeyguardManager
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import android.view.SurfaceHolder
import android.view.MotionEvent
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WakeWallServiceTest {
    private lateinit var service: WakeWallService
    private lateinit var engine: WakeWallService.WakeWallEngine
    private lateinit var store: WakeWallStore
    private lateinit var holder: SurfaceHolder
    private lateinit var executor: ManualExecutor

    @Before fun setUp() {
        service = Robolectric.buildService(WakeWallService::class.java).create().get()
        // AndroidX merges this signature permission in real APKs; pre-33 Robolectric needs a grant.
        shadowOf(service.application).grantPermissions("${service.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(service.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        service.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit()
            .putString("wallpapers", "[\"sample:0\",\"sample:1\",\"sample:2\"]")
            .putBoolean("shuffle", false).commit()
        store = spy(WakeWallStore(service))
        engine = mock(WakeWallService.WakeWallEngine::class.java,
            withSettings().useConstructor(service).defaultAnswer(CALLS_REAL_METHODS))
        holder = mock(SurfaceHolder::class.java)
        doReturn(Rect(0, 0, 100, 200)).`when`(holder).surfaceFrame
        doReturn(Canvas(Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)))
            .`when`(holder).lockHardwareCanvas()
        doReturn(Canvas(Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)))
            .`when`(holder).lockCanvas()
        doReturn(holder).`when`(engine).surfaceHolder
        doReturn(false).`when`(engine).isPreview
        executor = ManualExecutor()
        ReflectionHelpers.setField(engine, "preparationExecutor", executor)
        ReflectionHelpers.setField(engine, "store\$delegate", lazyOf(store))
        engine.onCreate(holder)
        engine.onSurfaceChanged(holder, 0, 100, 200)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun tearDown() {
        engine.onDestroy()
        while (executor.tasks.isNotEmpty()) executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        service.onDestroy()
    }

    // Android may report visibility from setTouchEventsEnabled before surface creation finishes.
    private fun reportVisibilityDuringTouchRelayout() {
        var relayoutInProgress = false
        doAnswer {
            assertFalse("Touch configuration must not recursively recreate the wallpaper surface", relayoutInProgress)
            relayoutInProgress = true
            try {
                engine.onVisibilityChanged(true)
                engine.onVisibilityChanged(false)
            } finally {
                relayoutInProgress = false
            }
            null
        }.`when`(engine).setTouchEventsEnabled(anyBoolean())
        clearInvocations(engine)
    }

    @Test fun defaultOnWakeVisibilityDoesNotRelayoutTheSurface() {
        reportVisibilityDuringTouchRelayout()
        assertEquals("screenOff", store.rotationMode)
        engine.onVisibilityChanged(true)
        engine.onVisibilityChanged(false)
        engine.onVisibilityChanged(true)
        verify(engine, never()).setTouchEventsEnabled(anyBoolean())
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, ReflectionHelpers.getField<Int>(engine, "currentFrameIndex"))
        verify(holder, atLeastOnce()).unlockCanvasAndPost(any(Canvas::class.java))
    }

    @Test fun touchModeChangesDoNotRecursivelyRelayoutDuringVisibilityCallbacks() {
        reportVisibilityDuringTouchRelayout()
        enableGesture()
        engine.onVisibilityChanged(true)
        verify(engine, times(1)).setTouchEventsEnabled(true)

        store.paused = true
        engine.onVisibilityChanged(true)
        engine.onVisibilityChanged(false)
        verify(engine, times(1)).setTouchEventsEnabled(false)

        store.paused = false
        engine.onVisibilityChanged(true)
        verify(engine, times(2)).setTouchEventsEnabled(true)

        store.updateSettings(false, false, store.fit, store.themeMode, false, false, "screenOff")
        engine.onVisibilityChanged(true)
        engine.onVisibilityChanged(false)
        verify(engine, times(2)).setTouchEventsEnabled(false)
    }

    @Test fun failedNextFrameDoesNotResubmitUntilAnotherEvent() {
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        doReturn("local:broken.image").`when`(store).wallpaperAt(1)
        doThrow(OutOfMemoryError("Simulated render memory pressure"))
            .`when`(store).wallpaperRenderFile(1, false)
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("A failed render must not create an endless allocation loop", executor.tasks.isEmpty())
        engine.onVisibilityChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("A later lifecycle event can retry", 1, executor.tasks.size)
    }

    @Test fun screenOffCacheMissDefersDecodeAndPostsTheCompletedFrameWhileHidden() {
        doReturn("local:missing.image").`when`(store).wallpaperAt(1)
        clearInvocations(store, holder)
        invoke("handleScreenOff")
        assertEquals(1, store.index)
        verify(store, never()).wallpaperRenderFile(1, false)
        executor.runNext() // Superseded current render.
        shadowOf(Looper.getMainLooper()).idle()
        executor.runNext() // Latest current render.
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, ReflectionHelpers.getField<Int>(engine, "currentFrameIndex"))
        verify(holder, atLeastOnce()).unlockCanvasAndPost(any(Canvas::class.java))
    }

    @Test fun preparedScreenOffStillSwitchesOnceWithoutWaitingForAWorker() {
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        val prepared = ReflectionHelpers.getField<Bitmap>(engine, "preparedBitmap")
        invoke("handleScreenOff")
        invoke("handleScreenOff")
        assertEquals(1, store.index)
        assertSame(prepared, ReflectionHelpers.getField<Bitmap>(engine, "currentFrameBitmap"))
    }

    @Test fun resizedSurfaceRejectsTheOldInFlightCurrentFrame() {
        executor.runNext()
        holder.surfaceFrame.set(0, 0, 200, 100)
        engine.onSurfaceChanged(holder, 0, 200, 100)
        shadowOf(Looper.getMainLooper()).idle()
        val retained = ReflectionHelpers.getField<Bitmap?>(engine, "currentFrameBitmap")
        assertTrue(retained == null || (retained.width == 200 && retained.height == 100))
    }

    private fun enableTimer() {
        store.updateSettings(false, false, store.fit, store.themeMode, false, false, "timer", 5)
        shadowOf(service.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        engine.onVisibilityChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun makeTimerDue() {
        // Looper time travel advances Android uptime, not Java's persisted wall-clock deadline.
        service.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit()
            .putLong("next_rotation_at", System.currentTimeMillis() - 1).commit()
    }

    @Test fun timerCallbackPromotesPreparedFrameAndNotifiesTheApp() {
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        val prepared = ReflectionHelpers.getField<Bitmap>(engine, "preparedBitmap")
        enableTimer()
        makeTimerDue()
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        assertEquals(1, store.index)
        assertSame(prepared, ReflectionHelpers.getField<Bitmap>(engine, "currentFrameBitmap"))
        assertTrue(shadowOf(service).broadcastIntents.any { it.action == WakeWallService.ACTION_AUTOMATIC_ROTATION })
    }

    @Test fun sleepingStopsTimerAndWakeCatchesUpOnlyOnce() {
        enableTimer()
        val power = shadowOf(service.getSystemService(PowerManager::class.java))
        power.setIsInteractive(false)
        invoke("handleScreenOff")
        makeTimerDue()
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.SECONDS)
        assertEquals(0, store.index)
        power.setIsInteractive(true)
        engine.onVisibilityChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, store.index)
        assertTrue(store.millisUntilTimedRotation()!! in 4500L..5000L)
    }

    @Test fun previewAndDetachedEnginesNeverRunTheTimer() {
        doReturn(true).`when`(engine).isPreview
        enableTimer()
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        assertEquals(0, store.index)
        doReturn(false).`when`(engine).isPreview
        invoke("updateRotationTimer")
        engine.onSurfaceDestroyed(holder)
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        assertEquals(0, store.index)
    }

    @Test fun pauseAndSwitchingBackToWakeCancelScheduledRotation() {
        enableTimer()
        store.updateSettings(true, false, store.fit, store.themeMode, false, false, "timer", 5)
        invoke("updateRotationTimer")
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        assertEquals(0, store.index)
        store.updateSettings(false, false, store.fit, store.themeMode, false, false, "screenOff", 5)
        invoke("updateRotationTimer")
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        assertEquals(0, store.index)
        invoke("handleScreenOff")
        assertEquals(1, store.index)
    }

    @Test fun destroyedSurfaceDropsLateWorkAndDoesNotRotate() {
        engine.onSurfaceDestroyed(holder)
        invoke("handleScreenOff")
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, store.index)
        assertNull(ReflectionHelpers.getField<Bitmap?>(engine, "currentFrameBitmap"))
        assertTrue(executor.tasks.isEmpty())
    }

    private fun enableGesture(screen: String = "home") {
        store.updateSettings(false, false, store.fit, store.themeMode, false, false, "gesture", 5,
            wallpaperTapScreen = screen)
        shadowOf(service.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(service.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        if (Build.VERSION.SDK_INT >= 34) doReturn(WallpaperManager.FLAG_SYSTEM).`when`(engine).wallpaperFlags
        engine.onVisibilityChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun tap(time: Long) {
        for ((action, at) in listOf(MotionEvent.ACTION_DOWN to time, MotionEvent.ACTION_UP to time + 50)) {
            val event = MotionEvent.obtain(time, at, action, 50f, 50f, 0)
            engine.onTouchEvent(event)
            event.recycle()
        }
    }

    @Test fun gesturePromotesPreparedFrameWithoutDecodingAndNotifiesTheApp() {
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        val prepared = ReflectionHelpers.getField<Bitmap>(engine, "preparedBitmap")
        enableGesture()
        clearInvocations(store)
        tap(1000)
        assertEquals(0, store.index)
        tap(1150)
        assertEquals(1, store.index)
        assertSame(prepared, ReflectionHelpers.getField<Bitmap>(engine, "currentFrameBitmap"))
        verify(store, never()).wallpaperRenderFile(anyInt(), anyBoolean())
        assertTrue(shadowOf(service).broadcastIntents.any { it.action == WakeWallService.ACTION_AUTOMATIC_ROTATION })
        invoke("handleScreenOff")
        assertEquals(1, store.index)
    }

    @Test fun homeOnlyTapsIgnoreKeyguardAndLockOnlyEngines() {
        enableGesture()
        val keyguard = shadowOf(service.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        tap(1000)
        tap(1150)
        assertEquals(0, store.index)
        keyguard.setKeyguardLocked(false)
        doReturn(WallpaperManager.FLAG_LOCK).`when`(engine).wallpaperFlags
        tap(2000)
        tap(2150)
        assertEquals(0, store.index)
        doReturn(WallpaperManager.FLAG_SYSTEM).`when`(engine).wallpaperFlags
        tap(3000)
        tap(3150)
        assertEquals(1, store.index)
    }

    @Test fun tapTargetsRespectTheVisibleScreenForSeparateAndSharedEngines() {
        val keyguard = shadowOf(service.getSystemService(KeyguardManager::class.java))
        var time = 1000L
        for (target in listOf("home", "lock", "both")) {
            enableGesture(target)
            for (flags in listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK,
                WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)) {
                doReturn(flags).`when`(engine).wallpaperFlags
                for (locked in listOf(false, true)) {
                    keyguard.setKeyguardLocked(locked)
                    engine.onVisibilityChanged(true)
                    val revision = store.rotationRevision
                    tap(time)
                    tap(time + 150)
                    time += 1000
                    val screen = if (locked) "lock" else "home"
                    val allowed = (target == "both" || target == screen) &&
                        (locked || flags and WallpaperManager.FLAG_SYSTEM != 0)
                    assertEquals("target=$target flags=$flags locked=$locked",
                        revision + if (allowed) 1 else 0, store.rotationRevision)
                }
            }
        }
    }

    @Test fun unlockingDoesNotJoinALockTapToAHomeTap() {
        enableGesture("both")
        val keyguard = shadowOf(service.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(true)
        tap(1000)
        keyguard.setKeyguardLocked(false)
        tap(1150)
        assertEquals(0, store.index)
        tap(1300)
        assertEquals(1, store.index)
    }

    @Test fun lockTapsUsePreparedFramesAndIgnoreSleepingOrPausedDevices() {
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        executor.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        val prepared = ReflectionHelpers.getField<Bitmap>(engine, "preparedBitmap")
        enableGesture("lock")
        shadowOf(service.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        doReturn(WallpaperManager.FLAG_LOCK).`when`(engine).wallpaperFlags
        clearInvocations(store)
        tap(1000)
        tap(1150)
        assertSame(prepared, ReflectionHelpers.getField<Bitmap>(engine, "currentFrameBitmap"))
        verify(store, never()).wallpaperRenderFile(anyInt(), anyBoolean())
        assertEquals(1, store.index)
        shadowOf(service.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        tap(2000)
        tap(2150)
        assertEquals(1, store.index)
        shadowOf(service.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        store.paused = true
        tap(3000)
        tap(3150)
        assertEquals(1, store.index)
    }

    @Test fun gesturesDoNotRunInPreviewHiddenDetachedPausedOrOtherModes() {
        enableGesture()
        doReturn(true).`when`(engine).isPreview
        tap(1000)
        tap(1150)
        assertEquals(0, store.index)
        doReturn(false).`when`(engine).isPreview
        engine.onVisibilityChanged(false)
        tap(2000)
        tap(2150)
        assertEquals(0, store.index)
        engine.onVisibilityChanged(true)
        store.paused = true
        tap(3000)
        tap(3150)
        assertEquals(0, store.index)
        store.updateSettings(false, false, store.fit, store.themeMode, false, false, "screenOff")
        tap(4000)
        tap(4150)
        assertEquals(0, store.index)
        enableGesture()
        engine.onSurfaceDestroyed(holder)
        tap(5000)
        tap(5150)
        assertEquals(0, store.index)
    }

    @Test fun visibilityChangesDiscardAHalfCompletedGesture() {
        enableGesture()
        tap(1000)
        engine.onVisibilityChanged(false)
        engine.onVisibilityChanged(true)
        tap(1150)
        assertEquals(0, store.index)
        tap(1300)
        assertEquals(1, store.index)
    }

    @Test @Config(sdk = [28]) fun homeGesturesAlsoWorkBeforeSeparateWallpaperFlags() {
        enableGesture()
        tap(1000)
        tap(1150)
        assertEquals(1, store.index)
    }

    @Test @Config(sdk = [28]) fun lockTapsWorkWithTheOlderSharedWallpaperEngine() {
        enableGesture("lock")
        tap(1000)
        tap(1150)
        assertEquals(0, store.index)
        shadowOf(service.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        tap(2000)
        tap(2150)
        assertEquals(1, store.index)
    }

    private fun invoke(name: String) = ReflectionHelpers.callInstanceMethod<Unit>(engine, name)

    private class ManualExecutor : AbstractExecutorService() {
        val tasks = ArrayDeque<Runnable>()
        private var stopped = false
        fun runNext() = tasks.removeFirst().run()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> { stopped = true; return mutableListOf() }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && tasks.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }
}
