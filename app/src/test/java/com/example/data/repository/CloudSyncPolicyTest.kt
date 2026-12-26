package com.example.data.repository

import com.example.data.model.ExamReminder
import com.example.data.model.StudySession
import com.example.data.model.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudSyncPolicyTest {

  @Test
  fun shouldSeedProfileFromLocal_neverOverwritesExistingCloudProfile() {
    val localWithProgress =
        UserProfile(
            userId = "local_email_123",
            displayName = "Aarav",
            firstName = "Aarav",
            totalXp = 1200L,
            weeklyXp = 450L,
        )
    assertFalse(
        CloudSyncPolicy.shouldSeedProfileFromLocal(
            cloudProfileExists = true,
            localProfile = localWithProgress,
        )
    )
  }

  @Test
  fun shouldSeedProfileFromLocal_skipsEmptyDefaultLocalProfile() {
    val emptyDefault = UserProfile(userId = "guest_local_scholar", displayName = "Scholar")
    assertFalse(
        CloudSyncPolicy.shouldSeedProfileFromLocal(
            cloudProfileExists = false,
            localProfile = emptyDefault,
        )
    )
  }

  @Test
  fun shouldSeedProfileFromLocal_migratesMeaningfulLocalDataToNewCloudAccount() {
    val meaningful =
        UserProfile(
            userId = "local_email_123",
            displayName = "Priya",
            firstName = "Priya",
            totalXp = 500L,
        )
    assertTrue(
        CloudSyncPolicy.shouldSeedProfileFromLocal(
            cloudProfileExists = false,
            localProfile = meaningful,
        )
    )
  }

  @Test
  fun findMissingLocalExams_deduplicatesByIdAndSignature() {
    val cloud =
        listOf(
            ExamReminder(id = "cloud_1", title = "Physics Ch 1", subject = "Physics", examDateMillis = 1000L),
            ExamReminder(id = "exam_2", title = "Maths Mock", subject = "Mathematics", examDateMillis = 2000L),
        )
    val local =
        listOf(
            // Same signature as cloud_1 -> skip
            ExamReminder(id = "local_dup_1", title = "  physics ch 1 ", subject = "physics", examDateMillis = 1000L),
            // Same ID as exam_2 -> skip
            ExamReminder(id = "exam_2", title = "Maths Mock", subject = "Mathematics", examDateMillis = 2000L),
            // Truly new -> include once
            ExamReminder(id = "local_new_1", title = "Chemistry Test", subject = "Chemistry", examDateMillis = 3000L),
            ExamReminder(id = "local_new_2", title = "Chemistry Test", subject = "Chemistry", examDateMillis = 3000L),
        )
    val missing = CloudSyncPolicy.findMissingLocalExams(cloud, local)
    assertEquals(1, missing.size)
    assertEquals("Chemistry Test", missing.first().title)
  }

  @Test
  fun findMissingLocalSessions_deduplicatesCorrectly() {
    val cloud =
        listOf(
            StudySession(id = "s1", subject = "Physics", durationMinutes = 45L, sessionDate = "2026-12-20", notes = "Optics")
        )
    val local =
        listOf(
            StudySession(id = "l1", subject = "physics", durationMinutes = 45L, sessionDate = "2026-12-20", notes = "optics"),
            StudySession(id = "l2", subject = "Biology", durationMinutes = 30L, sessionDate = "2026-12-21", notes = "Cells"),
        )
    val missing = CloudSyncPolicy.findMissingLocalSessions(cloud, local)
    assertEquals(1, missing.size)
    assertEquals("Biology", missing.first().subject)
  }

  @Test
  fun mergeRemoteWithPendingLocal_respectsCloudDeletionsWhileKeepingPendingUploads() {
    val remote =
        listOf(
            ExamReminder(id = "cloud_kept", title = "Kept", subject = "Math", examDateMillis = 1L)
        )
    val local =
        listOf(
            ExamReminder(id = "cloud_kept", title = "Kept", subject = "Math", examDateMillis = 1L),
            ExamReminder(id = "cloud_deleted_on_device_b", title = "Deleted", subject = "Math", examDateMillis = 2L),
            ExamReminder(id = "offline_pending_1", title = "Offline Task", subject = "Physics", examDateMillis = 3L),
        )
    val merged =
        CloudSyncPolicy.mergeRemoteWithPendingLocal(
            remote = remote,
            local = local,
            pendingIds = setOf("offline_pending_1"),
            idSelector = { it.id },
        )
    assertEquals(setOf("cloud_kept", "offline_pending_1"), merged.map { it.id }.toSet())
  }
}
