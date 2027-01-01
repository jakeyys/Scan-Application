package com.example.gcashscanner

import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.LifecycleOwner
import com.example.gcashscanner.data.*
import com.example.gcashscanner.ui.theme.GCashReceiptScannerTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.NumberFormat
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        )
        setContent { GCashReceiptScannerTheme { ReceiptApp() } }
    }
}

private enum class ReceiptEntryAction { SCAN, UPLOAD }

private sealed interface StartupState {
    data object Loading : StartupState
    data object Failed : StartupState
    data class Ready(val dao: ReceiptDao) : StartupState
}

@Composable
private fun ReceiptApp() {
    val context = LocalContext.current
    val animationsEnabled = remember(context) { areSystemAnimationsEnabled(context) }
    var retryCount by remember { mutableIntStateOf(0) }
    var startup by remember { mutableStateOf<StartupState>(StartupState.Loading) }

    LaunchedEffect(context, retryCount) {
        startup = StartupState.Loading
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val dao = withContext(Dispatchers.IO) {
                ReceiptDatabase.get(context.applicationContext).receiptDao()
            }
            val firstValue = withTimeoutOrNull(15_000L) { dao.observeAll().first() }
                ?: throw IllegalStateException("Receipt storage did not respond.")
            firstValue.size // Wait for the initial local receipt query to finish before opening the app.
            val remainingSplashTime = 1_500L - (SystemClock.elapsedRealtime() - startedAt)
            if (animationsEnabled && remainingSplashTime > 0L) delay(remainingSplashTime)
            startup = StartupState.Ready(dao)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            startup = StartupState.Failed
        }
    }

    Box(Modifier.fillMaxSize()) {
        (startup as? StartupState.Ready)?.let { ReceiptAppContent(it.dao) }
        AnimatedVisibility(
            visible = startup !is StartupState.Ready,
            modifier = Modifier.fillMaxSize(),
            enter = EnterTransition.None,
            exit = if (animationsEnabled) fadeOut(tween(260)) else ExitTransition.None
        ) {
            when (val state = startup) {
                StartupState.Loading -> IScanSplashScreen(animationsEnabled)
                StartupState.Failed -> SplashRetryScreen(onRetry = { retryCount++ })
                is StartupState.Ready -> Spacer(Modifier.fillMaxSize())
            }
        }
    }
}

private fun areSystemAnimationsEnabled(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        ValueAnimator.areAnimatorsEnabled()
    } else {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }

@Composable
private fun IScanSplashScreen(animationsEnabled: Boolean) {
    val logoAlpha = remember { Animatable(if (animationsEnabled) 0f else 1f) }
    val logoScale = remember { Animatable(if (animationsEnabled) .9f else 1f) }
    LaunchedEffect(animationsEnabled) {
        if (animationsEnabled) {
            launch { logoAlpha.animateTo(1f, tween(780, easing = FastOutSlowInEasing)) }
            launch { logoScale.animateTo(1f, tween(900, easing = FastOutSlowInEasing)) }
        } else {
            logoAlpha.snapTo(1f)
            logoScale.snapTo(1f)
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.White).statusBarsPadding().navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        val logoSize = minOf(340.dp, maxWidth * .9f, maxHeight * .52f)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Image(
                painter = painterResource(R.drawable.iscan_logo),
                contentDescription = "iScan logo",
                modifier = Modifier.size(logoSize).graphicsLayer {
                    alpha = logoAlpha.value
                    scaleX = logoScale.value
                    scaleY = logoScale.value
                },
                contentScale = ContentScale.Fit
            )
            Spacer(Modifier.height(10.dp))
            if (animationsEnabled) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    color = Color(0xFF4055E8),
                    trackColor = Color(0xFFE8E9FF),
                    strokeWidth = 2.dp
                )
            } else {
                Box(Modifier.size(22.dp).border(2.dp, Color(0xFFE8E9FF), CircleShape))
            }
        }
    }
}

