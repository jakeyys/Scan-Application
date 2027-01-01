package com.example.gcashscanner.data

/** Receipt-facing details for one of the shop's registered receiving accounts. */
data class RegisteredRecipient(
    val id: String,
    val receiptName: String,
    val mobileNumber: String
)

/** The app owner's configured receiving account(s), matched against receipt details. */
object RecipientDirectory {
    val accounts: List<RegisteredRecipient> = listOf(
        RegisteredRecipient(
            id = "primary-receiving-account",
            receiptName = "M.. A.. J.",
            mobileNumber = "0965-5864-014"
        )
    )
}

/** Returns a single matching account, while preserving all masked text for display. */
fun matchRegisteredRecipient(
    receiptName: String,
    receiptMobile: String,
    accounts: List<RegisteredRecipient> = RecipientDirectory.accounts
): RegisteredRecipient? {
    if (receiptName.isBlank() || receiptMobile.isBlank()) return null
    val normalizedName = normalizeReceiptName(receiptName)
    val matches = accounts.filter { account ->
        normalizeReceiptName(account.receiptName) == normalizedName && phoneMatches(receiptMobile, account.mobileNumber)
    }
    return matches.singleOrNull()
}

/** Matches a unique registered account by its full or visibly masked mobile number. */
fun matchRegisteredRecipientByPhone(
    receiptMobile: String,
    accounts: List<RegisteredRecipient> = RecipientDirectory.accounts
): RegisteredRecipient? {
    if (receiptMobile.isBlank()) return null
    return accounts.filter { phoneMatches(receiptMobile, it.mobileNumber) }.singleOrNull()
}

private fun normalizeReceiptName(value: String): String = value.trim().uppercase()
    .filter { it.isLetterOrDigit() || it in "•●*·xX" }

private fun phoneMatches(receiptMobile: String, accountMobile: String): Boolean {
    val masked = receiptMobile.any { it in "•●*·xX" }
    val accountDigits = phoneDigits(accountMobile)
    if (masked) {
        val visibleSuffix = receiptMobile.takeLastWhile(Char::isDigit)
        return visibleSuffix.length >= 4 && accountDigits.endsWith(visibleSuffix)
    }
    return phoneDigits(receiptMobile) == accountDigits
}

private fun phoneDigits(value: String): String {
    val digits = value.filter(Char::isDigit)
    return when {
        digits.startsWith("63") -> digits.drop(2).removePrefix("0")
        digits.startsWith("0") -> digits.drop(1)
        else -> digits
    }
}
