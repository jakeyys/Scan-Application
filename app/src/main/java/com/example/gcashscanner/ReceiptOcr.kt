package com.example.gcashscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.example.gcashscanner.data.matchRegisteredRecipientByPhone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Calendar
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

internal data class ReceiptFields(
    val reference: String = "",
    val amount: String = "",
    val senderName: String = "",
    val person: String = "",
    val recipientNumber: String = "",
    val date: String = "",
    val time: String = ""
)

internal data class OcrFieldDecision(
    val value: String = "",
    val pattern: String = "none",
    val reason: String = "No reliable matching text was found.",
    val confidence: Int = 0
)

internal data class ReceiptOcrParse(
    val fields: ReceiptFields,
    val decisions: Map<String, OcrFieldDecision>
)

internal data class ReceiptOcrScanResult(
    val fields: ReceiptFields,
    val attempts: Int,
    val isGcashReceipt: Boolean = true
)

/** Runs bundled on-device OCR on an EXIF-corrected image, then retries incomplete results. */
internal suspend fun scanReceiptImage(
    context: Context,
    uri: Uri,
    onProgress: suspend (String) -> Unit = {}
): ReceiptOcrScanResult = withContext(Dispatchers.IO) {
    val original = decodeOrientedReceiptBitmap(context, uri)
    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    var attempts = 0
    var best: ReceiptOcrParse? = null
    var latestText: Text? = null
    val allRecognizedText = StringBuilder()

    suspend fun recognize(label: String, bitmap: Bitmap) {
        attempts++
        val text = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitText()
        latestText = text
        if (allRecognizedText.isNotEmpty()) allRecognizedText.append('\n')
        allRecognizedText.append(text.text)
        val parsed = extractReceiptDetails(text.text)
        logOcrAttempt(label, text.text, parsed)
        best = mergeOcrResults(
            best,
            parsed,
            preferVerifiedAmount = label == "contrast-sharpen",
            preferFocusedAmount = label == "amount-row-crop"
        )
    }

    try {
        recognize("original", original)
        val verifyAmount = best?.fields?.amount?.isNotBlank() == true || hasAmountLabel(latestText)
        if (best?.fields?.isCompleteForReview() != true || verifyAmount) {
            onProgress(if (verifyAmount) "Double-checking the amount and unclear details…" else "Improving contrast and checking unclear details…")
            val enhanced = enhanceReceiptBitmap(original)
            try {
                recognize("contrast-sharpen", enhanced)
                if (best?.fields?.isCompleteForReview() != true || verifyAmount || hasAmountLabel(latestText)) {
                    onProgress("Retrying the unclear receipt areas…")
                    val areas = targetedReceiptCrops(latestText, enhanced.width, enhanced.height, best?.fields ?: ReceiptFields())
                    for ((name, rect) in areas.take(3)) {
                        val crop = createUpscaledOcrCrop(enhanced, rect)
                        try {
                            recognize(name, crop)
                        } finally {
                            crop.recycle()
                        }
                        if (best?.fields?.isCompleteForReview() == true && (!verifyAmount || name == "amount-row-crop")) break
                    }
                }
            } finally {
                enhanced.recycle()
            }
        }
        ReceiptOcrScanResult(
            fields = best?.fields ?: ReceiptFields(),
            attempts = attempts,
            isGcashReceipt = isGcashReceiptText(allRecognizedText.toString())
        )
    } finally {
        recognizer.close()
        original.recycle()
    }
}

private fun ReceiptFields.isCompleteForReview(): Boolean = reference.isNotBlank() && amount.isNotBlank() &&
    person.isNotBlank() && recipientNumber.isNotBlank() && date.isNotBlank() && time.isNotBlank()

private fun mergeOcrResults(
    current: ReceiptOcrParse?,
    candidate: ReceiptOcrParse,
    preferVerifiedAmount: Boolean = false,
    preferFocusedAmount: Boolean = false
): ReceiptOcrParse {
    if (current == null) return candidate
    val merged = current.decisions.mapValues { (field, previous) ->
        val next = candidate.decisions[field] ?: return@mapValues previous
        val verifiedAmountTie = field == "amount" && preferVerifiedAmount &&
            next.value.isNotBlank() && next.confidence >= previous.confidence
        val focusedAmountCrop = field == "amount" && preferFocusedAmount && next.value.isNotBlank()
        if (next.value.isNotBlank() && (previous.value.isBlank() || next.confidence > previous.confidence || verifiedAmountTie || focusedAmountCrop)) next else previous
    }
    return ReceiptOcrParse(
        fields = ReceiptFields(
            reference = merged.getValue("reference").value,
            amount = merged.getValue("amount").value,
            person = merged.getValue("recipient name").value,
            recipientNumber = merged.getValue("recipient number").value,
            date = merged.getValue("date").value,
            time = merged.getValue("time").value
        ),
        decisions = merged
    )
}

