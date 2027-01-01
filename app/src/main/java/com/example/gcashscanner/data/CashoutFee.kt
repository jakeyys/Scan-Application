package com.example.gcashscanner.data

/** How the customer pays the cash-out fee for a receipt. */
enum class CashoutFeeMode(val storageValue: String, val label: String) {
    NONE("NONE", "No fee calculation"),
    DEDUCT_FROM_GCASH("DEDUCT_FROM_GCASH", "Fee paid through GCash (deducted)"),
    COLLECT_CASH_SEPARATELY("COLLECT_CASH_SEPARATELY", "Fee paid in actual cash");

    companion object {
        fun fromStorage(value: String): CashoutFeeMode = entries.firstOrNull { it.storageValue == value } ?: NONE
    }
}

/** One configured shop fee tier. Amounts are inclusive and stored as centavos. */
data class CashoutFeeTier(
    val label: String,
    val minimumCents: Long,
    val maximumCents: Long,
    val feeCents: Long
)

/** Central schedule transcribed from the shop's printed chart. */
val CASHOUT_FEE_TIERS: List<CashoutFeeTier> = buildList {
    val pesoRanges = listOf(
        Triple(1, 100, 5), Triple(101, 500, 10), Triple(501, 1_000, 15),
        Triple(1_001, 1_500, 20), Triple(1_501, 2_000, 30),
        Triple(2_001, 2_500, 40), Triple(2_501, 3_000, 50),
        Triple(3_001, 3_500, 60), Triple(3_501, 4_000, 70),
        Triple(4_001, 4_500, 80), Triple(4_501, 5_000, 90),
        Triple(5_001, 5_500, 100), Triple(5_501, 6_000, 110),
        Triple(6_001, 6_500, 120), Triple(6_501, 7_000, 130),
        Triple(7_001, 7_500, 140), Triple(7_501, 8_000, 150),
        Triple(8_001, 8_500, 160), Triple(8_501, 9_000, 170),
        Triple(9_001, 9_500, 180), Triple(9_501, 10_000, 190),
        Triple(10_001, 10_500, 200), Triple(10_501, 11_000, 210),
        Triple(11_001, 11_500, 220), Triple(11_501, 12_000, 230),
        Triple(12_001, 12_500, 240), Triple(12_501, 13_000, 250)
    )
    pesoRanges.forEach { (minimumPeso, maximumPeso, feePeso) ->
        val minimumCents = if (minimumPeso == 1) 100L else (minimumPeso - 1L) * 100L + 1L
        val maximumCents = maximumPeso * 100L
        add(CashoutFeeTier("₱${formatPeso(minimumPeso)}–₱${formatPeso(maximumPeso)}", minimumCents, maximumCents, feePeso * 100L))
    }
}

private fun formatPeso(value: Int): String = java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(value)

/** Returns the exact configured tier; decimal values fall into the next peso band. */
fun cashoutFeeTier(amountCents: Long?): CashoutFeeTier? {
    if (amountCents == null || amountCents <= 0L) return null
    return CASHOUT_FEE_TIERS.firstOrNull { amountCents in it.minimumCents..it.maximumCents }
}

/** Returns null when the amount is invalid or above the printed chart, so no fee is invented. */
fun cashoutFeeCents(amountCents: Long?): Long? = cashoutFeeTier(amountCents)?.feeCents

fun Receipt.cashToHandOverCents(): Long? {
    cashToReleaseCents?.let { return it }
    val amount = amountCents ?: return null
    return if (CashoutFeeMode.fromStorage(feePaymentMode) == CashoutFeeMode.DEDUCT_FROM_GCASH) {
        amount - (cashoutFeeCents ?: 0L)
    } else amount
}

/** Combined customer payment value: a deducted fee is already part of the GCash amount; a cash fee is added on top. */
fun totalAmountIncludingFeeCents(amountCents: Long?, feeCents: Long?, mode: CashoutFeeMode): Long? {
    val amount = amountCents ?: return null
    return if (mode == CashoutFeeMode.COLLECT_CASH_SEPARATELY) {
        runCatching { Math.addExact(amount, feeCents ?: 0L) }.getOrNull()
    } else amount
}

fun Receipt.totalAmountIncludingFeeCents(): Long? = totalCustomerPaymentCents ?: totalAmountIncludingFeeCents(
    amountCents, cashoutFeeCents, CashoutFeeMode.fromStorage(feePaymentMode)
)
