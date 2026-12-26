package com.city16011.deliverytracker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupManager(private val context: Context) {

    /** 明確還原路徑指引（設定頁直接顯示） */
    fun getRestoreGuidePath(): String =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DeliveryTrackerBackup").absolutePath

    fun getBackupDir(): File =
        File(getRestoreGuidePath()).apply { mkdirs() }

    /** 備份全部訂單、雙週期別、專法設定與磁碟截圖為 ZIP，完成後發送可點擊通知 */
    fun exportAllBackup(store: OrderStore): Result<File> = runCatching {
        val outDir = getBackupDir()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.TAIWAN).format(Date())
        val zipFile = File(outDir, "DeliveryTracker_Full_$stamp.zip")

        val stagingDir = File(context.cacheDir, "backup_staging_$stamp").apply { mkdirs() }
        val payload = JSONObject().apply {
            put("exportedAtMs", System.currentTimeMillis())
            put("settledLawDiffTotal", store.settledLawDiffTotal)
            val cfg = store.getLawConfig()
            put("lawConfig", JSONObject().apply {
                put("minHourlyWage", cfg.minHourlyWage)
                put("basePerOrder", cfg.basePerOrder)
                put("stackedSecondOrderRate", cfg.stackedSecondOrderRate)
                put("kmGreenThreshold", cfg.kmGreenThreshold)
            })
            val ordersArr = JSONArray()
            val imagesDir = File(stagingDir, "images").apply { mkdirs() }

            store.getAllOrders().forEach { o ->
                var relImg = ""
                if (o.screenshotPath.isNotBlank()) {
                    val src = File(o.screenshotPath)
                    if (src.exists() && src.isFile) {
                        val destImg = File(imagesDir, src.name)
                        src.copyTo(destImg, overwrite = true)
                        relImg = "images/${src.name}"
                    }
                }
                ordersArr.put(JSONObject().apply {
                    put("orderId", o.orderId)
                    put("groupId", o.groupId)
                    put("isStacked", o.isStacked)
                    put("storeName", o.storeName)
                    put("fare", o.fare)
                    put("distanceKm", o.distanceKm)
                    o.bonusAmount?.let { put("bonusAmount", it) }
                    put("cashCollected", o.cashCollected)
                    put("screenshotRelPath", relImg)
                    put("createdAtMs", o.createdAtMs)
                    put("pickedUpAtMs", o.pickedUpAtMs)
                    put("deliveredAtMs", o.deliveredAtMs)
                    put("isCompleted", o.isCompleted)
                })
            }
            put("orders", ordersArr)

            val periodsArr = JSONArray()
            (store.getDrawerBiweeklyPeriods() + store.getSettledBiweeklyPeriods()).forEach { p ->
                periodsArr.put(JSONObject().apply {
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
            put("periods", periodsArr)
        }

        File(stagingDir, "backup_data.json").writeText(payload.toString())
        zipDirectory(stagingDir, zipFile)
        stagingDir.deleteRecursively()

        notifyBackupCompleted(zipFile)
        zipFile
    }

    /** 從指定 ZIP 還原全部紀錄與圖片 */
    fun restoreFromZip(zipFile: File, store: OrderStore): Result<Int> = runCatching {
        require(zipFile.exists() && zipFile.isFile) { "找不到備份檔：${zipFile.absolutePath}" }

        val extractDir = File(context.cacheDir, "restore_${System.currentTimeMillis()}").apply { mkdirs() }
        unzipToDirectory(zipFile, extractDir)

        val jsonFile = File(extractDir, "backup_data.json")
        require(jsonFile.exists()) { "備份檔缺少 backup_data.json" }

        val root = JSONObject(jsonFile.readText())
        val appImagesDir = File(context.filesDir, "screenshots").apply { mkdirs() }

        val ordersArr = root.optJSONArray("orders") ?: JSONArray()
        val restoredOrders = ArrayList<DeliveryOrder>(ordersArr.length())
        for (i in 0 until ordersArr.length()) {
            val obj = ordersArr.getJSONObject(i)
            val relImg = obj.optString("screenshotRelPath", "")
            var diskPath = ""
            if (relImg.isNotBlank()) {
                val srcImg = File(extractDir, relImg)
                if (srcImg.exists()) {
                    val destImg = File(appImagesDir, srcImg.name)
                    srcImg.copyTo(destImg, overwrite = true)
                    diskPath = destImg.absolutePath
                }
            }
            restoredOrders.add(
                DeliveryOrder(
                    orderId = obj.getString("orderId"),
                    groupId = obj.optString("groupId", obj.getString("orderId")),
                    isStacked = obj.optBoolean("isStacked", false),
                    storeName = obj.optString("storeName", ""),
                    fare = obj.optDouble("fare", 0.0),
                    distanceKm = obj.optDouble("distanceKm", 0.0),
                    bonusAmount = if (obj.has("bonusAmount") && !obj.isNull("bonusAmount")) obj.optDouble("bonusAmount") else null,
                    cashCollected = obj.optDouble("cashCollected", 0.0),
                    screenshotPath = diskPath,
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    pickedUpAtMs = obj.optLong("pickedUpAtMs", 0L),
                    deliveredAtMs = obj.optLong("deliveredAtMs", 0L),
                    isCompleted = obj.optBoolean("isCompleted", false)
                )
            )
        }

        val periodsArr = root.optJSONArray("periods") ?: JSONArray()
        val restoredPeriods = ArrayList<BiweeklyPeriod>(periodsArr.length())
        for (i in 0 until periodsArr.length()) {
            val obj = periodsArr.getJSONObject(i)
            restoredPeriods.add(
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

        root.optJSONObject("lawConfig")?.let { cfg ->
            store.saveLawConfig(
                LawConfig(
                    minHourlyWage = cfg.optDouble("minHourlyWage", 190.0),
                    basePerOrder = cfg.optDouble("basePerOrder", 45.0),
                    stackedSecondOrderRate = cfg.optDouble("stackedSecondOrderRate", 0.7),
                    kmGreenThreshold = cfg.optDouble("kmGreenThreshold", 18.0)
                )
            )
        }

        val settledDiff = root.optDouble("settledLawDiffTotal", 0.0)
        store.replaceAllFromRestore(restoredOrders, restoredPeriods, settledDiff)
        // 還原時沿用懸浮球原本的當日累計方式：總結算差額扣除當日已完成訂單差額，
        // 作為當日基準，讓懸浮球顯示當日已累積值並繼續加總進行中訂單。
        val uberDay = Calendar.getInstance().apply {
            if (get(Calendar.HOUR_OF_DAY) < 4) add(Calendar.DAY_OF_YEAR, -1)
        }
        val uberDayKey = SimpleDateFormat("yyyyMMdd", Locale.TAIWAN).format(uberDay.time)
        val dayStart = (uberDay.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 4)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val restoredAllOrders = store.getAllOrders()
        val completedTodayDiff = restoredAllOrders.filter {
            it.isCompleted && !it.isCancelled && it.deliveredAtMs >= dayStart
        }.sumOf { order ->
            val groupCount = restoredAllOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId
                else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(
                order,
                store.getLawConfig(),
                groupOrderCount = groupCount
            )
        }
        val settledBaseline = (settledDiff - completedTodayDiff).coerceAtLeast(0.0)
        context.getSharedPreferences("overlay_badge_day", Context.MODE_PRIVATE).edit()
            .putString("uber_day_key", uberDayKey)
            .putLong("settled_baseline_bits", settledBaseline.toRawBits())
            .apply()
        extractDir.deleteRecursively()
        restoredOrders.size
    }

    /** 將兩份備份合併成一份 ZIP；第二份視為較新的備份。 */
    fun mergeBackupZips(firstZip: File, secondZip: File): Result<File> = runCatching {
        require(firstZip.exists() && firstZip.isFile) { "找不到第一份備份檔" }
        require(secondZip.exists() && secondZip.isFile) { "找不到第二份備份檔" }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.TAIWAN).format(Date())
        val firstDir = File(context.cacheDir, "merge_first_$stamp").apply { mkdirs() }
        val secondDir = File(context.cacheDir, "merge_second_$stamp").apply { mkdirs() }
        val mergedDir = File(context.cacheDir, "merge_output_$stamp").apply { mkdirs() }
        val outputZip = File(context.cacheDir, "merged_backup_$stamp.zip")

        try {
            unzipToDirectory(firstZip, firstDir)
            unzipToDirectory(secondZip, secondDir)

            val firstJson = File(firstDir, "backup_data.json")
            val secondJson = File(secondDir, "backup_data.json")
            require(firstJson.isFile) { "第一份備份缺少 backup_data.json" }
            require(secondJson.isFile) { "第二份備份缺少 backup_data.json" }

            val firstRoot = JSONObject(firstJson.readText())
            val secondRoot = JSONObject(secondJson.readText())
            val firstExportedAt = firstRoot.optLong("exportedAtMs", 0L)
            val secondExportedAt = secondRoot.optLong("exportedAtMs", 0L)
            require(firstExportedAt == 0L || secondExportedAt == 0L || firstExportedAt <= secondExportedAt) {
                "請先選較舊的備份，再選較新的備份"
            }
            val mergedImages = File(mergedDir, "images").apply { mkdirs() }
            val orderMap = LinkedHashMap<String, JSONObject>()

            listOf(firstRoot to firstDir, secondRoot to secondDir).forEachIndexed { backupIndex, pair ->
                val root = pair.first
                val sourceDir = pair.second
                val ordersArr = root.optJSONArray("orders") ?: JSONArray()
                for (i in 0 until ordersArr.length()) {
                    val order = JSONObject(ordersArr.getJSONObject(i).toString())
                    val orderId = order.optString("orderId").trim()
                    require(orderId.isNotBlank()) { "備份內有缺少訂單編號的資料" }

                    val oldRelPath = order.optString("screenshotRelPath", "")
                    if (oldRelPath.isNotBlank()) {
                        val sourceImage = File(sourceDir, oldRelPath)
                        if (sourceImage.isFile) {
                            val imageName = "b${backupIndex + 1}_${i}_${sourceImage.name}"
                            sourceImage.copyTo(File(mergedImages, imageName), overwrite = true)
                            order.put("screenshotRelPath", "images/$imageName")
                        } else {
                            order.put("screenshotRelPath", "")
                        }
                    }

                    val existing = orderMap[orderId]
                    orderMap[orderId] = if (existing == null) order else mergeOrderBackup(existing, order)
                }
            }

            val periodMap = LinkedHashMap<String, JSONObject>()
            listOf(firstRoot, secondRoot).forEach { root ->
                val periodsArr = root.optJSONArray("periods") ?: JSONArray()
                for (i in 0 until periodsArr.length()) {
                    val period = periodsArr.getJSONObject(i)
                    val periodId = period.optString("periodId").trim()
                    if (periodId.isNotBlank()) {
                        periodMap[periodId] = JSONObject(period.toString())
                    }
                }
            }

            val mergedRoot = JSONObject().apply {
                put("exportedAtMs", secondRoot.optLong("exportedAtMs", firstRoot.optLong("exportedAtMs", 0L)))
                put("settledLawDiffTotal", secondRoot.optDouble("settledLawDiffTotal", firstRoot.optDouble("settledLawDiffTotal", 0.0)))
                put("lawConfig", secondRoot.optJSONObject("lawConfig") ?: firstRoot.optJSONObject("lawConfig") ?: JSONObject())
                put("orders", JSONArray().apply { orderMap.values.forEach { put(it) } })
                put("periods", JSONArray().apply { periodMap.values.forEach { put(it) } })
            }

            File(mergedDir, "backup_data.json").writeText(mergedRoot.toString())
            zipDirectory(mergedDir, outputZip)
            outputZip
        } finally {
            firstDir.deleteRecursively()
            secondDir.deleteRecursively()
            mergedDir.deleteRecursively()
        }
    }

    /** 同一訂單以較新的快照為主，但保留較舊快照中較完整的非空資料。 */
    private fun mergeOrderBackup(older: JSONObject, newer: JSONObject): JSONObject {
        val merged = JSONObject(older.toString())
        val keys = newer.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            merged.put(key, newer.get(key))
        }

        listOf("groupId", "storeName").forEach { key ->
            if (newer.optString(key).isBlank() && older.has(key)) merged.put(key, older.optString(key))
        }
        listOf("fare", "distanceKm").forEach { key ->
            if (newer.optDouble(key, 0.0) <= 0.0 && older.has(key)) merged.put(key, older.optDouble(key))
        }
        listOf("createdAtMs", "pickedUpAtMs", "deliveredAtMs").forEach { key ->
            if (newer.optLong(key, 0L) <= 0L && older.optLong(key, 0L) > 0L) {
                merged.put(key, older.optLong(key))
            }
        }
        if ((!newer.has("bonusAmount") || newer.isNull("bonusAmount")) && older.has("bonusAmount")) {
            merged.put("bonusAmount", older.optDouble("bonusAmount"))
        }
        if (newer.optString("screenshotRelPath").isBlank() && older.optString("screenshotRelPath").isNotBlank()) {
            merged.put("screenshotRelPath", older.optString("screenshotRelPath"))
        }
        merged.put("isCompleted", older.optBoolean("isCompleted", false) || newer.optBoolean("isCompleted", false))
        merged.put("isStacked", older.optBoolean("isStacked", false) || newer.optBoolean("isStacked", false))
        return merged
    }

    private fun notifyBackupCompleted(zipFile: File) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_BACKUP,
                "備份完成通知",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_BACKUP_SETTINGS
            putExtra(EXTRA_BACKUP_FILE_PATH, zipFile.absolutePath)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            2001,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_BACKUP)
            .setContentTitle("外送紀錄備份完成")
            .setContentText("已存至 ${zipFile.name}，點選查看還原路徑")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        nm.notify(2001, notification)
    }

    private fun zipDirectory(sourceDir: File, outZip: File) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
            sourceDir.walkTopDown().filter { it.isFile }.forEach { file ->
                val entryName = file.relativeTo(sourceDir).path.replace("\\", "/")
                zos.putNextEntry(ZipEntry(entryName))
                BufferedInputStream(FileInputStream(file)).use { bis ->
                    bis.copyTo(zos)
                }
                zos.closeEntry()
            }
        }
    }

    private fun unzipToDirectory(zipFile: File, targetDir: File) {
        val canonicalTarget = targetDir.canonicalPath
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalTarget)) {
                    throw SecurityException("非法備份路徑：${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        zis.copyTo(fos)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    companion object {
        const val CHANNEL_BACKUP = "backup_done_channel"
        const val ACTION_OPEN_BACKUP_SETTINGS = "com.city16011.deliverytracker.action.OPEN_BACKUP"
        const val EXTRA_BACKUP_FILE_PATH = "extra_backup_file_path"
    }
}
