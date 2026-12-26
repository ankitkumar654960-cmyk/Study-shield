package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.ExamReminder
import com.example.data.model.StudySession
import com.example.data.model.UserProfile
import com.example.data.model.UserSecurityPii
import com.example.util.SecurityUtils
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.studyShieldDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "study_shield_prefs")

enum class ThemePreference(val key: String, val label: String) {
  SYSTEM("system", "System Default"),
  DARK("dark", "Midnight Dark"),
  LIGHT("light", "Crisp Light");

  companion object {
    fun fromKey(key: String?): ThemePreference {
      return entries.firstOrNull { it.key == key } ?: SYSTEM
    }
  }
}

data class ShieldRuntimeState(
    val isShieldActive: Boolean = false,
    val activeSubject: String = "Deep Focus",
    val sessionEndEpochMs: Long = 0L,
    val blockedPackages: Set<String> = UserProfile.DEFAULT_BLOCKED_PACKAGES.toSet(),
    val cachedPasswordHash: String = "",
    val cachedUid: String = "",
    val lastBlockedAppPackage: String? = null,
)

data class LocalSessionState(
    val activeLocalUid: String? = null,
    val isGuestMode: Boolean = false,
    val savedEmail: String = "",
    val savedDisplayName: String = "",
)

data class LegacyLocalData(
    val sourceKey: String,
    val profile: UserProfile?,
    val exams: List<ExamReminder>,
    val sessions: List<StudySession>,
    val pii: UserSecurityPii?,
) {
  fun hasAnyData(): Boolean {
    return exams.isNotEmpty() || sessions.isNotEmpty() || LocalPrefsStore.isMeaningfulProfile(profile)
  }
}

/**
 * Process-wide state holder kept synchronized with DataStore so AccessibilityService can inspect
 * active block state instantaneously with zero disk I/O latency.
 */
object ShieldStateHolder {
  private val _state = MutableStateFlow(ShieldRuntimeState())
  val state: StateFlow<ShieldRuntimeState> = _state.asStateFlow()

  fun update(transform: (ShieldRuntimeState) -> ShieldRuntimeState) {
    _state.value = transform(_state.value)
  }
}

class LocalPrefsStore(private val context: Context) {
  private val dataStore = context.applicationContext.studyShieldDataStore

  val themePreference: Flow<ThemePreference> =
      dataStore.data.map { prefs -> ThemePreference.fromKey(prefs[KEY_THEME]) }

  val shieldRuntimeState: Flow<ShieldRuntimeState> =
      dataStore.data.map { prefs ->
        val state =
            ShieldRuntimeState(
                isShieldActive = prefs[KEY_SHIELD_ACTIVE] ?: false,
                activeSubject = prefs[KEY_ACTIVE_SUBJECT] ?: "Deep Focus",
                sessionEndEpochMs = prefs[KEY_SESSION_END_MS] ?: 0L,
                blockedPackages =
                    prefs[KEY_BLOCKED_PACKAGES] ?: UserProfile.DEFAULT_BLOCKED_PACKAGES.toSet(),
                cachedPasswordHash = prefs[KEY_SHIELD_PW_HASH] ?: "",
                cachedUid = prefs[KEY_CACHED_UID] ?: "",
                lastBlockedAppPackage = prefs[KEY_LAST_BLOCKED_PKG],
            )
        ShieldStateHolder.update { state }
        state
      }

  val twoFactorVerifiedUid: Flow<String?> =
      dataStore.data.map { prefs -> prefs[KEY_2FA_VERIFIED_UID] }

  val localSessionState: Flow<LocalSessionState> =
      dataStore.data.map { prefs ->
        val legacyGuest = prefs[KEY_GUEST_MODE] ?: false
        val activeUid =
            if (legacyGuest) GUEST_UID else null
        LocalSessionState(
            activeLocalUid = activeUid,
            isGuestMode = activeUid == GUEST_UID,
            savedEmail = prefs[KEY_SAVED_SESSION_EMAIL].orEmpty(),
            savedDisplayName = prefs[KEY_SAVED_SESSION_NAME].orEmpty(),
        )
      }

  val isGuestMode: Flow<Boolean> =
      localSessionState.map { it.activeLocalUid != null }

  val isGuestModeOrNull: Flow<Boolean?> =
      localSessionState.map { it.activeLocalUid != null }

  val savedSessionEmail: Flow<String?> =
      dataStore.data.map { prefs -> prefs[KEY_SAVED_SESSION_EMAIL] }

  val savedSessionName: Flow<String?> =
      dataStore.data.map { prefs -> prefs[KEY_SAVED_SESSION_NAME] }