internal fun decodeOrientedReceiptBitmap(context: Context, uri: Uri): Bitmap {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    val boundsStream = resolver.openInputStream(uri) ?: throw IOException("Could not open this receipt image.")
    boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("This image could not be decoded.")

    val sample = calculateSampleSize(bounds.outWidth, bounds.outHeight, MAX_OCR_IMAGE_SIDE)
    val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
    val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw IOException("This image could not be decoded.")
    val orientation = runCatching {
        resolver.openFileDescriptor(uri, "r")?.use { descriptor ->
            ExifInterface(descriptor.fileDescriptor).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
        }
    }
    if (matrix.isIdentity) return decoded
    return try {
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also { if (it !== decoded) decoded.recycle() }
    } catch (exception: Exception) {
        decoded.recycle()
        throw IOException("Could not correct the receipt image orientation.", exception)
    }
}

private fun calculateSampleSize(width: Int, height: Int, maxSide: Int): Int {
    var sample = 1
    while (maxOf(width, height) / sample > maxSide) sample *= 2
    return sample.coerceAtLeast(1)
}

/** Mild grayscale contrast and cross-kernel sharpening; original pixels remain the first OCR attempt. */
internal fun enhanceReceiptBitmap(source: Bitmap): Bitmap {
    val width = source.width
    val height = source.height
    val input = IntArray(width * height)
    val output = IntArray(width * height)
    source.getPixels(input, 0, width, 0, 0, width, height)
    fun luminance(color: Int): Float = .299f * Color.red(color) + .587f * Color.green(color) + .114f * Color.blue(color)
    for (y in 0 until height) {
        val above = (y - 1).coerceAtLeast(0) * width
        val row = y * width
        val below = (y + 1).coerceAtMost(height - 1) * width
        for (x in 0 until width) {
            val left = (x - 1).coerceAtLeast(0)
            val right = (x + 1).coerceAtMost(width - 1)
            val center = luminance(input[row + x])
            val sharpened = center * 1.5f - (luminance(input[row + left]) + luminance(input[row + right]) + luminance(input[above + x]) + luminance(input[below + x])) * .125f
            val contrasted = (((sharpened - 128f) * 1.24f) + 128f).toInt().coerceIn(0, 255)
            output[row + x] = Color.rgb(contrasted, contrasted, contrasted)
        }
    }
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setPixels(output, 0, width, 0, 0, width, height) }
}

private fun targetedReceiptCrops(text: Text?, width: Int, height: Int, fields: ReceiptFields): List<Pair<String, Rect>> {
    val lines = text?.textBlocks.orEmpty().flatMap { it.lines }
    val crops = mutableListOf<Pair<String, Rect>>()
    fun addLabelBand(label: String, matches: (String) -> Boolean) {
        if (crops.any { it.first == label }) return
        val labelIndex = lines.indexOfFirst { matches(it.text) }
        if (labelIndex < 0) return
        val box = lines[labelIndex].boundingBox ?: return
        val lineHeight = box.height().coerceAtLeast(1)
        val row = Rect(box)
        lines.mapNotNull { it.boundingBox }
            .filter { it.top <= box.bottom + lineHeight * 3 && it.bottom >= box.top - lineHeight }
            .forEach { row.union(it) }
        val horizontalPadding = maxOf(lineHeight * 4, (row.width() * .12f).toInt())
        val verticalPadding = maxOf(lineHeight * 2, (row.height() * .35f).toInt())
        val left = (row.left - horizontalPadding).coerceIn(0, width - 1)
        val top = (row.top - verticalPadding).coerceIn(0, height - 1)
        val right = (row.right + horizontalPadding).coerceIn(left + 1, width)
        val bottom = (row.bottom + verticalPadding).coerceIn(top + 1, height)
        crops += label to Rect(left, top, right, bottom)
    }
    addLabelBand("amount-row-crop") { AMOUNT_LABEL_PATTERN.containsMatchIn(it) && !FEE_LABEL_PATTERN.containsMatchIn(it) }
    if (fields.date.isBlank() || fields.time.isBlank()) addLabelBand("date-time-row-crop") {
        DATE_TIME_LABEL_PATTERN.containsMatchIn(it) || DATE_PATTERN.containsMatchIn(it) || TIME_PATTERN.containsMatchIn(it)
    }
    if (fields.reference.isBlank()) addLabelBand("reference-row-crop") { REFERENCE_LABEL_PATTERN.containsMatchIn(it) }
    if (crops.isEmpty() || crops.size < 3) {
        val top = (height * .12f).toInt().coerceIn(0, height - 1)
        val bottom = (height * .91f).toInt().coerceIn(top + 1, height)
        val rect = Rect(0, top, width, bottom)
        if (crops.none { it.second == rect }) crops += "receipt-body-crop" to rect
    }
    return crops.distinctBy { listOf(it.second.left, it.second.top, it.second.right, it.second.bottom) }
}

