package com.example.ui.auth

import java.util.Locale

/**
 * Pure Kotlin validation and error-mapping helpers for Firebase Email/Password,
 * Password Reset, Google Sign-In, and Account Linking flows.
 * Kept Android-free so every branch is directly covered by JVM unit tests.
 */
object AuthErrorMapper {

  private val EMAIL_REGEX =
      Regex("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$")

  fun normalizeEmail(raw: String): String = raw.trim().lowercase(Locale.US)

  fun validateEmail(raw: String): String? {
    val email = normalizeEmail(raw)
    if (email.isBlank()) return "Please enter your email address."
    if (!EMAIL_REGEX.matches(email)) return "Please enter a valid email address."
    return null
  }

  fun validatePassword(password: String, isCreateAccount: Boolean): String? {
    if (password.isEmpty()) return "Please enter your password."
    if (password.length < 6) return "Password must be at least 6 characters."
    if (isCreateAccount && password.isBlank()) {
      return "Password cannot be only spaces."
    }
    return null
  }

  fun validateConfirmPassword(password: String, confirmPassword: String): String? {
    validatePassword(password, isCreateAccount = true)?.let { return it }
    if (password != confirmPassword) return "Passwords do not match."
    return null
  }

  fun mapEmailAuthError(
      errorCode: String?,
      fallbackMessage: String?,
      isCreateAccount: Boolean,
  ): String {
    return when (errorCode) {
      "ERROR_OPERATION_NOT_ALLOWED" ->
          "Email/Password sign-in is not enabled in Firebase Console yet. Enable it under Authentication > Sign-in method > Email/Password, then try again."
      "ERROR_EMAIL_ALREADY_IN_USE" ->
          "An account already exists with this email. Switch to Sign In, or tap Continue with Google if you originally signed up with Google."
      "ERROR_WEAK_PASSWORD" ->
          "Password is too weak. Please use at least 6 characters (mix letters and numbers)."
      "ERROR_INVALID_EMAIL" ->
          "Please enter a valid email address."
      "ERROR_WRONG_PASSWORD" ->
          "Incorrect password. Please try again or tap Forgot Password?"
      "ERROR_USER_NOT_FOUND" ->
          "No account found for this email. Switch to Create Account to register."
      "ERROR_INVALID_CREDENTIAL" ->
          if (isCreateAccount) {
            "Could not create account with these credentials. Please verify your email and password."
          } else {
            "Incorrect email or password. If you signed up with Google, tap Continue with Google and link a password in Profile Settings."
          }
      "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL" ->
          "An account already exists with this email using another sign-in method. Sign in with your existing method to link accounts."
      "ERROR_CREDENTIAL_ALREADY_IN_USE" ->
          "This sign-in credential is already linked to a different StudyShield account."
      "ERROR_REQUIRES_RECENT_LOGIN" ->
          "For security, please sign out and sign in again before linking another sign-in method."
      "ERROR_TOO_MANY_REQUESTS" ->
          "Too many attempts. Please wait a few minutes and try again."
      "ERROR_USER_DISABLED" ->
          "This account has been disabled. Please contact support."
      "ERROR_NETWORK_REQUEST_FAILED" ->
          "Network error. Check your internet connection and try again."
      "ERROR_PROVIDER_ALREADY_LINKED" ->
          "This sign-in method is already linked to your account."
      else ->
          fallbackMessage?.takeIf { it.isNotBlank() }
              ?: "Authentication failed. Please check your details and try again."
    }
  }

  fun mapPasswordResetError(errorCode: String?, fallbackMessage: String?): String {
    return when (errorCode) {
      "ERROR_OPERATION_NOT_ALLOWED" ->
          "Email/Password sign-in is not enabled in Firebase Console yet, so password reset emails cannot be sent."
      "ERROR_INVALID_EMAIL" -> "Please enter a valid email address."
      "ERROR_USER_NOT_FOUND" ->
          "No Email/Password account was found for that email address."
      "ERROR_TOO_MANY_REQUESTS" ->
          "Too many reset requests. Please wait a few minutes and try again."
      "ERROR_NETWORK_REQUEST_FAILED" ->
          "Network error. Check your internet connection and try again."
      else ->
          fallbackMessage?.takeIf { it.isNotBlank() }
              ?: "Could not send password reset email. Please try again."
    }
  }

  fun mapGoogleCancelMessage(errorMessage: String?): String {
    val msg = errorMessage.orEmpty().lowercase(Locale.US)
    return if (msg.contains("developer") || msg.contains("reauth") || msg.contains("client") || msg.contains("signature") || msg.contains("sha")) {
      "Google Sign-In was rejected by Google Play Services (possible SHA-1/OAuth config mismatch for this APK). Check Firebase Console SHA-1/SHA-256 and Web Client ID."
    } else {
      "Google Sign-In was cancelled. Please tap Continue with Google again, or sign in with your Email & Password."
    }
  }

  fun mapNoGoogleCredentialMessage(): String =
      "No Google account is available on this device (or Google Play Services needs updating). Add a Google account or sign in with Email & Password."
}
