package com.example.gcashscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptOcrExtractionTest {
    @Test
    fun recognizesGcashReceiptMarkersAndLeavesOtherReceiptsForManualReview() {
        assertTrue(isGcashReceiptText("Express Send\nSent via GCash\nAmount ₱950.00"))
        assertTrue(isGcashReceiptText("G Cash payment receipt"))
        assertTrue(!isGcashReceiptText("Express Send\nMoney sent\nAmount PHP 950.00"))
        assertTrue(!isGcashReceiptText("Maya\nSend Money\nAmount PHP 950.00"))
        assertTrue(!isGcashReceiptText("PayMaya\nExpress Send\nAmount PHP 950.00"))
        assertTrue(isGcashReceiptText("GCash\nSent to Maya\nAmount ₱950.00"))
        assertTrue(!isGcashReceiptText("Bank transfer receipt\nAmount PHP 950.00"))
    }

    @Test
    fun extractsMaskedRecipientAndTimeOnSeparateLineWithoutInventingValues() {
        val fields = extractFields(
            """
                GCash
                Payment Successful
                Amount Sent ₱1,000.00
                Sent to
                MY•••M D.
                +63 9•• ••• 6030
                Reference No. 6045258979760
                Transaction Date
                20 Sep 2026
                Time
                8:43 AM
            """.trimIndent()
        )

        assertEquals("6045258979760", fields.reference)
        assertEquals("1000.00", fields.amount)
        assertEquals("MY•••M D.", fields.person)
        assertEquals("+63 9•• ••• 6030", fields.recipientNumber)
        assertEquals("20 Sep 2026", fields.date)
        assertEquals("8:43 AM", fields.time)
    }

    @Test
    fun leavesMissingTransactionTimeBlank() {
        val fields = extractFields("Reference No. 6045258979760\nAmount Sent ₱1,000.00\nSep 20, 2026")
        assertEquals("", fields.time)
    }

    @Test
    fun detectsAmountWhenOcrReadsPesoSignAsLetterP() {
        val fields = extractFields("Amount Sent\nP 1,234.56\nReference No. 0012345678")

        assertEquals("1234.56", fields.amount)
    }

    @Test
    fun detectsAmountWhenCurrencyAndValueAreSplitAcrossOcrLines() {
        val fields = extractFields("Amount\n₱\n1,000.00\nReference No. 0012345678")

        assertEquals("1000.00", fields.amount)
    }

    @Test
    fun readsGroupedAmountFromExpressSendLayoutWithSeparateAmountRows() {
        val fields = extractFields(
            """
                Express Send
                M.. A.. J.
                +63 965 586 4014
                Sent via GCash
                Amount 1,500.00
                Total Amount Sent ₱1,500.00
                Ref No. 9046765644133
                Nov 01, 2026 10:27 AM
            """.trimIndent()
        )

        assertEquals("1500.00", fields.amount)
    }

    @Test
    fun readsNineHundredFiftyRatherThanTruncatingToTheLeadingPeso() {
        val fields = extractFields(
            """
                Express Send
                Amount 950.00
                Total Amount Sent ₱950.00
                Ref No. 9046765644133
                Nov 01, 2026 10:27 AM
            """.trimIndent()
        )

        assertEquals("950.00", fields.amount)
    }

    @Test
    fun prefersDirectAmountWhenTotalAmountSentHasAnOcrPartialValue() {
        val fields = extractFields(
            """
                Express Send
                Amount 950.00
                Total Amount Sent ₱1.00
                Ref No. 9046765644133
            """.trimIndent()
        )

        assertEquals("950.00", fields.amount)
    }

    @Test
    fun repeatedAmountLabelsOutvoteOneDamagedAmountValue() {
        val fields = extractFields(
            """
                Amount 950.00
                Amount Sent ₱950.00
                Total Amount Sent ₱1.00
                Ref No. 9046765644133
            """.trimIndent()
        )

        assertEquals("950.00", fields.amount)
    }

    @Test
    fun detectsAmountFromExpressSendReceiptLayout() {
        val fields = extractFields(
            """
                Express Send
                ST•••••••Y E.
                +63 977 660 7132
                Sent via GCash
                Amount 560.00
                Total Amount Sent ₱560.00
                Ref No. 2038586335378
                Mar 9, 2026 7:54 PM
            """.trimIndent()
        )

        assertEquals("560.00", fields.amount)
        assertEquals("2038586335378", fields.reference)
        assertEquals("Mar 9, 2026", fields.date)
        assertEquals("7:54 PM", fields.time)
        assertEquals("ST•••••••Y E.", fields.person)
        assertEquals("+63 977 660 7132", fields.recipientNumber)
    }

    @Test
    fun extractsTheConfiguredQrRecipientNameAndPhoneFormat() {
        val fields = extractFields(
            """
                Express Send
                M** A** J.
                0965-5864-014
                Amount 560.00
                Total Amount Sent ₱560.00
                Ref No. 2038586335378
                Mar 9, 2026 7:54 PM
            """.trimIndent()
        )

        assertEquals("M.. A.. J.", fields.person)
        assertEquals("0965-5864-014", fields.recipientNumber)
    }

    @Test
    fun fillsConfiguredMaskedNameWhenItsPhoneIsClearlyRecognized() {
        val parsed = extractReceiptDetails(
            """
                Express Send
                Sent via GCash
                0965-5864-014
                Amount Sent ₱560.00
                Ref No. 2038586335378
                Mar 9, 2026 7:54 PM
            """.trimIndent()
        )

        assertEquals("M.. A.. J.", parsed.fields.person)
        assertEquals("0965-5864-014", parsed.fields.recipientNumber)
        assertEquals("recipient.registered-account-name", parsed.decisions.getValue("recipient name").pattern)
    }

    @Test
    fun doesNotInventRecipientWhenPhoneCannotBeRead() {
        val fields = extractFields("Express Send\nSent via GCash\nAmount Sent ₱560.00")

        assertEquals("", fields.person)
        assertEquals("", fields.recipientNumber)
    }

    @Test
    fun usesCanonicalMaskedAccountNameWhenOcrReadsDotsAsLetters() {
        val parsed = extractReceiptDetails(
            """
                Express Send
                Mee Aee J.
                0965-5864-014
                Amount Sent ₱560.00
            """.trimIndent()
        )

        assertEquals("M.. A.. J.", parsed.fields.person)
        assertEquals("recipient.registered-account-name", parsed.decisions.getValue("recipient name").pattern)
    }

    @Test
    fun prefersCurrencyAmountOverNearbyReferenceWhenOcrSplitsReceiptRows() {
        val fields = extractFields(
            """
                Amount
                Ref No. 2038586335378
                Total Amount Sent
                ₱560.00
                Mar 9, 2026 7:54 PM
            """.trimIndent()
        )

        assertEquals("560.00", fields.amount)
        assertEquals("2038586335378", fields.reference)
    }

    @Test
    fun amountSentWinsOverSeparateFeeAndCorrectsOcrLetterMistakes() {
        val parsed = extractReceiptDetails(
            """
                Cash-out fee ₱15.00
                Transaction Fee ₱2.00
                Amount Sent ₱56O.OO
                Reference No. 00123O5678
                Transaction Date Mar 9, 2026
                Time 7:54 PM
            """.trimIndent()
        )

        assertEquals("560.00", parsed.fields.amount)
        assertEquals("0012305678", parsed.fields.reference)
        assertEquals("amount.currency", parsed.decisions.getValue("amount").pattern)
        assertTrue(parsed.decisions.getValue("amount").reason.contains("amount label"))
    }

    @Test
    fun supportsNumericDatesTwentyFourHourTimesAndOcrConfusions() {
        val fields = extractFields("Transaction Date 0I/03/2O26\nDate & Time 0I/03/2O26 19:54")

        assertEquals("01/03/2026", fields.date)
        assertEquals("19:54", fields.time)
    }

    @Test
    fun supportsDayFirstDatesAndDotSeparatorTimesWithConfusableZeros() {
        val fields = extractFields("Reference No. 2038586335378\nAmount Sent 560.00\nTransaction Date 9 Mar 2026\n7.5O PM")

        assertEquals("9 Mar 2026", fields.date)
        assertEquals("7:50 PM", fields.time)
    }

    @Test
    fun rejectsInvalidDatesAndUnrelatedStatusBarTime() {
        val fields = extractFields("Status bar 7:54 PM\nReference No. 12345678\nAmount ₱560.00\nDate Feb 31, 2026")

        assertEquals("", fields.date)
        assertEquals("", fields.time)
    }

    @Test
    fun doesNotInventDateOrTimeWhenTheyAreMissing() {
        val fields = extractFields("Amount Sent ₱560.00\nReference No. 2038586335378")

        assertEquals("", fields.date)
        assertEquals("", fields.time)
    }

    @Test
    fun ignoresUnlabeledCalendarDatesFarFromTransactionDetails() {
        val fields = extractFields(
            """
                Amount Sent ₱560.00
                Reference No. 2038586335378
                Promotional message
                Other information
                Other information
                Other information
                Other information
                Mar 9, 2026
            """.trimIndent()
        )

        assertEquals("", fields.date)
    }
}
