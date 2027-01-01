package com.example.gcashscanner

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import com.example.gcashscanner.data.CashoutFeeMode
import com.example.gcashscanner.data.Receipt
import com.example.gcashscanner.data.cashToHandOverCents
import com.example.gcashscanner.data.totalAmountIncludingFeeCents
import java.io.OutputStream
import java.math.BigDecimal
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal enum class ReportPeriod { WEEKLY, MONTHLY, YEARLY }
internal data class ReceiptReport(val title: String, val start: Long, val endExclusive: Long, val receipts: List<Receipt>) {
    val totalCents: Long get() = receipts.sumOf { it.amountCents ?: 0L }
    val totalFeesCents: Long get() = receipts.sumOf { it.cashoutFeeCents ?: 0L }
    val totalCashToHandOverCents: Long get() = receipts.sumOf { it.cashToHandOverCents() ?: 0L }
    val totalAmountIncludingFeesCents: Long get() = receipts.sumOf { it.totalAmountIncludingFeeCents() ?: 0L }
    val totalDeductedFeesCents: Long get() = receipts.filter { CashoutFeeMode.fromStorage(it.feePaymentMode) == CashoutFeeMode.DEDUCT_FROM_GCASH }.sumOf { it.cashoutFeeCents ?: 0L }
    val totalSeparatelyPaidFeesCents: Long get() = receipts.filter { CashoutFeeMode.fromStorage(it.feePaymentMode) == CashoutFeeMode.COLLECT_CASH_SEPARATELY }.sumOf { it.cashoutFeeCents ?: 0L }
    val transactionCount: Int get() = receipts.size
}

internal fun buildReport(receipts: List<Receipt>, period: ReportPeriod, anchor: Date): ReceiptReport {
    val startCal = Calendar.getInstance().apply { time = anchor; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
    when (period) {
        ReportPeriod.WEEKLY -> {
            val daysFromMonday = (startCal.get(Calendar.DAY_OF_WEEK) + 5) % 7
            startCal.add(Calendar.DAY_OF_MONTH, -daysFromMonday)
        }
        ReportPeriod.MONTHLY -> { startCal.set(Calendar.DAY_OF_MONTH, 1) }
        ReportPeriod.YEARLY -> { startCal.set(Calendar.MONTH, Calendar.JANUARY); startCal.set(Calendar.DAY_OF_MONTH, 1) }
    }
    val start = startCal.timeInMillis
    val endCal = (startCal.clone() as Calendar).apply {
        when (period) { ReportPeriod.WEEKLY -> add(Calendar.DAY_OF_MONTH, 7); ReportPeriod.MONTHLY -> add(Calendar.MONTH, 1); ReportPeriod.YEARLY -> add(Calendar.YEAR, 1) }
    }
    val end = endCal.timeInMillis
    val formatter = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
    val title = when (period) {
        ReportPeriod.WEEKLY -> "Weekly report · ${formatter.format(Date(start))} – ${formatter.format(Date(end - 1))}"
        ReportPeriod.MONTHLY -> "Monthly report · ${SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(Date(start))}"
        ReportPeriod.YEARLY -> "Yearly report · ${SimpleDateFormat("yyyy", Locale.getDefault()).format(Date(start))}"
    }
    return ReceiptReport(title, start, end, receipts.filter { reportDate(it) in start until end }.sortedByDescending { reportDate(it) })
}

internal fun reportDate(receipt: Receipt): Long = parseReceiptDate(receipt.receiptDate)?.time ?: receipt.savedAt

private fun parseReceiptDate(value: String): Date? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null
    val patterns = listOf("M/d/yyyy", "d/M/yyyy", "M-d-yyyy", "d-M-yyyy", "yyyy-MM-dd", "MMM d, yyyy", "MMMM d, yyyy", "MMM d yyyy", "d MMM yyyy", "dd MMM yyyy")
    for (pattern in patterns) {
        try { return SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(trimmed) } catch (_: Exception) { }
    }
    return null
}

