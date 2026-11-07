package com.enpo.connect.app.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnpoSupportScreenTests {
    @Test
    fun supportIdMaskKeepsOnlyEnoughCharactersForVisualConfirmation() {
        val supportId = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopq"
        val masked = supportId.maskedSupportId()

        assertEquals("ABCDEF••••••••lmnopq", masked)
        assertTrue(masked.startsWith(supportId.take(6)))
        assertTrue(masked.endsWith(supportId.takeLast(6)))
        assertFalse(masked.contains(supportId.substring(6, supportId.length - 6)))
    }

    @Test
    fun shortUnexpectedValueIsFullyMasked() {
        assertEquals("••••••••", "short".maskedSupportId())
    }
}
