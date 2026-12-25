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
import com.example.data.model.UserProfile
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

  val isGuestMode: Flow<Boolean> =
      dataStore.data.map { prefs -> prefs[KEY_GUEST_MODE] ?: false }

  val isGuestModeOrNull: Flow<Boolean?> =
      dataStore.data.map { prefs -> prefs[KEY_GUEST_MODE] ?: false }

  val savedSessionEmail: Flow<String?> =
      dataStore.data.map { prefs -> prefs[KEY_SAVED_SESSION_EMAIL] }

  val savedSessionName: Flow<String?> =
      dataStore.data.map { prefs -> prefs[KEY_SAVED_SESSION_NAME] }

  suspend fun setGuestMode(guest: Boolean) {
    dataStore.edit { prefs ->
      prefs[KEY_GUEST_MODE] = guest
      if (!guest) {
        prefs.remove(KEY_SAVED_SESSION_EMAIL)
        prefs.remove(KEY_SAVED_SESSION_NAME)
      }
    }
  }

  suspend fun saveLocalSession(email: String, displayName: String) {
    dataStore.edit { prefs ->
      prefs[KEY_GUEST_MODE] = true
      if (email.isNotBlank()) prefs[KEY_SAVED_SESSION_EMAIL] = email.trim()
      if (displayName.isNotBlank()) prefs[KEY_SAVED_SESSION_NAME] = displayName.trim()
    }
  }

  suspend fun loadLocalProfile(): UserProfile? {
    val raw = dataStore.data.first()[KEY_LOCAL_PROFILE_JSON].orEmpty()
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
          userId = obj.optString("userId", "guest_local_scholar"),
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

  suspend fun saveLocalProfile(profile: UserProfile) {
    val pkgArray = JSONArray().apply { profile.blockedPackages.forEach { put(it) } }
    val obj =
        JSONObject().apply {
          put("userId", profile.userId)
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
    dataStore.edit { prefs -> prefs[KEY_LOCAL_PROFILE_JSON] = obj.toString() }
  }

  suspend fun loadLocalExams(): List<ExamReminder> {
    val raw = dataStore.data.first()[KEY_LOCAL_EXAMS_JSON].orEmpty()
    if (raw.isBlank()) return emptyList()
    return try {
      val array = JSONArray(raw)
      buildList {
        for (i in 0 until array.length()) {
          val obj = array.optJSONObject(i) ?: continue
          add(
              ExamReminder(
                  id = obj.optString("id"),
                  userId = obj.optString("userId"),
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

  suspend fun saveLocalExams(exams: List<ExamReminder>) {
    val array = JSONArray()
    exams.forEach { exam ->
      val obj =
          JSONObject().apply {
            put("id", exam.id)
            put("userId", exam.userId)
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
    dataStore.edit { prefs -> prefs[KEY_LOCAL_EXAMS_JSON] = array.toString() }
  }

  private companion object {
    val KEY_THEME = stringPreferencesKey("theme_preference")
    val KEY_SHIELD_ACTIVE = booleanPreferencesKey("shield_active")
    val KEY_ACTIVE_SUBJECT = stringPreferencesKey("active_subject")
    val KEY_SESSION_END_MS = longPreferencesKey("session_end_epoch_ms")
    val KEY_BLOCKED_PACKAGES = stringSetPreferencesKey("blocked_packages")
    val KEY_SHIELD_PW_HASH = stringPreferencesKey("shield_pw_hash")
    val KEY_CACHED_UID = stringPreferencesKey("cached_uid")
    val KEY_LAST_BLOCKED_PKG = stringPreferencesKey("last_blocked_pkg")
    val KEY_2FA_VERIFIED_UID = stringPreferencesKey("two_factor_verified_uid")
    val KEY_GUEST_MODE = booleanPreferencesKey("guest_mode")
    val KEY_SAVED_SESSION_EMAIL = stringPreferencesKey("saved_session_email")
    val KEY_SAVED_SESSION_NAME = stringPreferencesKey("saved_session_name")
    val KEY_LOCAL_PROFILE_JSON = stringPreferencesKey("local_profile_json")
    val KEY_LOCAL_EXAMS_JSON = stringPreferencesKey("local_exams_json")
  }
}