private fun createUpscaledOcrCrop(source: Bitmap, rect: Rect): Bitmap {
    val crop = Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())
    val maxSide = maxOf(crop.width, crop.height)
    val scale = minOf(3f, 2400f / maxSide).coerceAtLeast(1f)
    if (scale <= 1f) return crop
    return Bitmap.createScaledBitmap(
        crop,
        (crop.width * scale).roundToInt().coerceAtLeast(1),
        (crop.height * scale).roundToInt().coerceAtLeast(1),
        true
    ).also { crop.recycle() }
}

private fun hasAmountLabel(text: Text?): Boolean = text?.textBlocks.orEmpty()
    .flatMap { it.lines }
    .any { AMOUNT_LABEL_PATTERN.containsMatchIn(it.text) && !FEE_LABEL_PATTERN.containsMatchIn(it.text) }

internal fun isGcashReceiptText(text: String): Boolean {
    if (PAYMAYA_BRAND_PATTERN.containsMatchIn(text)) return false
    // Keep receipt fields locked only when OCR actually sees the GCash brand.
    // Generic transfer wording such as "Express Send" can appear on other apps.
    if (GCASH_WORD_PATTERN.containsMatchIn(text)) return true
    return false
}

private suspend fun <T> Task<T>.awaitText(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { result -> if (continuation.isActive) continuation.resume(result) }
    addOnFailureListener { error -> if (continuation.isActive) continuation.resumeWithException(error) }
    addOnCanceledListener { if (continuation.isActive) continuation.cancel() }
}

private fun logOcrAttempt(label: String, text: String, result: ReceiptOcrParse) {
    if (!com.example.gcashscanner.BuildConfig.DEBUG) return
    Log.d(OCR_LOG_TAG, "attempt=$label text=${text.take(MAX_LOGGED_OCR_CHARS)}")
    result.decisions.forEach { (field, decision) ->
        val status = if (decision.value.isBlank()) "REJECTED" else "ACCEPTED"
        Log.d(OCR_LOG_TAG, "$field $status pattern=${decision.pattern} confidence=${decision.confidence} reason=${decision.reason}")
    }
}

private const val OCR_LOG_TAG = "iScan-OCR"
private const val MAX_OCR_IMAGE_SIDE = 2200
private const val MAX_LOGGED_OCR_CHARS = 8000

private val GCASH_WORD_PATTERN = Regex("(?i)\\b(?:gcash|g\\s*cash)\\b")
private val PAYMAYA_BRAND_PATTERN = Regex("(?i)\\bpay\\s*m?aya\\b")
private val REFERENCE_LABEL_PATTERN = Regex("(?i)\\b(reference(?:\\s*(?:no|number)\\.?)?|ref\\s*(?:no|number)\\.?|transaction\\s*(?:id|no\\.?|number))\\b")
private val AMOUNT_LABEL_PATTERN = Regex("(?i)\\b(?:amount\\s+sent|total\\s+(?:amount\\s+)?sent|you\\s+sent|sent\\s+amount|transaction\\s+amount|payment\\s+amount|amount\\s+received|amount)\\b")
private val STRONG_AMOUNT_LABEL_PATTERN = Regex("(?i)\\b(?:amount\\s+sent|total\\s+(?:amount\\s+)?sent|you\\s+sent|sent\\s+amount|transaction\\s+amount|payment\\s+amount|amount\\s+received)\\b")
private val FEE_LABEL_PATTERN = Regex("(?i)\\b(?:cash[ -]?out\\s+fee|service\\s+fee|transaction\\s+fee|transfer\\s+fee|convenience\\s+fee|processing\\s+fee|fee|charge)\\b")
private val CURRENCY_AMOUNT_PATTERN = Regex("(?i)(?:₱|PHP|(?<![A-Za-z0-9])P)\\s*([0-9OIl|][0-9OIl|, ]*(?:\\.[0-9OIl|]{1,2})?)(?![0-9OIl|])")
private val DECIMAL_AMOUNT_PATTERN = Regex("(?<![0-9OIl|])([0-9OIl|][0-9OIl|, ]*\\.[0-9OIl|]{2})(?![0-9OIl|])")
private val STANDALONE_AMOUNT_PATTERN = Regex("(?i)^\\s*(?:(?:₱|PHP|P)\\s*)?([0-9OIl|][0-9OIl|,]*(?:\\.[0-9OIl|]{1,2})?)\\s*$")

