package com.example.ui.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthErrorMapperTest {

  @Test
  fun validateEmail_acceptsValidAndRejectsInvalid() {
    assertNull(AuthErrorMapper.validateEmail("  Student.One+tag@gmail.com  "))
    assertEquals("student.one+tag@gmail.com", AuthErrorMapper.normalizeEmail("  Student.One+tag@gmail.com "))
    assertNotNull(AuthErrorMapper.validateEmail(""))
    assertNotNull(AuthErrorMapper.validateEmail("not-an-email"))
    assertNotNull(AuthErrorMapper.validateEmail("user@domain"))
  }

  @Test
  fun validatePassword_enforcesRules() {
    assertNotNull(AuthErrorMapper.validatePassword("", isCreateAccount = false))
    assertNotNull(AuthErrorMapper.validatePassword("12345", isCreateAccount = true))
    assertNotNull(AuthErrorMapper.validatePassword("      ", isCreateAccount = true))
    assertNull(AuthErrorMapper.validatePassword("Study@2026", isCreateAccount = true))
  }

  @Test
  fun validateConfirmPassword_detectsMismatch() {
    assertNotNull(AuthErrorMapper.validateConfirmPassword("Study@2026", "Different"))
    assertNull(AuthErrorMapper.validateConfirmPassword("Study@2026", "Study@2026"))
  }

  @Test
  fun mapEmailAuthError_handlesAllCriticalFirebaseCodes() {
    val opNotAllowed =
        AuthErrorMapper.mapEmailAuthError("ERROR_OPERATION_NOT_ALLOWED", null, isCreateAccount = true)
    assertTrue(opNotAllowed.contains("Firebase Console"))

    val alreadyInUse =
        AuthErrorMapper.mapEmailAuthError("ERROR_EMAIL_ALREADY_IN_USE", null, isCreateAccount = true)
    assertTrue(alreadyInUse.contains("already exists"))

    val wrongPw =
        AuthErrorMapper.mapEmailAuthError("ERROR_WRONG_PASSWORD", null, isCreateAccount = false)
    assertTrue(wrongPw.contains("Incorrect password"))

    val invalidCred =
        AuthErrorMapper.mapEmailAuthError("ERROR_INVALID_CREDENTIAL", null, isCreateAccount = false)
    assertTrue(invalidCred.contains("Google"))

    val userNotFound =
        AuthErrorMapper.mapEmailAuthError("ERROR_USER_NOT_FOUND", null, isCreateAccount = false)
    assertTrue(userNotFound.contains("Create Account"))

    val weakPw =
        AuthErrorMapper.mapEmailAuthError("ERROR_WEAK_PASSWORD", null, isCreateAccount = true)
    assertTrue(weakPw.contains("weak"))

    val collision =
        AuthErrorMapper.mapEmailAuthError(
            "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL",
            null,
            isCreateAccount = false,
        )
    assertTrue(collision.contains("link"))
  }

  @Test
  fun mapPasswordResetError_handlesCommonCases() {
    assertTrue(
        AuthErrorMapper.mapPasswordResetError("ERROR_USER_NOT_FOUND", null)
            .contains("No Email/Password account")
    )
    assertTrue(
        AuthErrorMapper.mapPasswordResetError("ERROR_OPERATION_NOT_ALLOWED", null)
            .contains("Firebase Console")
    )
    assertTrue(
        AuthErrorMapper.mapPasswordResetError("ERROR_NETWORK_REQUEST_FAILED", null)
            .contains("Network error")
    )
  }

  @Test
  fun mapGoogleCancelMessage_distinguishesConfigErrorFromUserCancel() {
    val configErr = AuthErrorMapper.mapGoogleCancelMessage("Developer error: SHA mismatch")
    assertTrue(configErr.contains("SHA-1"))

    val userCancel = AuthErrorMapper.mapGoogleCancelMessage("activity is cancelled by the user")
    assertTrue(userCancel.contains("cancelled"))
  }
}
