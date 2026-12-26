package com.city16011.deliverytracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentUris
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import java.util.ArrayDeque

/**
 * 監聽 MediaStore 新增的截圖，將新圖片交給既有 ScreenshotOcrParser。
 * 不使用 MediaProjection，也不依附 OverlayService 的 ticker / refresh。
 */
class AutoScreenshotOcrService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val seenIds = HashSet<Long>()
    private val pendingUris = ArrayDeque<Triple<Long, Uri, Long>>()
    private var processing = false
    private var imageObserver: ContentObserver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (imageObserver == null) {
            seedExistingScreenshots()
            registerScreenshotObserver()
        }
        return START_STICKY
    }

    private fun seedExistingScreenshots() {
        queryRecentScreenshots().forEach { seenIds.add(it.first) }
    }

    private fun registerScreenshotObserver() {
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                handler.post(scanRunnable)
            }
        }
        imageObserver = observer
        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            observer
        )
    }

    private val scanRunnable = Runnable {
        val newItems = queryRecentScreenshots()
            .filter { seenIds.add(it.first) }
            .sortedBy { it.first }
            .map { Triple(it.first, it.second, System.currentTimeMillis()) }
        newItems.forEach { item ->
            pendingUris.addLast(item)
        }
        processNextScreenshot()
    }

    private fun queryRecentScreenshots(): List<Pair<Long, Uri>> {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val columns = mutableListOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            columns.add(MediaStore.Images.Media.RELATIVE_PATH)
            columns.add(MediaStore.Images.Media.IS_PENDING)
        }

        val results = ArrayList<Pair<Long, Uri>>()
        runCatching {
            contentResolver.query(
                collection,
                columns.toTypedArray(),
                null,
                null,
                MediaStore.Images.Media.DATE_ADDED + " DESC"
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathIndex = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                val pendingIndex = cursor.getColumnIndex(MediaStore.Images.Media.IS_PENDING)
                var checked = 0
                while (cursor.moveToNext() && checked < MAX_SCAN_ROWS) {
                    checked++
                    if (pendingIndex >= 0 && cursor.getInt(pendingIndex) != 0) continue
                    val name = cursor.getString(nameIndex).orEmpty()
                    val path = if (pathIndex >= 0) cursor.getString(pathIndex).orEmpty() else ""
                    val isScreenshot = name.contains("Screenshot", true) ||
                        name.contains("截圖") ||
                        path.contains("Screenshots", true) ||
                        path.contains("截圖")
                    if (!isScreenshot) continue
                    val id = cursor.getLong(idIndex)
                    results.add(id to ContentUris.withAppendedId(collection, id))
                }
            }
        }.onFailure { Log.w(TAG, "讀取相簿截圖清單失敗", it) }
        return results
    }

    private fun processNextScreenshot() {
        if (processing || pendingUris.isEmpty()) return
        val (_, uri, screenshotDetectedAtMs) = pendingUris.removeFirst()
        processing = true
        ScreenshotOcrParser.parseAndUpsertFromUri(
            this,
            uri,
            OrderStore(applicationContext),
            forceNewOrder = true,
            orderCreatedAtMs = screenshotDetectedAtMs,
            onComplete = { result ->
                processing = false
                val refresh = Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_REFRESH
                }
                ContextCompat.startForegroundService(this, refresh)
                if (result.isFailure) {
                    Log.d(TAG, "新截圖略過：${result.exceptionOrNull()?.message.orEmpty()}")
                }
                processNextScreenshot()
            },
            onOrderDetected = { preview ->
                val previewIntent = Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_OCR_PREVIEW
                    putExtra(OverlayService.EXTRA_OCR_PREVIEW_STACKED, preview.isStacked)
                }
                ContextCompat.startForegroundService(this, previewIntent)
            }
        )
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "相簿新截圖監聽",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("外送專法助手正在監聽新截圖")
            .setContentText("相簿新增截圖後會自動進行 Uber 訂單辨識")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        imageObserver?.let { contentResolver.unregisterContentObserver(it) }
        imageObserver = null
        handler.removeCallbacksAndMessages(null)
        pendingUris.clear()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AutoScreenshotOcr"
        private const val CHANNEL_ID = "gallery_screenshot_ocr"
        private const val NOTIFICATION_ID = 1002
        private const val MAX_SCAN_ROWS = 80
    }
}
