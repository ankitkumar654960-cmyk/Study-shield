package com.example.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import com.example.MainActivity
import com.example.data.local.LocalPrefsStore
import com.example.data.local.ShieldRuntimeState
import com.example.data.local.ShieldStateHolder
import com.example.notifications.StudyNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class StudyShieldAccessibilityService : AccessibilityService() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private lateinit var prefsStore: LocalPrefsStore
  @Volatile private var hydrated = false
  @Volatile private var lastInterceptedPkg: String? = null
  @Volatile private var lastInterceptedAtMs: Long = 0L

  override fun onServiceConnected() {
    super.onServiceConnected()
    prefsStore = LocalPrefsStore(applicationContext)
    serviceScope.launch {
      prefsStore.shieldRuntimeState.collect {
        hydrated = true
      }
    }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    val eventType = event.eventType
    if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
        eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
      return
    }
    val pkg = event.packageName?.toString() ?: return
    if (pkg.isBlank() || pkg == packageName) return

    if (!hydrated && ::prefsStore.isInitialized) {
      serviceScope.launch {
        val loaded = prefsStore.shieldRuntimeState.first()
        hydrated = true
        evaluateAndBlock(pkg, loaded)
      }
      return
    }

    evaluateAndBlock(pkg, ShieldStateHolder.state.value)
  }

  private fun evaluateAndBlock(pkg: String, runtimeState: ShieldRuntimeState) {
    if (!runtimeState.isShieldActive) return

    // If session timer expired naturally, auto-release shield
    if (runtimeState.sessionEndEpochMs > 0L &&
        System.currentTimeMillis() > runtimeState.sessionEndEpochMs) {
      serviceScope.launch { prefsStore.setShieldActive(false) }
      return
    }

    if (pkg !in runtimeState.blockedPackages) return

    val now = System.currentTimeMillis()
    if (pkg == lastInterceptedPkg && now - lastInterceptedAtMs < BLOCK_COOLDOWN_MS) return
    lastInterceptedPkg = pkg
    lastInterceptedAtMs = now

    serviceScope.launch { prefsStore.recordBlockedAttempt(pkg) }

    // Exit the distracting app immediately even when Android restricts background activity launch
    performGlobalAction(GLOBAL_ACTION_HOME)

    val blockIntent =
        Intent(this, MainActivity::class.java).apply {
          addFlags(
              Intent.FLAG_ACTIVITY_NEW_TASK or
                  Intent.FLAG_ACTIVITY_SINGLE_TOP or
                  Intent.FLAG_ACTIVITY_CLEAR_TOP
          )
          putExtra(EXTRA_BLOCKED_PACKAGE, pkg)
        }
    try {
      startActivity(blockIntent)
    } catch (_: Exception) {
      StudyNotificationHelper.showLocalNotification(
          context = applicationContext,
          channelId = StudyNotificationHelper.CHANNEL_TIMER,
          notificationId = 5001,
          title = "Focus Shield Active",
          body = "Blocked distracting app during your ${runtimeState.activeSubject} session. Tap to return.",
      )
    }
  }

  override fun onInterrupt() {}

  override fun onDestroy() {
    super.onDestroy()
    serviceScope.cancel()
  }

  companion object {
    const val EXTRA_BLOCKED_PACKAGE = "extra_blocked_package"
    private const val BLOCK_COOLDOWN_MS = 1200L

    fun isServiceEnabled(context: Context): Boolean {
      val expectedComponent =
          ComponentName(context, StudyShieldAccessibilityService::class.java)
      val enabledServices =
          Settings.Secure.getString(
              context.contentResolver,
              Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
          ) ?: return false
      return enabledServices.split(':').any { entry ->
        val trimmed = entry.trim()
        val parsed = ComponentName.unflattenFromString(trimmed)
        parsed == expectedComponent ||
            trimmed.equals(expectedComponent.flattenToString(), ignoreCase = true) ||
            trimmed.equals(expectedComponent.flattenToShortString(), ignoreCase = true)
      }
    }
  }
}
