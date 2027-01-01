package com.example.gcashscanner

import com.example.gcashscanner.data.CashoutFeeMode
import com.example.gcashscanner.data.CASHOUT_FEE_TIERS
import com.example.gcashscanner.data.Receipt
import com.example.gcashscanner.data.cashToHandOverCents
import com.example.gcashscanner.data.cashoutFeeCents
import com.example.gcashscanner.data.cashoutFeeTier
import com.example.gcashscanner.data.totalAmountIncludingFeeCents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CashoutFeeTest {
    @Test
    fun feeMatchesPrintedChartBoundariesIncludingDecimalTransitions() {
        assertEquals(500L, cashoutFeeCents(10_000L))          // ₱100 -> ₱5
        assertEquals(1_000L, cashoutFeeCents(10_001L))        // ₱100.01 -> ₱10
        assertEquals(1_000L, cashoutFeeCents(50_000L))        // ₱500 -> ₱10
        assertEquals(1_500L, cashoutFeeCents(50_001L))        // ₱500.01 -> ₱15
        assertEquals(1_500L, cashoutFeeCents(50_050L))        // ₱500.50 rounds into the next applicable tier
        assertEquals(1_500L, cashoutFeeCents(100_000L))       // ₱1,000 -> ₱15
        assertEquals(2_000L, cashoutFeeCents(100_001L))       // ₱1,000.01 -> ₱20
        assertEquals(2_000L, cashoutFeeCents(150_000L))       // ₱1,500 -> ₱20
        assertEquals(3_000L, cashoutFeeCents(150_001L))       // ₱1,500.01 -> ₱30
        assertEquals(4_000L, cashoutFeeCents(200_001L))       // ₱2,000.01 -> ₱40
        assertEquals(5_000L, cashoutFeeCents(250_001L))       // ₱2,500.01 -> ₱50
        assertEquals(6_000L, cashoutFeeCents(300_001L))       // ₱3,000.01 -> ₱60
        assertEquals(25_000L, cashoutFeeCents(1_300_000L))    // ₱13,000 -> ₱250
        assertEquals("₱101–₱500", cashoutFeeTier(10_001L)?.label)
    }

    @Test
    fun invalidAndOutOfChartAmountsHaveNoConfiguredFee() {
        assertNull(cashoutFeeCents(null))
        assertNull(cashoutFeeCents(0L))
        assertNull(cashoutFeeCents(-1L))
        assertNull(cashoutFeeCents(99L))
        assertNull(cashoutFeeCents(1_300_001L))
        assertNull(cashoutFeeCents(Long.MAX_VALUE))
    }

    @Test
    fun everyConfiguredFeeTierHasContinuousCentavoBoundaries() {
        CASHOUT_FEE_TIERS.forEachIndexed { index, tier ->
            assertEquals("fee at start of ${tier.label}", tier.feeCents, cashoutFeeCents(tier.minimumCents))
            assertEquals("fee at end of ${tier.label}", tier.feeCents, cashoutFeeCents(tier.maximumCents))
            if (index > 0) assertEquals(CASHOUT_FEE_TIERS[index - 1].maximumCents + 1L, tier.minimumCents)
        }
    }

    @Test
    fun cashToHandOverDependsOnFeePaymentChoice() {
        val deducted = Receipt(reference = "1", duplicateKey = "1", amountCents = 100_000L, feePaymentMode = CashoutFeeMode.DEDUCT_FROM_GCASH.storageValue, cashoutFeeCents = 1_500L)
        val separateCash = deducted.copy(feePaymentMode = CashoutFeeMode.COLLECT_CASH_SEPARATELY.storageValue)

        assertEquals(98_500L, deducted.cashToHandOverCents())
        assertEquals(100_000L, separateCash.cashToHandOverCents())
    }

    @Test
    fun combinedAmountAddsSeparateCashFeeButNotDeductedFeeTwice() {
        assertEquals(100_000L, totalAmountIncludingFeeCents(100_000L, 1_500L, CashoutFeeMode.DEDUCT_FROM_GCASH))
        assertEquals(101_500L, totalAmountIncludingFeeCents(100_000L, 1_500L, CashoutFeeMode.COLLECT_CASH_SEPARATELY))
    }

    @Test
    fun savedCalculationSnapshotsAreUsedForHistoryValues() {
        val receipt = Receipt(
            reference = "1", duplicateKey = "1", amountCents = 100_000L,
            feePaymentMode = CashoutFeeMode.COLLECT_CASH_SEPARATELY.storageValue,
            cashoutFeeCents = 1_500L, cashoutFeeTier = "₱501–₱1,000",
            feeBasisAmountCents = 100_000L, cashToReleaseCents = 100_000L,
            totalCustomerPaymentCents = 101_500L
        )

        assertEquals(100_000L, receipt.cashToHandOverCents())
        assertEquals(101_500L, receipt.totalAmountIncludingFeeCents())
    }
}