internal fun writePdfReport(output: OutputStream, report: ReceiptReport) {
    val document = PdfDocument()
    val pageWidth = 595
    val pageHeight = 842
    val margin = 40f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(45, 52, 67); textSize = 10f }
    val heading = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(48, 73, 215); textSize = 17f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    val reportHeading = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(45, 52, 67); textSize = 11f }
    val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(30, 37, 52); textSize = 10f; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(221, 226, 237); strokeWidth = 1f }
    var pageNumber = 0
    var page: PdfDocument.Page? = null
    var y = 0f
    fun newPage() {
        page?.let { document.finishPage(it) }
        pageNumber++
        page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
        val canvas = page!!.canvas
        canvas.drawText("iScan by lhando", margin, 42f, heading)
        canvas.drawText(report.title, margin, 64f, reportHeading)
        canvas.drawLine(margin, 80f, pageWidth - margin, 80f, dividerPaint)
        y = 104f
    }
    newPage()
    if (report.receipts.isEmpty()) page!!.canvas.drawText("No receipts for this period.", margin, y, paint)
    for (receipt in report.receipts) {
        val fields = listOf(
            "Reference number: ${receipt.reference.ifBlank { "Not detected" }}" to bold,
            "Sender name: ${receipt.senderName.ifBlank { "Not entered" }}" to paint,
            "Recipient name: ${receipt.person.ifBlank { "Not detected" }}" to paint,
            "Recipient number: ${receipt.recipientNumber.ifBlank { "Not detected" }}" to paint,
            "Cash-out fee: ${receipt.cashoutFeeCents?.let(::money) ?: "Not calculated"}" to paint,
            "Total amount including fee: ${receipt.totalAmountIncludingFeeCents()?.let(::money) ?: "Not available"}" to paint,
            "Receipt date: ${receipt.receiptDate.ifBlank { "Not detected" }}" to paint,
            "Receipt time: ${receipt.receiptTime.ifBlank { "Not detected" }}" to paint,
            "Saved: ${SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.getDefault()).format(Date(receipt.savedAt))}" to paint
        )
        val wrappedFields = fields.flatMap { (text, textPaint) -> wrapPdfText(text, textPaint, pageWidth - margin * 2).map { it to textPaint } }
        val blockHeight = wrappedFields.size * 15f + 20f
        if (y + blockHeight > pageHeight - 40f) newPage()
        wrappedFields.forEach { (line, textPaint) ->
            page!!.canvas.drawText(line, margin, y, textPaint)
            y += 15f
        }
        y += 5f
        page!!.canvas.drawLine(margin, y, pageWidth - margin, y, dividerPaint)
        y += 15f
    }
    document.finishPage(page!!)
    document.writeTo(output)
    document.close()
}

private fun wrapPdfText(text: String, paint: Paint, maxWidth: Float): List<String> {
    val lines = mutableListOf<String>()
    var currentLine = ""
    text.split(Regex("\\s+")).forEach { word ->
        val candidate = if (currentLine.isEmpty()) word else "$currentLine $word"
        if (currentLine.isNotEmpty() && paint.measureText(candidate) > maxWidth) {
            lines += currentLine
            currentLine = word
        } else currentLine = candidate
    }
    if (currentLine.isNotEmpty()) lines += currentLine
    return lines.ifEmpty { listOf("") }
}

internal fun writeExcelReport(output: OutputStream, report: ReceiptReport) {
    ZipOutputStream(output).use { zip ->
        fun entry(name: String, value: String) { zip.putNextEntry(ZipEntry(name)); zip.write(value.toByteArray(Charsets.UTF_8)); zip.closeEntry() }
        entry("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""")
        entry("_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
        entry("xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Receipt Report" sheetId="1" r:id="rId1"/></sheets></workbook>""")
        entry("xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
        val sheet = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        fun xml(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
        fun cell(ref: String, value: String) = "<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${xml(value)}</t></is></c>"
        fun numberCell(ref: String, value: String) = "<c r=\"$ref\"><v>$value</v></c>"
        val columns = listOf("Reference number", "Sender name", "Recipient name", "Recipient number", "Cash-out fee (PHP)", "Total amount including fee (PHP)", "Receipt date", "Receipt time", "Saved")
        sheet.append("<row r=\"1\">")
        columns.forEachIndexed { col, value -> sheet.append(cell("${('A'.code + col).toChar()}1", value)) }
        sheet.append("</row>")
        report.receipts.forEachIndexed { index, r ->
            val rowIndex = index + 2
            sheet.append("<row r=\"$rowIndex\">")
            sheet.append(cell("A$rowIndex", r.reference))
            sheet.append(cell("B$rowIndex", r.senderName))
            sheet.append(cell("C$rowIndex", r.person))
            sheet.append(cell("D$rowIndex", r.recipientNumber))
            r.cashoutFeeCents?.let { sheet.append(numberCell("E$rowIndex", decimalAmount(it))) } ?: sheet.append(cell("E$rowIndex", ""))
            r.totalAmountIncludingFeeCents()?.let { sheet.append(numberCell("F$rowIndex", decimalAmount(it))) } ?: sheet.append(cell("F$rowIndex", ""))
            sheet.append(cell("G$rowIndex", r.receiptDate))
            sheet.append(cell("H$rowIndex", r.receiptTime))
            sheet.append(cell("I$rowIndex", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(r.savedAt))))
            sheet.append("</row>")
        }
        sheet.append("</sheetData></worksheet>")
        entry("xl/worksheets/sheet1.xml", sheet.toString())
    }
}

private fun decimalAmount(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString()
private fun money(cents: Long): String = "₱" + NumberFormat.getNumberInstance(Locale.forLanguageTag("en-PH")).apply { minimumFractionDigits = 2; maximumFractionDigits = 2 }.format(BigDecimal.valueOf(cents, 2))