  suspend fun setThemePreference(theme: ThemePreference) {
    dataStore.edit { prefs -> prefs[KEY_THEME] = theme.key }
  }

  suspend fun setShieldActive(
      active: Boolean,
      subject: String = "Deep Focus",
      endEpochMs: Long = 0L,
  ) {
    dataStore.edit { prefs ->
      prefs[KEY_SHIELD_ACTIVE] = active
      prefs[KEY_ACTIVE_SUBJECT] = subject
      prefs[KEY_SESSION_END_MS] = endEpochMs
      if (!active) {
        prefs.remove(KEY_LAST_BLOCKED_PKG)
      }
    }
    ShieldStateHolder.update {
      it.copy(
          isShieldActive = active,
          activeSubject = subject,
          sessionEndEpochMs = endEpochMs,
          lastBlockedAppPackage = if (!active) null else it.lastBlockedAppPackage,
      )
    }
  }

  suspend fun setBlockedPackages(packages: Set<String>) {
    dataStore.edit { prefs -> prefs[KEY_BLOCKED_PACKAGES] = packages }
    ShieldStateHolder.update { it.copy(blockedPackages = packages) }
  }

  suspend fun cacheSecurityCredentials(uid: String, passwordHash: String) {
    dataStore.edit { prefs ->
      prefs[KEY_CACHED_UID] = uid
      prefs[KEY_SHIELD_PW_HASH] = passwordHash
    }
    ShieldStateHolder.update { it.copy(cachedUid = uid, cachedPasswordHash = passwordHash) }
  }

  suspend fun clearSecurityCredentialsIfDifferentUser(uid: String) {
    var shouldClear = false
    dataStore.edit { prefs ->
      val cached = prefs[KEY_CACHED_UID].orEmpty()
      if (cached.isNotBlank() && cached != uid) {
        prefs.remove(KEY_CACHED_UID)
        prefs.remove(KEY_SHIELD_PW_HASH)
        shouldClear = true
      }
    }
    if (shouldClear) {
      ShieldStateHolder.update { it.copy(cachedUid = "", cachedPasswordHash = "") }
    }
  }

  suspend fun recordBlockedAttempt(packageName: String?) {
    dataStore.edit { prefs ->
      if (packageName == null) {
        prefs.remove(KEY_LAST_BLOCKED_PKG)
      } else {
        prefs[KEY_LAST_BLOCKED_PKG] = packageName
      }
    }
    ShieldStateHolder.update { it.copy(lastBlockedAppPackage = packageName) }
  }

  suspend fun setTwoFactorVerifiedUid(uid: String?) {
    dataStore.edit { prefs ->
      if (uid == null) {
        prefs.remove(KEY_2FA_VERIFIED_UID)
      } else {
        prefs[KEY_2FA_VERIFIED_UID] = uid
      }
    }
  }

  suspend fun setGuestMode(guest: Boolean) {
    if (guest) {
      saveLocalSession(
          userId = GUEST_UID,
          email = "guest@studyshield.local",
          displayName = "Study Scholar",
          isGuest = true,
      )
    } else {
      clearActiveSession()
    }
  }

  suspend fun saveLocalSession(
      userId: String,
      email: String,
      displayName: String,
      isGuest: Boolean = false,
  ) {
    dataStore.edit { prefs ->
      prefs[KEY_ACTIVE_LOCAL_UID] = userId
      prefs[KEY_GUEST_MODE] = isGuest || userId == GUEST_UID
      if (email.isNotBlank()) prefs[KEY_SAVED_SESSION_EMAIL] = email.trim()
      else prefs.remove(KEY_SAVED_SESSION_EMAIL)
      if (displayName.isNotBlank()) prefs[KEY_SAVED_SESSION_NAME] = displayName.trim()
      else prefs.remove(KEY_SAVED_SESSION_NAME)
    }
  }

  suspend fun clearActiveSession() {
    dataStore.edit { prefs ->
      prefs.remove(KEY_ACTIVE_LOCAL_UID)
      prefs[KEY_GUEST_MODE] = false
      prefs.remove(KEY_SAVED_SESSION_EMAIL)
      prefs.remove(KEY_SAVED_SESSION_NAME)
      prefs.remove(KEY_2FA_VERIFIED_UID)
    }
  }

  /**
   * Read-only deterministic key used ONLY to recover & migrate pre-existing local data created by
   * older app versions under local_email_* when the user signs into their real Firebase UID.
   */
  fun legacyLocalEmailKey(email: String): String {
    val key = email.trim().lowercase(Locale.US)
    return "local_email_" + SecurityUtils.sha256(key).take(20)
  }

