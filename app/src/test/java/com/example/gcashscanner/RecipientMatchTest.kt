package com.example.gcashscanner

import com.example.gcashscanner.data.RegisteredRecipient
import com.example.gcashscanner.data.RecipientDirectory
import com.example.gcashscanner.data.matchRegisteredRecipient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecipientMatchTest {
    private val accounts = listOf(
        RegisteredRecipient("test-a", "MY•••M D.", "+63 955 111 6030"),
        RegisteredRecipient("test-b", "JANE R.", "0917 222 4444"),
        RegisteredRecipient("test-c", "BOB T.", "0928 333 5555")
    )

    @Test
    fun confirmsAnExactRecipientWithoutChangingMaskedText() {
        assertEquals("test-a", matchRegisteredRecipient("MY•••M D.", "+63 955 111 6030", accounts)?.id)
    }

    @Test
    fun confirmsMaskedNumberOnlyWhenNameAndVisibleSuffixMatch() {
        assertEquals("test-a", matchRegisteredRecipient("MY•••M D.", "+63 9•• ••• 6030", accounts)?.id)
        assertNull(matchRegisteredRecipient("OTHER NAME", "+63 9•• ••• 6030", accounts))
        assertNull(matchRegisteredRecipient("MY•••M D.", "+63 9•• ••• 6031", accounts))
    }

    @Test
    fun doesNotConfirmMissingOrAmbiguousRecipient() {
        assertNull(matchRegisteredRecipient("", "0917 222 4444", accounts))
        val ambiguous = accounts + RegisteredRecipient("test-d", "JANE R.", "0918 999 4444")
        assertNull(matchRegisteredRecipient("JANE R.", "09•• ••• 4444", ambiguous))
    }

    @Test
    fun configuredPrimaryAccountMatchesTheReceiptNumberAndMaskedName() {
        assertEquals(1, RecipientDirectory.accounts.size)
        assertEquals(
            "primary-receiving-account",
            matchRegisteredRecipient("M.. A.. J.", "0965-5864-014")?.id
        )
    }

    @Test
    fun configuredAccountMatchesEquivalentPhilippineInternationalNumber() {
        assertEquals(
            "primary-receiving-account",
            matchRegisteredRecipient("M.. A.. J.", "+63 965 586 4014")?.id
        )
    }
}
