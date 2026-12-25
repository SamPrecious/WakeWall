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
class WakeWallGestureTest {
    private lateinit var context: Context
    private lateinit var store: WakeWallStore

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit().clear()
            .putString("wallpapers", "[\"sample:0\",\"sample:1\",\"sample:2\"]")
            .putBoolean("shuffle", false).commit()
        store = WakeWallStore(context)
    }

    private fun configure(mode: String = "gesture", gesture: String = "doubleTap", paused: Boolean = false, screen: String = "home") {
        store.updateSettings(paused, store.shuffle, store.fit, store.themeMode, false, false, mode, 300, gesture, screen)
    }

    @Test fun gestureIsOptInAndScreenOffAndTimerDoNotAdvanceInGestureMode() {
        assertEquals("screenOff", store.rotationMode)
        assertEquals("home", store.wallpaperTapScreen)
        assertFalse(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        configure(mode = "timer")
        store.millisUntilTimedRotation(1000)
        assertFalse(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        configure()
        assertNull(store.millisUntilTimedRotation())
        assertFalse(store.advanceIfTimerDue(900000))
        assertEquals(0, store.advanceForScreenOff(0))
        assertTrue(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        assertEquals(1, store.index)
    }

    @Test fun duplicateEnginesAndStaleGesturesCannotSkipOrUndoManualSelections() {
        configure()
        val other = WakeWallStore(context)
        val revision = store.rotationRevision
        assertTrue(store.advanceForGesture(revision, "doubleTap"))
        assertFalse(other.advanceForGesture(revision, "doubleTap"))
        assertEquals(1, store.index)
        val beforeManual = store.rotationRevision
        store.commitIndex(2, "manual_select")
        assertFalse(store.advanceForGesture(beforeManual, "doubleTap"))
        // There is no cooldown blocking another deliberate gesture.
        assertTrue(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        assertEquals(0, store.index)
    }

    @Test fun respectsPauseSelectedGestureAndEmptyOrSingleImageCollections() {
        configure(paused = true)
        assertFalse(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        configure(gesture = "twoFingerTap")
        assertFalse(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        assertTrue(store.advanceForGesture(store.rotationRevision, "twoFingerTap"))
        for (images in listOf("[]", "[\"sample:0\"]")) {
            context.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit().putString("wallpapers", images).commit()
            store.refreshActiveWallpapers()
            assertFalse(store.advanceForGesture(store.rotationRevision, "twoFingerTap"))
        }
    }

    @Test fun gestureUsesExistingShuffleAndAlbumSelection() {
        val album = store.createAlbum("Space")
        store.updateWallpaperAlbums("sample:0", setOf(album.id))
        store.updateWallpaperAlbums("sample:2", setOf(album.id))
        store.setActiveAlbums(setOf(album.id))
        store.commitIndex(0, "manual_select")
        store.shuffle = true
        configure()
        assertTrue(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        assertEquals("sample:2", store.wallpaperAt(store.index))
        assertTrue(store.advanceForGesture(store.rotationRevision, "doubleTap"))
        assertEquals("sample:0", store.wallpaperAt(store.index))
    }

    @Test fun modeAndGestureSurviveRecreationAndBackupWithoutLosingTimerPreference() {
        configure(gesture = "twoFingerTap", screen = "both")
        assertEquals("gesture", WakeWallStore(context).rotationMode)
        assertEquals("twoFingerTap", WakeWallStore(context).wallpaperGesture)
        assertEquals("both", WakeWallStore(context).wallpaperTapScreen)
        context.getSharedPreferences("wakewall", Context.MODE_PRIVATE).edit().putString("wallpapers", "[]").commit()
        store.refreshActiveWallpapers()
        val backup = ByteArrayOutputStream()
        store.writeBackup(backup)
        configure(mode = "screenOff")
        store.restoreBackup(backup.toByteArray().inputStream())
        assertEquals("gesture", store.rotationMode)
        assertEquals("twoFingerTap", store.state()["wallpaperGesture"])
        assertEquals("both", store.state()["wallpaperTapScreen"])
        assertEquals(300, store.rotationIntervalSeconds)
        configure(mode = "unexpected", gesture = "unexpected", screen = "unexpected")
        assertEquals("screenOff", store.rotationMode)
        assertEquals("doubleTap", store.wallpaperGesture)
        assertEquals("home", store.wallpaperTapScreen)
    }

    @Test fun screenPreferenceIsCheckedWhenClaimingTheRotation() {
        for (target in listOf("home", "lock", "both")) {
            configure(screen = target)
            for (screen in listOf("home", "lock")) {
                assertEquals(target == "both" || target == screen,
                    store.advanceForGesture(store.rotationRevision, "doubleTap", screen))
            }
            assertFalse(store.advanceForGesture(store.rotationRevision, "doubleTap", "invalid"))
        }
        val revision = store.rotationRevision
        configure(screen = "lock")
        assertFalse("Changing the target before a tap finishes must reject it",
            store.advanceForGesture(revision, "doubleTap", "home"))
        assertTrue(store.advanceForGesture(revision, "doubleTap", "lock"))
        assertFalse(store.advanceForGesture(revision, "doubleTap", "lock"))
    }
}
