package com.city16011.deliverytracker

import android.app.AlertDialog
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
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var store: OrderStore

    private var root: LinearLayout? = null
    private var bubble: LinearLayout? = null
    private var bubbleCount: TextView? = null
    private var bubbleStack: TextView? = null
    private var bubbleCash: TextView? = null
    private var bubbleDiffBadge: TextView? = null
    private var panelHeader: LinearLayout? = null
    private var panelBadge: TextView? = null
    private var scroll: ScrollView? = null
    private var content: LinearLayout? = null
    private val previewBitmaps = ArrayList<Bitmap>()
    private var windowParams: WindowManager.LayoutParams? = null
    private var imagePopup: ImageView? = null

    private var attached = false
    private var appIsVisible = false
    private var expanded = false
    private var lastSignature = ""
    private var ocrPreviewActive = false
    private var ocrPreviewStacked = false
    private data class LawDiffViewTag(val order: DeliveryOrder, val groupOrderCount: Int)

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
        appIsVisible = getSharedPreferences("overlay_visibility", MODE_PRIVATE)
            .getBoolean("app_visible", false)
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
            ACTION_HIDE -> {
                appIsVisible = true
                dismissImagePopup()
                root?.visibility = View.GONE
            }
            ACTION_SHOW -> {
                appIsVisible = false
                root?.visibility = View.VISIBLE
                refreshOverlay()
            }
            ACTION_OCR_PREVIEW -> {
                ocrPreviewActive = true
                ocrPreviewStacked = intent.getBooleanExtra(EXTRA_OCR_PREVIEW_STACKED, false)
                ensureOverlay()
                updateBallValues()
            }
            ACTION_REFRESH -> {
                ocrPreviewActive = false
                ocrPreviewStacked = false
                ensureOverlay()
                lastSignature = ""
                refreshOverlay()
                updateBallValues()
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

        val stackLabel = TextView(this).apply {
            text = "夾疊"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(6), dp(0), dp(6), dp(3))
            background = rounded(Color.rgb(146, 64, 14), Color.rgb(146, 64, 14), 5)
            visibility = View.GONE
        }
        val cashLabel = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(6), dp(0), dp(6), dp(3))
            background = rounded(Color.rgb(55, 65, 81), Color.rgb(55, 65, 81), 5)
            visibility = View.GONE
        }

        val ball = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = rounded(Color.rgb(47, 128, 237), Color.argb(71, 255, 255, 255), 999)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(64))
        }
        val labelsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        labelsRow.addView(stackLabel, LinearLayout.LayoutParams(0, -2, 1f).apply {
            gravity = Gravity.START
        })
        labelsRow.addView(cashLabel, LinearLayout.LayoutParams(0, -2, 1f).apply {
            gravity = Gravity.END
        })
        ball.addView(labelsRow, LinearLayout.LayoutParams(-1, -2))
        val count = TextView(this).apply {
            text = "0"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            includeFontPadding = false
        }
        ball.addView(count, LinearLayout.LayoutParams(-1, -2))
        ball.setOnTouchListener(createBallTouchListener())
        container.addView(ball, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        val diffBadge = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(255, 215, 80))
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            background = null
            visibility = View.GONE
        }
        ball.addView(diffBadge, LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(2)
        })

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

        container.visibility = if (appIsVisible) View.GONE else View.VISIBLE

        val params = WindowManager.LayoutParams(
            dp(66), WindowManager.LayoutParams.WRAP_CONTENT,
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
            bubbleStack = stackLabel
            bubbleCash = cashLabel
            bubbleDiffBadge = diffBadge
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
        val width = if (expanded) dp(328) else (windowParams?.width ?: dp(66))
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
        bubbleDiffBadge?.visibility = if (expanded || bubbleDiffBadge?.tag != true) View.GONE else View.VISIBLE
        header.visibility = if (expanded) View.VISIBLE else View.GONE
        scrollView.visibility = if (expanded) View.VISIBLE else View.GONE
        val params = windowParams ?: return
        params.width = if (expanded) dp(328) else ballWidthForCount(store.getActiveOrders().size)
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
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
            "${it.orderId},${it.displayOrderId},${it.groupId},${it.storeName},${it.fare},${it.distanceKm},${it.ocrMinutes},${it.cashCollected},${it.hasCashPayment},${it.pickedUpAtMs},${it.deliveredAtMs},${it.createdAtMs},${it.timerStartedAtMs},${it.isStacked},${it.isCompleted},${it.isCancelled},${it.screenshotPath}"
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
                setPadding(dp(9), dp(1), dp(9), dp(4))
                background = rounded(Color.rgb(55, 65, 81), Color.rgb(107, 114, 128), 9)
            }
            cards.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })

            if (!stacked) {
                card.addView(TextView(this).apply {
                    text = "獨立單"
                    setTextColor(Color.rgb(96, 165, 250))
                    textSize = 11f
                    setPadding(dp(6), dp(3), dp(6), dp(3))
                    background = rounded(Color.rgb(107, 114, 128), Color.rgb(107, 114, 128), 10)
                }, LinearLayout.LayoutParams(-2, -2))
            }

            if (stacked) {
                card.addView(TextView(this).apply {
                    text = "夾疊 · ${group.size}單"
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                })
            }

            group.forEachIndexed { orderIndex, order ->
                if (stacked && orderIndex == 1) {
                    card.addView(makeBadge("夾疊", Color.rgb(146, 64, 14)))
                } else if (stacked && orderIndex >= 2) {
                    card.addView(makeBadge("夾", Color.rgb(146, 64, 14)))
                }

                if (stacked) {
                    card.addView(TextView(this).apply {
                        text = "子單 ${orderIndex + 1}"
                        setTextColor(Color.LTGRAY)
                        textSize = 12f
                        setPadding(0, dp(6), 0, 0)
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
                val ratioColor = when {
                    order.distanceKm <= 0.0 -> Color.LTGRAY
                    ratio < 18.0 -> Color.rgb(248, 113, 113)
                    else -> Color.rgb(96, 165, 250)
                }
                card.addView(TextView(this).apply {
                    val amountText = "\$${money(order.fare)}"
                    val kmText = "${String.format(Locale.TAIWAN, "%.1f", order.distanceKm)}公里"
                    val minutesText = order.ocrMinutes?.let { String.format(Locale.TAIWAN, "%.0f 分鐘", it) }.orEmpty()
                    val ratioText = if (order.distanceKm > 0) "\$" + String.format(Locale.TAIWAN, "%.1f", ratio) else "—"
                    val line = SpannableStringBuilder()
                    fun appendColored(value: String, color: Int) {
                        val spanStart = line.length
                        line.append(value)
                        line.setSpan(ForegroundColorSpan(color), spanStart, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    appendColored(amountText, Color.rgb(74, 222, 128))
                    line.append(" · ")
                    appendColored(kmText, Color.rgb(56, 189, 248))
                    if (minutesText.isNotBlank()) {
                        line.append(" · ")
                        appendColored(minutesText, Color.rgb(251, 146, 60))
                    }
                    line.append(" · ")
                    appendColored(ratioText, ratioColor)
                    text = line
                    textSize = 14f
                })
                val timer = TextView(this).apply {
                    tag = order.timerStartedAtMs
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    text = formatElapsed(order.timerStartedAtMs)
                }
                val timerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                timerRow.addView(timer)
                order.bonusAmount?.takeIf { it > 0.0 }?.coerceAtMost(150.0)?.let { bonus ->
                    timerRow.addView(TextView(this).apply {
                        text = "  含基本加成\$${bonus.toInt()}"
                        setTextColor(Color.rgb(251, 191, 36))
                        textSize = 13f
                    })
                }
                card.addView(timerRow)
                val lawDiff = DiffEngine.calcOrderLawDiff(
                    order,
                    store.getLawConfig(),
                    groupOrderCount = groupOrderCount
                )
                val diffText = TextView(this).apply {
                    tag = LawDiffViewTag(order, groupOrderCount)
                    text = "專法差額 \$${money(lawDiff)}"
                    setTextColor(Color.rgb(255, 215, 80))
                    textSize = if (lawDiff > 0.0) 17f else 15f
                    typeface = if (lawDiff > 0.0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }
                if (order.hasCashPayment || order.cashCollected > 0.0) {
                    val infoRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    infoRow.addView(diffText, LinearLayout.LayoutParams(0, -2, 1f))
                    infoRow.addView(TextView(this).apply {
                        text = "現金"
                        setTextColor(Color.rgb(255, 215, 80))
                        textSize = 14f
                        setPadding(0, 0, dp(5), 0)
                    })
                    val cashInput = EditText(this).apply {
                        var confirmedCashText = if (order.cashCollected > 0.0) money(order.cashCollected) else ""
                        var editingCash = false
                        hint = "金額"
                        setTextColor(Color.WHITE)
                        setHintTextColor(Color.LTGRAY)
                        textSize = 13f
                        setSingleLine(true)
                        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                        setText(confirmedCashText)
                        setSelectAllOnFocus(true)
                        setPadding(dp(5), dp(2), dp(5), dp(2))
                        background = rounded(Color.rgb(51, 65, 85), Color.rgb(245, 180, 45), 5)
                        layoutParams = LinearLayout.LayoutParams(dp(92), dp(38))
                        onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
                            val params = windowParams
                            if (hasFocus) {
                                editingCash = true
                                params?.flags = (params?.flags ?: 0) and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                                params?.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                                if (attached && params != null) runCatching { windowManager.updateViewLayout(root, params) }
                            } else {
                                if (editingCash) {
                                    // 未按鍵盤確認就離開：還原上次已確認金額，不寫入空值或暫存值。
                                    setText(confirmedCashText)
                                    editingCash = false
                                }
                                params?.flags = (params?.flags ?: 0) or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                if (attached && params != null) runCatching { windowManager.updateViewLayout(root, params) }
                            }
                        }
                        setOnEditorActionListener { _, actionId, _ ->
                            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                                val entered = text.toString().trim().toDoubleOrNull()
                                if (entered != null && entered >= 0.0) {
                                    store.updateManualCash(order.orderId, entered)
                                    confirmedCashText = if (entered > 0.0) money(entered) else ""
                                    editingCash = false
                                } else {
                                    setText(confirmedCashText)
                                    editingCash = false
                                }
                                clearFocus()
                                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(windowToken, 0)
                                lastSignature = ""
                                refreshOverlay()
                                true
                            } else false
                        }
                        setOnClickListener {
                            if (!hasFocus()) {
                                requestFocus()
                                post {
                                    setSelection(0, text.length)
                                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                                }
                            } else {
                                selectAll()
                                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                            }
                        }
                    }
                    infoRow.addView(cashInput)
                    card.addView(infoRow)
                } else {
                    card.addView(diffText)
                }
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
        val all = store.getAllOrders()
        val activeGroups = active.groupBy { order ->
            if (order.isStacked || active.count { it.groupId == order.groupId } > 1) order.groupId
            else order.orderId
        }
        val hasStack = ocrPreviewStacked || activeGroups.values.any { group ->
            group.size > 1 || group.any { it.isStacked }
        }
        val hasCashOrder = active.any { it.hasCashPayment || it.cashCollected > 0.0 }
        val total = getUberDayBadgeTotal(active, all)
        val badgeValue = if (total > 0) "+\$" + total else ""
        bubbleDiffBadge?.let {
            if (it.text.toString() != badgeValue) it.text = badgeValue
            it.setTextColor(Color.rgb(255, 215, 80))
            it.tag = total > 0
            it.visibility = if (total > 0 && !expanded) View.VISIBLE else View.GONE
        }

        val hasExtraContent = hasStack || hasCashOrder || total > 0
        bubbleCount?.let {
            val value = (active.size + if (ocrPreviewActive) 1 else 0).toString()
            if (it.text.toString() != value) it.text = value
            it.setTextColor(Color.WHITE)
            it.textSize = when {
                (active.size + (if (ocrPreviewActive) 1 else 0)) >= 100 -> 17f
                (active.size + (if (ocrPreviewActive) 1 else 0)) >= 10 -> 18f
                else -> 20f
            }
        }
        val displayedCount = active.size + if (ocrPreviewActive) 1 else 0
        val countTextWidth = bubbleCount?.let { it.paint.measureText(displayedCount.toString()).toInt() } ?: dp(20)
        val stackWidth = if (hasStack) (bubbleStack?.paint?.measureText("夾疊單")?.toInt() ?: 0) + dp(12) else 0
        val cashWidth = if (hasCashOrder) (bubbleCash?.paint?.measureText("現金")?.toInt() ?: 0) + dp(12) else 0
        val badgeWidth = if (total > 0) {
            (bubbleDiffBadge?.let { it.paint.measureText(badgeValue).toInt() } ?: 0) + dp(8)
        } else 0
        val labelsWidth = if (hasStack || hasCashOrder) stackWidth + cashWidth + dp(8) else 0
        val contentWidth = maxOf(countTextWidth, labelsWidth, badgeWidth)
        val countHeight = bubbleCount?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: dp(25)
        val labelsHeight = if (hasStack || hasCashOrder) {
            maxOf(
                bubbleStack?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: 0,
                bubbleCash?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: 0
            )
        } else 0
        val diffHeight = if (total > 0) {
            (bubbleDiffBadge?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: dp(18)) + dp(2)
        } else 0
        val contentHeight = countHeight + labelsHeight + diffHeight
        val bothLabels = hasStack && hasCashOrder
        val extraVerticalSpace = if (bothLabels) dp(9) else dp(14)
        val ballWidth = if (hasExtraContent) {
            if (bothLabels) maxOf(contentWidth + dp(26), ballWidthForCount(displayedCount))
            else maxOf(contentWidth + dp(26), contentHeight + extraVerticalSpace)
        } else ballWidthForCount(displayedCount)
        val ballHeight = if (hasExtraContent) {
            if (bothLabels) contentHeight + extraVerticalSpace
            else maxOf(contentHeight + extraVerticalSpace, ballWidth)
        } else ballHeightForCount(displayedCount)

        var ballSizeChanged = false
        bubble?.let { ball ->
            val lp = ball.layoutParams as? LinearLayout.LayoutParams
            if (lp != null && (lp.width != ballWidth || lp.height != ballHeight)) {
                lp.width = ballWidth
                lp.height = ballHeight
                ball.layoutParams = lp
                ballSizeChanged = true
            }
        }
        bubbleStack?.visibility = if (hasStack) View.VISIBLE else View.GONE
        bubbleCash?.let {
            val value = if (hasCashOrder) "現金" else ""
            if (it.text.toString() != value) it.text = value
            it.visibility = if (hasCashOrder) View.VISIBLE else View.GONE
        }
        bubble?.setPadding(dp(9), if (hasStack || hasCashOrder) dp(0) else dp(7), dp(9), if (bothLabels) dp(2) else dp(7))
        bubble?.gravity = if (hasStack || hasCashOrder) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        bubble?.background = rounded(
            Color.rgb(47, 128, 237),
            Color.argb(71, 255, 255, 255),
            if (hasExtraContent) 12 else 999
        )
        windowParams?.let { params ->
            if (!expanded && (params.width != ballWidth || ballSizeChanged)) {
                params.width = ballWidth
                if (attached) runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun ballWidthForCount(count: Int): Int = when {
        count >= 100 -> dp(94)
        count >= 10 -> dp(82)
        else -> dp(66)
    }

    private fun ballHeightForCount(count: Int): Int = when {
        count >= 100 -> dp(82)
        count >= 10 -> dp(74)
        else -> dp(64)
    }

    private fun getUberDayBadgeTotal(activeOrders: List<DeliveryOrder>, allOrders: List<DeliveryOrder>): Int {
        val day = Calendar.getInstance().apply {
            if (get(Calendar.HOUR_OF_DAY) < 4) add(Calendar.DAY_OF_YEAR, -1)
        }
        val dayKey = SimpleDateFormat("yyyyMMdd", Locale.TAIWAN).format(day.time)
        val prefs = getSharedPreferences("overlay_badge_day", MODE_PRIVATE)
        val settled = store.settledLawDiffTotal
        if (prefs.getString("uber_day_key", null) != dayKey ||
            !prefs.contains("settled_baseline_bits")) {
            val dayStart = (day.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, 4)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val completedToday = allOrders.filter {
                it.isCompleted && !it.isCancelled && it.deliveredAtMs >= dayStart
            }.sumOf { order ->
                val groupCount = allOrders.count {
                    if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
                }
                DiffEngine.calcOrderLawDiff(order, store.getLawConfig(), groupOrderCount = groupCount)
            }
            val baseline = (settled - completedToday).coerceAtLeast(0.0)
            prefs.edit().putString("uber_day_key", dayKey)
                .putLong("settled_baseline_bits", baseline.toRawBits()).apply()
        }
        val baseline = Double.fromBits(prefs.getLong("settled_baseline_bits", settled.toRawBits()))
        val activeDiff = activeOrders.sumOf { order ->
            val groupCount = allOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, store.getLawConfig(), groupOrderCount = groupCount)
        }
        return ((settled - baseline).coerceAtLeast(0.0) + activeDiff).roundToInt().coerceIn(0, 9999)
    }

    private fun showCashInput(order: DeliveryOrder) {
        val input = EditText(this).apply {
            hint = "手動輸入現金（不走 OCR）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(money(order.cashCollected))
        }
        AlertDialog.Builder(this)
            .setTitle("收取現金")
            .setView(input)
            .setPositiveButton("確認") { _, _ ->
                val value = input.text.toString().toDoubleOrNull() ?: 0.0
                store.updateManualCash(order.orderId, value)
                lastSignature = ""
                refreshOverlay()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun convexGoldBadge(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.rgb(255, 236, 150), Color.rgb(245, 180, 45), Color.rgb(190, 125, 20))
        ).apply {
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), Color.rgb(255, 225, 125))
        }

    private fun updateTimers() {
        val cards = content ?: return
        updateTimerViews(cards)
    }

    private fun updateTimerViews(view: View) {
        if (view is TextView) {
            val start = view.tag as? Long
            if (start != null && start > 0L) {
                val value = formatElapsed(start)
                if (view.text.toString() != value) view.text = value
            }
            val diffTag = view.tag as? LawDiffViewTag
            if (diffTag != null) {
                val diff = DiffEngine.calcOrderLawDiff(
                    diffTag.order, store.getLawConfig(),
                    groupOrderCount = diffTag.groupOrderCount
                )
                val value = "專法差額 \$${money(diff)}"
                if (view.text.toString() != value) view.text = value
                view.setTextColor(Color.rgb(255, 215, 80))
                view.textSize = if (diff > 0.0) 17f else 15f
                view.typeface = if (diff > 0.0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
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
        bubbleStack = null
        bubbleCash = null
        bubbleDiffBadge = null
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
        const val ACTION_OCR_PREVIEW = "com.city16011.deliverytracker.action.OCR_PREVIEW"
        const val EXTRA_OCR_PREVIEW_STACKED = "ocr_preview_stacked"
        const val ACTION_STOP = "com.city16011.deliverytracker.action.STOP_OVERLAY"
        const val ACTION_HIDE = "com.city16011.deliverytracker.action.HIDE_OVERLAY"
        const val ACTION_SHOW = "com.city16011.deliverytracker.action.SHOW_OVERLAY"
        private const val ACTION_CANCEL_ORDER = "cancel"
        private const val ACTION_PICKUP_ORDER = "pickup"
        private const val ACTION_DELIVER_ORDER = "deliver"
        private const val CHANNEL_ID = "overlay_fg_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
