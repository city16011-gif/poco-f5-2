package com.city16011.deliverytracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.roundToInt

data class OcrParseResult(
    val order: DeliveryOrder,
    val rawText: String
)

object ScreenshotOcrParser {

    private const val MAX_SIDE = 960
    private const val CROP_TOP_RATIO = 0.43f
    private const val CROP_BOTTOM_RATIO = 0.90f
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 只辨識截圖中的加成金額，不解析或寫入訂單欄位。
     * 裁切範圍與一般 OCR 相同，並保留原始／灰階增強兩遍辨識。
     */
    fun parseBonusAmountFromUri(
        context: Context,
        uri: Uri,
        onComplete: (Result<Double>) -> Unit
    ) {
        val source = runCatching {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
        if (source == null) {
            onComplete(Result.failure(IllegalStateException("圖片讀取失敗")))
            return
        }

        var cropped: Bitmap? = null
        var target: Bitmap? = null
        try {
            if (source.width < 32 || source.height < 40) {
                source.recycle()
                onComplete(Result.failure(IllegalStateException("圖片尺寸不足")))
                return
            }
            val top = (source.height * CROP_TOP_RATIO).toInt().coerceIn(0, source.height - 1)
            val bottom = (source.height * CROP_BOTTOM_RATIO).toInt().coerceIn(top + 1, source.height)
            cropped = Bitmap.createBitmap(source, 0, top, source.width, bottom - top)
            source.recycle()

            val longest = maxOf(cropped!!.width, cropped!!.height)
            target = if (longest > MAX_SIDE) {
                val scale = MAX_SIDE.toFloat() / longest.toFloat()
                Bitmap.createScaledBitmap(
                    cropped!!,
                    (cropped!!.width * scale).toInt().coerceAtLeast(1),
                    (cropped!!.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                cropped
            }
            if (target !== cropped && !cropped!!.isRecycled) cropped!!.recycle()
        } catch (err: Exception) {
            if (!source.isRecycled) source.recycle()
            cropped?.let { if (!it.isRecycled) it.recycle() }
            target?.let { if (it !== cropped && !it.isRecycled) it.recycle() }
            onComplete(Result.failure(err))
            return
        }

        val originalBitmap = target!!
        recognizer.process(InputImage.fromBitmap(originalBitmap, 0))
            .addOnSuccessListener { rawVision ->
                val enhancedBitmap = createCashContrastBitmap(originalBitmap)
                fun finish(enhancedVision: com.google.mlkit.vision.text.Text?) {
                    val amount = extractBonusAmount(rawVision, enhancedVision, "bonus_recheck")
                    if (!originalBitmap.isRecycled) originalBitmap.recycle()
                    enhancedBitmap?.let { if (!it.isRecycled) it.recycle() }
                    if (amount != null) {
                        onComplete(Result.success(amount))
                    } else {
                        onComplete(Result.failure(IllegalStateException("圖片中沒有辨識到「基本報酬加成」金額")))
                    }
                }
                if (enhancedBitmap == null) {
                    finish(null)
                } else {
                    recognizer.process(InputImage.fromBitmap(enhancedBitmap, 0))
                        .addOnSuccessListener { finish(it) }
                        .addOnFailureListener { finish(null) }
                }
            }
            .addOnFailureListener { err ->
                if (!originalBitmap.isRecycled) originalBitmap.recycle()
                onComplete(Result.failure(err))
            }
    }

    /**
     * 將相簿/截圖 Uri 存至內部磁碟 screenshots/，跑 ML Kit 中文 OCR 後在主執行緒寫入 OrderStore。
     * 注意：只抓單號/店名/資費/公里數與「+」夾疊單提示，絕不把金額寫進 cashCollected（維持手動現金）。
     */
    fun parseAndUpsertFromUri(
        context: Context,
        uri: Uri,
        store: OrderStore,
        sourceFileForCrop: File? = null,
        existingOrder: DeliveryOrder? = null,
        forceNewOrder: Boolean = false,
        orderCreatedAtMs: Long? = null,
        onOrderDetected: ((DeliveryOrder) -> Unit)? = null,
        onComplete: (Result<OcrParseResult>) -> Unit
    ) {
        val savedFile = copyUriToInternalScreenshots(context, uri)
        if (savedFile == null) {
            postResult(mainHandler, onComplete, Result.failure(IllegalStateException("無法讀取截圖檔案")))
            return
        }

        val source = BitmapFactory.decodeFile(savedFile.absolutePath)
        if (source == null) {
            runCatching { savedFile.delete() }
            postResult(mainHandler, onComplete, Result.failure(IllegalStateException("截圖解碼失敗")))
            return
        }

        var cropped: Bitmap? = null
        var target: Bitmap? = null
        var croppedFile: File? = null
        var croppedPath = savedFile.absolutePath
        try {
            val width = source.width
            val height = source.height
            if (width < 32 || height < 40) {
                source.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("截圖高度不足，略過裁剪")))
                return
            }

            // 直接從原始截圖裁切一次；從原圖頂端往下裁掉 43%，保留下方至 90% 的區域，並由文字區域過濾排除縮圖干擾。
            val cropLeft = 0.coerceIn(0, width - 1)
            val cropWidth = width.coerceIn(cropLeft + 1, width)
            val top = (height * CROP_TOP_RATIO).toInt().coerceAtLeast(0).coerceAtMost((height - 1).coerceAtLeast(0))
            val bottom = (height * CROP_BOTTOM_RATIO).toInt().coerceIn(top + 1, height)
            val cropHeight = (bottom - top).coerceAtLeast(1)

            if (cropWidth < 32 || cropHeight < 40) {
                source.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("裁剪區域太小，略過辨識")))
                return
            }

            val cropBitmap = Bitmap.createBitmap(source, cropLeft, top, cropWidth, cropHeight)
            cropped = cropBitmap
            source.recycle()

            croppedFile = saveCroppedScreenshot(
                context,
                cropBitmap,
                sourceFileForCrop?.nameWithoutExtension ?: savedFile.nameWithoutExtension
            )
            if (croppedFile == null) {
                cropBitmap.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("裁剪圖片儲存失敗")))
                return
            }
            if (sourceFileForCrop != null) runCatching { savedFile.delete() }
            croppedPath = croppedFile!!.absolutePath

            val longest = maxOf(cropBitmap.width, cropBitmap.height)
            val scaledBitmap = if (longest > MAX_SIDE) {
                val scale = MAX_SIDE.toFloat() / longest.toFloat()
                Bitmap.createScaledBitmap(
                    cropBitmap,
                    (cropBitmap.width * scale).toInt().coerceAtLeast(1),
                    (cropBitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                cropBitmap
            }
            target = scaledBitmap
        } catch (err: Exception) {
            if (!source.isRecycled) source.recycle()
            cropped?.let { if (!it.isRecycled) it.recycle() }
            target?.let { if (it !== cropped && !it.isRecycled) it.recycle() }
            croppedFile?.let { runCatching { it.delete() } }
            runCatching { savedFile.delete() }
            postResult(mainHandler, onComplete, Result.failure(err))
            return
        }

        val image = InputImage.fromBitmap(target!!, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val raw = visionText.text.orEmpty()
                // 先用第一遍 OCR 的單型、主金額與公里／分鐘欄位通知懸浮球，
                // 不等待後續現金／加成增強辨識；正式資料仍在完整解析後寫入 Store。
                val previewBadgeStacked = detectTopBadgeOrderType(visionText, null)
                val previewFare = extractMainDollarFare(visionText)
                val previewCardText = nonThumbnailOcrText(visionText)
                val previewFallback = hasMainOrderFallbackFields(previewFare, previewCardText)
                val previewHasFareAndDistance = previewFare != null && previewFare > 0.0 &&
                    Regex("""[（(]?\s*\+?\s*\d(?:\.\d)?\s*(?:km|公里)""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(previewCardText)
                if ((previewBadgeStacked != null && previewHasFareAndDistance) || previewFallback) {
                    val previewStackedData = if (raw.contains("+") || raw.contains("＋")) {
                        extractStackedAddOnData(visionText, null)
                    } else null
                    val previewOrder = buildOrderFromText(
                        raw, croppedPath, false, "", null,
                        mainFareOverride = previewFare,
                        stackedFareOverride = previewStackedData?.first,
                        stackedDistanceOverride = previewStackedData?.second,
                        isStackedOverride = previewBadgeStacked
                    )
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        onOrderDetected?.invoke(previewOrder)
                    } else {
                        mainHandler.post { onOrderDetected?.invoke(previewOrder) }
                    }
                }
                val cashEnhanced = createCashContrastBitmap(target!!)
                releaseBitmaps(cropped!!, target!!)

                fun finishWithCashText(
                    extraCashText: String,
                    enhancedVisionText: com.google.mlkit.vision.text.Text? = null
                ) {
                    // 單型只看卡片頂部徽章；不再依賴下方「接受／配對」按鈕文字或底色。
                    // 「進行中訂單」以上的縮圖列不參與徽章與備援欄位判斷。
                    val badgeStacked = detectTopBadgeOrderType(visionText, enhancedVisionText)
                    val mainFare = extractMainDollarFare(visionText)
                        ?: enhancedVisionText?.let { extractMainDollarFare(it) }
                    val fallbackText = nonThumbnailOcrText(visionText) + "\n" +
                        nonThumbnailOcrText(enhancedVisionText)
                    val fallbackValid = hasMainOrderFallbackFields(mainFare, fallbackText)
                    if (badgeStacked == null && !fallbackValid) {
                        android.util.Log.d(
                            "ScreenshotOcrParser",
                            "ORDER_REJECTED no_top_badge_and_fallback_incomplete fare=$mainFare text=[$fallbackText]"
                        )
                        croppedFile?.let { runCatching { it.delete() } }
                        postResult(
                            mainHandler,
                            onComplete,
                            Result.failure(IllegalStateException("未讀到頂部訂單徽章，且主金額／公里／分鐘資料不完整，已略過"))
                        )
                        return
                    }

                    // 現金維持第二遍增強 OCR；加成合併兩遍文字，容許關鍵字被拆開辨識。
                    val hasCash = isCashPaymentText(extraCashText)
                    val bonusAmount = extractBonusAmount(visionText, enhancedVisionText, croppedPath)
                    android.util.Log.d(
                        "ScreenshotOcrParser",
                        "ORDER_TYPE badgeStacked=$badgeStacked fallbackValid=$fallbackValid mainFare=$mainFare"
                    )
                    val plusDetected = raw.contains("+") || raw.contains("＋") ||
                        extraCashText.contains("+") || extraCashText.contains("＋")
                    val stackedSegment = if (plusDetected) {
                        extractStackedAddOnData(visionText, enhancedVisionText)
                    } else null
                    val parsed = buildOrderFromText(
                        raw, croppedPath, hasCash, extraCashText, bonusAmount,
                        mainFareOverride = mainFare,
                        stackedFareOverride = stackedSegment?.first,
                        stackedDistanceOverride = stackedSegment?.second,
                        isStackedOverride = badgeStacked
                    )
                    val finalOrder = when {
                        forceNewOrder -> parsed.copy(
                            orderId = "OCR_RELOAD_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}",
                            createdAtMs = orderCreatedAtMs ?: parsed.createdAtMs,
                            displayOrderId = parsed.displayOrderId.ifBlank { parsed.orderId }
                        )
                        existingOrder != null -> parsed.copy(
                            orderId = existingOrder.orderId,
                            groupId = existingOrder.groupId,
                            isStacked = existingOrder.isStacked,
                            cashCollected = existingOrder.cashCollected,
                            createdAtMs = existingOrder.createdAtMs,
                            pickedUpAtMs = existingOrder.pickedUpAtMs,
                            deliveredAtMs = existingOrder.deliveredAtMs,
                            isCompleted = existingOrder.isCompleted,
                            isCancelled = existingOrder.isCancelled,
                            displayOrderId = existingOrder.displayOrderId,
                            timerStartedAtMs = existingOrder.timerStartedAtMs
                        )
                        else -> parsed
                    }
                    postResult(mainHandler, onComplete) {
                        store.upsertOrder(finalOrder)
                        OcrParseResult(order = finalOrder, rawText = raw)
                    }
                }

                if (cashEnhanced == null) {
                    finishWithCashText("", null)
                } else {
                    recognizer.process(InputImage.fromBitmap(cashEnhanced, 0))
                        .addOnSuccessListener { enhancedText ->
                            val extra = enhancedText.text.orEmpty()
                            if (!cashEnhanced.isRecycled) cashEnhanced.recycle()
                            finishWithCashText(extra, enhancedText)
                        }
                        .addOnFailureListener {
                            if (!cashEnhanced.isRecycled) cashEnhanced.recycle()
                            finishWithCashText("", null)
                        }
                }
            }
            .addOnFailureListener { err ->
                releaseBitmaps(cropped!!, target!!)
                croppedFile?.let { runCatching { it.delete() } }
                postResult(mainHandler, onComplete, Result.failure(err))
            }
    }

    private fun postResult(
        handler: Handler,
        callback: (Result<OcrParseResult>) -> Unit,
        result: Result<OcrParseResult>
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback(result)
        } else {
            handler.post { callback(result) }
        }
    }

    private fun postResult(
        handler: Handler,
        callback: (Result<OcrParseResult>) -> Unit,
        block: () -> OcrParseResult
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback(runCatching(block))
        } else {
            handler.post { callback(runCatching(block)) }
        }
    }

    // 只有文字與其所在框的背景顏色配對成功，才允許進入訂單辨識。
    // 綠框「接受」；黑框或灰框「配對」。
    private fun hasMatchedTrigger(visionText: com.google.mlkit.vision.text.Text, bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false

        fun hasBackground(line: com.google.mlkit.vision.text.Text.Line, kind: String): Boolean {
            val bounds = line.boundingBox ?: return false
            val left = (bounds.left - bounds.width() * 0.35f).toInt().coerceIn(0, bitmap.width - 1)
            val right = (bounds.right + bounds.width() * 0.35f).toInt().coerceIn(left + 1, bitmap.width)
            val top = (bounds.top - bounds.height() * 0.45f).toInt().coerceIn(0, bitmap.height - 1)
            val bottom = (bounds.bottom + bounds.height() * 0.45f).toInt().coerceIn(top + 1, bitmap.height)
            var matched = 0
            var sampled = 0
            val stepX = maxOf(1, (right - left) / 24)
            val stepY = maxOf(1, (bottom - top) / 8)

            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val pixel = bitmap.getPixel(x, y)
                    val red = android.graphics.Color.red(pixel)
                    val green = android.graphics.Color.green(pixel)
                    val blue = android.graphics.Color.blue(pixel)
                    val hit = when (kind) {
                        "green" -> green >= 90 && green - red >= 20 && green - blue >= 12
                        "black" -> red <= 85 && green <= 85 && blue <= 85
                        else -> kotlin.math.abs(red - green) <= 22 &&
                            kotlin.math.abs(green - blue) <= 22 &&
                            red in 55..245
                    }
                    if (hit) matched++
                    sampled++
                    x += stepX
                }
                y += stepY
            }
            return sampled > 0 && matched.toFloat() / sampled >= 0.30f
        }

        // 新增優先條件：同一張卡片同時辨識到「外送」與「獨享」，
        // 且「外送」所在文字框為綠底時，優先視為有效訂單卡片。
        val allLines = visionText.textBlocks.flatMap { it.lines }
        val hasExclusive = allLines.any {
            it.text.replace(Regex("\\s+"), "").contains("獨享")
        }
        if (hasExclusive && allLines.any { line ->
                line.text.replace(Regex("\\s+"), "").contains("外送") &&
                    hasBackground(line, "green")
            }
        ) return true

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val text = line.text.replace(Regex("\\s+"), "")
                if (text.contains("接受") && hasBackground(line, "green")) return true
                if (text.contains("配對") &&
                    (hasBackground(line, "black") || hasBackground(line, "gray"))
                ) return true
            }
        }
        return false
    }

    private fun hasGreenAcceptButton(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 40) return false
        val width = bitmap.width
        val height = bitmap.height
        val startY = (height * 0.55f).toInt().coerceIn(0, height - 1)
        val step = 4
        val minimumRun = (width * 0.28f).toInt().coerceAtLeast(8)
        var qualifyingRows = 0
        var lastQualifyingY = -step * 3

        var y = startY
        while (y < height) {
            var currentRun = 0
            var longestRun = 0
            var x = (width * 0.05f).toInt()
            val endX = (width * 0.95f).toInt()
            while (x < endX) {
                val pixel = bitmap.getPixel(x, y)
                val red = android.graphics.Color.red(pixel)
                val green = android.graphics.Color.green(pixel)
                val blue = android.graphics.Color.blue(pixel)
                val isGreen = green >= 105 &&
                    green - red >= 25 &&
                    green - blue >= 15 &&
                    green > red * 1.18f &&
                    green > blue * 1.08f
                if (isGreen) {
                    currentRun += step
                    if (currentRun > longestRun) longestRun = currentRun
                } else {
                    currentRun = 0
                }
                x += step
            }

            if (longestRun >= minimumRun) {
                if (y - lastQualifyingY <= height * 0.12f) {
                    qualifyingRows++
                } else {
                    qualifyingRows = 1
                }
                lastQualifyingY = y
                if (qualifyingRows >= 2) return true
            }
            y += step
        }
        return false
    }

    // 第二遍仍掃描完整訂單圖；以灰階高對比保留黑底白字、灰底黑字兩種文字極性。
    private fun createCashContrastBitmap(source: Bitmap): Bitmap? {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
        return runCatching {
            val width = source.width
            val height = source.height
            val pixels = IntArray(width * height)
            source.getPixels(pixels, 0, width, 0, 0, width, height)

            for (i in pixels.indices) {
                val pixel = pixels[i]
                val red = android.graphics.Color.red(pixel)
                val green = android.graphics.Color.green(pixel)
                val blue = android.graphics.Color.blue(pixel)
                val luminance = (red * 299 + green * 587 + blue * 114) / 1000
                val contrasted = (((luminance - 128) * 1.8f) + 128)
                    .roundToInt().coerceIn(0, 255)
                pixels[i] = android.graphics.Color.rgb(contrasted, contrasted, contrasted)
            }

            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, width, 0, 0, width, height)
            }
        }.getOrNull()
    }

    private fun isCashPaymentText(rawText: String): Boolean {
        return Regex("""現\s*金\s*(?:付\s*款)?""").containsMatchIn(rawText)
    }

    // 加成只從「基本報酬＋加成」所在 OCR 行／同一文字區塊擷取，
    // 不掃描整張圖的其他數字；不依賴膠囊底色，兼容深灰與淺灰樣式。
    private fun extractBonusAmount(
        rawVisionText: com.google.mlkit.vision.text.Text,
        enhancedVisionText: com.google.mlkit.vision.text.Text?,
        imageTag: String
    ): Double? {
        fun scan(
            vision: com.google.mlkit.vision.text.Text?,
            source: String
        ): Double? {
            if (vision == null) {
                android.util.Log.d("ScreenshotOcrParser", "BONUS[$imageTag][$source] dropped: OCR result unavailable")
                return null
            }

            android.util.Log.d("ScreenshotOcrParser", "BONUS_RAW_TEXT[$imageTag][$source]=[" + vision.text + "]")
            val allLines = vision.textBlocks.flatMap { it.lines }
            val thumbnailBottom = allLines
                .filter { it.text.replace(Regex("""\s+"""), "").contains("進行中訂單") }
                .mapNotNull { it.boundingBox?.bottom }
                .maxOrNull()

            var foundAnchor = false
            for ((blockIndex, block) in vision.textBlocks.withIndex()) {
                val blockRaw = block.text
                for ((lineIndex, line) in block.lines.withIndex()) {
                    val lineRaw = line.text
                    val normalized = lineRaw.replace(Regex("""\s+"""), "")
                    val markerIndex = normalized.indexOf("加成")
                    val hasBasicReward = markerIndex >= 0 &&
                        normalized.substring(0, markerIndex).contains("基本報酬")
                    if (!hasBasicReward) continue

                    foundAnchor = true
                    val bounds = line.boundingBox
                    if (thumbnailBottom != null && bounds != null && bounds.top <= thumbnailBottom) {
                        android.util.Log.d(
                            "ScreenshotOcrParser",
                            "BONUS[$imageTag][$source] dropped line=$lineIndex reason=進行中訂單縮圖區域 raw=[$lineRaw] bounds=$bounds"
                        )
                        continue
                    }

                    // 優先只取標記同一行；若金額被 ML Kit 分到下一行，只接受同區塊且緊鄰的下一行。
                    val afterMarker = normalized.substring(markerIndex + "加成".length).take(20)
                    var amountMatch = Regex("""(?:NT\$|\$)?(\d{1,2})[.,](\d{2})(?!\d)""")
                        .find(afterMarker)
                    var amountRaw = lineRaw
                    if (amountMatch == null && lineIndex + 1 < block.lines.size) {
                        val nextLine = block.lines[lineIndex + 1]
                        val currentBounds = line.boundingBox
                        val nextBounds = nextLine.boundingBox
                        val closeLines = currentBounds != null && nextBounds != null &&
                            nextBounds.top >= currentBounds.top &&
                            nextBounds.top - currentBounds.bottom <= maxOf(48, currentBounds.height() * 2)
                        if (closeLines) {
                            val nextNormalized = nextLine.text.replace(Regex("""\s+"""), "")
                            amountMatch = Regex("""(?:NT\$|\$)?(\d{1,2})[.,](\d{2})(?!\d)""")
                                .find(nextNormalized)
                            if (amountMatch != null) amountRaw = lineRaw + " | " + nextLine.text
                        }
                    }

                    if (amountMatch == null) {
                        android.util.Log.d(
                            "ScreenshotOcrParser",
                            "BONUS[$imageTag][$source] dropped reason=標記行及相鄰行沒有小數金額 raw=[$lineRaw] blockRaw=[$blockRaw]"
                        )
                        continue
                    }

                    val whole = amountMatch.groupValues[1].toIntOrNull()
                    val fraction = amountMatch.groupValues[2]
                    val amount = whole?.let { "$it.$fraction".toDoubleOrNull() }
                    if (amount == null || amount !in 0.0..99.99) {
                        android.util.Log.d(
                            "ScreenshotOcrParser",
                            "BONUS[$imageTag][$source] dropped reason=金額超出0–99或格式錯誤 raw=[$amountRaw] parsed=[$amount]"
                        )
                        continue
                    }

                    android.util.Log.d(
                        "ScreenshotOcrParser",
                        "BONUS[$imageTag][$source] accepted raw=[$amountRaw] amount=$whole display=加成 $whole"
                    )
                    return whole.toDouble()
                }
            }

            if (!foundAnchor) {
                android.util.Log.d(
                    "ScreenshotOcrParser",
                    "BONUS[$imageTag][$source] dropped reason=找不到包含基本報酬加成的同一行 rawText=[" + vision.text + "]"
                )
            }
            return null
        }

        return scan(rawVisionText, "normal")
            ?: scan(enhancedVisionText, "enhanced")
    }

    /**
     * 回傳頂部徽章分類：true=「新增外送訂單」夾疊單，false=「外送」+「獨享」一般單，
     * null=徽章未成功辨識，交由主金額／公里／分鐘備援判斷。
     */
    private fun detectTopBadgeOrderType(
        normal: com.google.mlkit.vision.text.Text,
        enhanced: com.google.mlkit.vision.text.Text?
    ): Boolean? {
        fun classify(vision: com.google.mlkit.vision.text.Text?): Boolean? {
            if (vision == null) return null
            val text = nonThumbnailOcrText(vision).replace(Regex("\\s+"), "")
            if (text.contains("新增外送訂單")) return true
            if (text.contains("外送") && text.contains("獨享")) return false
            return null
        }
        return classify(normal) ?: classify(enhanced)
    }

    /** 排除「進行中訂單」縮圖區（包含標題本身及其上方內容）。 */
    private fun nonThumbnailOcrText(vision: com.google.mlkit.vision.text.Text?): String {
        if (vision == null) return ""
        val lines = vision.textBlocks.flatMap { it.lines }
        val thumbnailBottom = lines
            .filter { it.text.replace(Regex("\\s+"), "").contains("進行中訂單") }
            .mapNotNull { it.boundingBox?.bottom }
            .maxOrNull()
        return lines.filter { line ->
            val top = line.boundingBox?.top
            thumbnailBottom == null || top == null || top > thumbnailBottom
        }.joinToString("\n") { it.text }
    }

    /** 徽章缺失時，只有主金額、公里與分鐘三項都讀到才作為有效訂單備援。 */
    private fun hasMainOrderFallbackFields(mainFare: Double?, cardText: String): Boolean {
        if (mainFare == null || mainFare <= 0.0) return false
        val hasDistance = Regex(
            """[（(]?\s*\+?\s*\d(?:\.\d)?\s*(?:km|公里)\s*[)）]?""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(cardText)
        val hasMinutes = Regex(
            """(?:\+\s*)?\d{1,2}(?:\.\d+)?\s*(?:分鐘|min(?:ute)?s?)""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(cardText)
        return hasDistance && hasMinutes
    }

    private fun isUberOrderCardText(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isBlank()) return false

        // 必須同時有訂單金額標記與外送訂單文字，避免一般畫面數字被當成訂單。
        val hasFare = Regex(
            """(?:NT\$|\$)\s*\d{2,4}|\d{2,4}\s*元|(?:資費|預估|報酬)\s*[:：]?\s*\d{2,4}""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(text)
        val hasOrderCue = Regex(
            """Uber|Eats|外送|訂單|新增|取餐|送達|公里|\bkm\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(text)

        return hasFare && hasOrderCue
    }

    private fun releaseBitmaps(cropped: Bitmap, target: Bitmap) {
        if (target !== cropped && !target.isRecycled) target.recycle()
        if (!cropped.isRecycled) cropped.recycle()
    }

    private fun saveCroppedScreenshot(context: Context, bitmap: Bitmap, sourceBaseName: String): File? {
        val dir = File(context.filesDir, "screenshots").apply { mkdirs() }
        val file = File(dir, "crop_${sourceBaseName}.jpg")
        return runCatching {
            FileOutputStream(file).use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) {
                    throw IllegalStateException("裁剪圖片壓縮失敗")
                }
            }
            file
        }.getOrNull()
    }

    private fun copyUriToInternalScreenshots(context: Context, uri: Uri): File? {
        val dir = File(context.filesDir, "screenshots").apply { mkdirs() }
        val outFile = File(dir, "ocr_${System.currentTimeMillis()}.jpg")
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output -> input.copyTo(output) }
            } ?: return null
            outFile
        }.getOrNull()
    }

    // 夾疊追加卡獨立取值：只採用「+金額」及主卡片的公里，不拿縮圖或前單公里混算。
    private fun extractStackedAddOnData(
        rawVisionText: com.google.mlkit.vision.text.Text,
        enhancedVisionText: com.google.mlkit.vision.text.Text?
    ): Pair<Double?, Double?>? {
        val amountPattern = Regex("""[+＋]\s*(?:NT\$|[＄$])\s*(\d{1,4})(?:[.,](\d{1,2}))?""")
        // 接受 (1.8 公里)、(+ 0.3 公里)、(+0.5公里)，數值限定 0.0–9.9。
        val distancePattern = Regex("""[（(]?\s*\+?\s*(\d(?:\.\d)?)\s*(?:km|公里)\s*[)）]?""", RegexOption.IGNORE_CASE)

        fun scan(vision: com.google.mlkit.vision.text.Text?): Pair<Double?, Double?>? {
            if (vision == null) return null
            val allLines = vision.textBlocks.flatMap { it.lines }
            val thumbnailBottom = allLines
                .filter { it.text.replace(Regex("""\s+"""), "").contains("進行中訂單") }
                .mapNotNull { it.boundingBox?.bottom }
                .maxOrNull()

            // 「進行中訂單」以上／同一縮圖區域的重複文字不參與距離解析。
            val cardLines = allLines.filter { line ->
                val top = line.boundingBox?.top
                thumbnailBottom == null || top == null || top > thumbnailBottom
            }
            val orderedCardLines = cardLines.sortedBy { it.boundingBox?.top ?: Int.MAX_VALUE }
            val priorityLines = orderedCardLines.filter {
                val normalized = it.text.replace(Regex("""\s+"""), "")
                normalized.contains("總計") || normalized.contains("分鐘")
            }

            fun findDistance(lines: List<com.google.mlkit.vision.text.Text.Line>): Double? {
                for (line in lines) {
                    val match = distancePattern.find(line.text) ?: continue
                    val value = match.groupValues[1].toDoubleOrNull() ?: continue
                    if (value in 0.0..9.9) return value
                }
                return null
            }

            // 優先讀取主卡片中段「總計／分鐘」行，再退回主卡片其他行。
            val cardDistance = findDistance(priorityLines) ?: findDistance(orderedCardLines)

            for (block in vision.textBlocks) {
                for (line in block.lines) {
                    val amountMatch = amountPattern.find(line.text) ?: continue
                    val whole = amountMatch.groupValues[1].toIntOrNull() ?: continue
                    val fraction = amountMatch.groupValues[2]
                    val fare = if (fraction.isBlank()) whole.toDouble() else "$whole.$fraction".toDoubleOrNull() ?: continue
                    if (fare <= 0.0 || fare > 9999.0) continue

                    if (cardDistance == null) {
                        android.util.Log.d(
                            "ScreenshotOcrParser",
                            "STACKED_DISTANCE_NOT_FOUND rawLine=[" + line.text + "] cardLines=" +
                                orderedCardLines.joinToString(" | ") { it.text }
                        )
                    } else {
                        android.util.Log.d(
                            "ScreenshotOcrParser",
                            "STACKED_DISTANCE_FOUND distance=" + cardDistance + " priorityLines=" +
                                priorityLines.joinToString(" | ") { it.text }
                        )
                    }
                    return fare to cardDistance
                }
            }

            android.util.Log.d(
                "ScreenshotOcrParser",
                "STACKED_DISTANCE_NO_AMOUNT_OR_DISTANCE rawText=[" + vision.text + "]"
            )
            return null
        }
        return scan(rawVisionText) ?: scan(enhancedVisionText)
    }
    // 主金額獨立解析：只接受同一 OCR 行內明確帶 $ 的金額，不跨行拼接。
    // 優先選卡片上方候選；同一高度時以字體較大的行優先。
    private fun extractMainDollarFare(
        visionText: com.google.mlkit.vision.text.Text
    ): Double? {
        data class Candidate(val top: Int, val height: Int, val amount: Double, val text: String)
        val candidates = mutableListOf<Candidate>()
        val amountPattern = Regex("""[\$＄]\s*(\d{2,4})(?:[.,](\d{1,2}))?""")

        val allLines = visionText.textBlocks.flatMap { it.lines }
        val thumbnailBottom = allLines
            .filter { it.text.replace(Regex("""\s+"""), "").contains("進行中訂單") }
            .mapNotNull { it.boundingBox?.bottom }
            .maxOrNull()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val lineTop = line.boundingBox?.top
                if (thumbnailBottom != null && lineTop != null && lineTop <= thumbnailBottom) continue
                val match = amountPattern.find(line.text) ?: continue
                val whole = match.groupValues[1].toIntOrNull() ?: continue
                val fraction = match.groupValues[2]
                val amount = if (fraction.isEmpty()) whole.toDouble()
                    else "$whole.$fraction".toDoubleOrNull() ?: continue
                if (amount !in 1.0..9999.0) continue
                val bounds = line.boundingBox
                candidates += Candidate(
                    top = bounds?.top ?: Int.MAX_VALUE,
                    height = bounds?.height() ?: 0,
                    amount = amount,
                    text = line.text
                )
            }
        }

        val selected = candidates
            .sortedWith(compareBy<Candidate> { it.top }.thenByDescending { it.height })
            .firstOrNull()
        val debugCandidates = candidates.joinToString { it.text + "@" + it.top + "/h" + it.height }
        android.util.Log.d("ScreenshotOcrParser", "MAIN_DOLLAR_CANDIDATES=" + debugCandidates)
        return selected?.amount
    }

    // 基本報酬金額優先依「基本報酬」定位，避免誤抓上方較大的訂單金額。
    // 原始 OCR 與灰底/黑底增強 OCR 都會檢查；不要求辨識到 $ 符號。
    private fun extractBasicRewardFare(rawText: String, enhancedText: String): Double {
        fun findAnchoredAmount(text: String): Double? {
            val normalized = text
                .replace(Regex("""[\s，。；：、（）【】《》「」『』$]+"""), "")
            val marker = "基本報酬"
            val markerIndex = normalized.indexOf(marker)
            if (markerIndex < 0) return null

            val afterMarker = normalized.substring(markerIndex + marker.length)
                .take(48)
            val amount = Regex("""(\d{1,4})[.,](\d{2})""")
                .find(afterMarker) ?: return null
            return (amount.groupValues[1] + "." + amount.groupValues[2]).toDoubleOrNull()
        }

        return findAnchoredAmount(enhancedText)
            ?: findAnchoredAmount(rawText)
            ?: if (Regex("""基本\s*報\s*酬""").containsMatchIn(rawText + "\n" + enhancedText)) {
                0.0
            } else {
                Regex("""(?:NT\$|\$|資費|預估|報酬)?\s*[:：]?\s*(\d{2,4})(?:\s*元)?""")
                    .find(rawText)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            }
    }

    private fun buildOrderFromText(
        rawText: String,
        diskPath: String,
        hasCashPaymentOverride: Boolean = isCashPaymentText(rawText),
        enhancedText: String = "",
        bonusAmount: Double? = null,
        mainFareOverride: Double? = null,
        stackedFareOverride: Double? = null,
        stackedDistanceOverride: Double? = null,
        isStackedOverride: Boolean? = null
    ): DeliveryOrder {
        val now = System.currentTimeMillis()
        val hasPlus = rawText.contains("+") || rawText.contains("＋") ||
            enhancedText.contains("+") || enhancedText.contains("＋")
        val hasCashPayment = hasCashPaymentOverride

        val orderId = Regex("""(?:ORD|#|單號)?[-_: ]?([A-Za-z0-9]{5,})""")
            .find(rawText)?.groupValues?.get(1)
            ?.let { "OCR_$it" }
            ?: "OCR_$now"

        // 偵測到 + 時只存追加段自己的金額與公里；資料不完整就留 0，顯示層標示待確認。
        val fare = if (hasPlus) stackedFareOverride ?: 0.0
            else mainFareOverride ?: extractBasicRewardFare(rawText, enhancedText)

        val distanceKm = if (hasPlus) stackedDistanceOverride ?: 0.0 else {
            Regex("""[（(]?\s*\+?\s*(\d(?:\.\d)?)\s*(?:km|公里)\s*[)）]?""", RegexOption.IGNORE_CASE)
                .find(rawText)?.groupValues?.get(1)?.toDoubleOrNull()
                ?.takeIf { it in 0.0..9.9 } ?: 0.0
        }

        val minutePattern = Regex("""(?i)(?:\+\s*)?(\d{1,2}(?:\.\d+)?)\s*(?:分鐘|min(?:ute)?s?)""")
        val ocrMinutes = (minutePattern.find(rawText) ?: minutePattern.find(enhancedText))
            ?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it in 0.0..50.0 }


        return DeliveryOrder(
            orderId = orderId,
            groupId = "",
            isStacked = isStackedOverride ?: hasPlus,
            storeName = "",
            fare = fare,
            distanceKm = distanceKm,
            ocrMinutes = ocrMinutes,
            cashCollected = 0.0,
            hasCashPayment = hasCashPayment,
            bonusAmount = bonusAmount,
            screenshotPath = diskPath,
            createdAtMs = now
        )
    }
}
