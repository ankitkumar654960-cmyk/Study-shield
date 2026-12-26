package com.example.ui.auth

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.example.data.local.LocalPrefsStore
import com.example.util.SecurityUtils
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.Firebase
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import com.google.firebase.auth.userProfileChangeRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

private const val AUTH_TAG = "StudyShieldAuth"

private tailrec fun Context?.findActivity(): Activity? =
    when (this) {
      is Activity -> this
      is android.content.ContextWrapper -> baseContext.findActivity()
      else -> null
    }

private fun resolveDefaultWebClientId(context: Context): String? {
  return try {
    context.getString(R.string.default_web_client_id).takeIf { it.isNotBlank() }
  } catch (e: Exception) {
    Log.e(AUTH_TAG, "Missing R.string.default_web_client_id in google-services.json", e)
    null
  }
}

private data class PendingGoogleLink(
    val email: String,
    val googleCredential: AuthCredential,
)

fun attemptAutoSignIn(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: () -> Unit,
    onUnauthenticated: () -> Unit,
    scope: CoroutineScope,
) {
  if (Firebase.auth.currentUser != null) {
    onAuthSuccess()
    return
  }
  val activity =
      context.findActivity()
          ?: run {
            onUnauthenticated()
            return
          }
  val clientId =
      resolveDefaultWebClientId(context)
          ?: run {
            onUnauthenticated()
            return
          }

  val googleIdOption =
      GetGoogleIdOption.Builder()
          .setFilterByAuthorizedAccounts(true)
          .setServerClientId(clientId)
          .setAutoSelectEnabled(true)
          .build()

  val request = GetCredentialRequest.Builder().addCredentialOption(googleIdOption).build()

  scope.launch {
    try {
      val result = credentialManager.getCredential(activity, request)
      val credential = result.credential
      if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
        val googleIdToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
        val authCredential = GoogleAuthProvider.getCredential(googleIdToken, null)
        Firebase.auth.signInWithCredential(authCredential).await()
        LocalPrefsStore(context.applicationContext).clearActiveSession()
        onAuthSuccess()
      } else {
        onUnauthenticated()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: NoCredentialException) {
      Log.d(AUTH_TAG, "No authorized Google credential for silent auto sign-in.")
      onUnauthenticated()
    } catch (e: Exception) {
      Log.d(AUTH_TAG, "Silent auto sign-in skipped: ${e.javaClass.simpleName}: ${e.message}")
      onUnauthenticated()
    }
  }
}

fun onGoogleSignInClicked(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: () -> Unit,
    onAuthError: (String) -> Unit,
    scope: CoroutineScope,
    onAuthCancelled: (String) -> Unit = {},
    onAccountCollision: (email: String, googleCredential: AuthCredential) -> Unit = { _, _ -> },
) {
  val clientId =
      resolveDefaultWebClientId(context)
          ?: run {
            onAuthError(
                "Google Sign-In configuration missing: R.string.default_web_client_id is empty. Verify app/google-services.json."
            )
            return
          }
  val activity =
      context.findActivity()
          ?: run {
            onAuthError("Unable to open Google Sign-In dialog from current screen.")
            return
          }

  val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
  val request = GetCredentialRequest.Builder().addCredentialOption(signInOption).build()

  scope.launch {
    try {
      val result = credentialManager.getCredential(activity, request)
      val credential = result.credential
      if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
        val googleTokenCred = GoogleIdTokenCredential.createFrom(credential.data)
        val googleEmail = googleTokenCred.id
        val authCredential = GoogleAuthProvider.getCredential(googleTokenCred.idToken, null)
        try {
          Firebase.auth.signInWithCredential(authCredential).await()
          LocalPrefsStore(context.applicationContext).clearActiveSession()
          onAuthSuccess()
        } catch (collision: FirebaseAuthUserCollisionException) {
          val targetEmail = collision.email ?: googleEmail
          Log.i(AUTH_TAG, "Google sign-in collided with existing account for $targetEmail")
          onAccountCollision(targetEmail, authCredential)
        } catch (authEx: FirebaseAuthException) {
          Log.e(AUTH_TAG, "Firebase Google credential error code=${authEx.errorCode}", authEx)
          onAuthError(
              AuthErrorMapper.mapEmailAuthError(
                  errorCode = authEx.errorCode,
                  fallbackMessage = authEx.localizedMessage,
                  isCreateAccount = false,
              )
          )
        }
      } else {
        onAuthError("Unexpected credential type returned by Google Sign-In.")
      }
    } catch (e: GetCredentialCancellationException) {
      Log.w(
          AUTH_TAG,
          "Google Sign-In cancelled (pkg=${context.packageName}, clientSuffix=${clientId.takeLast(18)}, type=${e.type}, msg=${e.message})",
          e,
      )
      onAuthCancelled(AuthErrorMapper.mapGoogleCancelMessage(e.message))
    } catch (e: NoCredentialException) {
      Log.w(AUTH_TAG, "No Google credential available on device: ${e.message}", e)
      onAuthError(AuthErrorMapper.mapNoGoogleCredentialMessage())
    } catch (e: GetCredentialException) {
      Log.e(
          AUTH_TAG,
          "CredentialManager failed (type=${e.type}, pkg=${context.packageName}): ${e.message}",
          e,
      )
      onAuthError(
          e.errorMessage?.toString()?.takeIf { it.isNotBlank() }
              ?: e.localizedMessage
              ?: "Google Sign-In failed. Verify SHA-1/SHA-256 and Web Client ID in Firebase Console."
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: FirebaseNetworkException) {
      onAuthError("Network error during Google Sign-In. Check your internet connection.")
    } catch (e: Exception) {
      Log.e(AUTH_TAG, "Unexpected Google Sign-In failure", e)
      onAuthError(e.localizedMessage ?: "Google Sign-In failed. Please try again.")
    }
  }
}

