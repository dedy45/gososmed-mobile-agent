package com.gososmed.agent

import com.gososmed.agent.privileged.PrivilegedShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaStagerTest {

    @Test
    fun `isStagedFilename matches all canonical prefixes and trashed or pending variants`() {
        val stagedNames = listOf(
            "gosmed_abc123.mp4",
            "gosmed_abc123 (1).mp4",
            "gosmed_abc123 (5).mp4",
            "gososmed_xyz.mp4",
            "reel_01.mp4",
            "staged_01.mp4",
            "post_01.mp4",
            "POST_UPPER.jpg",
            ".trashed-1700000-gosmed_abc.mp4",
            ".trashed-1700000-gososmed_xyz (2).mp4",
            ".pending-1700000-staged_99.mp4",
            ".gosmed_hidden.mp4",
            "/sdcard/DCIM/Camera/gosmed_path.mp4",
        )
        for (name in stagedNames) {
            assertTrue("Expected staged match for '$name'", MediaStager.isStagedFilename(name))
        }
    }

    @Test
    fun `isStagedFilename never matches personal user media`() {
        val personalNames = listOf(
            "VID_20261206_120000.mp4",
            "IMG_0001.jpg",
            "Screenrecorder-2026.mp4",
            "showreel_2025.mp4",
            "my_post_holiday.jpg",
            "WhatsApp Video 2026.mp4",
            ".nomedia",
            "",
        )
        for (name in personalNames) {
            assertFalse("Must NOT match personal file '$name'", MediaStager.isStagedFilename(name))
        }
    }

    @Test
    fun `buildCleanupResult is strictly fail-closed when remainingFiles is non-empty`() {
        val failed = MediaStager.buildCleanupResult(
            deletedVideos = 0,
            deletedImages = 0,
            deletedPhysicalFiles = 0,
            remainingFiles = listOf("/sdcard/DCIM/Camera/gosmed_abc.mp4", "/sdcard/DCIM/Camera/gosmed_abc (1).mp4"),
            shellAvailable = false,
            shellError = "",
            errors = listOf("mediastore_video_delete_failed: SecurityException"),
        )

        assertFalse("ok must be false when files remain", failed.getBoolean("ok"))
        assertEquals(2, failed.getInt("remaining_count"))
        assertEquals(2, failed.getJSONArray("remaining_files").length())
        assertEquals("/sdcard/DCIM/Camera/gosmed_abc.mp4", failed.getJSONArray("remaining_files").getString(0))
        assertFalse(failed.getBoolean("shell_available"))
        assertTrue("error must be populated on fail-closed result", failed.optString("error").isNotBlank())
        assertTrue(failed.getString("error").contains("2 file masih tersisa"))
    }

    @Test
    fun `buildCleanupResult returns ok true only when remainingFiles is empty`() {
        val clean = MediaStager.buildCleanupResult(
            deletedVideos = 3,
            deletedImages = 0,
            deletedPhysicalFiles = 3,
            remainingFiles = emptyList(),
            shellAvailable = true,
            shellError = "",
            errors = emptyList(),
        )

        assertTrue("ok must be true when zero files remain", clean.getBoolean("ok"))
        assertEquals(0, clean.getInt("remaining_count"))
        assertEquals(0, clean.getJSONArray("remaining_files").length())
        assertTrue(clean.getBoolean("shell_available"))
        assertEquals("", clean.getString("shell_error"))
        assertFalse("error field must be absent when clean", clean.has("error"))
    }

    @Test
    fun `decideStagingAction reuses identical existing entry and purges numbered duplicates`() {
        val exact = MediaStager.ExistingMediaEntry(
            id = 10L,
            uri = "content://media/external/video/media/10",
            displayName = "gosmed_video.mp4",
            size = 1024L,
            isPending = false,
        )
        val dup1 = MediaStager.ExistingMediaEntry(
            id = 11L,
            uri = "content://media/external/video/media/11",
            displayName = "gosmed_video (1).mp4",
            size = 1024L,
            isPending = false,
        )
        val unrelated = MediaStager.ExistingMediaEntry(
            id = 12L,
            uri = "content://media/external/video/media/12",
            displayName = "VID_20261206.mp4",
            size = 1024L,
            isPending = false,
        )

        val plan = MediaStager.decideStagingAction(
            candidates = listOf(exact, dup1, unrelated),
            targetFilename = "gosmed_video.mp4",
            totalBytes = 1024L,
            expectedSha256 = "abc123",
            matchesContentHash = { it.id == 10L },
        )

        assertTrue("Identical existing entry should be reused", plan is MediaStager.StagingPlan.Reuse)
        val reuse = plan as MediaStager.StagingPlan.Reuse
        assertEquals(10L, reuse.keep.id)
        assertEquals(listOf(11L), reuse.deleteEntries.map { it.id })
    }

    @Test
    fun `decideStagingAction deletes stale same-name or pending entries before inserting fresh`() {
        val staleSize = MediaStager.ExistingMediaEntry(
            id = 20L,
            uri = "content://media/external/video/media/20",
            displayName = "gosmed_video.mp4",
            size = 512L,
            isPending = false,
        )
        val pendingDup = MediaStager.ExistingMediaEntry(
            id = 21L,
            uri = "content://media/external/video/media/21",
            displayName = "gosmed_video (1).mp4",
            size = 1024L,
            isPending = true,
        )

        val plan = MediaStager.decideStagingAction(
            candidates = listOf(staleSize, pendingDup),
            targetFilename = "gosmed_video.mp4",
            totalBytes = 1024L,
            expectedSha256 = "abc123",
            matchesContentHash = { true },
        )

        assertTrue("Stale size mismatch must insert fresh after deleting old rows", plan is MediaStager.StagingPlan.InsertFresh)
        val fresh = plan as MediaStager.StagingPlan.InsertFresh
        assertEquals(listOf(20L, 21L), fresh.deleteEntries.map { it.id })
    }

    @Test
    fun `shell cleanup and list commands pass PrivilegedShell firewall`() {
        val cleanupCmd = MediaStager.buildShellCleanupCommand()
        val listCmd = MediaStager.buildShellListCommand()

        assertNull("Cleanup command must not be blocked", PrivilegedShell.validateCommand(cleanupCmd))
        assertNull("List command must not be blocked", PrivilegedShell.validateCommand(listCmd))
        assertTrue(cleanupCmd.contains("/sdcard/DCIM/GoSosmed"))
        assertTrue(cleanupCmd.contains("gososmed_*"))
        assertTrue(cleanupCmd.contains("post_*"))
    }

    @Test
    fun `normalizeStoragePath unifies storage emulated 0 with sdcard`() {
        assertEquals(
            "/sdcard/DCIM/Camera/gosmed_1.mp4",
            MediaStager.normalizeStoragePath("/storage/emulated/0/DCIM/Camera/gosmed_1.mp4"),
        )
        assertEquals(
            "/sdcard/DCIM/Camera/gosmed_1.mp4",
            MediaStager.normalizeStoragePath("/sdcard/DCIM/Camera/gosmed_1.mp4"),
        )
    }

    @Test
    fun `duplicateVariantLikePattern and sanitizeFilename handle edge cases safely`() {
        assertEquals("gosmed_abc (%).mp4", MediaStager.duplicateVariantLikePattern("gosmed_abc.mp4"))
        assertEquals("gosmed_abc (%)", MediaStager.duplicateVariantLikePattern("gosmed_abc"))
        assertTrue(MediaStager.isDuplicateVariant("gosmed_abc (1).mp4", "gosmed_abc.mp4"))
        assertTrue(MediaStager.isDuplicateVariant("gosmed_abc (12).mp4", "gosmed_abc.mp4"))
        assertFalse(MediaStager.isDuplicateVariant("gosmed_abc.mp4", "gosmed_abc.mp4"))
        assertEquals("safe.mp4", MediaStager.sanitizeFilename("../../safe.mp4"))
    }
}
