package com.city16011.deliverytracker

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class LawConfig(
    val minHourlyWage: Double = 190.0,
    val basePerOrder: Double = 45.0,
    val stackedSecondOrderRate: Double = 0.7,
    val kmGreenThreshold: Double = 18.0
)

data class DeliveryOrder(
    val orderId: String,
    val groupId: String,
    val isStacked: Boolean,
    val storeName: String,
    val fare: Double,
    val distanceKm: Double,
    val cashCollected: Double = 0.0, // 手動輸入，絕不走 OCR
    val hasCashPayment: Boolean = false, // OCR 現金提示
    val screenshotPath: String = "",
    val createdAtMs: Long,
    val pickedUpAtMs: Long = 0L,
    val deliveredAtMs: Long = 0L,
    val isCompleted: Boolean = false,
    val isCancelled: Boolean = false,
    val displayOrderId: String = "",
    val timerStartedAtMs: Long = createdAtMs,
    val ocrMinutes: Double? = null,
    val bonusAmount: Double? = null
)

data class BiweeklyPeriod(
    val periodId: String,
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val orderCount: Int,
    val totalFare: Double,
    val onlineHours: Double,
    val lawDiffAmount: Double,
    val isSettled: Boolean,
    val uePaidAmount: Double? = null
)

class OrderStore(private val context: Context) {

    private val ordersFile = File(context.filesDir, "orders_ssot.json")
    private val ordersAtomicFile = AtomicFile(ordersFile)
    private val periodsFile = File(context.filesDir, "biweekly_periods.json")
    private val prefs = context.getSharedPreferences("delivery_tracker_prefs", Context.MODE_PRIVATE)

    private val orders = sharedOrders
    private val periods = ArrayList<BiweeklyPeriod>()

    var settledLawDiffTotal: Double
        get() = Double.fromBits(prefs.getLong("settled_law_diff_total", 0L))
        set(value) = prefs.edit().putLong("settled_law_diff_total", value.toRawBits()).apply()

    init {
        loadFromDisk()
        pruneOlderThanThreeMonths()
    }

    fun getLawConfig(): LawConfig = LawConfig(
        minHourlyWage = prefs.getFloat("min_hourly_wage", 190f).toDouble(),
        basePerOrder = prefs.getFloat("base_per_order", 45f).toDouble(),
        stackedSecondOrderRate = prefs.getFloat("stacked_rate", 0.7f).toDouble(),
        kmGreenThreshold = prefs.getFloat("km_green_threshold", 18f).toDouble()
    )

    fun saveLawConfig(config: LawConfig) {
        prefs.edit()
            .putFloat("min_hourly_wage", config.minHourlyWage.toFloat())
            .putFloat("base_per_order", config.basePerOrder.toFloat())
            .putFloat("stacked_rate", config.stackedSecondOrderRate.toFloat())
            .putFloat("km_green_threshold", config.kmGreenThreshold.toFloat())
            .apply()
    }

    /** 單一主鍵寫入，空值絕不覆蓋既有非空資料；偵測 '+' 自動歸入同組夾疊單 */
    fun upsertOrder(incoming: DeliveryOrder) {
        if (incoming.orderId.isBlank()) return
        val existing = orders[incoming.orderId]
        val hasPlus = incoming.isStacked || incoming.storeName.contains("+") || incoming.orderId.contains("+")
        val resolvedGroupId = when {
            incoming.groupId.isNotBlank() -> incoming.groupId
            existing?.groupId?.isNotBlank() == true -> existing.groupId
            hasPlus -> findRecentActiveGroupId(incoming.createdAtMs) ?: "GRP_${incoming.createdAtMs}"
            else -> incoming.orderId
        }

        val merged = DeliveryOrder(
            orderId = incoming.orderId,
            groupId = resolvedGroupId,
            isStacked = incoming.isStacked || hasPlus || (existing?.isStacked == true),
            storeName = incoming.storeName.ifBlank { existing?.storeName ?: "" },
            fare = if (incoming.fare > 0.0) incoming.fare else (existing?.fare ?: 0.0),
            distanceKm = if (incoming.distanceKm > 0.0) incoming.distanceKm else (existing?.distanceKm ?: 0.0),
            ocrMinutes = incoming.ocrMinutes ?: existing?.ocrMinutes,
            bonusAmount = incoming.bonusAmount ?: existing?.bonusAmount,
            cashCollected = existing?.cashCollected ?: incoming.cashCollected,
            hasCashPayment = incoming.hasCashPayment || (existing?.hasCashPayment == true),
            screenshotPath = incoming.screenshotPath.ifBlank { existing?.screenshotPath ?: "" },
            createdAtMs = existing?.createdAtMs ?: incoming.createdAtMs,
            pickedUpAtMs = if (incoming.pickedUpAtMs > 0L) incoming.pickedUpAtMs else (existing?.pickedUpAtMs ?: 0L),
            deliveredAtMs = if (incoming.deliveredAtMs > 0L) incoming.deliveredAtMs else (existing?.deliveredAtMs ?: 0L),
            isCompleted = incoming.isCompleted || (existing?.isCompleted == true),
            isCancelled = incoming.isCancelled || (existing?.isCancelled == true),
            displayOrderId = incoming.displayOrderId.ifBlank { existing?.displayOrderId ?: incoming.orderId },
            timerStartedAtMs = existing?.timerStartedAtMs ?: incoming.createdAtMs
        )
        orders[merged.orderId] = merged
        saveOrdersToDisk()
    }

