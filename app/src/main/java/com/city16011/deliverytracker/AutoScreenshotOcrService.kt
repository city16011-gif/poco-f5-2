package com.city16011.deliverytracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream

/**
 * 獨立自動截圖入口。只在 Uber Driver 位於前景時，把畫面交給 ScreenshotOcrParser；
 * 本服務不依附 OverlayService 的 ticker 或 refreshOverlay。
 */
class AutoScreenshotOcrService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var store: OrderStore? = null
    private var processing = false
    private var lastCaptureAtMs = 0L
    private var lastFrameSignature = 0
    private var lastUsageEventTime = 0L
    private var foregroundPackage = ""

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSelf()
        }
    }

    private val imageListener = ImageReader.OnImageAvailableListener { reader ->
        val now = System.currentTimeMillis()
        if (now - lastCaptureAtMs < CAPTURE_INTERVAL_MS || processing) {
            reader.acquireLatestImage()?.close()
            return@OnImageAvailableListener
        }
        if (!isUberDriverForeground(now)) {
            reader.acquireLatestImage()?.close()
            return@OnImageAvailableListener
        }

        val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
        lastCaptureAtMs = now
        processCapturedImage(image)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultData == null || resultCode == 0) {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsMediaProjectionForeground()
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = runCatching { manager.getMediaProjection(resultCode, resultData) }.getOrNull()
        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        store = OrderStore(applicationContext)
        startCapture()
        return START_NOT_STICKY
    }

    private fun startCapture() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener(imageListener, handler)

        val mediaProjection = projection ?: return
        mediaProjection.registerCallback(projectionCallback, handler)
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "DeliveryAutoScreenshot",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun isUberDriverForeground(now: Long): Boolean {
        val usage = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
        val from = if (lastUsageEventTime > 0L) lastUsageEventTime + 1L else now - 60_000L
        val events = runCatching { usage.queryEvents(from, now) }.getOrNull() ?: return false
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            lastUsageEventTime = maxOf(lastUsageEventTime, event.timeStamp)
            val packageName = event.packageName.orEmpty()
            val resumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                @Suppress("DEPRECATION")
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            val paused = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                event.eventType == UsageEvents.Event.ACTIVITY_PAUSED
            } else {
                @Suppress("DEPRECATION")
                event.eventType == UsageEvents.Event.MOVE_TO_BACKGROUND
            }
            if (resumed) foregroundPackage = packageName
            if (paused && foregroundPackage == packageName) foregroundPackage = ""
        }
        return foregroundPackage == UBER_DRIVER_PACKAGE
    }

    private fun processCapturedImage(image: Image) {
        var bitmap: Bitmap? = null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val paddedWidth = image.width + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)
            bitmap = if (paddedWidth == image.width) padded else {
                Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
            }
        } catch (_: Exception) {
            processing = false
        } finally {
            image.close()
        }

        val captured = bitmap ?: return
        val signature = frameSignature(captured)
        if (signature == lastFrameSignature) {
            captured.recycle()
            return
        }
        lastFrameSignature = signature

        val file = File(cacheDir, "auto_uber_capture.jpg")
        val saved = runCatching {
            FileOutputStream(file).use { output ->
                if (!captured.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
                    throw IllegalStateException("截圖儲存失敗")
                }
            }
            true
        }.getOrDefault(false)
        captured.recycle()
        if (!saved) return

        processing = true
        val currentStore = store ?: run {
            processing = false
            file.delete()
            return
        }
        ScreenshotOcrParser.parseAndUpsertFromUri(
            this,
            Uri.fromFile(file),
            currentStore
        ) { result ->
            processing = false
            file.delete()
            if (result.isSuccess) {
                val refresh = Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_REFRESH
                }
                ContextCompat.startForegroundService(this, refresh)
            }
        }
    }

    private fun frameSignature(bitmap: Bitmap): Int {
        var hash = 17
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        var y = stepY
        while (y < bitmap.height) {
            var x = stepX
            while (x < bitmap.width) {
                hash = hash * 31 + bitmap.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    private fun startAsMediaProjectionForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "自動截圖辨識",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("外送專法助手自動辨識中")
            .setContentText("只在 Uber Driver 前景時檢查訂單卡")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.release()
        imageReader?.close()
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "auto_ocr_result_code"
        const val EXTRA_RESULT_DATA = "auto_ocr_result_data"
        private const val UBER_DRIVER_PACKAGE = "com.ubercab.driver"
        private const val CAPTURE_INTERVAL_MS = 2_500L
        private const val CHANNEL_ID = "auto_screenshot_ocr"
        private const val NOTIFICATION_ID = 1002
    }
}