/**
 * Links a Google credential to the currently authenticated Firebase user so both Google and
 * Email/Password sign-in access the exact same Firebase UID and cloud data.
 */
fun linkGoogleAccountToCurrentUser(
    context: Context,
    credentialManager: CredentialManager,
    scope: CoroutineScope,
    onSuccess: (String) -> Unit,
    onError: (String) -> Unit,
) {
  val currentUser = Firebase.auth.currentUser
  if (currentUser == null) {
    onError("Sign in with your Firebase account first to link Google.")
    return
  }
  val clientId =
      resolveDefaultWebClientId(context)
          ?: run {
            onError("Google OAuth Web Client ID missing in app/google-services.json.")
            return
          }
  val activity =
      context.findActivity()
          ?: run {
            onError("Unable to open Google account picker from current screen.")
            return
          }

  val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
  val request = GetCredentialRequest.Builder().addCredentialOption(signInOption).build()

  scope.launch {
    try {
      val result = credentialManager.getCredential(activity, request)
      val credential = result.credential
      if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
        val googleTokenCred = GoogleIdTokenCredential.createFrom(credential.data)
        val currentEmail = currentUser.email?.let(AuthErrorMapper::normalizeEmail)
        val pickedEmail = AuthErrorMapper.normalizeEmail(googleTokenCred.id)
        if (!currentEmail.isNullOrBlank() && pickedEmail != currentEmail) {
          onError(
              "Please choose the Google account matching your current email ($currentEmail) so your data stays under one account."
          )
          return@launch
        }
        val authCredential = GoogleAuthProvider.getCredential(googleTokenCred.idToken, null)
        currentUser.linkWithCredential(authCredential).await()
        onSuccess("Google account linked! Both Google and Email now open this same account.")
      } else {
        onError("Unexpected credential type returned by Google.")
      }
    } catch (e: GetCredentialCancellationException) {
      onError(AuthErrorMapper.mapGoogleCancelMessage(e.message))
    } catch (e: NoCredentialException) {
      onError(AuthErrorMapper.mapNoGoogleCredentialMessage())
    } catch (e: CancellationException) {
      throw e
    } catch (e: FirebaseAuthException) {
      onError(
          AuthErrorMapper.mapEmailAuthError(
              errorCode = e.errorCode,
              fallbackMessage = e.localizedMessage,
              isCreateAccount = false,
          )
      )
    } catch (e: Exception) {
      onError(e.localizedMessage ?: "Failed to link Google account.")
    }
  }
}

