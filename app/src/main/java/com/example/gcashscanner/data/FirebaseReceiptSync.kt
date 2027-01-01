package com.example.gcashscanner.data

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.security.MessageDigest

/** Optional cloud backup. Room remains the source used by the UI and works without Firebase setup. */
class FirebaseReceiptSync private constructor(
    private val auth: FirebaseAuth,
    private val firestore: FirebaseFirestore,
    private val appContext: Context
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun cloudHistoryClearPending(): Boolean = appContext
        .getSharedPreferences("receipt_history_state", Context.MODE_PRIVATE)
        .getBoolean("cloud_history_clear_pending", false)

    fun syncAll(dao: ReceiptDao, onFinished: (Boolean, String) -> Unit) {
        if (cloudHistoryClearPending()) {
            onFinished(false, "Skipped Firebase restore because a history clear is pending.")
            return
        }
        withUser(onFinished) { uid ->
            val collection = receipts(uid)
            collection.get()
                .addOnSuccessListener { snapshot ->
                    if (cloudHistoryClearPending()) {
                        onFinished(false, "Skipped Firebase restore because a history clear is pending.")
                        return@addOnSuccessListener
                    }
                    ioScope.launch {
                        try {
                            if (cloudHistoryClearPending()) {
                                onFinished(false, "Skipped Firebase restore because a history clear is pending.")
                                return@launch
                            }
                            val localBefore = dao.getAll().associateBy { it.duplicateKey }
                            for (doc in snapshot.documents) {
                                if (cloudHistoryClearPending()) {
                                    onFinished(false, "Skipped Firebase restore because a history clear is pending.")
                                    return@launch
                                }
                                val receipt = doc.data?.let(::fromCloud) ?: continue
                                if (receipt.duplicateKey !in localBefore) dao.upsert(receipt)
                            }
                            val merged = dao.getAll()
                            if (merged.isEmpty()) onFinished(true, "Firebase sync is ready. There are no receipts to back up yet.")
                            else {
                                if (cloudHistoryClearPending()) {
                                    onFinished(false, "Skipped Firebase upload because a history clear is pending.")
                                    return@launch
                                }
                                val pending = merged.map { receipt ->
                                    collection.document(documentId(receipt.duplicateKey)).set(toCloud(receipt))
                                }
                                finishTasks(pending) { ok ->
                                    if (ok) onFinished(true, "Receipts synced with Firebase.")
                                    else onFinished(false, "Some receipts could not sync. Check your connection and Firestore rules.")
                                }
                            }
                        } catch (_: Exception) {
                            onFinished(false, "Could not merge cloud receipts with this phone's database.")
                        }
                    }
                }
                .addOnFailureListener { onFinished(false, "Could not read Firebase. Check Firestore setup and security rules.") }
        }
    }

    fun upload(receipt: Receipt, onFinished: (Boolean, String) -> Unit = { _, _ -> }) {
        if (cloudHistoryClearPending()) {
            onFinished(false, "Skipped Firebase backup because a history clear is pending.")
            return
        }
        withUser(onFinished) { uid ->
            receipts(uid).document(documentId(receipt.duplicateKey)).set(toCloud(receipt))
                .addOnSuccessListener { onFinished(true, "Receipt backed up to Firebase.") }
                .addOnFailureListener { onFinished(false, "Receipt saved on this phone, but Firebase backup failed.") }
        }
    }

    fun deleteCloud(receipt: Receipt, onFinished: (Boolean, String) -> Unit = { _, _ -> }) {
        if (cloudHistoryClearPending()) {
            onFinished(true, "The pending Firebase history clear will remove this receipt.")
            return
        }
        withUser(onFinished) { uid ->
            receipts(uid).document(documentId(receipt.duplicateKey)).delete()
                .addOnSuccessListener { onFinished(true, "Receipt removed from Firebase.") }
                .addOnFailureListener { onFinished(false, "Receipt was deleted on this device, but Firebase could not update.") }
        }
    }

    fun updateCloud(previous: Receipt, updated: Receipt, onFinished: (Boolean, String) -> Unit = { _, _ -> }) {
        if (cloudHistoryClearPending()) {
            onFinished(false, "Skipped Firebase update because a history clear is pending.")
            return
        }
        withUser(onFinished) { uid ->
            val collection = receipts(uid)
            val updatedDocument = collection.document(documentId(updated.duplicateKey))
            fun saveUpdated() {
                updatedDocument.set(toCloud(updated))
                    .addOnSuccessListener { onFinished(true, "Receipt updated in Firebase.") }
                    .addOnFailureListener { onFinished(false, "Receipt was updated on this device, but Firebase could not update.") }
            }
            if (previous.duplicateKey == updated.duplicateKey) saveUpdated()
            else collection.document(documentId(previous.duplicateKey)).delete()
                .addOnSuccessListener { saveUpdated() }
                .addOnFailureListener { onFinished(false, "Receipt was updated on this device, but its old Firebase entry could not be removed.") }
        }
    }

    fun deleteAllCloud(onFinished: (Boolean, String) -> Unit) {
        withUser(onFinished) { uid ->
            receipts(uid).get().addOnSuccessListener { snapshot ->
                val documents = snapshot.documents
                if (documents.isEmpty()) { onFinished(true, "Cloud receipt history is already empty."); return@addOnSuccessListener }
                val groups = documents.chunked(450)
                fun deleteGroup(index: Int) {
                    if (index >= groups.size) { onFinished(true, "Cloud history cleared."); return }
                    val batch = firestore.batch()
                    groups[index].forEach { document -> batch.delete(document.reference) }
                    batch.commit().addOnSuccessListener { deleteGroup(index + 1) }
                        .addOnFailureListener { onFinished(false, "Phone history cleared, but Firebase could not clear all cloud receipts.") }
                }
                deleteGroup(0)
            }.addOnFailureListener { onFinished(false, "Phone history cleared, but Firebase could not clear cloud receipts.") }
        }
    }

    private fun withUser(onFinished: (Boolean, String) -> Unit, action: (String) -> Unit) {
        val existing = auth.currentUser
        if (existing != null) { action(existing.uid); return }
        auth.signInAnonymously()
            .addOnSuccessListener { result ->
                val uid = result.user?.uid
                if (uid == null) onFinished(false, "Firebase did not provide a user ID.") else action(uid)
            }
            .addOnFailureListener { onFinished(false, "Firebase sign-in failed. Enable Anonymous sign-in in Firebase Authentication.") }
    }

    private fun receipts(uid: String) = firestore.collection("users").document(uid).collection("receipts")

    private fun toCloud(receipt: Receipt): Map<String, Any?> = mapOf(
        "reference" to receipt.reference,
        "duplicateKey" to receipt.duplicateKey,
        "amountCents" to receipt.amountCents,
        "senderName" to receipt.senderName,
        "person" to receipt.person,
        "receiptDate" to receipt.receiptDate,
        "receiptTime" to receipt.receiptTime,
        "recipientNumber" to receipt.recipientNumber,
        "feePaymentMode" to receipt.feePaymentMode,
        "cashoutFeeCents" to receipt.cashoutFeeCents,
        "cashoutFeeTier" to receipt.cashoutFeeTier,
        "feeBasisAmountCents" to receipt.feeBasisAmountCents,
        "recipientAccountId" to receipt.recipientAccountId,
        "recipientConfirmationMethod" to receipt.recipientConfirmationMethod,
        "cashToReleaseCents" to receipt.cashToReleaseCents,
        "totalCustomerPaymentCents" to receipt.totalCustomerPaymentCents,
        "savedAt" to receipt.savedAt
    )

    private fun fromCloud(data: Map<String, Any>): Receipt? {
        val reference = data["reference"] as? String ?: return null
        val key = data["duplicateKey"] as? String ?: return null
        return Receipt(
            reference = reference,
            duplicateKey = key,
            amountCents = (data["amountCents"] as? Number)?.toLong(),
            senderName = data["senderName"] as? String ?: "",
            person = data["person"] as? String ?: "",
            receiptDate = data["receiptDate"] as? String ?: "",
            receiptTime = data["receiptTime"] as? String ?: "",
            recipientNumber = data["recipientNumber"] as? String ?: "",
            savedAt = (data["savedAt"] as? Number)?.toLong() ?: System.currentTimeMillis(),
            imageUri = "",
            feePaymentMode = data["feePaymentMode"] as? String ?: CashoutFeeMode.NONE.storageValue,
            cashoutFeeCents = (data["cashoutFeeCents"] as? Number)?.toLong(),
            cashoutFeeTier = data["cashoutFeeTier"] as? String,
            feeBasisAmountCents = (data["feeBasisAmountCents"] as? Number)?.toLong(),
            recipientAccountId = data["recipientAccountId"] as? String,
            recipientConfirmationMethod = data["recipientConfirmationMethod"] as? String,
            cashToReleaseCents = (data["cashToReleaseCents"] as? Number)?.toLong(),
            totalCustomerPaymentCents = (data["totalCustomerPaymentCents"] as? Number)?.toLong()
        )
    }

    private fun documentId(key: String): String = MessageDigest.getInstance("SHA-256")
        .digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun finishTasks(tasks: List<Task<*>>, complete: (Boolean) -> Unit) {
        if (tasks.isEmpty()) { complete(true); return }
        Tasks.whenAllComplete(tasks).addOnSuccessListener { outcomes ->
            complete(outcomes.all { it.isSuccessful })
        }.addOnFailureListener { complete(false) }
    }

    companion object {
        fun create(context: Context): FirebaseReceiptSync? = try {
            val app = FirebaseApp.initializeApp(context.applicationContext) ?: return null
            FirebaseReceiptSync(FirebaseAuth.getInstance(app), FirebaseFirestore.getInstance(app), context.applicationContext)
        } catch (_: Exception) { null }
    }
}