  private fun migratedCloudKey(firebaseUid: String) =
      booleanPreferencesKey("migrated_cloud_v2_${safeKey(firebaseUid)}")

  private fun pendingExamIdsKey(userId: String) =
      stringSetPreferencesKey("pending_sync_exams_${safeKey(userId)}")

  private fun pendingSessionIdsKey(userId: String) =
      stringSetPreferencesKey("pending_sync_sessions_${safeKey(userId)}")

  suspend fun isCloudMigrationCompleted(firebaseUid: String): Boolean {
    return dataStore.data.first()[migratedCloudKey(firebaseUid)] ?: false
  }

  suspend fun markCloudMigrationCompleted(firebaseUid: String) {
    dataStore.edit { prefs -> prefs[migratedCloudKey(firebaseUid)] = true }
  }

  suspend fun loadPendingSyncExamIds(userId: String): Set<String> {
    return dataStore.data.first()[pendingExamIdsKey(userId)].orEmpty()
  }

  suspend fun savePendingSyncExamIds(userId: String, ids: Set<String>) {
    dataStore.edit { prefs ->
      if (ids.isEmpty()) prefs.remove(pendingExamIdsKey(userId))
      else prefs[pendingExamIdsKey(userId)] = ids
    }
  }

  suspend fun loadPendingSyncSessionIds(userId: String): Set<String> {
    return dataStore.data.first()[pendingSessionIdsKey(userId)].orEmpty()
  }

  suspend fun savePendingSyncSessionIds(userId: String, ids: Set<String>) {
    dataStore.edit { prefs ->
      if (ids.isEmpty()) prefs.remove(pendingSessionIdsKey(userId))
      else prefs[pendingSessionIdsKey(userId)] = ids
    }
  }

  /**
   * Collects any non-empty legacy local data saved under an older fake email key or offline guest
   * slot so it can be safely merged into the user's real Firebase UID without data loss.
   * Existing local data is preserved (never deleted) during migration.
   */
  suspend fun loadLegacyDataForMigration(email: String, excludeUid: String): LegacyLocalData? {
    val candidates = buildList {
      val cleanEmail = email.trim().lowercase(Locale.US)
      if (cleanEmail.isNotBlank()) {
        add(legacyLocalEmailKey(cleanEmail))
      }
      add(GUEST_UID)
    }.distinct().filterNot { it == excludeUid }

    for (sourceKey in candidates) {
      val profile = loadLocalProfile(sourceKey)
      val exams = loadLocalExams(sourceKey)
      val sessions = loadLocalSessions(sourceKey)
      val pii = loadLocalSecurityPii(sourceKey, fallbackEmail = email)
      val data = LegacyLocalData(sourceKey, profile, exams, sessions, pii)
      if (data.hasAnyData()) {
        return data
      }
    }
    return null
  }

  private fun profileKey(userId: String) = stringPreferencesKey("local_profile_${safeKey(userId)}")
  private fun examsKey(userId: String) = stringPreferencesKey("local_exams_${safeKey(userId)}")
  private fun sessionsKey(userId: String) = stringPreferencesKey("local_sessions_${safeKey(userId)}")
  private fun piiKey(userId: String) = stringPreferencesKey("local_pii_${safeKey(userId)}")

  private fun safeKey(userId: String): String =
      userId.replace(Regex("[^a-zA-Z0-9_]"), "_").take(64).ifBlank { GUEST_UID }

  suspend fun loadLocalProfile(userId: String): UserProfile? {
    val prefs = dataStore.data.first()
    val raw =
        prefs[profileKey(userId)].orEmpty().ifBlank {
          if (userId == GUEST_UID) prefs[KEY_LOCAL_PROFILE_JSON].orEmpty() else ""
        }
    if (raw.isBlank()) return null
    return try {
      val obj = JSONObject(raw)
      val pkgArray = obj.optJSONArray("blockedPackages")
      val pkgs =
          if (pkgArray != null) {
            buildList {
              for (i in 0 until pkgArray.length()) {
                val p = pkgArray.optString(i)
                if (p.isNotBlank()) add(p)
              }
            }
          } else {
            UserProfile.DEFAULT_BLOCKED_PACKAGES
          }
      UserProfile(
          userId = obj.optString("userId", userId),
          displayName = obj.optString("displayName", "Scholar"),
          firstName = obj.optString("firstName", ""),
          lastName = obj.optString("lastName", ""),
          dateOfBirth = obj.optString("dateOfBirth", "2008-05-15"),
          studentClass = obj.optString("studentClass", "JEE Aspirant"),
          avatarPreset = obj.optString("avatarPreset", "owl"),
          weeklyGoalMinutes = obj.optLong("weeklyGoalMinutes", 600L),
          pomodoroFocusMinutes = obj.optLong("pomodoroFocusMinutes", 25L),
          pomodoroBreakMinutes = obj.optLong("pomodoroBreakMinutes", 5L),
          totalXp = obj.optLong("totalXp", 0L),
          weeklyXp = obj.optLong("weeklyXp", 0L),
          streakDays = obj.optLong("streakDays", 1L),
          blockedPackages = pkgs.ifEmpty { UserProfile.DEFAULT_BLOCKED_PACKAGES },
          shareOnLeaderboard = obj.optBoolean("shareOnLeaderboard", true),
          twoFactorEnabled = obj.optBoolean("twoFactorEnabled", false),
          hasShieldPassword = obj.optBoolean("hasShieldPassword", false),
      )
    } catch (_: Exception) {
      null
    }
  }