/**
 * Links an Email/Password credential to the currently authenticated Firebase user (for example,
 * a user who originally signed in with Google) so they can also log in with Email & Password.
 */
fun linkEmailPasswordToCurrentUser(
    password: String,
    confirmPassword: String,
    scope: CoroutineScope,
    onSuccess: (String) -> Unit,
    onError: (String) -> Unit,
) {
  val currentUser = Firebase.auth.currentUser
  val email = currentUser?.email?.let(AuthErrorMapper::normalizeEmail).orEmpty()
  if (currentUser == null || email.isBlank()) {
    onError("No verified email found on the current account.")
    return
  }
  AuthErrorMapper.validateConfirmPassword(password, confirmPassword)?.let {
    onError(it)
    return
  }

  scope.launch {
    try {
      val credential = EmailAuthProvider.getCredential(email, password)
      currentUser.linkWithCredential(credential).await()
      onSuccess("Email & Password linked to $email! Both sign-in methods now share your cloud data.")
    } catch (e: CancellationException) {
      throw e
    } catch (e: FirebaseAuthException) {
      onError(
          AuthErrorMapper.mapEmailAuthError(
              errorCode = e.errorCode,
              fallbackMessage = e.localizedMessage,
              isCreateAccount = true,
          )
      )
    } catch (e: FirebaseNetworkException) {
      onError("Network error while linking password. Please try again.")
    } catch (e: Exception) {
      onError(e.localizedMessage ?: "Failed to link Email & Password.")
    }
  }
}

fun signOutUser(
    context: Context,
    credentialManager: CredentialManager,
    scope: CoroutineScope,
    onSignOutComplete: () -> Unit = {},
) {
  val prefsStore = LocalPrefsStore(context.applicationContext)
  scope.launch {
    withContext(NonCancellable) {
      try {
        credentialManager.clearCredentialState(ClearCredentialStateRequest())
      } catch (e: Exception) {
        Log.w(AUTH_TAG, "Failed to clear credential state: ${e.message}")
      } finally {
        try {
          prefsStore.clearActiveSession()
        } catch (_: Exception) {
        }
        Firebase.auth.signOut()
        onSignOutComplete()
      }
    }
  }
}

