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

    /** 專法差額使用的單筆服務時間；統計接單總時間直接共用，不另算一套。 */
    fun calcOrderServiceDurationMs(
        order: DeliveryOrder,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val startMs = order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs
        val endMs = if (order.isCompleted && order.deliveredAtMs > 0L) {
            order.deliveredAtMs
        } else {
            nowMs
        }
        return (endMs - startMs).coerceAtLeast(0L)
    }

    /** 單筆專法差額：依夾疊筆數選法定分鐘單價，但每筆各自計時、各自扣基本報酬。 */
    fun calcOrderLawDiff(
        order: DeliveryOrder,
        config: LawConfig,
        nowMs: Long = System.currentTimeMillis(),
        groupOrderCount: Int = if (order.isStacked) 2 else 1
    ): Double {
        val serviceMinutes = calcOrderServiceDurationMs(order, nowMs) / 60_000.0
        val orderCount = max(groupOrderCount, if (order.isStacked) 2 else 1).coerceIn(1, 6)
        val perMinuteRate = when (orderCount) {
            1 -> 4.08
            2 -> 5.30
            3 -> 6.90
            4 -> 7.75
            5 -> 8.58
            else -> 9.39
        }
        val legalMinimum = max(45.0, perMinuteRate * serviceMinutes)
        // fare 僅作為單筆基本報酬；小費、加成、獎勵及手動收現均不參與。
        return max(0.0, legalMinimum - order.fare.coerceAtLeast(0.0))
    }

    /** 總累計專法差額 = settledLawDiffTotal + sum(activeLawDiffMap)，送達不歸零 */
    fun calcTotalLawDiffBadge(store: OrderStore): Int {
        val config = store.getLawConfig()
        val activeOrders = store.getActiveOrders()
        val allOrders = store.getAllOrders()
        val activeSum = activeOrders.sumOf { order ->
            val groupCount = allOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            calcOrderLawDiff(order, config, groupOrderCount = groupCount)
        }
        return (store.settledLawDiffTotal + activeSum).roundToInt().coerceIn(0, 9999)
    }

    /** 淨額 = 總額 - 手動收取現金（負數紅字、正數藍字） */
    fun calcNetIncome(orders: List<DeliveryOrder>): Double =
        orders.sumOf { it.fare + (it.bonusAmount ?: 0.0) } - orders.sumOf { it.cashCollected }

    /** 統計頁今 / 週 / 月彙總 */
    fun summarize(orders: List<DeliveryOrder>, config: LawConfig): PeriodStats {
        val gross = orders.sumOf { it.fare + (it.bonusAmount ?: 0.0) }
        val cash = orders.sumOf { it.cashCollected }
        return PeriodStats(
            orderCount = orders.size,
            grossFare = gross,
            cashCollected = cash,
            netIncome = gross - cash,
            totalKm = orders.sumOf { it.distanceKm },
            totalLawDiff = orders.sumOf { order ->
                val groupCount = orders.count {
                    if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
                }
                calcOrderLawDiff(order, config, groupOrderCount = groupCount)
            }
        )
    }
}
