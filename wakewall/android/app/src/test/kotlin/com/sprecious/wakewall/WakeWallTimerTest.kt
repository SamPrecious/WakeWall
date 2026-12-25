package com.sprecious.wakewall

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WakeWallTimerTest {
    private lateinit var context: Context
    private lateinit var store: WakeWallStore

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit().clear()
            .putString("wallpapers", "[\"sample:0\",\"sample:1\",\"sample:2\"]")
            .putBoolean("shuffle", false).commit()
        store = WakeWallStore(context)
    }

    private fun configure(mode: String = "timer", seconds: Int = 5, paused: Boolean = false) {
        store.updateSettings(paused, store.shuffle, store.fit, store.themeMode,
            store.wallpaperScrolling, store.ultraHighResolutionMode, mode, seconds)
    }

    @Test fun existingUsersKeepScreenOffRotationWithoutATimer() {
        assertEquals("screenOff", store.rotationMode)
        assertEquals(3600, store.rotationIntervalSeconds)
        assertNull(store.millisUntilTimedRotation(10000))
        assertFalse(store.advanceIfTimerDue(10000))
        assertEquals(1, store.advanceForScreenOff(0))
        assertEquals(2, store.advanceForScreenOff(1))
    }

    @Test fun deadlineAdvancesExactlyOnceAcrossEnginesAndSurvivesRecreation() {
        configure()
        assertEquals(5000L, store.millisUntilTimedRotation(10000))
        val recreated = WakeWallStore(context)
        assertEquals(2000L, recreated.millisUntilTimedRotation(13000))
        assertFalse(store.advanceIfTimerDue(14999))
        assertTrue(recreated.advanceIfTimerDue(15000))
        assertFalse(store.advanceIfTimerDue(15000))
        assertEquals(1, store.index)
        assertEquals(5000L, store.millisUntilTimedRotation(15000))
    }

    @Test fun sleepCatchesUpOnceWithoutRapidlySkippingMissedIntervals() {
        configure()
        store.millisUntilTimedRotation(10000)
        assertTrue(store.advanceIfTimerDue(900000))
        assertFalse(store.advanceIfTimerDue(900000))
        assertEquals(1, store.index)
        assertEquals(5000L, store.millisUntilTimedRotation(900000))
    }

    @Test fun timedModeNeverAdvancesOnScreenOff() {
        configure()
        store.millisUntilTimedRotation(10000)
        assertEquals(0, store.advanceForScreenOff(0))
        assertTrue(store.advanceIfTimerDue(15000))
        assertEquals(1, store.advanceForScreenOff(1))
    }

    @Test fun pauseResumeAndIntervalChangesStartFreshButThemeChangesDoNot() {
        configure()
        store.millisUntilTimedRotation(10000)
        store.updateSettings(false, false, store.fit, "light", false, false)
        assertEquals(3000L, store.millisUntilTimedRotation(12000))
        configure(paused = true)
        assertNull(store.millisUntilTimedRotation(20000))
        assertFalse(store.advanceIfTimerDue(20000))
        configure()
        assertEquals(5000L, store.millisUntilTimedRotation(30000))
        configure(seconds = 3600)
        assertEquals(3600000L, store.millisUntilTimedRotation(32000))
        configure(mode = "screenOff")
        assertNull(store.millisUntilTimedRotation(40000))
    }

    @Test fun manualSelectionAndManualNextResetTheDeadlineEvenWhenPaused() {
        configure()
        store.millisUntilTimedRotation(10000)
        store.commitIndex(2, "manual_select")
        val remaining = store.millisUntilTimedRotation()!!
        assertTrue(remaining in 4500L..5000L)
        assertEquals(2, store.index)
        configure(paused = true)
        assertEquals(0, store.advance("manual"))
        assertFalse(store.advanceIfTimerDue())
    }

    @Test fun timerUsesShuffleAndActiveAlbums() {
        val album = store.createAlbum("Space")
        store.updateWallpaperAlbums("sample:0", setOf(album.id))
        store.updateWallpaperAlbums("sample:2", setOf(album.id))
        store.setActiveAlbums(setOf(album.id))
        store.commitIndex(0, "manual_select")
        store.shuffle = true
        configure()
        store.millisUntilTimedRotation(10000)
        assertTrue(store.advanceIfTimerDue(15000))
        assertEquals("sample:2", store.wallpaperAt(store.index))
        assertTrue(store.advanceIfTimerDue(20000))
        assertEquals("sample:0", store.wallpaperAt(store.index))
    }

    @Test fun emptyOrSingleImageCollectionsDoNotSchedule() {
        configure()
        for (images in listOf("[]", "[\"sample:0\"]")) {
            context.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit()
                .putString("wallpapers", images).commit()
            store.refreshActiveWallpapers()
            assertNull(store.millisUntilTimedRotation(10000))
            assertFalse(store.advanceIfTimerDue(20000))
        }
    }

    @Test fun validatesIntervalsAndRecoversFromClockRollback() {
        configure(seconds = -1)
        assertEquals(5, store.rotationIntervalSeconds)
        store.millisUntilTimedRotation(10000)
        assertEquals(5000L, store.millisUntilTimedRotation(1000))
        configure(seconds = Int.MAX_VALUE)
        assertEquals(86400, store.rotationIntervalSeconds)
        configure(mode = "invalid")
        assertEquals("screenOff", store.rotationMode)
    }

    @Test fun backupRestoresModeAndIntervalWithAFreshDeadline() {
        configure(seconds = 300)
        context.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit()
            .putString("wallpapers", "[]").commit()
        store.refreshActiveWallpapers()
        val backup = ByteArrayOutputStream()
        store.writeBackup(backup)
        configure(mode = "screenOff", seconds = 10)
        store.restoreBackup(backup.toByteArray().inputStream())
        assertEquals("timer", store.rotationMode)
        assertEquals(300, store.rotationIntervalSeconds)
        assertEquals("timer", store.state()["rotationMode"])
        assertFalse(context.getSharedPreferences("wakewall", Context.MODE_PRIVATE).contains("next_rotation_at"))
    }
}
