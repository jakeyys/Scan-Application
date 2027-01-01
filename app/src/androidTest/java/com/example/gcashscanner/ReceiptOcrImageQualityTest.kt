package com.example.gcashscanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** End-to-end ML Kit checks using generated receipt images so real customer receipts are not stored in tests. */
@RunWith(AndroidJUnit4::class)
class ReceiptOcrImageQualityTest {
    @Test
    fun extractsKeyFieldsFromClearLowContrastAndExifRotatedReceipts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val variants = listOf(
            Triple("clear", Color.WHITE, Color.rgb(22, 42, 80)),
            Triple("low-contrast", Color.rgb(245, 245, 245), Color.rgb(160, 165, 175)),
            Triple("rotated-low-contrast", Color.rgb(245, 245, 245), Color.rgb(160, 165, 175))
        )
        variants.forEach { (label, background, ink) ->
            val imageDirectory = File(context.cacheDir, "images").apply { mkdirs() }
            val imageFile = File(imageDirectory, "ocr-test-$label.jpg")
            val bitmap = createReceiptImage(background, ink, upsideDown = label == "rotated-low-contrast")
            try {
                FileOutputStream(imageFile).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            } finally {
                bitmap.recycle()
            }
            if (label == "rotated-low-contrast") {
                ExifInterface(imageFile.absolutePath).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_180.toString())
                    saveAttributes()
                }
            }

            try {
                val imageUri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", imageFile)
                val scan = scanReceiptImage(context, imageUri)
                assertEquals("560.00", scan.fields.amount)
                assertEquals("Mar 9, 2026", scan.fields.date)
                assertEquals("7:54 PM", scan.fields.time)
                assertTrue("Expected a second amount verification pass for $label", scan.attempts >= 2)
            } finally {
                imageFile.delete()
            }
        }
    }

    @Test
    fun verifiesNineHundredFiftyAmountFromLowContrastReceipt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val imageDirectory = File(context.cacheDir, "images").apply { mkdirs() }
        val imageFile = File(imageDirectory, "ocr-test-950.jpg")
        val bitmap = createReceiptImage(Color.rgb(245, 245, 245), Color.rgb(160, 165, 175), amount = "950.00")
        try {
            FileOutputStream(imageFile).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            bitmap.recycle()
        }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", imageFile)
            val scan = scanReceiptImage(context, uri)
            assertEquals("950.00", scan.fields.amount)
            assertTrue("Expected an independent amount verification pass", scan.attempts >= 2)
        } finally {
            imageFile.delete()
        }
    }

    @Test
    fun extractsDetailsFromSharedExpressSendReceiptWhenPresentOnDevice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sharedImage = File(context.getExternalFilesDir("ocr-validation"), "shared-express-send.jpg")
        assumeTrue("Copy a sample to the app's ocr-validation folder to run this optional real-receipt check.", sharedImage.isFile)
        val localImage = File(File(context.cacheDir, "images").apply { mkdirs() }, "ocr-shared-test.jpg")
        try {
            sharedImage.copyTo(localImage, overwrite = true)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", localImage)
            val fields = scanReceiptImage(context, uri).fields
            assertEquals("560.00", fields.amount)
            assertTrue("Reference should be detected", fields.reference.isNotBlank())
            assertEquals("Mar 9, 2026", fields.date)
            assertEquals("7:54 PM", fields.time)
            assertTrue("Recipient name should be detected", fields.person.isNotBlank())
            assertTrue("Recipient number should be detected", fields.recipientNumber.isNotBlank())
        } finally {
            localImage.delete()
            sharedImage.delete()
        }
    }

    @Test
    fun readsFifteenHundredFromSharedPhotographedPhoneReceiptWhenPresentOnDevice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sharedImage = File(context.getExternalFilesDir("ocr-validation"), "shared-amount-1500.jpg")
        assumeTrue("Stage the photographed ₱1,500 receipt in the app's ocr-validation folder to run this check.", sharedImage.isFile)
        val localImage = File(File(context.cacheDir, "images").apply { mkdirs() }, "ocr-amount-1500-test.jpg")
        try {
            sharedImage.copyTo(localImage, overwrite = true)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", localImage)
            val fields = scanReceiptImage(context, uri).fields
            assertEquals("1500.00", fields.amount)
        } finally {
            localImage.delete()
            sharedImage.delete()
        }
    }

    private fun createReceiptImage(background: Int, ink: Int, upsideDown: Boolean = false, amount: String = "560.00"): Bitmap {
        val bitmap = Bitmap.createBitmap(1200, 1700, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(background)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            textSize = 58f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        if (upsideDown) canvas.rotate(180f, bitmap.width / 2f, bitmap.height / 2f)
        listOf(
            "GCash Express Send",
            "STXXXXXY E.",
            "+63 977 660 7132",
            "Amount Sent P$amount",
            "Ref No. 2038586335378",
            "Transaction Date Mar 9, 2026",
            "Time 7:54 PM"
        ).forEachIndexed { index, line -> canvas.drawText(line, 70f, 150f + index * 150f, paint) }
        return bitmap
    }
}
