package com.example.data.repository

import com.example.data.local.LocalPrefsStore
import com.example.data.model.ExamReminder
import com.example.data.model.StudySession
import com.example.data.model.UserProfile
import java.util.Locale

/**
 * Pure Kotlin sync & migration rules ensuring:
 * 1. Existing cloud profile data is NEVER overwritten by empty or local data.
 * 2. Initial local-to-cloud migration merges only genuinely missing exams/sessions deterministically.
 * 3. Multi-device deletions propagate cleanly (remote snapshot is authoritative except for
 *    explicitly pending unsynced local IDs).
 */
object CloudSyncPolicy {

  fun shouldSeedProfileFromLocal(
      cloudProfileExists: Boolean,
      localProfile: UserProfile?,
  ): Boolean {
    if (cloudProfileExists) return false
    return LocalPrefsStore.isMeaningfulProfile(localProfile)
  }

  fun examSignature(exam: ExamReminder): String {
    val title = exam.title.trim().lowercase(Locale.US)
    val subject = exam.subject.trim().lowercase(Locale.US)
    return "$title|$subject|${exam.examDateMillis}"
  }

  fun sessionSignature(session: StudySession): String {
    val subject = session.subject.trim().lowercase(Locale.US)
    val notes = session.notes.trim().lowercase(Locale.US)
    return "$subject|${session.durationMinutes}|${session.sessionDate}|$notes"
  }

  fun findMissingLocalExams(
      cloudExams: List<ExamReminder>,
      localExams: List<ExamReminder>,
  ): List<ExamReminder> {
    val cloudIds = cloudExams.map { it.id }.toSet()
    val cloudSigs = cloudExams.map(::examSignature).toSet()
    return localExams.filter { local ->
      local.id.isNotBlank() &&
          local.id !in cloudIds &&
          examSignature(local) !in cloudSigs
    }.distinctBy { examSignature(it) }
  }

  fun findMissingLocalSessions(
      cloudSessions: List<StudySession>,
      localSessions: List<StudySession>,
  ): List<StudySession> {
    val cloudIds = cloudSessions.map { it.id }.toSet()
    val cloudSigs = cloudSessions.map(::sessionSignature).toSet()
    return localSessions.filter { local ->
      local.id.isNotBlank() &&
          local.id !in cloudIds &&
          sessionSignature(local) !in cloudSigs
    }.distinctBy { sessionSignature(it) }
  }

  fun <T> mergeRemoteWithPendingLocal(
      remote: List<T>,
      local: List<T>,
      pendingIds: Set<String>,
      idSelector: (T) -> String,
  ): List<T> {
    val remoteIds = remote.map(idSelector).toSet()
    val pendingOnly = local.filter { item ->
      val id = idSelector(item)
      id in pendingIds && id !in remoteIds
    }
    return (remote + pendingOnly).distinctBy(idSelector)
  }

  fun safeDocId(rawId: String, prefix: String): String {
    val cleaned = rawId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").trim('_').take(100)
    return if (cleaned.isNotBlank()) cleaned else "${prefix}_${System.currentTimeMillis()}"
  }
}
