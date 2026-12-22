package com.city16011.deliverytracker

import kotlin.math.max
import kotlin.math.roundToInt

data class PeriodStats(
    val orderCount: Int,
    val grossFare: Double,
    val cashCollected: Double,
    val netIncome: Double, // < 0 紅色, >= 0 藍色
    val totalKm: Double,
    val totalLawDiff: Double
)

object DiffEngine {

    /** 每公里單價 */
    fun calcRatePerKm(order: DeliveryOrder): Double =
        if (order.distanceKm > 0.0) order.fare / order.distanceKm else 0.0

    /** >= 18 為綠色達標，否則紅色 */
    fun isRateGreen(order: DeliveryOrder, config: LawConfig): Boolean =
        calcRatePerKm(order) >= config.kmGreenThreshold

    /** 單筆專法差額：只比較單筆基本報酬與依該筆實際服務時間計算的法定最低保障。 */
    fun calcOrderLawDiff(
        order: DeliveryOrder,
        config: LawConfig,
        nowMs: Long = System.currentTimeMillis()
    ): Double {
        val startMs = order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs
        val endMs = if (order.isCompleted && order.deliveredAtMs > 0L) {
            order.deliveredAtMs
        } else {
            nowMs
        }
        val serviceMs = (endMs - startMs).coerceAtLeast(0L)
        val hourlyMinimum = config.minHourlyWage.coerceAtLeast(0.0) * serviceMs / 3_600_000.0
        val legalMinimum = max(45.0, hourlyMinimum)
        // fare 是訂單基本報酬；小費、加成、獎勵及手動收現均不參與差額計算。
        return max(0.0, legalMinimum - order.fare.coerceAtLeast(0.0))
    }

    /** 總累計專法差額 = settledLawDiffTotal + sum(activeLawDiffMap)，送達不歸零 */
    fun calcTotalLawDiffBadge(store: OrderStore): Int {
        val config = store.getLawConfig()
        val activeSum = store.getActiveOrders().sumOf { calcOrderLawDiff(it, config) }
        return (store.settledLawDiffTotal + activeSum).roundToInt().coerceIn(0, 9999)
    }

    /** 淨額 = 總額 - 手動收取現金（負數紅字、正數藍字） */
    fun calcNetIncome(orders: List<DeliveryOrder>): Double =
        orders.sumOf { it.fare } - orders.sumOf { it.cashCollected }

    /** 統計頁今 / 週 / 月彙總 */
    fun summarize(orders: List<DeliveryOrder>, config: LawConfig): PeriodStats {
        val gross = orders.sumOf { it.fare }
        val cash = orders.sumOf { it.cashCollected }
        return PeriodStats(
            orderCount = orders.size,
            grossFare = gross,
            cashCollected = cash,
            netIncome = gross - cash,
            totalKm = orders.sumOf { it.distanceKm },
            totalLawDiff = orders.sumOf { calcOrderLawDiff(it, config) }
        )
    }
}
