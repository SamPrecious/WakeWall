package com.sprecious.wakewall

import android.content.Context
import android.content.ContentResolver
import android.provider.DocumentsContract
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

// Owns WakeWall's durable state, image storage, previews, and backup format.
class WakeWallStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("wakewall", Context.MODE_PRIVATE)
    private val transactionStore = WakeWallTransactionStore(prefs)
    private val bootFrameStore by lazy { WakeWallBootFrameStore(appContext) }
    @Volatile
    private var activeWallpaperSnapshot: List<String>? = null
    private val fileStore by lazy {
        WakeWallFileStore(
            context = appContext,
            activeWallpapers = { wallpapers },
            pendingRemovals = { pendingRemovals().keys },
            pendingImports = transactionStore::pendingImports,
            clearPendingImports = transactionStore::clearImports,
            storageKey = ::storageKey,
            deleteMetadata = ::deleteMetadata,
        )
    }

    var paused: Boolean
        get() = prefs.getBoolean("paused", false)
        set(value) = prefs.edit().putBoolean("paused", value).apply()

    var shuffle: Boolean
        get() = prefs.getBoolean("shuffle", true)
        set(value) = prefs.edit().putBoolean("shuffle", value).apply()

    val rotationMode: String
        get() = normalizedRotationMode(prefs.getString("rotation_mode", null))

    val rotationIntervalSeconds: Int
        get() = prefs.getInt("rotation_interval_seconds", 3600).coerceIn(5, 86400)

    val wallpaperGesture: String
        get() = normalizedWallpaperGesture(prefs.getString("wallpaper_gesture", null))

    val wallpaperTapScreen: String
        get() = normalizedWallpaperTapScreen(prefs.getString("wallpaper_tap_screen", null))

    val rotationRevision: Int
        get() = prefs.getInt("change_count", 0)

    var fit: String
        get() = prefs.getString("fit", "cropToFill") ?: "cropToFill"
        set(value) = prefs.edit().putString("fit", value).apply()

    var wallpaperScrolling: Boolean
        get() = prefs.getBoolean("wallpaper_scrolling", false)
        set(value) = prefs.edit().putBoolean("wallpaper_scrolling", value).apply()

    var ultraHighResolutionMode: Boolean
        get() = prefs.getBoolean("ultra_high_resolution_mode", false)
        set(value) = prefs.edit().putBoolean("ultra_high_resolution_mode", value).apply()

    var photoSource: String
        get() = prefs.getString("photo_source", "askEveryTime") ?: "askEveryTime"
        set(value) = prefs.edit().putString("photo_source", value).apply()

    var themeMode: String
        get() = normalizedThemeMode(prefs.getString("theme_mode", null) ?: THEME_MODE_SYSTEM)
        set(value) = prefs.edit().putString("theme_mode", normalizedThemeMode(value)).apply()

    var askAlbumsAfterImport: Boolean
        get() = prefs.getBoolean("ask_albums_after_import", true)
        set(value) = prefs.edit().putBoolean("ask_albums_after_import", value).apply()

    val defaultImportAlbumIds: Set<String>
        get() = jsonArrayPreference("default_import_album_ids").toSet()

    var wallpaperSetupOffered: Boolean
        get() = prefs.getBoolean("wallpaper_setup_offered", false)
        set(value) = prefs.edit().putBoolean("wallpaper_setup_offered", value).apply()

    val wallpapers: List<String>
        get() {
            val saved = prefs.getString("wallpapers", null)
            if (saved == null) return emptyList()
            return runCatching {
                val array = JSONArray(saved)
                List(array.length()) { array.getString(it) }
            }.getOrDefault(emptyList())
        }

    val albums: List<WallpaperAlbum>
        get() = jsonArrayPreference("albums").mapNotNull { value ->
            runCatching {
                val item = JSONObject(value)
                WallpaperAlbum(item.getString("id"), item.getString("name"))
            }.getOrNull()
        }

    val activeAlbumIds: Set<String>
        get() {
            val allowed = albums.mapTo(mutableSetOf()) { it.id }
            return jsonArrayPreference("active_album_ids").filterTo(linkedSetOf()) { it in allowed }
        }

    val activeWallpapers: List<String>
        get() = activeWallpaperSnapshot ?: synchronized(this) {
            activeWallpaperSnapshot ?: buildActiveWallpapers().also { activeWallpaperSnapshot = it }
        }

    // Album filters are views over one wallpaper list, not separate folders.
    private fun buildActiveWallpapers(): List<String> {
        val selected = activeAlbumIds
        if (selected.isEmpty()) return wallpapers
        return wallpapers.filter { value ->
            val memberships = albumIds(value)
            memberships.any(selected::contains)
        }
    }

    @Synchronized fun refreshActiveWallpapers() {
        activeWallpaperSnapshot = null
    }

    val wallpaperCount: Int
        get() = activeWallpapers.size

    val index: Int
        get() {
            val count = wallpaperCount
            return if (count == 0) 0 else prefs.getInt("index", 0).mod(count)
        }

    fun wallpaperAt(index: Int): String? = activeWallpapers.getOrNull(index)

    fun createAlbum(name: String): WallpaperAlbum {
        val cleanName = name.trim().take(40)
        require(cleanName.isNotEmpty()) { "Give this album a name." }
        val album = WallpaperAlbum(UUID.randomUUID().toString(), cleanName)
        saveAlbums(albums + album)
        return album
    }

    fun renameAlbum(id: String, name: String) {
        val cleanName = name.trim().take(40)
        require(cleanName.isNotEmpty()) { "Give this album a name." }
        saveAlbums(albums.map { if (it.id == id) it.copy(name = cleanName) else it })
    }

    fun deleteAlbum(id: String, deleteExclusiveWallpapers: Boolean) {
        val activeBeforeDeletion = activeAlbumIds
        val currentValue = wallpaperAt(index)
        val memberships = wallpapers.associateWith(::albumIds)
        val otherAlbumIds = albums.mapTo(mutableSetOf()) { it.id } - id
        // Only delete photos that would belong to no remaining album.
        val deleted = if (deleteExclusiveWallpapers) {
            memberships.filterValues { ids ->
                id in ids && ids.none(otherAlbumIds::contains)
            }.keys
        } else {
            emptySet()
        }
        val retained = wallpapers.filterNot(deleted::contains)

        saveAlbums(albums.filterNot { it.id == id })
        saveWallpapers(retained)
        retained.forEach { value ->
            val updatedMemberships = memberships[value].orEmpty() - id
            if (updatedMemberships != memberships[value]) saveAlbumIds(value, updatedMemberships)
        }
        saveDefaultImportAlbumIds(defaultImportAlbumIds - id)
        prefs.edit()
            .putString("active_album_ids", JSONArray((activeBeforeDeletion - id).toList()).toString())
            .apply()
        refreshActiveWallpapers()
        val next = activeWallpapers.indexOf(currentValue).takeIf { it >= 0 } ?: 0
        prefs.edit().putInt("index", next).apply()

        deleted.forEach {
            cancelPendingRemoval(it)
            deleteRemovalFiles(it)
        }
    }

    fun setActiveAlbums(ids: Set<String>) {
        val allowed = albums.mapTo(mutableSetOf()) { it.id }
        val selected = ids.filterTo(linkedSetOf()) { it in allowed }
        val currentValue = wallpaperAt(index)
        prefs.edit()
            .putString("active_album_ids", JSONArray(selected.toList()).toString())
            .apply()
        refreshActiveWallpapers()
        val next = activeWallpapers.indexOf(currentValue).takeIf { it >= 0 } ?: 0
        prefs.edit().putInt("index", next).apply()
    }

    fun updateWallpaperAlbums(value: String, ids: Set<String>) {
        require(value in wallpapers) { "That wallpaper no longer exists." }
        val allowed = albums.mapTo(mutableSetOf()) { it.id }
        saveAlbumIds(value, ids.filterTo(linkedSetOf()) { it in allowed })
        val next = activeWallpapers.indexOf(value).takeIf { it >= 0 }
            ?: index.coerceAtMost((activeWallpapers.size - 1).coerceAtLeast(0))
        prefs.edit().putInt("index", next).apply()
    }

    fun updateImportAlbumPreference(ask: Boolean, ids: Set<String>) {
        askAlbumsAfterImport = ask
        saveDefaultImportAlbumIds(ids)
    }

    fun updateSettings(
        paused: Boolean,
        shuffle: Boolean,
        fit: String,
        themeMode: String,
        wallpaperScrolling: Boolean,
        ultraHighResolutionMode: Boolean,
        rotationMode: String = this.rotationMode,
        rotationIntervalSeconds: Int = this.rotationIntervalSeconds,
        wallpaperGesture: String = this.wallpaperGesture,
        wallpaperTapScreen: String = this.wallpaperTapScreen,
    ) = synchronized(ROTATION_LOCK) {
        val mode = normalizedRotationMode(rotationMode)
        val interval = rotationIntervalSeconds.coerceIn(5, 86400)
        val resetTimer = paused != this.paused || mode != this.rotationMode ||
            interval != this.rotationIntervalSeconds
        val editor = prefs.edit()
            .putBoolean("paused", paused)
            .putBoolean("shuffle", shuffle)
            .putString("fit", fit)
            .putString("theme_mode", normalizedThemeMode(themeMode))
            .putBoolean("wallpaper_scrolling", wallpaperScrolling)
            .putBoolean("ultra_high_resolution_mode", ultraHighResolutionMode)
            .putString("rotation_mode", mode)
            .putInt("rotation_interval_seconds", interval)
            .putString("wallpaper_gesture", normalizedWallpaperGesture(wallpaperGesture))
            .putString("wallpaper_tap_screen", normalizedWallpaperTapScreen(wallpaperTapScreen))
        if (resetTimer) editor.remove("next_rotation_at")
        editor.apply()
    }

    fun updatePhotoSource(source: String) {
        photoSource = source
    }

    fun addImages(uris: List<Uri>, onProgress: (Int) -> Unit = {}): ImportSummary {
        val updated = wallpapers.toMutableList()
        val failed = mutableListOf<FailedImport>()
        val imported = mutableListOf<String>()
        val enforceImportCaps = !ultraHighResolutionMode
        var retainedFallbackBytes = 0L
        uris.forEachIndexed { index, uri ->
            val outcome = importIntoAppStorage(uri, enforceImportCaps)
            outcome.value?.let { value ->
                // Commit each image immediately so a later crash does not hide earlier imports.
                updated.add(value)
                saveWallpapers(updated)
                commitImport(value)
                imported.add(value)
            } ?: outcome.failure?.let { failure ->
                // Keep automatic compatibility recovery without retaining an unbounded batch in RAM.
                if (retainedFallbackBytes + failure.bytes.size <= MAX_FALLBACK_BYTES) {
                    failed.add(failure)
                    retainedFallbackBytes += failure.bytes.size
                }
            }
            onProgress(index + 1)
        }
        prefs.edit().putInt("image_format_version", 1).apply()
        return ImportSummary(imported, uris.size - imported.size, failed)
    }

    // Stores clean JPEGs created by Flutter's independent fallback decoder.
    fun addNormalizedImages(images: List<NormalizedImport>): List<String> {
        val updated = wallpapers.toMutableList()
        val imported = mutableListOf<String>()
        images.forEach { image ->
            val destination = File(importStagingDirectory(), "${UUID.randomUUID()}.jpg")
            val saved = runCatching {
                destination.writeBytes(image.bytes)
                imageDimensions(destination) != null &&
                    (ultraHighResolutionMode || fitsNormalImportCaps(destination))
            }.getOrDefault(false)
            if (!saved) {
                destination.delete()
                return@forEach
            }
            val value = promoteImport(destination, ".jpg") ?: return@forEach
            prefs.edit().putString(nameKey(value), image.name).apply()
            updated.add(value)
            saveWallpapers(updated)
            commitImport(value)
            imported.add(value)
        }
        prefs.edit().putInt("image_format_version", 1).apply()
        return imported
    }

    fun removeWallpaper(index: Int): RemovedWallpaper? {
        val updated = wallpapers.toMutableList()
        val removed = wallpaperAt(index) ?: return null
        val globalIndex = updated.indexOf(removed)
        if (globalIndex !in updated.indices) return null
        val selected = wallpaperAt(this.index)
        updated.removeAt(globalIndex)
        recordPendingRemoval(removed)
        saveWallpapers(updated)
        val nextIndex = activeWallpapers.indexOf(selected).takeIf { it >= 0 }
            ?: index.coerceAtMost((activeWallpapers.size - 1).coerceAtLeast(0))
        prefs.edit().putInt("index", nextIndex).apply()
        return RemovedWallpaper(removed, globalIndex, selected == removed)
    }

    // Restores a recently removed wallpaper before its source file is deleted.
    fun restoreWallpaper(removed: RemovedWallpaper) {
        val updated = wallpapers.toMutableList()
        if (removed.value in updated) return
        if (removed.value.startsWith(LOCAL_PREFIX) && localFile(removed.value)?.isFile != true) return
        val position = removed.index.coerceIn(0, updated.size)
        updated.add(position, removed.value)
        saveWallpapers(updated)
        cancelPendingRemoval(removed.value)
        if (removed.wasSelected) {
            prefs.edit().putInt("index", activeWallpapers.indexOf(removed.value).coerceAtLeast(0)).apply()
        }
    }

    // Permanently deletes a removed wallpaper after the Undo window closes.
    fun finalizeRemoval(value: String) {
        transactionStore.locked {
            if (value in wallpapers) {
                cancelPendingRemoval(value)
                return@locked
            }
            deleteRemovalFiles(value)
            cancelPendingRemoval(value)
        }
    }

    // Deletes expired removals left behind when the app closed during the Undo window.
    fun cleanupExpiredRemovals() {
        transactionStore.locked {
            val now = System.currentTimeMillis()
            val active = wallpapers.toSet()
            val pending = pendingRemovals()
            var changed = false
            pending.entries.removeAll { (value, deadline) ->
                when {
                    value in active -> {
                        changed = true
                        true
                    }
                    deadline <= now -> {
                        deleteRemovalFiles(value)
                        changed = true
                        true
                    }
                    else -> false
                }
            }
            if (changed) savePendingRemovals(pending)
        }
    }

    private fun deleteRemovalFiles(value: String) {
        fileStore.deleteRemovalFiles(value)
    }

    // Removes private image files left behind by older interrupted deletions.
    fun cleanupOrphanedFiles() {
        transactionStore.locked {
            fileStore.cleanupOrphanedFiles()
        }
    }

    // Deletes imports that were interrupted before they entered the wallpaper list.
    fun cleanupIncompleteImports() {
        transactionStore.locked {
            fileStore.cleanupIncompleteImports()
        }
    }

    // Clears files WakeWall can safely recreate or no longer references.
    fun cleanStorage(): Long {
        return fileStore.cleanStorage(::cleanupExpiredRemovals)
    }

    private fun recordPendingRemoval(value: String) {
        transactionStore.recordRemoval(
            value,
            System.currentTimeMillis() + REMOVAL_UNDO_WINDOW_MS,
        )
    }

    private fun cancelPendingRemoval(value: String) {
        transactionStore.cancelRemoval(value)
    }

    private fun pendingRemovals(): MutableMap<String, Long> =
        transactionStore.pendingRemovals()

    private fun savePendingRemovals(pending: Map<String, Long>) {
        transactionStore.saveRemovals(pending)
    }

    private fun recordPendingImport(value: String) {
        transactionStore.recordImport(value)
    }

    private fun commitImport(value: String) {
        transactionStore.finishImport(value)
    }

    private fun cancelPendingImport(value: String) {
        transactionStore.finishImport(value)
    }

    fun moveWallpaper(oldIndex: Int, newIndex: Int) {
        val updated = wallpapers.toMutableList()
        val visible = activeWallpapers
        if (oldIndex !in visible.indices || newIndex !in visible.indices || oldIndex == newIndex) return
        val selected = wallpaperAt(index)
        val moving = visible[oldIndex]
        val target = visible[newIndex]
        updated.remove(moving)
        val targetIndex = updated.indexOf(target)
        updated.add(if (oldIndex < newIndex) targetIndex + 1 else targetIndex, moving)
        saveWallpapers(updated)
        prefs.edit().putInt("index", activeWallpapers.indexOf(selected).coerceAtLeast(0)).apply()
    }

    fun advance(trigger: String): Int = synchronized(ROTATION_LOCK) {
        val current = index
        val next = nextIndex(current, allowWhenPaused = trigger == "manual")
        commitIndex(next, trigger)
        next
    }

    // Chooses the next wallpaper using the selected order and pause setting.
    fun nextIndex(current: Int, allowWhenPaused: Boolean = false): Int {
        val count = wallpaperCount
        if (paused && !allowWhenPaused || count <= 1) return current
        return if (shuffle) {
            val seed = prefs.getInt("change_count", 0).toLong() shl 32 xor current.toLong()
            val offset = Random(seed).nextInt(count - 1) + 1
            (current + offset).mod(count)
        } else {
            (current + 1).mod(count)
        }
    }

    fun commitIndex(next: Int, trigger: String) = synchronized(ROTATION_LOCK) {
        if (rotationMode == "timer" && trigger.startsWith("manual")) {
            prefs.edit().putLong("next_rotation_at",
                System.currentTimeMillis() + rotationIntervalSeconds * 1000L).apply()
        }
        val current = index
        if (next == current || next !in activeWallpapers.indices) return@synchronized
        prefs.edit()
            .putInt("index", next)
            .putString("last_trigger", trigger)
            .putLong("last_change_at", System.currentTimeMillis())
            .putInt("change_count", prefs.getInt("change_count", 0) + 1)
            .apply()
    }

    // Advances once even when Android has created several wallpaper engines.
    fun advanceForScreenOff(expectedCurrent: Int): Int = synchronized(ROTATION_LOCK) {
        val current = index
        if (rotationMode != "screenOff" || current != expectedCurrent) return@synchronized current
        val next = nextIndex(current)
        if (next == current || next !in activeWallpapers.indices) return@synchronized current
        prefs.edit()
            .putInt("index", next)
            .putString("last_trigger", "screen_off")
            .putLong("last_change_at", System.currentTimeMillis())
            .putInt("change_count", prefs.getInt("change_count", 0) + 1)
            .apply()
        next
    }

    // A persisted deadline survives engine recreation; clock rollback starts a fresh interval.
    fun millisUntilTimedRotation(now: Long = System.currentTimeMillis()): Long? = synchronized(ROTATION_LOCK) {
        if (rotationMode != "timer" || paused || wallpaperCount < 2) return@synchronized null
        val interval = rotationIntervalSeconds * 1000L
        var deadline = prefs.getLong("next_rotation_at", 0L)
        if (deadline <= 0L || deadline - now > interval) {
            deadline = now + interval
            prefs.edit().putLong("next_rotation_at", deadline).apply()
        }
        (deadline - now).coerceAtLeast(0L)
    }

    // All engines claim the same deadline; missed intervals produce one change, never a burst.
    fun advanceIfTimerDue(now: Long = System.currentTimeMillis()): Boolean = synchronized(ROTATION_LOCK) {
        if (millisUntilTimedRotation(now) != 0L) return@synchronized false
        commitIndex(nextIndex(index), "timer")
        prefs.edit().putLong("next_rotation_at", now + rotationIntervalSeconds * 1000L).apply()
        true
    }

    // A gesture begun before another engine or manual selection advanced must not advance again.
    fun advanceForGesture(expectedRevision: Int, gesture: String, screen: String = "home"): Boolean = synchronized(ROTATION_LOCK) {
        if (rotationMode != "gesture" || paused || wallpaperCount < 2 ||
            wallpaperGesture != gesture || rotationRevision != expectedRevision) return@synchronized false
        if (screen != "home" && screen != "lock") return@synchronized false
        if (wallpaperTapScreen != "both" && wallpaperTapScreen != screen) return@synchronized false
        commitIndex(nextIndex(index), "gesture")
        true
    }

    private fun normalizedRotationMode(value: String?): String =
        value?.takeIf { it == "timer" || it == "gesture" } ?: "screenOff"

    private fun normalizedWallpaperGesture(value: String?): String =
        if (value == "twoFingerTap") "twoFingerTap" else "doubleTap"

    private fun normalizedWallpaperTapScreen(value: String?): String =
        value?.takeIf { it == "lock" || it == "both" } ?: "home"

    fun setCrop(
        index: Int,
        scale: Double,
        offsetX: Double,
        offsetY: Double,
        displayMode: String,
        fitBackgroundColor: Int,
        rotationQuarterTurns: Int = 0,
    ) {
        val value = wallpaperAt(index) ?: return
        fileStore.withPreviewLock(value) {
            // Rotation is baked into the private source; crop values stay simple afterward.
            check(rotateLocalSource(value, rotationQuarterTurns)) { "WakeWall could not rotate this photo." }
            val key = cropKey(value)
            prefs.edit()
                .putFloat("${key}_scale", scale.toFloat())
                .putFloat("${key}_x", offsetX.toFloat())
                .putFloat("${key}_y", offsetY.toFloat())
                .putString(displayModeKey(value), normalizedDisplayMode(displayMode))
                .putInt(fitBackgroundColorKey(value), fitBackgroundColor or 0xFF000000.toInt())
                .remove("${legacyCropKey(value)}_scale")
                .remove("${legacyCropKey(value)}_x")
                .remove("${legacyCropKey(value)}_y")
                .apply()
            deleteCachedPreviews(value)
        }
    }

    private fun rotateLocalSource(value: String, quarterTurns: Int): Boolean {
        val turns = quarterTurns.mod(4)
        if (turns == 0) return true
        val original = localFile(value) ?: return false
        val decoded = decodeNormalizedBitmap(original) ?: return false
        // Rewriting the same file keeps storage flat while previews are regenerated.
        val rotated = runCatching {
            Bitmap.createBitmap(
                decoded,
                0,
                0,
                decoded.width,
                decoded.height,
                Matrix().apply { postRotate(90f * turns) },
                true,
            )
        }.getOrNull()
        if (rotated == null) {
            decoded.recycle()
            return false
        }
        if (rotated !== decoded) decoded.recycle()

        val replacement = File(original.parentFile, "${UUID.randomUUID()}.jpg")
        if (!saveAsJpeg(rotated, replacement)) {
            replacement.delete()
            return false
        }
        val replaced = runCatching {
            // Both files share a directory, so POSIX rename replaces the source atomically.
            Os.rename(replacement.absolutePath, original.absolutePath)
            original.isFile && original.length() > 0
        }.getOrDefault(false)
        replacement.delete()
        return replaced
    }

    fun crop(index: Int): CropTransform {
        val value = wallpaperAt(index) ?: return CropTransform(1f, 0f, 0f)
        return crop(value)
    }

    private fun crop(value: String): CropTransform {
        val key = cropKey(value)
        val legacyKey = legacyCropKey(value)
        return CropTransform(
            scale = floatPreference("${key}_scale", "${legacyKey}_scale", 1f),
            offsetX = floatPreference("${key}_x", "${legacyKey}_x", 0f),
            offsetY = floatPreference("${key}_y", "${legacyKey}_y", 0f),
        )
    }

    fun displayMode(index: Int): String =
        wallpaperAt(index)?.let(::displayMode) ?: DISPLAY_MODE_FILL

    private fun displayMode(value: String): String =
        normalizedDisplayMode(
            prefs.getString(displayModeKey(value), null)
                ?: if (fit == "fitEntireImage") DISPLAY_MODE_FIT else DISPLAY_MODE_FILL,
        )

    private fun normalizedDisplayMode(value: String): String =
        value.takeIf { it in DISPLAY_MODES } ?: DISPLAY_MODE_FILL

    private fun normalizedThemeMode(value: String): String =
        value.takeIf { it in THEME_MODES } ?: THEME_MODE_SYSTEM

    fun fitBackgroundColor(index: Int): Int =
        wallpaperAt(index)?.let(::fitBackgroundColor) ?: DEFAULT_FIT_BACKGROUND_COLOR

    private fun fitBackgroundColor(value: String): Int =
        prefs.getInt(fitBackgroundColorKey(value), DEFAULT_FIT_BACKGROUND_COLOR)

    fun configuration(): Map<String, Any> {
        // Startup needs every thumbnail, but only the selected missing main preview is blocking.
        migrateExternalImages()
        val selectedIndex = index
        return state() + mapOf(
            "wallpapers" to activeWallpapers.mapIndexed { wallpaperIndex, value ->
                wallpaperMap(
                    index = wallpaperIndex,
                    value = value,
                    generateMissingMainPreview = wallpaperIndex == selectedIndex,
                    includeSourcePreview = false,
                )
            },
            "albums" to albums.map(WallpaperAlbum::asMap),
            "activeAlbumIds" to activeAlbumIds.toList(),
            "askAlbumsAfterImport" to askAlbumsAfterImport,
            "defaultImportAlbumIds" to defaultImportAlbumIds.toList(),
        )
    }

    fun state(): Map<String, Any> {
        // Lightweight state avoids preview bytes for frequent resume/settings refreshes.
        return mapOf(
            "index" to index,
            "wallpaperCount" to wallpaperCount,
            "paused" to paused,
            "shuffle" to shuffle,
            "rotationMode" to rotationMode,
            "rotationIntervalSeconds" to rotationIntervalSeconds,
            "wallpaperGesture" to wallpaperGesture,
            "wallpaperTapScreen" to wallpaperTapScreen,
            "fit" to fit,
            "wallpaperScrolling" to wallpaperScrolling,
            "ultraHighResolutionMode" to ultraHighResolutionMode,
            "photoSource" to photoSource,
            "themeMode" to themeMode,
            "albums" to albums.map(WallpaperAlbum::asMap),
            "activeAlbumIds" to activeAlbumIds.toList(),
            "askAlbumsAfterImport" to askAlbumsAfterImport,
            "defaultImportAlbumIds" to defaultImportAlbumIds.toList(),
        )
    }

    // Builds preview data only for newly added wallpapers.
    fun wallpaperMaps(values: List<String>): List<Map<String, Any>> {
        val saved = wallpapers
        return values.mapNotNull { value ->
            val index = activeWallpapers.indexOf(value)
            if (value in saved) {
                wallpaperMap(
                    index = index.coerceAtLeast(0),
                    value = value,
                    generateMissingMainPreview = true,
                    includeSourcePreview = false,
                )
            } else {
                null
            }
        }
    }

    fun wallpaperMapAt(index: Int): Map<String, Any>? =
        wallpaperAt(index)?.let {
            wallpaperMap(
                index = index,
                value = it,
                generateMissingMainPreview = true,
                includeSourcePreview = true,
            )
        }

    fun mainPreview(value: String): ByteArray? {
        if (value !in wallpapers || value.startsWith(SAMPLE_PREFIX)) return null
        return croppedPreview(value, MAIN_PREVIEW_WIDTH, 96, "main_crop_v3")
    }

    fun editorPreview(value: String): ByteArray? {
        if (value !in wallpapers || value.startsWith(SAMPLE_PREFIX)) return null
        return cachedSourcePreview(value)
    }

    // Rebuilds non-blocking main previews gradually after the home screen is available.
    fun prepareMainPreviews() {
        wallpapers.forEach { value ->
            if (!value.startsWith(SAMPLE_PREFIX)) {
                ensureCroppedPreviewFile(value, MAIN_PREVIEW_WIDTH, 96, "main_crop_v3")
            }
        }
    }

    // Writes the complete wallpaper collection and its settings into one portable file.
    fun writeBackup(output: java.io.OutputStream) {
        migrateExternalImages()
        val saved = wallpapers
        require(saved.size <= MAX_BACKUP_WALLPAPERS) {
            "This collection is too large to back up."
        }
        val manifestWallpapers = JSONArray()
        var archivedBytes = 0L
        ZipOutputStream(output.buffered()).use { zip ->
            saved.forEachIndexed { index, value ->
                val source = localFile(value)
                    ?: throw IllegalStateException("A wallpaper could not be read.")
                require(source.isFile && source.length() > 0) {
                    "A wallpaper could not be read."
                }
                require(source.length() <= MAX_BACKUP_IMAGE_BYTES) {
                    "A wallpaper is too large to back up."
                }
                archivedBytes += source.length()
                require(archivedBytes <= MAX_BACKUP_TOTAL_BYTES) {
                    "This collection is too large to back up."
                }
                val entryName = "images/$index.image"
                zip.putNextEntry(ZipEntry(entryName))
                source.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                manifestWallpapers.put(
                    JSONObject()
                        .put("file", entryName)
                        .put("name", displayName(value))
                        .put("crop", JSONObject(crop(value).asMap()))
                        .put("displayMode", displayMode(value))
                        .put("fitBackgroundColor", fitBackgroundColor(value).toLong() and 0xffffffffL)
                        .put("albumIds", JSONArray(albumIds(value).toList())),
                )
            }
            val manifest = JSONObject()
                .put("format", BACKUP_FORMAT)
                .put("version", 3)
                .put("index", index)
                .put("paused", paused)
                .put("shuffle", shuffle)
                .put("rotationMode", rotationMode)
                .put("rotationIntervalSeconds", rotationIntervalSeconds)
                .put("wallpaperGesture", wallpaperGesture)
                .put("wallpaperTapScreen", wallpaperTapScreen)
                .put("fit", fit)
                .put("wallpaperScrolling", wallpaperScrolling)
                .put("ultraHighResolutionMode", ultraHighResolutionMode)
                .put("photoSource", photoSource)
                .put("themeMode", themeMode)
                .put("albums", JSONArray(albums.map { JSONObject(it.asMap()) }))
                .put("activeAlbumIds", JSONArray(activeAlbumIds.toList()))
                .put("askAlbumsAfterImport", askAlbumsAfterImport)
                .put("defaultImportAlbumIds", JSONArray(defaultImportAlbumIds.toList()))
                .put("wallpapers", manifestWallpapers)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString().toByteArray())
            zip.closeEntry()
        }
    }

    // Validates a backup fully before replacing the current wallpaper collection.
    fun restoreBackup(input: InputStream) {
        // Restore is validated in a temp folder before replacing the live library.
        val restoreRoot = File(appContext.cacheDir, "restore_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            var manifestText: String? = null
            var extractedBytes = 0L
            ZipInputStream(input.buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        if (entry.name == "manifest.json") {
                            manifestText = readLimited(zip, MAX_BACKUP_MANIFEST_BYTES)
                                .toString(Charsets.UTF_8)
                        } else if (entry.name.matches(Regex("images/\\d+\\.(jpg|image)"))) {
                            val destination = File(restoreRoot, entry.name.substringAfterLast('/'))
                            val copied = destination.outputStream().use {
                                copyLimited(zip, it, MAX_BACKUP_IMAGE_BYTES)
                            }
                            extractedBytes += copied
                            require(extractedBytes <= MAX_BACKUP_TOTAL_BYTES) {
                                "This backup is too large to restore."
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            val manifest = JSONObject(manifestText ?: error("This is not a WakeWall backup."))
            require(manifest.optString("format") == BACKUP_FORMAT) { "This is not a WakeWall backup." }
            require(manifest.optInt("version") == 3) { "This backup version is not supported." }
            val restoredAlbums = manifest.getJSONArray("albums").let { values ->
                List(values.length()) { position ->
                    val item = values.getJSONObject(position)
                    WallpaperAlbum(item.getString("id"), item.getString("name"))
                }
            }
            val restoredAlbumIds = restoredAlbums.mapTo(mutableSetOf()) { it.id }
            val restoredActiveAlbums = manifest.getJSONArray("activeAlbumIds").let { values ->
                List(values.length()) { values.getString(it) }
                    .filterTo(linkedSetOf()) { it in restoredAlbumIds }
            }
            val restoredDefaultImportAlbums = manifest.getJSONArray("defaultImportAlbumIds").let { values ->
                List(values.length()) { values.getString(it) }
                    .filterTo(linkedSetOf()) { it in restoredAlbumIds }
            }
            val entries = manifest.getJSONArray("wallpapers")
            require(entries.length() <= MAX_BACKUP_WALLPAPERS) {
                "This backup contains too many wallpapers."
            }
            val restored = mutableListOf<RestoredWallpaper>()
            for (position in 0 until entries.length()) {
                val item = entries.getJSONObject(position)
                val source = File(restoreRoot, item.getString("file").substringAfterLast('/'))
                require(source.isFile && validateOriginal(source)) {
                    "A wallpaper in this backup is damaged."
                }
                val crop = item.optJSONObject("crop") ?: JSONObject()
                restored.add(
                    RestoredWallpaper(
                        source = source,
                        name = item.optString("name", "Photo"),
                        crop = CropTransform(
                            crop.optDouble("scale", 1.0).toFloat().coerceIn(1f, 4f),
                            crop.optDouble("offsetX", 0.0).toFloat().coerceIn(-4f, 4f),
                            crop.optDouble("offsetY", 0.0).toFloat().coerceIn(-4f, 4f),
                        ),
                        displayMode = normalizedDisplayMode(item.optString("displayMode", DISPLAY_MODE_FILL)),
                        fitBackgroundColor = item.optLong(
                            "fitBackgroundColor",
                            DEFAULT_FIT_BACKGROUND_COLOR.toLong() and 0xffffffffL,
                        ).toInt(),
                        albumIds = item.getJSONArray("albumIds").let { ids ->
                            List(ids.length()) { ids.getString(it) }
                                .filterTo(linkedSetOf()) { it in restoredAlbumIds }
                        },
                    ),
                )
            }

            val wallpaperDirectory = File(appContext.filesDir, "wallpapers").apply { mkdirs() }
            val createdFiles = mutableListOf<File>()
            val newValues = try {
                restored.map { restoredWallpaper ->
                    val destination = File(wallpaperDirectory, "${UUID.randomUUID()}.image")
                    createdFiles.add(destination)
                    restoredWallpaper.source.copyTo(destination)
                    "$LOCAL_PREFIX${destination.name}"
                }
            } catch (error: Exception) {
                createdFiles.forEach(File::delete)
                throw error
            }
            val oldValues = wallpapers
            val editor = prefs.edit()
                .putString("wallpapers", JSONArray(newValues).toString())
                .putInt("index", manifest.optInt("index", 0).coerceAtLeast(0))
                .putBoolean("paused", manifest.optBoolean("paused", false))
                .putBoolean("shuffle", manifest.optBoolean("shuffle", true))
                .putString("rotation_mode", normalizedRotationMode(manifest.optString("rotationMode")))
                .putInt("rotation_interval_seconds", manifest.optInt("rotationIntervalSeconds", 3600).coerceIn(5, 86400))
                .putString("wallpaper_gesture", normalizedWallpaperGesture(manifest.optString("wallpaperGesture")))
                .putString("wallpaper_tap_screen", normalizedWallpaperTapScreen(manifest.optString("wallpaperTapScreen")))
                .remove("next_rotation_at")
                .putString("fit", manifest.optString("fit", "cropToFill"))
                .putBoolean("wallpaper_scrolling", manifest.optBoolean("wallpaperScrolling", false))
                .putBoolean(
                    "ultra_high_resolution_mode",
                    manifest.optBoolean("ultraHighResolutionMode", false),
                )
                .putString("photo_source", manifest.optString("photoSource", "askEveryTime"))
                .putString("theme_mode", normalizedThemeMode(manifest.optString("themeMode", THEME_MODE_SYSTEM)))
                .putString("albums", JSONArray(restoredAlbums.map { JSONObject(it.asMap()) }).toString())
                .putString("active_album_ids", JSONArray(restoredActiveAlbums.toList()).toString())
                .putBoolean("ask_albums_after_import", manifest.optBoolean("askAlbumsAfterImport", true))
                .putString("default_import_album_ids", JSONArray(restoredDefaultImportAlbums.toList()).toString())
                .putInt("image_format_version", 1)
            oldValues.forEach { value ->
                editor
                    .remove(nameKey(value))
                    .remove(legacyNameKey(value))
                    .remove("${cropKey(value)}_scale")
                    .remove("${cropKey(value)}_x")
                    .remove("${cropKey(value)}_y")
                    .remove("${legacyCropKey(value)}_scale")
                    .remove("${legacyCropKey(value)}_x")
                    .remove("${legacyCropKey(value)}_y")
                    .remove(displayModeKey(value))
                    .remove(fitBackgroundColorKey(value))
                    .remove(albumKey(value))
            }
            newValues.zip(restored).forEach { (value, restoredWallpaper) ->
                editor
                    .putString(nameKey(value), restoredWallpaper.name)
                    .putFloat("${cropKey(value)}_scale", restoredWallpaper.crop.scale)
                    .putFloat("${cropKey(value)}_x", restoredWallpaper.crop.offsetX)
                    .putFloat("${cropKey(value)}_y", restoredWallpaper.crop.offsetY)
                    .putString(displayModeKey(value), restoredWallpaper.displayMode)
                    .putInt(fitBackgroundColorKey(value), restoredWallpaper.fitBackgroundColor)
                    .putString(albumKey(value), JSONArray(restoredWallpaper.albumIds.toList()).toString())
            }
            val committed = try {
                editor.commit()
            } catch (error: Exception) {
                createdFiles.forEach(File::delete)
                throw error
            }
            if (!committed) {
                createdFiles.forEach(File::delete)
                error("WakeWall could not save the restored backup.")
            }
            refreshActiveWallpapers()
            if (newValues.isEmpty()) bootFrameStore.clear()
            oldValues.forEach { value ->
                localFile(value)?.delete()
                deleteCachedPreviews(value)
            }
        } finally {
            restoreRoot.deleteRecursively()
        }
    }

    private fun saveWallpapers(wallpapers: List<String>) {
        prefs.edit().putString("wallpapers", JSONArray(wallpapers).toString()).apply()
        refreshActiveWallpapers()
        // No wallpapers means the Direct Boot emergency frame should disappear too.
        if (wallpapers.isEmpty()) bootFrameStore.clear()
    }

    private fun jsonArrayPreference(key: String): List<String> {
        val saved = prefs.getString(key, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(saved)
            List(array.length()) { array.getString(it) }
        }.getOrDefault(emptyList())
    }

    private fun saveAlbums(values: List<WallpaperAlbum>) {
        prefs.edit().putString(
            "albums",
            JSONArray(values.map { JSONObject(it.asMap()) }).toString(),
        ).apply()
    }

    private fun saveDefaultImportAlbumIds(ids: Set<String>) {
        val allowed = albums.mapTo(mutableSetOf()) { it.id }
        prefs.edit().putString(
            "default_import_album_ids",
            JSONArray(ids.filter { it in allowed }).toString(),
        ).apply()
    }

    private fun albumIds(value: String): Set<String> =
        jsonArrayPreference(albumKey(value)).toSet()

    private fun saveAlbumIds(value: String, ids: Set<String>) {
        prefs.edit().putString(albumKey(value), JSONArray(ids.toList()).toString()).apply()
        refreshActiveWallpapers()
    }

    // Moves older picker-based entries into the same reliable private storage.
    private fun migrateExternalImages() {
        // Older builds stored provider URIs; modern WakeWall keeps private copies.
        val saved = wallpapers
        if (prefs.getInt("image_format_version", 0) >= 1 &&
            saved.all { it.startsWith(LOCAL_PREFIX) }
        ) {
            return
        }
        var changed = false
        val imported = mutableListOf<String>()
        val migrated = saved.mapNotNull { value ->
            if (value.startsWith(SAMPLE_PREFIX)) {
                changed = true
                null
            } else if (value.startsWith(LOCAL_PREFIX) && prefs.getInt("image_format_version", 0) < 1) {
                normalizeLocalImage(value)?.also { changed = true } ?: value
            } else if (value.startsWith(LOCAL_PREFIX)) {
                value
            } else {
                importIntoAppStorage(Uri.parse(value), enforceImportCaps = false).value?.also {
                    changed = true
                    imported.add(it)
                } ?: value
            }
        }
        if (changed) {
            saveWallpapers(migrated)
            imported.forEach(::commitImport)
        }
        prefs.edit().putInt("image_format_version", 1).apply()
    }

    private fun cropKey(index: Int): String =
        wallpaperAt(index)?.let(::cropKey) ?: "crop_index_$index"

    private fun cropKey(value: String): String = "crop_${storageKey(value)}"

    private fun legacyCropKey(index: Int): String =
        wallpaperAt(index)?.let(::legacyCropKey) ?: "crop_$index"

    private fun legacyCropKey(value: String): String = "crop_${value.hashCode()}"

    private fun nameKey(value: String): String = "name_${storageKey(value)}"
    private fun albumKey(value: String): String = "albums_${storageKey(value)}"
    private fun displayModeKey(value: String): String = "display_mode_${storageKey(value)}"
    private fun fitBackgroundColorKey(value: String): String = "fit_background_${storageKey(value)}"

    private fun legacyNameKey(value: String): String = "name_${value.hashCode()}"

    private fun storageKey(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        val hex = "0123456789abcdef"
        return buildString(64) {
            digest.forEach { byte ->
                val unsigned = byte.toInt() and 0xff
                append(hex[unsigned ushr 4])
                append(hex[unsigned and 0xf])
            }
        }
    }

    private fun floatPreference(key: String, legacyKey: String, default: Float): Float =
        if (prefs.contains(key)) prefs.getFloat(key, default) else prefs.getFloat(legacyKey, default)

    private fun deleteMetadata(value: String) {
        prefs.edit()
            .remove(nameKey(value))
            .remove(legacyNameKey(value))
            .remove("${cropKey(value)}_scale")
            .remove("${cropKey(value)}_x")
            .remove("${cropKey(value)}_y")
            .remove("${legacyCropKey(value)}_scale")
            .remove("${legacyCropKey(value)}_x")
            .remove("${legacyCropKey(value)}_y")
            .remove(displayModeKey(value))
            .remove(fitBackgroundColorKey(value))
            .remove(albumKey(value))
            .apply()
    }

    // Creates the small preview Flutter displays without passing the full photo.
    private fun wallpaperMap(
        index: Int,
        value: String,
        generateMissingMainPreview: Boolean,
        includeSourcePreview: Boolean,
    ): Map<String, Any> {
        // This is the only native-to-Flutter shape for a wallpaper row.
        val result = mutableMapOf<String, Any>(
            "crop" to crop(value).asMap(),
            "displayMode" to displayMode(value),
            "fitBackgroundColor" to (fitBackgroundColor(value).toLong() and 0xffffffffL),
            "albumIds" to albumIds(value).toList(),
        )
        if (value.startsWith(SAMPLE_PREFIX)) {
            result["sampleIndex"] = value.removePrefix(SAMPLE_PREFIX).toIntOrNull() ?: 0
            return result
        }

        result["uri"] = value
        result["name"] = displayName(value)
        imageDimensions(value)?.let { (width, height) ->
            result["imageWidth"] = width
            result["imageHeight"] = height
        }
        val mainPreview = cachedCroppedPreview(value, "main_crop_v3")
            ?: if (generateMissingMainPreview) {
                croppedPreview(value, MAIN_PREVIEW_WIDTH, 96, "main_crop_v3")
            } else {
                null
            }
        mainPreview?.let {
            result["mainPreview"] = it
        }
        croppedPreview(value, SMALL_PREVIEW_WIDTH, 84, "small_crop_v2")?.let {
            result["thumbnail"] = it
        }
        if (includeSourcePreview) {
            cachedSourcePreview(value)?.let { result["preview"] = it }
        }
        return result
    }

    private fun cachedCroppedPreview(value: String, suffix: String): ByteArray? {
        val file = File(
            File(appContext.cacheDir, "wallpaper_previews"),
            "${storageKey(value)}_$suffix.jpg",
        )
        if (!file.isFile || file.length() <= 0) return null
        return runCatching { file.readBytes() }.getOrElse {
            file.delete()
            null
        }
    }

    private fun displayName(value: String): String {
        if (value.startsWith(LOCAL_PREFIX)) {
            return prefs.getString(nameKey(value), null)
                ?: prefs.getString(legacyNameKey(value), "Photo")
                ?: "Photo"
        }
        val uri = Uri.parse(value)
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull() ?: "Photo"
    }

    // Creates a full-aspect preview without permanently cropping away content.
    private fun fullAspectPreview(value: String, maxEdge: Float): Bitmap? {
        val file = localFile(value)
        return runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && file != null -> {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                        val scale = (maxEdge / max(info.size.width, info.size.height).toFloat())
                            .coerceAtMost(1f)
                        decoder.setTargetSize(
                            max(1, (info.size.width * scale).roundToInt()),
                            max(1, (info.size.height * scale).roundToInt()),
                        )
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }

                file != null -> decodeWithBitmapFactory(file, maxEdge)
                else -> openImage(value)?.use(BitmapFactory::decodeStream)
            }
        }.getOrNull()
    }

    // Keeps a full-aspect source preview available for the crop editor.
    private fun cachedSourcePreview(value: String): ByteArray? = fileStore.withPreviewLock(value) {
        val directory = File(appContext.cacheDir, "wallpaper_previews").apply { mkdirs() }
        val file = File(directory, "${storageKey(value)}_source.jpg")
        if (file.isFile && file.length() > 0) return@withPreviewLock runCatching { file.readBytes() }.getOrNull()
        file.delete()
        val bitmap = fullAspectPreview(value, SOURCE_PREVIEW_EDGE) ?: return@withPreviewLock null
        try {
            if (writeBitmapCache(bitmap, file, 94)) {
                runCatching { file.readBytes() }.getOrNull()
            } else {
                null
            }
        } finally {
            bitmap.recycle()
        }
    }

    // Saves a screen-shaped crop snapshot so Flutter can display it immediately.
    private fun croppedPreview(
        value: String,
        targetWidth: Int,
        quality: Int,
        suffix: String,
    ): ByteArray? {
        val file = ensureCroppedPreviewFile(value, targetWidth, quality, suffix) ?: return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    // Creates a finished phone-sized render so the live wallpaper can switch without decoding the original.
    private fun ensureWallpaperRenderFile(value: String, scrolling: Boolean): File? {
        val metrics = appContext.resources.displayMetrics
        val screenWidth = min(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val targetWidth = if (scrolling) {
            (screenWidth * SCROLLING_WIDTH_MULTIPLIER).roundToInt()
        } else {
            screenWidth
        }
        val file = ensureCroppedPreviewFile(
            value,
            targetWidth,
            100,
            if (scrolling) SCROLLING_RENDER_SUFFIX else WALLPAPER_RENDER_SUFFIX,
            targetHeight = if (scrolling) {
                max(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
            } else {
                null
            },
            scrollingViewportWidth = screenWidth.takeIf { scrolling },
        )
        if (scrolling && file != null) {
            val directory = file.parentFile
            LEGACY_SCROLLING_RENDER_SUFFIXES.forEach { suffix ->
                File(directory, "${storageKey(value)}_$suffix.jpg").delete()
                File(directory, "${value.hashCode()}_$suffix.jpg").delete()
            }
        }
        return file
    }

    fun wallpaperRenderFile(index: Int, scrolling: Boolean): File? {
        val value = wallpaperAt(index)?.takeUnless { it.startsWith(SAMPLE_PREFIX) } ?: return null
        val directory = File(appContext.cacheDir, "wallpaper_previews")
        val suffix = if (scrolling) SCROLLING_RENDER_SUFFIX else WALLPAPER_RENDER_SUFFIX
        val file = File(directory, "${storageKey(value)}_$suffix.jpg")
        val resolved = file.takeIf { it.isFile && it.length() > 0 }
            ?: ensureWallpaperRenderFile(value, scrolling)
        if (index == this.index) bootFrameStore.saveFrom(resolved)
        return resolved
    }

    // Builds wide renders before enabling scrolling so swipes never wait for image decoding.
    fun prepareScrollingRenders() {
        wallpapers.forEach { value ->
            if (!value.startsWith(SAMPLE_PREFIX)) ensureWallpaperRenderFile(value, scrolling = true)
        }
    }

    private fun ensureCroppedPreviewFile(
        value: String,
        targetWidth: Int,
        quality: Int,
        suffix: String,
        targetHeight: Int? = null,
        scrollingViewportWidth: Int? = null,
    ): File? {
        val directory = File(appContext.cacheDir, "wallpaper_previews").apply { mkdirs() }
        val file = File(directory, "${storageKey(value)}_$suffix.jpg")
        return fileStore.withPreviewLock(value) {
            ensureCroppedPreviewFileLocked(
                value = value,
                targetWidth = targetWidth,
                quality = quality,
                file = file,
                targetHeight = targetHeight,
                scrollingViewportWidth = scrollingViewportWidth,
            )
        }
    }

    // Several Android engines may request the same missing render at once.
    private fun ensureCroppedPreviewFileLocked(
        value: String,
        targetWidth: Int,
        quality: Int,
        file: File,
        targetHeight: Int?,
        scrollingViewportWidth: Int?,
    ): File? {
        if (file.isFile && file.length() > 0) return file
        file.delete()

        // A single renderer builds thumbnails, main previews, and live wallpaper frames.
        val metrics = appContext.resources.displayMetrics
        val screenWidth = min(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val screenHeight = max(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val outputHeight = targetHeight
            ?: max(1, (targetWidth * screenHeight.toFloat() / screenWidth).roundToInt())
        val crop = crop(value)
        val displayMode = displayMode(value)
        val source = fullAspectPreview(
            value,
            (max(targetWidth, outputHeight) * crop.scale.coerceIn(1f, 4f))
                .coerceAtMost(MAX_IMAGE_EDGE),
        ) ?: return null
        var snapshot: Bitmap? = null
        return try {
            val rendered = Bitmap.createBitmap(targetWidth, outputHeight, Bitmap.Config.ARGB_8888)
            snapshot = rendered
            val canvas = Canvas(rendered)
            canvas.drawColor(
                if (displayMode == DISPLAY_MODE_FIT) fitBackgroundColor(value)
                else DEFAULT_FIT_BACKGROUND_COLOR,
            )

            val width = targetWidth.toFloat()
            val height = outputHeight.toFloat()
            val foregroundViewportWidth = scrollingViewportWidth
                ?.takeIf { displayMode != DISPLAY_MODE_FILL }
                ?.toFloat()
                ?: width
            val scale = if (displayMode == DISPLAY_MODE_FILL) {
                max(width / source.width, height / source.height)
            } else {
                min(foregroundViewportWidth / source.width, height / source.height)
            }
            val drawnWidth = source.width * scale
            val drawnHeight = source.height * scale
            if (displayMode == DISPLAY_MODE_BLUR) {
                WakeWallBlurRenderer.draw(canvas, source, width, height)
            }
            val maxOffsetX = max(
                0f,
                (drawnWidth * crop.scale - foregroundViewportWidth) / (2f * foregroundViewportWidth),
            )
            val maxOffsetY = max(0f, (drawnHeight * crop.scale - height) / (2f * height))
            canvas.save()
            canvas.translate(
                width / 2f +
                    crop.offsetX.coerceIn(-maxOffsetX, maxOffsetX) * foregroundViewportWidth,
                height / 2f + crop.offsetY.coerceIn(-maxOffsetY, maxOffsetY) * height,
            )
            canvas.scale(crop.scale, crop.scale)
            canvas.translate(-width / 2f, -height / 2f)
            canvas.drawBitmap(
                source,
                null,
                android.graphics.RectF(
                    (width - drawnWidth) / 2f,
                    (height - drawnHeight) / 2f,
                    (width + drawnWidth) / 2f,
                    (height + drawnHeight) / 2f,
                ),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG),
            )
            canvas.restore()
            file.takeIf { writeBitmapCache(rendered, file, quality) }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            snapshot?.recycle()
            source.recycle()
        }
    }

    // Publishes complete cache files so process death cannot leave a partial preview in use.
    private fun writeBitmapCache(bitmap: Bitmap, destination: File, quality: Int): Boolean {
        val temporary = File(destination.parentFile, "${destination.name}.tmp")
        return try {
            val compressed = temporary.outputStream().buffered().use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)
            }
            compressed && temporary.length() > 0 &&
                (temporary.renameTo(destination) || destination.run { isFile && length() > 0 })
        } catch (_: Exception) {
            false
        } finally {
            temporary.delete()
            if (destination.length() <= 0) destination.delete()
        }
    }

    private fun deleteCachedPreviews(value: String) {
        fileStore.deleteCachedPreviews(value)
    }

    private fun imageDimensions(value: String): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return runCatching {
            openImage(value)?.use { BitmapFactory.decodeStream(it, null, options) }
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth to options.outHeight
            } else {
                null
            }
        }.getOrNull()
    }

    // Reports the dimensions of the already-oriented preview shown by Flutter.
    private fun imageDimensions(bytes: ByteArray): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return if (options.outWidth > 0 && options.outHeight > 0) {
            options.outWidth to options.outHeight
        } else {
            null
        }
    }

    // Keeps readable originals and only re-encodes unusual provider results as a fallback.
    private fun importIntoAppStorage(uri: Uri, enforceImportCaps: Boolean): ImportOutcome {
        val name = displayName(uri.toString())
        val originalDestination = File(importStagingDirectory(), "${UUID.randomUUID()}.image")
        val original = copyReadableOriginal(uri, originalDestination, enforceImportCaps)
        if (original.saved) {
            val value = promoteImport(originalDestination, ".image") ?: return ImportOutcome()
            prefs.edit()
                .putString(nameKey(value), name)
                .putString("last_import_diagnostics", "$name: ${original.diagnostics}")
                .apply()
            return ImportOutcome(value = value)
        }

        val fallbackDestination = File(importStagingDirectory(), "${UUID.randomUUID()}.jpg")
        val fallbackMaxEdge = if (enforceImportCaps) NORMAL_IMPORT_MAX_IMAGE_EDGE else Float.MAX_VALUE
        val normalized = try {
            normalizeImage(
                uri,
                fallbackDestination,
                fallbackMaxEdge,
                enforceImportCaps,
                originalDestination.takeIf { original.readyForNormalization },
            )
        } finally {
            originalDestination.delete()
        }
        prefs.edit()
            .putString(
                "last_import_diagnostics",
                "$name: ${original.diagnostics}, ${normalized.diagnostics}",
            )
            .apply()
        if (!normalized.saved) {
            fallbackDestination.delete()
            return ImportOutcome(
                failure = normalized.fallbackBytes?.let { FailedImport(name, it, normalized.diagnostics) },
            )
        }
        val value = promoteImport(fallbackDestination, ".jpg") ?: return ImportOutcome()
        prefs.edit().putString(nameKey(value), name).apply()
        return ImportOutcome(value = value)
    }

    // Atomically moves a completed staged image into the real wallpaper collection.
    private fun promoteImport(staged: File, extension: String): String? {
        val directory = File(appContext.filesDir, "wallpapers").apply { mkdirs() }
        val destination = File(directory, "${UUID.randomUUID()}$extension")
        val value = "$LOCAL_PREFIX${destination.name}"
        recordPendingImport(value)
        if (staged.renameTo(destination)) return value
        cancelPendingImport(value)
        staged.delete()
        return null
    }

    // Copies original bytes; Ultra mode trusts readable files instead of re-saving them.
    private fun copyReadableOriginal(
        uri: Uri,
        destination: File,
        enforceImportCaps: Boolean,
    ): PreserveResult {
        val source = File.createTempFile(
            "wakewall_original_",
            ".image",
            importStagingDirectory(),
        )
        val diagnostics = mutableListOf<String>()
        return try {
            val accessRoutes = mutableListOf<Pair<String, (File) -> Boolean>>(
                "original_descriptor" to { copyFromOriginalFileDescriptor(uri, it) },
                "file_descriptor" to { copyFromFileDescriptor(uri, it) },
                "asset_descriptor" to { copyFromAssetDescriptor(uri, it) },
                "input_stream" to { copyFromInputStream(uri, it) },
            )
            val mediaUri = equivalentMediaStoreUri(uri)
            if (mediaUri != null && mediaUri != uri) {
                accessRoutes += listOf<Pair<String, (File) -> Boolean>>(
                    "media_original_descriptor" to { copyFromOriginalFileDescriptor(mediaUri, it) },
                    "media_file_descriptor" to { copyFromFileDescriptor(mediaUri, it) },
                    "media_asset_descriptor" to { copyFromAssetDescriptor(mediaUri, it) },
                    "media_input_stream" to { copyFromInputStream(mediaUri, it) },
                )
            }

            for ((label, copy) in accessRoutes) {
                source.delete()
                val copied = copy(source)
                diagnostics.add("$label:${if (copied) source.length() else "unavailable"}")
                if (!copied || source.length() <= 0) continue
                val dimensions = imageDimensions(source)
                val capFailure = if (enforceImportCaps) {
                    normalImportCapFailure(source, dimensions)
                } else {
                    null
                }
                if (capFailure != null) {
                    diagnostics.add("$label:$capFailure")
                    // Reuse this complete provider copy instead of reading a huge file again.
                    if (dimensions != null && moveImportSource(source, destination)) {
                        diagnostics.add("$label:staged_for_normalization")
                        return PreserveResult(
                            saved = false,
                            diagnostics = diagnostics.joinToString(", "),
                            readyForNormalization = true,
                        )
                    }
                    continue
                }
                if (canPreserveOriginal(source, enforceImportCaps) &&
                    moveImportSource(source, destination)
                ) {
                    diagnostics.add(
                        "$label:${if (enforceImportCaps) "preserved" else "preserved_ultra"}",
                    )
                    return PreserveResult(true, diagnostics.joinToString(", "))
                }
                diagnostics.add("$label:invalid")
            }
            PreserveResult(false, diagnostics.joinToString(", "))
        } finally {
            source.delete()
        }
    }

    private fun moveImportSource(source: File, destination: File): Boolean = runCatching {
        // Prefer rename so huge originals are not copied twice during import.
        destination.delete()
        if (!source.renameTo(destination)) {
            source.copyTo(destination, overwrite = true)
        }
        destination.isFile && destination.length() > 0
    }.getOrDefault(false)

    // Fully decodes a bounded version before trusting copied provider bytes.
    private fun validateOriginal(source: File): Boolean {
        val dimensions = imageDimensions(source) ?: return false
        val decoded = decodeNormalizedBitmap(source, VALIDATION_IMAGE_EDGE) ?: return false
        val usable = isUsableBitmap(decoded, dimensions)
        decoded.recycle()
        return usable
    }

    private fun canPreserveOriginal(source: File, enforceImportCaps: Boolean): Boolean {
        if (!enforceImportCaps) return true
        if (imageDimensions(source) == null) return false
        return validateOriginal(source)
    }

    private fun fitsNormalImportCaps(source: File): Boolean =
        normalImportCapFailure(source) == null

    private fun normalImportCapFailure(
        source: File,
        dimensions: Pair<Int, Int>? = imageDimensions(source),
    ): String? {
        if (source.length() > NORMAL_IMPORT_MAX_IMAGE_BYTES) return "too_large"
        dimensions ?: return null
        return if (max(dimensions.first, dimensions.second).toFloat() > NORMAL_IMPORT_MAX_IMAGE_EDGE) {
            "too_many_pixels"
        } else {
            null
        }
    }

    // Tries every automatic provider access route before giving up on a selection.
    private fun normalizeImage(
        uri: Uri,
        destination: File,
        maxEdge: Float,
        enforceImportCaps: Boolean,
        initialSource: File? = null,
    ): NormalizeResult {
        val source = File.createTempFile(
            "wakewall_import_",
            ".image",
            importStagingDirectory(),
        )
        val diagnostics = mutableListOf<String>()
        var fallbackBytes: ByteArray? = null
        var expectedSize: Pair<Int, Int>? = null
        return try {
            if (initialSource?.isFile == true && initialSource.length() > 0) {
                diagnostics.add("staged_cap_source:${initialSource.length()}")
                if (initialSource.length() <= MAX_FALLBACK_BYTES) {
                    fallbackBytes = runCatching { initialSource.readBytes() }.getOrNull()
                }
                val dimensions = imageDimensions(initialSource)
                expectedSize = dimensions
                val decoded = takeUsableBitmap(
                    decodeNormalizedBitmap(initialSource, maxEdge),
                    dimensions,
                )
                if (decoded != null && saveNormalizedImport(decoded, destination, enforceImportCaps)) {
                    diagnostics.add("staged_cap_source:decoded")
                    return NormalizeResult(true, fallbackBytes, diagnostics.joinToString(", "))
                }
                diagnostics.add("staged_cap_source:decode_failed")
            }

            val accessRoutes = listOf<Pair<String, (File) -> Boolean>>(
                "original_descriptor" to { copyFromOriginalFileDescriptor(uri, it) },
                "file_descriptor" to { copyFromFileDescriptor(uri, it) },
                "asset_descriptor" to { copyFromAssetDescriptor(uri, it) },
                "input_stream" to { copyFromInputStream(uri, it) },
            )
            accessRoutes.forEach { (label, copy) ->
                source.delete()
                val copied = copy(source)
                diagnostics.add("$label:${if (copied) source.length() else "unavailable"}")
                if (!copied || source.length() <= 0) return@forEach
                if (source.length() <= MAX_FALLBACK_BYTES &&
                    source.length() > (fallbackBytes?.size ?: 0)
                ) {
                    fallbackBytes = runCatching { source.readBytes() }.getOrNull()
                }
                val dimensions = imageDimensions(source)
                if (expectedSize == null) expectedSize = dimensions
                val decoded = takeUsableBitmap(
                    decodeNormalizedBitmap(source, maxEdge),
                    dimensions ?: expectedSize,
                )
                if (decoded != null && saveNormalizedImport(decoded, destination, enforceImportCaps)) {
                    diagnostics.add("$label:decoded")
                    return NormalizeResult(true, fallbackBytes, diagnostics.joinToString(", "))
                }
                diagnostics.add("$label:decode_failed")
            }

            val mediaUri = equivalentMediaStoreUri(uri)
            if (mediaUri != null && mediaUri != uri) {
                val localRoutes = listOf<Pair<String, (File) -> Boolean>>(
                    "media_original_descriptor" to { copyFromOriginalFileDescriptor(mediaUri, it) },
                    "media_file_descriptor" to { copyFromFileDescriptor(mediaUri, it) },
                    "media_asset_descriptor" to { copyFromAssetDescriptor(mediaUri, it) },
                    "media_input_stream" to { copyFromInputStream(mediaUri, it) },
                )
                localRoutes.forEach { (label, copy) ->
                    source.delete()
                    val copied = copy(source)
                    diagnostics.add("$label:${if (copied) source.length() else "unavailable"}")
                    if (!copied || source.length() <= 0) return@forEach
                    if (source.length() <= MAX_FALLBACK_BYTES &&
                        source.length() > (fallbackBytes?.size ?: 0)
                    ) {
                        fallbackBytes = runCatching { source.readBytes() }.getOrNull()
                    }
                    val dimensions = imageDimensions(source)
                    if (expectedSize == null) expectedSize = dimensions
                    val decoded = takeUsableBitmap(
                        decodeNormalizedBitmap(source, maxEdge),
                        dimensions ?: expectedSize,
                    )
                    if (decoded != null && saveNormalizedImport(decoded, destination, enforceImportCaps)) {
                        diagnostics.add("$label:decoded")
                        return NormalizeResult(true, fallbackBytes, diagnostics.joinToString(", "))
                    }
                    diagnostics.add("$label:decode_failed")
                }
            } else {
                diagnostics.add("media_equivalent:unavailable")
            }

            val transformed = loadProviderTransformedImage(uri, expectedSize, maxEdge)
            if (transformed != null && saveNormalizedImport(transformed, destination, enforceImportCaps)) {
                diagnostics.add("provider_transformed:decoded")
                return NormalizeResult(true, fallbackBytes, diagnostics.joinToString(", "))
            }
            diagnostics.add("provider_transformed:failed")

            val rendered = loadProviderRenderedImage(uri, expectedSize, maxEdge)
            if (rendered != null && saveNormalizedImport(rendered, destination, enforceImportCaps)) {
                diagnostics.add("provider_thumbnail:decoded")
                return NormalizeResult(true, fallbackBytes, diagnostics.joinToString(", "))
            }
            diagnostics.add("provider_thumbnail:failed")
            NormalizeResult(false, fallbackBytes, diagnostics.joinToString(", "))
        } finally {
            source.delete()
        }
    }

    private fun copyFromFileDescriptor(uri: Uri, destination: File): Boolean = runCatching {
        appContext.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { input ->
                destination.outputStream().use(input::copyTo)
            }
        } != null
    }.getOrDefault(false)

    private fun copyFromOriginalFileDescriptor(uri: Uri, destination: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return runCatching {
            appContext.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                MediaStore.getOriginalMediaFormatFileDescriptor(appContext, descriptor).use { original ->
                    FileInputStream(original.fileDescriptor).use { input ->
                        destination.outputStream().use(input::copyTo)
                    }
                }
            } != null
        }.getOrDefault(false)
    }

    private fun equivalentMediaStoreUri(uri: Uri): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            !DocumentsContract.isDocumentUri(appContext, uri)
        ) {
            return null
        }
        return runCatching { MediaStore.getMediaUri(appContext, uri) }.getOrNull()
    }

    private fun copyFromAssetDescriptor(uri: Uri, destination: File): Boolean = runCatching {
        appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            descriptor.createInputStream().use { input ->
                destination.outputStream().use(input::copyTo)
            }
        } != null
    }.getOrDefault(false)

    private fun copyFromInputStream(uri: Uri, destination: File): Boolean = runCatching {
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            destination.outputStream().use(input::copyTo)
        } != null
    }.getOrDefault(false)

    // Uses Android's strict decoder so incomplete pixel data is never saved.
    private fun decodeNormalizedBitmap(
        source: File,
        maxEdge: Float = MAX_IMAGE_EDGE,
    ): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
                    val scale = (maxEdge / max(info.size.width, info.size.height).toFloat())
                        .coerceAtMost(1f)
                    decoder.setTargetSize(
                        max(1, (info.size.width * scale).roundToInt()),
                        max(1, (info.size.height * scale).roundToInt()),
                    )
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull()
        } else {
            decodeWithBitmapFactory(source, maxEdge)
        }
    }

    // Asks the photo provider for a complete rendered image instead of raw bytes.
    private fun loadProviderTransformedImage(
        uri: Uri,
        expectedSize: Pair<Int, Int>?,
        maxEdge: Float,
    ): Bitmap? {
        return providerRenderSizes(expectedSize, maxEdge).firstNotNullOfOrNull { size ->
            val rendered = File.createTempFile(
                "wakewall_rendered_",
                ".image",
                importStagingDirectory(),
            )
            try {
                val options = Bundle().apply {
                    putParcelable(ContentResolver.EXTRA_SIZE, Point(size.width, size.height))
                }
                val copied = runCatching {
                    appContext.contentResolver
                        .openTypedAssetFileDescriptor(uri, "image/*", options)
                        ?.use { descriptor ->
                            descriptor.createInputStream().use { input ->
                                rendered.outputStream().use(input::copyTo)
                            }
                        } != null
                }.getOrDefault(false)
                if (!copied) return@firstNotNullOfOrNull null
                takeUsableBitmap(decodeNormalizedBitmap(rendered, maxEdge), expectedSize)
            } finally {
                rendered.delete()
            }
        }
    }

    // Lets the selected photo provider render cloud-backed or unusual images.
    private fun loadProviderRenderedImage(
        uri: Uri,
        expectedSize: Pair<Int, Int>?,
        maxEdge: Float,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return providerRenderSizes(expectedSize, maxEdge).firstNotNullOfOrNull { size ->
            runCatching {
                appContext.contentResolver.loadThumbnail(uri, size, null)
            }.getOrNull().let { takeUsableBitmap(it, expectedSize) }
        }
    }

    // Requests provider previews at the photo's own shape instead of a huge square.
    private fun providerRenderSizes(expectedSize: Pair<Int, Int>?, maxEdge: Float): List<Size> {
        val (width, height) = expectedSize ?: return listOf(Size(1440, 1440), Size(720, 720))
        return listOf(maxEdge, 2048f, 1024f)
            .map { edge ->
                val scale = (edge / max(width, height).toFloat()).coerceAtMost(1f)
                Size(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
            }
            .distinct()
    }

    // Rejects empty or wrongly shaped provider results before they reach storage.
    private fun isUsableBitmap(bitmap: Bitmap, expectedSize: Pair<Int, Int>?): Boolean {
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        val (expectedWidth, expectedHeight) = expectedSize ?: return true
        val expectedRatio = expectedWidth.toDouble() / expectedHeight
        val actualRatio = bitmap.width.toDouble() / bitmap.height
        return abs(actualRatio - expectedRatio) / expectedRatio < .08 ||
            abs(actualRatio - 1 / expectedRatio) / (1 / expectedRatio) < .08
    }

    private fun takeUsableBitmap(bitmap: Bitmap?, expectedSize: Pair<Int, Int>?): Bitmap? {
        if (bitmap == null || isUsableBitmap(bitmap, expectedSize)) return bitmap
        bitmap.recycle()
        return null
    }

    private fun imageDimensions(file: File): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        return if (options.outWidth > 0 && options.outHeight > 0) {
            options.outWidth to options.outHeight
        } else {
            null
        }
    }

    // Supports older Android versions that do not provide ImageDecoder.
    private fun decodeWithBitmapFactory(source: File, maxEdge: Float): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (max(bounds.outWidth, bounds.outHeight) / sampleSize > maxEdge * 2) {
            sampleSize *= 2
        }
        return runCatching {
            BitmapFactory.decodeFile(
                source.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }.getOrNull()
    }

    private fun normalizeLocalImage(value: String): String? {
        val original = localFile(value) ?: return null
        val name = displayName(value)
        val savedCrop = crop(value)
        val savedDisplayMode = displayMode(value)
        val savedFitBackgroundColor = fitBackgroundColor(value)
        val savedAlbums = albumIds(value)
        val replacement = File(original.parentFile, "${UUID.randomUUID()}.jpg")
        val decoded = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(original)) { decoder, info, _ ->
                    val scale = (MAX_IMAGE_EDGE / max(info.size.width, info.size.height).toFloat())
                        .coerceAtMost(1f)
                    decoder.setTargetSize(
                        max(1, (info.size.width * scale).roundToInt()),
                        max(1, (info.size.height * scale).roundToInt()),
                    )
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                BitmapFactory.decodeFile(original.absolutePath)
            }
        }.getOrNull() ?: return null
        if (!saveAsJpeg(decoded, replacement)) {
            replacement.delete()
            return null
        }
        original.delete()
        val replacementValue = "$LOCAL_PREFIX${replacement.name}"
        prefs.edit()
            .putString(nameKey(replacementValue), name)
            .putFloat("${cropKey(replacementValue)}_scale", savedCrop.scale)
            .putFloat("${cropKey(replacementValue)}_x", savedCrop.offsetX)
            .putFloat("${cropKey(replacementValue)}_y", savedCrop.offsetY)
            .putString(displayModeKey(replacementValue), savedDisplayMode)
            .putInt(fitBackgroundColorKey(replacementValue), savedFitBackgroundColor)
            .putString(albumKey(replacementValue), JSONArray(savedAlbums.toList()).toString())
            .apply()
        deleteMetadata(value)
        deleteCachedPreviews(value)
        return replacementValue
    }

    private fun readLimited(input: InputStream, limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        copyLimited(input, output, limit)
        return output.toByteArray()
    }

    private fun copyLimited(input: InputStream, output: java.io.OutputStream, limit: Long): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var copied = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return copied
            copied += count
            require(copied <= limit) { "This backup contains a file that is too large." }
            output.write(buffer, 0, count)
        }
    }

    private fun saveAsJpeg(decoded: Bitmap, destination: File): Boolean {
        var flattened: Bitmap? = null
        var saved = false
        try {
            val output = if (decoded.hasAlpha()) {
                Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888).also {
                    flattened = it
                    Canvas(it).apply {
                        drawColor(Color.BLACK)
                        drawBitmap(decoded, 0f, 0f, null)
                    }
                }
            } else {
                decoded
            }
            saved = destination.outputStream().buffered().use {
                output.compress(Bitmap.CompressFormat.JPEG, 98, it)
            } && destination.length() > 0
        } catch (_: Exception) {
            saved = false
        } catch (_: OutOfMemoryError) {
            saved = false
        } finally {
            flattened?.recycle()
            decoded.recycle()
            if (!saved) destination.delete()
        }
        return saved
    }

    private fun saveNormalizedImport(
        decoded: Bitmap,
        destination: File,
        enforceImportCaps: Boolean,
    ): Boolean {
        val saved = saveAsJpeg(decoded, destination)
        if (!saved) return false
        if (enforceImportCaps && destination.length() > NORMAL_IMPORT_MAX_IMAGE_BYTES) {
            destination.delete()
            return false
        }
        return true
    }

    fun localFile(value: String): File? {
        return fileStore.localFile(value)
    }

    fun openImage(value: String): InputStream? {
        return fileStore.openImage(value)
    }

    private fun importStagingDirectory(): File =
        fileStore.importStagingDirectory()

    companion object {
        // Screen-off coordination must never wait for file cleanup or import transactions.
        private val ROTATION_LOCK = Any()
        private const val MAX_IMAGE_EDGE = 6144f
        private const val VALIDATION_IMAGE_EDGE = 2048f
        private const val SMALL_PREVIEW_WIDTH = 180
        // Matches the physical width of the large Flutter card on high-density phones.
        private const val MAIN_PREVIEW_WIDTH = 1080
        private const val SOURCE_PREVIEW_EDGE = 1920f
        private const val WALLPAPER_RENDER_SUFFIX = "wallpaper_crop_v1"
        private val LEGACY_SCROLLING_RENDER_SUFFIXES =
            setOf("wallpaper_scroll_v1", "wallpaper_scroll_v2")
        private const val SCROLLING_RENDER_SUFFIX = "wallpaper_scroll_v3"
        const val SCROLLING_WIDTH_MULTIPLIER = 1.5f
        private const val SAMPLE_PREFIX = "sample:"
        private const val LOCAL_PREFIX = "local:"
        // Keep the original format ID so pre-release backups remain restorable.
        private const val BACKUP_FORMAT = "com.zambl.wakewall.backup"
        private const val MAX_BACKUP_WALLPAPERS = 1000
        private const val MAX_BACKUP_MANIFEST_BYTES = 1024L * 1024
        private const val MAX_BACKUP_IMAGE_BYTES = 1024L * 1024 * 1024
        private const val MAX_BACKUP_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
        private const val MAX_FALLBACK_BYTES = 64L * 1024 * 1024
        private const val NORMAL_IMPORT_MAX_IMAGE_EDGE = 8192f
        private const val NORMAL_IMPORT_MAX_IMAGE_BYTES = 200L * 1024 * 1024
        private const val DISPLAY_MODE_FILL = "fill"
        private const val DISPLAY_MODE_FIT = "fit"
        private const val DISPLAY_MODE_BLUR = "blur"
        private const val DEFAULT_FIT_BACKGROUND_COLOR = 0xFF202124.toInt()
        private val DISPLAY_MODES = setOf(DISPLAY_MODE_FILL, DISPLAY_MODE_FIT, DISPLAY_MODE_BLUR)
        private const val THEME_MODE_SYSTEM = "system"
        private val THEME_MODES = setOf(THEME_MODE_SYSTEM, "light", "dark", "midnight")
        const val REMOVAL_UNDO_WINDOW_MS = 3_000L
    }
}

