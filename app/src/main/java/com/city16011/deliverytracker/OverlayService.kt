package com.city16011.deliverytracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.Locale
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var store: OrderStore

    private var root: LinearLayout? = null
    private var bubble: LinearLayout? = null
    private var bubbleCount: TextView? = null
    private var panelHeader: LinearLayout? = null
    private var panelBadge: TextView? = null
    private var scroll: ScrollView? = null
    private var content: LinearLayout? = null
    private val previewBitmaps = ArrayList<Bitmap>()
    private var windowParams: WindowManager.LayoutParams? = null
    private var imagePopup: ImageView? = null

    private var attached = false
    private var expanded = false
    private var lastSignature = ""

    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var dragMoved = false
    private var ballDownX = 0f
    private var ballDownY = 0f
    private var ballStartX = 0
    private var ballStartY = 0
    private var ballMoved = false

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            updateTimers()
            updateBallValues()
            refreshOverlay()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        store = OrderStore(applicationContext)
        startForeground(NOTIFICATION_ID, buildNotification())
        ensureOverlay()
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                detachSafely()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                ensureOverlay()
                lastSignature = ""
                refreshOverlay()
            }
            else -> {
                ensureOverlay()
                refreshOverlay()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        handler.removeCallbacks(tick)
        detachSafely()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        detachSafely()
        super.onDestroy()
    }

    private fun ensureOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        if (root != null && (attached || root?.isAttachedToWindow == true)) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.START
            setPadding(0, 0, 0, 0)
            elevation = dp(12).toFloat()
        }

        val ball = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(5), 0, dp(5), 0)
            background = rounded(Color.rgb(47, 128, 237), Color.argb(71, 255, 255, 255), 999)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(64))
        }
        val count = TextView(this).apply {
            text = "0"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        ball.addView(count, LinearLayout.LayoutParams(-1, -2))
        ball.setOnTouchListener(createBallTouchListener())
        container.addView(ball)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(8), dp(7))
            background = rounded(Color.rgb(25, 35, 52), Color.rgb(59, 82, 117), 12)
        }
        val panelTitle = TextView(this).apply {
            text = "進行中訂單"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(panelTitle, LinearLayout.LayoutParams(0, -2, 1f))
        val stackBadge = makeBadge("夾疊", Color.rgb(146, 64, 14))
        header.addView(stackBadge)
        val collapse = makeButton("收合", Color.rgb(55, 65, 81))
        header.addView(collapse, LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        collapse.setOnClickListener { setExpanded(false) }
        header.setOnTouchListener(createPanelDragListener())
        container.addView(header, LinearLayout.LayoutParams(dp(328), -2))
        header.visibility = View.GONE

        val scrollView = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHeight = (resources.displayMetrics.heightPixels - dp(150)).coerceAtLeast(dp(180))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, 0, 0, 0)
        }
        val cards = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(3), dp(8), dp(10))
        }
        scrollView.addView(cards)
        container.addView(scrollView, LinearLayout.LayoutParams(dp(328), -2))
        scrollView.visibility = View.GONE

        val params = WindowManager.LayoutParams(
            dp(66), dp(64),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (resources.displayMetrics.widthPixels - dp(78)).coerceAtLeast(0)
            y = dp(180)
        }

        runCatching {
            windowManager.addView(container, params)
            root = container
            bubble = ball
            bubbleCount = count
            panelHeader = header
            panelBadge = stackBadge
            scroll = scrollView
            content = cards
            windowParams = params
            attached = true
            updateBallValues()
            refreshOverlay()
        }.onFailure {
            root = null
            attached = false
        }
    }

    private fun createBallTouchListener() = View.OnTouchListener { _, event ->
        val params = windowParams ?: return@OnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ballDownX = event.rawX
                ballDownY = event.rawY
                ballStartX = params.x
                ballStartY = params.y
                ballMoved = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - ballDownX).toInt()
                val dy = (event.rawY - ballDownY).toInt()
                if (abs(dx) > dp(7) || abs(dy) > dp(7)) ballMoved = true
                if (ballMoved) moveOverlay(ballStartX + dx, ballStartY + dy)
                true
            }
            MotionEvent.ACTION_UP -> {
                if (!ballMoved) setExpanded(!expanded)
                true
            }
            MotionEvent.ACTION_CANCEL -> true
            else -> false
        }
    }

    private fun createPanelDragListener() = View.OnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val params = windowParams ?: return@OnTouchListener false
                dragDownX = event.rawX
                dragDownY = event.rawY
                dragStartX = params.x
                dragStartY = params.y
                dragMoved = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - dragDownX).toInt()
                val dy = (event.rawY - dragDownY).toInt()
                if (abs(dx) > dp(7) || abs(dy) > dp(7)) dragMoved = true
                if (dragMoved) moveOverlay(dragStartX + dx, dragStartY + dy)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
            else -> false
        }
    }

    private fun moveOverlay(x: Int, y: Int) {
        val params = windowParams ?: return
        val target = root ?: return
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val width = if (expanded) dp(328) else dp(66)
        val height = target.height.takeIf { it > 0 } ?: if (expanded) dp(420) else dp(64)
        val bottomSafe = dp(104)
        params.x = x.coerceIn(0, (screenWidth - width).coerceAtLeast(0))
        params.y = y.coerceIn(dp(24), (screenHeight - height - bottomSafe).coerceAtLeast(dp(24)))
        if (attached) runCatching { windowManager.updateViewLayout(target, params) }
    }

    private fun setExpanded(value: Boolean) {
        if (!attached || expanded == value) return
        expanded = value
        if (!expanded) {
            dismissImagePopup()
            releasePreviewBitmaps()
        }
        val ball = bubble ?: return
        val header = panelHeader ?: return
        val scrollView = scroll ?: return
        ball.visibility = if (expanded) View.GONE else View.VISIBLE
        header.visibility = if (expanded) View.VISIBLE else View.GONE
        scrollView.visibility = if (expanded) View.VISIBLE else View.GONE
        val params = windowParams ?: return
        params.width = if (expanded) dp(328) else dp(66)
        params.height = if (expanded) WindowManager.LayoutParams.WRAP_CONTENT else dp(64)
        root?.setBackground(if (expanded) rounded(Color.rgb(19, 27, 41), Color.rgb(59, 82, 117), 12) else null)
        root?.setPadding(if (expanded) dp(1) else 0, if (expanded) dp(1) else 0,
            if (expanded) dp(1) else 0, if (expanded) dp(1) else 0)
        runCatching { windowManager.updateViewLayout(root, params) }
        root?.post { moveOverlay(params.x, params.y) }
        lastSignature = ""
        refreshOverlay()
    }

    private fun refreshOverlay() {
        if (!attached) return
        val orders = store.getActiveOrders()
        val allOrders = store.getAllOrders()
        val groups = orders.groupBy {
            if (it.isStacked || orders.count { order -> order.groupId == it.groupId } > 1) it.groupId else it.orderId
        }
        val hasStack = groups.values.any { it.size > 1 || it.any(DeliveryOrder::isStacked) }
        panelBadge?.visibility = if (hasStack) View.VISIBLE else View.GONE
        updateBallValues()

        val signature = orders.joinToString("|") {
            "${it.orderId},${it.displayOrderId},${it.groupId},${it.storeName},${it.fare},${it.distanceKm},${it.cashCollected},${it.pickedUpAtMs},${it.deliveredAtMs},${it.createdAtMs},${it.timerStartedAtMs},${it.isStacked},${it.isCompleted},${it.isCancelled},${it.screenshotPath}"
        } + "|" + store.getLawConfig() + "|" + expanded
        if (signature == lastSignature) return
        lastSignature = signature

        val cards = content ?: return
        dismissImagePopup()
        releasePreviewBitmaps()
        cards.removeAllViews()
        if (orders.isEmpty()) {
            cards.addView(TextView(this).apply {
                text = "目前沒有進行中的訂單"
                setTextColor(Color.LTGRAY)
                textSize = 12f
                setPadding(dp(8), dp(14), dp(8), dp(14))
            })
            return
        }

        groups.values.forEachIndexed { groupIndex, group ->
            val groupOrderCount = allOrders.count {
                if (group.first().groupId.isBlank()) it.orderId == group.first().orderId
                else it.groupId == group.first().groupId
            }
            val stacked = group.size > 1 || group.any { it.isStacked }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), dp(8), dp(9), dp(8))
                background = rounded(Color.rgb(35, 46, 64), when (groupIndex % 3) {
                    0 -> Color.rgb(59, 130, 246)
                    1 -> Color.rgb(22, 163, 74)
                    else -> Color.rgb(217, 119, 6)
                }, 9)
            }
            cards.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })

            if (stacked) {
                card.addView(TextView(this).apply {
                    text = "夾疊單 · ${group.size}單"
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                })
            }

            group.forEachIndexed { orderIndex, order ->
                if (stacked) {
                    card.addView(TextView(this).apply {
                        text = "子單 ${orderIndex + 1} · ${order.displayOrderId.ifBlank { order.orderId }}"
                        setTextColor(Color.LTGRAY)
                        textSize = 12f
                        setPadding(0, dp(6), 0, 0)
                    })
                } else {
                    card.addView(TextView(this).apply {
                        text = order.displayOrderId.ifBlank { order.orderId }
                        setTextColor(Color.WHITE)
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                    })
                }

                if (expanded && order.screenshotPath.isNotBlank()) {
                    val imageFile = File(order.screenshotPath)
                    if (imageFile.isFile) {
                        val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
                        if (bitmap != null) {
                            previewBitmaps.add(bitmap)
                            val imageRow = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                clipChildren = true
                                clipToPadding = true
                                setPadding(0, dp(6), 0, dp(4))
                            }
                            val preview = ImageView(this).apply {
                                setImageBitmap(bitmap)
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                layoutParams = LinearLayout.LayoutParams(-1, dp(132))
                                setBackgroundColor(Color.rgb(12, 18, 28))
                            }
                            preview.setOnClickListener { showImagePopup(preview) }
                            imageRow.addView(preview)
                            card.addView(imageRow)
                        }
                    }
                }

                val ratio = DiffEngine.calcRatePerKm(order)
                val threshold = store.getLawConfig().kmGreenThreshold
                val ratioColor = when {
                    order.distanceKm <= 0.0 -> Color.LTGRAY
                    ratio < threshold -> Color.rgb(248, 113, 113)
                    ratio > threshold -> Color.rgb(96, 165, 250)
                    else -> Color.WHITE
                }
                card.addView(TextView(this).apply {
                    text = "$ ${money(order.fare)} · ${String.format(Locale.TAIWAN, "%.1f", order.distanceKm)} km · $/km ${if (order.distanceKm > 0) String.format(Locale.TAIWAN, "%.1f", ratio) else "—"}"
                    setTextColor(ratioColor)
                    textSize = 14f
                })
                card.addView(TextView(this).apply {
                    text = "現金：\\${money(order.cashCollected)}"
                    setTextColor(if (order.cashCollected < 0.0) Color.rgb(248, 113, 113) else Color.LTGRAY)
                    textSize = 11f
                })
                val timer = TextView(this).apply {
                    tag = order.timerStartedAtMs
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    text = formatElapsed(order.timerStartedAtMs)
                }
                card.addView(timer)
                val lawDiff = DiffEngine.calcOrderLawDiff(
                    order,
                    store.getLawConfig(),
                    groupOrderCount = groupOrderCount
                )
                card.addView(TextView(this).apply {
                    text = "專法差額 +\\${lawDiff.toInt()}"
                    setTextColor(Color.rgb(96, 165, 250))
                    textSize = 13f
                })
                if (order.pickedUpAtMs > 0L) {
                    card.addView(makeBadge("已取餐", Color.rgb(146, 64, 14)))
                } else {
                    card.addView(makeBadge("待取餐", Color.rgb(71, 85, 105)))
                }

                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, dp(2))
                }
                val cancel = makeButton("取消", Color.rgb(185, 28, 28))
                val pickup = makeButton(if (order.pickedUpAtMs > 0L) "已取餐" else "待取餐", Color.rgb(180, 83, 9))
                val deliver = makeButton("送達", Color.rgb(37, 99, 235))
                listOf(cancel, pickup, deliver).forEachIndexed { index, button ->
                    actions.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) marginStart = dp(4)
                    })
                }
                cancel.setOnClickListener { performOrderAction(order.orderId, ACTION_CANCEL_ORDER) }
                pickup.isEnabled = order.pickedUpAtMs <= 0L
                pickup.alpha = if (pickup.isEnabled) 1f else 0.65f
                pickup.setOnClickListener { performOrderAction(order.orderId, ACTION_PICKUP_ORDER) }
                deliver.setOnClickListener { performOrderAction(order.orderId, ACTION_DELIVER_ORDER) }
                card.addView(actions)

                if (orderIndex < group.lastIndex) {
                    card.addView(View(this).apply { setBackgroundColor(Color.rgb(71, 85, 105)) },
                        LinearLayout.LayoutParams(-1, dp(1)))
                }
            }
        }
    }

    private fun showImagePopup(source: ImageView) {
        if (imagePopup != null || !source.isAttachedToWindow) return

        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val sourceBitmap = (source.drawable as? BitmapDrawable)?.bitmap ?: return
        if (sourceBitmap.width <= 0 || sourceBitmap.height <= 0) return

        val maxWidth = (screenWidth - dp(32)).coerceAtLeast(dp(1))
        val maxHeight = (screenHeight - dp(64)).coerceAtLeast(dp(1))
        val scale = minOf(
            2.0,
            maxWidth.toDouble() / sourceBitmap.width,
            maxHeight.toDouble() / sourceBitmap.height
        )
        val popupWidth = (sourceBitmap.width * scale).toInt().coerceAtLeast(1)
        val popupHeight = (sourceBitmap.height * scale).toInt().coerceAtLeast(1)
        val popupBitmap = if (popupWidth == sourceBitmap.width && popupHeight == sourceBitmap.height) {
            sourceBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            Bitmap.createScaledBitmap(sourceBitmap, popupWidth, popupHeight, true)
        }

        val popup = ImageView(this).apply {
            setImageBitmap(popupBitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.TRANSPARENT)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            popupHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenWidth - popupWidth) / 2).coerceAtLeast(0)
            y = ((screenHeight - popupHeight) / 2).coerceAtLeast(0)
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        val dragThreshold = dp(10)

        popup.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (dx * dx + dy * dy > dragThreshold * dragThreshold) dragged = true
                    if (dragged) {
                        params.x = (startX + dx).coerceIn(0, (screenWidth - popupWidth).coerceAtLeast(0))
                        params.y = (startY + dy).coerceIn(0, (screenHeight - popupHeight).coerceAtLeast(0))
                        runCatching { windowManager.updateViewLayout(popup, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) dismissImagePopup()
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }

        runCatching {
            windowManager.addView(popup, params)
            imagePopup = popup
        }
    }

    private fun dismissImagePopup() {
        val popup = imagePopup ?: return
        imagePopup = null
        runCatching {
            if (popup.isAttachedToWindow) windowManager.removeView(popup)
        }
        val drawable = popup.drawable
        popup.setImageDrawable(null)
        (drawable as? BitmapDrawable)?.bitmap?.let { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun updateBallValues() {
        if (!attached) return
        val active = store.getActiveOrders()
        bubbleCount?.text = active.size.toString()
    }

    private fun updateTimers() {
        val cards = content ?: return
        updateTimerViews(cards)
    }

    private fun updateTimerViews(view: View) {
        if (view is TextView) {
            val start = view.tag as? Long
            if (start != null && start > 0L) view.text = formatElapsed(start)
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) updateTimerViews(view.getChildAt(i))
        }
    }

    private fun performOrderAction(orderId: String, action: String) {
        when (action) {
            ACTION_CANCEL_ORDER -> store.cancelOrder(orderId)
            ACTION_PICKUP_ORDER -> store.markPickedUp(orderId)
            ACTION_DELIVER_ORDER -> store.markDelivered(orderId)
        }
        lastSignature = ""
        refreshOverlay()
    }

    private fun releasePreviewBitmaps() {
        val cards = content
        if (cards != null) clearImageViews(cards)
        previewBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        previewBitmaps.clear()
    }

    private fun clearImageViews(view: View) {
        if (view is ImageView) {
            view.setImageDrawable(null)
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) clearImageViews(view.getChildAt(i))
        }
    }

    private fun makeBadge(text: String, color: Int): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = rounded(color, color, 10)
        }

    private fun makeButton(text: String, color: Int): Button =
        Button(this).apply {
            this.text = text
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minHeight = dp(42)
            minimumHeight = dp(42)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        }

    private fun rounded(color: Int, stroke: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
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

    private fun formatElapsed(startMs: Long, nowMs: Long = System.currentTimeMillis()): String =
        formatClock(((nowMs - startMs) / 1000L).coerceAtLeast(0L))

    private fun detachSafely() {
        dismissImagePopup()
        val target = root ?: return
        attached = false
        runCatching { if (target.isAttachedToWindow) windowManager.removeView(target) }
        releasePreviewBitmaps()
        root = null
        bubble = null
        bubbleCount = null
        panelHeader = null
        panelBadge = null
        scroll = null
        content = null
        windowParams = null
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "外送懸浮球服務", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("外送專法助手懸浮球運作中")
            .setContentText("訂單狀態可直接在懸浮球操作")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_REFRESH = "com.city16011.deliverytracker.action.REFRESH_OVERLAY"
        const val ACTION_STOP = "com.city16011.deliverytracker.action.STOP_OVERLAY"
        private const val ACTION_CANCEL_ORDER = "cancel"
        private const val ACTION_PICKUP_ORDER = "pickup"
        private const val ACTION_DELIVER_ORDER = "deliver"
        private const val CHANNEL_ID = "overlay_fg_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
