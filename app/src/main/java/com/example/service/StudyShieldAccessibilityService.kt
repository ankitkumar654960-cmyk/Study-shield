package com.example.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.MainActivity
import com.example.data.local.LocalPrefsStore
import com.example.data.local.ShieldRuntimeState
import com.example.data.local.ShieldStateHolder
import com.example.data.model.DistractingAppCatalog
import com.example.notifications.StudyNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class StudyShieldAccessibilityService : AccessibilityService() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val mainHandler = Handler(Looper.getMainLooper())
  private lateinit var prefsStore: LocalPrefsStore
  private var windowManager: WindowManager? = null
  private var overlayView: View? = null
  private var overlayTitleView: TextView? = null
  private var overlaySubtitleView: TextView? = null
  private var currentOverlayPkg: String? = null

  @Volatile private var hydrated = false
  @Volatile private var lastDismissedAtMs: Long = 0L
  @Volatile private var lastDismissedPkg: String? = null

  override fun onServiceConnected() {
    super.onServiceConnected()
    windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
    prefsStore = LocalPrefsStore(applicationContext)
    serviceScope.launch {
      prefsStore.shieldRuntimeState.collect { state ->
        hydrated = true
        if (!state.isShieldActive ||
            (state.sessionEndEpochMs > 0L &&
                System.currentTimeMillis() > state.sessionEndEpochMs)) {
          mainHandler.post { removeOverlay() }
        }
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
    if (pkg.isBlank()) return

    if (pkg == packageName && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
      mainHandler.post { removeOverlay() }
      return
    }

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
    if (pkg == packageName || pkg == "com.android.systemui") return

    if (!runtimeState.isShieldActive) {
      mainHandler.post { removeOverlay() }
      return
    }

    // If session timer expired naturally, auto-release shield
    if (runtimeState.sessionEndEpochMs > 0L &&
        System.currentTimeMillis() > runtimeState.sessionEndEpochMs) {
      mainHandler.post { removeOverlay() }
      serviceScope.launch { prefsStore.setShieldActive(false) }
      return
    }

    if (pkg !in runtimeState.blockedPackages) return

    val now = System.currentTimeMillis()
    if (pkg == lastDismissedPkg && now - lastDismissedAtMs < DISMISS_COOLDOWN_MS) return

    val appLabel = DistractingAppCatalog.labelForPackage(pkg)
    mainHandler.post {
      val shown = showOrUpdateOverlay(pkg, appLabel, runtimeState.activeSubject)
      // Immediately send distracting app to home so video/audio playback pauses underneath.
      performGlobalAction(GLOBAL_ACTION_HOME)
      if (!shown) {
        serviceScope.launch { prefsStore.recordBlockedAttempt(pkg) }
        StudyNotificationHelper.showLocalNotification(
            context = applicationContext,
            channelId = StudyNotificationHelper.CHANNEL_TIMER,
            notificationId = 5001,
            title = "$appLabel Blocked by StudyShield",
            body =
                "Focus session active (${runtimeState.activeSubject}). Tap to return to StudyShield.",
        )
      }
    }
  }

  private fun showOrUpdateOverlay(pkg: String, appLabel: String, activeSubject: String): Boolean {
    val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)?.also {
      windowManager = it
    } ?: return false

    val titleText = "$appLabel Blocked"
    val subtitleText =
        "StudyShield Focus Lock is active for $activeSubject. Stay focused or enter your password to unlock."

    if (overlayView != null) {
      currentOverlayPkg = pkg
      overlayTitleView?.text = titleText
      overlaySubtitleView?.text = subtitleText
      return true
    }

    val root = buildOverlayView(titleText, subtitleText)
    val params =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE,
        ).apply {
          gravity = Gravity.CENTER
        }

    return try {
      wm.addView(root, params)
      overlayView = root
      currentOverlayPkg = pkg
      root.requestFocus()
      true
    } catch (_: Exception) {
      overlayView = null
      currentOverlayPkg = null
      false
    }
  }

  private fun buildOverlayView(titleText: String, subtitleText: String): View {
    val root =
        FrameLayout(this).apply {
          setBackgroundColor(Color.parseColor("#0B1020"))
          isFocusableInTouchMode = true
          isClickable = true
          setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
              dismissOverlayAndGoHome()
              true
            } else {
              false
            }
          }
        }

    val card =
        LinearLayout(this).apply {
          orientation = LinearLayout.VERTICAL
          gravity = Gravity.CENTER_HORIZONTAL
          setPadding(dp(24), dp(28), dp(24), dp(24))
          background =
              GradientDrawable().apply {
                setColor(Color.parseColor("#161F38"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#31426E"))
              }
        }

    val badge =
        TextView(this).apply {
          text = "SHIELD ACTIVE"
          setTextColor(Color.parseColor("#A5B4FC"))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          setTypeface(typeface, Typeface.BOLD)
          setPadding(dp(14), dp(6), dp(14), dp(6))
          background =
              GradientDrawable().apply {
                setColor(Color.parseColor("#253057"))
                cornerRadius = dp(99).toFloat()
              }
        }

    val titleView =
        TextView(this).apply {
          text = titleText
          setTextColor(Color.WHITE)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
          setTypeface(typeface, Typeface.BOLD)
          gravity = Gravity.CENTER
          setPadding(0, dp(16), 0, dp(10))
        }
    overlayTitleView = titleView

    val subtitleView =
        TextView(this).apply {
          text = subtitleText
          setTextColor(Color.parseColor("#CBD5E1"))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
          gravity = Gravity.CENTER
          setPadding(0, 0, 0, dp(24))
        }
    overlaySubtitleView = subtitleView

    val backButton =
        Button(this).apply {
          text = "Back to Study"
          isAllCaps = false
          setTextColor(Color.WHITE)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
          setTypeface(typeface, Typeface.BOLD)
          minHeight = dp(52)
          background =
              GradientDrawable().apply {
                setColor(Color.parseColor("#4F46E5"))
                cornerRadius = dp(14).toFloat()
              }
          setOnClickListener {
            openStudyShield(openPasswordExit = false)
          }
        }

    val unlockButton =
        Button(this).apply {
          text = "Exit with Password"
          isAllCaps = false
          setTextColor(Color.parseColor("#E2E8F0"))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
          minHeight = dp(48)
          background =
              GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#475569"))
              }
          setOnClickListener {
            openStudyShield(openPasswordExit = true)
          }
        }

    val btnParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    val unlockParams =
        LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            .apply { topMargin = dp(12) }

    card.addView(badge)
    card.addView(titleView)
    card.addView(subtitleView)
    card.addView(backButton, btnParams)
    card.addView(unlockButton, unlockParams)

    val cardParams =
        FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
            .apply {
              leftMargin = dp(24)
              rightMargin = dp(24)
            }
    root.addView(card, cardParams)
    return root
  }

  private fun dismissOverlayAndGoHome() {
    val pkg = currentOverlayPkg
    lastDismissedPkg = pkg
    lastDismissedAtMs = System.currentTimeMillis()
    removeOverlay()
    performGlobalAction(GLOBAL_ACTION_HOME)
  }

  private fun openStudyShield(openPasswordExit: Boolean) {
    val pkg = currentOverlayPkg
    lastDismissedPkg = pkg
    lastDismissedAtMs = System.currentTimeMillis()
    removeOverlay()
    serviceScope.launch { prefsStore.recordBlockedAttempt(null) }
    val intent =
        Intent(this, MainActivity::class.java).apply {
          addFlags(
              Intent.FLAG_ACTIVITY_NEW_TASK or
                  Intent.FLAG_ACTIVITY_SINGLE_TOP or
                  Intent.FLAG_ACTIVITY_CLEAR_TOP
          )
          if (openPasswordExit) {
            putExtra(EXTRA_OPEN_PASSWORD_EXIT, true)
          }
        }
    try {
      startActivity(intent)
    } catch (_: Exception) {
      performGlobalAction(GLOBAL_ACTION_HOME)
    }
  }

  private fun removeOverlay() {
    val view = overlayView ?: return
    overlayView = null
    overlayTitleView = null
    overlaySubtitleView = null
    currentOverlayPkg = null
    try {
      windowManager?.removeViewImmediate(view)
    } catch (_: Exception) {
      try {
        windowManager?.removeView(view)
      } catch (_: Exception) {
      }
    }
  }

  private fun dp(value: Int): Int {
    return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        )
        .toInt()
  }

  override fun onInterrupt() {
    mainHandler.post { removeOverlay() }
  }

  override fun onDestroy() {
    mainHandler.post { removeOverlay() }
    super.onDestroy()
    serviceScope.cancel()
  }

  companion object {
    const val EXTRA_BLOCKED_PACKAGE = "extra_blocked_package"
    const val EXTRA_OPEN_PASSWORD_EXIT = "extra_open_password_exit"
    private const val DISMISS_COOLDOWN_MS = 1000L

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
