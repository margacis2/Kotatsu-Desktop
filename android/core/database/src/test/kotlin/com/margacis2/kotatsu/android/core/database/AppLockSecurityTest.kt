package com.margacis2.kotatsu.android.core.database

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppLockSecurityTest {

    @Test
    fun validateCredentialFormat_enforcesPin4Pin6AndAlphanumeric() {
        assertNull(AppLockSecurity.validateCredentialFormat("PIN4", "1234"))
        assertNotNull(AppLockSecurity.validateCredentialFormat("PIN4", "123"))
        assertNotNull(AppLockSecurity.validateCredentialFormat("PIN4", "12a4"))

        assertNull(AppLockSecurity.validateCredentialFormat("PIN6", "987654"))
        assertNotNull(AppLockSecurity.validateCredentialFormat("PIN6", "12345"))
        assertNotNull(AppLockSecurity.validateCredentialFormat("PIN6", "12345x"))

        assertNull(AppLockSecurity.validateCredentialFormat("ALPHANUMERIC", "Abcd1234"))
        assertNotNull(AppLockSecurity.validateCredentialFormat("ALPHANUMERIC", "ab1"))
    }

    @Test
    fun pbkdf2HashAndVerify_usesUniqueSaltsAndConstantTimeCheck() {
        val h1 = AppLockSecurity.hashPbkdf2Record("1234")
        val h2 = AppLockSecurity.hashPbkdf2Record("1234")
        assertNotEquals(h1, h2, "Each PBKDF2 record must use a unique random salt")
        assertTrue(h1.startsWith("pbkdf2:"))
        assertTrue(AppLockSecurity.verifyPbkdf2Record("1234", h1))
        assertFalse(AppLockSecurity.verifyPbkdf2Record("1235", h1))
        assertFalse(AppLockSecurity.verifyPbkdf2Record("1234", "invalid"))
    }

    @Test
    fun recoveryAnswers_requireAtLeastTwoOfThreeCorrect() {
        val h1 = AppLockSecurity.hashPbkdf2Record(AppLockSecurity.normalizeAnswer("Tokyo High"))
        val h2 = AppLockSecurity.hashPbkdf2Record(AppLockSecurity.normalizeAnswer("Luffy"))
        val h3 = AppLockSecurity.hashPbkdf2Record(AppLockSecurity.normalizeAnswer("Chennai"))
        val hashes = listOf(h1, h2, h3)

        val check: (String, Int) -> Boolean = { ans, idx ->
            AppLockSecurity.verifyPbkdf2Record(AppLockSecurity.normalizeAnswer(ans), hashes[idx])
        }

        // Exact 2 of 3 (case-insensitive & whitespace-normalized)
        assertTrue(AppLockSecurity.hasValidRecoveryCount(listOf("  tokyo   high ", "wrong", "chennai"), check))
        // All 3
        assertTrue(AppLockSecurity.hasValidRecoveryCount(listOf("tokyo high", "luffy", "chennai"), check))
        // Only 1 of 3
        assertFalse(AppLockSecurity.hasValidRecoveryCount(listOf("tokyo high", "wrong", "also wrong"), check))
        // None
        assertFalse(AppLockSecurity.hasValidRecoveryCount(listOf("", "x", "y"), check))
    }

    @Test
    fun normalizeAnswer_trimsLowercasesAndCollapsesSpaces() {
        assertEquals("my first pet", AppLockSecurity.normalizeAnswer("  My   First\tPet  "))
    }
}
