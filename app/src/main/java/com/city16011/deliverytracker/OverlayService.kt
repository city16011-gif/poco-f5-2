package com.city16011.deliverytracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.util.Locale

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var store: OrderStore

    private var overlayRoot: View? = null
    private var orderCountView: TextView? = null
    private var timerView: TextView? = null
    private var diffBadgeView: TextView? = null

    private var isAddedToWindow = false
    private var lastRenderedSignature = ""
    private var shiftStartMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            refreshChannelTwoDiff()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        store = OrderStore(applicationContext)
        shiftStartMs = System.currentTimeMillis()
        startForeground(CHANNEL_ID_INT, buildForegroundNotification())
        // 1 號道：生命週期喚醒
        ensureOverlayAttached()
        handler.post(tickRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH -> {
                ensureOverlayAttached()
                lastRenderedSignature = ""
                refreshChannelTwoDiff()
            }
            ACTION_STOP -> {
                detachOverlaySafely()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                ensureOverlayAttached()
                refreshChannelTwoDiff()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        detachOverlaySafely()
        super.onDestroy()
    }

    /** 1 號道：雙重防重複 addView，送達或切頁不隱藏 */
    private fun ensureOverlayAttached() {
        if (!Settings.canDrawOverlays(this)) return
        if (overlayRoot != null && (isAddedToWindow || overlayRoot?.isAttachedToWindow == true)) {
            overlayRoot?.visibility = View.VISIBLE
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumWidth = dp(210)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumWidth = dp(140)
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(48))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#121826"))
                setStroke(dp(2), Color.parseColor("#38BDF8"))
            }
        }

        val countTv = TextView(this).apply {
            text = "0單"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val timeTv = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
            gravity = Gravity.CENTER
        }

        bubble.addView(countTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bubble.addView(timeTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val badgeTv = TextView(this).apply {
            text = "0"
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minimumWidth = dp(32)
            setPadding(dp(10), dp(2), dp(10), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#2563EB"))
            }
        }

        val badgeParams = LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        }

        container.addView(bubble)
        container.addView(badgeTv, badgeParams)

        val layoutParams = WindowManager.LayoutParams(
            dp(218),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (resources.displayMetrics.widthPixels - dp(230)).coerceAtLeast(dp(8))
            y = dp(110)
        }

        attachDragAndClick(container, layoutParams)

        runCatching {
            windowManager.addView(container, layoutParams)
            overlayRoot = container
            orderCountView = countTv
            timerView = timeTv
            diffBadgeView = badgeTv
            isAddedToWindow = true
        }
    }

    private fun attachDragAndClick(view: View, params: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) {
                        moved = true
                    }
                    val screenWidth = resources.displayMetrics.widthPixels
                    val screenHeight = resources.displayMetrics.heightPixels
                    val maxX = (screenWidth - params.width).coerceAtLeast(0)
                    val maxY = (screenHeight - dp(72) - params.height).coerceAtLeast(0)
                    params.x = (startX + dx).coerceIn(0, maxX)
                    params.y = (startY + dy).coerceIn(0, maxY)
                    if (isAddedToWindow) {
                        runCatching { windowManager.updateViewLayout(view, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val openIntent = Intent(this, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        startActivity(openIntent)
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** 2 號道：增量更新；接單數、計時與 1–4 碼凸形差額徽章不變時跳過重繪 */
    private fun refreshChannelTwoDiff() {
        if (!isAddedToWindow || overlayRoot == null) return
        val activeCount = store.getActiveOrderCount()
        val elapsedSec = ((System.currentTimeMillis() - shiftStartMs) / 1000L).coerceAtLeast(0L)
        val mm = (elapsedSec / 60L) % 60L
        val ss = elapsedSec % 60L
        val timerText = String.format(Locale.TAIWAN, "%02d:%02d", mm, ss)
        val badgeValue = DiffEngine.calcTotalLawDiffBadge(store)
        val badgeText = badgeValue.toString()

        val signature = "$activeCount|$timerText|$badgeText"
        if (signature == lastRenderedSignature) return
        lastRenderedSignature = signature

        orderCountView?.text = "${activeCount}單"
        timerView?.text = timerText
        diffBadgeView?.apply {
            text = badgeText
            minimumWidth = when (badgeText.length) {
                1, 2 -> dp(32)
                3 -> dp(42)
                else -> dp(52)
            }
        }
    }

    private fun detachOverlaySafely() {
        val target = overlayRoot ?: return
        isAddedToWindow = false
        runCatching {
            if (target.isAttachedToWindow) {
                windowManager.removeView(target)
            }
        }
        overlayRoot = null
        orderCountView = null
        timerView = null
        diffBadgeView = null
    }

    private fun buildForegroundNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID_FG,
                "外送懸浮球服務",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID_FG)
            .setContentTitle("外送助手懸浮球運作中")
            .setContentText("維持單線零鎖與 1/2 號道即時同步")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_REFRESH = "com.city16011.deliverytracker.action.REFRESH_OVERLAY"
        const val ACTION_STOP = "com.city16011.deliverytracker.action.STOP_OVERLAY"
        private const val CHANNEL_ID_FG = "overlay_fg_channel"
        private const val CHANNEL_ID_INT = 1001
    }
}
