package com.city16011.deliverytracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.BitmapFactory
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
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.Locale
import kotlin.math.abs

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var store: OrderStore
    private var root: LinearLayout? = null
    private var countView: TextView? = null
    private var shiftTimerView: TextView? = null
    private var diffView: TextView? = null
    private var panel: LinearLayout? = null
    private var attached = false
    private var panelExpanded = true
    private var shiftStartMs = 0L
    private var lastSignature = ""
    private val timerViews = LinkedHashMap<String, TextView>()
    private val expandedImages = HashSet<String>()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateLiveValues()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        store = OrderStore(applicationContext)
        shiftStartMs = System.currentTimeMillis()
        startForeground(NOTIFICATION_ID, notification())
        ensureAttached()
        refreshOverlay(true)
        handler.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                detachSafely()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> refreshOverlay(true)
            else -> {
                ensureAttached()
                refreshOverlay(true)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        detachSafely()
        super.onDestroy()
    }

    private fun ensureAttached() {
        if (!Settings.canDrawOverlays(this)) return
        val old = root
        if (old != null && (attached || old.isAttachedToWindow)) {
            old.visibility = View.VISIBLE
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = dp(68)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = shape("#121826", "#38BDF8", 24, 2)
            elevation = dp(6).toFloat()
        }
        val count = makeText("0單", 14f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
        val timer = makeText("00:00", 11f, Color.LTGRAY).apply { gravity = Gravity.CENTER }
        bubble.addView(count)
        bubble.addView(timer)
        val badge = makeText("0", 12f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            minimumWidth = dp(36)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            background = shape("#2563EB", "#2563EB", 16, 0)
        }
        val cards = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = shape("#E6121826", "#64748B", 12, 1)
            visibility = if (panelExpanded) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(300), -2).apply { topMargin = dp(6) }
        }
        container.addView(bubble)
        container.addView(badge, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = -dp(2)
        })
        container.addView(cards)

        val params = WindowManager.LayoutParams(
            -2, -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(150)
        }
        attachBubbleTouch(bubble, params, container)
        runCatching {
            wm.addView(container, params)
            root = container
            countView = count
            shiftTimerView = timer
            diffView = badge
            panel = cards
            attached = true
        }.onFailure {
            root = null
            attached = false
        }
    }

    private fun attachBubbleTouch(target: View, params: WindowManager.LayoutParams, container: View) {
        var downX = 0f
        var downY = 0f
        var originX = 0
        var originY = 0
        var moved = false
        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    originX = params.x
                    originY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    params.x = (originX + dx).coerceAtLeast(0)
                    params.y = (originY + dy).coerceAtLeast(0)
                    if (attached) runCatching { wm.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        panelExpanded = !panelExpanded
                        panel?.visibility = if (panelExpanded) View.VISIBLE else View.GONE
                        if (panelExpanded) refreshOverlay(true)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun refreshOverlay(force: Boolean = false) {
        if (!Settings.canDrawOverlays(this)) return
        ensureAttached()
        if (!attached) return
        val active = store.getActiveOrders()
        val signature = active.joinToString("|") {
            it.orderId + ":" + it.groupId + ":" + it.displayOrderId + ":" + it.storeName +
                ":" + it.fare + ":" + it.distanceKm + ":" + it.screenshotPath +
                ":" + it.isStacked + ":" + it.pickedUpAtMs
        } + ":" + store.settledLawDiffTotal + ":" + store.getLawConfig()
        updateLiveValues()
        if (!force && signature == lastSignature) return
        lastSignature = signature
        renderCards(active)
    }

    private fun renderCards(active: List<DeliveryOrder>) {
        val target = panel ?: return
        target.removeAllViews()
        timerViews.clear()
        if (active.isEmpty()) {
            target.addView(makeText("目前沒有進行中的訂單", 13f, Color.WHITE))
            return
        }
        active.groupBy { it.groupId.ifBlank { it.orderId } }.values.forEach { group ->
            if (group.size > 1 || group.any { it.isStacked }) {
                val heading = makeText("夾疊單", 13f, Color.WHITE, true)
                heading.setPadding(dp(3), dp(5), dp(3), dp(5))
                target.addView(heading)
            }
            group.forEachIndexed { index, order -> target.addView(buildOrderCard(order, index)) }
        }
    }

    private fun buildOrderCard(order: DeliveryOrder, index: Int): View {
        val borders = intArrayOf(Color.parseColor("#38BDF8"), Color.parseColor("#F59E0B"), Color.parseColor("#A78BFA"))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(Color.parseColor("#F01B2638"))
                setStroke(dp(2), borders[index.coerceIn(0, 2)])
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        info.addView(makeText(order.displayOrderId.ifBlank { order.orderId }, 13f, Color.WHITE, true))
        if (order.storeName.isNotBlank()) info.addView(makeText(order.storeName, 11f, Color.LTGRAY))
        info.addView(makeText("金額  $" + money(order.fare), 18f, Color.WHITE, true))
        info.addView(makeText("公里  " + money(order.distanceKm) + " km", 13f,
            if (order.distanceKm > 0.0) Color.WHITE else Color.parseColor("#F59E0B")))
        val threshold = store.getLawConfig().kmGreenThreshold
        val rate = DiffEngine.calcRatePerKm(order)
        val rateColor = when {
            order.distanceKm <= 0.0 -> Color.parseColor("#F59E0B")
            rate < threshold -> Color.parseColor("#F87171")
            rate > threshold -> Color.parseColor("#60A5FA")
            else -> Color.WHITE
        }
        info.addView(makeText("每公里  $" + String.format(Locale.TAIWAN, "%.1f", rate), 13f, rateColor))
        val diff = DiffEngine.calcOrderLawDiff(order, store.getLawConfig()).toInt()
        info.addView(makeText("專法差額  $" + diff, 11f, Color.parseColor("#FBBF24")))
        info.addView(makeText(if (order.pickedUpAtMs > 0L) "已取餐" else "待取餐", 11f,
            if (order.pickedUpAtMs > 0L) Color.parseColor("#FBBF24") else Color.LTGRAY))
        val orderTimer = makeText(formatElapsed(order.timerStartedAtMs), 11f, Color.parseColor("#93C5FD"))
        timerViews[order.orderId] = orderTimer
        info.addView(orderTimer)
        row.addView(info)

        if (order.screenshotPath.isNotBlank() && File(order.screenshotPath).isFile) {
            val expanded = expandedImages.contains(order.orderId)
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(
                    dp(if (expanded) 190 else 76),
                    dp(if (expanded) 220 else 92)
                ).apply { marginStart = dp(8) }
                val options = BitmapFactory.Options().apply { inSampleSize = if (expanded) 1 else 2 }
                setImageBitmap(BitmapFactory.decodeFile(order.screenshotPath, options))
                contentDescription = "點擊圖片放大，再點一次縮小"
                setOnClickListener {
                    val enlarge = !expandedImages.contains(order.orderId)
                    if (enlarge) expandedImages.add(order.orderId) else expandedImages.remove(order.orderId)
                    val lp = layoutParams as LinearLayout.LayoutParams
                    lp.width = dp(if (enlarge) 190 else 76)
                    lp.height = dp(if (enlarge) 220 else 92)
                    layoutParams = lp
                }
            }
            row.addView(image)
        }
        card.addView(row)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(5), 0, 0)
        }
        if (order.pickedUpAtMs <= 0L) {
            actions.addView(actionButton("待取餐", "#B45309") {
                store.markPickedUp(order.orderId)
                refreshOverlay(true)
            })
        }
        actions.addView(actionButton("送達", "#2563EB") {
            store.markDelivered(order.orderId)
            refreshOverlay(true)
        })
        actions.addView(actionButton("取消", "#B91C1C") {
            store.cancelOrder(order.orderId)
            refreshOverlay(true)
        })
        card.addView(actions)
        return card
    }

    private fun updateLiveValues() {
        if (!attached) return
        val active = store.getActiveOrders()
        countView?.text = active.size.toString() + "單"
        val seconds = ((System.currentTimeMillis() - shiftStartMs) / 1000L).coerceAtLeast(0L)
        shiftTimerView?.text = formatClock(seconds)
        val diff = DiffEngine.calcTotalLawDiffBadge(store)
        diffView?.apply {
            text = diff.toString()
            minimumWidth = dp(when (diff.toString().length) { 1, 2 -> 36; 3 -> 46; else -> 58 })
        }
        val now = System.currentTimeMillis()
        timerViews.forEach { entry ->
            val order = active.firstOrNull { it.orderId == entry.key }
            if (order != null) entry.value.text = formatElapsed(order.timerStartedAtMs, now)
        }
    }

    private fun actionButton(label: String, color: String, action: () -> Unit) =
        Button(this).apply {
            text = label
            textSize = 10f
            isAllCaps = false
            setTextColor(Color.WHITE)
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(5), 0, dp(5), 0)
            background = shape(color, color, 7, 0)
            layoutParams = LinearLayout.LayoutParams(-2, dp(32)).apply { marginStart = dp(4) }
            setOnClickListener { action() }
        }

    private fun makeText(value: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(1), 0, dp(1))
        }

    private fun shape(fill: String, stroke: String, radius: Int, strokeWidth: Int) =
        GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(Color.parseColor(fill))
            if (strokeWidth > 0) setStroke(dp(strokeWidth), Color.parseColor(stroke))
        }

    private fun money(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString()
        else String.format(Locale.TAIWAN, "%.1f", value)

    private fun formatClock(seconds: Long): String {
        val h = seconds / 3600L
        val m = (seconds / 60L) % 60L
        val s = seconds % 60L
        return if (h > 0L) String.format(Locale.TAIWAN, "%02d:%02d:%02d", h, m, s)
        else String.format(Locale.TAIWAN, "%02d:%02d", m, s)
    }

    private fun formatElapsed(startMs: Long, nowMs: Long = System.currentTimeMillis()) =
        formatClock(((nowMs - startMs) / 1000L).coerceAtLeast(0L))

    private fun detachSafely() {
        val target = root ?: return
        attached = false
        runCatching { if (target.isAttachedToWindow) wm.removeView(target) }
        root = null
        countView = null
        shiftTimerView = null
        diffView = null
        panel = null
        timerViews.clear()
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "外送懸浮球服務", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("外送專法助手運作中")
            .setContentText("原生懸浮球與訂單小卡同步顯示")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_REFRESH = "com.city16011.deliverytracker.action.REFRESH_OVERLAY"
        const val ACTION_STOP = "com.city16011.deliverytracker.action.STOP_OVERLAY"
        private const val CHANNEL_ID = "overlay_fg_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
