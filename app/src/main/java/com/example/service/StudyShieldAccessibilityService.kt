package com.example.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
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
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ShieldServiceDiagnostics(
    val isConnected: Boolean = false,
    val lastDetectedPackage: String = "",
    val lastBlockStatus: String = "Waiting for active focus session",
    val lastOverlayType: String = "",
)

class StudyShieldAccessibilityService : AccessibilityService() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val mainHandler = Handler(Looper.getMainLooper())
  private lateinit var prefsStore: LocalPrefsStore
  private var overlayWindowManager: WindowManager? = null
  private var overlayView: View? = null
  private var overlayTitleView: TextView? = null
  private var overlaySubtitleView: TextView? = null
  private var overlayBadgeView: TextView? = null
  private var currentOverlayPkg: String? = null
  private var watchdogJob: Job? = null
  private var audioFocusRequest: AudioFocusRequest? = null

  @Volatile private var hydrated = false
  @Volatile private var lastEventCheckMs: Long = 0L
  @Volatile private var lastDismissedAtMs: Long = 0L
  @Volatile private var lastDismissedPkg: String? = null

  override fun onServiceConnected() {
    super.onServiceConnected()
    _diagnostics.value =
        _diagnostics.value.copy(
            isConnected = true,
            lastBlockStatus = "Shield service connected and ready",
        )
    prefsStore = LocalPrefsStore(applicationContext)
    serviceScope.launch {
      prefsStore.shieldRuntimeState.collect { state ->
        hydrated = true
        if (state.isShieldActive && !isSessionExpired(state)) {
          startWatchdog()
          // Immediately check if user already has a blocked app open when starting timer
          mainHandler.post { scanActiveWindows(state) }
        } else {
          stopWatchdog()
          mainHandler.post { removeOverlay() }
          if (state.isShieldActive && isSessionExpired(state)) {
            prefsStore.setShieldActive(false)
          }
        }
      }
    }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    val eventType = event.eventType
    if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
        eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
        eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
      return
    }

    val now = System.currentTimeMillis()
    if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
        now - lastEventCheckMs < CONTENT_EVENT_THROTTLE_MS) {
      return
    }
    lastEventCheckMs = now

    val eventPkg = event.packageName?.toString()?.trim().orEmpty()
    if (eventPkg == packageName && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
      mainHandler.post { removeOverlay() }
      return
    }

    if (!hydrated && ::prefsStore.isInitialized) {
      serviceScope.launch {
        val loaded = prefsStore.shieldRuntimeState.first()
        hydrated = true
        evaluateCurrentContext(eventPkg, loaded)
      }
      return
    }

    evaluateCurrentContext(eventPkg, ShieldStateHolder.state.value)
  }

  private fun startWatchdog() {
    if (watchdogJob?.isActive == true) return
    watchdogJob =
        serviceScope.launch {
          while (isActive) {
            val state = ShieldStateHolder.state.value
            if (!state.isShieldActive) {
              mainHandler.post { removeOverlay() }
              break
            }
            if (isSessionExpired(state)) {
              mainHandler.post { removeOverlay() }
              prefsStore.setShieldActive(false)
              break
            }
            mainHandler.post { scanActiveWindows(state) }
            delay(WATCHDOG_INTERVAL_MS)
          }
        }
  }

  private fun stopWatchdog() {
    watchdogJob?.cancel()
    watchdogJob = null
  }

  private fun isSessionExpired(state: ShieldRuntimeState): Boolean {
    return state.sessionEndEpochMs > 0L && System.currentTimeMillis() > state.sessionEndEpochMs
  }

  private fun evaluateCurrentContext(eventPkg: String, runtimeState: ShieldRuntimeState) {
    if (!runtimeState.isShieldActive) {
      mainHandler.post { removeOverlay() }
      return
    }
    if (isSessionExpired(runtimeState)) {
      mainHandler.post { removeOverlay() }
      serviceScope.launch { prefsStore.setShieldActive(false) }
      return
    }

    if (eventPkg.isNotBlank() && isPackageBlocked(eventPkg, runtimeState.blockedPackages)) {
      blockPackage(eventPkg, runtimeState)
      return
    }

    // Fallback: inspect active window & interactive windows (catches null eventPkg, PiP, split screen, Recents)
    mainHandler.post { scanActiveWindows(runtimeState) }
  }

  private fun scanActiveWindows(runtimeState: ShieldRuntimeState) {
    if (!runtimeState.isShieldActive || isSessionExpired(runtimeState)) {
      removeOverlay()
      return
    }

    val detectedBlocked = findVisibleBlockedPackage(runtimeState.blockedPackages)
    if (detectedBlocked != null) {
      blockPackage(detectedBlocked, runtimeState)
      return
    }

    // Update live timer badge if overlay is still showing
    if (overlayView != null) {
      overlayBadgeView?.text = formatBadgeText(runtimeState)
    }

    // If StudyShield itself is the active root window, make sure overlay is hidden
    val activePkg =
        try {
          rootInActiveWindow?.packageName?.toString()?.trim().orEmpty()
        } catch (_: Exception) {
          ""
        }
    if (activePkg == packageName) {
      removeOverlay()
    }
  }

  private fun findVisibleBlockedPackage(blockedPackages: Set<String>): String? {
    if (blockedPackages.isEmpty()) return null
    try {
      val rootPkg = rootInActiveWindow?.packageName?.toString()?.trim().orEmpty()
      if (rootPkg.isNotBlank() && isPackageBlocked(rootPkg, blockedPackages)) {
        return rootPkg
      }
    } catch (_: Exception) {
    }

    try {
      val activeWindows = windows ?: return null
      for (window in activeWindows) {
        val pkg = window.root?.packageName?.toString()?.trim().orEmpty()
        if (pkg.isNotBlank() && isPackageBlocked(pkg, blockedPackages)) {
          return pkg
        }
      }
    } catch (_: Exception) {
    }
    return null
  }

  private fun isPackageBlocked(pkg: String, blockedPackages: Set<String>): Boolean {
    val cleanPkg = pkg.trim().lowercase(Locale.US)
    if (cleanPkg.isBlank() ||
        cleanPkg == packageName.lowercase(Locale.US) ||
        cleanPkg == "com.android.systemui" ||
        cleanPkg == "com.android.settings") {
      return false
    }
    return blockedPackages.any { blocked ->
      val cleanBlocked = blocked.trim().lowercase(Locale.US)
      cleanBlocked.isNotBlank() && cleanPkg == cleanBlocked
    }
  }

  private fun blockPackage(pkg: String, runtimeState: ShieldRuntimeState) {
    val now = System.currentTimeMillis()
    if (pkg == lastDismissedPkg && now - lastDismissedAtMs < DISMISS_COOLDOWN_MS) return

    val appLabel = DistractingAppCatalog.labelForPackage(pkg)
    _diagnostics.value =
        _diagnostics.value.copy(
            isConnected = true,
            lastDetectedPackage = pkg,
        )

    mainHandler.post {
      requestBriefAudioDuckToPauseVideo()
      val overlayResult = showOrUpdateOverlay(pkg, appLabel, runtimeState)
      // Always send distracting app back to Home immediately so video playback pauses underneath.
      val homeSent = performGlobalAction(GLOBAL_ACTION_HOME)

      // Secondary check 350ms later in case OEM launcher animated slowly or app ignored first HOME.
      mainHandler.postDelayed(
          {
            val current = ShieldStateHolder.state.value
            if (current.isShieldActive && !isSessionExpired(current)) {
              val stillBlocked = findVisibleBlockedPackage(current.blockedPackages)
              if (stillBlocked != null) {
                performGlobalAction(GLOBAL_ACTION_HOME)
                showOrUpdateOverlay(
                    stillBlocked,
                    DistractingAppCatalog.labelForPackage(stillBlocked),
                    current,
                )
              }
            }
          },
          350L,
      )

      if (overlayResult != null) {
        _diagnostics.value =
            _diagnostics.value.copy(
                lastOverlayType = overlayResult,
                lastBlockStatus = "Blocked $appLabel via $overlayResult",
            )
      } else {
        _diagnostics.value =
            _diagnostics.value.copy(
                lastOverlayType = "none",
                lastBlockStatus =
                    "Sent HOME ($homeSent) for $appLabel, overlay denied — enable Display Over Apps",
            )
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

  private fun requestBriefAudioDuckToPauseVideo() {
    try {
      val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val req =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener {}
                .build()
        audioFocusRequest = req
        audioManager.requestAudioFocus(req)
        mainHandler.postDelayed(
            {
              try {
                audioManager.abandonAudioFocusRequest(req)
              } catch (_: Exception) {
              }
            },
            1000L,
        )
      } else {
        @Suppress("DEPRECATION")
        audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
      }
    } catch (_: Exception) {
    }
  }

  private fun showOrUpdateOverlay(
      pkg: String,
      appLabel: String,
      runtimeState: ShieldRuntimeState,
  ): String? {
    val badgeText = formatBadgeText(runtimeState)
    val titleText = "$appLabel Blocked"
    val subtitleText =
        "StudyShield Focus Lock is active for ${runtimeState.activeSubject}. Return to study or enter your password to unlock."

    if (overlayView != null) {
      currentOverlayPkg = pkg
      overlayBadgeView?.text = badgeText
      overlayTitleView?.text = titleText
      overlaySubtitleView?.text = subtitleText
      return _diagnostics.value.lastOverlayType.ifBlank { "active_overlay" }
    }

    // Attempt 1: TYPE_ACCESSIBILITY_OVERLAY (zero extra permission needed)
    val accessWm = getSystemService(WINDOW_SERVICE) as? WindowManager
    if (accessWm != null &&
        tryAttachOverlay(
            wm = accessWm,
            windowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            badgeText = badgeText,
            titleText = titleText,
            subtitleText = subtitleText,
        )) {
      currentOverlayPkg = pkg
      return "Accessibility Overlay"
    }

    // Attempt 2: TYPE_APPLICATION_OVERLAY (if user granted Display Over Apps backup permission)
    if (canDrawOverlays(this)) {
      val appWm = applicationContext.getSystemService(WINDOW_SERVICE) as? WindowManager
      if (appWm != null &&
          Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
          tryAttachOverlay(
              wm = appWm,
              windowType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
              badgeText = badgeText,
              titleText = titleText,
              subtitleText = subtitleText,
          )) {
        currentOverlayPkg = pkg
        return "App Overlay"
      }
    }

    return null
  }

  private fun tryAttachOverlay(
      wm: WindowManager,
      windowType: Int,
      badgeText: String,
      titleText: String,
      subtitleText: String,
  ): Boolean {
    val root = buildOverlayView(badgeText, titleText, subtitleText)
    val params =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
          gravity = Gravity.CENTER
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitInsetsTypes = 0
          }
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
          }
        }
    return try {
      wm.addView(root, params)
      overlayWindowManager = wm
      overlayView = root
      root.requestFocus()
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed to attach overlay type=$windowType: ${e.message}")
      false
    }
  }

  private fun formatBadgeText(runtimeState: ShieldRuntimeState): String {
    val remainingMs = (runtimeState.sessionEndEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
    if (runtimeState.sessionEndEpochMs <= 0L || remainingMs <= 0L) {
      return "SHIELD ACTIVE"
    }
    val totalSeconds = remainingMs / 1000L
    val mins = totalSeconds / 60L
    val secs = totalSeconds % 60L
    return String.format(Locale.US, "SHIELD ACTIVE • %02d:%02d LEFT", mins, secs)
  }

  private fun buildOverlayView(
      badgeText: String,
      titleText: String,
      subtitleText: String,
  ): View {
    val root =
        FrameLayout(this).apply {
          setBackgroundColor(Color.parseColor("#EE0B1020"))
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
                setStroke(dp(1), Color.parseColor("#3B4E80"))
              }
        }

    val badge =
        TextView(this).apply {
          text = badgeText
          setTextColor(Color.parseColor("#C7D2FE"))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          setTypeface(typeface, Typeface.BOLD)
          setPadding(dp(14), dp(6), dp(14), dp(6))
          background =
              GradientDrawable().apply {
                setColor(Color.parseColor("#253057"))
                cornerRadius = dp(99).toFloat()
              }
        }
    overlayBadgeView = badge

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
          setOnClickListener { openStudyShield(openPasswordExit = false) }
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
          setOnClickListener { openStudyShield(openPasswordExit = true) }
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
    val wm = overlayWindowManager
    overlayView = null
    overlayWindowManager = null
    overlayBadgeView = null
    overlayTitleView = null
    overlaySubtitleView = null
    currentOverlayPkg = null
    try {
      wm?.removeViewImmediate(view)
    } catch (_: Exception) {
      try {
        wm?.removeView(view)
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

  override fun onUnbind(intent: Intent?): Boolean {
    stopWatchdog()
    mainHandler.post { removeOverlay() }
    _diagnostics.value =
        _diagnostics.value.copy(
            isConnected = false,
            lastBlockStatus = "Accessibility service disconnected — toggle OFF/ON",
        )
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    stopWatchdog()
    mainHandler.post { removeOverlay() }
    _diagnostics.value = _diagnostics.value.copy(isConnected = false)
    super.onDestroy()
    serviceScope.cancel()
  }

  companion object {
    private const val TAG = "StudyShieldBlocker"
    const val EXTRA_BLOCKED_PACKAGE = "extra_blocked_package"
    const val EXTRA_OPEN_PASSWORD_EXIT = "extra_open_password_exit"
    private const val DISMISS_COOLDOWN_MS = 1200L
    private const val CONTENT_EVENT_THROTTLE_MS = 250L
    private const val WATCHDOG_INTERVAL_MS = 500L

    private val _diagnostics = MutableStateFlow(ShieldServiceDiagnostics())
    val diagnostics: StateFlow<ShieldServiceDiagnostics> = _diagnostics.asStateFlow()

    fun canDrawOverlays(context: Context): Boolean {
      return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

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