@Composable
private fun SplashRetryScreen(onRetry: () -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.White).statusBarsPadding().navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        val logoSize = minOf(300.dp, maxWidth * .82f, maxHeight * .45f)
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Image(
                painter = painterResource(R.drawable.iscan_logo),
                contentDescription = "iScan logo",
                modifier = Modifier.size(logoSize),
                contentScale = ContentScale.Fit
            )
            Spacer(Modifier.height(12.dp))
            Text("Couldn't open iScan", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text("Check your device storage, then try again.", color = Color(0xFF657085), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            Button(onClick = onRetry, shape = RoundedCornerShape(16.dp)) { Text("Try again") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReceiptAppContent(dao: ReceiptDao) {
    val context = LocalContext.current
    val receipts by dao.observeAll().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    var imageUri by remember { mutableStateOf<Uri?>(null) }
    var fields by remember { mutableStateOf(ReceiptFields()) }
    var manualEntry by remember { mutableStateOf(false) }
    var screen by remember { mutableStateOf("home") }
    var selected by remember { mutableStateOf<Receipt?>(null) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var duplicate by remember { mutableStateOf<Receipt?>(null) }
    var selectedFeeMode by remember { mutableStateOf(CashoutFeeMode.NONE) }
    var pendingEntryAction by remember { mutableStateOf<ReceiptEntryAction?>(null) }
    var scanOriginScreen by remember { mutableStateOf("home") }
    var independentlyConfirmedRecipient by remember { mutableStateOf<RegisteredRecipient?>(null) }
    var showRecipientVerification by remember { mutableStateOf(false) }
    var reportPeriod by remember { mutableStateOf(ReportPeriod.MONTHLY) }
    var reportAnchor by remember { mutableStateOf(Date()) }
    var pendingReport by remember { mutableStateOf<ReceiptReport?>(null) }
    var exportMessage by remember { mutableStateOf("") }
    var firebaseMessage by remember { mutableStateOf("") }
    var clearingHistory by remember { mutableStateOf(false) }
    var clearingCloudHistory by remember { mutableStateOf(false) }
    var clearHistoryMessage by remember { mutableStateOf("") }
    var historyActionMessage by remember { mutableStateOf("") }
    val firebaseSync = remember(context) { FirebaseReceiptSync.create(context) }
    val historyState = remember(context) { context.getSharedPreferences("receipt_history_state", Context.MODE_PRIVATE) }

    LaunchedEffect(firebaseSync) {
        if (firebaseSync == null) firebaseMessage = "Firebase isn't connected yet. Add your project config to enable cloud backup."
        else if (historyState.getBoolean("cloud_history_clear_pending", false)) {
            firebaseMessage = "Retrying Firebase history cleanup…"
            firebaseSync.deleteAllCloud { success, result ->
                if (success) historyState.edit().remove("cloud_history_clear_pending").apply()
                firebaseMessage = if (success) "Firebase history cleanup completed." else result
            }
        }
        else {
            firebaseMessage = "Connecting to Firebase…"
            firebaseSync.syncAll(dao) { _, result -> firebaseMessage = result }
        }
    }

    val pdfExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val report = pendingReport
        if (uri != null && report != null) scope.launch {
            exportMessage = "Creating PDF…"
            try {
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { writePdfReport(it, report) } ?: error("Could not open the selected file.") }
                exportMessage = "PDF report saved."
            } catch (e: Exception) { exportMessage = e.message ?: "Could not create the PDF report." }
        }
    }
    val excelExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) { uri ->
        val report = pendingReport
        if (uri != null && report != null) scope.launch {
            exportMessage = "Creating Excel file…"
            try {
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { writeExcelReport(it, report) } ?: error("Could not open the selected file.") }
                exportMessage = "Excel report saved."
            } catch (e: Exception) { exportMessage = e.message ?: "Could not create the Excel report." }
        }
    }
    fun reportFilename(extension: String) = "receipt-report-${SimpleDateFormat("yyyyMMdd", Locale.US).format(reportAnchor)}.$extension"

    fun clearReceiptHistory() {
        if (clearingHistory) return
        clearingHistory = true
        clearHistoryMessage = "Clearing saved receipts…"
        scope.launch {
            try {
                if (firebaseSync != null) historyState.edit().putBoolean("cloud_history_clear_pending", true).apply()
                dao.deleteAll()
                withContext(Dispatchers.IO) {
                    File(context.filesDir, "receipts").deleteRecursively()
                    File(context.cacheDir, "images").deleteRecursively()
                }
                selected = null
                if (firebaseSync == null) {
                    clearHistoryMessage = "History cleared from this device. Firebase backup isn't connected."
                } else {
                    clearingCloudHistory = true
                    clearHistoryMessage = "History cleared from this device. Removing the Firebase backup…"
                    firebaseSync.deleteAllCloud { success, result ->
                        if (success) historyState.edit().remove("cloud_history_clear_pending").apply()
                        clearHistoryMessage = if (success) "Receipt history and Firebase backup cleared."
                        else "Device history cleared. Firebase cleanup will retry next launch. $result"
                        clearingCloudHistory = false
                    }
                }
            } catch (e: Exception) {
                historyState.edit().remove("cloud_history_clear_pending").apply()
                clearHistoryMessage = e.message ?: "Could not clear receipt history. Please try again."
            } finally {
                clearingHistory = false
            }
        }
    }

    fun deleteHistoryReceipt(receipt: Receipt) {
        scope.launch {
            try {
                dao.delete(receipt)
                if (selected?.id == receipt.id) selected = null
                withContext(Dispatchers.IO) { deletePersistentReceiptImage(context, receipt.imageUri) }
                historyActionMessage = "Receipt ending ${lastFiveReferenceDigits(receipt.reference)} deleted from this device."
                firebaseSync?.deleteCloud(receipt) { success, result ->
                    if (!success) historyActionMessage = result
                }
            } catch (e: Exception) {
                historyActionMessage = e.message ?: "Could not delete this receipt. Please try again."
            }
        }
    }

    fun saveHistoryEdit(candidate: Receipt, onFinished: (String?) -> Unit) {
        scope.launch {
            try {
                val reference = candidate.reference.trim()
                require(reference.isNotBlank()) { "Enter a reference number." }
                val key = referenceKey(reference)
                val duplicate = dao.findByKey(key)
                require(duplicate == null || duplicate.id == candidate.id) { "Another saved receipt already uses that reference." }
                val previous = dao.get(candidate.id) ?: error("This receipt is no longer saved.")
                val mode = CashoutFeeMode.fromStorage(previous.feePaymentMode)
                val tier = if (mode == CashoutFeeMode.NONE) null else cashoutFeeTier(candidate.amountCents)
                val feeCents = tier?.feeCents
                val cashToRelease = candidate.amountCents?.let { amount ->
                    if (mode == CashoutFeeMode.DEDUCT_FROM_GCASH) amount - (feeCents ?: 0L) else amount
                }
                val totalPayment = if (feeCents != null) totalAmountIncludingFeeCents(candidate.amountCents, feeCents, mode) else null
                val recipientChanged = candidate.person != previous.person || candidate.recipientNumber != previous.recipientNumber
                val updated = candidate.copy(
                    reference = reference,
                    duplicateKey = key,
                    feePaymentMode = previous.feePaymentMode,
                    cashoutFeeCents = feeCents,
                    cashoutFeeTier = tier?.label,
                    feeBasisAmountCents = candidate.amountCents,
                    recipientAccountId = if (recipientChanged) null else previous.recipientAccountId,
                    recipientConfirmationMethod = if (recipientChanged) null else previous.recipientConfirmationMethod,
                    cashToReleaseCents = cashToRelease,
                    totalCustomerPaymentCents = totalPayment
                )
                dao.upsert(updated)
                historyActionMessage = "Receipt updated on this device."
                firebaseSync?.updateCloud(previous, updated) { success, result ->
                    if (!success) historyActionMessage = result
                }
                onFinished(null)
            } catch (e: Exception) {
                onFinished(e.message ?: "Could not update this receipt.")
            }
        }
    }

    fun reviewImage(uri: Uri) {
        busy = true; message = "Reading receipt…"; screen = "review"
        scope.launch {
            try {
                val scan = scanReceiptImage(context, uri) { progress ->
                    withContext(Dispatchers.Main.immediate) { message = progress }
                }
                val extracted = scan.fields
                imageUri = uri; fields = extracted; duplicate = null; independentlyConfirmedRecipient = null
                manualEntry = !scan.isGcashReceipt
                message = if (manualEntry) {
                    "This does not look like a GCash receipt. Fill in or correct the details below."
                } else if (extracted.reference.isBlank() || extracted.amount.isBlank() || extracted.date.isBlank() || extracted.time.isBlank()) {
                    "Some details were not detected reliably. Check the image and rescan if needed."
                } else "Receipt details automatically extracted."
                if (extracted.reference.isNotBlank()) {
                    duplicate = dao.findByKey(referenceKey(extracted.reference))
                    if (duplicate != null) message = "Reference already scanned"
                }
            } catch (_: Exception) {
                imageUri = uri; fields = ReceiptFields(); duplicate = null; independentlyConfirmedRecipient = null; manualEntry = true
                message = "Could not read this image. Enter the details manually or rescan a clearer photo."
            } finally {
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) reviewImage(uri) }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> val uri = cameraUri; if (ok && uri != null) reviewImage(uri) else message = "Photo canceled. Your saved receipts are unchanged." }

    fun beginEntry(action: ReceiptEntryAction) {
        scanOriginScreen = screen
        pendingEntryAction = action
    }

    fun continueEntry(mode: CashoutFeeMode) {
        val action = pendingEntryAction ?: return
        pendingEntryAction = null
        selectedFeeMode = mode
        fields = ReceiptFields()
        manualEntry = false
        imageUri = null
        duplicate = null
        independentlyConfirmedRecipient = null
        message = ""
        when (action) {
            ReceiptEntryAction.SCAN -> screen = "scan"
            ReceiptEntryAction.UPLOAD -> picker.launch("image/*")
        }
    }

    fun rescanReceipt() {
        scanOriginScreen = "review"; message = ""; busy = false; screen = "scan"
    }

    fun cancelEntry() {
        pendingEntryAction = null
        showRecipientVerification = false
        fields = ReceiptFields(); manualEntry = false; imageUri = null; duplicate = null; independentlyConfirmedRecipient = null; message = ""; busy = false
        screen = scanOriginScreen
    }

    val recipientMatch = remember(fields.person, fields.recipientNumber) { matchRegisteredRecipient(fields.person, fields.recipientNumber) }
    val confirmedRecipient = recipientMatch ?: independentlyConfirmedRecipient
    LaunchedEffect(manualEntry, fields.reference) {
        if (!manualEntry) return@LaunchedEffect
        val found = fields.reference.takeIf(String::isNotBlank)?.let { dao.findByKey(referenceKey(it)) }
        duplicate = found
        if (found != null) message = "Reference already scanned"
        else if (message == "Reference already scanned") message = "Reference checked. No saved match found."
    }

    val reviewError = remember(fields, imageUri, selectedFeeMode, duplicate, confirmedRecipient, manualEntry) {
        receiptValidationMessage(fields, imageUri, selectedFeeMode, duplicate, confirmedRecipient, manualEntry)
    }

    fun saveReceipt() {
        val validation = receiptValidationMessage(fields, imageUri, selectedFeeMode, duplicate, confirmedRecipient, manualEntry)
        if (validation != null) { message = validation; return }
        busy = true
        scope.launch {
            try {
                val key = referenceKey(fields.reference)
                val existing = dao.findByKey(key)
                if (existing != null) {
                    duplicate = existing; message = "Reference already scanned"; return@launch
                }
                val cents = fields.amount.takeIf(String::isNotBlank)?.let { requireNotNull(parseAmountCents(it)) }
                val transactionAmount = if (manualEntry) cents else requireNotNull(cents)
                val tier = transactionAmount?.let(::cashoutFeeTier)
                val feeCents = tier?.feeCents
                val cashToRelease = transactionAmount?.let { amount ->
                    if (selectedFeeMode == CashoutFeeMode.DEDUCT_FROM_GCASH) amount - (feeCents ?: 0L) else amount
                }
                val totalCustomerPayment = if (transactionAmount != null && feeCents != null) {
                    totalAmountIncludingFeeCents(transactionAmount, feeCents, selectedFeeMode)
                } else null
                val sourceImageUri = imageUri ?: error("Scan or select the receipt image again before saving.")
                val savedImageUri = withContext(Dispatchers.IO) { persistReceiptImage(context, sourceImageUri) }
                val savedReceipt = Receipt(
                    reference = fields.reference.trim(), duplicateKey = key, amountCents = transactionAmount,
                    senderName = fields.senderName.trim(), person = fields.person.trim(), receiptDate = fields.date.trim(), receiptTime = fields.time.trim(),
                    recipientNumber = fields.recipientNumber.trim(), imageUri = savedImageUri.toString(),
                    feePaymentMode = selectedFeeMode.storageValue, cashoutFeeCents = feeCents,
                    cashoutFeeTier = tier?.label, feeBasisAmountCents = transactionAmount,
                    recipientAccountId = confirmedRecipient?.id,
                    recipientConfirmationMethod = when {
                        recipientMatch != null -> "OCR_MATCH"
                        independentlyConfirmedRecipient != null -> "INDEPENDENT_CHECK"
                        else -> null
                    },
                    cashToReleaseCents = cashToRelease,
                    totalCustomerPaymentCents = totalCustomerPayment
                )
                val id = dao.insert(savedReceipt)
                if (id != -1L) firebaseSync?.upload(savedReceipt) { _, result -> firebaseMessage = result }
                if (id == -1L) {
                    duplicate = dao.findByKey(key); message = "Reference already scanned"; screen = "review"
                } else { message = "Transaction saved."; screen = "home" }
            } catch (e: Exception) {
                message = e.message ?: "Could not save this receipt. Please try again."
            } finally { busy = false }
        }
    }

    MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF3349D8), secondary = Color(0xFF8055E8), background = Color(0xFFF5F6FB), surface = Color.White)) {
        Box(Modifier.fillMaxSize()) {
        Scaffold(containerColor = Color(0xFFF3F6FD), contentWindowInsets = WindowInsets(0, 0, 0, 0), topBar = {
            if (screen !in listOf("home", "history", "reports", "settings")) {
                Box(Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(Color(0xFF159DF4), Color(0xFF3158EF), Color(0xFF7351EF))))) {
                    CenterAlignedTopAppBar(
                        title = { Text(when (screen) { "reportDetails" -> "Report details"; "scan" -> "Scan Receipt"; "review" -> "Review receipt"; else -> "Receipt details" }, fontWeight = FontWeight.Bold, color = Color.White) },
                        navigationIcon = { TextButton(onClick = { when (screen) { "reportDetails" -> screen = "reports"; "review" -> cancelEntry(); "scan" -> screen = scanOriginScreen; else -> screen = "home" } }) { Row(verticalAlignment = Alignment.CenterVertically) { LucideIcon(R.drawable.ic_lucide_chevron_left, Modifier.size(20.dp), Color.White); Text("Back", color = Color.White) } } },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, titleContentColor = Color.White, navigationIconContentColor = Color.White)
                    )
                }
            }
        }, bottomBar = {
            if (screen in listOf("home", "scan", "history", "reports", "reportDetails", "settings")) {
                val selectedTab = when (screen) {
                    "history" -> "history"
                    "reports", "reportDetails" -> "reports"
                    "settings" -> "settings"
                    else -> "home"
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().height(64.dp),
                        shape = RoundedCornerShape(50),
                        color = Color.White,
                        tonalElevation = 8.dp,
                        shadowElevation = 8.dp
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IslandNavigationItem("Home", R.drawable.ic_lucide_home, selectedTab == "home", Color(0xFF4055E8), Color(0xFF727B8C), Color(0xFFE9EDFF)) { screen = "home" }
                            IslandNavigationItem("History", R.drawable.ic_lucide_history, selectedTab == "history", Color(0xFF4055E8), Color(0xFF727B8C), Color(0xFFE9EDFF)) { screen = "history" }
                            IslandNavigationItem("Reports", R.drawable.ic_lucide_chart, selectedTab == "reports", Color(0xFF4055E8), Color(0xFF727B8C), Color(0xFFE9EDFF)) { screen = "reports" }
                            IslandNavigationItem("Settings", R.drawable.ic_lucide_settings, selectedTab == "settings", Color(0xFF4055E8), Color(0xFF727B8C), Color(0xFFE9EDFF)) { screen = "settings" }
                        }
                    }
                }
            }
        }) { padding ->
            when (screen) {
                "review" -> ReviewScreen(
                    fields = fields,
                    manualEntry = manualEntry,
                    onFieldsChange = { fields = it },
                    onMakeManual = {
                        manualEntry = true
                        independentlyConfirmedRecipient = null
                        message = "Manual entry enabled. Check and complete the receipt details."
                    },
                    uri = imageUri,
                    busy = busy,
                    message = message,
                    feeMode = selectedFeeMode,
                    feeTier = cashoutFeeTier(runCatching { parseAmountCents(fields.amount) }.getOrNull()),
                    recipientMatch = recipientMatch,
                    independentlyConfirmedRecipient = independentlyConfirmedRecipient,
                    verifyRecipient = { showRecipientVerification = true },
                    validationError = reviewError,
                    duplicate = duplicate,
                    viewExisting = { duplicate?.let { selected = it; screen = "details" } },
                    save = ::saveReceipt,
                    rescan = ::rescanReceipt,
                    cancel = ::cancelEntry,
                    padding = padding
                )
                "details" -> selected?.let { receipt ->
                    DetailScreen(receipt, padding) { updatedReceipt ->
                        dao.upsert(updatedReceipt)
                        if (selected?.id == updatedReceipt.id) selected = updatedReceipt
                    }
                }
                "scan" -> ScannerScreen(onImageCaptured = { reviewImage(it) }, onUpload = { picker.launch("image/*") }, padding = padding)
                "history" -> HistoryScreen(
                    receipts = receipts,
                    query = query,
                    setQuery = { query = it },
                    open = { r -> selected = r; screen = "details" },
                    onDelete = ::deleteHistoryReceipt,
                    onSaveEdit = ::saveHistoryEdit,
                    actionMessage = historyActionMessage,
                    padding = padding
                )
                "settings" -> SettingsScreen(
                    padding = padding,
                    clearHistoryBusy = clearingHistory,
                    clearingCloudHistory = clearingCloudHistory,
                    clearHistoryMessage = clearHistoryMessage,
                    onClearHistory = ::clearReceiptHistory
                )
                "reports" -> ReportsScreen(
                    receipts = receipts,
                    period = reportPeriod,
                    anchor = reportAnchor,
                    status = exportMessage,
                    onPeriod = { reportPeriod = it; exportMessage = "" },
                    onPrevious = { reportAnchor = shiftDate(reportAnchor, reportPeriod, -1) },
                    onNext = { reportAnchor = shiftDate(reportAnchor, reportPeriod, 1) },
                    onPdf = { report -> pendingReport = report; pdfExporter.launch(reportFilename("pdf")) },
                    onExcel = { report -> pendingReport = report; excelExporter.launch(reportFilename("xlsx")) },
                    padding = padding
                )
                "reportDetails" -> ReportDetailsScreen(
                    report = remember(receipts, reportPeriod, reportAnchor) { buildReport(receipts, reportPeriod, reportAnchor) },
                    period = reportPeriod,
                    onPeriod = { reportPeriod = it },
                    onPrevious = { reportAnchor = shiftDate(reportAnchor, reportPeriod, -1) },
                    onNext = { reportAnchor = shiftDate(reportAnchor, reportPeriod, 1) },
                    onOpenReceipt = { r -> selected = r; screen = "details" },
                    padding = padding
                )
                else -> HomeScreen(
                    receipts = receipts,
                    onScan = { beginEntry(ReceiptEntryAction.SCAN) },
                    onUpload = { beginEntry(ReceiptEntryAction.UPLOAD) },
                    onReports = { screen = "reports" },
                    onHistory = { screen = "history" },
                    onOpenReceipt = { r -> selected = r; screen = "details" },
                    padding = padding
                )
            }
        }
        if (pendingEntryAction != null) CashoutFeeChoiceDialog(
            onChoose = ::continueEntry,
            onDismiss = { pendingEntryAction = null }
        )
        if (showRecipientVerification) RecipientVerificationDialog(
            accounts = RecipientDirectory.accounts,
            onChoose = { account -> independentlyConfirmedRecipient = account; showRecipientVerification = false },
            onDismiss = { showRecipientVerification = false }
        )
        }
    }
}