private const val MONTH_NAMES_PATTERN = "(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|Sep(?:tember)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)"
private val MONTH_FIRST_DATE_PATTERN = Regex("(?i)\\b($MONTH_NAMES_PATTERN)\\s+([0-9OIl|]{1,2}),?\\s+([0-9OIl|]{2,4})\\b")
private val DAY_FIRST_DATE_PATTERN = Regex("(?i)\\b([0-9OIl|]{1,2})\\s+($MONTH_NAMES_PATTERN)\\s+([0-9OIl|]{2,4})\\b")
private val NUMERIC_DATE_PATTERN = Regex("(?<![A-Za-z0-9])([0-9OIl|]{1,4})[./-]([0-9OIl|]{1,2})[./-]([0-9OIl|]{2,4})(?![A-Za-z0-9])")
private val DATE_PATTERN = Regex("$MONTH_FIRST_DATE_PATTERN|$DAY_FIRST_DATE_PATTERN|$NUMERIC_DATE_PATTERN")
private val DATE_LABEL_PATTERN = Regex("(?i)\\b(?:transaction\\s+date|date\\s*(?:&|and)\\s*time|date)\\b")
private val NON_TRANSACTION_DATE_PATTERN = Regex("(?i)\\b(?:date\\s+of\\s+birth|birth(?:day)?|expires?|expiry|valid\\s+until|issued|registered)\\b")
private val DATE_TIME_LABEL_PATTERN = Regex("(?i)\\b(?:date\\s*(?:&|and)\\s*time|time|transaction\\s+date)\\b")
private val TIME_LABEL_PATTERN = Regex("(?i)\\btime\\b")
private val TIME_PATTERN = Regex("(?i)(?<![0-9A-Za-z])([0-9OIl|]{1,2})[:.;]([0-9OIl|]{2})\\s*([AP])\\.?\\s*M\\.?(?![A-Za-z])|(?<![0-9A-Za-z])([0-9OIl|]{1,2})[:.;]([0-9OIl|]{2})(?![0-9A-Za-z])")
private val PHONE_PATTERN = Regex("(?i)(?<![A-Za-z0-9])(?:(?:\\+?\\s*63|0)\\s*)?9(?:[\\s().-]*[0-9OIl|•●*xX·]){9}(?![0-9])")
private val RECIPIENT_LABEL_PATTERN = Regex("(?i)\\b(?:sent\\s+to|send\\s+to|paid\\s+to|transfer\\s+to|recipient|receiver|beneficiary|mobile\\s+number|account\\s+number)\\b")

/** Text parser with confidence, pattern names and rejection reasons for debug diagnostics. */
internal fun extractReceiptDetails(text: String): ReceiptOcrParse {
    val lines = text.replace('\u00a0', ' ').replace("\u200b", "").lines().map(String::trim).filter(String::isNotBlank)
    val reference = findReference(lines)
    val amount = findAmount(lines)
    val date = findReceiptDate(lines)
    val time = findReceiptTime(lines)
    val recipientNumber = findRecipientNumber(lines)
    val detectedName = findRecipientName(lines)
    val registeredRecipient = matchRegisteredRecipientByPhone(recipientNumber.value)
    val person = if (registeredRecipient != null) {
        OcrFieldDecision(
            value = registeredRecipient.receiptName,
            pattern = "recipient.registered-account-name",
            reason = if (detectedName.value.isBlank()) {
                "The recognized recipient number matched a configured receiving account; used its saved receipt-facing name because OCR did not read a name."
            } else {
                "The recognized recipient number matched a configured receiving account; used its saved receipt-facing name to avoid OCR errors in masked characters."
            },
            confidence = 92
        )
    } else detectedName
    return ReceiptOcrParse(
        fields = ReceiptFields(reference.value, amount.value, person.value, recipientNumber.value, date.value, time.value),
        decisions = linkedMapOf(
            "reference" to reference,
            "amount" to amount,
            "recipient name" to person,
            "recipient number" to recipientNumber,
            "date" to date,
            "time" to time
        )
    )
}

/** Kept as a small parser entry point for local unit tests. */
internal fun extractFields(text: String): ReceiptFields = extractReceiptDetails(text).fields