    /** 同組兩張圖卡整包互換；orderId 保留作內部主鍵，displayOrderId 隨辨識資料移動。 */
    fun swapOrderScreenshots(firstOrderId: String, secondOrderId: String): Boolean {
        if (firstOrderId == secondOrderId) return false
        val first = orders[firstOrderId] ?: return false
        val second = orders[secondOrderId] ?: return false
        if (first.isCompleted || first.isCancelled || second.isCompleted || second.isCancelled) return false
        if (first.groupId != second.groupId) return false
        if (first.screenshotPath.isBlank() || second.screenshotPath.isBlank()) return false
        if (!File(first.screenshotPath).isFile || !File(second.screenshotPath).isFile) return false

        orders[firstOrderId] = first.copy(
            displayOrderId = second.displayOrderId.ifBlank { second.orderId },
            storeName = second.storeName,
            isStacked = second.isStacked,
            fare = second.fare,
            distanceKm = second.distanceKm,
            ocrMinutes = second.ocrMinutes,
            bonusAmount = second.bonusAmount,
            cashCollected = second.cashCollected,
            screenshotPath = second.screenshotPath,
            timerStartedAtMs = second.timerStartedAtMs,
            pickedUpAtMs = second.pickedUpAtMs,
            deliveredAtMs = second.deliveredAtMs,
            isCompleted = second.isCompleted,
            isCancelled = second.isCancelled
        )
        orders[secondOrderId] = second.copy(
            displayOrderId = first.displayOrderId.ifBlank { first.orderId },
            storeName = first.storeName,
            isStacked = first.isStacked,
            fare = first.fare,
            distanceKm = first.distanceKm,
            ocrMinutes = first.ocrMinutes,
            bonusAmount = first.bonusAmount,
            cashCollected = first.cashCollected,
            screenshotPath = first.screenshotPath,
            timerStartedAtMs = first.timerStartedAtMs,
            pickedUpAtMs = first.pickedUpAtMs,
            deliveredAtMs = first.deliveredAtMs,
            isCompleted = first.isCompleted,
            isCancelled = first.isCancelled
        )
        saveOrdersToDisk()
        return true
    }

    /** 手動輸入收取現金（不走 OCR） */
    fun updateManualCash(orderId: String, cash: Double) {
        val target = orders[orderId] ?: return
        orders[orderId] = target.copy(cashCollected = cash.coerceAtLeast(0.0))
        saveOrdersToDisk()
    }

    /** 取消訂單：標記取消，不列入進行中與送達統計。 */
    fun cancelOrder(orderId: String) {
        val target = orders[orderId] ?: return
        if (target.isCompleted || target.isCancelled) return
        deleteOrderScreenshot(target)
        orders[orderId] = target.copy(isCancelled = true, screenshotPath = "")
        saveOrdersToDisk()
        onOrderRemoved?.invoke(orderId)
    }

    /** 切換取餐狀態：待取餐與已取餐可由主頁同一按鈕切換。 */
    fun togglePickedUp(orderId: String, nowMs: Long = System.currentTimeMillis()) {
        val target = orders[orderId] ?: return
        if (target.isCompleted || target.isCancelled) return
        orders[orderId] = target.copy(pickedUpAtMs = if (target.pickedUpAtMs > 0L) 0L else nowMs)
        saveOrdersToDisk()
    }

    /** 保留原本標記取餐入口，避免其他既有呼叫受影響。 */
    fun markPickedUp(orderId: String, nowMs: Long = System.currentTimeMillis()) {
        val target = orders[orderId] ?: return
        if (target.isCompleted || target.isCancelled || target.pickedUpAtMs > 0L) return
        orders[orderId] = target.copy(pickedUpAtMs = nowMs)
        saveOrdersToDisk()
    }