@Composable private fun HomeScreen(
    receipts: List<Receipt>, onScan: () -> Unit, onUpload: () -> Unit, onReports: () -> Unit,
    onHistory: () -> Unit, onOpenReceipt: (Receipt) -> Unit, padding: PaddingValues
) {
    LazyColumn(Modifier.fillMaxSize().padding(padding).background(Color(0xFFF3F6FD)), verticalArrangement = Arrangement.spacedBy(0.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(bottomStart = 32.dp, bottomEnd = 32.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF159DF4), Color(0xFF3158EF), Color(0xFF7351EF))))
            ) {
                Canvas(Modifier.matchParentSize()) {
                    val wave = Path().apply {
                        moveTo(size.width * .48f, size.height)
                        cubicTo(size.width * .69f, size.height * .86f, size.width * .80f, size.height * .67f, size.width, size.height * .58f)
                        lineTo(size.width, size.height)
                        close()
                    }
                    drawPath(wave, Color.White.copy(alpha = .08f))
                    val accentCurve = Path().apply {
                        moveTo(size.width * .55f, size.height * .94f)
                        cubicTo(size.width * .73f, size.height * .85f, size.width * .83f, size.height * .73f, size.width, size.height * .68f)
                    }
                    drawPath(accentCurve, Color.White.copy(alpha = .14f), style = Stroke(width = 1.2.dp.toPx()))
                }

                Column(Modifier.fillMaxWidth().statusBarsPadding().padding(top = 12.dp, bottom = 18.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BrandLogoMark(Modifier.size(44.dp))
                        Text("iScan by lhando", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic, maxLines = 1, softWrap = false)
                        Spacer(Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(18.dp))
                    Text("Good Day!", Modifier.padding(horizontal = 22.dp), color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text("Scan and manage your GCash receipts and reference numbers.", Modifier.padding(horizontal = 22.dp), color = Color.White.copy(alpha = .92f), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item {
            Button(
                onClick = onScan,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp).height(56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3948F6), contentColor = Color.White),
                elevation = ButtonDefaults.buttonElevation(defaultElevation = 4.dp, pressedElevation = 1.dp),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(horizontal = 0.dp)
            ) {
                Box(Modifier.fillMaxSize()) {
                    Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        LucideIcon(R.drawable.ic_lucide_scan_text, Modifier.size(22.dp), Color.White)
                        Text("Scan Receipt", fontWeight = FontWeight.Bold)
                    }
                    LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.align(Alignment.CenterEnd).padding(end = 12.dp).size(19.dp), Color.White)
                }
             }
        }
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).shadow(3.dp, RoundedCornerShape(24.dp)).background(Color.White, RoundedCornerShape(24.dp)).padding(horizontal = 10.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Quick Actions", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    QuickAction(R.drawable.ic_lucide_upload, "Upload Receipt", Modifier.weight(1f), onUpload)
                    QuickAction(R.drawable.ic_lucide_chart, "Reports", Modifier.weight(1f), onReports)
                    QuickAction(R.drawable.ic_lucide_history, "History", Modifier.weight(1f), onHistory)
                }
            }
        }
        item {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(top = 10.dp).shadow(3.dp, RoundedCornerShape(24.dp)).background(Color.White, RoundedCornerShape(24.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Recent Scans", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onHistory).padding(horizontal = 5.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("View All", color = Color(0xFF4055E8), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.size(16.dp), Color(0xFF4055E8))
                    }
                }
                if (receipts.isEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp, horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        LucideIcon(R.drawable.ic_lucide_receipt, Modifier.size(36.dp), Color(0xFF6C62D9))
                        Spacer(Modifier.height(8.dp)); Text("Your scan history starts here", fontWeight = FontWeight.SemiBold)
                        Text("Scan or upload a receipt to save its details.", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    receipts.take(3).forEach { receipt ->
                        ReceiptListCard(
                            receipt,
                            Modifier.fillMaxWidth().clickable { onOpenReceipt(receipt) },
                            showSenderName = true,
                            referenceText = "Ref •••${lastFiveReferenceDigits(receipt.reference)}"
                        )
                    }
                }
            }
        }
    }
}

@Composable private fun BrandLogoMark(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val logo = remember {
        BitmapFactory.decodeResource(context.resources, R.drawable.iscan_logo).asImageBitmap()
    }
    Canvas(modifier) {
        drawImage(
            image = logo,
            srcOffset = IntOffset(380, 280),
            srcSize = IntSize(500, 500),
            dstSize = IntSize(size.width.toInt(), size.height.toInt()),
            filterQuality = FilterQuality.High
        )
    }
}

@Composable private fun SummaryCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(20.dp), elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)) {
        Column(Modifier.padding(16.dp)) { Text(label, color = Color.Gray, style = MaterialTheme.typography.labelMedium); Spacer(Modifier.height(5.dp)); Text(value, color = Color(0xFF3449D8), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge) }
    }
}

