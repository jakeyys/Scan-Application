package com.example.gcashscanner

import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiptOcrParserTest {
    @Test
    fun extractsRecipientNameAndMaskedNumberFromSeparateLines() {
        val fields = extractFields(
            """
                Payment successful
                Sent to
                MY•••M D.
                +63 9•• ••• 6030
                Amount
                ₱1,000.00
                Reference No. 0012345678
            """.trimIndent()
        )

        assertEquals("MY•••M D.", fields.person)
        assertEquals("+63 9•• ••• 6030", fields.recipientNumber)
        assertEquals("1000.00", fields.amount)
        assertEquals("0012345678", fields.reference)
    }

    @Test
    fun extractsRecipientNameWhenRecipientLabelAndNameShareLine() {
        val fields = extractFields("Sent to MY•••M D.\n+63 9•• ••• 6030")

        assertEquals("MY•••M D.", fields.person)
        assertEquals("+63 9•• ••• 6030", fields.recipientNumber)
    }
}