private fun findReference(lines: List<String>): OcrFieldDecision {
    val numberPattern = Regex("(?i)[0-9OIl|A-Z][0-9OIl|A-Z._:#/-]*(?:\\s+[0-9OIl|A-Z][0-9OIl|A-Z._:#/-]*)*")
    for (index in lines.indices) {
        val label = REFERENCE_LABEL_PATTERN.find(lines[index]) ?: continue
        val inline = lines[index].substring(label.range.last + 1).trim().trimStart(':', '#', '-', ' ')
        val valueLine = if (inline.isNotBlank()) inline else lines.getOrNull(index + 1).orEmpty()
        if (valueLine.isBlank()) continue
        val dateStart = DATE_PATTERN.find(valueLine)?.range?.first ?: valueLine.length
        val timeStart = TIME_PATTERN.find(valueLine)?.range?.first ?: valueLine.length
        val phoneStart = PHONE_PATTERN.find(valueLine)?.range?.first ?: valueLine.length
        val bounded = valueLine.substring(0, minOf(dateStart, timeStart, phoneStart)).trim().trimEnd(',', ';')
        val raw = numberPattern.find(bounded)?.value?.trim()?.trimEnd('.', ':', '#') ?: continue
        if (raw.length < 4) continue
        val compact = raw.filterNot(Char::isWhitespace)
        val numericLike = compact.all { it.isDigit() || it in "OolLI|.-" }
        val normalized = if (numericLike) normalizeNumericConfusables(raw) else raw.replace(Regex("\\s+"), " ")
        return OcrFieldDecision(normalized, if (numericLike && normalized != raw) "reference.numeric-OI-correction" else "reference.label", "Reference label matched; token was bounded before adjacent date, time, or phone text.", 100)
    }
    return OcrFieldDecision(reason = "No reference-number label and usable value were found.")
}

private data class AmountCandidate(
    val value: String,
    val confidence: Int,
    val pattern: String,
    val reason: String,
    val labelPriority: Int,
    val labelLine: Int
)

private fun findAmount(lines: List<String>): OcrFieldDecision {
    val candidates = mutableListOf<AmountCandidate>()
    for (index in lines.indices) {
        val line = lines[index]
        if (FEE_LABEL_PATTERN.containsMatchIn(line)) continue
        val labelMatch = STRONG_AMOUNT_LABEL_PATTERN.find(line) ?: AMOUNT_LABEL_PATTERN.find(line) ?: continue
        val strongLabel = STRONG_AMOUNT_LABEL_PATTERN.containsMatchIn(line)
        val normalizedLabel = labelMatch.value.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()
        // When GCash prints both "Amount" and "Total Amount Sent", the values should
        // agree. If OCR damages one of them, prefer the direct transaction Amount row.
        val labelPriority = when {
            normalizedLabel == "amount" -> 4
            normalizedLabel.contains("amount sent") && !normalizedLabel.startsWith("total") -> 3
            normalizedLabel.startsWith("total") -> 2
            else -> 1
        }
        val labelScore = if (strongLabel) 100 else 88
        var foundForLabel = false
        for (offset in 0..2) {
            val candidateLine = lines.getOrNull(index + offset) ?: continue
            if (FEE_LABEL_PATTERN.containsMatchIn(candidateLine) || REFERENCE_LABEL_PATTERN.containsMatchIn(candidateLine) || PHONE_PATTERN.containsMatchIn(candidateLine)) break
            if (offset > 0 && DATE_PATTERN.containsMatchIn(candidateLine)) break
            val inlinePart = if (offset == 0) candidateLine.substring((if (strongLabel) STRONG_AMOUNT_LABEL_PATTERN else AMOUNT_LABEL_PATTERN).find(candidateLine)?.range?.last?.plus(1) ?: labelMatch.range.last + 1).trim() else candidateLine
            val token = amountToken(inlinePart, allowBare = true)
                ?: amountToken(candidateLine, allowBare = true)
            if (token != null) {
                val positionBonus = if (offset == 0) 8 else 4 - offset
                val score = labelScore + positionBonus + token.second
                candidates += AmountCandidate(
                    value = token.first,
                    confidence = score,
                    pattern = token.third,
                    reason = "Matched amount label on line ${index + 1}; selected the nearest non-fee amount candidate.",
                    labelPriority = labelPriority,
                    labelLine = index
                )
                foundForLabel = true
                break
            }
        }
        if (!foundForLabel) continue
    }
    if (candidates.isNotEmpty()) {
        val grouped = candidates.groupBy { it.value }
        val chosen = grouped.entries
            .maxWithOrNull(
                compareBy<Map.Entry<String, List<AmountCandidate>>> { it.value.size }
                    .thenBy { it.value.maxOf(AmountCandidate::labelPriority) }
                    .thenBy { it.value.maxOf(AmountCandidate::confidence) }
                    // In a tie between different values, choose the earliest direct
                    // "Amount" row instead of trusting a possibly partial total row.
                    .thenBy { -it.value.minOf(AmountCandidate::labelLine) }
            )!!
        val best = chosen.value.maxWithOrNull(compareBy(AmountCandidate::labelPriority, AmountCandidate::confidence))!!
        val conflictingValues = grouped.keys.size > 1
        val reason = if (conflictingValues) {
            "Amount labels produced conflicting OCR values; preferred the direct Amount row, with repeated labeled values used as supporting evidence."
        } else {
            "Matched amount label on line ${best.labelLine + 1}; selected the nearest non-fee amount candidate."
        }
        return OcrFieldDecision(best.value, best.pattern, reason, best.confidence)
    }

    for ((index, line) in lines.withIndex()) {
        if (FEE_LABEL_PATTERN.containsMatchIn(line) || REFERENCE_LABEL_PATTERN.containsMatchIn(line) || DATE_PATTERN.containsMatchIn(line) || PHONE_PATTERN.containsMatchIn(line)) continue
        val token = amountToken(line)
        if (token != null) return OcrFieldDecision(token.first, "amount.currency-or-decimal-fallback", "No amount label was recognized; accepted a currency-marked or two-decimal money token on line ${index + 1}, excluding fees, references, dates, and phone numbers.", 58 + token.second)
    }
    return OcrFieldDecision(reason = "No amount label with a valid amount was found, and no safe currency/decimal fallback remained after excluding fee and identifier lines.")
}