@Composable private fun CashoutFeeChoiceDialog(onChoose: (CashoutFeeMode) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = Color(0xFFF7F5FA),
        title = { Text("Choose fee payment", color = Color(0xFF20273A), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FeeModeOptionCard("Pay fee through GCash", "The fee is subtracted from the receipt amount.", false, true) { onChoose(CashoutFeeMode.DEDUCT_FROM_GCASH) }
                FeeModeOptionCard("Pay fee in actual cash", "Collect the fee separately in cash.", false, true) { onChoose(CashoutFeeMode.COLLECT_CASH_SEPARATELY) }
                Text("Calculation only. iScan does not move money from GCash.", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable private fun RecipientVerificationDialog(
    accounts: List<RegisteredRecipient>, onChoose: (RegisteredRecipient)->Unit, onDismiss: ()->Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = Color(0xFFF7F8FC),
        title = { Text("Verify the recipient", color = Color(0xFF20273A), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("Compare the receipt with your GCash records. Choosing an account records that you checked it independently; iScan cannot verify that a payment arrived.", color = Color(0xFF657085), style = MaterialTheme.typography.bodySmall)
                accounts.forEach { account ->
                    val lastFour = account.mobileNumber.filter(Char::isDigit).takeLast(4)
                    OutlinedButton(onClick = { onChoose(account) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(15.dp)) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                            Text(account.receiptName, color = Color(0xFF20273A), fontWeight = FontWeight.SemiBold)
                            Text("Registered account · ending $lastFour", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable private fun QuickAction(icon: Int, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Card(modifier.height(84.dp).clickable(onClick = onClick), colors = CardDefaults.cardColors(containerColor = Color(0xFFEEF0FF)), shape = RoundedCornerShape(19.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
        Column(Modifier.fillMaxSize().padding(vertical = 8.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            LucideIcon(icon, Modifier.size(23.dp), Color(0xFF4853D7))
            Spacer(Modifier.height(5.dp)); Text(label, color = Color(0xFF30344F), style = MaterialTheme.typography.labelSmall, maxLines = 2, textAlign = TextAlign.Center)
        }
    }
}

@Composable private fun ReceiptListCard(
    receipt: Receipt,
    modifier: Modifier = Modifier,
    showChevron: Boolean = false,
    showFeeDetails: Boolean = false,
    showSenderName: Boolean = false,
    referenceText: String? = null
) {
    Card(modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(18.dp), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
        Row(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(42.dp).background(Color(0xFFEFF0FF), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) { LucideIcon(R.drawable.ic_lucide_receipt, Modifier.size(23.dp), Color(0xFF5057D8)) }
            Column(Modifier.weight(1f)) {
                Text(referenceText ?: "Ref ${receipt.reference}", fontWeight = FontWeight.SemiBold, maxLines = 1)
                if (showSenderName) {
                    Text(
                        "Sender: ${receipt.senderName.ifBlank { "Not entered" }}",
                        color = Color(0xFF414B61),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
                Text(listOf(receipt.receiptDate, receipt.receiptTime).filter { it.isNotBlank() }.joinToString(" ").ifBlank { formatSaved(receipt.savedAt) }, color = Color.Gray, style = MaterialTheme.typography.labelSmall)
                if (showFeeDetails) {
                    val mode = CashoutFeeMode.fromStorage(receipt.feePaymentMode)
                    val modeText = when (mode) { CashoutFeeMode.DEDUCT_FROM_GCASH -> "GCash deduction"; CashoutFeeMode.COLLECT_CASH_SEPARATELY -> "Paid in cash"; CashoutFeeMode.NONE -> "No fee calculated" }
                    Text("Fee ${receipt.cashoutFeeCents?.let(::money) ?: "—"} · $modeText", color = Color.Gray, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    Text("Cash released ${receipt.cashToHandOverCents()?.let(::money) ?: "—"}", color = Color(0xFF3449D8), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(receipt.amountCents?.let(::money) ?: "—", color = Color(0xFF394BD1), fontWeight = FontWeight.Bold)
                ScanStatusBadge(receipt.scanState())
            }
            if (showChevron) LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.size(19.dp), Color(0xFF39465F))
        }
    }
}

@Composable private fun HistoryReceiptCard(
    receipt: Receipt,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(19.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(Modifier.size(42.dp).background(Color(0xFFEFF0FF), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                    LucideIcon(R.drawable.ic_lucide_receipt, Modifier.size(23.dp), Color(0xFF5057D8))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Ref •••${lastFiveReferenceDigits(receipt.reference)}", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text(
                        "Sender: ${receipt.senderName.ifBlank { "Not entered" }}",
                        color = Color(0xFF414B61),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                    Text(
                        listOf(receipt.receiptDate, receipt.receiptTime).filter { it.isNotBlank() }.joinToString(" ").ifBlank { formatSaved(receipt.savedAt) },
                        color = Color.Gray,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                    val mode = CashoutFeeMode.fromStorage(receipt.feePaymentMode)
                    val modeText = when (mode) {
                        CashoutFeeMode.DEDUCT_FROM_GCASH -> "GCash deduction"
                        CashoutFeeMode.COLLECT_CASH_SEPARATELY -> "Paid in cash"
                        CashoutFeeMode.NONE -> "No fee calculated"
                    }
                    Text("Fee ${receipt.cashoutFeeCents?.let(::money) ?: "—"} · $modeText", color = Color.Gray, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    Text("Cash released ${receipt.cashToHandOverCents()?.let(::money) ?: "—"}", color = Color(0xFF3449D8), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(receipt.amountCents?.let(::money) ?: "—", color = Color(0xFF394BD1), fontWeight = FontWeight.Bold, maxLines = 1)
                    ScanStatusBadge(receipt.scanState())
                }
                LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.size(18.dp), Color(0xFF39465F))
            }
            HorizontalDivider(color = Color(0xFFF0F1F6))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                HistoryActionChip("Edit", R.drawable.ic_lucide_pencil, Color(0xFF4055E8), Color(0xFFF0F2FF), onEdit)
                Spacer(Modifier.width(8.dp))
                HistoryActionChip("Delete", R.drawable.ic_lucide_trash, Color(0xFFBC3038), Color(0xFFFFF0F1), onDelete)
            }
        }
    }
}

@Composable private fun HistoryActionChip(
    label: String,
    icon: Int,
    tint: Color,
    background: Color,
    onClick: () -> Unit
) {
    Row(
        Modifier.clip(RoundedCornerShape(11.dp)).background(background).clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        LucideIcon(icon, Modifier.size(16.dp), tint)
        Text(label, color = tint, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable private fun ScannerScreen(onImageCaptured: (Uri) -> Unit, onUpload: () -> Unit, padding: PaddingValues) {
    val context = LocalContext.current
    val lifecycleOwner = context as? LifecycleOwner
    var hasCameraPermission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var flashOn by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf("") }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val previewView = remember(context) { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPermission = granted
        if (!granted) cameraError = "Camera permission is needed to scan a receipt. You can upload an image instead."
    }
    DisposableEffect(hasCameraPermission, lifecycleOwner, previewView) {
        if (hasCameraPermission && lifecycleOwner != null) {
            val future = ProcessCameraProvider.getInstance(context)
            val executor = ContextCompat.getMainExecutor(context)
            val listener = Runnable {
                try {
                    val provider = future.get()
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val capture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .setTargetRotation(previewView.display?.rotation ?: Surface.ROTATION_0)
                        .build()
                    provider.unbindAll()
                    val camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                    cameraProvider = provider
                    imageCapture = capture
                    boundCamera = camera
                    cameraError = ""
                } catch (_: Exception) { cameraError = "Could not start the camera. Try uploading a receipt image instead." }
            }
            future.addListener(listener, executor)
        }
        onDispose { cameraProvider?.unbindAll(); cameraProvider = null; imageCapture = null; boundCamera = null }
    }
    LaunchedEffect(boundCamera, flashOn) { boundCamera?.cameraControl?.enableTorch(flashOn) }

    fun captureReceipt() {
        val capture = imageCapture
        if (capture == null) {
            cameraError = if (hasCameraPermission) "Camera is still starting. Please wait a moment." else "Enable camera access or choose a receipt from Gallery."
            return
        }
        try {
            val dir = File(context.cacheDir, "images").apply { mkdirs() }
            val file = File.createTempFile("receipt_", ".jpg", dir)
            val options = ImageCapture.OutputFileOptions.Builder(file).build()
            capture.takePicture(options, ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    onImageCaptured(uri)
                }
                override fun onError(exception: ImageCaptureException) { cameraError = "Could not capture the receipt. Try again or upload an image." }
            })
        } catch (_: Exception) { cameraError = "Could not save the photo. Try again or upload an image." }
    }

    Column(Modifier.fillMaxSize().padding(padding).statusBarsPadding().background(Color(0xFFF3F6FD)).padding(horizontal = 18.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (hasCameraPermission) {
            Box(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(28.dp)).background(Color(0xFF171B2C))) {
                AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 50.dp)) {
                    val corner = 34.dp.toPx(); val stroke = 5.dp.toPx(); val w = size.width; val h = size.height
                    val c = Color(0xFF58A7FF)
                    listOf(
                        androidx.compose.ui.geometry.Offset(0f, 0f) to androidx.compose.ui.geometry.Offset(corner, 0f), androidx.compose.ui.geometry.Offset(0f, 0f) to androidx.compose.ui.geometry.Offset(0f, corner),
                        androidx.compose.ui.geometry.Offset(w, 0f) to androidx.compose.ui.geometry.Offset(w - corner, 0f), androidx.compose.ui.geometry.Offset(w, 0f) to androidx.compose.ui.geometry.Offset(w, corner),
                        androidx.compose.ui.geometry.Offset(0f, h) to androidx.compose.ui.geometry.Offset(corner, h), androidx.compose.ui.geometry.Offset(0f, h) to androidx.compose.ui.geometry.Offset(0f, h - corner),
                        androidx.compose.ui.geometry.Offset(w, h) to androidx.compose.ui.geometry.Offset(w - corner, h), androidx.compose.ui.geometry.Offset(w, h) to androidx.compose.ui.geometry.Offset(w, h - corner)
                    ).forEach { (start, end) -> drawLine(c, start, end, stroke) }
                }
                if (cameraError.isNotBlank()) Text(cameraError, Modifier.align(Alignment.BottomCenter).padding(14.dp).background(Color.Black.copy(alpha = .65f), RoundedCornerShape(10.dp)).padding(10.dp), color = Color.White, style = MaterialTheme.typography.bodySmall)
            }
        } else {
            Box(Modifier.fillMaxWidth().weight(1f).background(Brush.linearGradient(listOf(Color(0xFF24367A), Color(0xFF7454D9))), RoundedCornerShape(28.dp)), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    LucideIcon(R.drawable.ic_lucide_scan_text, Modifier.size(50.dp), Color.White)
                    Spacer(Modifier.height(12.dp)); Text("Camera access", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("Allow camera access to preview and capture a receipt here.", color = Color.White.copy(alpha = .85f), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(16.dp)); Button(onClick = { permissionRequest.launch(android.Manifest.permission.CAMERA) }) { Text("Enable camera") }
                }
            }
        }
        Text("Position the GCash receipt inside the frame and take a photo.", Modifier.padding(top = 12.dp), color = Color(0xFF535D70), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
            Column(Modifier.width(76.dp).clip(RoundedCornerShape(16.dp)).clickable(enabled = hasCameraPermission) { flashOn = !flashOn }.padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                LucideIcon(R.drawable.ic_lucide_zap, Modifier.size(22.dp), if (flashOn) Color(0xFF4655E8) else Color(0xFF566074))
                Text(if (flashOn) "Flash on" else "Flashlight", style = MaterialTheme.typography.labelSmall, color = Color(0xFF505A6C))
            }
            Box(Modifier.size(78.dp).border(4.dp, Brush.linearGradient(listOf(Color(0xFF6255FF), Color(0xFF238BFF))), CircleShape).padding(6.dp).clip(CircleShape).background(Brush.linearGradient(listOf(Color(0xFF4A54F6), Color(0xFF793BE7)))).clickable(enabled = hasCameraPermission && imageCapture != null, onClick = ::captureReceipt), contentAlignment = Alignment.Center) {
                Box(Modifier.size(55.dp).border(2.dp, Color.White.copy(alpha = .85f), CircleShape).background(Color(0xFF4A54F6), CircleShape))
            }
            Column(Modifier.width(76.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onUpload).padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                LucideIcon(R.drawable.ic_lucide_upload, Modifier.size(22.dp), Color(0xFF4655E8))
                Text("Gallery", style = MaterialTheme.typography.labelSmall, color = Color(0xFF505A6C))
            }
        }
        if (cameraError.isNotBlank()) Text(cameraError, Modifier.padding(top = 3.dp), color = Color(0xFFB3261E), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        Text("OCR reads receipt text but does not verify a GCash payment.", Modifier.padding(top = 3.dp), color = Color.Gray, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
    }
}

@Composable private fun HistoryScreen(
    receipts: List<Receipt>, query: String, setQuery: (String) -> Unit, open: (Receipt) -> Unit,
    onDelete: (Receipt) -> Unit,
    onSaveEdit: (Receipt, (String?) -> Unit) -> Unit,
    actionMessage: String,
    padding: PaddingValues
) {
    var newestFirst by remember { mutableStateOf(true) }
    var selectedFilter by remember { mutableStateOf(HistoryFilter.ALL) }
    var pendingDelete by remember { mutableStateOf<Receipt?>(null) }
    var editingReceipt by remember { mutableStateOf<Receipt?>(null) }
    val filtered = receipts.filter { receipt ->
        val matchesQuery = receipt.reference.contains(query, true) || receipt.senderName.contains(query, true) || receipt.person.contains(query, true) || receipt.recipientNumber.contains(query, true) || (receipt.amountCents?.let(::money)?.contains(query, true) == true)
        val matchesFilter = when (selectedFilter) {
            HistoryFilter.ALL -> true
            HistoryFilter.COMPLETED -> receipt.scanState() == ScanState.COMPLETE
            HistoryFilter.INCOMPLETE -> receipt.scanState() == ScanState.INCOMPLETE
            HistoryFilter.UNREADABLE -> receipt.scanState() == ScanState.UNREADABLE
        }
        matchesQuery && matchesFilter
    }.let { list -> if (newestFirst) list.sortedByDescending { it.savedAt } else list.sortedBy { it.savedAt } }
    LazyColumn(Modifier.fillMaxSize().padding(padding).background(Color(0xFFF3F6FD)), verticalArrangement = Arrangement.spacedBy(13.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { CompactGradientHeader("History") }
        if (actionMessage.isNotBlank()) item {
            Text(
                actionMessage,
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                color = if (actionMessage.contains("could not", true) || actionMessage.startsWith("Could not")) Color(0xFFB3261E) else Color(0xFF596579),
                style = MaterialTheme.typography.bodySmall
            )
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = setQuery,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                placeholder = { Text("Search reference number, amount...", maxLines = 1) },
                leadingIcon = { LucideIcon(R.drawable.ic_lucide_search, Modifier.size(20.dp), Color.Gray) },
                singleLine = true,
                shape = RoundedCornerShape(17.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = Color.White,
                    focusedContainerColor = Color.White,
                    unfocusedBorderColor = Color(0xFFE2E7F1),
                    focusedBorderColor = Color(0xFF5362E8)
                )
            )
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = selectedFilter == HistoryFilter.ALL, onClick = { selectedFilter = HistoryFilter.ALL }, label = { Text("All") })
                FilterChip(selected = selectedFilter == HistoryFilter.COMPLETED, onClick = { selectedFilter = HistoryFilter.COMPLETED }, label = { Text("Completed") })
                FilterChip(selected = selectedFilter == HistoryFilter.INCOMPLETE, onClick = { selectedFilter = HistoryFilter.INCOMPLETE }, label = { Text("Incomplete") })
                FilterChip(selected = selectedFilter == HistoryFilter.UNREADABLE, onClick = { selectedFilter = HistoryFilter.UNREADABLE }, label = { Text("Unreadable") })
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${filtered.size} receipts", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { newestFirst = !newestFirst }) { Text(if (newestFirst) "Newest first" else "Oldest first"); Text("⌄", color = Color.Gray, style = MaterialTheme.typography.titleMedium) }
            }
        }
        if (filtered.isEmpty()) item {
            Card(Modifier.padding(horizontal = 18.dp), colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    LucideIcon(R.drawable.ic_lucide_receipt, Modifier.size(38.dp), Color(0xFF6855DC))
                    Text(if (receipts.isEmpty()) "No scans yet" else "No receipts match", fontWeight = FontWeight.SemiBold)
                    Text(if (receipts.isEmpty()) "Scanned receipts you save will appear here." else "Try a different search or filter.", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (filtered.isNotEmpty()) item {
            Card(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(24.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    filtered.forEach { receipt ->
                        HistoryReceiptCard(
                            receipt = receipt,
                            onOpen = { open(receipt) },
                            onEdit = { editingReceipt = receipt },
                            onDelete = { pendingDelete = receipt }
                        )
                    }
                }
            }
        }
    }
    pendingDelete?.let { receipt ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete this receipt?") },
            text = { Text("Receipt ending ${lastFiveReferenceDigits(receipt.reference)} will be removed from this device and Firebase backup when connected.") },
            confirmButton = {
                TextButton(onClick = { pendingDelete = null; onDelete(receipt) }, colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFC62828))) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } }
        )
    }
    editingReceipt?.let { receipt ->
        EditReceiptDialog(
            receipt = receipt,
            onDismiss = { editingReceipt = null },
            onSave = { updated, onFinished ->
                onSaveEdit(updated) { error ->
                    if (error == null) editingReceipt = null
                    onFinished(error)
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun EditReceiptDialog(
    receipt: Receipt,
    onDismiss: () -> Unit,
    onSave: (Receipt, (String?) -> Unit) -> Unit
) {
    var reference by remember(receipt.id) { mutableStateOf(receipt.reference) }
    var amount by remember(receipt.id) { mutableStateOf(receipt.amountCents?.let(::money)?.removePrefix("₱").orEmpty()) }
    var senderName by remember(receipt.id) { mutableStateOf(receipt.senderName) }
    var recipientName by remember(receipt.id) { mutableStateOf(receipt.person) }
    var recipientNumber by remember(receipt.id) { mutableStateOf(receipt.recipientNumber) }
    var receiptDate by remember(receipt.id) { mutableStateOf(receipt.receiptDate) }
    var receiptTime by remember(receipt.id) { mutableStateOf(receipt.receiptTime) }
    var saveError by remember(receipt.id) { mutableStateOf("") }
    var saving by remember(receipt.id) { mutableStateOf(false) }
    var showDatePicker by remember(receipt.id) { mutableStateOf(false) }
    var showTimePicker by remember(receipt.id) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("Edit receipt") },
        text = {
            Column(
                Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                OutlinedTextField(reference, { reference = it }, label = { Text("Reference number") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(amount, { amount = it }, label = { Text("Amount (₱)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(senderName, { senderName = it }, label = { Text("Sender name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(recipientName, { recipientName = it }, label = { Text("Recipient name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(recipientNumber, { recipientNumber = it }, label = { Text("Recipient number") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = receiptDate,
                    onValueChange = {},
                    label = { Text("Receipt date") },
                    placeholder = { Text("Choose date") },
                    readOnly = true,
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = { showDatePicker = true }) {
                            LucideIcon(R.drawable.ic_lucide_calendar, Modifier.size(19.dp), Color(0xFF4055E8))
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = receiptTime,
                    onValueChange = {},
                    label = { Text("Receipt time") },
                    placeholder = { Text("Choose time") },
                    readOnly = true,
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = { showTimePicker = true }) {
                            LucideIcon(R.drawable.ic_lucide_clock, Modifier.size(19.dp), Color(0xFF4055E8))
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (saveError.isNotBlank()) Text(saveError, color = Color(0xFFB3261E), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                val normalizedReference = reference.trim()
                if (normalizedReference.isBlank()) {
                    saveError = "Enter a reference number."
                    return@TextButton
                }
                val parsedAmount = if (amount.isBlank()) null else runCatching { parseAmountCents(amount) }.getOrElse {
                    saveError = it.message ?: "Enter a valid amount."
                    return@TextButton
                }
                saveError = ""
                saving = true
                onSave(
                    receipt.copy(
                        reference = normalizedReference,
                        duplicateKey = referenceKey(normalizedReference),
                        amountCents = parsedAmount,
                        senderName = senderName.trim(),
                        person = recipientName.trim(),
                        recipientNumber = recipientNumber.trim(),
                        receiptDate = receiptDate.trim(),
                        receiptTime = receiptTime.trim()
                    )
                ) { error ->
                    saving = false
                    if (error != null) saveError = error
                }
            }) { Text(if (saving) "Saving…" else "Save changes") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("Cancel") } }
    )

    if (showDatePicker) {
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = parseReceiptDateMillis(receiptDate) ?: currentDateUtcMillis()
        )
        val dateColors = DatePickerDefaults.colors(
            containerColor = Color(0xFFF8F9FF),
            selectedDayContainerColor = Color(0xFF4055E8),
            selectedDayContentColor = Color.White,
            todayDateBorderColor = Color(0xFF8055E8)
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            shape = RoundedCornerShape(24.dp),
            colors = dateColors,
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { receiptDate = formatReceiptDate(it) }
                        showDatePicker = false
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF4055E8))
                ) { Text("Set date") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }, colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF8055E8))) { Text("Cancel") }
            }
        ) {
            DatePicker(state = datePickerState, showModeToggle = false, colors = dateColors)
        }
    }

    if (showTimePicker) {
        val initialTime = parseReceiptTime(receiptTime) ?: currentHourMinute()
        val timePickerState = rememberTimePickerState(
            initialHour = initialTime.first,
            initialMinute = initialTime.second,
            is24Hour = false
        )
        TimePickerDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("Choose receipt time", color = Color(0xFF20273A), fontWeight = FontWeight.SemiBold) },
            shape = RoundedCornerShape(24.dp),
            containerColor = Color(0xFFF8F9FF),
            confirmButton = {
                TextButton(
                    onClick = {
                        receiptTime = formatReceiptTime(timePickerState.hour, timePickerState.minute)
                        showTimePicker = false
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF4055E8))
                ) { Text("Set time") }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }, colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF8055E8))) { Text("Cancel") }
            }
        ) {
            TimePicker(
                state = timePickerState,
                colors = TimePickerDefaults.colors(
                    clockDialColor = Color(0xFFEAF0FF),
                    selectorColor = Color(0xFF4055E8),
                    containerColor = Color(0xFFF8F9FF),
                    periodSelectorSelectedContainerColor = Color(0xFF4055E8),
                    periodSelectorSelectedContentColor = Color.White,
                    timeSelectorSelectedContainerColor = Color(0xFFE7EAFE),
                    timeSelectorSelectedContentColor = Color(0xFF3349D8)
                )
            )
        }
    }
}

@Composable private fun SettingsScreen(
    padding: PaddingValues,
    clearHistoryBusy: Boolean,
    clearingCloudHistory: Boolean,
    clearHistoryMessage: String,
    onClearHistory: () -> Unit
) {
    var infoTitle by remember { mutableStateOf("") }
    var infoText by remember { mutableStateOf("") }
    var showClearHistoryConfirmation by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().padding(padding).background(Color(0xFFF3F6FD)), verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Box(
                Modifier.fillMaxWidth()
                    .background(Brush.linearGradient(listOf(Color(0xFF159DF4), Color(0xFF3158EF), Color(0xFF7351EF))), RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp))
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .height(48.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Settings", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
        }
        item { SettingsOptionCard("Scan preferences", "On-device text recognition · English", R.drawable.ic_lucide_scan_text) { infoTitle = "Scan preferences"; infoText = "Receipt text is read on this device. Review every extracted field before saving; uncertain details may be left blank." } }
        item {
            SettingsOptionCard(
                title = "Clear history",
                subtitle = when {
                    clearHistoryBusy -> "Clearing saved receipts…"
                    clearingCloudHistory -> "Removing Firebase backup…"
                    else -> "Remove saved receipts and their images"
                },
                icon = R.drawable.ic_lucide_trash,
                destructive = true
            ) { if (!clearHistoryBusy && !clearingCloudHistory) showClearHistoryConfirmation = true }
        }
        if (clearHistoryMessage.isNotBlank()) item {
            Text(
                clearHistoryMessage,
                Modifier.fillMaxWidth().padding(horizontal = 22.dp),
                color = if (clearHistoryMessage.startsWith("Could not")) Color(0xFFC62828) else Color(0xFF596579),
                style = MaterialTheme.typography.bodySmall
            )
        }
        item { SettingsOptionCard("Help & Support", "Tips for clear receipt scans", R.drawable.ic_lucide_help) { infoTitle = "Help and support"; infoText = "Use a bright, flat surface, include the entire receipt, and avoid glare. Check the reference, amount, date, time, and recipient number before saving." } }
        item { SettingsOptionCard("About iScan by lhando", "Personal receipt organizer", R.drawable.ic_lucide_info) { infoTitle = "About iScan by lhando"; infoText = "This application is for personal use only. It was created by Jake Jalayajay, also known as Jakeyy Visuals." } }
    }
    if (showClearHistoryConfirmation) AlertDialog(
        onDismissRequest = { if (!clearHistoryBusy && !clearingCloudHistory) showClearHistoryConfirmation = false },
        title = { Text("Clear receipt history?") },
        text = { Text("This permanently deletes all saved receipts and their images from this device, and removes the Firebase backup when connected. This cannot be undone.") },
        confirmButton = {
            TextButton(
                enabled = !clearHistoryBusy && !clearingCloudHistory,
                onClick = {
                    showClearHistoryConfirmation = false
                    onClearHistory()
                },
                colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFC62828))
            ) { Text("Clear history") }
        },
        dismissButton = {
            TextButton(enabled = !clearHistoryBusy && !clearingCloudHistory, onClick = { showClearHistoryConfirmation = false }) { Text("Cancel") }
        }
    )
    if (infoTitle.isNotBlank()) AlertDialog(
        onDismissRequest = { infoTitle = "" },
        title = { Text(infoTitle) },
        text = { Text(infoText) },
        confirmButton = { TextButton(onClick = { infoTitle = "" }) { Text("OK") } }
    )
}

@Composable private fun SettingsOptionCard(title: String, subtitle: String, icon: Int, destructive: Boolean = false, onClick: () -> Unit) {
    val tint = if (destructive) Color(0xFFE8444A) else Color(0xFF4058E8)
    Card(Modifier.fillMaxWidth().padding(horizontal = 18.dp).clickable { onClick() }, colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(19.dp), elevation = CardDefaults.cardElevation(1.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(42.dp).background(tint.copy(alpha = .10f), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) { LucideIcon(icon, Modifier.size(21.dp), tint) }
            Column(Modifier.weight(1f)) { Text(title, color = if (destructive) tint else Color(0xFF20273A), fontWeight = FontWeight.SemiBold); Text(subtitle, color = Color.Gray, style = MaterialTheme.typography.bodySmall) }
            LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.size(18.dp), if (destructive) tint else Color.Gray)
        }
    }
}

private enum class ScanState { COMPLETE, INCOMPLETE, UNREADABLE }
private enum class HistoryFilter { ALL, COMPLETED, INCOMPLETE, UNREADABLE }
private data class ScanCounts(val complete: Int, val incomplete: Int, val unreadable: Int) {
    val total: Int get() = complete + incomplete + unreadable
}
private fun Receipt.scanState(): ScanState = when {
    imageUri.isNotBlank() && amountCents == null && receiptDate.isBlank() && receiptTime.isBlank() && person.isBlank() && recipientNumber.isBlank() -> ScanState.UNREADABLE
    amountCents != null && receiptDate.isNotBlank() && (person.isNotBlank() || recipientNumber.isNotBlank()) -> ScanState.COMPLETE
    else -> ScanState.INCOMPLETE
}
private fun ReceiptReport.scanCounts(): ScanCounts = ScanCounts(
    complete = receipts.count { it.scanState() == ScanState.COMPLETE },
    incomplete = receipts.count { it.scanState() == ScanState.INCOMPLETE },
    unreadable = receipts.count { it.scanState() == ScanState.UNREADABLE }
)

@Composable private fun CompactGradientHeader(title: String, trailingContent: @Composable BoxScope.() -> Unit = {}) {
    Box(
        Modifier.fillMaxWidth()
            .background(Brush.linearGradient(listOf(Color(0xFF159DF4), Color(0xFF3158EF), Color(0xFF7351EF))), RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp))
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .height(48.dp)
    ) {
        Text(title, Modifier.align(Alignment.Center), color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        trailingContent()
    }
}

@Composable private fun ReportsScreen(
    receipts: List<Receipt>, period: ReportPeriod, anchor: Date, status: String,
    onPeriod: (ReportPeriod) -> Unit, onPrevious: () -> Unit, onNext: () -> Unit,
    onPdf: (ReceiptReport) -> Unit, onExcel: (ReceiptReport) -> Unit,
    padding: PaddingValues
) {
    val report = remember(receipts, period, anchor) { buildReport(receipts, period, anchor) }
    val counts = report.scanCounts()
    val selectedMonth = Calendar.getInstance().apply { timeInMillis = report.start }
    val currentMonth = Calendar.getInstance()
    val monthLabel = SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(Date(report.start))
    val monthlyPeriodLabel = if (
        selectedMonth.get(Calendar.YEAR) == currentMonth.get(Calendar.YEAR) &&
        selectedMonth.get(Calendar.MONTH) == currentMonth.get(Calendar.MONTH)
    ) "This month · $monthLabel" else monthLabel
    var exportMenuExpanded by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().padding(padding).background(Color(0xFFF3F6FD)), verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            CompactGradientHeader("Reports") {
                Box(Modifier.align(Alignment.CenterEnd)) {
                    IconButton(onClick = { exportMenuExpanded = true }) {
                        LucideIcon(R.drawable.ic_lucide_download, Modifier.size(21.dp), Color.White)
                    }
                    DropdownMenu(expanded = exportMenuExpanded, onDismissRequest = { exportMenuExpanded = false }) {
                        DropdownMenuItem(text = { Text("Export as PDF") }, onClick = { exportMenuExpanded = false; onPdf(report) })
                        DropdownMenuItem(text = { Text("Export as Excel") }, onClick = { exportMenuExpanded = false; onExcel(report) })
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).background(Color.White, RoundedCornerShape(18.dp)).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LucideIcon(R.drawable.ic_lucide_history, Modifier.size(20.dp), Color(0xFF4058E7))
                    Text(when (period) { ReportPeriod.WEEKLY -> "This week"; ReportPeriod.MONTHLY -> monthlyPeriodLabel; ReportPeriod.YEARLY -> "This year" }, color = Color(0xFF172033), fontWeight = FontWeight.SemiBold)
                }
                Row {
                    IconButton(onClick = onPrevious) { LucideIcon(R.drawable.ic_lucide_chevron_left, Modifier.size(20.dp), Color(0xFF4654D4)) }
                    IconButton(onClick = onNext) { LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.size(20.dp), Color(0xFF4654D4)) }
                }
            }
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                FilterChip(selected = period == ReportPeriod.WEEKLY, onClick = { onPeriod(ReportPeriod.WEEKLY) }, label = { Text("Weekly") })
                FilterChip(selected = period == ReportPeriod.MONTHLY, onClick = { onPeriod(ReportPeriod.MONTHLY) }, label = { Text("Monthly") })
                FilterChip(selected = period == ReportPeriod.YEARLY, onClick = { onPeriod(ReportPeriod.YEARLY) }, label = { Text("Yearly") })
            }
        }
        item { Text(report.title.substringAfter("·").trim(), Modifier.padding(horizontal = 16.dp), color = Color.Gray, style = MaterialTheme.typography.bodySmall) }
        item { ReportTrendCard(report, period, Modifier.padding(horizontal = 16.dp)) }
        item { FeeReportSummary(report, Modifier.padding(horizontal = 16.dp)) }
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ReportStatCard("Total scans", counts.total.toString(), R.drawable.ic_lucide_scan_text, Color(0xFFEAF0FF), Color(0xFF3767EC), Modifier.weight(1f))
                    ReportStatCard("Completed", counts.complete.toString(), R.drawable.ic_lucide_receipt, Color(0xFFE7F8EE), Color(0xFF20A45A), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ReportStatCard("Incomplete", counts.incomplete.toString(), R.drawable.ic_lucide_help, Color(0xFFFFF3DD), Color(0xFFF39A13), Modifier.weight(1f))
                    ReportStatCard("Unreadable", counts.unreadable.toString(), R.drawable.ic_lucide_info, Color(0xFFFFE9EA), Color(0xFFE5484D), Modifier.weight(1f))
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LucideIcon(R.drawable.ic_lucide_receipt, Modifier.size(21.dp), Color(0xFF4A57D8))
                Text("Report shortcuts", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ReportShortcut("Generate report", "Export as PDF", R.drawable.ic_lucide_receipt, Color(0xFFE64B4B), Modifier.weight(1f)) { onPdf(report) }
                ReportShortcut("Export data", "Save as Excel", R.drawable.ic_lucide_database, Color(0xFF20A45A), Modifier.weight(1f)) { onExcel(report) }
            }
        }
        if (status.isNotBlank()) item { Text(status, Modifier.padding(horizontal = 16.dp), color = Color(0xFF1769D2)) }
        item { Text("Reports use the receipt date when available; otherwise they use the date the record was saved. A receipt image does not verify a GCash payment.", Modifier.padding(horizontal = 16.dp), color = Color.Gray, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable private fun ReportStatCard(label: String, value: String, icon: Int, tileColor: Color, iconColor: Color, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(21.dp), elevation = CardDefaults.cardElevation(1.dp)) {
        Row(Modifier.fillMaxWidth().padding(13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(42.dp).background(tileColor, RoundedCornerShape(15.dp)), contentAlignment = Alignment.Center) { LucideIcon(icon, Modifier.size(22.dp), iconColor) }
            Column { Text(label, color = Color(0xFF414B61), style = MaterialTheme.typography.labelMedium); Text(value, color = Color(0xFF111827), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable private fun FeeReportSummary(report: ReceiptReport, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(21.dp), elevation = CardDefaults.cardElevation(1.dp)) {
        Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LucideIcon(R.drawable.ic_lucide_chart, Modifier.size(20.dp), Color(0xFF465BE6))
                Text("Cash-out summary", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            FeeMetricRow("Total scanned amount", money(report.totalCents))
            FeeMetricRow("Total cash released", money(report.totalCashToHandOverCents))
            FeeMetricRow("Total service fees", money(report.totalFeesCents))
            FeeMetricRow("Fees deducted from GCash", money(report.totalDeductedFeesCents))
            FeeMetricRow("Fees paid separately in cash", money(report.totalSeparatelyPaidFeesCents))
            FeeMetricRow("Scanned transactions", report.transactionCount.toString())
            Text("These totals describe scanned receipt records. They do not verify GCash payments.", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable private fun FeeMetricRow(label: String, value: String, valueColor: Color = Color(0xFF172033)) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Color(0xFF5C6678), style = MaterialTheme.typography.bodySmall)
        Text(value, color = valueColor, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable private fun ReportTrendCard(report: ReceiptReport, period: ReportPeriod, modifier: Modifier = Modifier) {
    val buckets = remember(report, period) { trendBuckets(report, period) }
    val maxValue = (buckets.maxOfOrNull { it.second } ?: 0).coerceAtLeast(1)
    Card(modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(23.dp), elevation = CardDefaults.cardElevation(1.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { LucideIcon(R.drawable.ic_lucide_scan_text, Modifier.size(20.dp), Color(0xFF4A57D8)); Text("Scan trends", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
            Text(when (period) { ReportPeriod.WEEKLY -> "Scans by day"; ReportPeriod.MONTHLY -> "Scans by week"; ReportPeriod.YEARLY -> "Scans by month" }, color = Color.Gray, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(12.dp))
            androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(142.dp)) {
                val left = 22.dp.toPx(); val right = 4.dp.toPx(); val top = 8.dp.toPx(); val bottom = 8.dp.toPx()
                val graphWidth = size.width - left - right; val graphHeight = size.height - top - bottom
                for (line in 0..3) {
                    val y = top + graphHeight * line / 3f
                    drawLine(Color(0xFFE7EAF2), androidx.compose.ui.geometry.Offset(left, y), androidx.compose.ui.geometry.Offset(size.width - right, y), 1.dp.toPx())
                }
                val step = graphWidth / buckets.size
                val barWidth = (step * .48f).coerceAtLeast(5.dp.toPx())
                buckets.forEachIndexed { index, bucket ->
                    val barHeight = graphHeight * bucket.second / maxValue.toFloat()
                    val x = left + step * index + (step - barWidth) / 2
                    drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF3C8CF8), Color(0xFF6A5FF0)), startY = top, endY = top + graphHeight), androidx.compose.ui.geometry.Offset(x, top + graphHeight - barHeight), androidx.compose.ui.geometry.Size(barWidth, barHeight.coerceAtLeast(2.dp.toPx())), cornerRadius = androidx.compose.ui.geometry.CornerRadius(5.dp.toPx()))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { buckets.forEach { Text(it.first, color = Color.Gray, style = MaterialTheme.typography.labelSmall, maxLines = 1) } }
        }
    }
}

private fun trendBuckets(report: ReceiptReport, period: ReportPeriod): List<Pair<String, Int>> {
    val labels = when (period) {
        ReportPeriod.WEEKLY -> listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        ReportPeriod.MONTHLY -> listOf("W1", "W2", "W3", "W4", "W5")
        ReportPeriod.YEARLY -> listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    }
    val values = IntArray(labels.size)
    report.receipts.forEach { receipt ->
        val calendar = Calendar.getInstance().apply { timeInMillis = reportDate(receipt) }
        val index = when (period) {
            ReportPeriod.WEEKLY -> (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7
            ReportPeriod.MONTHLY -> ((calendar.get(Calendar.DAY_OF_MONTH) - 1) / 7).coerceIn(0, 4)
            ReportPeriod.YEARLY -> calendar.get(Calendar.MONTH)
        }
        values[index]++
    }
    return labels.mapIndexed { index, label -> label to values[index] }
}

@Composable private fun ReportShortcut(title: String, subtitle: String, icon: Int, tint: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Card(modifier.clickable(onClick = onClick), colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(18.dp), elevation = CardDefaults.cardElevation(1.dp)) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(38.dp).background(tint.copy(alpha = .12f), RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) { LucideIcon(icon, Modifier.size(20.dp), tint) }
            Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium); Text(subtitle, color = Color.Gray, style = MaterialTheme.typography.labelSmall) }
            LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.size(17.dp), Color.Gray)
        }
    }
}

@Composable private fun ReportDetailsScreen(
    report: ReceiptReport, period: ReportPeriod, onPeriod: (ReportPeriod) -> Unit,
    onPrevious: () -> Unit, onNext: () -> Unit, onOpenReceipt: (Receipt) -> Unit, padding: PaddingValues
) {
    val counts = report.scanCounts()
    val total = counts.total.coerceAtLeast(1)
    var query by remember { mutableStateOf("") }
    val visible = remember(report, query) { report.receipts.filter { it.reference.contains(query, true) || it.person.contains(query, true) || it.recipientNumber.contains(query, true) } }
    LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(13.dp), contentPadding = PaddingValues(top = 10.dp, bottom = 24.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(20.dp)) {
                Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(42.dp).background(Color(0xFFEAF0FF), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) { LucideIcon(R.drawable.ic_lucide_history, Modifier.size(22.dp), Color(0xFF3E60E9)) }
                    Column(Modifier.weight(1f)) { Text("Report period", color = Color.Gray, style = MaterialTheme.typography.labelMedium); Text(report.title.substringAfter("·").trim(), fontWeight = FontWeight.Bold) }
                    Row { IconButton(onClick = onPrevious) { LucideIcon(R.drawable.ic_lucide_chevron_left, Modifier.size(19.dp), Color(0xFF4A57D8)) }; IconButton(onClick = onNext) { LucideIcon(R.drawable.ic_lucide_chevron_right, Modifier.size(19.dp), Color(0xFF4A57D8)) } }
                }
            }
        }
        item { Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            FilterChip(selected = period == ReportPeriod.WEEKLY, onClick = { onPeriod(ReportPeriod.WEEKLY) }, label = { Text("Weekly report") })
            FilterChip(selected = period == ReportPeriod.MONTHLY, onClick = { onPeriod(ReportPeriod.MONTHLY) }, label = { Text("Monthly report") })
            FilterChip(selected = period == ReportPeriod.YEARLY, onClick = { onPeriod(ReportPeriod.YEARLY) }, label = { Text("Yearly report") })
        } }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(23.dp), elevation = CardDefaults.cardElevation(1.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { LucideIcon(R.drawable.ic_lucide_history, Modifier.size(20.dp), Color(0xFF465BE6)); Text("Summary", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.height(14.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
                            androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                                val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 19.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Butt)
                                drawArc(Color(0xFFE9ECF4), -90f, 360f, false, style = stroke)
                                if (counts.total > 0) {
                                    var startAngle = -90f
                                    val slices = listOf(counts.complete to Color(0xFF3477F6), counts.incomplete to Color(0xFFFFB323), counts.unreadable to Color(0xFFEF4F57))
                                    slices.forEach { (count, color) ->
                                        if (count > 0) drawArc(color, startAngle, 360f * count / counts.total, false, style = stroke)
                                        startAngle += 360f * count / total
                                    }
                                }
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("${counts.total}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold); Text("Scans", color = Color.Gray, style = MaterialTheme.typography.labelSmall) }
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SummaryLegend("Completed", counts.complete, counts.total, Color(0xFF3477F6))
                            SummaryLegend("Incomplete", counts.incomplete, counts.total, Color(0xFFFFB323))
                            SummaryLegend("Unreadable", counts.unreadable, counts.total, Color(0xFFEF4F57))
                        }
                    }
                }
            }
        }
        item { FeeReportSummary(report, Modifier.fillMaxWidth()) }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { LucideIcon(R.drawable.ic_lucide_receipt, Modifier.size(20.dp), Color(0xFF4658E0)); Text("Scanned receipts", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
                Text("${visible.size} of ${report.receipts.size}", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
            }
        }
        item { OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search references or names") }, leadingIcon = { LucideIcon(R.drawable.ic_lucide_search, Modifier.size(20.dp), Color.Gray) }, singleLine = true, shape = RoundedCornerShape(15.dp)) }
        if (visible.isEmpty()) item { Text("No receipts found for this period.", color = Color.Gray) }
        items(visible, key = { it.id }) { receipt ->
            ReceiptListCard(receipt, Modifier.clickable { onOpenReceipt(receipt) }, showFeeDetails = true)
        }
        item { Text("Scan status is based on saved receipt fields. Unreadable scans count only when an image was saved without extractable details.", color = Color.Gray, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable private fun SummaryLegend(label: String, count: Int, total: Int, color: Color) {
    val percent = if (total == 0) 0 else (count * 100f / total).toInt()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Box(Modifier.size(9.dp).background(color, RoundedCornerShape(50)))
        Text(label, Modifier.weight(1f), color = Color(0xFF30394B), style = MaterialTheme.typography.bodySmall, maxLines = 1)
        Text("$count ($percent%)", color = Color(0xFF172033), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable private fun ScanStatusBadge(state: ScanState) {
    val (text, color, icon) = when (state) {
        ScanState.COMPLETE -> Triple("Completed", Color(0xFF15803D), R.drawable.ic_lucide_receipt)
        ScanState.INCOMPLETE -> Triple("Incomplete", Color(0xFFB96B00), R.drawable.ic_lucide_help)
        ScanState.UNREADABLE -> Triple("Unreadable", Color(0xFFC7373D), R.drawable.ic_lucide_info)
    }
    Row(Modifier.background(color.copy(alpha = .1f), RoundedCornerShape(30.dp)).padding(horizontal = 9.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        LucideIcon(icon, Modifier.size(13.dp), color); Text(text, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
    }
}

private fun shiftDate(anchor: Date, period: ReportPeriod, amount: Int): Date = Calendar.getInstance().apply {
    time = anchor
    when (period) { ReportPeriod.WEEKLY -> add(Calendar.DAY_OF_MONTH, 7 * amount); ReportPeriod.MONTHLY -> add(Calendar.MONTH, amount); ReportPeriod.YEARLY -> add(Calendar.YEAR, amount) }
}.time

@Composable private fun ReviewScreen(
    fields: ReceiptFields, manualEntry: Boolean, onFieldsChange: (ReceiptFields) -> Unit,
    onMakeManual: () -> Unit,
    uri: Uri?, busy: Boolean, message: String,
    feeMode: CashoutFeeMode, feeTier: CashoutFeeTier?, recipientMatch: RegisteredRecipient?,
    independentlyConfirmedRecipient: RegisteredRecipient?, verifyRecipient: ()->Unit,
    validationError: String?, duplicate: Receipt?, viewExisting: ()->Unit,
    save: ()->Unit, rescan: ()->Unit, cancel: ()->Unit, padding: PaddingValues
) {
    var showFullImage by remember(uri) { mutableStateOf(false) }
    val amountCents = remember(fields.amount) { runCatching { parseAmountCents(fields.amount) }.getOrNull() }
    LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
        item {
            Text(
                if (manualEntry) "This receipt was not recognized as GCash. Enter the details manually."
                else "Receipt details were read from the scanned image.",
                color = if (manualEntry) Color(0xFF4856C8) else Color.Gray
            )
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                ReceiptPreview(uri, onClick = { showFullImage = true })
                if (uri != null) Text("Tap the receipt to view it full screen", color = Color(0xFF667085), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (!manualEntry) item {
            OutlinedButton(
                onClick = onMakeManual,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) { Text("Maya or another receipt? Enter details manually") }
        }
        item { ReviewReceiptField("Reference number", fields.reference, manualEntry, { onFieldsChange(fields.copy(reference = it)) }) }
        item {
            ReviewReceiptField(
                "Amount (₱)",
                if (manualEntry) fields.amount else amountCents?.let(::money).orEmpty(),
                manualEntry,
                { onFieldsChange(fields.copy(amount = it)) },
                keyboardType = KeyboardType.Decimal
            )
        }
        item { ReviewReceiptField("Sender name", fields.senderName, true, { onFieldsChange(fields.copy(senderName = it)) }) }
        item { Text("Sent to", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold) }
        item { ReviewReceiptField("Recipient name", fields.person, manualEntry, { onFieldsChange(fields.copy(person = it)) }) }
        item { ReviewReceiptField("Recipient number", fields.recipientNumber, manualEntry, { onFieldsChange(fields.copy(recipientNumber = it)) }, keyboardType = KeyboardType.Phone) }
        item { ReviewReceiptField("Receipt date", fields.date, manualEntry, { onFieldsChange(fields.copy(date = it)) }) }
        item { ReviewReceiptField("Receipt time", fields.time, manualEntry, { onFieldsChange(fields.copy(time = it)) }) }
        item { PaymentBreakdown(amountCents, feeTier, feeMode) }
        if (!manualEntry) item {
            val recipientText = when {
                recipientMatch != null -> "Recipient matched to a registered account: ${recipientMatch.receiptName}"
                independentlyConfirmedRecipient != null -> "Recipient independently verified by you: ${independentlyConfirmedRecipient.receiptName}"
                RecipientDirectory.accounts.isEmpty() -> "No receiving account is configured yet."
                else -> "Recipient does not match your registered receiving account. Check the receipt or verify it yourself."
            }
            val confirmed = recipientMatch != null || independentlyConfirmedRecipient != null
            Card(colors = CardDefaults.cardColors(containerColor = if (confirmed) Color(0xFFEAF8F0) else Color(0xFFFFF4E3)), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        LucideIcon(if (confirmed) R.drawable.ic_lucide_receipt else R.drawable.ic_lucide_help, Modifier.size(20.dp), if (confirmed) Color(0xFF18834B) else Color(0xFFB66B00))
                        Text(recipientText, Modifier.weight(1f), color = if (confirmed) Color(0xFF17633C) else Color(0xFF8A5200), style = MaterialTheme.typography.bodySmall)
                    }
                    if (recipientMatch == null && RecipientDirectory.accounts.isNotEmpty()) {
                        TextButton(onClick = verifyRecipient, modifier = Modifier.align(Alignment.End)) { Text(if (independentlyConfirmedRecipient == null) "Confirm after independent check" else "Change verified account") }
                    }
                }
            }
        }
        if (!busy && validationError != null) item { Text(validationError, color = if (validationError.contains("Duplicate") || validationError.contains("already")) Color(0xFFB3261E) else Color(0xFF9A5A00), style = MaterialTheme.typography.bodySmall) }
        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (message.isNotBlank()) item { Text(message, color = if (message.contains("already")) Color(0xFFB3261E) else Color(0xFF1769D2)) }
        if (duplicate != null) item { OutlinedButton(onClick = viewExisting, modifier = Modifier.fillMaxWidth()) { Text("View existing record") } }
        item { Button(onClick = save, enabled = !busy && validationError == null && duplicate == null, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text(if (busy) "Saving…" else if (manualEntry) "Save Receipt" else "Save Transaction") } }
        item { OutlinedButton(onClick = rescan, enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("Rescan Receipt") } }
        item { TextButton(onClick = cancel, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Cancel") } }
        item { Text("Duplicate detection covers receipts saved by this app installation. It does not verify payment with GCash.", color = Color.Gray, style = MaterialTheme.typography.bodySmall) }
    }
    if (showFullImage && uri != null) FullScreenReceiptDialog(uri, onDismiss = { showFullImage = false })
}

private fun receiptValidationMessage(
    fields: ReceiptFields,
    uri: Uri?,
    feeMode: CashoutFeeMode,
    duplicate: Receipt?,
    recipientMatch: RegisteredRecipient?,
    manualEntry: Boolean
): String? {
    if (uri == null) return "Scan a receipt before saving."
    if (duplicate != null) return "Reference already scanned. View the existing record or rescan."
    if (fields.reference.isBlank() || !fields.reference.trim().matches(Regex("[A-Za-z0-9][A-Za-z0-9 ./_:#-]*"))) return "Reference number was not reliably detected. Rescan the receipt."
    val amount = if (fields.amount.isBlank()) null else runCatching { parseAmountCents(fields.amount) }.getOrNull()
    if (fields.amount.isNotBlank() && amount == null) return "Enter a valid amount, such as 250.00."
    if (!manualEntry && amount == null) return "Transaction amount was not reliably detected. Rescan the receipt."
    if (!manualEntry && fields.person.isBlank()) return "Recipient name was not detected. Rescan the receipt."
    if (!manualEntry && fields.recipientNumber.isBlank()) return "Recipient number was not detected. Rescan the receipt."
    if (!manualEntry && fields.date.isBlank()) return "Transaction date was not detected. Rescan the receipt."
    if (!manualEntry && fields.time.isBlank()) return "Transaction time was not detected. Rescan the receipt."
    if (!manualEntry && recipientMatch == null) {
        return if (RecipientDirectory.accounts.isEmpty()) "Recipient not confirmed. Configure your receiving account before saving."
        else "Recipient does not match your registered receiving account. Rescan or independently verify it before saving."
    }
    if (amount != null) {
        val tier = cashoutFeeTier(amount) ?: return "Fee Not Configured for this amount. The chart covers ₱1 to ₱13,000."
        if (!manualEntry && feeMode == CashoutFeeMode.NONE) return "Choose the fee payment method before scanning."
        if (feeMode == CashoutFeeMode.DEDUCT_FROM_GCASH && tier.feeCents > amount) return "The fee is greater than the receipt amount. Rescan or choose cash payment before scanning."
    }
    return null
}

@Composable private fun ReceiptReadOnlyField(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = Color(0xFF596273), style = MaterialTheme.typography.labelMedium)
        Row(
            Modifier.fillMaxWidth().border(1.dp, Color(0xFFCFD5E0), RoundedCornerShape(15.dp)).background(Color.White, RoundedCornerShape(15.dp)).padding(horizontal = 15.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(value.ifBlank { "Not detected" }, Modifier.weight(1f), color = if (value.isBlank()) Color(0xFF828B99) else Color(0xFF20273A), style = MaterialTheme.typography.bodyLarge)
            LucideIcon(R.drawable.ic_lucide_lock, Modifier.size(18.dp), Color(0xFF68758A))
        }
    }
}

@Composable private fun ReviewReceiptField(
    label: String,
    value: String,
    editable: Boolean,
    onValueChange: (String) -> Unit,
    keyboardType: KeyboardType = KeyboardType.Text
) {
    if (!editable) {
        ReceiptReadOnlyField(label, value)
    } else {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(label) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            shape = RoundedCornerShape(15.dp)
        )
    }
}

@Composable private fun PaymentBreakdown(amountCents: Long?, feeTier: CashoutFeeTier?, mode: CashoutFeeMode) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(20.dp), elevation = CardDefaults.cardElevation(1.dp)) {
        Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LucideIcon(R.drawable.ic_lucide_chart, Modifier.size(21.dp), Color(0xFF4654E8))
                Text("Payment Breakdown", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            FeeMetricRow("Fee payment method", mode.label)
            FeeMetricRow("Original amount sent", amountCents?.let(::money) ?: "Not detected")
            FeeMetricRow(
                "Cash-out service fee",
                when {
                    amountCents == null -> "Enter amount to calculate"
                    feeTier != null -> money(feeTier.feeCents)
                    else -> "Fee Not Configured"
                }
            )
            if (amountCents != null && feeTier != null && mode == CashoutFeeMode.DEDUCT_FROM_GCASH) {
                FeeMetricRow("Fee deducted", "−${money(feeTier.feeCents)}", valueColor = Color(0xFFC7353D))
                HorizontalDivider(color = Color(0xFFE9ECF3))
                Text("Net Cash to Release", color = Color(0xFF596273), style = MaterialTheme.typography.labelMedium)
                Text(money(amountCents - feeTier.feeCents), color = Color(0xFF3349D8), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            } else if (amountCents != null && feeTier != null && mode == CashoutFeeMode.COLLECT_CASH_SEPARATELY) {
                FeeMetricRow("Fee added", "+${money(feeTier.feeCents)}", valueColor = Color(0xFF28824D))
                FeeMetricRow("Cash to Release", money(amountCents))
                FeeMetricRow("Separate Cash Fee", money(feeTier.feeCents))
                HorizontalDivider(color = Color(0xFFE9ECF3))
                Text("Total Including Fee", color = Color(0xFF596273), style = MaterialTheme.typography.labelMedium)
                Text(money(amountCents + feeTier.feeCents), color = Color(0xFF3349D8), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("The service fee is collected separately in physical cash; the cash released stays the full receipt amount.", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
            }
            Text("Calculation only. iScan does not deduct money from a GCash wallet.", color = Color.Gray, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable private fun FeeModeOptionCard(title: String, description: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().border(if (selected) 2.dp else 1.dp, if (selected) Color(0xFF4654E8) else Color(0xFFE1E5F0), RoundedCornerShape(18.dp)).clickable(enabled = enabled, onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = if (selected) Color(0xFFF1F3FF) else Color.White),
        shape = RoundedCornerShape(18.dp), elevation = CardDefaults.cardElevation(if (selected) 2.dp else 1.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RadioButton(selected = selected, onClick = onClick, enabled = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, color = Color(0xFF20273A), fontWeight = FontWeight.SemiBold)
                Text(description, color = Color(0xFF657085), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable private fun ReceiptPreview(uri: Uri?, onClick: (() -> Unit)? = null) {
    val context = LocalContext.current
    val bitmap = remember(uri) {
        if (uri == null) null else runCatching { decodeOrientedReceiptBitmap(context, uri).asImageBitmap() }.getOrNull()
    }
    val clickModifier = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)
    Card(
        Modifier.fillMaxWidth().height(190.dp).then(clickModifier),
        colors = CardDefaults.cardColors(containerColor = Color.White)
    ) {
        if (uri == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No image preview")
        } else if (bitmap != null) {
            Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Preview unavailable")
        }
    }
}

@Composable private fun FullScreenReceiptDialog(uri: Uri, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val bitmap = remember(uri) {
        runCatching { decodeOrientedReceiptBitmap(context, uri).asImageBitmap() }.getOrNull()
    }
    var scale by remember(uri) { mutableFloatStateOf(1f) }
    var panOffset by remember(uri) { mutableStateOf(Offset.Zero) }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        scale = (scale * zoomChange).coerceIn(1f, 5f)
        panOffset = if (scale > 1f) panOffset + panChange else Offset.Zero
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(.96f).fillMaxHeight(.92f),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF101522)
        ) {
            Box(Modifier.fillMaxSize()) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "Full-size receipt image",
                        modifier = Modifier.fillMaxSize().clipToBounds().transformable(transformState).graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = panOffset.x
                            translationY = panOffset.y
                        },
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text("The receipt image could not be displayed.", Modifier.align(Alignment.Center), color = Color.White)
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)
                ) { Text("Close  ×", color = Color.White, style = MaterialTheme.typography.titleMedium) }
                Text(
                    "Pinch to zoom · Drag to pan",
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                        .background(Color(0x99000000), RoundedCornerShape(20.dp)).padding(horizontal = 12.dp, vertical = 7.dp),
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}
@Composable private fun DetailScreen(r: Receipt, padding: PaddingValues, onImageUriUpdated: suspend (Receipt) -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(r.id, r.imageUri) {
        if (r.imageUri.isNotBlank()) {
            val source = Uri.parse(r.imageUri)
            if (!isPersistentReceiptImage(context, source)) {
                val permanentUri = withContext(Dispatchers.IO) {
                    runCatching { persistReceiptImage(context, source) }.getOrNull()
                }
                if (permanentUri != null && permanentUri.toString() != r.imageUri) {
                    onImageUriUpdated(r.copy(imageUri = permanentUri.toString()))
                }
            }
        }
    }
    val feeMode = CashoutFeeMode.fromStorage(r.feePaymentMode)
    val imageUri = remember(r.imageUri) { Uri.parse(r.imageUri).takeIf { r.imageUri.isNotBlank() } }
    var showFullImage by remember(r.id) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        ReceiptPreview(imageUri, onClick = { if (imageUri != null) showFullImage = true })
        if (imageUri != null) Text("Tap the receipt to view it full screen", color = Color(0xFF667085), style = MaterialTheme.typography.labelSmall)
        Text(r.person.ifBlank { r.senderName.ifBlank { "Receipt details" } }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Detail("Sender name", r.senderName.ifBlank { "Not entered" })
        Detail("Reference", r.reference)
        Detail("Amount sent", r.amountCents?.let(::money) ?: "Not entered")
        if (r.cashoutFeeCents != null && feeMode != CashoutFeeMode.NONE) {
            Detail("Fee payment", feeMode.label)
            Detail("Cash-out fee", money(r.cashoutFeeCents))
            if (feeMode == CashoutFeeMode.COLLECT_CASH_SEPARATELY) Detail("Fee to collect in cash", money(r.cashoutFeeCents))
            Detail("Cash to hand over", r.cashToHandOverCents()?.let(::money) ?: "Not entered")
            Detail("Total amount including fee", r.totalAmountIncludingFeeCents()?.let(::money) ?: "Not entered")
            Text(if (feeMode == CashoutFeeMode.DEDUCT_FROM_GCASH) "The receipt amount already includes the GCash-paid fee." else "The cash fee is added separately to the receipt amount.", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
        } else if (r.amountCents != null) {
            Detail("Cash-out fee", if (r.amountCents > 1_300_000L) "Fee Not Configured" else "Not calculated for this saved record")
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Sent to", color = Color.Gray, style = MaterialTheme.typography.labelMedium)
            Text(r.person.ifBlank { "Name not detected" }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(r.recipientNumber.ifBlank { "Number not detected" }, color = Color.Gray, style = MaterialTheme.typography.bodyMedium)
        }
        val accountName = r.recipientAccountId?.let { id -> RecipientDirectory.accounts.firstOrNull { it.id == id }?.receiptName ?: id } ?: "Not confirmed"
        Detail("Confirmed receiving account", accountName)
        Detail("Recipient check", when (r.recipientConfirmationMethod) { "OCR_MATCH" -> "Matched from receipt"; "INDEPENDENT_CHECK" -> "Independently checked by user"; else -> "Not confirmed" })
        Detail("Receipt date", r.receiptDate.ifBlank { "Not entered" })
        Detail("Receipt time", r.receiptTime.ifBlank { "Not entered" })
        Detail("Saved to this device", formatSaved(r.savedAt))
        Text("Fee calculations are estimates based on the provided chart. iScan by lhando does not verify or move GCash payments.", color = Color.Gray)
    }
    if (showFullImage && imageUri != null) FullScreenReceiptDialog(imageUri, onDismiss = { showFullImage = false })
}
@Composable
private fun RowScope.IslandNavigationItem(
    label: String,
    iconResource: Int,
    isSelected: Boolean,
    selectedTint: Color,
    unselectedTint: Color,
    selectedBackground: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .semantics {
                contentDescription = label
                selected = isSelected
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(if (isSelected) selectedBackground else Color.Transparent),
            contentAlignment = Alignment.Center
        ) {
            LucideIcon(
                iconResource,
                Modifier.size(22.dp),
                if (isSelected) selectedTint else unselectedTint
            )
        }
    }
}

@Composable private fun Detail(label: String, value: String) { Column { Text(label, color = Color.Gray, style = MaterialTheme.typography.labelMedium); Text(value, fontWeight = FontWeight.Medium) } }
@Composable private fun LucideIcon(resource: Int, modifier: Modifier = Modifier.size(24.dp), tint: Color = MaterialTheme.colorScheme.primary) {
    Icon(painter = painterResource(resource), contentDescription = null, modifier = modifier, tint = tint)
}

private fun isPersistentReceiptImage(context: Context, uri: Uri): Boolean =
    uri.scheme == "content" &&
        uri.authority == "${context.packageName}.fileprovider" &&
        uri.pathSegments.firstOrNull() == "receipt_files"

private fun persistReceiptImage(context: Context, source: Uri): Uri {
    if (isPersistentReceiptImage(context, source)) return source
    val extension = when (context.contentResolver.getType(source)?.lowercase(Locale.ROOT)) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        else -> "jpg"
    }
    val directory = File(context.filesDir, "receipts").apply { mkdirs() }
    val file = File.createTempFile("receipt_", ".$extension", directory)
    try {
        val input = context.contentResolver.openInputStream(source)
            ?: error("The receipt image is no longer accessible. Select or capture it again.")
        input.use { sourceStream -> file.outputStream().use { targetStream -> sourceStream.copyTo(targetStream) } }
        check(file.length() > 0L) { "The receipt image is empty. Select or capture it again." }
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    } catch (error: Exception) {
        file.delete()
        throw IllegalStateException("Could not keep a local copy of the receipt image. Select or capture it again.", error)
    }
}

private fun launchCamera(context: Context, ready: (Uri)->Unit) { try { val dir = File(context.cacheDir, "images").apply { mkdirs() }; val file = File.createTempFile("receipt_", ".jpg", dir); ready(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)) } catch (_: Exception) { } }
private fun money(cents: Long): String = "₱" + NumberFormat.getNumberInstance(Locale.forLanguageTag("en-PH")).apply { minimumFractionDigits = 2; maximumFractionDigits = 2 }.format(BigDecimal.valueOf(cents, 2))
private fun formatSaved(millis: Long): String = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.getDefault()).format(Date(millis))
private fun lastFiveReferenceDigits(reference: String): String =
    reference.filter(Char::isDigit).takeLast(5).ifBlank { reference.takeLast(5).ifBlank { "—" } }

private fun parseReceiptDateMillis(value: String): Long? {
    val formats = listOf("MMM d, yyyy", "MMM dd, yyyy", "MMM d yyyy", "MM/dd/yyyy", "M/d/yyyy", "yyyy-MM-dd", "dd MMM yyyy")
    return formats.firstNotNullOfOrNull { pattern ->
        runCatching {
            SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(value.trim())?.time
        }.getOrNull()
    }
}

private fun currentDateUtcMillis(): Long {
    val today = Calendar.getInstance()
    return Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
        clear()
        set(today.get(Calendar.YEAR), today.get(Calendar.MONTH), today.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}

private fun formatReceiptDate(utcMillis: Long): String =
    SimpleDateFormat("MMM d, yyyy", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(utcMillis))

private fun parseReceiptTime(value: String): Pair<Int, Int>? {
    val formats = listOf("h:mm a", "hh:mm a", "H:mm", "HH:mm", "h:mm:ss a", "HH:mm:ss")
    return formats.firstNotNullOfOrNull { pattern ->
        runCatching {
            val parsed = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(value.trim()) ?: return@runCatching null
            Calendar.getInstance().apply { time = parsed }.let { it.get(Calendar.HOUR_OF_DAY) to it.get(Calendar.MINUTE) }
        }.getOrNull()
    }
}

private fun currentHourMinute(): Pair<Int, Int> = Calendar.getInstance().let {
    it.get(Calendar.HOUR_OF_DAY) to it.get(Calendar.MINUTE)
}

private fun formatReceiptTime(hour: Int, minute: Int): String =
    Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
    }.let { SimpleDateFormat("h:mm a", Locale.US).format(it.time) }

private fun deletePersistentReceiptImage(context: Context, imageUri: String) {
    val uri = runCatching { Uri.parse(imageUri) }.getOrNull() ?: return
    if (uri.authority != "${context.packageName}.fileprovider" || uri.pathSegments.firstOrNull() != "receipt_files") return
    val name = uri.pathSegments.lastOrNull()?.takeIf { it.matches(Regex("receipt_[A-Za-z0-9._-]+")) } ?: return
    File(File(context.filesDir, "receipts"), name).delete()
}