    /** 送達結算：將該單差額累加至 settledLawDiffTotal（不歸零）並標記完成 */
    fun markDelivered(orderId: String, nowMs: Long = System.currentTimeMillis()) {
        val target = orders[orderId] ?: return
        if (target.isCompleted) return
        val groupOrderCount = orders.values.count {
            !it.isCancelled && if (target.groupId.isBlank()) {
                it.orderId == target.orderId
            } else {
                it.groupId == target.groupId
            }
        }
        val diff = DiffEngine.calcOrderLawDiff(target, getLawConfig(), nowMs, groupOrderCount)
        settledLawDiffTotal += diff
        // 送達後保留該單原有 OCR 圖片路徑，供完成頁縮圖使用。
        orders[orderId] = target.copy(isCompleted = true, deliveredAtMs = nowMs)
        saveOrdersToDisk()
        onOrderRemoved?.invoke(orderId)
    }

    private fun deleteOrderScreenshot(order: DeliveryOrder) {
        if (order.screenshotPath.isNotBlank()) {
            runCatching { File(order.screenshotPath).delete() }
        }
    }

    fun getActiveOrders(): List<DeliveryOrder> =
        orders.values.filter { !it.isCompleted && !it.isCancelled }.sortedBy { it.createdAtMs }

    fun getActiveOrderCount(): Int = orders.values.count { !it.isCompleted && !it.isCancelled }

    fun getAllOrders(): List<DeliveryOrder> = orders.values.filter { !it.isCancelled }

