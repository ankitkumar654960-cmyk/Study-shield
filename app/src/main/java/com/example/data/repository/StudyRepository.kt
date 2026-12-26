package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.R
import com.example.data.firebase.OperationType
import com.example.data.firebase.handleFirestoreError
import com.example.data.local.LocalPrefsStore
import com.example.data.model.ExamReminder
import com.example.data.model.LeaderboardEntry
import com.example.data.model.StudySession
import com.example.data.model.UserProfile
import com.example.data.model.UserSecurityPii
import com.example.util.StudyUrlUtils
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot.ServerTimestampBehavior
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

class StudyRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
    private val prefsStore: LocalPrefsStore? = null,
) {
  constructor(
      context: Context
  ) : this(
      db =
          FirebaseFirestore.getInstance(
              context.applicationContext.getString(R.string.firestore_database_id)
          ),
      auth = Firebase.auth,
      prefsStore = LocalPrefsStore(context.applicationContext),
  )

  private fun isLocalOnlyUser(userId: String): Boolean {
    return userId == LocalPrefsStore.GUEST_UID
  }

  private fun requireUserId(explicitUserId: String? = null): String {
    if (!explicitUserId.isNullOrBlank()) return explicitUserId
    return auth.currentUser?.uid ?: LocalPrefsStore.GUEST_UID
  }

  private fun profileFlow(userId: String): MutableStateFlow<UserProfile> =
      userProfiles.getOrPut(userId) {
        MutableStateFlow(
            UserProfile(
                userId = userId,
                displayName = "Scholar",
                firstName = "",
                lastName = "",
                dateOfBirth = "2008-05-15",
                studentClass = "JEE Aspirant",
                avatarPreset = "owl",
                weeklyGoalMinutes = 600L,
                pomodoroFocusMinutes = 25L,
                pomodoroBreakMinutes = 5L,
                streakDays = 1L,
            )
        )
      }

  private fun examsFlow(userId: String): MutableStateFlow<List<ExamReminder>> =
      userExams.getOrPut(userId) { MutableStateFlow(emptyList()) }

  private fun sessionsFlow(userId: String): MutableStateFlow<List<StudySession>> =
      userSessions.getOrPut(userId) { MutableStateFlow(emptyList()) }

  private fun piiFlow(userId: String): MutableStateFlow<UserSecurityPii> =
      userPii.getOrPut(userId) { MutableStateFlow(UserSecurityPii(userId = userId)) }

  private fun pendingExamIdsFlow(userId: String): MutableStateFlow<Set<String>> =
      pendingExamIds.getOrPut(userId) { MutableStateFlow(emptySet()) }

  private fun pendingSessionIdsFlow(userId: String): MutableStateFlow<Set<String>> =
      pendingSessionIds.getOrPut(userId) { MutableStateFlow(emptySet()) }

  private suspend fun ensureHydrated(userId: String, fallbackEmail: String = "") {
    val store = prefsStore ?: return
    if (hydratedUsers.contains(userId)) return
    hydrateMutex.withLock {
      if (hydratedUsers.contains(userId)) return
      store.loadLocalProfile(userId)?.let { profileFlow(userId).value = it }
      val savedExams = store.loadLocalExams(userId)
      if (savedExams.isNotEmpty()) {
        examsFlow(userId).update { current ->
          (savedExams + current).distinctBy { it.id }.sortedBy { it.examDateMillis }
        }
      }
      val savedSessions = store.loadLocalSessions(userId)
      if (savedSessions.isNotEmpty()) {
        sessionsFlow(userId).update { current ->
          (savedSessions + current).distinctBy { it.id }
        }
      }
      pendingExamIdsFlow(userId).value = store.loadPendingSyncExamIds(userId)
      pendingSessionIdsFlow(userId).value = store.loadPendingSyncSessionIds(userId)
      piiFlow(userId).value = store.loadLocalSecurityPii(userId, fallbackEmail)
      hydratedUsers.add(userId)
    }
  }

  private fun unwrapAndLog(error: Throwable, op: OperationType, path: String, uid: String): Nothing {
    val firestoreError =
        generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
    if (firestoreError == null && error is CancellationException) throw error
    val exceptionToLog = firestoreError ?: (error as? Exception)
    val currentUid = auth.currentUser?.uid ?: LocalPrefsStore.GUEST_UID
    if (exceptionToLog != null && currentUid == uid) {
      handleFirestoreError(exceptionToLog, op, path)
    }
    throw error
  }

  fun observeUserProfile(userId: String): Flow<UserProfile?> = flow {
    ensureHydrated(userId)
    if (isLocalOnlyUser(userId)) {
      emitAll(profileFlow(userId))
      return@flow
    }
    val path = "users/$userId"
    emitAll(
        db.collection("users")
            .document(userId)
            .snapshots()
            .map { snapshot ->
              if (snapshot.exists()) {
                val remote = snapshot.toObject(UserProfile::class.java, ServerTimestampBehavior.ESTIMATE)
                if (remote != null) {
                  profileFlow(userId).value = remote
                  prefsStore?.saveLocalProfile(userId, remote)
                }
                remote
              } else {
                null
              }
            }
            .catch { error ->
              val firestoreError =
                  generateSequence(error) { it.cause }
                      .filterIsInstance<FirebaseFirestoreException>()
                      .firstOrNull()
              if (firestoreError == null && error is CancellationException) throw error
              (firestoreError ?: (error as? Exception))?.let {
                handleFirestoreError(it, OperationType.GET, path)
              }
              emit(profileFlow(userId).value)
            }
    )
  }

  fun observeSecurityPii(userId: String): Flow<UserSecurityPii?> = flow {
    ensureHydrated(userId)
    if (isLocalOnlyUser(userId)) {
      emitAll(piiFlow(userId))
      return@flow
    }
    val path = "users/$userId/private/security"
    emitAll(
        db.collection("users")
            .document(userId)
            .collection("private")
            .document("security")
            .snapshots()
            .map { snapshot ->
              if (snapshot.exists()) {
                val remote =
                    snapshot.toObject(UserSecurityPii::class.java, ServerTimestampBehavior.ESTIMATE)
                if (remote != null) {
                  piiFlow(userId).value = remote
                  prefsStore?.saveLocalSecurityPii(userId, remote)
                }
                remote
              } else {
                null
              }
            }
            .catch { error ->
              val firestoreError =
                  generateSequence(error) { it.cause }
                      .filterIsInstance<FirebaseFirestoreException>()
                      .firstOrNull()
              if (firestoreError == null && error is CancellationException) throw error
              (firestoreError ?: (error as? Exception))?.let {
                handleFirestoreError(it, OperationType.GET, path)
              }
              emit(piiFlow(userId).value)
            }
    )
  }

  fun observeStudySessions(userId: String): Flow<List<StudySession>> = flow {
    ensureHydrated(userId)
    if (isLocalOnlyUser(userId)) {
      emitAll(sessionsFlow(userId))
      return@flow
    }
    val path = "users/$userId/study_sessions"
    val remoteFlow =
        db.collection("users")
            .document(userId)
            .collection("study_sessions")
            .snapshots()
            .map { snapshot ->
              val remote =
                  snapshot.toObjects(StudySession::class.java, ServerTimestampBehavior.ESTIMATE)
              val remainingPending =
                  pendingSessionIdsFlow(userId).value - remote.map { it.id }.toSet()
              if (remainingPending != pendingSessionIdsFlow(userId).value) {
                pendingSessionIdsFlow(userId).value = remainingPending
                prefsStore?.savePendingSyncSessionIds(userId, remainingPending)
              }
              val merged =
                  CloudSyncPolicy.mergeRemoteWithPendingLocal(
                          remote = remote,
                          local = sessionsFlow(userId).value,
                          pendingIds = remainingPending,
                          idSelector = { it.id },
                      )
                      .sortedByDescending { it.createdAt?.seconds ?: 0L }
              sessionsFlow(userId).value = merged
              prefsStore?.saveLocalSessions(userId, merged)
              merged
            }
            .catch { error ->
              val firestoreError =
                  generateSequence(error) { it.cause }
                      .filterIsInstance<FirebaseFirestoreException>()
                      .firstOrNull()
              if (firestoreError == null && error is CancellationException) throw error
              if (firestoreError?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                  firestoreError?.code == FirebaseFirestoreException.Code.UNAUTHENTICATED) {
                unwrapAndLog(error, OperationType.LIST, path, userId)
              }
              (firestoreError ?: (error as? Exception))?.let {
                handleFirestoreError(it, OperationType.LIST, path)
              }
              emit(sessionsFlow(userId).value)
            }
    emitAll(
        combine(remoteFlow, sessionsFlow(userId), pendingSessionIdsFlow(userId)) {
            remote,
            local,
            pending ->
          CloudSyncPolicy.mergeRemoteWithPendingLocal(
                  remote = remote,
                  local = local,
                  pendingIds = pending,
                  idSelector = { it.id },
              )
              .sortedByDescending { it.createdAt?.seconds ?: 0L }
        }
    )
  }

  fun observeExams(userId: String): Flow<List<ExamReminder>> = flow {
    ensureHydrated(userId)
    if (isLocalOnlyUser(userId)) {
      emitAll(
          examsFlow(userId).map { list ->
            list.sortedBy { it.examDateMillis }
          }
      )
      return@flow
    }
    val path = "users/$userId/exams"
    val remoteFlow =
        db.collection("users")
            .document(userId)
            .collection("exams")
            .snapshots()
            .map { snapshot ->
              val remote =
                  snapshot.toObjects(ExamReminder::class.java, ServerTimestampBehavior.ESTIMATE)
              val remainingPending =
                  pendingExamIdsFlow(userId).value - remote.map { it.id }.toSet()
              if (remainingPending != pendingExamIdsFlow(userId).value) {
                pendingExamIdsFlow(userId).value = remainingPending
                prefsStore?.savePendingSyncExamIds(userId, remainingPending)
              }
              val merged =
                  CloudSyncPolicy.mergeRemoteWithPendingLocal(
                          remote = remote,
                          local = examsFlow(userId).value,
                          pendingIds = remainingPending,
                          idSelector = { it.id },
                      )
                      .sortedBy { it.examDateMillis }
              examsFlow(userId).value = merged
              prefsStore?.saveLocalExams(userId, merged)
              merged
            }
            .catch { error ->
              val firestoreError =
                  generateSequence(error) { it.cause }
                      .filterIsInstance<FirebaseFirestoreException>()
                      .firstOrNull()
              if (firestoreError == null && error is CancellationException) throw error
              if (firestoreError?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                  firestoreError?.code == FirebaseFirestoreException.Code.UNAUTHENTICATED) {
                unwrapAndLog(error, OperationType.LIST, path, userId)
              }
              (firestoreError ?: (error as? Exception))?.let {
                handleFirestoreError(it, OperationType.LIST, path)
              }
              emit(examsFlow(userId).value.sortedBy { it.examDateMillis })
            }
    emitAll(
        combine(remoteFlow, examsFlow(userId), pendingExamIdsFlow(userId)) {
            remote,
            local,
            pending ->
          CloudSyncPolicy.mergeRemoteWithPendingLocal(
                  remote = remote,
                  local = local,
                  pendingIds = pending,
                  idSelector = { it.id },
              )
              .sortedBy { it.examDateMillis }
        }
    )
  }

  fun observeLeaderboard(): Flow<List<LeaderboardEntry>> = flow {
    val currentUid = auth.currentUser?.uid ?: LocalPrefsStore.GUEST_UID
    if (isLocalOnlyUser(currentUid)) {
      emit(emptyList())
      return@flow
    }
    val path = "leaderboard"
    emitAll(
        db.collection("leaderboard")
            .whereEqualTo("isPublic", true)
            .limit(100)
            .snapshots()
            .map { snapshot ->
              snapshot
                  .toObjects(LeaderboardEntry::class.java, ServerTimestampBehavior.ESTIMATE)
                  .sortedByDescending { it.weeklyXp }
            }
            .catch { error -> unwrapAndLog(error, OperationType.LIST, path, currentUid) }
    )
  }

  suspend fun ensureUserInitialized(
      displayName: String,
      email: String,
      userId: String = requireUserId(),
  ): Result<Unit> {
    val safeName = displayName.trim().ifBlank { "Scholar" }.take(50)
    val safeEmail = email.trim().take(120)
    ensureHydrated(userId, safeEmail)

    if (isLocalOnlyUser(userId)) {
      val existingProfile = profileFlow(userId).value
      if (existingProfile.displayName == "Scholar" && safeName != "Scholar") {
        val updated = existingProfile.copy(displayName = safeName)
        profileFlow(userId).value = updated
        prefsStore?.saveLocalProfile(userId, updated)
      }
      val existingPii = piiFlow(userId).value
      if (existingPii.email.isBlank() && safeEmail.isNotBlank()) {
        val updatedPii = existingPii.copy(userId = userId, email = safeEmail)
        piiFlow(userId).value = updatedPii
        prefsStore?.saveLocalSecurityPii(userId, updatedPii)
      }
      return Result.success(Unit)
    }

    val profileRef = db.collection("users").document(userId)
    val piiRef = profileRef.collection("private").document("security")
    val leaderboardRef = db.collection("leaderboard").document(userId)
    val examsRef = profileRef.collection("exams")
    val sessionsRef = profileRef.collection("study_sessions")

    return try {
      val profileSnap = profileRef.get().await()
      val cloudProfileExists = profileSnap.exists()

      val store = prefsStore
      val migrationDone = store?.isCloudMigrationCompleted(userId) ?: true
      val legacyData =
          if (!migrationDone && store != null) {
            store.loadLegacyDataForMigration(email = safeEmail, excludeUid = userId)
          } else {
            null
          }

      val seedProfile =
          if (CloudSyncPolicy.shouldSeedProfileFromLocal(cloudProfileExists, legacyData?.profile)) {
            legacyData?.profile
          } else {
            null
          }

      if (!cloudProfileExists) {
        val initialDisplayName =
            seedProfile?.displayName?.trim()?.takeIf { it.isNotBlank() && it != "Scholar" }
                ?: safeName
        val profilePayload =
            mutableMapOf<String, Any>(
                "userId" to userId,
                "displayName" to initialDisplayName.take(50),
                "avatarPreset" to (seedProfile?.avatarPreset?.ifBlank { "owl" }?.take(500) ?: "owl"),
                "weeklyGoalMinutes" to (seedProfile?.weeklyGoalMinutes?.coerceIn(30L, 5000L) ?: 600L),
                "pomodoroFocusMinutes" to (seedProfile?.pomodoroFocusMinutes?.coerceIn(5L, 120L) ?: 25L),
                "pomodoroBreakMinutes" to (seedProfile?.pomodoroBreakMinutes?.coerceIn(1L, 30L) ?: 5L),
                "totalXp" to (seedProfile?.totalXp?.coerceIn(0L, 10_000_000L) ?: 0L),
                "weeklyXp" to (seedProfile?.weeklyXp?.coerceIn(0L, 1_000_000L) ?: 0L),
                "streakDays" to (seedProfile?.streakDays?.coerceIn(1L, 3650L) ?: 1L),
                "blockedPackages" to
                    (seedProfile?.blockedPackages?.ifEmpty { UserProfile.DEFAULT_BLOCKED_PACKAGES }
                        ?: UserProfile.DEFAULT_BLOCKED_PACKAGES)
                        .take(30),
                "shareOnLeaderboard" to (seedProfile?.shareOnLeaderboard ?: true),
                "twoFactorEnabled" to (seedProfile?.twoFactorEnabled ?: false),
                "hasShieldPassword" to (seedProfile?.hasShieldPassword ?: false),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
        if (!seedProfile?.firstName.isNullOrBlank()) {
          profilePayload["firstName"] = seedProfile!!.firstName.trim().take(40)
        }
        if (!seedProfile?.lastName.isNullOrBlank()) {
          profilePayload["lastName"] = seedProfile!!.lastName.trim().take(40)
        }
        if (!seedProfile?.dateOfBirth.isNullOrBlank()) {
          profilePayload["dateOfBirth"] = seedProfile!!.dateOfBirth.trim().take(20)
        }
        if (!seedProfile?.studentClass.isNullOrBlank()) {
          profilePayload["studentClass"] = seedProfile!!.studentClass.trim().take(50)
        }
        profileRef.set(profilePayload).await()
      }

      val piiSnap = piiRef.get().await()
      if (!piiSnap.exists()) {
        val legacyPii = if (seedProfile != null) legacyData?.pii else null
        val piiPayload =
            mapOf(
                "userId" to userId,
                "email" to (legacyPii?.email?.ifBlank { safeEmail } ?: safeEmail).take(120),
                "phoneNumber" to (legacyPii?.phoneNumber?.take(30) ?: ""),
                "totpSecret" to (legacyPii?.totpSecret?.take(64) ?: ""),
                "shieldPasswordHash" to (legacyPii?.shieldPasswordHash?.take(128) ?: ""),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
        piiRef.set(piiPayload).await()
      }

      val lbSnap = leaderboardRef.get().await()
      if (!lbSnap.exists()) {
        val totalXp = (seedProfile?.totalXp ?: 0L).coerceIn(0L, 10_000_000L)
        val weeklyXp = (seedProfile?.weeklyXp ?: 0L).coerceIn(0L, 1_000_000L)
        val streak = (seedProfile?.streakDays ?: 1L).coerceIn(1L, 3650L)
        val level = ((totalXp / 500L) + 1L).coerceIn(1L, 100L)
        val lbDisplay =
            seedProfile?.displayName?.trim()?.takeIf { it.isNotBlank() && it != "Scholar" }
                ?: safeName
        val lbPayload =
            mapOf(
                "userId" to userId,
                "displayName" to lbDisplay.take(50),
                "avatarPreset" to (seedProfile?.avatarPreset?.ifBlank { "owl" }?.take(500) ?: "owl"),
                "totalXp" to totalXp,
                "weeklyXp" to weeklyXp,
                "weeklyStudyMinutes" to 0L,
                "streakDays" to streak,
                "level" to level,
                "isPublic" to (seedProfile?.shareOnLeaderboard ?: true),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
        leaderboardRef.set(lbPayload).await()
      }

      // Safely merge missing legacy exams/sessions ONLY ONCE without duplicating or overwriting cloud data.
      if (!migrationDone && store != null) {
        if (legacyData != null && (legacyData.exams.isNotEmpty() || legacyData.sessions.isNotEmpty())) {
          val cloudExams =
              examsRef.get().await().toObjects(ExamReminder::class.java, ServerTimestampBehavior.ESTIMATE)
          val missingExams = CloudSyncPolicy.findMissingLocalExams(cloudExams, legacyData.exams)
          for (exam in missingExams) {
            val docId = CloudSyncPolicy.safeDocId("mig_${exam.id}", "exam")
            examsRef
                .document(docId)
                .set(
                    mapOf(
                        "userId" to userId,
                        "title" to exam.title.trim().ifBlank { "Upcoming Task" }.take(80),
                        "subject" to exam.subject.trim().ifBlank { "General" }.take(60),
                        "chapter" to exam.chapter.trim().take(80),
                        "lectureName" to exam.lectureName.trim().take(80),
                        "lectureUrl" to StudyUrlUtils.normalizeUrl(exam.lectureUrl).take(300),
                        "examDateMillis" to exam.examDateMillis.coerceAtLeast(1L),
                        "targetHours" to exam.targetHours.coerceIn(1L, 500L),
                        "completedHours" to exam.completedHours.coerceIn(0.0, 500.0),
                        "reminderMinutesBefore" to exam.reminderMinutesBefore.coerceIn(0L, 10080L),
                        "priority" to exam.priority.takeIf {
                          it in setOf(ExamReminder.PRIORITY_HIGH, ExamReminder.PRIORITY_MEDIUM, ExamReminder.PRIORITY_LOW)
                        }.orEmpty().ifBlank { ExamReminder.PRIORITY_HIGH },
                        "completed" to exam.completed,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                )
                .await()
          }

          val cloudSessions =
              sessionsRef.get().await().toObjects(StudySession::class.java, ServerTimestampBehavior.ESTIMATE)
          val missingSessions =
              CloudSyncPolicy.findMissingLocalSessions(cloudSessions, legacyData.sessions)
          for (session in missingSessions) {
            if (session.sessionDate.length != 10) continue
            val docId = CloudSyncPolicy.safeDocId("mig_${session.id}", "session")
            sessionsRef
                .document(docId)
                .set(
                    mapOf(
                        "userId" to userId,
                        "subject" to session.subject.trim().ifBlank { "General Study" }.take(60),
                        "durationMinutes" to session.durationMinutes.coerceIn(1L, 720L),
                        "xpEarned" to session.xpEarned.coerceIn(0L, 50000L),
                        "mode" to session.mode.takeIf {
                          it in setOf(StudySession.MODE_POMODORO, StudySession.MODE_DEEP_FOCUS, StudySession.MODE_MANUAL)
                        }.orEmpty().ifBlank { StudySession.MODE_MANUAL },
                        "shieldEnabled" to session.shieldEnabled,
                        "notes" to session.notes.trim().take(300),
                        "sessionDate" to session.sessionDate,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                )
                .await()
          }
        }
        store.markCloudMigrationCompleted(userId)
      }

      flushPendingSync(userId)
      Result.success(Unit)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, profileRef.path)
      Result.failure(e)
    }
  }

  /**
   * Automatically uploads any offline-created exams/sessions queued in pending sync sets.
   * Uses deterministic document IDs so retries are strictly idempotent across devices.
   */
  suspend fun flushPendingSync(userId: String = requireUserId()) {
    if (isLocalOnlyUser(userId) || auth.currentUser?.uid != userId) return
    val store = prefsStore ?: return
    ensureHydrated(userId)

    val pendingExams = pendingExamIdsFlow(userId).value.toSet()
    if (pendingExams.isNotEmpty()) {
      val localExams = examsFlow(userId).value.associateBy { it.id }
      val stillPending = pendingExams.toMutableSet()
      val examsRef = db.collection("users").document(userId).collection("exams")
      for (id in pendingExams) {
        val exam = localExams[id]
        if (exam == null) {
          stillPending.remove(id)
          continue
        }
        try {
          val docId = CloudSyncPolicy.safeDocId(id, "exam")
          examsRef
              .document(docId)
              .set(
                  mapOf(
                      "userId" to userId,
                      "title" to exam.title.trim().ifBlank { "Upcoming Task" }.take(80),
                      "subject" to exam.subject.trim().ifBlank { "General" }.take(60),
                      "chapter" to exam.chapter.trim().take(80),
                      "lectureName" to exam.lectureName.trim().take(80),
                      "lectureUrl" to StudyUrlUtils.normalizeUrl(exam.lectureUrl).take(300),
                      "examDateMillis" to exam.examDateMillis.coerceAtLeast(1L),
                      "targetHours" to exam.targetHours.coerceIn(1L, 500L),
                      "completedHours" to exam.completedHours.coerceIn(0.0, 500.0),
                      "reminderMinutesBefore" to exam.reminderMinutesBefore.coerceIn(0L, 10080L),
                      "priority" to exam.priority.takeIf {
                        it in setOf(ExamReminder.PRIORITY_HIGH, ExamReminder.PRIORITY_MEDIUM, ExamReminder.PRIORITY_LOW)
                      }.orEmpty().ifBlank { ExamReminder.PRIORITY_HIGH },
                      "completed" to exam.completed,
                      "createdAt" to FieldValue.serverTimestamp(),
                      "updatedAt" to FieldValue.serverTimestamp(),
                  )
              )
              .await()
          stillPending.remove(id)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w("StudyRepository", "Pending exam $id sync deferred: ${e.message}")
        }
      }
      pendingExamIdsFlow(userId).value = stillPending
      store.savePendingSyncExamIds(userId, stillPending)
    }

    val pendingSessions = pendingSessionIdsFlow(userId).value.toSet()
    if (pendingSessions.isNotEmpty()) {
      val localSessions = sessionsFlow(userId).value.associateBy { it.id }
      val stillPending = pendingSessions.toMutableSet()
      val sessionsRef = db.collection("users").document(userId).collection("study_sessions")
      for (id in pendingSessions) {
        val session = localSessions[id]
        if (session == null || session.sessionDate.length != 10) {
          stillPending.remove(id)
          continue
        }
        try {
          val docId = CloudSyncPolicy.safeDocId(id, "session")
          sessionsRef
              .document(docId)
              .set(
                  mapOf(
                      "userId" to userId,
                      "subject" to session.subject.trim().ifBlank { "General Study" }.take(60),
                      "durationMinutes" to session.durationMinutes.coerceIn(1L, 720L),
                      "xpEarned" to session.xpEarned.coerceIn(0L, 50000L),
                      "mode" to session.mode.takeIf {
                        it in setOf(StudySession.MODE_POMODORO, StudySession.MODE_DEEP_FOCUS, StudySession.MODE_MANUAL)
                      }.orEmpty().ifBlank { StudySession.MODE_MANUAL },
                      "shieldEnabled" to session.shieldEnabled,
                      "notes" to session.notes.trim().take(300),
                      "sessionDate" to session.sessionDate,
                      "createdAt" to FieldValue.serverTimestamp(),
                      "updatedAt" to FieldValue.serverTimestamp(),
                  )
              )
              .await()
          stillPending.remove(id)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w("StudyRepository", "Pending session $id sync deferred: ${e.message}")
        }
      }
      pendingSessionIdsFlow(userId).value = stillPending
      store.savePendingSyncSessionIds(userId, stillPending)
    }
  }

  suspend fun updateProfilePreferences(
      displayName: String,
      firstName: String,
      lastName: String,
      dateOfBirth: String,
      studentClass: String,
      avatarPreset: String,
      weeklyGoalMinutes: Long,
      pomodoroFocusMinutes: Long,
      pomodoroBreakMinutes: Long,
      blockedPackages: List<String>,
      shareOnLeaderboard: Boolean,
      userId: String = requireUserId(),
  ): Result<Unit> {
    val safeName = displayName.trim().ifBlank { "Scholar" }.take(50)
    val safeFirstName = firstName.trim().take(40)
    val safeLastName = lastName.trim().take(40)
    val safeDob = dateOfBirth.trim().take(20)
    val safeClass = studentClass.trim().take(50)
    val safeAvatar = avatarPreset.trim().ifBlank { "owl" }.take(500)
    val safePackages = blockedPackages.distinct().take(30)
    val safeGoal = weeklyGoalMinutes.coerceIn(30L, 5000L)
    val safeFocus = pomodoroFocusMinutes.coerceIn(5L, 120L)
    val safeBreak = pomodoroBreakMinutes.coerceIn(1L, 30L)

    ensureHydrated(userId)
    val updatedLocal =
        profileFlow(userId).value.copy(
            userId = userId,
            displayName = safeName,
            firstName = safeFirstName,
            lastName = safeLastName,
            dateOfBirth = safeDob,
            studentClass = safeClass,
            avatarPreset = safeAvatar,
            weeklyGoalMinutes = safeGoal,
            pomodoroFocusMinutes = safeFocus,
            pomodoroBreakMinutes = safeBreak,
            blockedPackages = safePackages,
            shareOnLeaderboard = shareOnLeaderboard,
        )
    profileFlow(userId).value = updatedLocal
    prefsStore?.saveLocalProfile(userId, updatedLocal)

    if (isLocalOnlyUser(userId)) {
      return Result.success(Unit)
    }

    val profileRef = db.collection("users").document(userId)
    val leaderboardRef = db.collection("leaderboard").document(userId)

    return try {
      val profileSnap = profileRef.get().await()
      if (!profileSnap.exists()) {
        profileRef
            .set(
                mapOf(
                    "userId" to userId,
                    "displayName" to safeName,
                    "firstName" to safeFirstName,
                    "lastName" to safeLastName,
                    "dateOfBirth" to safeDob,
                    "studentClass" to safeClass,
                    "avatarPreset" to safeAvatar,
                    "weeklyGoalMinutes" to safeGoal,
                    "pomodoroFocusMinutes" to safeFocus,
                    "pomodoroBreakMinutes" to safeBreak,
                    "totalXp" to updatedLocal.totalXp,
                    "weeklyXp" to updatedLocal.weeklyXp,
                    "streakDays" to updatedLocal.streakDays.coerceAtLeast(1L),
                    "blockedPackages" to safePackages,
                    "shareOnLeaderboard" to shareOnLeaderboard,
                    "twoFactorEnabled" to updatedLocal.twoFactorEnabled,
                    "hasShieldPassword" to updatedLocal.hasShieldPassword,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            )
            .await()
      } else {
        profileRef
            .update(
                mapOf(
                    "displayName" to safeName,
                    "firstName" to safeFirstName,
                    "lastName" to safeLastName,
                    "dateOfBirth" to safeDob,
                    "studentClass" to safeClass,
                    "avatarPreset" to safeAvatar,
                    "weeklyGoalMinutes" to safeGoal,
                    "pomodoroFocusMinutes" to safeFocus,
                    "pomodoroBreakMinutes" to safeBreak,
                    "blockedPackages" to safePackages,
                    "shareOnLeaderboard" to shareOnLeaderboard,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            )
            .await()
      }

      val lbSnap = leaderboardRef.get().await()
      if (lbSnap.exists()) {
        leaderboardRef
            .update(
                mapOf(
                    "displayName" to safeName,
                    "avatarPreset" to safeAvatar,
                    "isPublic" to shareOnLeaderboard,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            )
            .await()
      }
      Result.success(Unit)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.UPDATE, profileRef.path)
      Result.failure(e)
    }
  }

  suspend fun updateContactAndSecurity(
      email: String,
      phoneNumber: String,
      twoFactorEnabled: Boolean,
      totpSecret: String,
      hasShieldPassword: Boolean,
      shieldPasswordHash: String,
      userId: String = requireUserId(),
  ): Result<Unit> {
    val safeEmail = email.trim().take(120)
    val safePhone = phoneNumber.trim().take(30)
    val safeSecret = totpSecret.trim().take(64)
    val safeHash = shieldPasswordHash.trim().take(128)

    ensureHydrated(userId, safeEmail)
    val updatedPii =
        piiFlow(userId).value.copy(
            userId = userId,
            email = safeEmail,
            phoneNumber = safePhone,
            totpSecret = safeSecret,
            shieldPasswordHash = safeHash,
        )
    piiFlow(userId).value = updatedPii
    prefsStore?.saveLocalSecurityPii(userId, updatedPii)

    val updatedProfile =
        profileFlow(userId).value.copy(
            userId = userId,
            twoFactorEnabled = twoFactorEnabled,
            hasShieldPassword = hasShieldPassword,
        )
    profileFlow(userId).value = updatedProfile
    prefsStore?.saveLocalProfile(userId, updatedProfile)

    if (isLocalOnlyUser(userId)) {
      return Result.success(Unit)
    }

    val profileRef = db.collection("users").document(userId)
    val piiRef = profileRef.collection("private").document("security")

    return try {
      val piiSnap = piiRef.get().await()
      if (!piiSnap.exists()) {
        piiRef
            .set(
                mapOf(
                    "userId" to userId,
                    "email" to safeEmail,
                    "phoneNumber" to safePhone,
                    "totpSecret" to safeSecret,
                    "shieldPasswordHash" to safeHash,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            )
            .await()
      } else {
        piiRef
            .update(
                mapOf(
                    "email" to safeEmail,
                    "phoneNumber" to safePhone,
                    "totpSecret" to safeSecret,
                    "shieldPasswordHash" to safeHash,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            )
            .await()
      }

      val profileSnap = profileRef.get().await()
      if (profileSnap.exists()) {
        profileRef
            .update(
                mapOf(
                    "twoFactorEnabled" to twoFactorEnabled,
                    "hasShieldPassword" to hasShieldPassword,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            )
            .await()
      }
      Result.success(Unit)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.UPDATE, piiRef.path)
      Result.failure(e)
    }
  }

  suspend fun logStudySession(
      subject: String,
      durationMinutes: Long,
      mode: String,
      shieldEnabled: Boolean,
      notes: String,
      sessionDate: String,
      currentTotalXp: Long,
      currentWeeklyXp: Long,
      currentWeeklyMinutes: Long,
      streakDays: Long,
      userId: String = requireUserId(),
  ): Result<String> {
    ensureHydrated(userId)
    val safeMinutes = durationMinutes.coerceIn(1L, 720L)
    val baseXp = safeMinutes * 10L
    val shieldBonus = if (shieldEnabled) safeMinutes * 2L else 0L
    val completionBonus =
        if (mode == StudySession.MODE_POMODORO && safeMinutes >= 25L) 50L else 0L
    val xpEarned = baseXp + shieldBonus + completionBonus
    val newTotalXp = currentTotalXp + xpEarned
    val newWeeklyXp = currentWeeklyXp + xpEarned

    val localId = "session_${System.currentTimeMillis()}"
    val localSession =
        StudySession(
            id = localId,
            userId = userId,
            subject = subject.trim().ifBlank { "General Study" }.take(60),
            durationMinutes = safeMinutes,
            xpEarned = xpEarned,
            mode = mode,
            shieldEnabled = shieldEnabled,
            notes = notes.trim().take(300),
            sessionDate = sessionDate.take(10),
        )
    sessionsFlow(userId).update { current -> (listOf(localSession) + current).distinctBy { it.id } }
    prefsStore?.saveLocalSessions(userId, sessionsFlow(userId).value)

    val updatedProfile =
        profileFlow(userId).value.copy(
            userId = userId,
            totalXp = newTotalXp,
            weeklyXp = newWeeklyXp,
            streakDays = streakDays.coerceAtLeast(1L),
        )
    profileFlow(userId).value = updatedProfile
    prefsStore?.saveLocalProfile(userId, updatedProfile)

    if (isLocalOnlyUser(userId)) {
      return Result.success(localId)
    }

    val sessionRef = db.collection("users").document(userId).collection("study_sessions").document(localId)
    val profileRef = db.collection("users").document(userId)
    val leaderboardRef = db.collection("leaderboard").document(userId)

    val payload =
        mapOf(
            "userId" to userId,
            "subject" to localSession.subject,
            "durationMinutes" to safeMinutes,
            "xpEarned" to xpEarned,
            "mode" to mode,
            "shieldEnabled" to shieldEnabled,
            "notes" to localSession.notes,
            "sessionDate" to localSession.sessionDate,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
        )

    return try {
      sessionRef.set(payload).await()

      try {
        // Atomic transaction prevents multi-device lost updates on XP and weekly study minutes.
        db.runTransaction { tx ->
          val profileSnap = tx.get(profileRef)
          val lbSnap = tx.get(leaderboardRef)

          val baseTotalXp = if (profileSnap.exists()) profileSnap.getLong("totalXp") ?: 0L else currentTotalXp
          val baseWeeklyXp = if (profileSnap.exists()) profileSnap.getLong("weeklyXp") ?: 0L else currentWeeklyXp
          val txTotalXp = (baseTotalXp + xpEarned).coerceAtMost(10_000_000L)
          val txWeeklyXp = (baseWeeklyXp + xpEarned).coerceAtMost(1_000_000L)
          val txStreak =
              maxOf(
                  streakDays.coerceAtLeast(1L),
                  if (profileSnap.exists()) profileSnap.getLong("streakDays") ?: 1L else 1L,
              ).coerceAtMost(3650L)

          if (profileSnap.exists()) {
            tx.update(
                profileRef,
                mapOf(
                    "totalXp" to txTotalXp,
                    "weeklyXp" to txWeeklyXp,
                    "streakDays" to txStreak,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
          }

          if (lbSnap.exists()) {
            val baseMinutes = lbSnap.getLong("weeklyStudyMinutes") ?: currentWeeklyMinutes
            val txWeeklyMinutes = (baseMinutes + safeMinutes).coerceAtMost(10080L)
            val txLevel = ((txTotalXp / 500L) + 1L).coerceIn(1L, 100L)
            tx.update(
                leaderboardRef,
                mapOf(
                    "totalXp" to txTotalXp,
                    "weeklyXp" to txWeeklyXp,
                    "weeklyStudyMinutes" to txWeeklyMinutes,
                    "streakDays" to txStreak,
                    "level" to txLevel,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
          }
          null
        }.await()
      } catch (txErr: Exception) {
        Log.w("StudyRepository", "Atomic XP transaction deferred: ${txErr.message}")
      }

      val remainingPending = pendingSessionIdsFlow(userId).value - localId
      if (remainingPending != pendingSessionIdsFlow(userId).value) {
        pendingSessionIdsFlow(userId).value = remainingPending
        prefsStore?.savePendingSyncSessionIds(userId, remainingPending)
      }
      Result.success(sessionRef.id)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      val updatedPending = pendingSessionIdsFlow(userId).value + localId
      pendingSessionIdsFlow(userId).value = updatedPending
      prefsStore?.savePendingSyncSessionIds(userId, updatedPending)
      Log.w("StudyRepository", "Remote session sync failed, queued for retry: ${e.message}")
      Result.failure(e)
    }
  }

  suspend fun createExam(
      title: String,
      subject: String,
      chapter: String = "",
      lectureName: String = "",
      lectureUrl: String = "",
      examDateMillis: Long,
      targetHours: Long,
      reminderMinutesBefore: Long,
      priority: String,
      userId: String = requireUserId(),
  ): Result<String> {
    if (!StudyUrlUtils.isValidOptionalUrl(lectureUrl)) {
      return Result.failure(
          IllegalArgumentException("Enter a valid lecture URL (e.g. https://youtube.com/...)")
      )
    }
    ensureHydrated(userId)
    val safeTitle = title.trim().ifBlank { "Upcoming Task" }.take(80)
    val safeSubject = subject.trim().ifBlank { "General" }.take(60)
    val safeChapter = chapter.trim().take(80)
    val safeLectureName = lectureName.trim().take(80)
    val safeLectureUrl = StudyUrlUtils.normalizeUrl(lectureUrl)
    val safeExamMillis = examDateMillis.coerceAtLeast(1L)
    val safeTargetHours = targetHours.coerceIn(1L, 500L)
    val safeReminderMins = reminderMinutesBefore.coerceIn(0L, 10080L)
    val safePriority =
        priority.takeIf {
          it in setOf(ExamReminder.PRIORITY_HIGH, ExamReminder.PRIORITY_MEDIUM, ExamReminder.PRIORITY_LOW)
        } ?: ExamReminder.PRIORITY_HIGH
    val localId = "exam_${System.currentTimeMillis()}"

    val localExam =
        ExamReminder(
            id = localId,
            userId = userId,
            title = safeTitle,
            subject = safeSubject,
            chapter = safeChapter,
            lectureName = safeLectureName,
            lectureUrl = safeLectureUrl,
            examDateMillis = safeExamMillis,
            targetHours = safeTargetHours,
            completedHours = 0.0,
            reminderMinutesBefore = safeReminderMins,
            priority = safePriority,
            completed = false,
        )

    if (isLocalOnlyUser(userId)) {
      examsFlow(userId).update { current ->
        (listOf(localExam) + current).distinctBy { it.id }.sortedBy { it.examDateMillis }
      }
      prefsStore?.saveLocalExams(userId, examsFlow(userId).value)
      return Result.success(localId)
    }

    val examRef = db.collection("users").document(userId).collection("exams").document(localId)
    val payload =
        mapOf(
            "userId" to userId,
            "title" to safeTitle,
            "subject" to safeSubject,
            "chapter" to safeChapter,
            "lectureName" to safeLectureName,
            "lectureUrl" to safeLectureUrl,
            "examDateMillis" to safeExamMillis,
            "targetHours" to safeTargetHours,
            "completedHours" to 0.0,
            "reminderMinutesBefore" to safeReminderMins,
            "priority" to safePriority,
            "completed" to false,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
        )
    return try {
      examRef.set(payload).await()
      Result.success(examRef.id)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.WRITE, examRef.path)
      examsFlow(userId).update { current ->
        (listOf(localExam) + current).distinctBy { it.id }.sortedBy { it.examDateMillis }
      }
      prefsStore?.saveLocalExams(userId, examsFlow(userId).value)
      val pending = pendingExamIdsFlow(userId).value + localId
      pendingExamIdsFlow(userId).value = pending
      prefsStore?.savePendingSyncExamIds(userId, pending)
      Result.failure(e)
    }
  }

  suspend fun updateExamProgress(
      examId: String,
      completedHours: Double,
      completed: Boolean,
      userId: String = requireUserId(),
  ): Result<Unit> {
    require(examId.isNotBlank()) { "Exam ID must not be blank" }
    val safeHours = completedHours.coerceIn(0.0, 500.0)
    ensureHydrated(userId)
    val isPendingOnly = examId in pendingExamIdsFlow(userId).value
    val isLocalOnly = isLocalOnlyUser(userId) || isPendingOnly
    if (examsFlow(userId).value.any { it.id == examId } || isLocalOnly) {
      examsFlow(userId).update { list ->
        list.map { exam ->
          if (exam.id == examId) exam.copy(completedHours = safeHours, completed = completed)
          else exam
        }
      }
      prefsStore?.saveLocalExams(userId, examsFlow(userId).value)
      if (isLocalOnly) return Result.success(Unit)
    }
    val examRef = db.collection("users").document(userId).collection("exams").document(examId)
    return try {
      examRef
          .update(
              mapOf(
                  "completedHours" to safeHours,
                  "completed" to completed,
                  "updatedAt" to FieldValue.serverTimestamp(),
              )
          )
          .await()
      Result.success(Unit)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.UPDATE, examRef.path)
      Result.failure(e)
    }
  }

  suspend fun deleteExam(
      examId: String,
      userId: String = requireUserId(),
  ): Result<Unit> {
    require(examId.isNotBlank()) { "Exam ID must not be blank" }
    ensureHydrated(userId)
    val isPendingOnly = examId in pendingExamIdsFlow(userId).value
    val isLocalOnly = isLocalOnlyUser(userId) || isPendingOnly
    if (examsFlow(userId).value.any { it.id == examId } || isLocalOnly) {
      examsFlow(userId).update { list -> list.filterNot { it.id == examId } }
      prefsStore?.saveLocalExams(userId, examsFlow(userId).value)
      if (isPendingOnly) {
        val next = pendingExamIdsFlow(userId).value - examId
        pendingExamIdsFlow(userId).value = next
        prefsStore?.savePendingSyncExamIds(userId, next)
      }
      if (isLocalOnly) return Result.success(Unit)
    }
    val examRef = db.collection("users").document(userId).collection("exams").document(examId)
    return try {
      examRef.delete().await()
      Result.success(Unit)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.DELETE, examRef.path)
      Result.failure(e)
    }
  }

  suspend fun getSessionById(
      sessionId: String,
      userId: String = requireUserId(),
  ): Result<StudySession?> {
    if (isLocalOnlyUser(userId)) {
      ensureHydrated(userId)
      return Result.success(sessionsFlow(userId).value.firstOrNull { it.id == sessionId })
    }
    val docRef = db.collection("users").document(userId).collection("study_sessions").document(sessionId)
    return try {
      val snap = docRef.get().await()
      val obj =
          if (snap.exists()) {
            snap.toObject(StudySession::class.java, ServerTimestampBehavior.ESTIMATE)
          } else {
            null
          }
      Result.success(obj)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      handleFirestoreError(e, OperationType.GET, docRef.path)
      Result.failure(e)
    }
  }

  companion object {
    private val userProfiles = ConcurrentHashMap<String, MutableStateFlow<UserProfile>>()
    private val userExams = ConcurrentHashMap<String, MutableStateFlow<List<ExamReminder>>>()
    private val userSessions = ConcurrentHashMap<String, MutableStateFlow<List<StudySession>>>()
    private val userPii = ConcurrentHashMap<String, MutableStateFlow<UserSecurityPii>>()
    private val pendingExamIds = ConcurrentHashMap<String, MutableStateFlow<Set<String>>>()
    private val pendingSessionIds = ConcurrentHashMap<String, MutableStateFlow<Set<String>>>()
    private val hydratedUsers = ConcurrentHashMap.newKeySet<String>()
    private val hydrateMutex = Mutex()
  }
}