/** Returns normalized number, evidence weight, and pattern; bare integers are accepted only in label context. */
private fun amountToken(line: String, allowBare: Boolean = false): Triple<String, Int, String>? {
    val currency = CURRENCY_AMOUNT_PATTERN.find(line)
    if (currency != null) normalizeMoney(currency.groupValues[1])?.let { return Triple(it, 12, "amount.currency") }
    val decimal = DECIMAL_AMOUNT_PATTERN.find(line)
    if (decimal != null) normalizeMoney(decimal.groupValues[1])?.let { return Triple(it, 8, "amount.decimal") }
    if (allowBare) {
        val withoutLabel = line.replace(AMOUNT_LABEL_PATTERN, "").trim().trim(':', '#', '-')
        val bare = STANDALONE_AMOUNT_PATTERN.matchEntire(withoutLabel)
            ?: STANDALONE_AMOUNT_PATTERN.matchEntire(line)
        if (bare != null) normalizeMoney(bare.groupValues[1])?.let { return Triple(it, 3, "amount.labeled-integer") }
    }
    return null
}

private fun normalizeMoney(raw: String): String? {
    val normalized = normalizeNumericConfusables(raw).replace(Regex("[\\s,]"), "")
    val amount = normalized.toBigDecimalOrNull() ?: return null
    if (amount <= java.math.BigDecimal.ZERO || amount.scale() > 2 || normalized.length > 24) return null
    return amount.setScale(minOf(amount.scale(), 2)).toPlainString()
}

private fun findReceiptDate(lines: List<String>): OcrFieldDecision {
    data class Candidate(val value: String, val score: Int, val pattern: String, val line: Int)
    val candidates = mutableListOf<Candidate>()
    val transactionAnchors = lines.indices.filter { index ->
        REFERENCE_LABEL_PATTERN.containsMatchIn(lines[index]) || AMOUNT_LABEL_PATTERN.containsMatchIn(lines[index]) ||
            RECIPIENT_LABEL_PATTERN.containsMatchIn(lines[index]) || PHONE_PATTERN.containsMatchIn(lines[index])
    }
    for ((index, line) in lines.withIndex()) {
        if (NON_TRANSACTION_DATE_PATTERN.containsMatchIn(line)) continue
        val labeled = DATE_LABEL_PATTERN.containsMatchIn(line)
        for (offset in 0..(if (labeled) 1 else 0)) {
            val candidateLine = lines.getOrNull(index + offset) ?: continue
            val match = findDateToken(candidateLine) ?: continue
            val anchorDistance = transactionAnchors.minOfOrNull { kotlin.math.abs(it - (index + offset)) }
            if (!labeled && (anchorDistance == null || anchorDistance > 4)) continue
            val contextBonus = if (anchorDistance == null) 0 else (12 - anchorDistance).coerceAtLeast(0)
            val combinedDateTimeBonus = if (TIME_PATTERN.containsMatchIn(candidateLine)) 5 else 0
            val score = if (labeled) 100 - offset else 72 + contextBonus + combinedDateTimeBonus
            candidates += Candidate(match.first, score, match.second, index + offset)
        }
    }
    val best = candidates.maxByOrNull { it.score } ?: return OcrFieldDecision(reason = "No valid date was found near a transaction field or date label; unrelated calendar dates were ignored.")
    return OcrFieldDecision(best.value, best.pattern, "Date token passed calendar-range checks${if (best.score >= 99) " and is near a date label" else ""} on line ${best.line + 1}.", best.score)
}