@Composable
fun AuthScreen(
    onAuthSuccess: () -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val prefsStore = remember { LocalPrefsStore(context) }
  val credentialManager = remember { CredentialManager.create(context) }
  var isLoading by remember { mutableStateOf(false) }
  var errorMessage by remember { mutableStateOf<String?>(null) }
  var infoMessage by remember { mutableStateOf<String?>(null) }
  var pendingGoogleLink by remember { mutableStateOf<PendingGoogleLink?>(null) }
  var linkPasswordInput by remember { mutableStateOf("") }
  var linkError by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(Unit) {
    attemptAutoSignIn(
        context = context,
        credentialManager = credentialManager,
        onAuthSuccess = onAuthSuccess,
        onUnauthenticated = {},
        scope = scope,
    )
  }

  // Account Linking Dialog when Google Sign-In collides with an existing Email/Password account
  pendingGoogleLink?.let { pending ->
    AlertDialog(
        onDismissRequest = {
          if (!isLoading) {
            pendingGoogleLink = null
            linkPasswordInput = ""
            linkError = null
          }
        },
        title = { Text("Link Google to Existing Account") },
        text = {
          Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text =
                    "An account already exists for ${pending.email}. Enter your existing StudyShield password to link Google to the same account and preserve all your data.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = linkPasswordInput,
                onValueChange = {
                  linkPasswordInput = it
                  linkError = null
                },
                label = { Text("Existing Password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().testTag("link_existing_password_input"),
            )
            if (linkError != null) {
              Text(
                  text = linkError ?: "",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.error,
              )
            }
          }
        },
        confirmButton = {
          Button(
              enabled = !isLoading,
              modifier = Modifier.testTag("confirm_link_google_button"),
              onClick = {
                AuthErrorMapper.validatePassword(linkPasswordInput, isCreateAccount = false)?.let {
                  linkError = it
                  return@Button
                }
                isLoading = true
                linkError = null
                scope.launch {
                  try {
                    val result =
                        Firebase.auth
                            .signInWithEmailAndPassword(pending.email, linkPasswordInput)
                            .await()
                    val signedInUser = result.user
                    if (signedInUser != null) {
                      signedInUser.linkWithCredential(pending.googleCredential).await()
                    }
                    prefsStore.clearActiveSession()
                    pendingGoogleLink = null
                    linkPasswordInput = ""
                    isLoading = false
                    onAuthSuccess()
                  } catch (e: CancellationException) {
                    throw e
                  } catch (e: FirebaseAuthException) {
                    isLoading = false
                    linkError =
                        AuthErrorMapper.mapEmailAuthError(
                            errorCode = e.errorCode,
                            fallbackMessage = e.localizedMessage,
                            isCreateAccount = false,
                        )
                  } catch (e: Exception) {
                    isLoading = false
                    linkError = e.localizedMessage ?: "Account linking failed. Please try again."
                  }
                }
              },
          ) {
            if (isLoading) {
              CircularProgressIndicator(
                  modifier = Modifier.size(18.dp),
                  strokeWidth = 2.dp,
                  color = MaterialTheme.colorScheme.onPrimary,
              )
            } else {
              Text("Sign In & Link")
            }
          }
        },
        dismissButton = {
          TextButton(
              enabled = !isLoading,
              onClick = {
                pendingGoogleLink = null
                linkPasswordInput = ""
                linkError = null
              },
          ) {
            Text("Cancel")
          }
        },
    )
  }

  Box(
      modifier =
          Modifier.fillMaxSize()
              .background(
                  Brush.verticalGradient(
                      listOf(
                          MaterialTheme.colorScheme.background,
                          MaterialTheme.colorScheme.surface,
                      )
                  )
              )
              .safeDrawingPadding(),
      contentAlignment = Alignment.Center,
  ) {
    Column(
        modifier =
            Modifier.widthIn(max = 520.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(190.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                        RoundedCornerShape(24.dp),
                    )
        ) {
          Image(
              painter = painterResource(id = R.drawable.img_study_sanctuary),
              contentDescription = "StudyShield calm study sanctuary",
              modifier = Modifier.fillMaxSize(),
              contentScale = ContentScale.Crop,
          )
          Box(
              modifier =
                  Modifier.fillMaxSize()
                      .background(
                          Brush.verticalGradient(
                              listOf(
                                  Color.Transparent,
                                  MaterialTheme.colorScheme.background.copy(alpha = 0.88f),
                              )
                          )
                      )
          )
          Row(
              modifier = Modifier.align(Alignment.BottomStart).padding(16.dp),
              verticalAlignment = Alignment.CenterVertically,
          ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(40.dp),
            ) {
              Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Filled.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(22.dp),
                )
              }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
              Text(
                  text = "StudyShield",
                  style = MaterialTheme.typography.headlineMedium,
                  color = MaterialTheme.colorScheme.onBackground,
              )
              Text(
                  text = "Deep Focus • Distraction Vault • Exam Prep",
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = "Guard your focus.\nMaster every exam.",
            style = MaterialTheme.typography.displayMedium,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text =
                "Sync study sessions, weekly reports, XP leaderboards, and two-factor protected focus rules across all your devices.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(20.dp))

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          FeatureBullet(
              icon = Icons.Filled.Timer,
              title = "Pomodoro & Deep Focus",
              subtitle = "Earn XP while blocking Instagram, YouTube & Chrome",
          )
          FeatureBullet(
              icon = Icons.Filled.Lock,
              title = "Password-Protected Exit & 2FA",
              subtitle = "Prevent impulsive exits and secure your profile",
          )
          FeatureBullet(
              icon = Icons.Filled.NotificationsActive,
              title = "Exam Reminders & Weekly Reports",
              subtitle = "Local alerts, offline logging, and cloud sync",
          )
          FeatureBullet(
              icon = Icons.Filled.CloudSync,
              title = "Separate Account Data",
              subtitle = "Every user gets their own saved profile, tasks & logs",
          )
        }
      }

      Spacer(modifier = Modifier.height(24.dp))

      Column(
          modifier = Modifier.fillMaxWidth(),
          horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        var showEmailLogin by remember { mutableStateOf(false) }
        var emailMode by remember { mutableIntStateOf(0) } // 0 = Sign In, 1 = Create Account
        var showMobileLogin by remember { mutableStateOf(false) }
        var emailInput by remember { mutableStateOf("") }
        var passwordInput by remember { mutableStateOf("") }

        if (errorMessage != null) {
          Card(
              colors =
                  CardDefaults.cardColors(
                      containerColor = MaterialTheme.colorScheme.errorContainer
                  ),
              modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("auth_error_card"),
          ) {
            Text(
                text = errorMessage ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(12.dp),
            )
          }
        }

        if (infoMessage != null) {
          Card(
              colors =
                  CardDefaults.cardColors(
                      containerColor = MaterialTheme.colorScheme.primaryContainer
                  ),
              modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("auth_info_card"),
          ) {
            Text(
                text = infoMessage ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(12.dp),
            )
          }
        }

        if (showMobileLogin) {
          Card(
              colors =
                  CardDefaults.cardColors(
                      containerColor = MaterialTheme.colorScheme.surfaceVariant
                  ),
              modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
              shape = RoundedCornerShape(16.dp),
          ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                  text = "SMS Phone Sign-In Not Configured",
                  style = MaterialTheme.typography.titleMedium,
              )
              Text(
                  text =
                      "To protect your cloud data, StudyShield no longer uses simulated on-device OTP codes. Please sign in with Google or Email & Password for verified multi-device sync.",
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
          Button(
              onClick = {
                showMobileLogin = false
                showEmailLogin = true
                errorMessage = null
                infoMessage = null
              },
              modifier = Modifier.fillMaxWidth().height(50.dp),
              shape = RoundedCornerShape(16.dp),
          ) {
            Text("Use Email & Password Instead")
          }
          Spacer(modifier = Modifier.height(6.dp))
          TextButton(
              onClick = {
                showMobileLogin = false
                errorMessage = null
                infoMessage = null
              }
          ) {
            Text("Back to Google Sign-In")
          }
        } else if (showEmailLogin) {
          SingleChoiceSegmentedButtonRow(
              modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
          ) {
            SegmentedButton(
                selected = emailMode == 0,
                onClick = {
                  emailMode = 0
                  errorMessage = null
                  infoMessage = null
                },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                modifier = Modifier.testTag("email_mode_sign_in"),
            ) {
              Text("Sign In")
            }
            SegmentedButton(
                selected = emailMode == 1,
                onClick = {
                  emailMode = 1
                  errorMessage = null
                  infoMessage = null
                },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                modifier = Modifier.testTag("email_mode_register"),
            ) {
              Text("Create Account")
            }
          }

          OutlinedTextField(
              value = emailInput,
              onValueChange = {
                emailInput = it
                errorMessage = null
                infoMessage = null
              },
              label = { Text("Email Address") },
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
              modifier = Modifier.fillMaxWidth().testTag("email_input"),
              shape = RoundedCornerShape(14.dp),
          )
          Spacer(modifier = Modifier.height(10.dp))
          OutlinedTextField(
              value = passwordInput,
              onValueChange = {
                passwordInput = it
                errorMessage = null
                infoMessage = null
              },
              label = { Text("Password (Min 6 chars)") },
              singleLine = true,
              visualTransformation = PasswordVisualTransformation(),
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
              modifier = Modifier.fillMaxWidth().testTag("password_input"),
              shape = RoundedCornerShape(14.dp),
          )

          if (emailMode == 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
              TextButton(
                  enabled = !isLoading,
                  modifier = Modifier.testTag("forgot_password_button"),
                  onClick = {
                    errorMessage = null
                    infoMessage = null
                    val email = AuthErrorMapper.normalizeEmail(emailInput)
                    AuthErrorMapper.validateEmail(email)?.let { validationMsg ->
                      errorMessage = validationMsg
                      return@TextButton
                    }
                    isLoading = true
                    scope.launch {
                      val resetResult = sendPasswordReset(email)
                      isLoading = false
                      resetResult
                          .onSuccess {
                            infoMessage =
                                "Password reset email sent to $email. Check your inbox (and spam folder)."
                          }
                          .onFailure { err ->
                            errorMessage =
                                err.message ?: "Failed to send password reset email."
                          }
                    }
                  },
              ) {
                Text("Forgot Password?")
              }
            }
          } else {
            Spacer(modifier = Modifier.height(14.dp))
          }

          Button(
              onClick = {
                errorMessage = null
                infoMessage = null
                val email = AuthErrorMapper.normalizeEmail(emailInput)
                val password = passwordInput
                val isCreate = emailMode == 1

                AuthErrorMapper.validateEmail(email)?.let {
                  errorMessage = it
                  return@Button
                }
                AuthErrorMapper.validatePassword(password, isCreateAccount = isCreate)?.let {
                  errorMessage = it
                  return@Button
                }

                isLoading = true
                scope.launch {
                  try {
                    val result =
                        authenticateWithEmail(
                            email = email,
                            password = password,
                            isCreateAccount = isCreate,
                            prefsStore = prefsStore,
                        )
                    isLoading = false
                    result
                        .onSuccess { onAuthSuccess() }
                        .onFailure { err ->
                          errorMessage = err.message ?: "Authentication failed. Please try again."
                        }
                  } catch (e: CancellationException) {
                    throw e
                  } catch (e: Exception) {
                    isLoading = false
                    errorMessage = e.localizedMessage ?: "Authentication failed. Please try again."
                  }
                }
              },
              enabled = !isLoading,
              modifier = Modifier.fillMaxWidth().height(52.dp).testTag("email_sign_in_button"),
              shape = RoundedCornerShape(16.dp),
          ) {
            if (isLoading) {
              CircularProgressIndicator(
                  modifier = Modifier.size(20.dp),
                  color = MaterialTheme.colorScheme.onPrimary,
                  strokeWidth = 2.dp,
              )
            } else {
              Text(
                  text = if (emailMode == 0) "Sign In with Email" else "Create Account",
                  style = MaterialTheme.typography.labelLarge,
              )
            }
          }
          Spacer(modifier = Modifier.height(6.dp))
          TextButton(
              onClick = {
                showEmailLogin = false
                errorMessage = null
                infoMessage = null
              }
          ) {
            Text("Prefer Google Sign-In")
          }
        } else {
          Button(
              onClick = {
                errorMessage = null
                infoMessage = null
                isLoading = true
                onGoogleSignInClicked(
                    context = context,
                    credentialManager = credentialManager,
                    onAuthSuccess = {
                      isLoading = false
                      onAuthSuccess()
                    },
                    onAuthError = { msg ->
                      isLoading = false
                      errorMessage = msg
                    },
                    scope = scope,
                    onAuthCancelled = { msg ->
                      isLoading = false
                      errorMessage = msg
                    },
                    onAccountCollision = { email, googleCred ->
                      isLoading = false
                      linkError = null
                      linkPasswordInput = ""
                      pendingGoogleLink = PendingGoogleLink(email = email, googleCredential = googleCred)
                    },
                )
              },
              enabled = !isLoading,
              modifier = Modifier.fillMaxWidth().height(54.dp).testTag("google_sign_in_button"),
              shape = RoundedCornerShape(16.dp),
              colors =
                  ButtonDefaults.buttonColors(
                      containerColor = MaterialTheme.colorScheme.primary,
                      contentColor = MaterialTheme.colorScheme.onPrimary,
                  ),
          ) {
            if (isLoading) {
              CircularProgressIndicator(
                  modifier = Modifier.size(22.dp),
                  color = MaterialTheme.colorScheme.onPrimary,
                  strokeWidth = 2.dp,
              )
            } else {
              Icon(
                  imageVector = Icons.Filled.Security,
                  contentDescription = null,
                  modifier = Modifier.size(20.dp),
              )
              Spacer(modifier = Modifier.width(10.dp))
              Text(
                  text = "Continue with Google",
                  style = MaterialTheme.typography.labelLarge,
              )
            }
          }

          Spacer(modifier = Modifier.height(6.dp))
          Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceEvenly,
          ) {
            TextButton(
                onClick = {
                  showMobileLogin = true
                  errorMessage = null
                  infoMessage = null
                },
                modifier = Modifier.testTag("toggle_mobile_login_button"),
            ) {
              Text("Sign In with Mobile")
            }
            TextButton(
                onClick = {
                  showEmailLogin = true
                  errorMessage = null
                  infoMessage = null
                },
                modifier = Modifier.testTag("toggle_email_login_button"),
            ) {
              Text("Sign In with Email")
            }
          }
        }

        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = {
              scope.launch {
                prefsStore.setGuestMode(true)
                onAuthSuccess()
              }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp).testTag("guest_mode_button"),
            shape = RoundedCornerShape(16.dp),
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ),
        ) {
          Icon(Icons.Filled.Shield, contentDescription = null, modifier = Modifier.size(20.dp))
          Spacer(modifier = Modifier.width(10.dp))
          Text(
              "Continue as Offline Guest (Not Synced)",
              style = MaterialTheme.typography.labelLarge,
          )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text =
                "Link Google and Email/Password under the same account inside Profile Settings.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
      }
    }
  }
}

