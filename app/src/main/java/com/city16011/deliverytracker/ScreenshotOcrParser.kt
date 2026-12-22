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

            // 依卡片明暗選擇裁切位置：白卡 28%/36%，黑卡 34%/38%。
            val cardCrop = detectCardCrop(source)
            if (cardCrop == null) {
                source.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("無法判斷小白卡／小黑卡位置")))
                return
            }
            val cropLeft = 0.coerceIn(0, width - 1)
            val cropWidth = width.coerceIn(cropLeft + 1, width)
            val cropTop = (height * cardCrop.first).roundToInt()
            val requestedCropHeight = (height * cardCrop.second).roundToInt()
            if (cropTop !in 0 until height ||
                requestedCropHeight < 40 ||
                cropTop + requestedCropHeight > height
            ) {
                source.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("裁切範圍超出圖片，已安全略過")))
                return
            }
            val cropHeight = requestedCropHeight.coerceIn(40, height - cropTop)

            if (cropWidth < 32 || cropHeight < 40) {
                source.recycle()
                runCatching { savedFile.delete() }
                postResult(mainHandler, onComplete, Result.failure(IllegalStateException("裁剪區域太小，略過辨識")))
                return
            }

            val cropBitmap = Bitmap.createBitmap(source, cropLeft, cropTop, cropWidth, cropHeight)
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
                val parsed = buildOrderFromText(raw, croppedPath)
                releaseBitmaps(cropped!!, target!!)
                postResult(mainHandler, onComplete) {
                    store.upsertOrder(parsed)
                    OcrParseResult(order = parsed, rawText = raw)
                }
            }
            .addOnFailureListener { err ->
                // OCR 失敗時仍保留裁剪後的訂單卡圖片，供主頁預覽。
                val fallback = buildOrderFromText("", croppedPath)
                releaseBitmaps(cropped!!, target!!)
                postResult(mainHandler, onComplete) {
                    store.upsertOrder(fallback)
                    Result.failure<OcrParseResult>(err).getOrThrow()
                }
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
        if (total == 0) return false
        val brightRatio = brightCount.toFloat() / total
        val darkRatio = darkCount.toFloat() / total
        return brightRatio >= WHITE_CARD_BRIGHT_RATIO ||
            darkRatio >= DARK_CARD_DARK_RATIO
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

    private fun buildOrderFromText(rawText: String, diskPath: String): DeliveryOrder {
        val now = System.currentTimeMillis()
        val hasPlus = rawText.contains("+") || rawText.contains("＋")

        val orderId = Regex("""(?:ORD|#|單號)?[-_: ]?([A-Za-z0-9]{5,})""")
            .find(rawText)?.groupValues?.get(1)
            ?.let { "OCR_$it" }
            ?: "OCR_$now"

        val fare = Regex("""(?:NT\$|\$|資費|預估|報酬)?\s*[:：]?\s*(\d{2,4})(?:\s*元)?""")
            .find(rawText)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

        val distanceKm = Regex("""(\d+(?:\.\d+)?)\s*(?:km|KM|公里)""")
            .find(rawText.lowercase(Locale.ROOT))?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0


        return DeliveryOrder(
            orderId = orderId,
            groupId = "",
            isStacked = hasPlus,
            storeName = "",
            fare = fare,
            distanceKm = distanceKm,
            cashCollected = 0.0,
            screenshotPath = diskPath,
            createdAtMs = now
        )
    }
}