private fun findDateToken(line: String): Pair<String, String>? {
    val monthFirst = MONTH_FIRST_DATE_PATTERN.find(line)
    if (monthFirst != null) {
        val day = normalizeNumericConfusables(monthFirst.groupValues[2])
        val year = normalizeNumericConfusables(monthFirst.groupValues[3])
        val month = monthNumber(monthFirst.groupValues[1]) ?: return null
        if (!isValidDate(year, month, day)) return null
        val value = monthFirst.value.replace(monthFirst.groupValues[2], day).replace(monthFirst.groupValues[3], year)
        return value to "date.month-first"
    }
    val dayFirst = DAY_FIRST_DATE_PATTERN.find(line)
    if (dayFirst != null) {
        val day = normalizeNumericConfusables(dayFirst.groupValues[1])
        val year = normalizeNumericConfusables(dayFirst.groupValues[3])
        val month = monthNumber(dayFirst.groupValues[2]) ?: return null
        if (!isValidDate(year, month, day)) return null
        val value = dayFirst.value.replace(dayFirst.groupValues[1], day).replace(dayFirst.groupValues[3], year)
        return value to "date.day-first"
    }
    val numeric = NUMERIC_DATE_PATTERN.find(line) ?: return null
    val parts = (1..3).map { normalizeNumericConfusables(numeric.groupValues[it]) }
    val valid = isValidNumericDate(parts[0], parts[1], parts[2]) ?: return null
    val value = numeric.value.replace(Regex("[0-9OIl|]+")) { match -> normalizeNumericConfusables(match.value) }
    return value to "date.numeric-${valid}"
}

private fun monthNumber(raw: String): Int? = when (raw.lowercase(Locale.ROOT).take(3)) {
    "jan" -> 1; "feb" -> 2; "mar" -> 3; "apr" -> 4; "may" -> 5; "jun" -> 6
    "jul" -> 7; "aug" -> 8; "sep" -> 9; "oct" -> 10; "nov" -> 11; "dec" -> 12
    else -> null
}

private fun isValidNumericDate(first: String, second: String, third: String): String? {
    val a = first.toIntOrNull() ?: return null
    val b = second.toIntOrNull() ?: return null
    val c = third.toIntOrNull() ?: return null
    if (first.length == 4) return if (isValidDate(first, b, c.toString())) "yyyy-first" else null
    val year = normalizeYear(third)
    val monthFirstValid = isValidDate(year, a, b.toString())
    val dayFirstValid = isValidDate(year, b, a.toString())
    return when {
        monthFirstValid && dayFirstValid -> "ambiguous-numeric"
        monthFirstValid -> "month-first"
        dayFirstValid -> "day-first"
        else -> null
    }
}

private fun isValidDate(yearRaw: String, month: Int, dayRaw: String): Boolean {
    val year = normalizeYear(yearRaw).toIntOrNull() ?: return false
    val day = dayRaw.toIntOrNull() ?: return false
    if (month !in 1..12 || day !in 1..31) return false
    return runCatching {
        Calendar.getInstance(Locale.US).apply {
            isLenient = false
            clear()
            set(year, month - 1, day)
            timeInMillis
        }
    }.isSuccess
}

private fun normalizeYear(raw: String): String {
    val year = normalizeNumericConfusables(raw).toIntOrNull() ?: return raw
    return when (raw.length) {
        2 -> if (year < 70) (2000 + year).toString() else (1900 + year).toString()
        else -> year.toString()
    }
}

private fun findReceiptTime(lines: List<String>): OcrFieldDecision {
    data class Candidate(val value: String, val confidence: Int, val pattern: String, val lineIndex: Int)
    val candidates = mutableListOf<Candidate>()
    for ((index, line) in lines.withIndex()) {
        if (TIME_LABEL_PATTERN.containsMatchIn(line) || DATE_TIME_LABEL_PATTERN.containsMatchIn(line)) {
            for (offset in 0..1) {
                val candidate = lines.getOrNull(index + offset) ?: continue
                parseTimeToken(candidate)?.let { (value, pattern) -> candidates += Candidate(value, 100 - offset, pattern, index) }
            }
        }
        if (findDateToken(line) != null) {
            parseTimeToken(line)?.let { (value, pattern) -> candidates += Candidate(value, 98, pattern, index) }
            lines.getOrNull(index + 1)?.let { next -> parseTimeToken(next)?.let { (value, pattern) -> candidates += Candidate(value, 88, pattern, index + 1) } }
        }
    }
    val best = candidates.maxByOrNull { it.confidence } ?: return OcrFieldDecision(reason = "No valid time was found beside a receipt date or time label; unrelated status-bar times are ignored.")
    return OcrFieldDecision(best.value, best.pattern, "Time passed hour/minute validation and was linked to a time/date label or receipt-date line ${best.lineIndex + 1}.", best.confidence)
}

