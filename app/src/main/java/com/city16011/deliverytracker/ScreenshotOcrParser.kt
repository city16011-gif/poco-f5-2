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

data class OcrParseResult(
    val order: DeliveryOrder,
    val rawText: String
)

object ScreenshotOcrParser {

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

        val bitmap = BitmapFactory.decodeFile(savedFile.absolutePath)
        if (bitmap == null) {
            postResult(mainHandler, onComplete, Result.failure(IllegalStateException("截圖解碼失敗")))
            return
        }

        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val raw = visionText.text.orEmpty()
                val parsed = buildOrderFromText(raw, savedFile.absolutePath)
                postResult(mainHandler, onComplete) {
                    store.upsertOrder(parsed)
                    OcrParseResult(order = parsed, rawText = raw)
                }
            }
            .addOnFailureListener { err ->
                // 即使 OCR 失敗，仍保留磁碟截圖路徑，避免空值覆蓋既有紀錄
                val fallback = buildOrderFromText("", savedFile.absolutePath)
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
        val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val hasPlus = rawText.contains("+") || rawText.contains("＋")

        val orderId = Regex("""(?:ORD|#|單號)?[-_: ]?([A-Za-z0-9]{5,})""")
            .find(rawText)?.groupValues?.get(1)
            ?.let { "OCR_$it" }
            ?: "OCR_$now"

        val fare = Regex("""(?:NT\$|\$|資費|預估|報酬)?\s*[:：]?\s*(\d{2,4})(?:\s*元)?""")
            .find(rawText)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

        val distanceKm = Regex("""(\d+(?:\.\d+)?)\s*(?:km|KM|公里)""")
            .find(rawText.lowercase(Locale.ROOT))?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

        val storeName = lines.firstOrNull { line ->
            !line.contains("公里") &&
                !line.contains("km", ignoreCase = true) &&
                !line.matches(Regex("""^[\d\s.$+＋]+$"""))
        } ?: if (hasPlus) "+夾疊單" else ""

        return DeliveryOrder(
            orderId = orderId,
            groupId = "",
            isStacked = hasPlus,
            storeName = if (hasPlus && !storeName.contains("+")) "$storeName +" else storeName,
            fare = fare,
            distanceKm = distanceKm,
            cashCollected = 0.0,
            screenshotPath = diskPath,
            createdAtMs = now
        )
    }
}