private suspend fun authenticateWithEmail(
    email: String,
    password: String,
    isCreateAccount: Boolean,
    prefsStore: LocalPrefsStore,
): Result<Unit> {
  return try {
    val authResult =
        if (isCreateAccount) {
          val created = Firebase.auth.createUserWithEmailAndPassword(email, password).await()
          // Give newly registered email users a clean default displayName derived from email
          val user = created.user
          if (user != null && user.displayName.isNullOrBlank()) {
            try {
              val fallbackName = email.substringBefore('@').take(50).ifBlank { "Scholar" }
              user.updateProfile(userProfileChangeRequest { displayName = fallbackName }).await()
            } catch (_: Exception) {
              // Non-fatal: Firestore profile initialization uses email prefix fallback.
            }
          }
          created
        } else {
          Firebase.auth.signInWithEmailAndPassword(email, password).await()
        }
    if (authResult.user == null) {
      return Result.failure(IllegalStateException("Firebase returned no authenticated user."))
    }
    // Always clear any leftover offline guest flag once a real Firebase session is active.
    prefsStore.clearActiveSession()
    Result.success(Unit)
  } catch (e: CancellationException) {
    throw e
  } catch (e: FirebaseNetworkException) {
    Result.failure(
        IllegalStateException("Network error. Please check your internet connection and try again.")
    )
  } catch (e: FirebaseAuthException) {
    Log.w(AUTH_TAG, "Firebase email auth failed code=${e.errorCode}: ${e.message}")
    Result.failure(
        IllegalStateException(
            AuthErrorMapper.mapEmailAuthError(
                errorCode = e.errorCode,
                fallbackMessage = e.localizedMessage,
                isCreateAccount = isCreateAccount,
            )
        )
    )
  } catch (e: Exception) {
    Log.e(AUTH_TAG, "Unexpected email auth error", e)
    Result.failure(
        IllegalStateException(e.localizedMessage ?: "Authentication failed. Please try again.")
    )
  }
}