  suspend fun saveLocalProfile(userId: String, profile: UserProfile) {
    val pkgArray = JSONArray().apply { profile.blockedPackages.forEach { put(it) } }
    val obj =
        JSONObject().apply {
          put("userId", userId)
          put("displayName", profile.displayName)
          put("firstName", profile.firstName)
          put("lastName", profile.lastName)
          put("dateOfBirth", profile.dateOfBirth)
          put("studentClass", profile.studentClass)
          put("avatarPreset", profile.avatarPreset)
          put("weeklyGoalMinutes", profile.weeklyGoalMinutes)
          put("pomodoroFocusMinutes", profile.pomodoroFocusMinutes)
          put("pomodoroBreakMinutes", profile.pomodoroBreakMinutes)
          put("totalXp", profile.totalXp)
          put("weeklyXp", profile.weeklyXp)
          put("streakDays", profile.streakDays)
          put("blockedPackages", pkgArray)
          put("shareOnLeaderboard", profile.shareOnLeaderboard)
          put("twoFactorEnabled", profile.twoFactorEnabled)
          put("hasShieldPassword", profile.hasShieldPassword)
        }
    dataStore.edit { prefs -> prefs[profileKey(userId)] = obj.toString() }
  }

  suspend fun loadLocalSecurityPii(userId: String, fallbackEmail: String = ""): UserSecurityPii {
    val raw = dataStore.data.first()[piiKey(userId)].orEmpty()
    if (raw.isBlank()) {
      return UserSecurityPii(userId = userId, email = fallbackEmail)
    }
    return try {
      val obj = JSONObject(raw)
      UserSecurityPii(
          userId = obj.optString("userId", userId),
          email = obj.optString("email", fallbackEmail).ifBlank { fallbackEmail },
          phoneNumber = obj.optString("phoneNumber", ""),
          totpSecret = obj.optString("totpSecret", ""),
          shieldPasswordHash = obj.optString("shieldPasswordHash", ""),
      )
    } catch (_: Exception) {
      UserSecurityPii(userId = userId, email = fallbackEmail)
    }
  }

  suspend fun saveLocalSecurityPii(userId: String, pii: UserSecurityPii) {
    val obj =
        JSONObject().apply {
          put("userId", userId)
          put("email", pii.email)
          put("phoneNumber", pii.phoneNumber)
          put("totpSecret", pii.totpSecret)
          put("shieldPasswordHash", pii.shieldPasswordHash)
        }
    dataStore.edit { prefs -> prefs[piiKey(userId)] = obj.toString() }
  }

