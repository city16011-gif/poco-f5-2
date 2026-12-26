package com.city16011.deliverytracker

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.provider.Settings
import android.provider.MediaStore
import android.content.ContentUris
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var store: OrderStore
    private lateinit var backupManager: BackupManager

    private lateinit var contentContainer: NestedScrollView
    private lateinit var navButtons: List<Button>
    private var currentTab = 0 // 0:主頁, 1:統計, 2:完成, 3:設定
    private var statsRange = "TODAY" // TODAY | WEEK | BIWEEK | MONTH
    private var drawerExpanded = false
    private var activeOrdersExpanded = true
    private var selectedCalendarDate: String = todayKey()
    private var expandedCompletedOrderId: String = ""
    private var lastBackupNoticePath: String = ""
    private var pendingMergeFirstZip: File? = null
    private var ocrStatusText: String = "等待截圖或手動輸入"
    private var isYouliMode = false
    private val knownActiveOrderIds = mutableSetOf<String>()
    private val homeModeHandler = Handler(Looper.getMainLooper())
    private val homeTimerHandler = Handler(Looper.getMainLooper())
    private val homeTimerViews = mutableListOf<Pair<TextView, Long>>()
    private var homeCashValueView: TextView? = null
    private var homeHasCashField = false
    private val homeTimerWatcher = object : Runnable {
        override fun run() {
            if (currentTab != 0 || isFinishing) return
            homeTimerViews.forEach { (view, startMs) ->
                if (view.isAttachedToWindow) view.text = formatElapsedText(startMs)
            }
            homeTimerHandler.postDelayed(this, 1000L)
        }
    }
    private val homeModeWatcher = object : Runnable {
        override fun run() {
            val activeOrders = store.getActiveOrders()
            val currentIds = activeOrders.map { it.orderId }.toSet()
            val ordersChanged = currentIds != knownActiveOrderIds
            val hasNewOrder = currentIds.any { it !in knownActiveOrderIds }
            knownActiveOrderIds.retainAll(currentIds)
            knownActiveOrderIds.addAll(currentIds)
            if (hasNewOrder && isYouliMode) {
                isYouliMode = false
            }
            val hasCashOrder = activeOrders.any { it.hasCashPayment || it.cashCollected > 0.0 }
            if (currentTab == 0 && (ordersChanged || hasCashOrder != homeHasCashField)) {
                // 主頁空白或訂單清單變動時，重新讀取共用 OrderStore；已有資料不另行複製。
                renderCurrentTab()
            } else if (currentTab == 0) {
                val cashTotal = activeOrders.sumOf { it.cashCollected }
                homeCashValueView?.text = if (cashTotal > 0.0) "$" + cashTotal.toInt() else "等待輸入"
            }
            homeModeHandler.postDelayed(this, 1200L)
        }
    }
    private var ocrFareText: String = ""
    private var ocrKmText: String = ""
    private var ocrMinutesText: String = ""
    private var ocrBonusText: String = ""
    private var latestOcrOrderId: String = ""
    private var homePreviewOrderId: String = ""
    private var homePreviewImageView: ImageView? = null
    private var homePreviewBitmap: Bitmap? = null
    private var selectedScreenshotSwapOrderId: String = ""
    private var screenshotSwapModeEnabled: Boolean = false
    private var summaryStatusText: String = ""
    // 僅供主頁截圖卡顯示；不寫入 OrderStore，懸浮球不讀取這份資料。
    private val cardDisplayOverrides = LinkedHashMap<String, DeliveryOrder>()

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(this)) {
                startOverlayService()
            } else {
                Toast.makeText(this, "需要懸浮窗權限才能顯示懸浮球", Toast.LENGTH_SHORT).show()
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val screenshotPickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) processScreenshotUri(uri)
        }

    // 暫時補讀已完成訂單的加成；只更新 bonusAmount，不觸發送達流程。
    private var pendingBonusOrderId: String = ""
    private val bonusScreenshotPickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            val orderId = pendingBonusOrderId
            pendingBonusOrderId = ""
            if (uri != null && orderId.isNotBlank()) processBonusScreenshotUri(orderId, uri)
        }

    private val restoreZipPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) restoreBackupFromUri(uri)
        }

    private val mergeFirstBackupPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                handleFirstMergeBackupUri(uri)
            } else {
                pendingMergeFirstZip?.delete()
                pendingMergeFirstZip = null
            }
        }

    private val mergeSecondBackupPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val firstZip = pendingMergeFirstZip
            if (uri == null) {
                firstZip?.delete()
                pendingMergeFirstZip = null
                Toast.makeText(this, "已取消合併還原", Toast.LENGTH_SHORT).show()
            } else if (firstZip == null) {
                Toast.makeText(this, "第一份備份未選取，請重新開始", Toast.LENGTH_LONG).show()
            } else {
                var secondZip: File? = null
                try {
                    val selectedSecondZip = copySelectedBackupToCache(uri, "merge_second_selected")
                    secondZip = selectedSecondZip
                    backupManager.mergeBackupZips(firstZip, selectedSecondZip)
                        .onSuccess { mergedZip ->
                            restoreBackupFile(mergedZip)
                            mergedZip.delete()
                        }
                        .onFailure { err ->
                            Toast.makeText(this, "合併失敗：${err.message}", Toast.LENGTH_LONG).show()
                        }
                } catch (err: Exception) {
                    Toast.makeText(this, "合併還原失敗：${err.message}", Toast.LENGTH_LONG).show()
                } finally {
                    firstZip.delete()
                    secondZip?.delete()
                    pendingMergeFirstZip = null
                }
            }
        }

    private val galleryPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startAutoScreenshotOcrService()
            } else {
                Toast.makeText(this, "需要完整相簿照片權限，才能監聽新截圖", Toast.LENGTH_LONG).show()
            }
        }

    // 手動選取圖片後，直接交給原生 OCR 解析。
    private fun openScreenshotPicker() {
        screenshotPickerLauncher.launch("image/*")
    }

    private fun processLatestScreenshot() {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH
            )
        } else {
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME
            )
        }
        val selection: String
        val selectionArgs: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection = "(" +
                MediaStore.Images.Media.DISPLAY_NAME + " LIKE ? OR " +
                MediaStore.Images.Media.DISPLAY_NAME + " LIKE ? OR " +
                MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?)"
            selectionArgs = arrayOf("%Screenshot%", "%截圖%", "%Screenshots%")
        } else {
            selection = "(" +
                MediaStore.Images.Media.DISPLAY_NAME + " LIKE ? OR " +
                MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?)"
            selectionArgs = arrayOf("%Screenshot%", "%截圖%")
        }

        val latestUri = runCatching {
            contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                MediaStore.Images.Media.DATE_ADDED + " DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    ContentUris.withAppendedId(collection, cursor.getLong(idIndex))
                } else {
                    null
                }
            }
        }.getOrNull()

        if (latestUri == null) {
            openScreenshotPicker()
            return
        }
        processScreenshotUri(latestUri)
    }

    private fun processScreenshotUri(uri: Uri) {
        ocrStatusText = "正在讀取最新截圖並辨識 Uber 小白卡..."
        Toast.makeText(this, ocrStatusText, Toast.LENGTH_SHORT).show()
        ScreenshotOcrParser.parseAndUpsertFromUri(this, uri, store) { result ->
            result.onSuccess { parsed ->
                latestOcrOrderId = parsed.order.orderId
                knownActiveOrderIds.add(parsed.order.orderId)
                isYouliMode = false
                ocrStatusText = "辨識完成：${parsed.order.displayOrderId.ifBlank { parsed.order.orderId }}"
                ocrFareText = if (parsed.order.fare > 0.0) "${parsed.order.fare.toInt()} 元" else ""
                ocrKmText = if (parsed.order.distanceKm > 0.0) "${parsed.order.distanceKm} km" else ""
                ocrMinutesText = parsed.order.ocrMinutes?.takeIf { it in 0.0..50.0 }?.let {
                    String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                }.orEmpty()
                ocrBonusText = parsed.order.bonusAmount?.takeIf { it in 0.0..99.0 }?.toInt()?.toString().orEmpty()
                notifyOverlayRefresh()
                Toast.makeText(
                    this,
                    "已寫入 ${parsed.order.displayOrderId.ifBlank { parsed.order.orderId }}（資費 ${parsed.order.fare.toInt()} / ${parsed.order.distanceKm}km）",
                    Toast.LENGTH_LONG
                ).show()
                renderCurrentTab()
            }.onFailure { err ->
                ocrStatusText = "OCR 失敗：${err.message}"
                notifyOverlayRefresh()
                Toast.makeText(this, ocrStatusText, Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }
        }
    }

    /** 只從指定圖片補讀加成；不建立訂單、不觸發送達、不改任何時間欄位。 */
    private fun processBonusScreenshotUri(orderId: String, uri: Uri) {
        val targetOrder = store.getAllOrders().firstOrNull {
            it.orderId == orderId && it.isCompleted && !it.isCancelled
        }
        if (targetOrder == null) {
            Toast.makeText(this, "找不到這筆已完成訂單", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在只辨識加成金額...", Toast.LENGTH_SHORT).show()
        ScreenshotOcrParser.parseBonusAmountFromUri(this, uri) { result ->
            result.onSuccess { amount ->
                val current = store.getAllOrders().firstOrNull { it.orderId == orderId }
                if (current == null || !current.isCompleted || current.isCancelled) {
                    Toast.makeText(this, "訂單狀態已變更，未寫入加成", Toast.LENGTH_LONG).show()
                    return@onSuccess
                }
                store.upsertOrder(current.copy(fare = current.fare + amount - (current.bonusAmount ?: 0.0), bonusAmount = amount))
                Toast.makeText(this, "補讀完成：加成 $ ${amount.toInt()}", Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }.onFailure { err ->
                Toast.makeText(this, "補讀失敗：${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 以訂單卡目前顯示的裁切圖，回推保留的原始截圖並重新裁切／辨識。 */
    private fun recropOriginalScreenshot(order: DeliveryOrder) {
        val displayedOrder = cardDisplayOverrides[order.orderId] ?: order
        val croppedFile = File(displayedOrder.screenshotPath)
        if (!croppedFile.isFile || !croppedFile.name.startsWith("crop_")) {
            Toast.makeText(this, "這筆舊截圖沒有保留原圖，無法重裁", Toast.LENGTH_LONG).show()
            return
        }
        val originalFile = File(croppedFile.parentFile, croppedFile.name.removePrefix("crop_"))
        if (!originalFile.isFile) {
            Toast.makeText(this, "找不到這筆訂單保留的原始截圖", Toast.LENGTH_LONG).show()
            return
        }
        val storedOrder = store.getActiveOrders().firstOrNull { it.orderId == order.orderId }
        if (storedOrder == null) {
            Toast.makeText(this, "找不到這筆進行中訂單", Toast.LENGTH_SHORT).show()
            return
        }

        ocrStatusText = "正在從原始截圖重新裁切與辨識..."
        Toast.makeText(this, ocrStatusText, Toast.LENGTH_SHORT).show()
        ScreenshotOcrParser.parseAndUpsertFromUri(
            this,
            Uri.fromFile(originalFile),
            store,
            sourceFileForCrop = originalFile,
            existingOrder = storedOrder,
            onComplete = { result ->
                result.onSuccess { parsed ->
                    cardDisplayOverrides.remove(order.orderId)
                    latestOcrOrderId = order.orderId
                    homePreviewOrderId = order.orderId
                    knownActiveOrderIds.add(order.orderId)
                    ocrStatusText = "原圖重裁完成"
                    ocrFareText = if (parsed.order.fare > 0.0) "${parsed.order.fare.toInt()} 元" else ""
                    ocrKmText = if (parsed.order.distanceKm > 0.0) "${parsed.order.distanceKm} km" else ""
                    ocrMinutesText = parsed.order.ocrMinutes?.takeIf { it in 0.0..50.0 }?.let {
                        String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                    }.orEmpty()
                    ocrBonusText = parsed.order.bonusAmount?.takeIf { it in 0.0..99.0 }?.toInt()?.toString().orEmpty()
                    notifyOverlayRefresh()
                    Toast.makeText(this, "已用原始截圖重新裁切並更新 OCR；手動現金已保留", Toast.LENGTH_LONG).show()
                    renderCurrentTab()
                }.onFailure { err ->
                    ocrStatusText = "原圖重裁失敗：${err.message}"
                    Toast.makeText(this, ocrStatusText, Toast.LENGTH_LONG).show()
                    renderCurrentTab()
                }
            }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = OrderStore(applicationContext)
        knownActiveOrderIds.addAll(store.getActiveOrders().map { it.orderId })
        loadCardDisplayOverrides()
        backupManager = BackupManager(applicationContext)
        OrderStore.onOrderRemoved = { removedId ->
            runOnUiThread {
                cardDisplayOverrides.remove(removedId)
                saveCardDisplayOverrides()
                if (homePreviewOrderId == removedId) {
                    clearHomePreview()
                }
                if (latestOcrOrderId == removedId) clearOcrDisplay()
                notifyOverlayRefresh()
                if (currentTab == 0) renderCurrentTab()
            }
        }

        requestPostNotificationIfNeeded()
        handleBackupIntent(intent)
        buildLayout()
        ensureOverlayReady()
        renderCurrentTab()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleBackupIntent(intent)
        if (intent.action == BackupManager.ACTION_OPEN_BACKUP_SETTINGS) {
            currentTab = 3
        }
        renderCurrentTab()
    }

    override fun onPause() {
        homeModeHandler.removeCallbacks(homeModeWatcher)
        homeTimerHandler.removeCallbacks(homeTimerWatcher)
        setOverlayAppVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        homeModeHandler.removeCallbacks(homeModeWatcher)
        homeTimerHandler.removeCallbacks(homeTimerWatcher)
        homeTimerViews.clear()
        if (OrderStore.onOrderRemoved != null) OrderStore.onOrderRemoved = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        setOverlayAppVisible(true)
        requestInitialGalleryPermissionIfNeeded()
        homeModeHandler.removeCallbacks(homeModeWatcher)
        homeModeHandler.postDelayed(homeModeWatcher, 1200L)
        store.pruneOlderThanThreeMonths()
        if (latestOcrOrderId.isNotBlank() &&
            store.getAllOrders().firstOrNull { it.orderId == latestOcrOrderId }?.screenshotPath.isNullOrBlank()
        ) {
            clearOcrDisplay()
        }
        notifyOverlayRefresh()
        renderCurrentTab()
    }

    private fun loadCardDisplayOverrides() {
        val raw = getSharedPreferences("card_display_swap", MODE_PRIVATE).getString("items", "[]") ?: "[]"
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val id = item.optString("orderId")
                val base = store.getAllOrders().firstOrNull { it.orderId == id } ?: continue
                cardDisplayOverrides[id] = base.copy(
                    displayOrderId = item.optString("displayOrderId", base.displayOrderId),
                    storeName = item.optString("storeName", base.storeName),
                    fare = item.optDouble("fare", base.fare),
                    distanceKm = item.optDouble("distanceKm", base.distanceKm),
                    screenshotPath = item.optString("screenshotPath", base.screenshotPath),
                    timerStartedAtMs = item.optLong("timerStartedAtMs", base.timerStartedAtMs),
                    pickedUpAtMs = item.optLong("pickedUpAtMs", base.pickedUpAtMs),
                    deliveredAtMs = item.optLong("deliveredAtMs", base.deliveredAtMs),
                    isCompleted = item.optBoolean("isCompleted", base.isCompleted),
                    isCancelled = item.optBoolean("isCancelled", base.isCancelled)
                )
            }
        }
    }

    private fun saveCardDisplayOverrides() {
        val array = JSONArray()
        cardDisplayOverrides.values.forEach { item ->
            array.put(JSONObject().apply {
                put("orderId", item.orderId)
                put("displayOrderId", item.displayOrderId)
                put("storeName", item.storeName)
                put("fare", item.fare)
                put("distanceKm", item.distanceKm)
                put("screenshotPath", item.screenshotPath)
                put("timerStartedAtMs", item.timerStartedAtMs)
                put("pickedUpAtMs", item.pickedUpAtMs)
                put("deliveredAtMs", item.deliveredAtMs)
                put("isCompleted", item.isCompleted)
                put("isCancelled", item.isCancelled)
            })
        }
        getSharedPreferences("card_display_swap", MODE_PRIVATE).edit()
            .putString("items", array.toString())
            .commit()
    }

    private fun clearHomePreview() {
        homePreviewImageView?.setImageDrawable(null)
        homePreviewImageView = null
        homePreviewBitmap?.let { if (!it.isRecycled) it.recycle() }
        homePreviewBitmap = null
        homePreviewOrderId = ""
    }

    private fun clearOcrDisplay() {
        latestOcrOrderId = ""
        ocrStatusText = "等待截圖或手動輸入"
        ocrFareText = ""
        ocrKmText = ""
        ocrMinutesText = ""
        ocrBonusText = ""
    }

    private fun handleBackupIntent(intent: Intent?) {
        if (intent?.action == BackupManager.ACTION_OPEN_BACKUP_SETTINGS) {
            currentTab = 3
            lastBackupNoticePath = intent.getStringExtra(BackupManager.EXTRA_BACKUP_FILE_PATH).orEmpty()
        }
    }

    private fun requestPostNotificationIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun ensureOverlayReady() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        } else {
            startOverlayService()
        }
    }

    private fun startAutoScreenshotOcrService() {
        val intent = Intent(this, AutoScreenshotOcrService::class.java)
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "相簿新截圖監聽已啟動", Toast.LENGTH_LONG).show()
    }

    private fun requestInitialGalleryPermissionIfNeeded() {
        val prefs = getSharedPreferences("app_first_launch", MODE_PRIVATE)
        if (prefs.getBoolean("gallery_permission_prompted", false)) return

        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val granted = ContextCompat.checkSelfPermission(this, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        prefs.edit().putBoolean("gallery_permission_prompted", true).apply()
        if (!granted) {
            galleryPermissionLauncher.launch(permission)
        }
    }

    private fun requestScreenshotMonitorPermission() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val granted = ContextCompat.checkSelfPermission(this, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            startAutoScreenshotOcrService()
        } else {
            galleryPermissionLauncher.launch(permission)
        }
    }

    private fun startOverlayService() {
        getSharedPreferences("overlay_visibility", MODE_PRIVATE).edit()
            .putBoolean("app_visible", true).apply()
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_HIDE
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun setOverlayAppVisible(visible: Boolean) {
        getSharedPreferences("overlay_visibility", MODE_PRIVATE).edit()
            .putBoolean("app_visible", visible).apply()
        if (!Settings.canDrawOverlays(this)) return
        val intent = Intent(this, OverlayService::class.java).apply {
            action = if (visible) OverlayService.ACTION_HIDE else OverlayService.ACTION_SHOW
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun notifyOverlayRefresh() {
        if (!Settings.canDrawOverlays(this)) return
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_REFRESH
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        contentContainer = NestedScrollView(this).apply {
            isFillViewport = true
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(6), dp(6), dp(6), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val labels = listOf("主頁", "統計", "完成", "設定")
        navButtons = labels.mapIndexed { idx, label ->
            Button(this).apply {
                text = label
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                setOnClickListener {
                    currentTab = idx
                    renderCurrentTab()
                }
            }.also { bottomBar.addView(it) }
        }
        root.addView(contentContainer)
        root.addView(bottomBar)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val statusTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(0, statusTop + dp(12), 0, bottomInset)
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

        private fun updateNavStyles() {
        navButtons.forEachIndexed { idx, btn ->
            val selected = idx == currentTab
            btn.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor(if (selected) "#2563EB" else "#1E293B"))
            }
            btn.setTextColor(Color.parseColor(if (selected) "#FFFFFF" else "#94A3B8"))
        }
    }

    private fun formatElapsedText(startMs: Long): String {
        val seconds = ((System.currentTimeMillis() - startMs).coerceAtLeast(0L) / 1000L)
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hours > 0) String.format(Locale.TAIWAN, "%02d:%02d:%02d", hours, minutes, secs)
        else String.format(Locale.TAIWAN, "%02d:%02d", minutes, secs)
    }

    private fun renderCurrentTab() {
        updateNavStyles()
        val page = when (currentTab) {
            0 -> buildHomePage()
            1 -> buildStatsPage()
            2 -> buildCompletedCalendarPage()
            else -> buildSettingsPage()
        }
        contentContainer.removeAllViews()
        contentContainer.addView(page, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        homeTimerHandler.removeCallbacks(homeTimerWatcher)
        if (currentTab == 0) homeTimerHandler.postDelayed(homeTimerWatcher, 1000L)
    }

        private fun swapCardDisplayData(
        firstOrderId: String,
        secondOrderId: String
    ): Boolean {
        if (firstOrderId.isBlank() ||
            secondOrderId.isBlank() ||
            firstOrderId == secondOrderId
        ) return false

        val activeOrders = store.getActiveOrders()
        val firstOrder = activeOrders.firstOrNull { it.orderId == firstOrderId } ?: return false
        val secondOrder = activeOrders.firstOrNull { it.orderId == secondOrderId } ?: return false

        val firstCard = cardDisplayOverrides[firstOrderId] ?: firstOrder
        val secondCard = cardDisplayOverrides[secondOrderId] ?: secondOrder

        val firstHasFile = firstCard.screenshotPath.isNotBlank() && File(firstCard.screenshotPath).isFile
        val secondHasFile = secondCard.screenshotPath.isNotBlank() && File(secondCard.screenshotPath).isFile
        if (!firstHasFile && !secondHasFile) return false

        // 只互換主頁截圖與該圖的訂單資料；不改計時、取餐／送達狀態或懸浮球。
        cardDisplayOverrides[firstOrderId] = firstCard.copy(
            displayOrderId = secondCard.displayOrderId,
            storeName = secondCard.storeName,
            fare = secondCard.fare,
            distanceKm = secondCard.distanceKm,
            screenshotPath = secondCard.screenshotPath
        )

        cardDisplayOverrides[secondOrderId] = secondCard.copy(
            displayOrderId = firstCard.displayOrderId,
            storeName = firstCard.storeName,
            fare = firstCard.fare,
            distanceKm = firstCard.distanceKm,
            screenshotPath = firstCard.screenshotPath
        )

        saveCardDisplayOverrides()
        syncBottomCardInputsFromOverrides(firstOrderId, secondOrderId)
        return true
    }

    private fun syncBottomCardInputsFromOverrides(
        firstOrderId: String,
        secondOrderId: String
    ) {
        val currentOrderId = when {
            latestOcrOrderId == firstOrderId || latestOcrOrderId == secondOrderId -> latestOcrOrderId
            homePreviewOrderId == firstOrderId || homePreviewOrderId == secondOrderId -> homePreviewOrderId
            else -> return
        }

        val targetCard = cardDisplayOverrides[currentOrderId] ?: return
        latestOcrOrderId = currentOrderId
        homePreviewOrderId = currentOrderId
        ocrStatusText = "互換資料已同步"
        ocrFareText = if (targetCard.fare > 0.0) "${targetCard.fare.toInt()} 元" else ""
        ocrKmText = if (targetCard.distanceKm > 0.0) "${targetCard.distanceKm} km" else ""
        ocrMinutesText = ""
        ocrBonusText = ""
        summaryStatusText = targetCard.storeName.ifBlank {
            targetCard.displayOrderId.ifBlank { targetCard.orderId }
        }
    }

    /** 1. 主頁：摘要、可捲動進行中小卡、獨立截圖預覽與辨識資料 */
    private fun buildHomePage(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        homeTimerViews.clear()
        val config = store.getLawConfig()
        val activeOrders = store.getActiveOrders()
        val allOrders = store.getAllOrders()
        val displayOrders = activeOrders.map { cardDisplayOverrides[it.orderId] ?: it }
        // 主頁 OCR 暫存 ID 為空時，直接以共用訂單資料補顯示，不建立或複製訂單。
        val displayOcrOrder = displayOrders.firstOrNull { it.orderId == latestOcrOrderId }
            ?: displayOrders.maxByOrNull { it.createdAtMs }
        val netIncome = DiffEngine.calcNetIncome(activeOrders)
        val cashTotal = activeOrders.sumOf { it.cashCollected }
        homeHasCashField = activeOrders.any { it.hasCashPayment || it.cashCollected > 0.0 }
        homeCashValueView = null
        val badgeTotal = DiffEngine.calcTotalLawDiffBadge(store)

        val orderSection = column().apply {
            background = panelBg("#0F172A", "#334155")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val orderTitleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        orderTitleRow.addView(labelText("進行中訂單", 16f, true, "#F8FAFC"))
        orderTitleRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        orderTitleRow.addView(labelText("${activeOrders.size} 筆", 12f, true, "#CBD5E1").apply {
            background = panelBg("#1E293B", "#475569")
            setPadding(dp(8), dp(4), dp(8), dp(4))
        })
        orderTitleRow.isClickable = true
        orderTitleRow.isFocusable = true
        orderTitleRow.setOnClickListener {
            activeOrdersExpanded = !activeOrdersExpanded
            renderCurrentTab()
        }
        orderSection.addView(orderTitleRow)

        // 進行中訂單依舊版卡片順序呈現；店家與客戶地址不顯示。
        fun addElapsedTimer(target: LinearLayout, startMs: Long, sizeSp: Float) {
            val timerView = labelText(formatElapsedText(startMs), sizeSp, true, "#F8FAFC")
            homeTimerViews.add(timerView to startMs)
            target.addView(timerView)
        }
        fun lawDiffText(order: DeliveryOrder, groupOrderCount: Int = 1): String {
            val diff = DiffEngine.calcOrderLawDiff(order, config, groupOrderCount = groupOrderCount)
            return "專法差額 ${String.format(Locale.TAIWAN, "%.0f", diff)}"
        }
        fun addOrderActions(target: LinearLayout, order: DeliveryOrder, stackedChild: Boolean) {
            val picked = order.pickedUpAtMs > 0L
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            actions.addView(actionButton("取消單") {
                store.cancelOrder(order.orderId)
                renderCurrentTab()
            }.apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#DC2626"))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            actions.addView(actionButton(if (picked) "取消取餐" else "待取餐") {
                store.togglePickedUp(order.orderId)
                renderCurrentTab()
            }.apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor(if (picked) "#DC2626" else "#D97706"))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
            })
            actions.addView(actionButton(if (stackedChild) "此筆送達" else "送達") {
                store.markDelivered(order.orderId)
                renderCurrentTab()
            }.apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#0D9468"))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
            })
            target.addView(actions)
        }

        val orderList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        if (displayOrders.isEmpty()) {
            orderList.addView(labelText("尚無進行中訂單", 13f, false, "#94A3B8").apply {
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
        }
        val grouped = displayOrders.groupBy { order ->
            if (order.groupId.isBlank()) "ORDER:${order.orderId}" else "GROUP:${order.groupId}"
        }
        val hasStackedOrders = grouped.values.any { it.size >= 2 }
        grouped.forEach { (_, groupOrders) ->
            val groupOrderCount = allOrders.count {
                if (groupOrders.first().groupId.isBlank()) it.orderId == groupOrders.first().orderId
                else it.groupId == groupOrders.first().groupId
            }
            val isStackGroup = groupOrders.size >= 2
            val groupCard = column().apply {
                background = panelBg(
                    if (isStackGroup) "#0B1220" else "#111827",
                    if (isStackGroup) "#D97706" else "#475569"
                )
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            if (isStackGroup) {
                val pending = groupOrders.filter { !it.isCompleted && !it.isCancelled }
                val totalFare = pending.sumOf { it.fare }
                val totalKm = pending.sumOf { it.distanceKm }
                val stackHead = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                stackHead.addView(labelText("夾疊單 · ${pending.size}/${groupOrders.size} 待送", 13f, true, "#FBBF24"))
                stackHead.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
                stackHead.addView(labelText("$" + totalFare.toInt(), 18f, true, "#F8FAFC"))
                groupCard.addView(stackHead)
                val totalRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(5))
                }
                totalRow.addView(labelText("（${String.format(Locale.TAIWAN, "%.1f", totalKm)} km）", 13f, false, "#CBD5E1"))
                groupCard.addView(totalRow)
                val timerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(6))
                }
                addElapsedTimer(timerRow, pending.minOfOrNull { it.timerStartedAtMs } ?: System.currentTimeMillis(), 22f)
                val groupLawDiff = pending.sumOf {
                    DiffEngine.calcOrderLawDiff(it, config, groupOrderCount = groupOrderCount)
                }
                timerRow.addView(labelText(
                    "專法差額 ${String.format(Locale.TAIWAN, "%.0f", groupLawDiff)}",
                    15f,
                    true,
                    "#FBBF24"
                ).apply {
                    setPadding(dp(10), 0, 0, 0)
                })
                groupCard.addView(timerRow)
            }

            groupOrders.forEachIndexed { index, order ->
                val orderCard = if (isStackGroup) {
                    column().apply {
                        background = panelBg("#142234", "#334155")
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(7) }
                    }
                } else {
                    groupCard
                }

                val rateConfirmed = order.fare > 0.0 && order.distanceKm > 0.0
                val rate = if (rateConfirmed) DiffEngine.calcRatePerKm(order) else 0.0
                val rateColor = when {
                    !rateConfirmed -> "#FBBF24"
                    rate >= config.kmGreenThreshold -> "#10B981"
                    else -> "#EF4444"
                }
                val rateLabel = if (rateConfirmed) "$" + String.format(Locale.TAIWAN, "%.1f", rate) else "待確認"
                val firstRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                firstRow.addView(labelText(
                    if (isStackGroup) "#${index + 1}  " + "$" + order.fare.toInt() else "$" + order.fare.toInt(),
                    if (order.pickedUpAtMs > 0L) 22f else 17f,
                    true,
                    "#F8FAFC"
                ))
                firstRow.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
                if (!isStackGroup) {
                    firstRow.addView(labelText("獨立單", 11f, true, "#CBD5E1").apply {
                        background = panelBg("#1E293B", "#475569")
                        setPadding(dp(6), dp(3), dp(6), dp(3))
                    })
                }
                if (order.cashCollected > 0.0) {
                    firstRow.addView(labelText("現金 $" + order.cashCollected.toInt(), 11f, true, "#FBBF24").apply {
                        setPadding(dp(5), 0, 0, 0)
                    })
                }
                if (order.pickedUpAtMs > 0L) {
                    firstRow.addView(labelText("已取餐", 11f, true, "#FBBF24").apply {
                        setPadding(dp(5), 0, 0, 0)
                    })
                }
                if (!isStackGroup) {
                    firstRow.addView(labelText(rateLabel, 11f, true, rateColor).apply {
                        setPadding(dp(5), 0, 0, 0)
                    })
                }
                orderCard.addView(firstRow)

                val distanceRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(2))
                }
                distanceRow.addView(labelText(if (order.distanceKm > 0.0) "${order.distanceKm} km" else "公里待確認", 13f, false, "#CBD5E1"))
                if (isStackGroup) {
                    distanceRow.addView(labelText(rateLabel, 12f, true, rateColor).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                }
                orderCard.addView(distanceRow)

                if (isStackGroup) {
                    val stateRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(4), 0, 0)
                    }
                    addElapsedTimer(stateRow, order.timerStartedAtMs, 16f)
                    stateRow.addView(labelText(
                        if (order.pickedUpAtMs > 0L) "已取餐" else "待取餐",
                        12f,
                        true,
                        if (order.pickedUpAtMs > 0L) "#FBBF24" else "#94A3B8"
                    ).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                    stateRow.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                    stateRow.addView(labelText(lawDiffText(order, groupOrderCount), 15f, true, "#FBBF24"))
                    orderCard.addView(stateRow)
                } else {
                    val timerRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(5), 0, 0)
                    }
                    addElapsedTimer(timerRow, order.timerStartedAtMs, 22f)
                    timerRow.addView(labelText(lawDiffText(order, groupOrderCount), 15f, true, "#FBBF24").apply {
                        setPadding(dp(10), 0, 0, 0)
                    })
                    orderCard.addView(timerRow)
                    orderCard.addView(labelText(
                        if (order.pickedUpAtMs > 0L) "已取餐" else "待取餐",
                        12f,
                        false,
                        "#94A3B8"
                    ).apply { setPadding(0, dp(2), 0, 0) })
                }

                if (isStackGroup) {
                    orderCard.setOnClickListener {
                        if (!screenshotSwapModeEnabled) return@setOnClickListener
                        if (selectedScreenshotSwapOrderId.isBlank()) {
                            if (order.screenshotPath.isBlank() || !File(order.screenshotPath).exists()) {
                                Toast.makeText(this, "這筆訂單沒有可互換的截圖", Toast.LENGTH_SHORT).show()
                                return@setOnClickListener
                            }
                            selectedScreenshotSwapOrderId = order.orderId
                            Toast.makeText(this, "已選第一張，請再點同組另一筆訂單", Toast.LENGTH_SHORT).show()
                        } else if (selectedScreenshotSwapOrderId == order.orderId) {
                            selectedScreenshotSwapOrderId = ""
                        } else {
                            val firstOrder = activeOrders.firstOrNull { it.orderId == selectedScreenshotSwapOrderId }
                            if (firstOrder == null || firstOrder.groupId != order.groupId) {
                                Toast.makeText(this, "請選同一組夾疊單", Toast.LENGTH_SHORT).show()
                                selectedScreenshotSwapOrderId = ""
                            } else {
                                val swapped = swapCardDisplayData(selectedScreenshotSwapOrderId, order.orderId)
                                selectedScreenshotSwapOrderId = ""
                                screenshotSwapModeEnabled = false
                                Toast.makeText(
                                    this,
                                    if (swapped) "兩筆訂單截圖已互換"
                                    else "互換略過：兩筆訂單都必須有有效截圖",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        renderCurrentTab()
                    }
                }
                addOrderActions(orderCard, order, isStackGroup)
                if (isStackGroup) groupCard.addView(orderCard)
            }
            orderList.addView(groupCard)
        }
        // 清單容器固定保留；預設收合，展開時重新綁定本次讀取的訂單卡片。
        val orderListScroll = object : NestedScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
                val cappedHeightSpec = View.MeasureSpec.makeMeasureSpec(
                    maxHeight,
                    View.MeasureSpec.AT_MOST
                )
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
            }
        }.apply {
            isFillViewport = false
            isNestedScrollingEnabled = true
            visibility = if (activeOrdersExpanded) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(orderList, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        orderSection.addView(orderListScroll)
        root.addView(orderSection)

        val latestScreenshotOrder = displayOrders
            .firstOrNull {
                it.orderId == latestOcrOrderId &&
                    it.screenshotPath.isNotBlank() &&
                    File(it.screenshotPath).isFile
            }
            ?: displayOrders
                .filter { it.screenshotPath.isNotBlank() && File(it.screenshotPath).isFile }
                .maxByOrNull { it.createdAtMs }
        val latestScreenshotPath = latestScreenshotOrder?.screenshotPath
        homePreviewOrderId = latestScreenshotOrder?.orderId.orEmpty()
        val previewCard = column().apply {
            background = panelBg("#111827", "#334155")
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            addView(labelText("截圖辨識與訂單建立", 14f, true, "#F8FAFC"))
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        actionRow.addView(actionButton("監聽新截圖") {
            requestScreenshotMonitorPermission()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), dp(8), dp(2), dp(8))
            textSize = 11f
        })
        actionRow.addView(actionButton("重載截圖") {
            // 優先讀取相簿中最新的完整原始截圖；沒有可用原圖時才開啟相簿選圖。
            processLatestScreenshot()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) }
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), dp(8), dp(2), dp(8))
            textSize = 11f
        })
        actionRow.addView(actionButton(
            if (screenshotSwapModeEnabled) "取消互換" else "互換相片"
        ) {
            screenshotSwapModeEnabled = !screenshotSwapModeEnabled
            selectedScreenshotSwapOrderId = ""
            renderCurrentTab()
        }.apply {
            isEnabled = hasStackedOrders
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), dp(8), dp(2), dp(8))
            textSize = 11f
            setTextColor(Color.parseColor(if (hasStackedOrders) "#FFFFFF" else "#64748B"))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor(
                    when {
                        !hasStackedOrders -> "#1E293B"
                        screenshotSwapModeEnabled -> "#D97706"
                        else -> "#1D4ED8"
                    }
                ))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) }
        })

        previewCard.addView(actionRow)

        // 舊版截圖框：置中、固定 4:3，寬度最多 340dp。
        val previewWidth = minOf(340, (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt() - 48)
            .coerceAtLeast(180)
        val previewHeight = previewWidth * 3 / 4
        val previewFile = latestScreenshotPath?.let { File(it) }
        clearHomePreview()
        homePreviewOrderId = latestScreenshotOrder?.orderId.orEmpty()
        if (previewFile != null && previewFile.exists()) {
            homePreviewBitmap = BitmapFactory.decodeFile(previewFile.absolutePath)
            val previewImage = ImageView(this).apply {
                setImageBitmap(homePreviewBitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(previewWidth), dp(previewHeight)).apply {
                    topMargin = dp(10)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                background = panelBg("#070A10", "#334155")
            }
            homePreviewImageView = previewImage
            previewCard.addView(previewImage)
        } else {
            previewCard.addView(TextView(this).apply {
                text = "尚未選擇圖片"
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(Color.parseColor("#94A3B8"))
                layoutParams = LinearLayout.LayoutParams(dp(previewWidth), dp(previewHeight)).apply {
                    topMargin = dp(10)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                background = panelBg("#070A10", "#334155")
            })
        }

        val captionText = summaryStatusText.ifBlank {
            displayOcrOrder?.storeName?.ifBlank {
                displayOcrOrder?.displayOrderId?.ifBlank { displayOcrOrder?.orderId ?: "目前沒有圖卡資料" }
            } ?: "目前沒有圖卡資料"
        }
        previewCard.addView(labelText(captionText, 12f, true, "#CBD5E1").apply {
            setPadding(0, dp(6), 0, dp(2))
        })

        // 左側平台切換、右側確認鍵，分別對齊下方金額與公里欄位。
        val topControlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply { topMargin = dp(8) }
        }
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        fun modeButton(title: String, youli: Boolean): Button = Button(this).apply {
            text = title
            textSize = 14f
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(8), 0)
            minHeight = 0
            minWidth = 0
            background = GradientDrawable().apply {
                cornerRadius = dp(19).toFloat()
                setColor(Color.parseColor(
                    if (isYouliMode == youli) {
                        if (youli) "#16A34A" else "#2563EB"
                    } else "#00000000"
                ))
            }
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                isYouliMode = youli
                renderCurrentTab()
            }
        }
        modeRow.addView(modeButton("外送", false))
        modeRow.addView(modeButton("手動", true))
        topControlRow.addView(modeRow)

        val confirmSlot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginStart = dp(8)
            }
        }
        topControlRow.addView(confirmSlot)
        previewCard.addView(topControlRow)
        // 移除主頁「等待截圖」狀態提示，保留截圖辨識資料欄位。

        // 舊版欄位採自動換行的雙欄格狀排列；只重做外觀，不更動辨識資料。
        fun createOcrField(title: String, value: String, bonus: Boolean = false): LinearLayout =
            column().apply {
                gravity = Gravity.CENTER
                background = if (bonus) panelBg("#FEF3C7", "#F59E0B") else panelBg("#1F2937", "#334155")
                setPadding(dp(10), dp(12), dp(10), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (title.isNotBlank()) {
                    addView(labelText(title, 14f, false, if (bonus) "#92400E" else "#94A3B8").apply {
                        gravity = Gravity.CENTER
                    })
                }
                addView(labelText(value, 16f, true, if (bonus) "#92400E" else "#F8FAFC").apply {
                    gravity = Gravity.CENTER
                })
            }
        fun addOcrFieldRow(first: View, second: View? = null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            first.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(first)
            if (second != null) {
                second.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
                row.addView(second)
            }
            previewCard.addView(row)
        }
        if (isYouliMode) {
            fun createManualInputField(title: String, hint: String, bonus: Boolean = false): Pair<LinearLayout, EditText> {
                val input = EditText(this).apply {
                    this.hint = hint
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor(if (bonus) "#92400E" else "#F8FAFC"))
                    setHintTextColor(Color.parseColor(if (bonus) "#92400E" else "#64748B"))
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    setSingleLine(true)
                    backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(if (bonus) "#F59E0B" else "#64748B"))
                }
                val field = column().apply {
                    gravity = Gravity.CENTER
                    background = if (bonus) panelBg("#FEF3C7", "#F59E0B") else panelBg("#1F2937", "#334155")
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    addView(labelText(title, 14f, false, if (bonus) "#92400E" else "#94A3B8").apply { gravity = Gravity.CENTER })
                    addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
                }
                return field to input
            }
            val (fareField, fareInput) = createManualInputField("", "輸入金額")
            val (kmField, kmInput) = createManualInputField("", "輸入公里")
            val (minutesField, minutesInput) = createManualInputField("", "輸入分鐘")
            val (bonusField, bonusInput) = createManualInputField("含基本加成", "輸入加成", true)
            addOcrFieldRow(fareField, kmField)
            addOcrFieldRow(minutesField, bonusField)
            val confirmButtonRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
            }
            confirmButtonRow.addView(actionButton("確認開單") {
                val fare = fareInput.text.toString().toDoubleOrNull()
                val km = kmInput.text.toString().toDoubleOrNull()
                val minutes = minutesInput.text.toString().toDoubleOrNull()
                if (fare == null || fare <= 0.0 || km == null || km <= 0.0 || minutes == null || minutes < 0.0) {
                    Toast.makeText(this, "請輸入有效的金額、公里與分鐘", Toast.LENGTH_SHORT).show()
                    return@actionButton
                }
                val now = System.currentTimeMillis()
                val order = DeliveryOrder(
                    orderId = "YOULI_$now",
                    groupId = "",
                    isStacked = false,
                    storeName = "優物流",
                    fare = fare,
                    distanceKm = km,
                    bonusAmount = bonusInput.text.toString().toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0,
                    createdAtMs = now,
                    timerStartedAtMs = now,
                )
                store.upsertOrder(order)
                knownActiveOrderIds.add(order.orderId)
                isYouliMode = true
                notifyOverlayRefresh()
                renderCurrentTab()
                Toast.makeText(this, "優物流訂單已建立", Toast.LENGTH_SHORT).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#DC2626"))
                }
                setTextColor(Color.WHITE)
            })
            confirmButtonRow.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
            confirmSlot.addView(confirmButtonRow)
        } else {
            val homeFareText = ocrFareText.ifBlank {
                displayOcrOrder?.takeIf { it.fare > 0.0 }?.let { "${it.fare.toInt()} 元" }.orEmpty()
            }
            val homeKmText = ocrKmText.ifBlank {
                displayOcrOrder?.takeIf { it.distanceKm > 0.0 }?.let { "${it.distanceKm} km" }.orEmpty()
            }
            val homeMinutesText = Regex("""\d{1,2}(?:\.\d+)?""")
                .find(ocrMinutesText)?.value?.toDoubleOrNull()?.takeIf { it in 0.0..50.0 }?.let {
                    String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                } ?: displayOcrOrder?.ocrMinutes?.takeIf { it in 0.0..50.0 }?.let {
                    String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                }.orEmpty()
            val homeBonusText = ocrBonusText.ifBlank {
                displayOcrOrder?.bonusAmount?.takeIf { it in 0.0..99.0 }?.let { "${it.toInt()}" }.orEmpty()
            }.let { value -> value }
            addOcrFieldRow(createOcrField("", homeFareText), createOcrField("", homeKmText))
            val bonusField = createOcrField("含基本加成", homeBonusText, true).apply {
                visibility = if (homeBonusText.isNotBlank()) View.VISIBLE else View.INVISIBLE
            }
            addOcrFieldRow(createOcrField("", homeMinutesText), bonusField)
        }
        if (homeHasCashField) {
            val cashField = column().apply {
                gravity = Gravity.CENTER
                background = panelBg("#1F2937", "#D97706")
                setPadding(dp(10), dp(12), dp(10), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(labelText("收取現金", 14f, false, "#FBBF24").apply { gravity = Gravity.CENTER })
                val valueView = labelText(if (cashTotal > 0.0) "$" + cashTotal.toInt() else "等待輸入", 16f, true, "#F8FAFC").apply {
                    gravity = Gravity.CENTER
                }
                homeCashValueView = valueView
                addView(valueView)
            }
            val cashRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                addView(cashField)
                addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    marginStart = dp(8)
                })
            }
            previewCard.addView(cashRow)
        }

        root.addView(previewCard)

        return root
    }

        /** 2. 統計：今/週/月 + 抽屜式雙週專法結算（只留當期、上期 2 期） + 下方已結算 4 期 */
    private fun buildStatsPage(): View {
        val box = column()
        val config = store.getLawConfig()
        val now = System.currentTimeMillis()
        // Uber Eats 統計日以凌晨 04:00 為分界：04:00 前仍屬前一天。
        val statsDate = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = now
            add(Calendar.HOUR_OF_DAY, -4)
            set(Calendar.HOUR_OF_DAY, 4)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStart = statsDate.timeInMillis
        val tomorrowStart = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = todayStart
            add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
        val weekStart = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = statsDate.timeInMillis
            set(Calendar.DAY_OF_WEEK, firstDayOfWeek)
        }.timeInMillis
        val weekEnd = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = weekStart
            add(Calendar.DAY_OF_MONTH, 7)
        }.timeInMillis
        val monthStart = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = statsDate.timeInMillis
            set(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
        val monthEnd = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = monthStart
            add(Calendar.MONTH, 1)
        }.timeInMillis
        // 雙週統計沿用 Uber 專法結算週期：以 2026/11/09 為錨點，每 14 天一個區間。
        val statsZone = java.time.ZoneId.systemDefault()
        val statsLocalDate = java.time.Instant.ofEpochMilli(statsDate.timeInMillis)
            .atZone(statsZone).toLocalDate()
        val biweeklyAnchor = java.time.LocalDate.of(2026, 11, 9)
        val daysFromBiweeklyAnchor = java.time.temporal.ChronoUnit.DAYS.between(biweeklyAnchor, statsLocalDate)
        val biweeklyStartDate = biweeklyAnchor.plusDays(Math.floorDiv(daysFromBiweeklyAnchor, 14L) * 14L)
        val biweeklyEndDate = biweeklyStartDate.plusDays(14)
        // Uber 雙週期以星期一凌晨 04:00 為切換點；結束日期顯示下一期星期一。
        val biweeklyStart = biweeklyStartDate.atTime(4, 0).atZone(statsZone).toInstant().toEpochMilli()
        val biweeklyEnd = biweeklyEndDate.atTime(4, 0).atZone(statsZone).toInstant().toEpochMilli()
        val biweeklyDateLabel = "${biweeklyStartDate.monthValue}/${biweeklyStartDate.dayOfMonth}–${biweeklyEndDate.monthValue}/${biweeklyEndDate.dayOfMonth}"
        val rangeOrders = when (statsRange) {
            "BIWEEK" -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= biweeklyStart && timestamp < biweeklyEnd
            }
            "WEEK" -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= weekStart && timestamp < weekEnd
            }
            "MONTH" -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= monthStart && timestamp < monthEnd
            }
            else -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= todayStart && timestamp < tomorrowStart
            }
        }
        val stats = DiffEngine.summarize(rangeOrders, config)
        val totalLawDiff = rangeOrders.sumOf { order ->
            val groupCount = rangeOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, config, now, groupCount)
        }
        val totalLegalIncome = stats.grossFare + totalLawDiff
        // 統計時間統一使用專法共用的逐筆服務時間，夾疊單各筆分別計算。
        val totalWorkDurationMs = rangeOrders.sumOf { order ->
            DiffEngine.calcOrderServiceDurationMs(order, now)
        }
        val totalWorkSeconds = totalWorkDurationMs / 1000L
        val totalWorkTimeText = String.format(
            Locale.TAIWAN,
            "%02d:%02d:%02d",
            totalWorkSeconds / 3600L,
            (totalWorkSeconds % 3600L) / 60L,
            totalWorkSeconds % 60L
        )
        val totalHours = totalWorkDurationMs / 3600000.0
        val averageHourly = if (totalHours > 0.0) stats.grossFare / totalHours else 0.0
        val averageFare = if (rangeOrders.isNotEmpty()) stats.grossFare / rangeOrders.size else 0.0
        val averagePerKm = if (stats.totalKm > 0.0) stats.grossFare / stats.totalKm else 0.0
        val averageMinutes = if (rangeOrders.isNotEmpty()) {
            totalWorkDurationMs / 60000.0 / rangeOrders.size
        } else 0.0
        val netIncome = stats.grossFare - stats.cashCollected
        // 加成統計只計入目前統計區間內已完成訂單的 OCR 加成；總額為 0 時不顯示。
        val totalBonus = rangeOrders.sumOf { it.bonusAmount?.takeIf { amount -> amount > 0.0 } ?: 0.0 }

        val rangeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        listOf("TODAY" to "今日", "WEEK" to "本週", "BIWEEK" to "雙週", "MONTH" to "月份").forEachIndexed { i, (key, text) ->
            rangeRow.addView(actionButton(text) {
                statsRange = key
                renderCurrentTab()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                    if (i > 0) marginStart = dp(6)
                }
            })
        }
        box.addView(rangeRow)
        if (statsRange == "BIWEEK") {
            box.addView(labelText("雙週計算日期：$biweeklyDateLabel", 13f, true, "#FBBF24").apply {
                setPadding(dp(2), 0, 0, dp(8))
            })
        }

        // 統計明細：兩欄獨立圓角框；每個數值都由目前已送達訂單即時計算。
        val metrics = listOf(
            "完成單量" to "${stats.orderCount} 單",
            "完成收入" to "$" + stats.grossFare.toInt(),
            "專法差額總計" to "$" + totalLawDiff.toInt(),
            "收入總額" to "$" + totalLegalIncome.toInt(),
            "收取現金" to "$" + stats.cashCollected.toInt(),
            "收入－現金" to "$" + netIncome.toInt(),
            "實際均時薪" to "$" + averageHourly.toInt() + " /時",
            "平均收入" to "$" + averageFare.toInt() + " /單",
            "完成里程" to String.format(Locale.TAIWAN, "%.1f km", stats.totalKm),
            "平均每公里" to "$" + averagePerKm.toInt() + " /km",
            "接單總時間" to totalWorkTimeText
        ).toMutableList().apply {
            if (totalBonus > 0.0) add("加成收入" to "$" + totalBonus.toInt())
        }
        metrics.chunked(2).forEach { rowMetrics ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            rowMetrics.forEachIndexed { index, metric ->
                val metricCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = if (metric.first == "加成收入") panelBg("#FEF3C7", "#F59E0B") else panelBg("#111827", "#334155")
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    addView(TextView(this@MainActivity).apply {
                        text = metric.first
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(if (metric.first == "加成收入") Color.parseColor("#92400E") else Color.parseColor("#94A3B8"))
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = metric.second
                        textSize = 19f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(
                            when {
                                metric.first == "加成收入" -> Color.parseColor("#92400E")
                                metric.first == "收入－現金" && netIncome < 0.0 -> Color.parseColor("#EF4444")
                                else -> Color.parseColor("#F8FAFC")
                            }
                        )
                        setPadding(0, dp(5), 0, 0)
                    })
                }
                row.addView(metricCard, LinearLayout.LayoutParams(0, dp(82), 1f).apply {
                    if (index > 0) marginStart = dp(6)
                    if (index == 0 && rowMetrics.size == 1) marginEnd = dp(6)
                })
            }
            if (rowMetrics.size == 1) {
                row.addView(View(this), LinearLayout.LayoutParams(0, dp(82), 1f).apply {
                    marginStart = dp(6)
                })
            }
            box.addView(row)
        }

        // 抽屜式雙週專法結算（只留當期＋上期 2 期）
        val drawerHeader = actionButton(if (drawerExpanded) "▼ 雙週專法結算抽屜（當期/上期 2 期）" else "▶ 雙週專法結算抽屜（當期/上期 2 期）") {
            drawerExpanded = !drawerExpanded
            renderCurrentTab()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(10)
            }
        }
        box.addView(drawerHeader)

        if (drawerExpanded) {
            val twoPeriods = store.getDrawerBiweeklyPeriods()
            if (twoPeriods.isEmpty()) {
                box.addView(labelText("目前尚無進行中／上期雙週結算資料", 13f, false, "#94A3B8"))
            } else {
                twoPeriods.forEach { p ->
                    box.addView(card(p.label, "單量 ${p.orderCount}｜差額 ${p.lawDiffAmount.toInt()}", Color.parseColor("#F59E0B")))
                }
            }
        }

        box.addView(actionButton("新增／結算本期雙週資料") {
            showSettleBiweeklyDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(8)
            }
        })

        // 下方已結算（固定保留 4 期）
        box.addView(labelText("已結算雙週期別（固定保留 4 期）", 15f, true, "#E2E8F0").apply {
            setPadding(0, dp(14), 0, dp(6))
        })
        val settledFour = store.getSettledBiweeklyPeriods()
        if (settledFour.isEmpty()) {
            box.addView(labelText("尚無已結算期別", 13f, false, "#94A3B8"))
        } else {
            settledFour.forEach { p ->
                val ueSummary = p.uePaidAmount?.let { ueAmount ->
                    val difference = ueAmount - p.lawDiffAmount
                    val result = when {
                        kotlin.math.abs(difference) < 0.5 -> "帳目相符"
                        difference > 0 -> "UE 多給 ${difference.toInt()}"
                        else -> "UE 少給 ${kotlin.math.abs(difference).toInt()}"
                    }
                    "｜UE 給付 ${ueAmount.toInt()}｜$result"
                } ?: "｜UE 給付尚未輸入"
                box.addView(card(p.label, "總額 ${p.totalFare.toInt()}｜APP 專法差額 ${p.lawDiffAmount.toInt()}$ueSummary", Color.parseColor("#10B981")))
            }
        }
        return box
    }

    /** 3. 完成：月曆式點選當日結算抽屜（保留 3 個月） */

    /** 3. 完成：月曆式點選當日結算抽屜（保留 3 個月） */
    private fun buildCompletedCalendarPage(): View {
        val box = column()
        val summaryMap = store.getCompletedDateSummaryMap()

        box.addView(labelText("完成月曆（自動保留近 3 個月）", 16f, true, "#F8FAFC"))

        val grid = GridLayout(this).apply {
            columnCount = 7
            setPadding(0, dp(8), 0, dp(12))
        }
        val cal = Calendar.getInstance()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
        cal.add(Calendar.DAY_OF_MONTH, -27)
        for (i in 0 until 28) {
            val key = fmt.format(cal.time)
            val dayNum = cal.get(Calendar.DAY_OF_MONTH)
            val count = summaryMap[key]?.size ?: 0
            val btn = Button(this).apply {
                text = if (count > 0) "$dayNum\n($count)" else "$dayNum"
                textSize = 11f
                setPadding(2, 4, 2, 4)
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(
                        when {
                            key == selectedCalendarDate -> Color.parseColor("#2563EB")
                            count > 0 -> Color.parseColor("#1E3A5F")
                            else -> Color.parseColor("#0F172A")
                        }
                    )
                }
                setTextColor(Color.WHITE)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = dp(46)
                    height = dp(48)
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
                setOnClickListener {
                    selectedCalendarDate = key
                    renderCurrentTab()
                }
            }
            grid.addView(btn)
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        val hsv = HorizontalScrollView(this).apply { addView(grid) }
        box.addView(hsv)

        val dayOrders = store.getCompletedOrdersByDate(selectedCalendarDate)
        val dayGross = dayOrders.sumOf { it.fare }
        val dayNet = DiffEngine.calcNetIncome(dayOrders)
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBg("#111827", "#1E293B")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(labelText(
                "當日結算抽屜：$selectedCalendarDate（${dayOrders.size} 單）",
                15f, true, "#38BDF8"
            ))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, 0)
                addView(labelText(
                    "當日完成收入：${dayGross.toInt()} 元",
                    13f, false, "#CBD5E1"
                ))
                addView(labelText(
                    "當日淨額：${dayNet.toInt()} 元",
                    13f, false, if (dayNet < 0) "#EF4444" else "#CBD5E1"
                ))
            })
        })
        dayOrders.forEachIndexed { index, o ->
            val completedAt = o.deliveredAtMs.takeIf { it > 0L } ?: o.createdAtMs
            val completedDate = SimpleDateFormat("yyyy/MM/dd", Locale.TAIWAN).format(Date(completedAt))
            val paymentText = if (o.cashCollected <= 0.0) "信用卡" else "現金 ${o.cashCollected.toInt()}"
            val expanded = expandedCompletedOrderId == o.orderId
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = panelBg("#111827", "#334155")
                setPadding(dp(10), dp(9), dp(10), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(labelText("${completedDate}#${dayOrders.size - index}｜${o.storeName}", 14f, true, "#E2E8F0"))
                addView(labelText(
                    if (expanded) "訂單：${o.displayOrderId.ifBlank { o.orderId }}\\n資費：${o.fare.toInt()}｜$paymentText\\n公里：${o.distanceKm} km"
                    else "資費 ${o.fare.toInt()}｜$paymentText",
                    12f, false, "#94A3B8"
                ).apply { setPadding(0, dp(5), 0, 0) })
            }
            info.setOnClickListener {
                expandedCompletedOrderId = if (expanded) "" else o.orderId
                renderCurrentTab()
            }
            item.addView(info)
            if (o.screenshotPath.isNotBlank()) {
                val bitmap = runCatching { BitmapFactory.decodeFile(o.screenshotPath) }.getOrNull()
                if (bitmap != null) {
                    val thumbnail = ImageView(this).apply {
                        setImageBitmap(bitmap)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply {
                            marginStart = dp(10)
                        }
                        setOnClickListener {
                            val enlarged = ImageView(this@MainActivity).apply {
                                setImageBitmap(bitmap)
                                adjustViewBounds = true
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                setPadding(dp(8), dp(8), dp(8), dp(8))
                            }
                            AlertDialog.Builder(this@MainActivity)
                                .setView(enlarged)
                                .setPositiveButton("關閉", null)
                                .show()
                        }
                    }
                    item.addView(thumbnail)
                }
            }
            item.addView(actionButton("補加成") {
                pendingBonusOrderId = o.orderId
                bonusScreenshotPickerLauncher.launch("image/*")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(44)
                ).apply { marginStart = dp(8) }
                textSize = 12f
            })
            box.addView(item)
        }
        return box
    }

    private fun buildSettingsPage(): View {
        val box = column()
        val cfg = store.getLawConfig()

        box.addView(
            card(
                "專法資料設定",
                "時薪 ${cfg.minHourlyWage.toInt()}｜基本 ${cfg.basePerOrder.toInt()}｜夾疊倍率 ${cfg.stackedSecondOrderRate}｜紅綠門檻 ${cfg.kmGreenThreshold.toInt()}/km",
                Color.parseColor("#38BDF8")
            )
        )

        box.addView(actionButton("編輯專法參數（時薪／基本／18km）") {
            showEditLawConfigDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(4)
            }
        })

        val guidePath = backupManager.getRestoreGuidePath()
        val noticeLine = if (lastBackupNoticePath.isNotBlank()) "\n最近通知檔案：$lastBackupNoticePath" else ""
        box.addView(
            card(
                "備份與還原路徑指引",
                "備份目錄：$guidePath$noticeLine",
                Color.parseColor("#A855F7")
            )
        )

        val selectedBackupDays = AutoBackupScheduler.getIntervalDays(this)
        val autoBackupOptions = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            listOf(1, 7, 14).forEach { days ->
                addView(RadioButton(this@MainActivity).apply {
                    id = days
                    text = when (days) {
                        1 -> "1 天"
                        7 -> "7 天"
                        else -> "14 天（雙週）"
                    }
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    isChecked = days == selectedBackupDays
                })
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        val autoBackupEnabled = AutoBackupScheduler.isEnabled(this)
        val currentBackupDays = AutoBackupScheduler.getIntervalDays(this)
        val backupDescription = when (currentBackupDays) {
            1 -> "每天自動備份一次"
            7 -> "每 7 天自動備份一次"
            else -> "依照 App 雙週計算日期，每次新週期開始當天自動備份一次"
        }
        box.addView(
            card(
                "定期自動備份",
                if (autoBackupEnabled) {
                    "目前已啟用：$backupDescription"
                } else {
                    "目前未啟用；選擇備份週期後按下方按鈕即可開始"
                },
                Color.parseColor("#22C55E")
            )
        )
        box.addView(autoBackupOptions)
        box.addView(actionButton("儲存間隔並啟用自動備份") {
            val days = autoBackupOptions.checkedRadioButtonId
            if (days !in listOf(1, 7, 14)) {
                Toast.makeText(this, "請選擇 1 天、7 天或 14 天", Toast.LENGTH_LONG).show()
            } else {
                AutoBackupScheduler.enable(this, days)
                val description = when (days) {
                    1 -> "每天"
                    7 -> "每 7 天"
                    else -> "每次雙週週期開始當天"
                }
                Toast.makeText(this, "已啟用：${description}自動備份", Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(4)
            }
        })
        box.addView(actionButton("關閉自動備份") {
            AutoBackupScheduler.disable(this)
            Toast.makeText(this, "已關閉定期自動備份", Toast.LENGTH_SHORT).show()
            renderCurrentTab()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(4)
            }
        })

        box.addView(actionButton("備份全部紀錄與原圖（ZIP）") {
            val res = backupManager.exportAllBackup(store)
            res.onSuccess { file ->
                lastBackupNoticePath = file.absolutePath
                Toast.makeText(this, "備份完成：${file.name}", Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }.onFailure { err ->
                Toast.makeText(this, "備份失敗：${err.message}", Toast.LENGTH_LONG).show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(8)
            }
        })

        box.addView(actionButton("選擇備份 ZIP 檔案還原") {
            restoreZipPickerLauncher.launch(
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(8)
            }
        })

        box.addView(actionButton("合併兩份備份後還原") {
            beginMergeBackupSelection()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(8)
            }
        })
        box.addView(labelText("先選較舊的備份（例如昨天），再選較新的備份（例如今天）；合併後只還原一次。", 12f, false, "#94A3B8"))

        return box
    }

    private fun beginMergeBackupSelection() {
        pendingMergeFirstZip?.delete()
        pendingMergeFirstZip = null
        mergeFirstBackupPickerLauncher.launch(
            arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
        )
    }

    private fun handleFirstMergeBackupUri(uri: Uri) {
        try {
            pendingMergeFirstZip?.delete()
            pendingMergeFirstZip = copySelectedBackupToCache(uri, "merge_first_selected")
            Toast.makeText(this, "第一份備份已選取，請再選第二份（較新的）備份", Toast.LENGTH_LONG).show()
            mergeSecondBackupPickerLauncher.launch(
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
            )
        } catch (err: Exception) {
            pendingMergeFirstZip?.delete()
            pendingMergeFirstZip = null
            Toast.makeText(this, "讀取第一份備份失敗：${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun copySelectedBackupToCache(uri: Uri, prefix: String): File {
        val selectedZip = File(cacheDir, "${prefix}_${System.currentTimeMillis()}.zip")
        try {
            val input = contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("無法讀取選取的 ZIP 檔案")
            input.use { source ->
                selectedZip.outputStream().use { target -> source.copyTo(target) }
            }
            validateRestoreZip(selectedZip)
            return selectedZip
        } catch (err: Exception) {
            selectedZip.delete()
            throw err
        }
    }

    private fun restoreBackupFromUri(uri: Uri) {
        val selectedZip = File(cacheDir, "selected_backup_${System.currentTimeMillis()}.zip")
        try {
            val input = contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("無法讀取選取的 ZIP 檔案")
            input.use { source ->
                selectedZip.outputStream().use { target -> source.copyTo(target) }
            }
            validateRestoreZip(selectedZip)
            restoreBackupFile(selectedZip)
        } catch (err: Exception) {
            Toast.makeText(this, "還原失敗：${err.message}", Toast.LENGTH_LONG).show()
        } finally {
            selectedZip.delete()
        }
    }

    private fun validateRestoreZip(zipFile: File) {
        var hasRestoreRecord = false
        val canonicalRoot = File(cacheDir, "restore_zip_validation").canonicalFile
        val rootPrefix = canonicalRoot.path + File.separator
        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/')
                val segments = entryName.split('/')
                require(
                    !entryName.startsWith("/") &&
                        !Regex("^[A-Za-z]:").containsMatchIn(entryName) &&
                        segments.none { it == ".." }
                ) { "ZIP 含不安全路徑：${entry.name}" }

                val output = File(canonicalRoot, entryName).canonicalFile
                require(output.path == canonicalRoot.path || output.path.startsWith(rootPrefix)) {
                    "ZIP 含不安全路徑：${entry.name}"
                }
                if (!entry.isDirectory && entryName == "backup_data.json") {
                    hasRestoreRecord = true
                }

                val buffer = ByteArray(8192)
                while (zis.read(buffer) != -1) { }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        require(hasRestoreRecord) { "備份 ZIP 缺少 backup_data.json" }
    }

    private fun restoreBackupFile(zipFile: File) {
        backupManager.restoreFromZip(zipFile, store)
            .onSuccess { count ->
                notifyOverlayRefresh()
                Toast.makeText(this, "已還原 $count 筆紀錄", Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }
            .onFailure { err ->
                Toast.makeText(this, "還原失敗：${err.message}", Toast.LENGTH_LONG).show()
            }
    }

    private fun showManualAddOrderDialog() {
        val container = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val storeInput = EditText(this).apply { hint = "店家名稱（含 + 自動歸夾疊單）" }
        val fareInput = EditText(this).apply {
            hint = "訂單資費"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val kmInput = EditText(this).apply {
            hint = "公里數"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        container.addView(storeInput)
        container.addView(fareInput)
        container.addView(kmInput)

        AlertDialog.Builder(this)
            .setTitle("手動補抓／新增訂單")
            .setView(container)
            .setPositiveButton("儲存") { _, _ ->
                val now = System.currentTimeMillis()
                val storeName = storeInput.text.toString().trim()
                val order = DeliveryOrder(
                    orderId = "ORD_$now",
                    groupId = "",
                    isStacked = storeName.contains("+"),
                    storeName = storeName,
                    fare = fareInput.text.toString().toDoubleOrNull() ?: 0.0,
                    distanceKm = kmInput.text.toString().toDoubleOrNull() ?: 0.0,
                    createdAtMs = now,
                )
                store.upsertOrder(order)
                notifyOverlayRefresh()
                renderCurrentTab()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManualCashDialog(order: DeliveryOrder) {
        val input = EditText(this).apply {
            hint = "手動輸入收取現金（不走 OCR）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(if (order.cashCollected > 0.0) order.cashCollected.toInt().toString() else "")
        }
        AlertDialog.Builder(this)
            .setTitle("收取現金 - ${order.displayOrderId.ifBlank { order.orderId }}")
            .setView(input)
            .setPositiveButton("確認") { _, _ ->
                val cash = input.text.toString().toDoubleOrNull() ?: 0.0
                store.updateManualCash(order.orderId, cash)
                renderCurrentTab()
            }
            .setNegativeButton("取消", null)
            .show()
    }


    private fun showEditLawConfigDialog() {
        val current = store.getLawConfig()
        val container = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }

        val wageInput = EditText(this).apply {
            hint = "最低時薪（預設 190）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.minHourlyWage.toInt().toString())
        }
        val baseInput = EditText(this).apply {
            hint = "單筆基本保障（預設 45）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.basePerOrder.toInt().toString())
        }
        val stackInput = EditText(this).apply {
            hint = "夾疊單倍率（預設 0.7）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.stackedSecondOrderRate.toString())
        }
        val kmInput = EditText(this).apply {
            hint = "每公里綠燈門檻（預設 18）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.kmGreenThreshold.toInt().toString())
        }

        container.addView(wageInput)
        container.addView(baseInput)
        container.addView(stackInput)
        container.addView(kmInput)

        AlertDialog.Builder(this)
            .setTitle("修改專法計算參數")
            .setView(container)
            .setPositiveButton("儲存") { _, _ ->
                val updated = LawConfig(
                    minHourlyWage = wageInput.text.toString().toDoubleOrNull() ?: current.minHourlyWage,
                    basePerOrder = baseInput.text.toString().toDoubleOrNull() ?: current.basePerOrder,
                    stackedSecondOrderRate = stackInput.text.toString().toDoubleOrNull() ?: current.stackedSecondOrderRate,
                    kmGreenThreshold = kmInput.text.toString().toDoubleOrNull() ?: current.kmGreenThreshold
                )
                store.saveLawConfig(updated)
                notifyOverlayRefresh()
                renderCurrentTab()
                Toast.makeText(this, "專法參數已更新", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSettleBiweeklyDialog() {
        val now = System.currentTimeMillis()
        val anchorDate = java.time.LocalDate.of(2026, 11, 9)
        val today = java.time.LocalDate.now()
        val daysFromAnchor = java.time.temporal.ChronoUnit.DAYS.between(anchorDate, today)
        val cycleStartDate = anchorDate.plusDays(Math.floorDiv(daysFromAnchor, 14L) * 14L)
        val zone = java.time.ZoneId.systemDefault()
        val periodStartMs = cycleStartDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val periodEndMs = cycleStartDate.plusDays(14).atStartOfDay(zone).toInstant().toEpochMilli()
        val allDone = store.getAllOrders().filter { it.isCompleted }
        val periodOrders = allDone.filter {
            val deliveredAt = it.deliveredAtMs.takeIf { value -> value > 0L } ?: it.createdAtMs
            deliveredAt >= periodStartMs && deliveredAt < periodEndMs
        }
        val config = store.getLawConfig()
        val appLawAmount = periodOrders.sumOf { order ->
            val groupCount = periodOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, config, now, groupCount)
        }
        val totalFare = allDone.sumOf { it.fare }
        val labelInput = EditText(this).apply {
            hint = "期別名稱（例如：2026/12 上半月）"
            setText(SimpleDateFormat("yyyy/MM", Locale.TAIWAN).format(Date()) + " 雙週期")
        }
        val uePaidInput = EditText(this).apply {
            hint = "輸入 Uber Eats 實際給付金額"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val appAmountView = TextView(this).apply {
            text = "APP 應得金額：$" + appLawAmount.toInt()
            textSize = 15f
            setTextColor(Color.parseColor("#F8FAFC"))
            background = panelBg("#111827", "#334155")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val compareView = TextView(this).apply {
            text = "金額誤差：請輸入 UE 實際給付金額"
            textSize = 15f
            setTextColor(Color.parseColor("#F59E0B"))
            background = panelBg("#111827", "#334155")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        uePaidInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val ueAmount = s?.toString()?.toDoubleOrNull()
                if (ueAmount == null) {
                    compareView.text = "金額誤差：請輸入 UE 實際給付金額"
                    compareView.setTextColor(Color.parseColor("#F59E0B"))
                } else {
                    val difference = ueAmount - appLawAmount
                    compareView.text = when {
                        kotlin.math.abs(difference) < 0.5 -> "核對結果：帳目相符"
                        difference > 0 -> "核對結果：UE 多給 $" + difference.toInt()
                        else -> "核對結果：UE 少給 $" + kotlin.math.abs(difference).toInt()
                    }
                    compareView.setTextColor(
                        if (kotlin.math.abs(difference) < 0.5) Color.parseColor("#10B981")
                        else Color.parseColor("#F59E0B")
                    )
                }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        val container = column().apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(labelInput)
            addView(labelText("本期專法補貼核對", 14f, true, "#E2E8F0"))
            addView(appAmountView)
            addView(uePaidInput)
            addView(compareView)
        }

        AlertDialog.Builder(this)
            .setTitle("結算本期雙週專法")
            .setView(container)
            .setPositiveButton("確認結算") { _, _ ->
                val uePaidAmount = uePaidInput.text.toString().toDoubleOrNull()
                val period = BiweeklyPeriod(
                    periodId = "PER_$now",
                    label = labelInput.text.toString().trim().ifBlank { "雙週期_$now" },
                    startMs = periodStartMs,
                    endMs = periodEndMs,
                    orderCount = allDone.size,
                    totalFare = totalFare,
                    onlineHours = 0.0,
                    lawDiffAmount = appLawAmount,
                    isSettled = true,
                    uePaidAmount = uePaidAmount
                )
                store.upsertBiweeklyPeriod(period)
                renderCurrentTab()
                Toast.makeText(this, "已轉入已結算（自動保留最新 4 期）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun card(title: String, subtitle: String, accentColor: Int): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBg("#111827", "#1E293B")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(8)
            layoutParams = lp
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
            })
            addView(TextView(this@MainActivity).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(4), 0, 0)
            })
        }

    private fun labelText(text: String, sizeSp: Float, bold: Boolean, hex: String) = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor(hex))
    }

    private fun actionButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(10), dp(8), dp(10))
        minHeight = dp(48)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor("#1D4ED8"))
        }
        setOnClickListener { onClick() }
    }

    private fun panelBg(fillHex: String, strokeHex: String) = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN).format(Date())

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}