private fun parseTimeToken(line: String): Pair<String, String>? {
    val match = TIME_PATTERN.find(line) ?: return null
    val hasMeridiem = match.groupValues[3].isNotBlank()
    val rawHour = if (hasMeridiem) match.groupValues[1] else match.groupValues[4]
    val rawMinute = if (hasMeridiem) match.groupValues[2] else match.groupValues[5]
    val hour = normalizeNumericConfusables(rawHour).toIntOrNull() ?: return null
    val minute = normalizeNumericConfusables(rawMinute).toIntOrNull() ?: return null
    val meridiem = if (hasMeridiem) match.groupValues[3].uppercase(Locale.ROOT) else ""
    if (minute !in 0..59 || (hasMeridiem && hour !in 1..12) || (!hasMeridiem && hour !in 0..23)) return null
    val value = if (hasMeridiem) "$hour:${minute.toString().padStart(2, '0')} ${meridiem}M" else "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
    val correction = if (match.value.any { it in "OoIl|" }) "-OCR-digit-correction" else ""
    return value to "time.validated$correction"
}

private fun findRecipientNumber(lines: List<String>): OcrFieldDecision {
    for ((index, line) in lines.withIndex()) {
        val match = PHONE_PATTERN.find(line) ?: continue
        val raw = match.value.trim()
        val normalized = raw.map { when (it) { 'O', 'o' -> '0'; 'I', 'i', 'l', 'L', '|' -> '1'; else -> it } }.joinToString("")
        val nearRecipient = lines.getOrNull(index - 1)?.let { RECIPIENT_LABEL_PATTERN.containsMatchIn(it) } == true || RECIPIENT_LABEL_PATTERN.containsMatchIn(line)
        return OcrFieldDecision(normalized, if (normalized != raw) "recipient.phone-OI-correction" else "recipient.philippine-mobile", if (nearRecipient) "Matched Philippine mobile-number pattern next to recipient context." else "Matched Philippine mobile-number pattern in the receipt; other unrelated phone-like values are not used.", if (nearRecipient) 96 else 78)
    }
    return OcrFieldDecision(reason = "No Philippine mobile-number pattern was found.")
}

private fun findRecipientName(lines: List<String>): OcrFieldDecision {
    val phoneIndex = lines.indexOfFirst { PHONE_PATTERN.containsMatchIn(it) }
    val labelIndex = lines.indexOfFirst { RECIPIENT_LABEL_PATTERN.containsMatchIn(it) }
    fun clean(raw: String): String = raw
        .replace(RECIPIENT_LABEL_PATTERN, "")
        .replace(PHONE_PATTERN, "")
        .replace(Regex("(?i)\\b(?:sent via|gcash|payment successful|express send)\\b"), "")
        .trim(' ', ':', '-', '|')
    fun valid(raw: String): Boolean {
        val candidate = clean(raw)
        return candidate.length in 2..60 && candidate.count(Char::isLetter) >= 2 &&
            !Regex("(?i)\\b(reference|transaction|amount|total|date|time|receipt|successful|completed|mobile|account|fee)\\b").containsMatchIn(candidate)
    }
    if (labelIndex >= 0) {
        if (valid(lines[labelIndex])) return OcrFieldDecision(clean(lines[labelIndex]), "recipient.label-inline", "Recipient name is printed on the recipient label line.", 100)
        for (index in labelIndex + 1..minOf(labelIndex + 3, lines.lastIndex)) {
            if (valid(lines[index])) return OcrFieldDecision(clean(lines[index]), "recipient.label-following-line", "Recipient name was found immediately after a recipient label.", 96 - (index - labelIndex))
        }
    }
    if (phoneIndex > 0) {
        for (index in phoneIndex - 1 downTo maxOf(0, phoneIndex - 3)) {
            if (valid(lines[index])) return OcrFieldDecision(clean(lines[index]), "recipient.name-above-mobile", "Name-shaped text appears directly above the recipient mobile number.", 82 - (phoneIndex - index))
        }
    }
    return OcrFieldDecision(reason = "No name-shaped text was found near a recipient label or mobile number.")
}

private fun normalizeNumericConfusables(raw: String): String = raw.map { when (it) {
    'O', 'o' -> '0'
    'I', 'i', 'l', 'L', '|' -> '1'
    else -> it
} }.joinToString("")


