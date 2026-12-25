package com.example.ui.components

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.util.StudyUrlUtils

private fun Context?.findActivity(): Activity? {
  var current = this
  while (current is ContextWrapper) {
    if (current is Activity) return current
    current = current.baseContext
  }
  return null
}

private fun updateSystemBars(window: Window?, hideBars: Boolean) {
  if (window == null) return
  val controller = WindowCompat.getInsetsController(window, window.decorView)
  if (hideBars) {
    controller.systemBarsBehavior =
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    controller.hide(WindowInsetsCompat.Type.systemBars())
  } else {
    controller.show(WindowInsetsCompat.Type.systemBars())
  }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppStudyBrowserDialog(
    url: String,
    title: String,
    onDismiss: () -> Unit,
) {
  val context = LocalContext.current
  val activity = remember(context) { context.findActivity() }
  val originalOrientation =
      remember(activity) {
        activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
      }
  val configuration = LocalConfiguration.current
  val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

  val resolvedUrl = remember(url) { StudyUrlUtils.toInAppBrowserUrl(url) }
  var webViewRef by remember { mutableStateOf<WebView?>(null) }
  var customView by remember { mutableStateOf<View?>(null) }
  var customViewCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
  var lockedLandscape by remember { mutableStateOf(false) }

  Dialog(
      onDismissRequest = onDismiss,
      properties =
          DialogProperties(
              usePlatformDefaultWidth = false,
              decorFitsSystemWindows = false,
          ),
  ) {
    val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window

    val exitFullscreen: () -> Unit = {
      val callback = customViewCallback
      customView = null
      customViewCallback = null
      try {
        callback?.onCustomViewHidden()
      } catch (_: Exception) {
      }
      if (!lockedLandscape) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
      }
      updateSystemBars(dialogWindow, hideBars = lockedLandscape || isLandscape)
      updateSystemBars(activity?.window, hideBars = lockedLandscape || isLandscape)
    }

    val toggleRotation: () -> Unit = {
      val nextLandscape = !isLandscape
      lockedLandscape = nextLandscape
      activity?.requestedOrientation =
          if (nextLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
          } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
          }
      updateSystemBars(dialogWindow, hideBars = nextLandscape || customView != null)
      updateSystemBars(activity?.window, hideBars = nextLandscape || customView != null)
    }

    DisposableEffect(activity, dialogWindow) {
      onDispose {
        try {
          customViewCallback?.onCustomViewHidden()
        } catch (_: Exception) {
        }
        customView = null
        customViewCallback = null
        updateSystemBars(dialogWindow, hideBars = false)
        updateSystemBars(activity?.window, hideBars = false)
        activity?.requestedOrientation = originalOrientation
        webViewRef?.onPause()
        webViewRef?.destroy()
        webViewRef = null
      }
    }

    BackHandler(enabled = true) {
      when {
        customView != null -> exitFullscreen()
        webViewRef?.canGoBack() == true -> webViewRef?.goBack()
        else -> onDismiss()
      }
    }

    val fullBleed = isLandscape || customView != null

    Surface(
        modifier =
            Modifier.fillMaxSize()
                .then(if (fullBleed) Modifier else Modifier.safeDrawingPadding().padding(10.dp)),
        shape = if (fullBleed) RoundedCornerShape(0.dp) else RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
      Column(modifier = Modifier.fillMaxSize()) {
        if (customView == null && !isLandscape) {
          Card(
              shape = RoundedCornerShape(0.dp),
              colors =
                  CardDefaults.cardColors(
                      containerColor = MaterialTheme.colorScheme.primaryContainer
                  ),
              modifier = Modifier.fillMaxWidth(),
          ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                Text(
                    text = title.ifBlank { "In-App Study Browser" },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                )
                val subtitleUrl =
                    if (StudyUrlUtils.isYouTubeUrl(url)) "Ad-Free via SkipCut • $resolvedUrl"
                    else StudyUrlUtils.normalizeUrl(url).ifBlank { url }
                Text(
                    text = subtitleUrl,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    maxLines = 1,
                )
              }
              Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = toggleRotation,
                    modifier = Modifier.testTag("rotate_study_browser_button"),
                ) {
                  Icon(
                      Icons.Filled.ScreenRotation,
                      contentDescription = "Rotate video to landscape",
                      tint = MaterialTheme.colorScheme.onPrimaryContainer,
                  )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_study_browser_button"),
                ) {
                  Icon(
                      Icons.Filled.Close,
                      contentDescription = "Close Browser",
                      tint = MaterialTheme.colorScheme.onPrimaryContainer,
                  )
                }
              }
            }
          }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth().background(ComposeColor.Black)) {
          // Keep WebView mounted so video playback continues seamlessly when entering/exiting fullscreen.
          AndroidView(
              factory = { viewContext ->
                WebView(viewContext).apply {
                  layoutParams =
                      ViewGroup.LayoutParams(
                          ViewGroup.LayoutParams.MATCH_PARENT,
                          ViewGroup.LayoutParams.MATCH_PARENT,
                      )
                  setBackgroundColor(Color.BLACK)
                  settings.javaScriptEnabled = true
                  settings.domStorageEnabled = true
                  settings.loadWithOverviewMode = true
                  settings.useWideViewPort = true
                  settings.mediaPlaybackRequiresUserGesture = false
                  settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                  settings.setSupportZoom(true)
                  settings.builtInZoomControls = true
                  settings.displayZoomControls = false
                  settings.setSupportMultipleWindows(false)
                  CookieManager.getInstance().setAcceptCookie(true)
                  CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                  val originalYouTubeUrl =
                      StudyUrlUtils.normalizeUrl(url).takeIf { StudyUrlUtils.isYouTubeUrl(it) }
                  var autoSubmittedSkipCut = false
                  webViewClient =
                      object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                          val targetUri = request?.url ?: return false
                          val scheme = targetUri.scheme?.lowercase().orEmpty()
                          if (scheme != "http" && scheme != "https") {
                            return true
                          }
                          val targetStr = targetUri.toString()
                          val rewritten = StudyUrlUtils.toInAppBrowserUrl(targetStr)
                          if (rewritten != targetStr &&
                              StudyUrlUtils.isYouTubeUrl(targetStr) &&
                              view != null) {
                            view.loadUrl(rewritten)
                            return true
                          }
                          return false
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                          super.onPageFinished(view, loadedUrl)
                          if (view == null || autoSubmittedSkipCut || originalYouTubeUrl.isNullOrBlank()) {
                            return
                          }
                          val cleanLoaded = loadedUrl.orEmpty().trimEnd('/').lowercase()
                          if (cleanLoaded == "https://skipcut.com" ||
                              cleanLoaded == "https://www.skipcut.com") {
                            autoSubmittedSkipCut = true
                            val quotedUrl = JSONObject.quote(originalYouTubeUrl)
                            val script =
                                """
                                (function() {
                                  var urlVal = $quotedUrl;
                                  var inputs = document.querySelectorAll('input[type="url"], input[type="text"], input[name*="url"], input[placeholder*="youtube" i], input[placeholder*="paste" i], input[placeholder*="link" i]');
                                  var target = inputs.length > 0 ? inputs[0] : null;
                                  if (!target) return;
                                  var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                                  if (setter && setter.set) { setter.set.call(target, urlVal); } else { target.value = urlVal; }
                                  target.dispatchEvent(new Event('input', { bubbles: true }));
                                  target.dispatchEvent(new Event('change', { bubbles: true }));
                                  var form = target.closest('form');
                                  if (form) {
                                    var submitBtn = form.querySelector('button[type="submit"], input[type="submit"], button');
                                    if (submitBtn) { submitBtn.click(); } else { form.submit(); }
                                  } else {
                                    target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                                    var btns = document.querySelectorAll('button');
                                    for (var i = 0; i < btns.length; i++) {
                                      var txt = (btns[i].innerText || '').toLowerCase();
                                      if (txt.indexOf('play') !== -1 || txt.indexOf('watch') !== -1 || txt.indexOf('go') !== -1 || txt.indexOf('skip') !== -1 || txt.indexOf('open') !== -1) {
                                        btns[i].click();
                                        break;
                                      }
                                    }
                                  }
                                })();
                                """.trimIndent()
                            view.evaluateJavascript(script, null)
                          }
                        }
                      }
                  webChromeClient =
                      object : WebChromeClient() {
                        override fun onShowCustomView(
                            view: View?,
                            callback: CustomViewCallback?,
                        ) {
                          if (view == null) return
                          if (customView != null) {
                            try {
                              callback?.onCustomViewHidden()
                            } catch (_: Exception) {
                            }
                            return
                          }
                          (view.parent as? ViewGroup)?.removeView(view)
                          customView = view
                          customViewCallback = callback
                          activity?.requestedOrientation =
                              ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                          updateSystemBars(dialogWindow, hideBars = true)
                          updateSystemBars(activity?.window, hideBars = true)
                        }

                        override fun onHideCustomView() {
                          exitFullscreen()
                        }
                      }
                  webViewRef = this
                  if (resolvedUrl.isNotBlank()) {
                    tag = resolvedUrl
                    loadUrl(resolvedUrl)
                  }
                }
              },
              update = { webView ->
                webViewRef = webView
                if (resolvedUrl.isNotBlank() && webView.tag != resolvedUrl) {
                  webView.tag = resolvedUrl
                  webView.loadUrl(resolvedUrl)
                }
              },
              modifier = Modifier.fillMaxSize(),
          )

          if (customView != null) {
            AndroidView(
                factory = { ctx ->
                  FrameLayout(ctx).apply {
                    setBackgroundColor(Color.BLACK)
                    layoutParams =
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                  }
                },
                update = { container ->
                  val active = customView
                  if (active != null && active.parent !== container) {
                    (active.parent as? ViewGroup)?.removeView(active)
                    container.removeAllViews()
                    container.addView(
                        active,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                  }
                },
                modifier = Modifier.fillMaxSize(),
            )
          }

          if (fullBleed) {
            Row(
                modifier =
                    Modifier.align(Alignment.TopEnd).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
              if (customView != null) {
                Surface(
                    shape = CircleShape,
                    color = ComposeColor.Black.copy(alpha = 0.55f),
                ) {
                  IconButton(
                      onClick = exitFullscreen,
                      modifier = Modifier.size(48.dp).testTag("exit_fullscreen_browser_button"),
                  ) {
                    Icon(
                        Icons.Filled.FullscreenExit,
                        contentDescription = "Exit Fullscreen",
                        tint = ComposeColor.White,
                    )
                  }
                }
              }
              Surface(
                  shape = CircleShape,
                  color = ComposeColor.Black.copy(alpha = 0.55f),
              ) {
                IconButton(
                    onClick = toggleRotation,
                    modifier = Modifier.size(48.dp).testTag("rotate_study_browser_button"),
                ) {
                  Icon(
                      Icons.Filled.ScreenRotation,
                      contentDescription = "Rotate screen",
                      tint = ComposeColor.White,
                  )
                }
              }
              Surface(
                  shape = CircleShape,
                  color = ComposeColor.Black.copy(alpha = 0.55f),
              ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp).testTag("close_study_browser_button"),
                ) {
                  Icon(
                      Icons.Filled.Close,
                      contentDescription = "Close Browser",
                      tint = ComposeColor.White,
                  )
                }
              }
            }
          }
        }
      }
    }
  }
}