private suspend fun sendPasswordReset(email: String): Result<Unit> {
  return try {
    Firebase.auth.sendPasswordResetEmail(email).await()
    Result.success(Unit)
  } catch (e: CancellationException) {
    throw e
  } catch (e: FirebaseNetworkException) {
    Result.failure(
        IllegalStateException("Network error. Please check your internet connection and try again.")
    )
  } catch (e: FirebaseAuthException) {
    Log.w(AUTH_TAG, "Password reset failed code=${e.errorCode}: ${e.message}")
    Result.failure(
        IllegalStateException(
            AuthErrorMapper.mapPasswordResetError(
                errorCode = e.errorCode,
                fallbackMessage = e.localizedMessage,
            )
        )
    )
  } catch (e: Exception) {
    Result.failure(
        IllegalStateException(e.localizedMessage ?: "Could not send password reset email.")
    )
  }
}

@Composable
private fun FeatureBullet(
    icon: ImageVector,
    title: String,
    subtitle: String,
) {
  Card(
      colors =
          CardDefaults.cardColors(
              containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
          ),
      shape = RoundedCornerShape(16.dp),
      modifier =
          Modifier.fillMaxWidth()
              .border(
                  1.dp,
                  MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                  RoundedCornerShape(16.dp),
              ),
  ) {
    Row(
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.primaryContainer,
          modifier = Modifier.size(40.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
              imageVector = icon,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onPrimaryContainer,
              modifier = Modifier.size(20.dp),
          )
        }
      }
      Spacer(modifier = Modifier.width(12.dp))
      Column {
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
fun TwoFactorVerificationScreen(
    email: String,
    phoneNumber: String,
    totpSecret: String,
    onVerified: () -> Unit,
    onSignOut: () -> Unit,
) {
  var codeInput by remember { mutableStateOf("") }
  var errorText by remember { mutableStateOf<String?>(null) }
  var showAuthenticatorHint by remember { mutableStateOf(false) }
  var currentOtp by remember { mutableStateOf(SecurityUtils.generateTotpCode(totpSecret)) }
  var secondsLeft by remember { mutableIntStateOf(SecurityUtils.secondsRemainingInTotpWindow()) }

  LaunchedEffect(totpSecret) {
    while (true) {
      currentOtp = SecurityUtils.generateTotpCode(totpSecret)
      secondsLeft = SecurityUtils.secondsRemainingInTotpWindow()
      delay(1000L)
    }
  }

  Box(
      modifier =
          Modifier.fillMaxSize()
              .background(MaterialTheme.colorScheme.background)
              .safeDrawingPadding()
              .padding(24.dp),
      contentAlignment = Alignment.Center,
  ) {
    Card(
        modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
      Column(
          modifier = Modifier.padding(24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(64.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Filled.Security,
                contentDescription = "Two-Factor Verification",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(32.dp),
            )
          }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "Two-Factor Verification",
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        val targetInfo =
            buildString {
              if (email.isNotBlank()) append(email)
              if (phoneNumber.isNotBlank()) {
                if (isNotEmpty()) append(" • ")
                append(phoneNumber)
              }
            }
                .ifBlank { "Protected Account" }
        Text(
            text = "Enter the 6-digit TOTP authenticator code for $targetInfo to unlock StudyShield.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(20.dp))

        OutlinedTextField(
            value = codeInput,
            onValueChange = { raw ->
              val digits = raw.filter { it.isDigit() }.take(6)
              codeInput = digits
              errorText = null
            },
            label = { Text("6-Digit Verification Code") },
            placeholder = { Text("000000") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("two_factor_code_input"),
            textStyle =
                MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                ),
        )

        if (errorText != null) {
          Spacer(modifier = Modifier.height(8.dp))
          Text(
              text = errorText ?: "",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.error,
          )
        }

        Spacer(modifier = Modifier.height(16.dp))

        Button(
            onClick = {
              if (SecurityUtils.verifyTotpCode(totpSecret, codeInput)) {
                onVerified()
              } else {
                errorText = "Invalid verification code. Please check your 6-digit TOTP code."
              }
            },
            modifier =
                Modifier.fillMaxWidth().height(50.dp).testTag("verify_two_factor_button"),
            shape = RoundedCornerShape(14.dp),
        ) {
          Icon(Icons.Filled.CheckCircle, contentDescription = null)
          Spacer(modifier = Modifier.width(8.dp))
          Text("Verify & Unlock")
        }

        Spacer(modifier = Modifier.height(10.dp))

        TextButton(
            onClick = { showAuthenticatorHint = !showAuthenticatorHint },
            modifier = Modifier.testTag("toggle_totp_preview_button"),
        ) {
          Text(
              if (showAuthenticatorHint) "Hide On-Device Authenticator Preview"
              else "View On-Device TOTP Authenticator Code"
          )
        }

        if (showAuthenticatorHint) {
          Surface(
              color = MaterialTheme.colorScheme.surfaceVariant,
              shape = RoundedCornerShape(14.dp),
              modifier = Modifier.fillMaxWidth(),
          ) {
            Column(
                modifier = Modifier.padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
              Text(
                  text = currentOtp,
                  style = MaterialTheme.typography.headlineLarge,
                  color = MaterialTheme.colorScheme.primary,
              )
              Text(
                  text = "Refreshes in ${secondsLeft}s",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }

        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = onSignOut,
            modifier = Modifier.fillMaxWidth().testTag("two_factor_sign_out_button"),
            shape = RoundedCornerShape(14.dp),
        ) {
          Text("Sign Out")
        }
      }
    }
  }
}
