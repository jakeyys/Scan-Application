package com.example.gcashscanner.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "receipts", indices = [Index(value = ["duplicateKey"], unique = true)])
data class Receipt(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val reference: String,
    val duplicateKey: String,
    val amountCents: Long? = null,
    @ColumnInfo(defaultValue = "''") val senderName: String = "",
    val person: String = "",
    val receiptDate: String = "",
    val receiptTime: String = "",
    val recipientNumber: String = "",
    val savedAt: Long = System.currentTimeMillis(),
    val imageUri: String = "",
    @ColumnInfo(defaultValue = "'NONE'") val feePaymentMode: String = "NONE",
    val cashoutFeeCents: Long? = null,
    val cashoutFeeTier: String? = null,
    val feeBasisAmountCents: Long? = null,
    val recipientAccountId: String? = null,
    val recipientConfirmationMethod: String? = null,
    val cashToReleaseCents: Long? = null,
    val totalCustomerPaymentCents: Long? = null
)

@Dao interface ReceiptDao {
    @Query("SELECT * FROM receipts ORDER BY savedAt DESC") fun observeAll(): Flow<List<Receipt>>
    @Query("SELECT * FROM receipts ORDER BY savedAt DESC") suspend fun getAll(): List<Receipt>
    @Query("SELECT * FROM receipts WHERE id = :id") suspend fun get(id: Long): Receipt?
    @Query("SELECT * FROM receipts WHERE duplicateKey = :key LIMIT 1") suspend fun findByKey(key: String): Receipt?
    @Delete suspend fun delete(receipt: Receipt)
    @Query("DELETE FROM receipts") suspend fun deleteAll()
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(receipt: Receipt): Long
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsert(receipt: Receipt): Long
}

@Database(entities = [Receipt::class], version = 7, exportSchema = false)
abstract class ReceiptDatabase : RoomDatabase() {
    abstract fun receiptDao(): ReceiptDao
    companion object {
        @Volatile private var instance: ReceiptDatabase? = null
        fun get(context: Context): ReceiptDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, ReceiptDatabase::class.java, "receipts.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7).build().also { instance = it }
        }
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE receipts ADD COLUMN receiptTime TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE receipts ADD COLUMN recipientNumber TEXT NOT NULL DEFAULT ''")
            }
        }
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE receipts ADD COLUMN feePaymentMode TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE receipts ADD COLUMN cashoutFeeCents INTEGER")
            }
        }
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE receipts ADD COLUMN cashoutFeeTier TEXT")
                db.execSQL("ALTER TABLE receipts ADD COLUMN feeBasisAmountCents INTEGER")
            }
        }
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE receipts ADD COLUMN recipientAccountId TEXT")
                db.execSQL("ALTER TABLE receipts ADD COLUMN cashToReleaseCents INTEGER")
                db.execSQL("ALTER TABLE receipts ADD COLUMN totalCustomerPaymentCents INTEGER")
            }
        }
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE receipts ADD COLUMN recipientConfirmationMethod TEXT")
            }
        }
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE receipts ADD COLUMN senderName TEXT NOT NULL DEFAULT ''")
            }
        }
    }
}

fun referenceKey(reference: String): String {
    val trimmed = reference.trim()
    return if (trimmed.isNotEmpty() && trimmed.all { it.isDigit() || it.isWhitespace() }) trimmed.filterNot { it.isWhitespace() } else trimmed
}

fun parseAmountCents(raw: String): Long? {
    val cleaned = raw.trim().replace(",", "").replace("₱", "").replace("PHP", "", ignoreCase = true).trim()
    if (cleaned.isBlank()) return null
    val amount = cleaned.toBigDecimalOrNull() ?: throw IllegalArgumentException("Enter a valid amount, such as 250.00.")
    if (amount <= java.math.BigDecimal.ZERO || amount.scale() > 2) throw IllegalArgumentException("Amount must be greater than zero and use at most two decimal places.")
    return amount.movePointRight(2).longValueExact()
}