    /** 完成頁：取得指定日期（yyyy-MM-dd）已結算訂單（僅限近 3 個月內） */
    fun getCompletedOrdersByDate(dateKey: String): List<DeliveryOrder> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
        return orders.values.filter {
            it.isCompleted && !it.isCancelled && fmt.format(Date(it.deliveredAtMs.takeIf { t -> t > 0 } ?: it.createdAtMs)) == dateKey
        }.sortedByDescending { it.deliveredAtMs }
    }

    /** 完成頁：取得近 3 個月內有完成單的日期摘要 */
    fun getCompletedDateSummaryMap(): Map<String, List<DeliveryOrder>> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
        return orders.values
            .filter { it.isCompleted && !it.isCancelled }
            .groupBy { fmt.format(Date(it.deliveredAtMs.takeIf { t -> t > 0 } ?: it.createdAtMs)) }
    }

    /** 統計頁抽屜式雙週結算：只保留「當期」與「上期」共 2 期 */
    fun getDrawerBiweeklyPeriods(): List<BiweeklyPeriod> =
        periods.filter { !it.isSettled }.take(2)

    /** 統計頁下方已結算：固定保留最近 4 期 */
    fun getSettledBiweeklyPeriods(): List<BiweeklyPeriod> =
        periods.filter { it.isSettled }.take(4)

    fun upsertBiweeklyPeriod(period: BiweeklyPeriod) {
        periods.removeAll { it.periodId == period.periodId }
        periods.add(0, period)
        val activeTwo = periods.filter { !it.isSettled }.take(2)
        val settledFour = periods.filter { it.isSettled }.take(4)
        periods.clear()
        periods.addAll(activeTwo)
        periods.addAll(settledFour)
        savePeriodsToDisk()
    }

    /** 完成明細自動保留 3 個月（90 天），逾期連同磁碟截圖一併清理 */
    fun pruneOlderThanThreeMonths(nowMs: Long = System.currentTimeMillis()) {
        val cutoffMs = nowMs - 90L * 24 * 60 * 60 * 1000
        val expiredIds = orders.values
            .filter { it.isCompleted && (it.deliveredAtMs.takeIf { t -> t > 0 } ?: it.createdAtMs) < cutoffMs }
            .map { it.orderId }
        if (expiredIds.isEmpty()) return
        expiredIds.forEach { id ->
            val removed = orders.remove(id)
            if (!removed?.screenshotPath.isNullOrBlank()) {
                runCatching { File(removed!!.screenshotPath).delete() }
            }
        }
        saveOrdersToDisk()
    }

    fun replaceAllFromRestore(restoredOrders: List<DeliveryOrder>, restoredPeriods: List<BiweeklyPeriod>, settledDiff: Double) {
        orders.clear()
        restoredOrders.forEach { orders[it.orderId] = it }
        periods.clear()
        periods.addAll(restoredPeriods.filter { !it.isSettled }.take(2))
        periods.addAll(restoredPeriods.filter { it.isSettled }.take(4))
        settledLawDiffTotal = settledDiff
        saveOrdersToDisk()
        savePeriodsToDisk()
    }

    companion object {
        // MainActivity 與 OverlayService 共用同一份記憶體訂單狀態；兩者都在主執行緒操作。
        private val sharedOrders = LinkedHashMap<String, DeliveryOrder>()
        var onOrderRemoved: ((String) -> Unit)? = null
    }

    private fun findRecentActiveGroupId(nowMs: Long): String? =
        orders.values.lastOrNull { !it.isCompleted && (nowMs - it.createdAtMs) <= 20 * 60 * 1000 }?.groupId

    private fun saveOrdersToDisk() {
        val arr = JSONArray()
        orders.values.forEach { o ->
            arr.put(JSONObject().apply {
                put("orderId", o.orderId)
                put("groupId", o.groupId)
                put("isStacked", o.isStacked)
                put("storeName", o.storeName)
                put("fare", o.fare)
                put("distanceKm", o.distanceKm)
                o.ocrMinutes?.let { put("ocrMinutes", it) }
                o.bonusAmount?.let { put("bonusAmount", it) }
                put("cashCollected", o.cashCollected)
                put("hasCashPayment", o.hasCashPayment)
                put("screenshotPath", o.screenshotPath)
                put("createdAtMs", o.createdAtMs)
                put("pickedUpAtMs", o.pickedUpAtMs)
                put("deliveredAtMs", o.deliveredAtMs)
                put("isCompleted", o.isCompleted)
                put("isCancelled", o.isCancelled)
                put("displayOrderId", o.displayOrderId)
                put("timerStartedAtMs", o.timerStartedAtMs)
            })
        }
        val bytes = arr.toString().toByteArray(Charsets.UTF_8)
        var output: java.io.FileOutputStream? = null
        try {
            output = ordersAtomicFile.startWrite()
            output.write(bytes)
            ordersAtomicFile.finishWrite(output)
        } catch (error: Exception) {
            output?.let { ordersAtomicFile.failWrite(it) }
            throw error
        }
    }

    private fun savePeriodsToDisk() {
        val arr = JSONArray()
        periods.forEach { p ->
            arr.put(JSONObject().apply {
                put("periodId", p.periodId)
                put("label", p.label)
                put("startMs", p.startMs)
                put("endMs", p.endMs)
                put("orderCount", p.orderCount)
                put("totalFare", p.totalFare)
                put("onlineHours", p.onlineHours)
                put("lawDiffAmount", p.lawDiffAmount)
                p.uePaidAmount?.let { put("uePaidAmount", it) }
                put("isSettled", p.isSettled)
            })
        }
        periodsFile.writeText(arr.toString())
    }

    private fun loadFromDisk() {
        if (ordersFile.exists()) {
            runCatching {
                val arr = JSONArray(ordersAtomicFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val o = DeliveryOrder(
                        orderId = obj.getString("orderId"),
                        groupId = obj.optString("groupId", obj.getString("orderId")),
                        isStacked = obj.optBoolean("isStacked", false),
                        storeName = obj.optString("storeName", ""),
                        fare = obj.optDouble("fare", 0.0),
                        distanceKm = obj.optDouble("distanceKm", 0.0),
                        ocrMinutes = if (obj.has("ocrMinutes") && !obj.isNull("ocrMinutes")) obj.optDouble("ocrMinutes") else null,
                        bonusAmount = if (obj.has("bonusAmount") && !obj.isNull("bonusAmount")) obj.optDouble("bonusAmount") else null,
                        cashCollected = obj.optDouble("cashCollected", 0.0),
                        hasCashPayment = obj.optBoolean("hasCashPayment", false),
                        screenshotPath = obj.optString("screenshotPath", ""),
                        createdAtMs = obj.optLong("createdAtMs", 0L),
                        pickedUpAtMs = obj.optLong("pickedUpAtMs", 0L),
                        deliveredAtMs = obj.optLong("deliveredAtMs", 0L),
                        isCompleted = obj.optBoolean("isCompleted", false),
                        isCancelled = obj.optBoolean("isCancelled", false),
                        displayOrderId = obj.optString("displayOrderId", obj.getString("orderId")),
                        timerStartedAtMs = obj.optLong("timerStartedAtMs", obj.optLong("createdAtMs", 0L))
                    )
                    orders[o.orderId] = o
                }
            }
        }
        if (periodsFile.exists()) {
            runCatching {
                val arr = JSONArray(periodsFile.readText())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    periods.add(
                        BiweeklyPeriod(
                            periodId = obj.getString("periodId"),
                            label = obj.getString("label"),
                            startMs = obj.optLong("startMs", 0L),
                            endMs = obj.optLong("endMs", 0L),
                            orderCount = obj.optInt("orderCount", 0),
                            totalFare = obj.optDouble("totalFare", 0.0),
                            onlineHours = obj.optDouble("onlineHours", 0.0),
                            lawDiffAmount = obj.optDouble("lawDiffAmount", 0.0),
                            isSettled = obj.optBoolean("isSettled", false),
                            uePaidAmount = if (obj.has("uePaidAmount") && !obj.isNull("uePaidAmount")) obj.optDouble("uePaidAmount") else null
                        )
                    )
                }
            }
        }
    }
}
