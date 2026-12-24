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
    private const val WHITE_CARD_BRIGHT_RATIO = 0.35f
    private const val DARK_CARD_DARK_RATIO = 0.15f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 將相簿/截圖 Uri 存至內部磁碟 screenshots/，跑 ML Kit 中文 OCR 後在主執行緒寫入 OrderStore。
     * 注意：只抓單號/店名/資費/公里數與「+」夾疊單提示，絕不把金額寫進 cashCollected（維持手動現金）。
     */
    fun parseAndUpsertFromUri(
        context: Context,
        uri: Uri,
        store: OrderStore,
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

            // 固定裁切截圖中段，避免底線過高而吃到最下面的小白卡。
            val cropLeft = 0.coerceIn(0, width - 1)
            val cropWidth = width.coerceIn(cropLeft + 1, width)
            val top = (height * 0.45f).toInt().coerceIn(0, (height - 1).coerceAtLeast(0))
            val bottom = (height * 0.90f).toInt().coerceIn(top + 1, height)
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

            if (!isOrderCardRegion(cropBitmap)) {
                cropBitmap.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("沒有辨識到小白卡／小黑卡區域")))
                return
            }

            croppedFile = saveCroppedScreenshot(context, cropBitmap)
            if (croppedFile == null) {
                cropBitmap.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("裁剪圖片儲存失敗")))
                return
            }
            runCatching { savedFile.delete() }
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
            // 夜間小黑卡：只加強 OCR 用影像，不改儲存的原始裁切縮圖。
            val ocrBitmap = if (isDarkCardRegion(cropBitmap)) {
                createContrastBitmap(scaledBitmap)
            } else {
                scaledBitmap
            }
            if (ocrBitmap !== scaledBitmap && scaledBitmap !== cropBitmap && !scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
            target = ocrBitmap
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
                val firstRaw = visionText.text.orEmpty()
                // 第一次未讀到現金時，定位資費金額文字框，只再掃描金額正下方區域。
                val fareBlock = visionText.textBlocks.firstOrNull {
                    Regex("""(?:NT\\$|\\$)\\s*\\d{2,4}""", RegexOption.IGNORE_CASE).containsMatchIn(it.text)
                }
                val fareBounds = fareBlock?.boundingBox
                if (!containsCashCue(firstRaw) && fareBounds != null) {
                    val top = fareBounds.bottom.coerceIn(0, target!!.height - 1)
                    val firstRegionHeight = (fareBounds.height() * 3.2f).toInt().coerceAtLeast(96)
                    val firstBottom = (top + firstRegionHeight).coerceAtMost(target!!.height)
                    if (firstBottom > top) {
                        val firstCashRegion = Bitmap.createBitmap(target!!, 0, top, target!!.width, firstBottom - top)
                        recognizer.process(InputImage.fromBitmap(firstCashRegion, 0))
                            .addOnSuccessListener { firstRetryText ->
                                val firstRetryRaw = firstRetryText.text.orEmpty()
                                if (!firstCashRegion.isRecycled) firstCashRegion.recycle()
                                if (containsCashCue(firstRetryRaw)) {
                                    releaseBitmaps(cropped!!, target!!)
                                    finishRecognition("$firstRaw\\n$firstRetryRaw", croppedFile, croppedPath, store, onComplete)
                                } else {
                                    val secondRegionHeight = (fareBounds.height() * 3.6f).toInt().coerceAtLeast(96)
                                    val secondBottom = (top + secondRegionHeight).coerceAtMost(target!!.height)
                                    if (secondBottom > top) {
                                        val secondCashRegion = Bitmap.createBitmap(target!!, 0, top, target!!.width, secondBottom - top)
                                        recognizer.process(InputImage.fromBitmap(secondCashRegion, 0))
                                            .addOnSuccessListener { secondRetryText ->
                                                val secondRetryRaw = secondRetryText.text.orEmpty()
                                                if (!secondCashRegion.isRecycled) secondCashRegion.recycle()
                                                releaseBitmaps(cropped!!, target!!)
                                                val finalRaw = if (containsCashCue(secondRetryRaw)) {
                                                    "$firstRaw\\n$firstRetryRaw\\n$secondRetryRaw"
                                                } else {
                                                    firstRaw
                                                }
                                                finishRecognition(finalRaw, croppedFile, croppedPath, store, onComplete)
                                            }
                                            .addOnFailureListener {
                                                if (!secondCashRegion.isRecycled) secondCashRegion.recycle()
                                                releaseBitmaps(cropped!!, target!!)
                                                finishRecognition(firstRaw, croppedFile, croppedPath, store, onComplete)
                                            }
                                    } else {
                                        releaseBitmaps(cropped!!, target!!)
                                        finishRecognition(firstRaw, croppedFile, croppedPath, store, onComplete)
                                    }
                                }
                            }
                            .addOnFailureListener {
                                if (!firstCashRegion.isRecycled) firstCashRegion.recycle()
                                releaseBitmaps(cropped!!, target!!)
                                finishRecognition(firstRaw, croppedFile, croppedPath, store, onComplete)
                            }
                    } else {
                        releaseBitmaps(cropped!!, target!!)
                        finishRecognition(firstRaw, croppedFile, croppedPath, store, onComplete)
                    }
                } else {
                    releaseBitmaps(cropped!!, target!!)
                    finishRecognition(firstRaw, croppedFile, croppedPath, store, onComplete)
                }
            }
            .addOnFailureListener { err ->
                releaseBitmaps(cropped!!, target!!)
                croppedFile?.let { runCatching { it.delete() } }
                postResult(mainHandler, onComplete, Result.failure(err))
            }
    }

    private fun finishRecognition(
        raw: String,
        croppedFile: File?,
        croppedPath: String,
        store: OrderStore,
        onComplete: (Result<OcrParseResult>) -> Unit
    ) {
        if (!isUberOrderCardText(raw)) {
            croppedFile?.let { runCatching { it.delete() } }
            postResult(
                mainHandler,
                onComplete,
                Result.failure(IllegalStateException("不是 Uber Eats 訂單小白卡／小黑卡，已忽略"))
            )
            return
        }
        val parsed = buildOrderFromText(raw, croppedPath)
        postResult(mainHandler, onComplete) {
            store.upsertOrder(parsed)
            OcrParseResult(order = parsed, rawText = raw)
        }
    }

    private fun containsCashCue(rawText: String): Boolean =
        Regex("現金付款|現金").containsMatchIn(rawText)

    private fun isGrayCardBackground(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 40) return false
        val stepX = (bitmap.width / 24).coerceAtLeast(1)
        val stepY = (bitmap.height / 18).coerceAtLeast(1)
        var total = 0
        var grayCount = 0
        var y = (bitmap.height * 0.12f).toInt()
        val endY = (bitmap.height * 0.92f).toInt()
        while (y < endY) {
            var x = stepX
            while (x < bitmap.width - stepX) {
                val pixel = bitmap.getPixel(x, y)
                val red = android.graphics.Color.red(pixel)
                val green = android.graphics.Color.green(pixel)
                val blue = android.graphics.Color.blue(pixel)
                val luminance = 0.299f * red + 0.587f * green + 0.114f * blue
                val spread = maxOf(red, green, blue) - minOf(red, green, blue)
                total++
                if (spread <= 42 && luminance in 75f..205f) grayCount++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && grayCount.toFloat() / total >= 0.28f
    }

    private fun createContrastBitmap(source: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(result)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            val matrix = android.graphics.ColorMatrix().apply { setSaturation(0f) }
            val contrast = 1.35f
            val brightness = -24f
            val values = floatArrayOf(
                contrast, 0f, 0f, 0f, brightness,
                0f, contrast, 0f, 0f, brightness,
                0f, 0f, contrast, 0f, brightness,
                0f, 0f, 0f, 1f, 0f
            )
            colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(values))
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return result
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

    private fun detectCardCrop(bitmap: Bitmap): Pair<Float, Float>? {
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 40) return null
        val width = bitmap.width
        val height = bitmap.height
        val startY = (height * 0.28f).roundToInt().coerceIn(0, height - 1)
        val endY = (height * 0.72f).roundToInt().coerceIn(startY + 1, height)
        val stepX = (width / 24).coerceAtLeast(1)
        val stepY = ((endY - startY) / 18).coerceAtLeast(1)
        var total = 0
        var brightCount = 0
        var darkCount = 0
        var y = startY
        while (y < endY) {
            var x = stepX
            while (x < width - stepX) {
                val pixel = bitmap.getPixel(x, y)
                val luminance = 0.299f * android.graphics.Color.red(pixel) +
                    0.587f * android.graphics.Color.green(pixel) +
                    0.114f * android.graphics.Color.blue(pixel)
                total++
                if (luminance >= 195f) brightCount++
                if (luminance <= 120f) darkCount++
                x += stepX
            }
            y += stepY
        }
        if (total == 0) return null
        val brightRatio = brightCount.toFloat() / total
        val darkRatio = darkCount.toFloat() / total
        return when {
            brightRatio >= WHITE_CARD_BRIGHT_RATIO -> 0.28f to 0.36f
            darkRatio >= DARK_CARD_DARK_RATIO -> 0.34f to 0.38f
            else -> null
        }
    }

    private fun isDarkCardRegion(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 40) return false
        val width = bitmap.width
        val height = bitmap.height
        val stepX = (width / 24).coerceAtLeast(1)
        val stepY = (height / 18).coerceAtLeast(1)
        val startY = (height * 0.12f).toInt()
        val endY = (height * 0.92f).toInt()
        var total = 0
        var darkCount = 0
        var y = startY
        while (y < endY) {
            var x = stepX
            while (x < width - stepX) {
                val pixel = bitmap.getPixel(x, y)
                val luminance = 0.299f * android.graphics.Color.red(pixel) +
                    0.587f * android.graphics.Color.green(pixel) +
                    0.114f * android.graphics.Color.blue(pixel)
                total++
                if (luminance <= 120f) darkCount++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && darkCount.toFloat() / total >= DARK_CARD_DARK_RATIO
    }

    private fun isOrderCardRegion(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled) return false
        val width = bitmap.width
        val height = bitmap.height
        val stepX = (width / 24).coerceAtLeast(1)
        val stepY = (height / 18).coerceAtLeast(1)
        val startY = (height * 0.12f).toInt()
        val endY = (height * 0.92f).toInt()
        var total = 0
        var brightCount = 0
        var darkCount = 0
        var grayCount = 0

        var y = startY
        while (y < endY) {
            var x = stepX
            while (x < width - stepX) {
                val pixel = bitmap.getPixel(x, y)
                val red = android.graphics.Color.red(pixel)
                val green = android.graphics.Color.green(pixel)
                val blue = android.graphics.Color.blue(pixel)
                val luminance = 0.299f * red + 0.587f * green + 0.114f * blue
                val spread = maxOf(red, green, blue) - minOf(red, green, blue)
                total++
                if (luminance >= 195f) brightCount++
                if (luminance <= 120f) darkCount++
                if (spread <= 42 && luminance in 75f..205f) grayCount++
                x += stepX
            }
            y += stepY
        }
        if (total == 0) return false
        val brightRatio = brightCount.toFloat() / total
        val darkRatio = darkCount.toFloat() / total
        val grayRatio = grayCount.toFloat() / total
        return brightRatio >= WHITE_CARD_BRIGHT_RATIO ||
            darkRatio >= DARK_CARD_DARK_RATIO ||
            grayRatio >= 0.28f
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

    private fun saveCroppedScreenshot(context: Context, bitmap: Bitmap): File? {
        val dir = File(context.filesDir, "screenshots").apply { mkdirs() }
        val file = File(dir, "crop_${System.currentTimeMillis()}.jpg")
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

    private fun parseStackedDistanceKm(rawText: String): Double {
        val match = Regex(
            """(?<!\d)(\d{1,2}(?:[.,．。·]\d+)?|\d{1,2})\s*(?:km|公里)""",
            RegexOption.IGNORE_CASE
        ).find(rawText) ?: return 0.0
        val valueText = match.groupValues[1]
        // 兩位數整數（例如 14）或前導 0（例如 04）視為小數點可能遺失，不採用。
        if (!valueText.any { it in ".,．。·" } &&
            (valueText.length > 1 || valueText.toIntOrNull()?.let { it > 5 } == true)
        ) return 0.0
        val normalized = valueText.replace(',', '.')
            .replace('．', '.').replace('。', '.').replace('·', '.')
        return normalized.toDoubleOrNull()?.takeIf { it in 0.0..5.0 } ?: 0.0
    }

    private fun parseIndependentDistanceKm(rawText: String): Double {
        val match = Regex(
            """(?<!\d)(\d{1,2}(?:[.,．。·]\d+)?|\d{1,2})\s*(?:km|公里)""",
            RegexOption.IGNORE_CASE
        ).find(rawText) ?: return 0.0
        val valueText = match.groupValues[1]
        val normalized = valueText.replace(',', '.')
            .replace('．', '.').replace('。', '.').replace('·', '.')
        val parsed = normalized.toDoubleOrNull() ?: return 0.0

        // 10～70 或 10.0～70.0 可能是小數點遺失／位移，例如 21.0 還原為 2.1。
        val corrected = if (parsed >= 10.0 && parsed <= 70.0) parsed / 10.0 else parsed
        return corrected.takeIf { it in 0.0..7.0 } ?: 0.0
    }

    private fun buildOrderFromText(rawText: String, diskPath: String): DeliveryOrder {
        val now = System.currentTimeMillis()
        val hasPlus = rawText.contains("+") || rawText.contains("＋")
        val hasCashPayment = Regex("現金付款|現金").containsMatchIn(rawText)

        val orderId = Regex("""(?:ORD|#|單號)?[-_: ]?([A-Za-z0-9]{5,})""")
            .find(rawText)?.groupValues?.get(1)
            ?.let { "OCR_$it" }
            ?: "OCR_$now"

        val fare = Regex("""(?:NT\$|\$|資費|預估|報酬)?\s*[:：]?\s*(\d{2,4})(?:\s*元)?""")
            .find(rawText)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

        val distanceKm = if (hasPlus) {
            parseStackedDistanceKm(rawText)
        } else {
            parseIndependentDistanceKm(rawText)
        }

        val ocrMinutes = Regex("""(?i)(?:\+\s*)?(\d{1,2}(?:\.\d+)?)\s*(?:分鐘|min(?:ute)?s?)""")
            .find(rawText)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it in 0.0..60.0 }
        val bonusLine = rawText.lineSequence().firstOrNull { it.contains("加成") }.orEmpty()
        val bonusAmount = Regex("""(?:加成[^\d$]{0,8}\$?\s*|\$\s*)(\d{1,4}(?:\.\d{1,2})?)""")
            .find(bonusLine)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0.0 }


        return DeliveryOrder(
            orderId = orderId,
            groupId = "",
            isStacked = hasPlus,
            storeName = "",
            fare = fare,
            distanceKm = distanceKm,
            ocrMinutes = ocrMinutes,
            bonusAmount = bonusAmount,
            cashCollected = 0.0,
            hasCashPayment = hasCashPayment,
            screenshotPath = diskPath,
            createdAtMs = now
        )
    }
}