  suspend fun loadLocalExams(userId: String): List<ExamReminder> {
    val prefs = dataStore.data.first()
    val raw =
        prefs[examsKey(userId)].orEmpty().ifBlank {
          if (userId == GUEST_UID) prefs[KEY_LOCAL_EXAMS_JSON].orEmpty() else ""
        }
    if (raw.isBlank()) return emptyList()
    return try {
      val array = JSONArray(raw)
      buildList {
        for (i in 0 until array.length()) {
          val obj = array.optJSONObject(i) ?: continue
          add(
              ExamReminder(
                  id = obj.optString("id"),
                  userId = obj.optString("userId", userId),
                  title = obj.optString("title"),
                  subject = obj.optString("subject"),
                  chapter = obj.optString("chapter"),
                  lectureName = obj.optString("lectureName"),
                  lectureUrl = obj.optString("lectureUrl"),
                  examDateMillis = obj.optLong("examDateMillis", 1L),
                  targetHours = obj.optLong("targetHours", 10L),
                  completedHours = obj.optDouble("completedHours", 0.0),
                  reminderMinutesBefore = obj.optLong("reminderMinutesBefore", 120L),
                  priority = obj.optString("priority", ExamReminder.PRIORITY_HIGH),
                  completed = obj.optBoolean("completed", false),
              )
          )
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  suspend fun saveLocalExams(userId: String, exams: List<ExamReminder>) {
    val array = JSONArray()
    exams.forEach { exam ->
      val obj =
          JSONObject().apply {
            put("id", exam.id)
            put("userId", userId)
            put("title", exam.title)
            put("subject", exam.subject)
            put("chapter", exam.chapter)
            put("lectureName", exam.lectureName)
            put("lectureUrl", exam.lectureUrl)
            put("examDateMillis", exam.examDateMillis)
            put("targetHours", exam.targetHours)
            put("completedHours", exam.completedHours)
            put("reminderMinutesBefore", exam.reminderMinutesBefore)
            put("priority", exam.priority)
            put("completed", exam.completed)
          }
      array.put(obj)
    }
    dataStore.edit { prefs -> prefs[examsKey(userId)] = array.toString() }
  }

  suspend fun loadLocalSessions(userId: String): List<StudySession> {
    val raw = dataStore.data.first()[sessionsKey(userId)].orEmpty()
    if (raw.isBlank()) return emptyList()
    return try {
      val array = JSONArray(raw)
      buildList {
        for (i in 0 until array.length()) {
          val obj = array.optJSONObject(i) ?: continue
          add(
              StudySession(
                  id = obj.optString("id"),
                  userId = obj.optString("userId", userId),
                  subject = obj.optString("subject"),
                  durationMinutes = obj.optLong("durationMinutes", 25L),
                  xpEarned = obj.optLong("xpEarned", 0L),
                  mode = obj.optString("mode", StudySession.MODE_POMODORO),
                  shieldEnabled = obj.optBoolean("shieldEnabled", true),
                  notes = obj.optString("notes", ""),
                  sessionDate = obj.optString("sessionDate", ""),
              )
          )
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  suspend fun saveLocalSessions(userId: String, sessions: List<StudySession>) {
    val array = JSONArray()
    sessions.take(200).forEach { session ->
      val obj =
          JSONObject().apply {
            put("id", session.id)
            put("userId", userId)
            put("subject", session.subject)
            put("durationMinutes", session.durationMinutes)
            put("xpEarned", session.xpEarned)
            put("mode", session.mode)
            put("shieldEnabled", session.shieldEnabled)
            put("notes", session.notes)
            put("sessionDate", session.sessionDate)
          }
      array.put(obj)
    }
    dataStore.edit { prefs -> prefs[sessionsKey(userId)] = array.toString() }
  }

  companion object {
    const val GUEST_UID = "guest_local_scholar"

    fun isMeaningfulProfile(profile: UserProfile?): Boolean {
      if (profile == null) return false
      return profile.firstName.isNotBlank() ||
          profile.totalXp > 0L ||
          profile.weeklyXp > 0L ||
          (profile.displayName.isNotBlank() && profile.displayName != "Scholar") ||
          profile.twoFactorEnabled ||
          profile.hasShieldPassword
    }

    private val KEY_THEME = stringPreferencesKey("theme_preference")
    private val KEY_SHIELD_ACTIVE = booleanPreferencesKey("shield_active")
    private val KEY_ACTIVE_SUBJECT = stringPreferencesKey("active_subject")
    private val KEY_SESSION_END_MS = longPreferencesKey("session_end_epoch_ms")
    private val KEY_BLOCKED_PACKAGES = stringSetPreferencesKey("blocked_packages")
    private val KEY_SHIELD_PW_HASH = stringPreferencesKey("shield_pw_hash")
    private val KEY_CACHED_UID = stringPreferencesKey("cached_uid")
    private val KEY_LAST_BLOCKED_PKG = stringPreferencesKey("last_blocked_pkg")
    private val KEY_2FA_VERIFIED_UID = stringPreferencesKey("two_factor_verified_uid")
    private val KEY_GUEST_MODE = booleanPreferencesKey("guest_mode")
    private val KEY_ACTIVE_LOCAL_UID = stringPreferencesKey("active_local_uid")
    private val KEY_SAVED_SESSION_EMAIL = stringPreferencesKey("saved_session_email")
    private val KEY_SAVED_SESSION_NAME = stringPreferencesKey("saved_session_name")
    private val KEY_LOCAL_PROFILE_JSON = stringPreferencesKey("local_profile_json")
    private val KEY_LOCAL_EXAMS_JSON = stringPreferencesKey("local_exams_json")
  }
}