data class RestoredWallpaper(
    val source: File,
    val name: String,
    val crop: CropTransform,
    val displayMode: String,
    val fitBackgroundColor: Int,
    val albumIds: Set<String>,
)

data class WallpaperAlbum(val id: String, val name: String) {
    fun asMap(): Map<String, String> = mapOf("id" to id, "name" to name)
}

data class RemovedWallpaper(
    val value: String,
    val index: Int,
    val wasSelected: Boolean,
) {
    fun asMap(): Map<String, Any> = mapOf(
        "value" to value,
        "index" to index,
        "wasSelected" to wasSelected,
    )
}

data class CropTransform(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
) {
    fun asMap(): Map<String, Float> = mapOf(
        "scale" to scale,
        "offsetX" to offsetX,
        "offsetY" to offsetY,
    )
}

data class ImportSummary(
    val importedValues: List<String>,
    val failed: Int,
    val failedImports: List<FailedImport>,
) {
    val imported: Int get() = importedValues.size
}

data class FailedImport(
    val name: String,
    val bytes: ByteArray,
    val diagnostics: String,
)

data class NormalizedImport(
    val name: String,
    val bytes: ByteArray,
)

data class ImportOutcome(
    val value: String? = null,
    val failure: FailedImport? = null,
)

data class NormalizeResult(
    val saved: Boolean,
    val fallbackBytes: ByteArray?,
    val diagnostics: String,
)

data class PreserveResult(
    val saved: Boolean,
    val diagnostics: String,
    val readyForNormalization: Boolean = false,
)
