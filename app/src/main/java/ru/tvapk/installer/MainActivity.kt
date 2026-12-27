
package ru.tvapk.installer

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Intent
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbDevice
import android.app.PendingIntent
import android.net.Uri as AndroidUri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import android.provider.OpenableColumns
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import dadb.AdbKeyPair
import dadb.Dadb
import dadb.InstallResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipInputStream
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.security.MessageDigest

private fun formatPercentDelta(before: Int?, after: Int?): String {
    if (before == null || after == null) return "изменение н/д"
    val delta = after - before
    return when {
        delta > 0 -> "+$delta п.п."
        delta < 0 -> "$delta п.п."
        else -> "без изменений"
    }
}

private val APP_VERSION = BuildConfig.VERSION_NAME
private const val RELEASES_URL =
    "https://api.github.com/repos/1StMaGe911/Tv-apk-installer/releases/latest"

private val Bg = Color(0xFF080808)
private val Panel = Color(0xFF17130C)
private val Accent = Color(0xFFD6A84F)
private val GoldLight = Color(0xFFF4D58A)
private val TextMain = Color(0xFFF7F1E5)
private val TextMuted = Color(0xFFBDB4A3)

data class TvDevice(
    val name: String,
    val ip: String,
    val port: Int
)

// Ищет только устройства, которые сами объявили ADB в локальной сети.
// Никакого сканирования диапазона IP и отправки данных во внешнюю сеть.
internal fun discoverAdbDevices(context: Context, timeoutMs: Long = 6500L): List<TvDevice> {
    val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        ?: return emptyList()
    val found = java.util.concurrent.ConcurrentHashMap<String, TvDevice>()
    val seenServices = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val queue = java.util.concurrent.ConcurrentLinkedQueue<NsdServiceInfo>()
    val resolving = java.util.concurrent.atomic.AtomicBoolean(false)
    val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
    val accepting = java.util.concurrent.atomic.AtomicBoolean(true)
    val finished = java.util.concurrent.CountDownLatch(1)
    val activeDiscoveryStarts = java.util.concurrent.atomic.AtomicInteger(0)
    val ownAddresses = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress?.substringBefore('%')?.lowercase(java.util.Locale.ROOT) }
            .toSet()
    }.getOrDefault(emptySet())

    fun resolveNext() {
        if (stopped.get() || !resolving.compareAndSet(false, true)) return
        val service = queue.poll()
        if (service == null) {
            resolving.set(false)
            return
        }
        runCatching {
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    resolving.set(false)
                    resolveNext()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host?.let {
                        TvAutomationEngine.usableDiscoveredAddressHost(it, ownAddresses)
                    }
                    val port = serviceInfo.port
                    if (!stopped.get() && host != null && port in 1..65535) {
                        val key = "$host:$port"
                        found[key] = TvDevice(serviceInfo.serviceName.ifBlank { "Android TV" }, host, port)
                    }
                    resolving.set(false)
                    resolveNext()
                }
            })
        }.onFailure {
            resolving.set(false)
            resolveNext()
        }
    }

    val listeners = TvAutomationEngine.adbDiscoveryServiceTypes().map { serviceType ->
        serviceType to object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val key = "${serviceInfo.serviceType}/${serviceInfo.serviceName}"
                if (accepting.get() && seenServices.add(key)) {
                    queue.offer(serviceInfo)
                    resolveNext()
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                if (activeDiscoveryStarts.decrementAndGet() <= 0) finished.countDown()
            }
            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
        }
    }

    val started = mutableListOf<NsdManager.DiscoveryListener>()
    listeners.forEach { (type, listener) ->
        activeDiscoveryStarts.incrementAndGet()
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { started += listener }
            .onFailure {
                if (activeDiscoveryStarts.decrementAndGet() <= 0) finished.countDown()
            }
    }
    try {
        finished.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } finally {
        // Stop accepting new announcements first, but let already queued DNS-SD
        // resolutions finish so a slow TV is not silently omitted.
        accepting.set(false)
        started.forEach { listener -> runCatching { nsd.stopServiceDiscovery(listener) } }
        val drainDeadline = System.nanoTime() +
            java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (!Thread.currentThread().isInterrupted &&
            System.nanoTime() < drainDeadline &&
            (resolving.get() || queue.isNotEmpty())
        ) {
            try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        stopped.set(true)
    }
    return found.values.sortedWith(compareBy<TvDevice> { it.name.lowercase() }.thenBy { it.ip }.thenBy { it.port })
}

private data class CleanupJournal(
    val deviceIdentity: String,
    val host: String,
    val port: Int,
    val plannedPackages: List<String>,
    val completedPackages: List<String>,
    val createdAt: Long,
    val inFlightPackage: String? = null,
    val baselineDisabledPackages: List<String> = emptyList(),
    val schemaVersion: Int = 3,
    val restoredPackages: List<String> = emptyList(),
    val cacheTrimState: String = "not_requested",
    val cacheTrimOutcome: String = ""
)

private fun hasCorruptCleanupJournal(context: Context): Boolean {
    val raw = prefs(context).getString("cleanup_operation_journal", null) ?: return false
    return try {
        val json = JSONObject(raw)
        fun stringArray(name: String, required: Boolean = false): List<String>? {
            if (!json.has(name)) return if (required) null else emptyList()
            val values = json.opt(name) as? JSONArray ?: return null
            if (values.length() > 500) return null
            val items = (0 until values.length()).map { values.opt(it) }
            if (!CleanupJournalValidator.areStringValues(items)) return null
            return items.map { it as String }
        }

        val identity = json.opt("deviceIdentity") as? String ?: return true
        val createdAtValue = json.opt("createdAt") as? Number ?: return true
        val createdAt = createdAtValue.toLong()
        if (createdAtValue.toDouble() != createdAt.toDouble()) return true
        val schemaVersion = if (json.has("schemaVersion")) {
            val value = json.opt("schemaVersion") as? Number ?: return true
            val intValue = value.toInt()
            if (value.toDouble() != intValue.toDouble()) return true
            intValue
        } else 1
        val planned = stringArray("planned", required = true) ?: return true
        val completed = stringArray("completed", required = true) ?: return true
        val baselineDisabled = stringArray("baselineDisabled") ?: return true
        val restored = stringArray("restored") ?: return true
        val inFlight = when (val value = json.opt("inFlightPackage")) {
            null, JSONObject.NULL -> null
            is String -> value.takeIf { it.isNotBlank() }
            else -> return true
        }
        val cacheTrimState = if (json.has("cacheTrimState")) {
            json.opt("cacheTrimState") as? String ?: return true
        } else "not_requested"
        if (json.has("cacheTrimOutcome") && json.opt("cacheTrimOutcome") !is String) return true
        if (json.has("host") && json.opt("host") !is String) return true
        if (json.has("port")) {
            val value = json.opt("port") as? Number ?: return true
            val port = value.toInt()
            if (value.toDouble() != port.toDouble() || port !in 1..65535) return true
        }

        !CleanupJournalValidator.isValid(
            deviceIdentity = identity,
            createdAt = createdAt,
            schemaVersion = schemaVersion,
            plannedPackages = planned,
            completedPackages = completed,
            inFlightPackage = inFlight,
            baselineDisabledPackages = baselineDisabled,
            restoredPackages = restored,
            cacheTrimState = cacheTrimState
        )
    } catch (_: Exception) {
        true
    }
}
private fun loadCleanupJournal(context: Context): CleanupJournal? {
    if (hasCorruptCleanupJournal(context)) return null
    return try {
        val raw = prefs(context).getString("cleanup_operation_journal", null) ?: return null
        val json = JSONObject(raw)
        val planned = json.optJSONArray("planned") ?: JSONArray()
        val completed = json.optJSONArray("completed") ?: JSONArray()
        CleanupJournal(
            deviceIdentity = json.optString("deviceIdentity"),
            host = json.optString("host"),
            port = json.optInt("port", 5555),
            plannedPackages = (0 until planned.length()).map { planned.optString(it) }.filter { it.isNotBlank() },
            completedPackages = (0 until completed.length()).map { completed.optString(it) }.filter { it.isNotBlank() },
            createdAt = json.optLong("createdAt", 0L),
            inFlightPackage = json.optString("inFlightPackage").takeIf { it.isNotBlank() && it != "null" },
            baselineDisabledPackages = (json.optJSONArray("baselineDisabled") ?: JSONArray()).let { values ->
                (0 until values.length()).map { values.optString(it) }.filter { it.isNotBlank() }
            },
            schemaVersion = json.optInt("schemaVersion", 1),
            restoredPackages = (json.optJSONArray("restored") ?: JSONArray()).let { values ->
                (0 until values.length()).map { values.optString(it) }.filter { it.isNotBlank() }
            },
            cacheTrimState = json.optString("cacheTrimState", "not_requested"),
            cacheTrimOutcome = json.optString("cacheTrimOutcome", "")
        ).takeIf { it.deviceIdentity.isNotBlank() && it.plannedPackages.isNotEmpty() }
    } catch (_: Exception) { null }
}

private fun saveCleanupJournal(context: Context, journal: CleanupJournal): Boolean {
    val json = JSONObject()
        .put("deviceIdentity", journal.deviceIdentity)
        .put("host", journal.host)
        .put("port", journal.port)
        .put("planned", JSONArray(journal.plannedPackages))
        .put("completed", JSONArray(journal.completedPackages))
        .put("createdAt", journal.createdAt)
        .put("inFlightPackage", journal.inFlightPackage)
        .put("baselineDisabled", JSONArray(journal.baselineDisabledPackages))
        .put("schemaVersion", journal.schemaVersion)
        .put("restored", JSONArray(journal.restoredPackages))
        .put("cacheTrimState", journal.cacheTrimState)
        .put("cacheTrimOutcome", journal.cacheTrimOutcome)
    return prefs(context).edit().putString("cleanup_operation_journal", json.toString()).commit()
}

private fun clearCleanupJournal(context: Context): Boolean {
    return prefs(context).edit().remove("cleanup_operation_journal").commit()
}

private data class TrackedPackageChange(
    val deviceIdentity: String,
    val packageName: String,
    val wasDisabled: Boolean,
    val isDisabled: Boolean,
    val changedAt: Long
)

private val trackedPackageNamePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")

private fun loadTrackedPackageChanges(context: Context): List<TrackedPackageChange> {
    val raw = prefs(context).getString("manual_package_change_journal", null) ?: return emptyList()
    return try {
        val array = JSONArray(raw)
        require(array.length() <= 500) { "Журнал ручных изменений превышает допустимый размер" }
        val parsed = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index)
                ?: throw IllegalArgumentException("Запись ${index + 1} не является объектом")
            val identity = item.optString("deviceIdentity")
            val packageName = item.optString("packageName")
            require(identity.isNotBlank() && trackedPackageNamePattern.matches(packageName)) {
                "Некорректный телевизор или имя пакета в записи ${index + 1}"
            }
            require(item.has("wasDisabled") && item.opt("wasDisabled") is Boolean &&
                item.has("isDisabled") && item.opt("isDisabled") is Boolean) {
                "Отсутствует корректное состояние пакета в записи ${index + 1}"
            }
            require(item.has("changedAt") && item.opt("changedAt") is Number &&
                item.optLong("changedAt", -1L) >= 0L) {
                "Некорректное время записи ${index + 1}"
            }
            TrackedPackageChange(
                deviceIdentity = identity,
                packageName = packageName,
                wasDisabled = item.optBoolean("wasDisabled"),
                isDisabled = item.optBoolean("isDisabled"),
                changedAt = item.optLong("changedAt")
            )
        }
        ManualChangeJournalPolicy.validateEntries(
            entries = parsed,
            key = { it.deviceIdentity + "|" + it.packageName },
            isValid = { it.deviceIdentity.isNotBlank() && trackedPackageNamePattern.matches(it.packageName) && it.changedAt >= 0L }
        ).sortedByDescending { it.changedAt }
    } catch (e: Exception) {
        throw Exception("Не удалось прочитать журнал ручных изменений. Исходные данные сохранены; новые записи и откат заблокированы: ${e.message}", e)
    }
}

private fun saveTrackedPackageChanges(context: Context, changes: List<TrackedPackageChange>) {
    require(changes.size <= 500) { "Журнал достиг лимита в 500 записей" }
    val array = JSONArray()
    changes.distinctBy { it.deviceIdentity + "|" + it.packageName }
        .sortedByDescending { it.changedAt }
        .forEach { entry ->
            array.put(JSONObject()
                .put("deviceIdentity", entry.deviceIdentity)
                .put("packageName", entry.packageName)
                .put("wasDisabled", entry.wasDisabled)
                .put("isDisabled", entry.isDisabled)
                .put("changedAt", entry.changedAt))
        }
    check(prefs(context).edit().putString("manual_package_change_journal", array.toString()).commit()) {
        "Не удалось сохранить журнал изменений на устройстве"
    }
}

private fun recordTrackedPackageChange(
    context: Context,
    deviceIdentity: String,
    packageName: String,
    beforeDisabled: Boolean,
    afterDisabled: Boolean
) {
    require(deviceIdentity.isNotBlank() && trackedPackageNamePattern.matches(packageName)) {
        "Не удалось проверить идентификатор телевизора или пакета; запись не создана"
    }
    val current = loadTrackedPackageChanges(context).toMutableList()
    val index = current.indexOfFirst { it.deviceIdentity == deviceIdentity && it.packageName == packageName }
    val original = if (index >= 0) current[index].wasDisabled else beforeDisabled
    current.removeAll { it.deviceIdentity == deviceIdentity && it.packageName == packageName }
    if (original != afterDisabled) {
        current.add(TrackedPackageChange(deviceIdentity, packageName, original, afterDisabled, System.currentTimeMillis()))
    }
    saveTrackedPackageChanges(context, current)
}

private fun changePackageStateTracked(
    context: Context,
    adb: Dadb,
    packageName: String,
    enabled: Boolean
): String {
    val identity = readTvIdentity(adb)
    require(packageName in readAllPackages(adb)) { "Пакет $packageName не установлен; изменение отменено" }
    val beforeDisabled = packageName in readDisabledPackages(adb)
    val expectedDisabled = !enabled
    // Persist the original state before changing Package Manager state.
    recordTrackedPackageChange(context, identity, packageName, beforeDisabled, expectedDisabled)
    return changePackageStateVerified(adb, packageName, enabled)
}

private fun rollbackTrackedPackageChanges(context: Context, adb: Dadb): String {
    val identity = readTvIdentity(adb)
    val all = loadTrackedPackageChanges(context)
    val candidates = all.filter { it.deviceIdentity == identity }
    if (candidates.isEmpty()) {
        val otherDevices = all.map { it.deviceIdentity }.distinct().size
        return if (all.isEmpty()) "Журнал пуст: ручных изменений для отката нет."
        else "Для этого телевизора записей нет. Сохранены записи других устройств: $otherDevices."
    }
    require(readPackageDisableCapability(adb)) {
        "Package Manager не подтвердил поддержку изменения состояния пакетов. Откат ручных изменений остановлен без изменений."
    }
    val installed = readAllPackages(adb).toSet()
    var disabled = readDisabledPackages(adb)
    val remaining = all.toMutableList()
    var restored = 0
    var alreadyOriginal = 0
    var conflicts = 0
    var missing = 0
    var failed = 0
    candidates.forEach { entry ->
        when (TvAutomationEngine.manualPackageRollbackDecision(
            installed = entry.packageName in installed,
            currentDisabled = entry.packageName in disabled,
            wasDisabled = entry.wasDisabled,
            isDisabled = entry.isDisabled
        )) {
            TvAutomationEngine.ManualPackageRollbackDecision.MISSING -> missing++
            TvAutomationEngine.ManualPackageRollbackDecision.ALREADY_ORIGINAL -> {
                remaining.removeAll { it.deviceIdentity == identity && it.packageName == entry.packageName }
                alreadyOriginal++
            }
            TvAutomationEngine.ManualPackageRollbackDecision.CONFLICT -> conflicts++
            TvAutomationEngine.ManualPackageRollbackDecision.RESTORE -> {
                try {
                    changePackageStateVerified(adb, entry.packageName, enabled = !entry.wasDisabled)
                    disabled = readDisabledPackages(adb)
                    require((entry.packageName in disabled) == entry.wasDisabled) {
                        "Фактическое состояние пакета не совпало с исходным"
                    }
                    remaining.removeAll { it.deviceIdentity == identity && it.packageName == entry.packageName }
                    restored++
                } catch (_: Exception) {
                    failed++
                }
            }
        }
        saveTrackedPackageChanges(context, remaining)
    }
    return "Откат ручных изменений завершён. Восстановлено: $restored; уже в исходном состоянии: $alreadyOriginal; конфликт состояния: $conflicts; пакет отсутствует: $missing; ошибка проверки/отката: $failed. Конфликтные и неудачные записи сохранены."
}



private data class TrackedAutoStartChange(
    val deviceIdentity: String,
    val component: String,
    val wasState: String,
    val isState: String,
    val changedAt: Long
)

private val trackedComponentPattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+")

private fun loadTrackedAutoStartChanges(context: Context): List<TrackedAutoStartChange> {
    val raw = prefs(context).getString("manual_autostart_change_journal", null) ?: return emptyList()
    return try {
        val array = JSONArray(raw)
        require(array.length() <= 500) { "Журнал автозапуска превышает допустимый размер" }
        val parsed = (0 until array.length()).map { index ->
            val item = array.optJSONObject(index)
                ?: throw IllegalArgumentException("Запись ${index + 1} не является объектом")
            val identity = item.optString("deviceIdentity")
            val component = item.optString("component")
            val wasState = item.optString("wasState")
            val isState = item.optString("isState")
            require(identity.isNotBlank() && trackedComponentPattern.matches(component) &&
                wasState in setOf("default", "enabled", "disabled") &&
                isState in setOf("default", "enabled", "disabled")) {
                "Некорректное состояние компонента в записи ${index + 1}"
            }
            require(item.has("changedAt") && item.opt("changedAt") is Number &&
                item.optLong("changedAt", -1L) >= 0L) {
                "Некорректное время записи ${index + 1}"
            }
            TrackedAutoStartChange(identity, component, wasState, isState, item.optLong("changedAt"))
        }
        ManualChangeJournalPolicy.validateEntries(
            entries = parsed,
            key = { it.deviceIdentity + "|" + it.component },
            isValid = { it.deviceIdentity.isNotBlank() && trackedComponentPattern.matches(it.component) &&
                it.wasState in setOf("default", "enabled", "disabled") &&
                it.isState in setOf("default", "enabled", "disabled") && it.changedAt >= 0L }
        ).sortedByDescending { it.changedAt }
    } catch (e: Exception) {
        throw Exception("Не удалось прочитать журнал автозапуска. Исходные данные сохранены; новые записи и откат заблокированы: ${e.message}", e)
    }
}

private fun saveTrackedAutoStartChanges(context: Context, changes: List<TrackedAutoStartChange>) {
    require(changes.size <= 500) { "Журнал автозапуска достиг лимита в 500 записей" }
    val array = JSONArray()
    changes.distinctBy { it.deviceIdentity + "|" + it.component }
        .sortedByDescending { it.changedAt }
        .forEach { entry ->
            array.put(JSONObject()
                .put("deviceIdentity", entry.deviceIdentity)
                .put("component", entry.component)
                .put("wasState", entry.wasState)
                .put("isState", entry.isState)
                .put("changedAt", entry.changedAt))
        }
    check(prefs(context).edit().putString("manual_autostart_change_journal", array.toString()).commit()) {
        "Не удалось сохранить журнал автозапуска"
    }
}

private fun recordTrackedAutoStartChange(
    context: Context,
    deviceIdentity: String,
    component: String,
    before: String,
    after: String
) {
    require(deviceIdentity.isNotBlank() && trackedComponentPattern.matches(component) &&
        before in setOf("default", "enabled", "disabled") && after in setOf("default", "enabled", "disabled")) {
        "Не удалось проверить состояние компонента автозапуска; запись не создана"
    }
    val current = loadTrackedAutoStartChanges(context).toMutableList()
    val index = current.indexOfFirst { it.deviceIdentity == deviceIdentity && it.component == component }
    val original = if (index >= 0) current[index].wasState else before
    current.removeAll { it.deviceIdentity == deviceIdentity && it.component == component }
    if (original != after) {
        current.add(TrackedAutoStartChange(deviceIdentity, component, original, after, System.currentTimeMillis()))
    }
    saveTrackedAutoStartChanges(context, current)
}

/**
 * Reads the explicit component override from Package Manager's diagnostic dump.
 * Missing from both lists means DEFAULT; unknown output is rejected rather than guessed.
 */
private fun readAutoStartComponentState(adb: Dadb, component: String): String {
    require(trackedComponentPattern.matches(component)) { "Некорректный компонент автозапуска" }
    val packageName = component.substringBefore("/")
    val targetClassRaw = component.substringAfter("/")
    val targetClass = if (targetClassRaw.startsWith(".")) packageName + targetClassRaw else targetClassRaw
    val dump = readOnlyShellText(adb, "dumpsys package $packageName")
    var section = ""
    var foundEnabled = false
    var foundDisabled = false
    var sawEnabledSection = false
    var sawDisabledSection = false
    dump.lineSequence().forEach { line ->
        when (line.trim()) {
            "enabledComponents:" -> { section = "enabled"; sawEnabledSection = true }
            "disabledComponents:" -> { section = "disabled"; sawDisabledSection = true }
            else -> if (section.isNotEmpty()) {
                val value = line.trim().trimStart('-', '*').trim()
                if (value.isNotEmpty()) {
                    val normalized = value.removePrefix("ComponentInfo{").removeSuffix("}")
                    val className = if ("/" in normalized) normalized.substringAfter("/") else normalized
                    val fullClass = if (className.startsWith(".")) packageName + className else className
                    if (fullClass == targetClass) {
                        if (section == "enabled") foundEnabled = true else foundDisabled = true
                    }
                }
            }
        }
    }
    require(sawEnabledSection && sawDisabledSection) {
        "Прошивка не предоставляет списки состояний компонентов; безопасное изменение автозапуска отменено"
    }
    require(!(foundEnabled && foundDisabled)) { "Противоречивое состояние компонента $component" }
    return when {
        foundEnabled -> "enabled"
        foundDisabled -> "disabled"
        else -> "default"
    }
}

private fun setAutoStartReceiverEnabledTracked(
    context: Context,
    adb: Dadb,
    component: String,
    enabled: Boolean
): String {
    val identity = readTvIdentity(adb)
    val before = readAutoStartComponentState(adb, component)
    val expected = if (enabled) "enabled" else "disabled"
    // Persist the recovery baseline before issuing a command that changes the TV.
    recordTrackedAutoStartChange(context, identity, component, before, expected)
    val result = setAutoStartReceiverEnabled(adb, component, enabled)
    val after = readAutoStartComponentState(adb, component)
    require(after == expected) {
        "Изменение автозапуска не подтверждено: ожидалось $expected, получено $after. Запись отката сохранена."
    }
    return result
}

private fun rollbackTrackedAutoStartChanges(context: Context, adb: Dadb): String {
    require(readPackageDisableCapability(adb)) {
        "Package Manager не подтвердил поддержку изменения состояния компонентов. Откат автозапуска заблокирован без изменений на ТВ."
    }
    val identity = readTvIdentity(adb)
    val all = loadTrackedAutoStartChanges(context)
    val candidates = all.filter { it.deviceIdentity == identity }
    if (candidates.isEmpty()) {
        val otherDevices = all.map { it.deviceIdentity }.distinct().size
        return if (all.isEmpty()) "Журнал автозапуска пуст."
        else "Для этого телевизора записей автозапуска нет. Сохранены записи других устройств: $otherDevices."
    }
    val remaining = all.toMutableList()
    var restored = 0
    var alreadyOriginal = 0
    var conflicts = 0
    var failed = 0
    candidates.forEach { entry ->
        try {
            val current = readAutoStartComponentState(adb, entry.component)
            when {
                current == entry.wasState -> {
                    remaining.removeAll { it.deviceIdentity == identity && it.component == entry.component }
                    alreadyOriginal++
                }
                current != entry.isState -> conflicts++
                else -> {
                    val command = when (entry.wasState) {
                        "default" -> "pm default-state --user 0 ${entry.component}"
                        "enabled" -> "pm enable --user 0 ${entry.component}"
                        "disabled" -> "pm disable --user 0 ${entry.component}"
                        else -> throw Exception("Неизвестное исходное состояние")
                    }
                    shellText(adb, command)
                    require(readAutoStartComponentState(adb, entry.component) == entry.wasState) {
                        "Состояние компонента после отката не совпало с исходным"
                    }
                    remaining.removeAll { it.deviceIdentity == identity && it.component == entry.component }
                    restored++
                }
            }
        } catch (_: Exception) {
            failed++
        }
        saveTrackedAutoStartChanges(context, remaining)
    }
    return "Откат автозапуска завершён. Восстановлено: $restored; уже в исходном состоянии: $alreadyOriginal; конфликты: $conflicts; ошибки проверки: $failed. Конфликтные и неудачные записи сохранены."
}


private data class TrackedSystemSettingChange(
    val deviceIdentity: String, val namespace: String, val key: String,
    val wasValue: String?, val isValue: String, val changedAt: Long
)
private val trackedSystemSettingKeys = setOf(
    "screensaver_components", "screensaver_enabled",
    "enabled_accessibility_services", "accessibility_enabled"
)
private fun loadTrackedSystemSettingChanges(context: Context): List<TrackedSystemSettingChange> {
    val raw = prefs(context).getString("manual_system_setting_change_journal", null) ?: return emptyList()
    val array = JSONArray(raw)
    require(array.length() <= 500) { "Журнал системных настроек превышает допустимый размер" }
    val parsed = (0 until array.length()).map { index ->
        val item = array.optJSONObject(index)
            ?: throw IllegalArgumentException("Запись ${index + 1} не является объектом")
        val id = item.optString("deviceIdentity")
        val ns = item.optString("namespace")
        val key = item.optString("key")
        val before = if (item.isNull("wasValue")) null else item.optString("wasValue")
        val after = item.optString("isValue")
        require(id.isNotBlank() && ns == "secure" && key in trackedSystemSettingKeys &&
            after.length <= 4096 && (before == null || before.length <= 4096)) {
            "Некорректная системная настройка в записи ${index + 1}"
        }
        require(item.has("changedAt") && item.opt("changedAt") is Number &&
            item.optLong("changedAt", -1L) >= 0L) {
            "Некорректное время записи ${index + 1}"
        }
        TrackedSystemSettingChange(id, ns, key, before, after, item.optLong("changedAt"))
    }
    return ManualChangeJournalPolicy.validateEntries(
        entries = parsed,
        key = { it.deviceIdentity + "|" + it.namespace + "|" + it.key },
        isValid = { it.deviceIdentity.isNotBlank() && it.namespace == "secure" &&
            it.key in trackedSystemSettingKeys && it.isValue.length <= 4096 &&
            (it.wasValue == null || it.wasValue.length <= 4096) && it.changedAt >= 0L }
    ).sortedByDescending { it.changedAt }
}
private fun saveTrackedSystemSettingChanges(context: Context, changes: List<TrackedSystemSettingChange>) {
    require(changes.size <= 500) { "Журнал системных настроек достиг лимита в 500 записей" }
    val array = JSONArray()
    changes.distinctBy { it.deviceIdentity + "|" + it.namespace + "|" + it.key }.forEach { e ->
        array.put(JSONObject().put("deviceIdentity", e.deviceIdentity).put("namespace", e.namespace)
            .put("key", e.key).put("wasValue", e.wasValue).put("isValue", e.isValue).put("changedAt", e.changedAt))
    }
    check(prefs(context).edit().putString("manual_system_setting_change_journal", array.toString()).commit())
}
private fun recordTrackedSystemSettingChange(context: Context, id: String, key: String, before: String?, after: String) {
    require(id.isNotBlank() && key in trackedSystemSettingKeys && after.length <= 4096)
    val changes = loadTrackedSystemSettingChanges(context).toMutableList()
    val existing = changes.firstOrNull { it.deviceIdentity == id && it.key == key }
    val old = if (existing != null) existing.wasValue else before
    changes.removeAll { it.deviceIdentity == id && it.key == key }
    if (old != after) changes.add(TrackedSystemSettingChange(id, "secure", key, old, after, System.currentTimeMillis()))
    saveTrackedSystemSettingChanges(context, changes)
}
private fun readTrackedSystemSetting(adb: Dadb, key: String): String? {
    require(key in trackedSystemSettingKeys)
    return readOnlyShellText(adb, "settings get secure $key").trim().takeUnless { it == "null" }
}
private fun writeTrackedSystemSetting(adb: Dadb, key: String, value: String?) {
    require(key in trackedSystemSettingKeys)
    require(value == null || (value.length <= 4096 && value.matches(Regex("[A-Za-z0-9_.$/:,-]*"))))
    shellText(adb, if (value == null) "settings delete secure $key" else "settings put secure $key '$value'")
}
private fun setTrackedSystemSetting(context: Context, adb: Dadb, key: String, value: String) {
    require(value.length <= 4096 && value.matches(Regex("[A-Za-z0-9_.$/:,-]*")))
    val id = readTvIdentity(adb)
    val before = readTrackedSystemSetting(adb, key)
    if (before == value) return
    recordTrackedSystemSettingChange(context, id, key, before, value)
    writeTrackedSystemSetting(adb, key, value)
    require(readTrackedSystemSetting(adb, key) == value) { "Телевизор не подтвердил secure/$key" }
}
private fun rollbackTrackedSystemSettingChanges(context: Context, adb: Dadb): String {
    val id = readTvIdentity(adb)
    val all = loadTrackedSystemSettingChanges(context)
    val candidates = all.filter { it.deviceIdentity == id }
    val remaining = all.toMutableList()
    var restored = 0; var original = 0; var conflicts = 0; var failed = 0
    candidates.forEach { e ->
        try {
            val current = readTrackedSystemSetting(adb, e.key)
            when {
                current == e.wasValue -> { remaining.removeAll { it.deviceIdentity == id && it.key == e.key }; original++ }
                current != e.isValue -> conflicts++
                else -> {
                    writeTrackedSystemSetting(adb, e.key, e.wasValue)
                    require(readTrackedSystemSetting(adb, e.key) == e.wasValue)
                    remaining.removeAll { it.deviceIdentity == id && it.key == e.key }; restored++
                }
            }
        } catch (_: Exception) { failed++ }
        saveTrackedSystemSettingChanges(context, remaining)
    }
    return "Откат системных настроек: восстановлено $restored; уже исходное $original; конфликты $conflicts; ошибки $failed."
}

private data class CleanupHistoryEntry(
    val createdAt: Long,
    val deviceIdentity: String,
    val plannedCount: Int,
    val changedPackages: List<String>,
    val baselineDisabledCount: Int,
    val outcome: String
)

private fun loadCleanupHistory(context: Context): List<CleanupHistoryEntry> {
    return try {
        val raw = prefs(context).getString("cleanup_operation_history", null) ?: return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val changed = item.optJSONArray("changed") ?: JSONArray()
            CleanupHistoryEntry(
                createdAt = item.optLong("createdAt"),
                deviceIdentity = item.optString("deviceIdentity"),
                plannedCount = item.optInt("plannedCount"),
                changedPackages = (0 until changed.length()).map { changed.optString(it) }.filter { it.isNotBlank() },
                baselineDisabledCount = item.optInt("baselineDisabledCount"),
                outcome = item.optString("outcome", "Завершено")
            )
        }.sortedByDescending { it.createdAt }
    } catch (_: Exception) { emptyList() }
}

private fun appendCleanupHistory(context: Context, journal: CleanupJournal, outcome: String, changed: List<String>): Boolean {
    val history = JSONArray()
    val newEntry = CleanupHistoryEntry(
        createdAt = journal.createdAt,
        deviceIdentity = journal.deviceIdentity,
        plannedCount = journal.plannedPackages.size,
        changedPackages = changed.distinct(),
        baselineDisabledCount = journal.baselineDisabledPackages.size,
        outcome = outcome
    )
    // A retry after a crash must replace the same operation's entry, not duplicate it.
    val existing = loadCleanupHistory(context)
        .filterNot { it.createdAt == journal.createdAt && it.deviceIdentity == journal.deviceIdentity }
        .take(29)
    (listOf(newEntry) + existing).forEach { entry ->
        history.put(JSONObject()
            .put("createdAt", entry.createdAt)
            .put("deviceIdentity", entry.deviceIdentity)
            .put("plannedCount", entry.plannedCount)
            .put("changed", JSONArray(entry.changedPackages))
            .put("baselineDisabledCount", entry.baselineDisabledCount)
            .put("outcome", entry.outcome))
    }
    return prefs(context).edit().putString("cleanup_operation_history", history.toString()).commit()
}


internal data class MaintenanceRunHistoryEntry(
    val createdAt: Long, val deviceIdentity: String,
    val memoryBefore: Int?, val memoryAfter: Int?,
    val storageBefore: Int?, val storageAfter: Int?,
    val storageAvailableBytesBefore: Long? = null, val storageAvailableBytesAfter: Long? = null,
    val cacheTrimAttempted: Boolean, val cacheTrimOutcome: String,
    val detectedCandidates: Int, val approvedCandidates: Int,
    val reviewCandidates: Int, val blockedCandidates: Int,
    val warnings: List<String>,
    val warningsBefore: List<String> = emptyList(),
    val cleanupOutcome: String = "Пакетные изменения не выполнялись",
    val changedPackages: List<String> = emptyList(),
    val launcherInstallOutcome: String = "Не запускалась"
)

internal fun MaintenanceRunHistoryEntry.withCleanupResult(
    outcome: String,
    changedPackages: List<String>
): MaintenanceRunHistoryEntry = copy(
    cleanupOutcome = outcome,
    changedPackages = changedPackages.distinct()
)

internal fun MaintenanceRunHistoryEntry.withLauncherInstallResult(outcome: String): MaintenanceRunHistoryEntry =
    copy(launcherInstallOutcome = outcome)

internal fun maintenanceHomeHandoverHistoryOutcome(result: String): String = when {
    result.startsWith("Clean Your TV Launcher назначен главным экраном") ||
        result.startsWith("Clean Your TV Launcher уже назначен домашним экраном") ->
        "Clean Your TV Launcher назначен главным экраном; результат подтверждён телевизором"
    result.startsWith("Ошибка:") -> "Ошибка переключения Home: ${result.removePrefix("Ошибка:").trim()}"
    else -> "Переключение Home не подтверждено: $result"
}

private fun loadMaintenanceRunHistory(context: Context): List<MaintenanceRunHistoryEntry> = try {
    val raw = prefs(context).getString("maintenance_run_history", null) ?: "[]"
    val array = JSONArray(raw)
    (0 until array.length()).mapNotNull { index ->
        val item = array.optJSONObject(index) ?: return@mapNotNull null
        val warningArray = item.optJSONArray("warnings") ?: JSONArray()
        MaintenanceRunHistoryEntry(
            createdAt = item.optLong("createdAt"), deviceIdentity = item.optString("deviceIdentity"),
            memoryBefore = if (item.isNull("memoryBefore")) null else item.optInt("memoryBefore"),
            memoryAfter = if (item.isNull("memoryAfter")) null else item.optInt("memoryAfter"),
            storageBefore = if (item.isNull("storageBefore")) null else item.optInt("storageBefore"),
            storageAfter = if (item.isNull("storageAfter")) null else item.optInt("storageAfter"),
            storageAvailableBytesBefore = if (item.isNull("storageAvailableBytesBefore")) null else item.optLong("storageAvailableBytesBefore"),
            storageAvailableBytesAfter = if (item.isNull("storageAvailableBytesAfter")) null else item.optLong("storageAvailableBytesAfter"),
            cacheTrimAttempted = item.optBoolean("cacheTrimAttempted"), cacheTrimOutcome = item.optString("cacheTrimOutcome"),
            detectedCandidates = item.optInt("detectedCandidates"), approvedCandidates = item.optInt("approvedCandidates"),
            reviewCandidates = item.optInt("reviewCandidates"), blockedCandidates = item.optInt("blockedCandidates"),
            warnings = (0 until warningArray.length()).map { warningArray.optString(it) }.filter { it.isNotBlank() },
            warningsBefore = (0 until (item.optJSONArray("warningsBefore") ?: JSONArray()).length()).map { (item.optJSONArray("warningsBefore") ?: JSONArray()).optString(it) }.filter { it.isNotBlank() },
            cleanupOutcome = item.optString("cleanupOutcome", "Пакетные изменения не выполнялись"),
            changedPackages = (0 until (item.optJSONArray("changedPackages") ?: JSONArray()).length()).map { (item.optJSONArray("changedPackages") ?: JSONArray()).optString(it) },
            launcherInstallOutcome = item.optString("launcherInstallOutcome", "Не запускалась")
        )
    }.sortedByDescending { it.createdAt }.take(20)
} catch (_: Exception) { emptyList() }

private fun appendMaintenanceRunHistory(context: Context, entry: MaintenanceRunHistoryEntry): Boolean = try {
    val existingRaw = prefs(context).getString("maintenance_run_history", null)
    val existingIsValid = existingRaw == null || runCatching { JSONArray(existingRaw) }.isSuccess
    if (!MaintenanceHistoryWritePolicy.canAppend(existingRaw != null, existingIsValid)) {
        false
    } else {
    val array = JSONArray()
    (listOf(entry) + loadMaintenanceRunHistory(context).filterNot { it.createdAt == entry.createdAt }.take(19)).forEach { item ->
        array.put(JSONObject()
            .put("createdAt", item.createdAt).put("deviceIdentity", item.deviceIdentity)
            .put("memoryBefore", item.memoryBefore).put("memoryAfter", item.memoryAfter)
            .put("storageBefore", item.storageBefore).put("storageAfter", item.storageAfter)
            .put("storageAvailableBytesBefore", item.storageAvailableBytesBefore).put("storageAvailableBytesAfter", item.storageAvailableBytesAfter)
            .put("cacheTrimAttempted", item.cacheTrimAttempted).put("cacheTrimOutcome", item.cacheTrimOutcome)
            .put("detectedCandidates", item.detectedCandidates).put("approvedCandidates", item.approvedCandidates)
            .put("reviewCandidates", item.reviewCandidates).put("blockedCandidates", item.blockedCandidates)
            .put("warnings", JSONArray(item.warnings))
            .put("warningsBefore", JSONArray(item.warningsBefore))
            .put("cleanupOutcome", item.cleanupOutcome)
            .put("changedPackages", JSONArray(item.changedPackages))
            .put("launcherInstallOutcome", item.launcherInstallOutcome))
    }
    prefs(context).edit().putString("maintenance_run_history", array.toString()).commit()
    }
} catch (_: Exception) { false }


private fun updateLatestMaintenanceLauncherHistory(
    context: Context,
    deviceIdentity: String,
    outcome: String
): Boolean = try {
    val existingRaw = prefs(context).getString("maintenance_run_history", null)
    val existingIsValid = existingRaw == null || runCatching { JSONArray(existingRaw) }.isSuccess
    if (!MaintenanceHistoryWritePolicy.canAppend(existingRaw != null, existingIsValid)) {
        false
    } else {
        val existing = loadMaintenanceRunHistory(context).toMutableList()
        val index = existing.indexOfFirst { it.deviceIdentity == deviceIdentity }
        if (index < 0) false else {
            existing[index] = existing[index].withLauncherInstallResult(outcome)
            val array = JSONArray()
            existing.sortedByDescending { it.createdAt }.take(20).forEach { item ->
                array.put(JSONObject()
                    .put("createdAt", item.createdAt).put("deviceIdentity", item.deviceIdentity)
                    .put("memoryBefore", item.memoryBefore).put("memoryAfter", item.memoryAfter)
                    .put("storageBefore", item.storageBefore).put("storageAfter", item.storageAfter)
                    .put("storageAvailableBytesBefore", item.storageAvailableBytesBefore)
                    .put("storageAvailableBytesAfter", item.storageAvailableBytesAfter)
                    .put("cacheTrimAttempted", item.cacheTrimAttempted).put("cacheTrimOutcome", item.cacheTrimOutcome)
                    .put("detectedCandidates", item.detectedCandidates).put("approvedCandidates", item.approvedCandidates)
                    .put("reviewCandidates", item.reviewCandidates).put("blockedCandidates", item.blockedCandidates)
                    .put("warnings", JSONArray(item.warnings)).put("warningsBefore", JSONArray(item.warningsBefore))
                    .put("cleanupOutcome", item.cleanupOutcome).put("changedPackages", JSONArray(item.changedPackages))
                    .put("launcherInstallOutcome", item.launcherInstallOutcome))
            }
            prefs(context).edit().putString("maintenance_run_history", array.toString()).commit()
        }
    }
} catch (_: Exception) { false }


private fun updateLatestMaintenanceCleanupHistory(
    context: Context,
    deviceIdentity: String,
    outcome: String,
    changedPackages: List<String>
): Boolean = try {
    val existingRaw = prefs(context).getString("maintenance_run_history", null)
    val existingIsValid = existingRaw == null || runCatching { JSONArray(existingRaw) }.isSuccess
    if (!MaintenanceHistoryWritePolicy.canAppend(existingRaw != null, existingIsValid)) {
        false
    } else {
    val existing = loadMaintenanceRunHistory(context).toMutableList()
    val index = existing.indexOfFirst { it.deviceIdentity == deviceIdentity }
    if (index >= 0) {
        existing[index] = existing[index].withCleanupResult(outcome, changedPackages)
    } else {
        existing.add(0, MaintenanceRunHistoryEntry(
            createdAt = System.currentTimeMillis(),
            deviceIdentity = deviceIdentity,
            memoryBefore = null,
            memoryAfter = null,
            storageBefore = null,
            storageAfter = null,
            cacheTrimAttempted = false,
            cacheTrimOutcome = "Не запускалась",
            detectedCandidates = 0,
            approvedCandidates = 0,
            reviewCandidates = 0,
            blockedCandidates = 0,
            warnings = emptyList(),
            cleanupOutcome = outcome,
            changedPackages = changedPackages.distinct()
        ))
    }
    val array = JSONArray()
    existing.sortedByDescending { it.createdAt }.take(20).forEach { item ->
        array.put(JSONObject()
            .put("createdAt", item.createdAt).put("deviceIdentity", item.deviceIdentity)
            .put("memoryBefore", item.memoryBefore).put("memoryAfter", item.memoryAfter)
            .put("storageBefore", item.storageBefore).put("storageAfter", item.storageAfter)
            .put("storageAvailableBytesBefore", item.storageAvailableBytesBefore)
            .put("storageAvailableBytesAfter", item.storageAvailableBytesAfter)
            .put("cacheTrimAttempted", item.cacheTrimAttempted).put("cacheTrimOutcome", item.cacheTrimOutcome)
            .put("detectedCandidates", item.detectedCandidates).put("approvedCandidates", item.approvedCandidates)
            .put("reviewCandidates", item.reviewCandidates).put("blockedCandidates", item.blockedCandidates)
            .put("warnings", JSONArray(item.warnings))
            .put("warningsBefore", JSONArray(item.warningsBefore))
            .put("cleanupOutcome", item.cleanupOutcome)
            .put("changedPackages", JSONArray(item.changedPackages))
            .put("launcherInstallOutcome", item.launcherInstallOutcome))
    }
    prefs(context).edit().putString("maintenance_run_history", array.toString()).commit()
    }
} catch (_: Exception) { false }

class MainActivity : ComponentActivity() {
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        schedulePeriodicUpdateCheck(this)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            TvInstallerApp()
        }
    }
}

private fun prefs(context: Context) =
    context.getSharedPreferences("tv_installer", Context.MODE_PRIVATE)

private fun exportAppSettings(context: Context): String {
    val root = JSONObject()
    prefs(context).all.forEach { (key, value) ->
        when (value) {
            is String -> root.put(key, JSONObject().put("type", "string").put("value", value))
            is Boolean -> root.put(key, JSONObject().put("type", "boolean").put("value", value))
            is Int -> root.put(key, JSONObject().put("type", "int").put("value", value))
            is Long -> root.put(key, JSONObject().put("type", "long").put("value", value))
            is Float -> root.put(key, JSONObject().put("type", "float").put("value", value.toDouble()))
            is Set<*> -> {
                val array = JSONArray()
                value.filterIsInstance<String>().forEach { array.put(it) }
                root.put(key, JSONObject().put("type", "string_set").put("value", array))
            }
        }
    }
    return JSONObject().put("format", 1).put("preferences", root).toString(2)
}

private fun importAppSettings(context: Context, jsonText: String) {
    val root = JSONObject(jsonText)
    require(root.optInt("format") == 1) { "Неподдерживаемый формат резервной копии" }
    val values = root.optJSONObject("preferences")
        ?: throw Exception("В резервной копии отсутствует список настроек")
    require(values.length() <= 2000) { "В резервной копии слишком много настроек" }

    // Parse and validate the complete file before touching SharedPreferences.
    // Merge rather than clear: keys introduced by newer app versions are preserved.
    val parsed = linkedMapOf<String, Any>()
    val keys = values.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        require(key.isNotBlank() && key.length <= 200) { "Некорректное имя настройки" }
        val item = values.optJSONObject(key)
            ?: throw Exception("Некорректная запись настройки: $key")
        parsed[key] = when (item.getString("type")) {
            "string" -> item.getString("value")
            "boolean" -> item.getBoolean("value")
            "int" -> item.getInt("value")
            "long" -> item.getLong("value")
            "float" -> item.getDouble("value").toFloat().also {
                require(it.isFinite()) { "Некорректное числовое значение: $key" }
            }
            "string_set" -> {
                val array = item.getJSONArray("value")
                require(array.length() <= 10000) { "Слишком много значений в настройке: $key" }
                (0 until array.length()).map { array.getString(it) }.toSet()
            }
            else -> throw Exception("Неизвестный тип настройки: $key")
        }
    }

    val editor = prefs(context).edit()
    parsed.forEach { (key, value) ->
        when (value) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
        }
    }
    check(editor.commit()) { "Не удалось сохранить восстановленные настройки" }
}

private fun getAdbKey(context: Context): AdbKeyPair {
    val dir = File(context.filesDir, "adb")
    val privateKey = File(dir, "adbkey")
    val publicKey = File(dir, "adbkey.pub")

    if (!privateKey.exists()) {
        dir.mkdirs()
        AdbKeyPair.generate(privateKey, publicKey)
    }

    return AdbKeyPair.read(privateKey, publicKey)
}

private fun errorText(error: Throwable): String {
    return generateSequence(error) { it.cause }
        .joinToString(" → ") {
            "${it.javaClass.simpleName}: ${it.message ?: "без сообщения"}"
        }
}

private fun connectWithRetry(
    context: Context,
    host: String,
    port: Int,
    action: (Dadb) -> String
): String {
    require(host.isNotBlank() && port in 1..65535) { "Проверь IP-адрес и порт ADB" }
    val adb = try {
        AdbConnectionDiagnostics.retryConnection(
            maxAttempts = 3,
            retryDelayMillis = 1500L,
            connect = { Dadb.create(host, port, getAdbKey(context)) },
            isRetryable = { error ->
                AdbConnectionDiagnostics.classify(host, port, errorText(error)).retryable
            }
        )
    } catch (error: Exception) {
        val rawError = errorText(error)
        throw Exception(AdbConnectionDiagnostics.format(host, port, rawError), error)
    }

    // Never retry the device action: a timeout may happen after the TV already applied it.
    return adb.use { connection -> action(connection) }
}

private fun loadDevices(context: Context): List<TvDevice> {
    return try {
        val array = JSONArray(prefs(context).getString("devices", "[]"))
        (0 until array.length()).map {
            val item = array.getJSONObject(it)
            TvDevice(
                item.getString("name"),
                item.getString("ip"),
                item.getInt("port")
            )
        }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun saveDevices(context: Context, devices: List<TvDevice>) {
    val array = JSONArray()
    devices.forEach {
        array.put(
            JSONObject()
                .put("name", it.name)
                .put("ip", it.ip)
                .put("port", it.port)
        )
    }
    prefs(context).edit().putString("devices", array.toString()).apply()
}

private fun loadHistory(context: Context): List<String> {
    return prefs(context).getString("history", "")
        .orEmpty()
        .lines()
        .filter { it.isNotBlank() }
}

private fun saveHistory(context: Context, history: List<String>) {
    prefs(context).edit()
        .putString("history", history.take(30).joinToString("\n"))
        .apply()
}

private data class UpdateInfo(
    val status: String,
    val releaseUrl: String?,
    val apkUrl: String?,
    val apkSize: Long,
    val expectedSha256: String? = null
)

private fun checkLatestVersion(): UpdateInfo {
    val connection = URL(RELEASES_URL).openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "GET"
        connection.connectTimeout = 15000
        connection.readTimeout = 15000
        connection.setRequestProperty("User-Agent", "TV-APK-Installer")
        connection.setRequestProperty("Accept", "application/vnd.github+json")

        if (connection.responseCode != 200) {
            return UpdateInfo("Ошибка проверки: HTTP ${connection.responseCode}", null, null, 0L)
        }

        val json = JSONObject(readBoundedUtf8(connection.inputStream, 1024 * 1024))
        val rawTag = json.optString("tag_name")
        val releaseUrl = json.optString("html_url").takeIf { it.isNotBlank() }
        val tag = UpdateCheckReleasePolicy.normalizeTag(rawTag)
            ?: return UpdateInfo("Версия релиза некорректна", releaseUrl, null, 0L)

        if (AppVersionComparator.compare(tag, APP_VERSION) <= 0) {
            return UpdateInfo("Установлена актуальная версия $APP_VERSION", releaseUrl, null, 0L)
        }

        val assets = json.optJSONArray("assets") ?: JSONArray()
        // Prefer the full Clean Your TV APK published by the main build workflow.
        // Keep app-debug.apk as a compatibility fallback for older releases.
        val selectedAsset = (0 until assets.length())
            .mapNotNull { assets.optJSONObject(it) }
            .firstOrNull { it.optString("name").equals("app-full-debug.apk", ignoreCase = true) }
            ?: (0 until assets.length())
                .mapNotNull { assets.optJSONObject(it) }
                .firstOrNull { it.optString("name").equals("app-debug.apk", ignoreCase = true) }

        val apkUrl = selectedAsset?.optString("browser_download_url")
            ?.takeIf { it.startsWith("https://") }
        val apkSize = selectedAsset?.optLong("size", 0L) ?: 0L
        val apkSha256 = selectedAsset?.optString("digest")
            ?.removePrefix("sha256:")
            ?.lowercase()
            ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }

        return when {
            apkUrl == null -> UpdateInfo("Доступно обновление $tag, но APK ещё не прикреплён к релизу", releaseUrl, null, 0L)
            apkSha256 == null -> UpdateInfo("Доступно обновление $tag, но GitHub не предоставил SHA-256 APK", releaseUrl, null, 0L)
            !UpdateArtifactPolicy.isValidSize(apkSize) -> UpdateInfo("Доступно обновление $tag, но размер APK в GitHub некорректен или превышает 200 МБ", releaseUrl, null, apkSize)
            else -> UpdateInfo("Доступно обновление: $tag", releaseUrl, apkUrl, apkSize, apkSha256)
        }
    } finally {
        connection.disconnect()
    }
}

private const val MAX_UPDATE_APK_BYTES = UpdateArtifactPolicy.MAX_APK_BYTES

/**
 * Follows only the small set of HTTPS hosts used by GitHub release assets.
 * Redirects are handled explicitly so a compromised release URL cannot send the
 * updater to an unrelated host.
 */
private fun openUpdateDownloadConnection(initialUrl: URL): HttpURLConnection {
    var current = initialUrl
    var redirects = 0
    while (true) {
        val uri = current.toURI()
        require(UpdateArtifactPolicy.isAllowedDownloadUrl(current.toString())) {
            "Перенаправление APK ведёт на недоверенный адрес"
        }

        val connection = current.openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 20000
        connection.readTimeout = 60000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", "TV-APK-Installer")
        connection.setRequestProperty("Accept", "application/vnd.android.package-archive")

        val code = try {
            connection.responseCode
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
        if (code in setOf(301, 302, 303, 307, 308)) {
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            require(redirects < 5 && !location.isNullOrBlank()) {
                "Слишком много перенаправлений или отсутствует адрес следующего сервера"
            }
            current = URL(current, location)
            redirects++
            continue
        }
        if (code != HttpURLConnection.HTTP_OK) {
            connection.disconnect()
            throw Exception("Ошибка загрузки: HTTP $code")
        }
        return connection
    }
}

private fun downloadUpdateApk(context: Context, downloadUrl: String, expectedSha256: String, expectedSize: Long): File {
    require(UpdateArtifactPolicy.isValidSize(expectedSize)) { "Некорректный размер APK обновления" }
    require(expectedSha256.matches(Regex("[0-9a-fA-F]{64}"))) { "Некорректная контрольная сумма APK" }
    val directory = File(context.cacheDir, "updates")
    if (!directory.exists() && !directory.mkdirs()) throw Exception("Не удалось создать папку обновлений")
    val apkFile = File(directory, "tv-apk-installer-update.apk")
    val stagingFile = File(directory, "tv-apk-installer-update.apk.part")
    require(UpdateArtifactPolicy.isAllowedDownloadUrl(downloadUrl)) {
        "Разрешены только HTTPS-ссылки на доверенные GitHub Release-хосты"
    }
    val parsedUrl = URL(downloadUrl)

    val backupFile = File(directory, "tv-apk-installer-update.apk.bak")
    val connection = openUpdateDownloadConnection(parsedUrl)
    try {
        val declaredLength = connection.contentLengthLong
        if (declaredLength > MAX_UPDATE_APK_BYTES) {
            throw Exception("APK превышает допустимый размер 200 МБ. Загрузка отменена")
        }
        if (declaredLength >= 0L && declaredLength != expectedSize) {
            throw Exception("Размер APK на сервере не совпадает с метаданными релиза. Загрузка отменена")
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        stagingFile.delete()
        connection.inputStream.use { input ->
            stagingFile.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    totalBytes += count
                    if (totalBytes > MAX_UPDATE_APK_BYTES) {
                        throw Exception("APK превышает допустимый размер 200 МБ. Загрузка отменена")
                    }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                output.flush()
                output.fd.sync()
            }
        }
        if (!UpdateArtifactPolicy.matchesSize(totalBytes, expectedSize) ||
            (declaredLength >= 0L && totalBytes != declaredLength)) {
            throw Exception("Фактический размер APK не совпадает с метаданными релиза")
        }
        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (!UpdateArtifactPolicy.matchesSha256(actualSha256, expectedSha256)) {
            throw Exception("SHA-256 APK не совпадает с GitHub. Установка отменена")
        }

        @Suppress("DEPRECATION")
        val archiveFlags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val archiveInfo = context.packageManager.getPackageArchiveInfo(stagingFile.absolutePath, archiveFlags)
            ?: throw Exception("Загруженный файл не является корректным APK")
        @Suppress("DEPRECATION")
        val archiveSignatures = if (Build.VERSION.SDK_INT >= 28) {
            archiveInfo.signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            archiveInfo.signatures?.toList().orEmpty()
        }
        require(archiveSignatures.size == 1) {
            "У APK обновления должен быть ровно один сертификат подписанта"
        }
        val archiveSigner = MessageDigest.getInstance("SHA-256")
            .digest(archiveSignatures.single().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val installedSigner = installedSignerSha256(context, context.packageName)
        @Suppress("DEPRECATION")
        val archiveVersionCode = if (Build.VERSION.SDK_INT >= 28) archiveInfo.longVersionCode
            else archiveInfo.versionCode.toLong()
        @Suppress("DEPRECATION")
        val installedInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val installedVersionCode = if (Build.VERSION.SDK_INT >= 28) installedInfo.longVersionCode
            else installedInfo.versionCode.toLong()
        require(
            UpdateArtifactPolicy.isTrustedUpdate(
                archiveInfo.packageName,
                context.packageName,
                archiveSigner,
                installedSigner,
                archiveVersionCode,
                installedVersionCode
            )
        ) {
            "APK обновления не прошёл проверку пакета, сертификата подписи или версии. Установка заблокирована."
        }

        backupFile.delete()
        val hadPreviousFile = apkFile.exists()
        if (hadPreviousFile && !apkFile.renameTo(backupFile)) {
            throw Exception("Не удалось сохранить предыдущий временный APK перед заменой")
        }
        if (!stagingFile.renameTo(apkFile)) {
            if (hadPreviousFile && !backupFile.renameTo(apkFile)) {
                throw Exception("Не удалось сохранить новый APK и восстановить предыдущий файл")
            }
            throw Exception("Не удалось завершить сохранение загруженного APK")
        }
        backupFile.delete()
        return apkFile
    } catch (e: Exception) {
        stagingFile.delete()
        if (!apkFile.exists() && backupFile.exists()) backupFile.renameTo(apkFile)
        throw e
    } finally {
        connection.disconnect()
    }
}


private fun verifyDownloadedUpdateApk(file: File, expectedSize: Long, expectedSha256: String) {
    require(file.isFile) { "Файл обновления отсутствует или не является обычным файлом" }
    require(UpdateArtifactPolicy.isValidSize(expectedSize)) { "Некорректный ожидаемый размер APK" }
    require(expectedSha256.matches(Regex("[0-9a-fA-F]{64}"))) { "Некорректная ожидаемая SHA-256" }
    require(file.length() == expectedSize) {
        "Размер сохранённого APK изменился после загрузки. Скачай обновление заново."
    }

    val digest = MessageDigest.getInstance("SHA-256")
    var totalBytes = 0L
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            totalBytes += count
            require(totalBytes <= UpdateArtifactPolicy.MAX_APK_BYTES) {
                "APK превышает допустимый размер. Установка отменена."
            }
            digest.update(buffer, 0, count)
        }
    }
    val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
    require(UpdateArtifactPolicy.matchesSize(totalBytes, expectedSize) && file.length() == totalBytes) {
        "Размер APK изменился во время повторной проверки. Установка отменена."
    }
    require(UpdateArtifactPolicy.matchesSha256(actualSha256, expectedSha256)) {
        "SHA-256 сохранённого APK не совпадает с релизом. Установка отменена."
    }
}


private fun installApkAndVerify(context: Context, adb: Dadb, apkFile: File, transport: String): String {
    val archiveInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        ?: throw Exception("Выбранный файл не является корректным APK")
    val packageName = archiveInfo.packageName
    val expectedVersionCode = if (Build.VERSION.SDK_INT >= 28) {
        archiveInfo.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        archiveInfo.versionCode.toLong()
    }
    when (val result = adb.install(apkFile)) {
        is InstallResult.Success -> Unit
        is InstallResult.Failure -> throw Exception("ADB отклонил установку: ${result.reason}")
    }
    ensurePackageInstalledForMainUser(adb, packageName)
    val pathOutput = shellText(adb, "pm path $packageName")
    val installedPackages = if (pathOutput.lineSequence().any { it.trim().startsWith("package:") }) {
        setOf(packageName)
    } else emptySet()
    val details = readOnlyShellText(adb, "dumpsys package $packageName")
    val installedVersionCode = Regex("versionCode=(\\d+)")
        .find(details)?.groupValues?.getOrNull(1)?.toLongOrNull()
    val verificationError = ApkInstallVerifier.verify(
        packageName, expectedVersionCode, installedPackages, installedVersionCode
    )
    require(verificationError == null) { verificationError ?: "Не удалось проверить установку APK" }
    return "APK успешно установлен и проверен ($transport): $packageName, versionCode $expectedVersionCode"
}

private fun shellText(adb: Dadb, command: String): String {
    val response = adb.shell(command)
    if (response.exitCode != 0) {
        val safeCommand = command.replace(Regex("\\s+"), " ").trim().take(180)
        val output = response.output.trim().take(400)
        val details = if (output.isBlank()) "" else "\nОтвет ТВ: $output"
        throw Exception("ADB-команда завершилась с кодом ${response.exitCode}: $safeCommand$details")
    }
    return response.output.trim()
}

/**
 * Refuses an APK installation when Android TV has critically low /data space.
 * Android's df reports Available in 1 KiB blocks; keep at least 200 MiB free
 * and require room for roughly two copies of the incoming APK(s).
 */
private fun requireTvStorageForApk(adb: Dadb, apkBytes: Long): String {
    val requiredBytes = TvAutomationEngine.requiredStorageBytesForApk(apkBytes)
        ?: throw Exception("Размер APK для проверки памяти некорректен или слишком велик")
    val snapshot = readDataStorageSnapshot(adb)
    require(snapshot.availableBytes >= requiredBytes) {
        "Недостаточно свободного места на телевизоре: ${snapshot.availableBytes / (1024L * 1024L)} МБ доступно, " +
            "нужно не менее ${requiredBytes / (1024L * 1024L)} МБ. Освободи память на ТВ и повтори установку."
    }
    return "Свободно ${snapshot.availableBytes / (1024L * 1024L)} МБ на /data"
}

/** Ensures the package is visible to the Android TV primary user (user 0). */
private fun ensurePackageInstalledForMainUser(adb: Dadb, packageName: String): String {
    require(packageName.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+"))) {
        "Некорректное имя пакета для проверки пользователя ТВ"
    }
    fun isInstalledForUserZero(): Boolean =
        shellText(adb, "pm list packages --user 0 $packageName")
            .lineSequence().any { it.trim() == "package:$packageName" }
    if (!isInstalledForUserZero()) {
        val response = shellText(adb, "cmd package install-existing --user 0 $packageName")
        require(isInstalledForUserZero()) {
            "Пакет $packageName найден в системе, но не установлен для основного пользователя ТВ (user 0). Ответ Android: $response"
        }
    }
    return "$packageName доступен основному пользователю ТВ"
}

/** Reads the certificate from the APK pulled from the TV, not from the phone package manager. */
private fun remoteInstalledApkSignerSha256(context: Context, adb: Dadb, packageName: String): String {
    require(packageName.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+"))) {
        "Некорректное имя пакета для проверки подписи"
    }
    val paths = shellText(adb, "pm path $packageName").lineSequence()
        .map { it.removePrefix("package:").trim() }
        .filter { it.startsWith("/") && !it.contains("..") }.distinct().toList()
    require(paths.size == 1) {
        "Нельзя проверить подпись $packageName: ожидался один base APK на ТВ, найдено ${paths.size} файлов"
    }
    val directory = File(context.cacheDir, "remote-signature-check")
    require(directory.exists() || directory.mkdirs()) { "Не удалось создать временную папку проверки подписи" }
    val localApk = File(directory, "${packageName.substringAfterLast('.')}-${System.currentTimeMillis()}.apk")
    try {
        when (val pulled = adb.pull(localApk, paths.single())) {
            is dadb.SyncResult.Success -> Unit
            is dadb.SyncResult.Failure -> throw Exception("Не удалось прочитать установленный APK $packageName: $pulled")
        }
        require(localApk.isFile && localApk.length() in 1..(200L * 1024L * 1024L)) {
            "Установленный APK $packageName не скачан полностью или имеет недопустимый размер"
        }
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = context.packageManager.getPackageArchiveInfo(localApk.absolutePath, flags)
            ?: throw Exception("Android не смог прочитать APK, установленный на ТВ: $packageName")
        require(info.packageName == packageName) {
            "Скачанный с ТВ APK содержит пакет ${info.packageName}, ожидался $packageName"
        }
        @Suppress("DEPRECATION")
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners?.toList().orEmpty()
            else info.signatures?.toList().orEmpty()
        require(signatures.size == 1) { "Установленный на ТВ пакет $packageName должен иметь ровно один сертификат подписанта" }
        return MessageDigest.getInstance("SHA-256").digest(signatures.single().toByteArray())
            .joinToString("") { "%02x".format(it) }
    } finally {
        localApk.delete()
    }
}

private fun applyLauncherAppearance(
    adb: Dadb,
    columns: Int,
    rowsBelowDock: Int,
    dockTitle: Boolean,
    dockRow: Boolean,
    animations: Boolean,
    advancedEffects: Boolean,
    appLibrary: Boolean,
    iconOnlyButtons: Boolean
): String {
    val packageName = "com.gathin.tvhome"
    val installed = try {
        shellText(adb, "pm path $packageName").contains("package:")
    } catch (_: Exception) {
        false
    }
    require(installed) { "Clean Your TV Launcher не установлен. Сначала установи модуль в разделе «Модули Clean Your TV»." }

    // Keep the existing Launcher configuration so changing appearance does not
    // erase dock pins, hidden apps, key mappings, wallpaper, or rotation settings.
    val config = try {
        readCurrentLauncherConfig(adb)
    } catch (_: Exception) {
        JSONObject()
    }
    config
        .put("background_color", "#080808")
        .put("columns", columns.coerceIn(4, 8))
        .put("rows_below_dock", rowsBelowDock.coerceIn(0, 3))
        .put("dock_title", dockTitle)
        .put("dock_row", dockRow)
        .put("animations", animations)
        .put("advanced_effects", animations && advancedEffects)
        .put("reduced_motion", !animations)
        .put("app_library", appLibrary)
        .put("icon_only_buttons", iconOnlyButtons)
        .put("show_network_pill", true)
        .put("show_inputs_pill", true)

    val encoded = Base64.encodeToString(config.toString(2).toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    shellText(adb, "printf '%s' '$encoded' | base64 -d > /data/local/tmp/tvapk-launcher-config.json")
    val directory = "/sdcard/Android/data/$packageName/files"
    val writeCommand =
        "rm -f $directory/config.json 2>/dev/null; " +
        "o=\$(content write --uri content://$packageName.theme/config.json < /data/local/tmp/tvapk-launcher-config.json 2>&1); rc=\$?; " +
        "case \"\$o\" in *Unsupported*|*Error*) rc=1;; esac; " +
        "if [ \"\$rc\" -ne 0 ]; then mkdir -p $directory 2>/dev/null && cp /data/local/tmp/tvapk-launcher-config.json $directory/config.json || exit 1; fi; " +
        "rm -f /data/local/tmp/tvapk-launcher-config.json"
    shellText(adb, writeCommand)
    shellText(adb, "am force-stop --user 0 $packageName")
    val restart = try {
        shellText(adb, "am start --user 0 -n $packageName/.MainActivity")
    } catch (_: Exception) {
        shellText(adb, "monkey -p $packageName -c android.intent.category.LAUNCHER 1")
    }
    return "Оформление Clean Your TV применено: $columns приложений в ряду, $rowsBelowDock ряд(а) под доком. Launcher перезапущен. $restart"
}
private fun downloadCleanYourTvTheme(context: Context, themeName: String): Pair<File, File> {
    require(themeName in setOf("arcade", "cinema", "console", "diwali", "horizon", "library", "mist", "quiet")) {
        "Неизвестная тема Clean Your TV"
    }
    val base = "https://raw.githubusercontent.com/udhaykumarbala/cleanyourtv-app/v0.4.8/core/spec/src/main/resources/tv/cleanyour/core/spec/looks/$themeName"
    fun download(fileName: String, maxBytes: Long): File {
        val connection = URL("$base/$fileName").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 60000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "TV-APK-Installer")
            if (connection.responseCode != 200) throw Exception("Не удалось загрузить $fileName: HTTP ${connection.responseCode}")
            val target = File(context.cacheDir, "cyt-$themeName-$fileName")
            var total = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxBytes) throw Exception("Файл темы слишком большой: $fileName")
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (total < 32L) throw Exception("Файл темы пустой или повреждён: $fileName")
            return target
        } finally {
            connection.disconnect()
        }
    }
    val config = download("config.json", 128 * 1024L)
    JSONObject(config.readText(Charsets.UTF_8))
    // Quiet is a pure-black look and intentionally ships without wallpaper.jpg.
    // pushLauncherTheme expects an image payload, but config.json disables wallpaper for this look.
    val wallpaper = if (themeName == "quiet") {
        val connection = URL("https://raw.githubusercontent.com/udhaykumarbala/cleanyourtv-app/v0.4.8/core/spec/src/main/resources/tv/cleanyour/core/spec/looks/cinema/wallpaper.jpg").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 60000
            require(connection.responseCode == 200) { "Не удалось получить нейтральный файл обоев для темы Quiet" }
            val target = File(context.cacheDir, "cyt-quiet-wallpaper.jpg")
            connection.inputStream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
            require(target.length() in 32L..(12L * 1024L * 1024L)) { "Файл обоев Quiet повреждён" }
            target
        } finally {
            connection.disconnect()
        }
    } else download("wallpaper.jpg", 12 * 1024 * 1024L)
    return config to wallpaper
}

private fun prepareCustomWallpaper(context: Context, uri: Uri): File {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    val boundsStream = resolver.openInputStream(uri) ?: throw Exception("Не удалось открыть изображение")
    boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Файл не является корректным изображением" }
    require(bounds.outWidth <= 12000 && bounds.outHeight <= 12000) { "Изображение слишком большое по разрешению" }
    val sample = maxOf(1, (maxOf(bounds.outWidth, bounds.outHeight) + 3839) / 3840)
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw Exception("Не удалось декодировать изображение")
    val target = File(context.cacheDir, "cleanyourtv-custom-wallpaper.jpg")
    try {
        target.outputStream().use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) throw Exception("Не удалось подготовить изображение")
        }
    } finally { bitmap.recycle() }
    require(target.length() in 1024L..(12L * 1024L * 1024L)) { "Подготовленное изображение слишком большое или повреждено" }
    return target
}

private fun makeCustomWallpaperConfig(context: Context, baseConfig: File, dim: Int): File {
    val config = JSONObject(baseConfig.readText(Charsets.UTF_8))
        .put("wallpaper", true)
        .put("wallpaper_dim", dim.coerceIn(0, 80))
        .put("wallpaper_rotation_minutes", 0)
    return File(context.cacheDir, "cleanyourtv-custom-config.json").apply {
        writeText(config.toString(2), Charsets.UTF_8)
    }
}

private fun pushLauncherTheme(
    adb: Dadb,
    themeName: String,
    configFile: File,
    wallpaperFile: File,
    preservePersonalSettings: Boolean = true
): String {
    val packageName = "com.gathin.tvhome"
    require(shellText(adb, "pm path $packageName").contains("package:")) {
        "Clean Your TV Launcher не установлен. Сначала установи модуль в разделе «Модули Clean Your TV»."
    }

    // Themes control visual styling, but must not silently discard the user's
    // dock, hidden apps, key mappings, clock preferences, or wallpaper rotation.
    val configToInstall = if (preservePersonalSettings) {
        val themed = JSONObject(configFile.readText(Charsets.UTF_8))
        val current = readCurrentLauncherConfig(adb)
        listOf(
            "dock_apps", "hidden_apps", "app_keys", "key_filter",
            "wallpaper_rotation_minutes", "wallpaper_order", "wallpaper_moods", "wallpaper_captions",
            "clock_format", "clock_glow", "clock_wallpaper", "clock_wallpaper_dim",
            "home_idle_clock_minutes", "back_opens_clock",
            // Keep the personal home-screen widgets and controls when a theme omits them.
            "greeting_name", "show_greeting", "date_below_clock", "show_stats",
            "show_network_pill", "show_inputs_pill", "icon_only_buttons", "icon_only_inputs",
            "wifi_status_color", "wifi_status_warnings", "top_bar_apps", "vpn_app",
            "library_button", "show_library_pill", "settings_key_panel",
            "inputs_connected_only", "inputs_cec_state_only",
            "boot_to_live_tv", "open_on_start_choice", "open_on_start_network_wait",
            "open_on_start_on_wake", "live_tv_package", "live_tv_action", "live_tv_input_id"
        ).forEach { key ->
            if (current.has(key)) themed.put(key, current.get(key))
        }
        // Forward-compatible merge: retain any settings written by newer launcher
        // versions when an older theme archive does not know about those keys.
        val currentKeys = current.keys()
        while (currentKeys.hasNext()) {
            val key = currentKeys.next()
            if (!themed.has(key)) themed.put(key, current.get(key))
        }
        File.createTempFile("cleanyourtv-theme-merged-", ".json").apply {
            writeText(themed.toString(2), Charsets.UTF_8)
        }
    } else {
        configFile
    }

    val remoteConfig = "/data/local/tmp/theme-config.json"
    val remoteWallpaper = "/data/local/tmp/theme-wallpaper.jpg"
    fun pushFile(local: File, remote: String) {
        when (val result = adb.push(local, remote)) {
            is dadb.SyncResult.Success -> Unit
            is dadb.SyncResult.Failure -> throw Exception("Не удалось передать файл на телевизор: $result")
        }
    }
    try {
        val expectedConfig = JSONObject(configToInstall.readText(Charsets.UTF_8))
        val expectedWallpaper = wallpaperFile.readBytes()
        pushFile(configToInstall, remoteConfig)
        pushFile(wallpaperFile, remoteWallpaper)

        val directory = "/sdcard/Android/data/$packageName/files"
        fun writeFile(fileName: String, remotePath: String) {
            val command =
                "rm -f $directory/$fileName 2>/dev/null; " +
                "o=\$(content write --uri content://$packageName.theme/$fileName < $remotePath 2>&1) && [ -z \"\$o\" ] || (mkdir -p $directory 2>/dev/null && cp $remotePath $directory/$fileName); " +
                "r=\$?; rm -f $remotePath; exit \$r"
            shellText(adb, command)
        }
        writeFile("wallpaper.jpg", remoteWallpaper)
        writeFile("config.json", remoteConfig)
        shellText(adb, "am force-stop --user 0 $packageName")
        val restart = shellText(adb, "am start --user 0 -n $packageName/.MainActivity")

        // Verify the persisted values after Launcher has restarted. These
        // checks are read-only; file writes and app launches are never retried.
        val actualConfig = readCurrentLauncherConfig(adb)
        require(actualConfig.toString() == expectedConfig.toString()) {
            "После перезапуска Launcher не подтвердил сохранение конфигурации темы."
        }
        val actualWallpaper = readLauncherWallpaper(adb)
        require(actualWallpaper != null && actualWallpaper.contentEquals(expectedWallpaper)) {
            "После перезапуска Launcher не подтвердил сохранение файла обоев темы."
        }
        return "Тема «$themeName» передана на телевизор. Конфигурация и файл обоев повторно проверены после перезапуска Launcher. $restart"
    } finally {
        if (configToInstall !== configFile) configToInstall.delete()
    }
}

private fun parseLauncherPackageList(raw: String): List<String> {
    val entries = raw.split(Regex("[,;\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
    require(entries.size <= 24) { "Можно закрепить или скрыть не более 24 приложений за один раз" }
    val invalid = entries.filterNot { it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) }
    require(invalid.isEmpty()) { "Неверный package name: ${invalid.take(3).joinToString()}" }
    return entries.distinct()
}

private fun readLauncherApps(adb: Dadb): List<String> {
    val output = readOnlyShellText(adb, "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER")
    val packages = output.lineSequence()
        .map { it.trim().substringBefore("/") }
        .filter { it.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")) }
        .toMutableSet()
    // SaluteTV's app market declares MAIN/LAUNCHER, but not LEANBACK_LAUNCHER.
    // Keep this exception tied to the exact firmware we tested.
    if (isSberSaluteTv(adb) && resolveLauncherComponent(adb, "ru.sberdevices.starmarket") != null) {
        packages += "ru.sberdevices.starmarket"
    }
    require(packages.isNotEmpty()) { "Телевизор не вернул список приложений с TV-значком запуска" }
    return packages.sorted()
}

private fun readCurrentLauncherConfig(adb: Dadb): JSONObject {
    val provider = try {
        readOnlyShellText(adb, "content read --uri content://com.gathin.tvhome.theme/config.json")
    } catch (_: Exception) { "" }
    if (provider.trim().startsWith("{")) {
        try { return JSONObject(provider.trim()) } catch (_: Exception) { }
    }
    val legacy = try {
        readOnlyShellText(adb, "cat /sdcard/Android/data/com.gathin.tvhome/files/config.json")
    } catch (_: Exception) { "" }
    if (legacy.trim().startsWith("{")) {
        try { return JSONObject(legacy.trim()) } catch (_: Exception) { }
    }
    throw Exception("Не удалось прочитать текущий config.json Launcher. Ничего на телевизоре не изменено.")
}

private fun writeLauncherConfig(adb: Dadb, config: JSONObject): String {
    val packageName = "com.gathin.tvhome"
    require(shellText(adb, "pm path $packageName").contains("package:")) {
        "Clean Your TV Launcher не установлен."
    }
    val safeFile = File.createTempFile("launcher-config-", ".json")
    val remote = "/data/local/tmp/launcher-config.json"
    try {
        safeFile.writeText(config.toString(2), Charsets.UTF_8)
        when (val result = adb.push(safeFile, remote)) {
            is dadb.SyncResult.Success -> Unit
            is dadb.SyncResult.Failure -> throw Exception("Не удалось передать конфигурацию: $result")
        }
        val directory = "/sdcard/Android/data/$packageName/files"
        // Never delete the currently active config before the replacement has been written.
        val command =
            "mkdir -p $directory 2>/dev/null; " +
            "o=\$(content write --uri content://$packageName.theme/config.json < $remote 2>&1); rc=\$?; " +
            "case \"\$o\" in *Unsupported*|*Error*) rc=1;; esac; " +
            "if [ \"\$rc\" -ne 0 ]; then cp $remote $directory/config.json || exit 1; fi; " +
            "rm -f $remote"
        shellText(adb, command)
        val actual = readCurrentLauncherConfig(adb)
        require(actual.toString() == config.toString()) {
            "Launcher не подтвердил запись конфигурации. Существующий файл не удалялся; проверь состояние телевизора."
        }
        shellText(adb, "am force-stop --user 0 $packageName")
        val restart = try {
            shellText(adb, "am start --user 0 -n $packageName/.MainActivity")
        } catch (_: Exception) {
            shellText(adb, "monkey -p $packageName -c android.intent.category.LAUNCHER 1")
        }
        // Confirm that Launcher still exposes the requested config after its restart.
        // The follow-up is read-only; the write and launch commands are never retried here.
        val afterRestart = readCurrentLauncherConfig(adb)
        require(afterRestart.toString() == config.toString()) {
            "После перезапуска Launcher не подтвердил сохранение конфигурации. Проверь состояние телевизора."
        }
        return "$restart Конфигурация повторно проверена после перезапуска Launcher."
    } finally {
        safeFile.delete()
    }
}
private fun ensureSberAppStoreShortcut(context: Context, adb: Dadb): String {
    val storePackage = "ru.sberdevices.starmarket"
    require(isSberSaluteTv(adb)) { "Профиль Sber SaluteTV не подтверждён; настройка магазина отменена." }
    require(shellText(adb, "pm path $storePackage").contains("package:")) {
        "Магазин приложений Sber не установлен."
    }
    require(resolveLauncherComponent(adb, storePackage) != null) {
        "Магазин Sber установлен, но его активность LAUNCHER не найдена."
    }
    val config = readCurrentLauncherConfig(adb)
    config.put("app_library", true)

    // Sber Market has LAUNCHER but no LEANBACK_LAUNCHER entry. The launcher
    // needs it in library_apps before it can build a Home tile for this package.
    val libraryApps = config.optJSONArray("library_apps") ?: JSONArray()
    if ((0 until libraryApps.length()).none { libraryApps.optString(it) == storePackage }) {
        libraryApps.put(storePackage)
    }
    config.put("library_apps", libraryApps)

    // Pin exactly this package and give its tile the requested Russian label.
    val dockApps = config.optJSONArray("dock_apps") ?: JSONArray()
    if ((0 until dockApps.length()).none { dockApps.optString(it) == storePackage }) {
        dockApps.put(storePackage)
    }
    config.put("dock_apps", dockApps)

    val appLabels = config.optJSONArray("app_labels") ?: JSONArray()
    val updatedLabels = JSONArray()
    for (index in 0 until appLabels.length()) {
        val entry = appLabels.optString(index)
        if (!entry.startsWith("$storePackage=")) updatedLabels.put(entry)
    }
    updatedLabels.put("$storePackage=Магазин приложений")
    config.put("app_labels", updatedLabels)

    writeLauncherConfig(adb, config)
    prefs(context).edit().putBoolean("launcher_app_library", true).apply()

    // The launcher stores explicit Home removals privately; config.json cannot override
    // library_home_removed.txt. Open its own catalogue so the user can re-add this one
    // installed app if it had previously been removed from Home.
    shellText(
        adb,
        "am start --user 0 -n com.gathin.tvhome/.MainActivity -a com.gathin.tvhome.action.APP_LIBRARY"
    )
    return "Настройки плитки сохранены. Открыл каталог приложений: если «Магазин приложений» не появился на главном экране, выбери его там и добавь на Home."
}

private fun applyLauncherAppLists(adb: Dadb, dock: List<String>, hidden: List<String>, fillDock: Boolean): String {
    require(dock.none { it in hidden }) {
        "Одно приложение нельзя одновременно закрепить в доке и скрыть с главного экрана."
    }
    val config = readCurrentLauncherConfig(adb)
    if (dock.isEmpty()) {
        config.remove("dock_apps")
        config.remove("rows_below_dock")
    } else config.put("dock_apps", JSONArray(dock))
    if (hidden.isEmpty()) config.remove("hidden_apps") else config.put("hidden_apps", JSONArray(hidden))
    config.put("fill_dock", fillDock)
    val columns = config.optInt("columns", 4).coerceIn(1, 8)
    if (dock.isNotEmpty()) {
        val rowsBelow = if (config.optBoolean("cinematic_home", false)) 0
            else ((dock.size + columns - 1) / columns - 1).coerceIn(0, 2)
        config.put("rows_below_dock", rowsBelow)
        if (rowsBelow == 2) config.put("dock_title", false)
    }
    val restart = writeLauncherConfig(adb, config)
    return "Список приложений обновлён. В доке: ${dock.size}, скрыто с главного экрана: ${hidden.size}. Приложения не удалялись и не отключались. $restart"
}

private fun applyLauncherClockSettings(
    adb: Dadb,
    idleMinutes: Int,
    wallpaper: Boolean,
    wallpaperDim: Int,
    glow: Boolean,
    backOpensClock: Boolean,
    clockFormat: String
): String {
    require(clockFormat in setOf("system", "12", "24")) { "Неверный формат времени" }
    val config = readCurrentLauncherConfig(adb)
        .put("home_idle_clock_minutes", idleMinutes.coerceIn(0, 1440))
        .put("clock_wallpaper", wallpaper)
        .put("clock_wallpaper_dim", wallpaperDim.coerceIn(0, 90))
        .put("clock_glow", glow)
        .put("back_opens_clock", backOpensClock)
        .put("clock_format", clockFormat)
    val restart = writeLauncherConfig(adb, config)
    return "Параметры часов Clean Your TV применены. Авточасы: ${if (idleMinutes <= 0) "выключены" else "через $idleMinutes мин."}. $restart"
}

private fun configureClockDream(context: Context, adb: Dadb, enabled: Boolean): String {
    val component = "com.gathin.tvhome/.ClockDream"
    val current = readTrackedSystemSetting(adb, "screensaver_components").orEmpty()
    val raw = current.split(":").filter { it.isNotBlank() }
    require(raw.all { it.matches(Regex("[A-Za-z0-9_.$/]+")) }) { "Неизвестный формат списка заставок; изменение отменено" }
    val components = raw.toMutableSet()
    if (enabled) components.add(component) else components.remove(component)
    val next = components.joinToString(":")
    val wasEnabled = readTrackedSystemSetting(adb, "screensaver_enabled") == "1"
    val nowEnabled = if (enabled) true else wasEnabled && components.isNotEmpty()
    setTrackedSystemSetting(context, adb, "screensaver_components", next)
    setTrackedSystemSetting(context, adb, "screensaver_enabled", if (nowEnabled) "1" else "0")
    require(readTrackedSystemSetting(adb, "screensaver_components").orEmpty() == next &&
        (readTrackedSystemSetting(adb, "screensaver_enabled") == "1") == nowEnabled) {
        "Телевизор не подтвердил новое состояние заставки"
    }
    return if (enabled) {
        val opened = try { shellText(adb, "am start -a android.settings.DREAM_SETTINGS") } catch (_: Exception) { "Открой настройки заставки вручную." }
        "Системная заставка Clean Your TV включена. $opened"
    } else "Системная заставка Clean Your TV отключена. Другие заставки сохранены."
}

private fun parseLauncherRemoteMappings(raw: String): List<String> {
    val entries = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    require(entries.size <= 32) { "Можно назначить не более 32 кнопок" }
    val packagePattern = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    val actions = setOf("back", "home", "recents", "mute", "sleep", "screensaver", "settings", "wifi", "library", "ignore", "inputs")
    fun validTarget(target: String): Boolean {
        if (target.length > 256 || target.any { it.isWhitespace() }) return false
        if (target in actions) return true
        if (target.startsWith("input:")) return target.removePrefix("input:").matches(Regex("[A-Za-z0-9_./:-]+"))
        if (target.startsWith("guide:")) return packagePattern.matches(target.removePrefix("guide:"))
        if (packagePattern.matches(target)) return true
        return target.matches(Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+"))
    }
    val invalid = entries.filter { entry ->
        var value = entry
        if (value.startsWith("hold:")) value = value.removePrefix("hold:")
        else if (value.startsWith("front:")) value = value.removePrefix("front:")
        if (value.startsWith("scan:")) {
            val parts = value.split(":", limit = 3)
            parts.size != 3 || parts[1].toIntOrNull()?.let { it <= 0 } != false || !validTarget(parts[2])
        } else {
            val parts = value.split(":", limit = 2)
            parts.size != 2 ||
                !(parts[0].matches(Regex("[0-9]{1,6}")) && parts[0].toIntOrNull()?.let { it > 0 } == true ||
                    parts[0].matches(Regex("KEYCODE_[A-Z0-9_]+")) && parts[0] != "KEYCODE_UNKNOWN") ||
                !validTarget(parts[1])
        }
    }
    require(invalid.isEmpty()) {
        "Неверная запись кнопки: ${invalid.take(3).joinToString()}. Проверь keycode и назначение."
    }
    return entries.distinct()
}

private fun configureRemoteKeyService(
    context: Context,
    adb: Dadb,
    enabled: Boolean,
    serviceClass: String
): String {
    require(serviceClass in setOf("HomeKeyService", "InputKeyService", "TclRemoteKeyService")) { "Недопустимый сервис обработки кнопок." }
    val packageName = "com.gathin.tvhome"
    val component = "$packageName/.$serviceClass"
    require(shellText(adb, "pm path $packageName").contains("package:")) { "Clean Your TV Launcher не установлен." }
    if (enabled) {
        val declared = try { shellText(adb, "dumpsys package $packageName | grep -F '$serviceClass'") } catch (_: Exception) { "" }
        require(declared.contains(serviceClass)) { "В установленной версии Launcher нет $serviceClass. Обнови модуль Clean Your TV." }
        // TCL G10 can drop the secure-setting entry if Accessibility is enabled before PackageManager
        // has registered the freshly installed service. Wait after confirming the declaration.
        if (serviceClass == "TclRemoteKeyService") Thread.sleep(3000)
    }
    val current = readTrackedSystemSetting(adb, "enabled_accessibility_services").orEmpty()
    val currentServices = current.split(":").filter { it.isNotBlank() }
    require(currentServices.all { it.matches(Regex("[A-Za-z0-9_.$/]+")) }) { "Неизвестный формат списка служб специальных возможностей; изменение отменено" }
    // G10's WindowManager-log reader must be the only Clean Your TV key helper: the existing
    // HomeKeyService/InputKeyService filter steals held-volume repeats on this firmware.
    val g10FilterHelpers = setOf(
        "$packageName/.HomeKeyService", "$packageName/$packageName.HomeKeyService",
        "$packageName/.InputKeyService", "$packageName/$packageName.InputKeyService"
    )
    val services = currentServices.filterNot {
        enabled && serviceClass == "TclRemoteKeyService" && it in g10FilterHelpers
    }
    val wasEnabled = component in currentServices
    val accessibilityAlreadyOn = readTrackedSystemSetting(adb, "accessibility_enabled") == "1"
    if (enabled && serviceClass == "TclRemoteKeyService" && !accessibilityAlreadyOn &&
        services.any { it != component }) {
        throw IllegalStateException(
            "Специальные возможности выключены, но в списке уже есть другие службы. " +
                "Чтобы не включать их без разрешения, сначала включи службу кнопок TCL вручную."
        )
    }
    if (enabled) {
        try { shellText(adb, "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS") } catch (_: Exception) { }
        if (serviceClass == "TclRemoteKeyService") {
            // G10 adapter: log access plus the two TCL app-ops needed to bind after boot and launch from background.
            shellText(adb, "pm grant $packageName android.permission.READ_LOGS")
            shellText(adb, "cmd appops set $packageName SYSTEM_ALERT_WINDOW allow 2>/dev/null || true")
        }
        try { shellText(adb, "cmd appops set $packageName AUTO_START allow 2>/dev/null || true; cmd appops set $packageName APP_AUTO_START allow 2>/dev/null || true; appops write-settings 2>/dev/null || true") } catch (_: Exception) { }
        val base = services.filterNot { it == component }
        val next = (base + component).distinct().joinToString(":")
        if (wasEnabled) {
            setTrackedSystemSetting(context, adb, "enabled_accessibility_services", base.joinToString(":"))
            Thread.sleep(1000)
        }
        setTrackedSystemSetting(context, adb, "enabled_accessibility_services", next)
        setTrackedSystemSetting(context, adb, "accessibility_enabled", "1")
        val verify = readTrackedSystemSetting(adb, "enabled_accessibility_services").orEmpty().split(":").filter { it.isNotBlank() }
        require(verify.count { it == component } == 1 && verify.filterNot { it == component } == base &&
            readTrackedSystemSetting(adb, "accessibility_enabled") == "1") {
            "Телевизор не подтвердил включение сервис обработки кнопок или изменился список других служб."
        }
        if (serviceClass == "TclRemoteKeyService") {
            // A setting entry alone is not proof: TCL firmware can leave an Accessibility helper unbound.
            Thread.sleep(2000)
            val accessibilityDump = readOnlyShellText(adb, "dumpsys accessibility")
            require(accessibilityDump.contains("TclRemoteKeyService")) {
                "TCL Remote helper записан в настройки, но Android не подтвердил его привязку. " +
                    "Кнопки не считаются настроенными; проверь службу в специальных возможностях."
            }
        }
        return "Сервис $serviceClass включён. Сохранённые назначения готовы к работе."
    } else {
        val next = services.filterNot { it == component }
        setTrackedSystemSetting(context, adb, "enabled_accessibility_services", next.joinToString(":"))
        val verify = readTrackedSystemSetting(adb, "enabled_accessibility_services").orEmpty().split(":").filter { it.isNotBlank() }
        require(component !in verify && verify == next) { "Телевизор не подтвердил отключение $serviceClass." }
        return "Сервис $serviceClass отключён. Остальные службы специальных возможностей сохранены."
    }
}

private fun applyLauncherRemoteMappings(context: Context, adb: Dadb, raw: String): String {
    val entries = parseLauncherRemoteMappings(raw)
    val config = readCurrentLauncherConfig(adb)

    // Both Settings and app_keys are dispatched by HomeKeyService. Writing config alone is
    // insufficient: the accessibility service must be explicitly bound on the TV.
    fun keyCode(rawKey: String): Int? = rawKey.toIntOrNull() ?: when (rawKey) {
        "KEYCODE_NOTIFICATION" -> 83
        // Android reports this physical TCL G13 TV key as KEYCODE_GUIDE (172).
        "KEYCODE_GUIDE" -> 172
        else -> null
    }
    val settingsCodes = entries.mapNotNull { entry ->
        val value = entry.removePrefix("hold:").removePrefix("front:")
        if (value.startsWith("scan:")) return@mapNotNull null
        val parts = value.split(":", limit = 2)
        if (parts.size == 2 && parts[1] == "settings") keyCode(parts[0]) else null
    }
    if (settingsCodes.isNotEmpty()) {
        val existing = config.optJSONArray("settings_key_keycodes") ?: JSONArray()
        val merged = (0 until existing.length()).mapNotNull { existing.optInt(it).takeIf { code -> code > 0 } }
            .plus(settingsCodes).distinct()
        config.put("settings_key_keycodes", JSONArray(merged))
        // On this explicitly mapped TCL profile, route the physical Settings key
        // to Clean Your TV's floating panel instead of Android system Settings.
        config.put("settings_key_panel", true)
    }

    val appEntries = entries.filterNot { entry ->
        val value = entry.removePrefix("hold:").removePrefix("front:")
        !value.startsWith("scan:") && value.split(":", limit = 2).getOrNull(1) == "settings"
    }.map { entry ->
        val prefix = when {
            entry.startsWith("hold:") -> "hold:"
            entry.startsWith("front:") -> "front:"
            else -> ""
        }
        val value = entry.removePrefix(prefix)
        if (value.startsWith("scan:")) entry else {
            val parts = value.split(":", limit = 2)
            if (parts.size != 2) entry else {
                val code = keyCode(parts[0])?.toString() ?: parts[0]
                val target = parts[1].removePrefix("guide:")
                prefix + code + ":" + target
            }
        }
    }
    if (appEntries.isEmpty()) config.remove("app_keys") else config.put("app_keys", JSONArray(appEntries))
    config.put("key_filter", true)
    val restart = writeLauncherConfig(adb, config)
    if (settingsCodes.isNotEmpty()) {
        val saved = readCurrentLauncherConfig(adb)
        val savedCodes = saved.optJSONArray("settings_key_keycodes") ?: JSONArray()
        val verifiedCodes = (0 until savedCodes.length()).mapNotNull { savedCodes.optInt(it).takeIf { code -> code > 0 } }
        require(settingsCodes.all { it in verifiedCodes } && saved.optBoolean("settings_key_panel", false)) {
            "Launcher не подтвердил сохранение назначения шестерёнки и режима боковой панели."
        }
    }
    val service = if (settingsCodes.isNotEmpty() || appEntries.isNotEmpty()) {
        configureRemoteKeyService(context, adb, true, "HomeKeyService")
    } else "Назначений для системного обработчика кнопок нет."
    if (settingsCodes.isNotEmpty()) {
        // Do not report the gear as configured unless Android has actually bound its key handler.
        Thread.sleep(1200)
        val accessibility = readOnlyShellText(adb, "dumpsys accessibility")
        require(accessibility.contains("HomeKeyService")) {
            "Назначение шестерёнки записано, но Android не подтвердил привязку HomeKeyService. Кнопка не считается настроенной."
        }
    }
    return "Назначения кнопок сохранены: ${settingsCodes.size + appEntries.size}. $service $restart"
}

/**
 * Applies the matched TV profile's remote-key rules as part of automatic setup.
 * The mapping must not depend on a hidden/manual Launcher settings screen.
 */
private fun applyProfileRemoteKeyMappingsIfAvailable(
    context: Context,
    adb: Dadb,
    profile: TvModelProfile?
): String? {
    val mappings = profile?.remoteKeyMappings.orEmpty().toMutableList()
    // Haier MatrixTV EE 50 (omonia, Android 14): owner-tested remote mappings.
    // Gear: Android keyCode 83 opens/toggles Clean Your TV's quick panel.
    // Program: Android scanCode 362 launches the built-in MediaTek Live TV app.
    // Keep both mappings restricted to this exact tested profile.
    // Resolve the owner-tested Haier EE mapping from the exact hardware fingerprint as
    // well as the catalog ID. The final HOME handover re-matches TV details independently;
    // a transient/ambiguous catalog match must not silently skip these two verified keys.
    // The hardware predicate is deliberately exact (omonia + SDK 34 + HR9676EU fingerprint),
    // so this cannot spill over to Haier MatrixTV AR or other Haier models.
    if (profile?.id == "aqua-matrixtv-ee-50" || isHaierMatrixTvEe(adb)) {
        listOf(
            "83:settings",
            "scan:362:com.mediatek.tv.oneworld.tvcenter"
        ).forEach { mapping ->
            if (mappings.none { it.removePrefix("hold:").removePrefix("front:") == mapping }) {
                mappings += mapping
            }
        }
    }
    val manufacturer = runCatching { readOnlyShellText(adb, "getprop ro.product.manufacturer").trim() }.getOrDefault("")
    val device = runCatching { readOnlyShellText(adb, "getprop ro.product.device").trim() }.getOrDefault("")
    val product = runCatching { readOnlyShellText(adb, "getprop ro.product.name").trim() }.getOrDefault("")
    val brand = runCatching { readOnlyShellText(adb, "getprop ro.product.brand").trim() }.getOrDefault("")
    val isTclG10 = (manufacturer.equals("TCL", true) || brand.equals("TCL", true)) &&
        (device.equals("G10", true) || product.startsWith("G10_4K", true))
    val platform = profile?.platform
    // Classify the actual device from independent Android/Fire TV signals. This matters for
    // conservative brand profiles whose display label may combine Android TV and Fire TV.
    val detectedPlatform = runCatching {
        val installedPackages = PackageListParser.parse(readOnlyShellText(adb, "pm list packages"))
        val systemFeatures = readOnlyShellText(adb, "pm list features").lineSequence()
            .mapNotNull { line ->
                line.trim().takeIf { it.startsWith("feature:") }
                    ?.substringAfter("feature:")?.trim()?.takeIf { it.isNotBlank() }
            }.toSet()
        TvPlatformClassifier.classify(
            TvPlatformSignals(
                manufacturer = manufacturer,
                brand = brand,
                model = readOnlyShellText(adb, "getprop ro.product.model").trim(),
                buildCharacteristics = readOnlyShellText(adb, "getprop ro.build.characteristics").trim(),
                installedPackages = installedPackages,
                systemFeatures = systemFeatures
            )
        )
    }.getOrDefault(TvPlatformKind.UNKNOWN)
    // Remote-only catalog entries are review-only. They must not authorize even
    // generic remote automation; the device classifier can still identify Android TV safely.
    val trustedProfilePlatform = platform.takeIf { profile?.automaticDisableTrusted == true }
    val isAndroidTvFamily = TvPlatformClassifier.supportsGenericRemoteKeyDefaults(
        profilePlatform = trustedProfilePlatform,
        detectedPlatform = detectedPlatform
    )

    // Generic Android/Google TV fallback: KEYCODE_SETTINGS (176) is the Android
    // standard. Keep vendor-specific settings mappings too; never guess a vendor code.
    if (isAndroidTvFamily && !isTclG10 &&
        mappings.none { it.removePrefix("hold:").removePrefix("front:").startsWith("176:settings") }) {
        mappings += "176:settings"
    }

    // All TCL Android TV / Google TV models use one shared accessibility-key path.
    // The Settings key is normally reported as KEYCODE_NOTIFICATION (83); include the
    // Android standard Settings code as a harmless fallback. Keep any profile-specific
    // remote mappings, because older TCL firmware may expose different vendor codes.
    val isTclAndroidTv = (manufacturer.equals("TCL", true) || brand.equals("TCL", true)) &&
        isAndroidTvFamily
    if (isTclAndroidTv) {
        val configuredSettingsCodes = mappings.mapNotNull { entry ->
            val value = entry.removePrefix("hold:").removePrefix("front:")
            val rawCode = value.substringBefore(':')
            when (rawCode) {
                "KEYCODE_NOTIFICATION" -> 83
                else -> rawCode.toIntOrNull()
            }.takeIf { value.endsWith(":settings") }
        }.toSet()
        if (83 !in configuredSettingsCodes) mappings += "83:settings"
        if (176 !in configuredSettingsCodes) mappings += "176:settings"
    }

    // KEYCODE_TV (170) is the standard Android TV key. Map it only when this
    // exact profile declares a Live TV app and the package is installed on this device.
    val liveTvPackage = profile?.liveTvPackage
    if (isAndroidTvFamily && !isTclG10 && !liveTvPackage.isNullOrBlank() &&
        liveTvPackage.matches(Regex("[A-Za-z0-9._]+")) &&
        mappings.none { it.removePrefix("hold:").removePrefix("front:").endsWith(":$liveTvPackage") }) {
        val installed = runCatching {
            readOnlyShellText(adb, "pm path $liveTvPackage").contains("package:")
        }.getOrDefault(false)
        if (installed) mappings += "170:$liveTvPackage"
    }

    // TCL Google TV remotes share the vendor TV key code on the supported G-series firmware.
    // Use the profile's declared Live TV package only when it is the TCL TV app and installed.
    if (isTclAndroidTv && liveTvPackage == "com.tcl.tv" &&
        mappings.none { it.removePrefix("hold:").removePrefix("front:").startsWith("4001:") }) {
        val installed = runCatching {
            readOnlyShellText(adb, "pm path com.tcl.tv").contains("package:")
        }.getOrDefault(false)
        if (installed) mappings += "4001:com.tcl.tv"
    }

    if (mappings.isEmpty() && !isTclAndroidTv) return null
    val launcherInstalled = runCatching {
        readOnlyShellText(adb, "pm path com.gathin.tvhome").contains("package:")
    }.getOrDefault(false)
    if (!launcherInstalled) return null
    return runCatching {
        buildList {
            if (mappings.isNotEmpty()) {
                add("Пульт (${profile?.id ?: "модель"}): " +
                    applyLauncherRemoteMappings(context, adb, mappings.joinToString("\n")))
            }
            if (isTclAndroidTv) {
                // Retire the experimental G10 logcat bridge. The same two accessibility
                // helpers are used across TCL Android/Google TV, as manually verified on G10.
                add("TCL: " + configureRemoteKeyService(context, adb, false, "TclRemoteKeyService"))
                add("TCL: " + configureRemoteKeyService(context, adb, true, "InputKeyService"))
                Thread.sleep(1200)
                val accessibility = readOnlyShellText(adb, "dumpsys accessibility")
                require(accessibility.contains("InputKeyService")) {
                    "Назначения TCL записаны, но Android не подтвердил привязку InputKeyService. Кнопки не считаются настроенными."
                }
            }
        }.joinToString(" ")
    }.getOrElse { error ->
        "⚠ Автонастройка кнопок ${profile?.id?.let { "профиля $it" } ?: "TCL G10"} не выполнена: ${errorText(error)}"
    }
}

private fun applyFinalProfileRemoteKeyMappings(context: Context, adb: Dadb): String {
    val profile = matchTvModelProfile(readTvDetails(adb), loadTvModelProfiles(context))?.profile
    // Run the device-level fallback even when profile matching is ambiguous: TCL G10
    // has its own narrowly-scoped non-filtering key service and must not depend on catalog matching.
    val result = applyProfileRemoteKeyMappingsIfAvailable(context, adb, profile)
    if (result.isNullOrBlank() && profile?.remoteKeyMappings.isNullOrEmpty()) {
        return "Финальный этап кнопок пропущен: для этой модели нет профильных назначений."
    }
    return if (result.isNullOrBlank() || result.startsWith("⚠")) {
        "⚠ Финальная настройка кнопок не подтверждена: ${result ?: "нет результата"}"
    } else {
        "Финальная проверка после настройки служб: $result"
    }
}

private fun disableLauncherRemoteMappings(adb: Dadb): String {
    val config = readCurrentLauncherConfig(adb)
    config.remove("app_keys")
    config.remove("key_filter")
    val restart = writeLauncherConfig(adb, config)
    return "Назначения кнопок очищены. InputKeyService оставлен включённым для штатной кнопки TV/Input; при необходимости отключи его в настройках специальных возможностей. $restart"
}

private fun launcherWallpaperExists(adb: Dadb): Boolean? {
    val packageName = "com.gathin.tvhome"
    val path = "/sdcard/Android/data/$packageName/files/wallpaper.jpg"
    return try {
        when (shellText(
            adb,
            "if content read --uri content://$packageName.theme/wallpaper.jpg >/dev/null 2>&1; then echo present; elif [ -f $path ]; then echo present; else echo absent; fi"
        ).trim()) {
            "present" -> true
            "absent" -> false
            else -> null
        }
    } catch (_: Exception) { null }
}

private fun removeLauncherWallpaper(adb: Dadb): String {
    val packageName = "com.gathin.tvhome"
    val path = "/sdcard/Android/data/$packageName/files/wallpaper.jpg"

    // Try the Launcher provider first, then use the legacy file only when a
    // read-only probe shows that the wallpaper is still present or unknown.
    try {
        shellText(adb, "content delete --uri content://$packageName.theme/wallpaper.jpg")
    } catch (_: Exception) {
        // The provider may be unavailable on older Launcher versions.
    }

    if (launcherWallpaperExists(adb) != false) {
        shellText(adb, "rm -f $path")
    }

    require(launcherWallpaperExists(adb) == false) {
        "Launcher не подтвердил удаление прежних обоев. Конфигурация резервной копии не записана."
    }
    return "Отсутствие файла обоев проверено."
}

private fun readLauncherWallpaper(adb: Dadb): ByteArray? {
    fun decode(encoded: String): ByteArray? {
        if (encoded.isBlank()) return null
        val compact = encoded.filterNot { it.isWhitespace() }
        if (compact.length > 16 * 1024 * 1024) throw Exception("Файл обоев слишком большой для резервной копии")
        val bytes = try { Base64.decode(compact, Base64.DEFAULT) } catch (_: Exception) { return null }
        if (bytes.size !in 64..(12 * 1024 * 1024)) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 12000 || bounds.outHeight > 12000) return null
        return bytes
    }

    // Some Launcher versions expose the provider command but return an
    // unsupported/error payload. Accept it only when it decodes to an image,
    // then fall back to the legacy file path.
    val provider = try {
        readOnlyShellText(adb, "content read --uri content://com.gathin.tvhome.theme/wallpaper.jpg | base64")
    } catch (_: Exception) { "" }
    decode(provider)?.let { return it }

    val legacy = try {
        readOnlyShellText(adb, "cat /sdcard/Android/data/com.gathin.tvhome/files/wallpaper.jpg | base64")
    } catch (_: Exception) { "" }
    return decode(legacy)
}

private fun verifyLauncherBackupArchive(archive: File, hasWallpaper: Boolean, collectionCount: Int) {
    java.util.zip.ZipFile(archive).use { zip ->
        val names = linkedSetOf<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            require(!entry.isDirectory && names.add(entry.name)) { "Автокопия содержит повторяющиеся или недопустимые записи." }
            val bounds = when {
                entry.name == "config.json" -> 2L to (1024L * 1024L)
                entry.name == "wallpaper-state.txt" -> 3L to 16L
                entry.name == "wallpaper.jpg" -> 64L to (12L * 1024L * 1024L)
                entry.name.matches(Regex("wallpapers/wallpaper-[0-9]{3}\\.(jpg|jpeg|png|webp)")) -> 64L to (10L * 1024L * 1024L)
                else -> throw IllegalStateException("Неизвестная запись в автокопии: ${entry.name}")
            }
            val limit = bounds.second
            require(entry.size in bounds.first..limit) { "Некорректный размер записи ${entry.name} в автокопии." }
            var copied = 0L
            val buffer = ByteArray(8192)
            zip.getInputStream(entry).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    require(copied <= limit) { "Запись ${entry.name} превышает допустимый размер." }
                }
            }
            require(copied == entry.size) { "Запись ${entry.name} повреждена или сохранена не полностью." }
        }
        require("config.json" in names && "wallpaper-state.txt" in names) { "В автокопии отсутствуют обязательные данные." }
        require(("wallpaper.jpg" in names) == hasWallpaper) { "Состояние обоев в автокопии не совпадает с исходным." }
        require(names.count { it.startsWith("wallpapers/") } == collectionCount) { "Количество файлов коллекции в автокопии не совпадает с исходным." }
        val configText = zip.getInputStream(zip.getEntry("config.json")).bufferedReader(Charsets.UTF_8).use { it.readText() }
        require(JSONObject(configText).length() > 0) { "Конфигурация в автокопии повреждена." }
        val state = zip.getInputStream(zip.getEntry("wallpaper-state.txt")).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
        require(state in setOf("present", "absent", "unknown") && ((state == "present") == hasWallpaper)) {
            "Состояние обоев в автокопии некорректно."
        }
    }
}

private fun cleanupStaleLauncherTemporaryFiles(context: Context) {
    val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
    context.cacheDir.listFiles()?.forEach { file ->
        val staleBackup = file.name.startsWith("cleanyourtv-backup-") && file.name.endsWith(".zip")
        val staleRestore = file.name.startsWith("cleanyourtv-restore-") &&
            (file.name.endsWith(".json") || file.name.endsWith(".jpg"))
        if (file.isFile && (staleBackup || staleRestore) && file.lastModified() < cutoff) {
            runCatching { file.delete() }
        }
    }
}

private fun cleanupInstalledUpdateApk(context: Context) {
    val apk = File(context.cacheDir, "updates/tv-apk-installer-update.apk")
    if (!apk.isFile) return

    try {
        @Suppress("DEPRECATION")
        val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0) ?: return
        if (archive.packageName != context.packageName) return

        @Suppress("DEPRECATION")
        val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val archiveVersion = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode
            else archive.versionCode.toLong()
        @Suppress("DEPRECATION")
        val installedVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode
            else installed.versionCode.toLong()

        // Delete only after Android has actually installed this APK (or a newer app version).
        if (installedVersion >= archiveVersion) {
            apk.delete()
        }
    } catch (_: Exception) {
        // Keep the APK if installation cannot be confirmed safely.
    }
}

private fun sha256BackupFile(file: File): ByteArray {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest()
}

private fun sha256BackupStream(input: java.io.InputStream): ByteArray {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    input.buffered().use { stream ->
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest()
}

private fun saveLauncherThemeRollback(context: Context, adb: Dadb): String {
    val (archive, hasWallpaper, collectionCount) = exportLauncherBackup(context, adb)
    try {
        val destination = File(context.filesDir, "launcher-theme-rollback.zip")
        val expectedLength = archive.length()
        archive.copyTo(destination, overwrite = true)
        require(destination.isFile && destination.length() == expectedLength) {
            "Не удалось полностью сохранить автокопию оформления. Новая тема не применена."
        }
        verifyLauncherBackupArchive(destination, hasWallpaper, collectionCount)
        return "Автокопия прежнего оформления сохранена и проверена (${if (hasWallpaper) "с обоями" else "без файла обоев"}, коллекция: $collectionCount)."
    } finally {
        archive.delete()
    }
}
private fun exportLauncherBackup(context: Context, adb: Dadb): Triple<File, Boolean, Int> {
    val config = readCurrentLauncherConfig(adb)
    val wallpaper = readLauncherWallpaper(adb)
    val wallpaperState = when {
        wallpaper != null -> "present"
        launcherWallpaperExists(adb) == false -> "absent"
        else -> "unknown"
    }
    val collectionDir = File(context.filesDir, "launcher_wallpapers")
    val allowed = Regex("wallpaper-[0-9]{3}\\.(jpg|jpeg|png|webp)")
    val collection = collectionDir.listFiles()?.filter { file ->
        file.isFile && allowed.matches(file.name) && file.length() in 64..(10 * 1024 * 1024).toLong()
    }?.sortedBy { it.name }?.take(100) ?: emptyList()
    require(collection.sumOf { it.length() } <= 50L * 1024 * 1024) { "Коллекция обоев на телефоне превышает 50 МБ" }
    val archive = File.createTempFile("cleanyourtv-backup-", ".zip", context.cacheDir)
    try {
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("config.json"))
            zip.write(config.toString(2).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("wallpaper-state.txt"))
            zip.write(wallpaperState.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (wallpaper != null) {
                zip.putNextEntry(ZipEntry("wallpaper.jpg"))
                zip.write(wallpaper)
                zip.closeEntry()
            }
            collection.forEach { file ->
                zip.putNextEntry(ZipEntry("wallpapers/${file.name}"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        verifyLauncherBackupArchive(archive, wallpaper != null, collection.size)
        return Triple(archive, wallpaper != null, collection.size)
    } catch (e: Exception) {
        archive.delete()
        throw e
    }
}

private fun restoreLauncherBackup(context: Context, uri: Uri, adb: Dadb): String {
    val input = context.contentResolver.openInputStream(uri) ?: throw Exception("Не удалось открыть ZIP-архив")
    return restoreLauncherBackupFromStream(context, input, adb)
}

private fun restoreLauncherBackupFile(context: Context, file: File, adb: Dadb): String {
    require(file.isFile && file.length() in 1..(64L * 1024L * 1024L)) {
        "Автоматическая резервная копия оформления не найдена или повреждена"
    }
    return restoreLauncherBackupFromStream(context, file.inputStream(), adb)
}

private fun restoreLauncherBackupFromStream(context: Context, input: java.io.InputStream, adb: Dadb): String {
    var configBytes: ByteArray? = null
    var wallpaperBytes: ByteArray? = null
    var wallpaperState: String? = null
    val collectionBytes = linkedMapOf<String, ByteArray>()
    var totalBytes = 0
    var collectionTotalBytes = 0
    val allowedWallpaper = Regex("wallpaper-[0-9]{3}\\.(jpg|jpeg|png|webp)")
    var zipEntryCount = 0
    fun validateImage(bytes: ByteArray, label: String, extension: String) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..12000 && bounds.outHeight in 1..12000) {
            "$label повреждён или имеет слишком большое разрешение"
        }
        val expectedMime = when (extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> throw IllegalArgumentException("Неподдерживаемый формат изображения: $label")
        }
        require(bounds.outMimeType == expectedMime) {
            "$label: формат содержимого не соответствует расширению файла"
        }
    }
    ZipInputStream(input).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            zipEntryCount++
            require(zipEntryCount <= 104) { "В архиве слишком много элементов" }
            require(entry.name.length <= 128 && !entry.name.startsWith("/") &&
                !entry.name.contains('\\') && entry.name.split('/').none { it == ".." || it == "." }) {
                "В архиве обнаружен недопустимый путь"
            }
            if (entry.isDirectory) {
                require(entry.name == "wallpapers/") { "В архиве обнаружена неизвестная папка: ${entry.name}" }
                zip.closeEntry()
                continue
            }
            val collectionName = if (entry.name.startsWith("wallpapers/")) entry.name.removePrefix("wallpapers/") else null
            require(entry.name == "config.json" || entry.name == "wallpaper.jpg" || entry.name == "wallpaper-state.txt" ||
                (collectionName != null && allowedWallpaper.matches(collectionName))) {
                "В архиве есть неподдерживаемый файл: ${entry.name}"
            }
            val maxEntrySize = when {
                entry.name == "config.json" -> 1024 * 1024
                entry.name == "wallpaper.jpg" -> 12 * 1024 * 1024
                entry.name == "wallpaper-state.txt" -> 16
                else -> 10 * 1024 * 1024
            }
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var entryBytes = 0
            while (true) {
                val count = zip.read(buffer)
                if (count < 0) break
                entryBytes += count
                totalBytes += count
                require(entryBytes <= maxEntrySize && totalBytes <= 64 * 1024 * 1024) {
                    "Резервная копия превышает допустимый размер"
                }
                output.write(buffer, 0, count)
            }
            val bytes = output.toByteArray()
            when {
                entry.name == "config.json" -> {
                    require(configBytes == null) { "В архиве несколько файлов config.json" }
                    require(entryBytes in 2..(1024 * 1024)) { "Некорректный размер config.json" }
                    configBytes = bytes
                }
                entry.name == "wallpaper.jpg" -> {
                    require(wallpaperBytes == null) { "В архиве несколько файлов wallpaper.jpg" }
                    require(entryBytes in 64..(12 * 1024 * 1024)) { "Некорректный размер wallpaper.jpg" }
                    validateImage(bytes, "wallpaper.jpg", "jpg")
                    wallpaperBytes = bytes
                }
                entry.name == "wallpaper-state.txt" -> {
                    require(wallpaperState == null) { "В архиве несколько файлов wallpaper-state.txt" }
                    require(entryBytes in 3..16) { "Некорректный wallpaper-state.txt" }
                    wallpaperState = String(bytes, Charsets.UTF_8).trim()
                    require(wallpaperState in setOf("present", "absent", "unknown")) { "Неизвестное состояние обоев в архиве" }
                }
                collectionName != null -> {
                    require(collectionBytes.size < 100) { "В архиве больше 100 обоев" }
                    require(collectionName !in collectionBytes) { "В архиве повторяется файл $collectionName" }
                    require(entryBytes in 64..(10 * 1024 * 1024)) { "Некорректный размер $collectionName" }
                    collectionTotalBytes += entryBytes
                    require(collectionTotalBytes <= 50 * 1024 * 1024) { "Коллекция обоев в архиве больше 50 МБ" }
                    validateImage(bytes, collectionName, collectionName.substringAfterLast('.'))
                    collectionBytes[collectionName] = bytes
                }
            }
            zip.closeEntry()
        }
    }
    val config = JSONObject(String(configBytes ?: throw Exception("В архиве отсутствует config.json"), Charsets.UTF_8))
    require(config.length() > 0) { "Конфигурация в резервной копии пустая" }
    val wallpaper = wallpaperBytes
    require(wallpaperState != "present" || wallpaper != null) { "В архиве отмечены обои, но wallpaper.jpg отсутствует" }
    require(wallpaperState != "absent" || wallpaper == null) { "Архив противоречив: состояние обоев отмечено как отсутствующее, но файл есть" }

    // Preflight local recovery state before changing config or wallpaper on the TV.
    val destination = File(context.filesDir, "launcher_wallpapers")
    val staging = File(context.filesDir, "launcher-wallpapers-restore")
    val previous = File(context.filesDir, "launcher-wallpapers-previous")
    if (collectionBytes.isNotEmpty()) {
        require(!previous.exists()) {
            "Найдена незавершённая предыдущая операция с коллекцией обоев. Сначала проверь резервную папку; настройки телевизора не изменены."
        }
        if (staging.exists()) require(staging.deleteRecursively()) {
            "Не удалось очистить временную папку восстановления. Настройки телевизора не изменены."
        }
    }

    val baseRestore = if (wallpaper == null) {
        val wallpaperNote = if (wallpaperState == "absent") removeLauncherWallpaper(adb) else ""
        val configNote = writeLauncherConfig(adb, config)
        listOf(wallpaperNote, configNote).filter { it.isNotBlank() }.joinToString(" ")
    } else {
        val configFile = File.createTempFile("cleanyourtv-restore-", ".json", context.cacheDir)
        val wallpaperFile = File.createTempFile("cleanyourtv-restore-", ".jpg", context.cacheDir)
        try {
            configFile.writeText(config.toString(2), Charsets.UTF_8)
            wallpaperFile.writeBytes(wallpaper)
            pushLauncherTheme(adb, "backup", configFile, wallpaperFile, preservePersonalSettings = false)
        } finally {
            configFile.delete()
            wallpaperFile.delete()
        }
    }
    if (collectionBytes.isEmpty()) {
        val wallpaperNote = when {
            wallpaper != null -> "Текущие обои восстановлены."
            wallpaperState == "absent" -> "Восстановлено отсутствие файла обоев."
            else -> "Файл обоев не удалось сохранить; текущие обои оставлены без изменений."
        }
        return "Конфигурация Clean Your TV восстановлена. $wallpaperNote Коллекция ротации не менялась. $baseRestore"
    }
    // Replace the phone-side collection transactionally. Keep the previous
    // directory until the TV accepts the new collection; never delete the only copy.
    require(staging.mkdirs()) { "Не удалось подготовить коллекцию обоев для восстановления" }
    var previousMoved = false
    try {
        collectionBytes.forEach { (name, bytes) ->
            File(staging, name).writeBytes(bytes)
        }
        if (destination.exists()) {
            require(destination.renameTo(previous)) {
                "Не удалось сохранить прежнюю коллекцию обоев. Восстановление отменено."
            }
            previousMoved = true
        }
        require(staging.renameTo(destination)) {
            "Не удалось активировать новую коллекцию обоев"
        }
        val localFiles = destination.listFiles()?.filter { it.isFile && allowedWallpaper.matches(it.name) }
            ?.sortedBy { it.name } ?: emptyList()
        val rotation = uploadWallpaperCollection(
            adb,
            localFiles,
            config.optInt("wallpaper_rotation_minutes", 0),
            config.optString("wallpaper_order", "shuffle").takeIf { it in setOf("sequential", "shuffle") } ?: "shuffle"
        )
        val cleanupNote = if (previousMoved) {
            val removed = runCatching { previous.deleteRecursively() && !previous.exists() }.getOrDefault(false)
            if (removed || !previous.exists()) "" else
                " Прежняя коллекция сохранена в ${previous.absolutePath}; удали её вручную после проверки новой коллекции."
        } else ""
        return "Резервная копия восстановлена: конфигурация, ${if (wallpaper != null) "текущие обои и " else ""}${collectionBytes.size} изображений коллекции. $baseRestore $rotation$cleanupNote"
    } catch (e: Exception) {
        // Restore the old local collection if staging or TV upload failed.
        if (destination.exists()) destination.deleteRecursively()
        var tvRollbackSucceeded = false
        if (previousMoved && previous.exists() && previous.renameTo(destination)) {
            val oldFiles = destination.listFiles()
                ?.filter { it.isFile && allowedWallpaper.matches(it.name) }
                ?.sortedBy { it.name } ?: emptyList()
            tvRollbackSucceeded = runCatching {
                uploadWallpaperCollection(
                    adb,
                    oldFiles,
                    config.optInt("wallpaper_rotation_minutes", 0),
                    config.optString("wallpaper_order", "shuffle").takeIf { it in setOf("sequential", "shuffle") } ?: "shuffle"
                )
            }.isSuccess
        }
        staging.deleteRecursively()
        val rollbackNote = if (previousMoved) {
            if (tvRollbackSucceeded) " Прежняя коллекция возвращена и на телефоне, и на телевизоре."
            else " Прежняя коллекция возвращена на телефоне; проверь список обоев на телевизоре вручную."
        } else ""
        throw Exception("Не удалось завершить восстановление коллекции: ${errorText(e)}.$rollbackNote", e)
    }
}

private fun applyLauncherHomeKeySettings(adb: Dadb, longPressHome: Boolean): String {
    val config = readCurrentLauncherConfig(adb)
        .put("home_long_press_home", longPressHome)
    val restart = writeLauncherConfig(adb, config)
    return "Перехват долгого нажатия Home ${if (longPressHome) "включён" else "выключен"}. Для работы требуется HomeKeyService. $restart"
}

private fun enableHomeKeyService(context: Context, adb: Dadb): String {
    val packageName = "com.gathin.tvhome"
    val component = "$packageName/.HomeKeyService"
    val fullComponent = "$packageName/$packageName.HomeKeyService"
    fun isOurService(entry: String): Boolean = entry == component || entry == fullComponent

    require(shellText(adb, "pm path $packageName").contains("package:")) {
        "Clean Your TV Launcher не установлен."
    }
    val declared = try { shellText(adb, "dumpsys package $packageName | grep -F 'HomeKeyService'") } catch (_: Exception) { "" }
    require(declared.contains("HomeKeyService")) {
        "В установленной версии Launcher нет HomeKeyService. Обнови модуль Clean Your TV."
    }

    // Never turn Accessibility on if that would also start unrelated services.
    val rawResult = shellText(adb, "settings get secure enabled_accessibility_services").trim()
    val raw = rawResult.takeUnless { it.isBlank() || it == "null" }.orEmpty()
    val settingIdentity = readTvIdentity(adb)
    val originalServicesValue = readTrackedSystemSetting(adb, "enabled_accessibility_services")
    val originalAccessibilityValue = readTrackedSystemSetting(adb, "accessibility_enabled")
    val validEntry = Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+")
    val services = if (raw.isEmpty()) emptyList() else raw.split(":")
    require(services.size <= 50 && services.all { validEntry.matches(it) }) {
        "Список специальных возможностей имеет неизвестный формат. Ничего не изменено."
    }
    val others = services.filterNot(::isOurService).distinct()
    val accessibilityOn = shellText(adb, "settings get secure accessibility_enabled").trim() == "1"
    if (!accessibilityOn && others.isNotEmpty()) {
        throw IllegalStateException(
            "Специальные возможности телевизора выключены, но в списке есть другие службы. " +
                "Чтобы не включать их без разрешения, сначала включи HomeKeyService вручную в настройках телевизора."
        )
    }

    val next = (others + component).distinct().joinToString(":")
    if (raw != next) {
        // Compare-and-set on the TV: don't overwrite a service list changed after our read.
        val expectedCondition = if (raw.isEmpty()) {
            "[ -z \"\$current\" ] || [ \"\$current\" = null ]"
        } else {
            "[ \"\$current\" = '" + raw + "' ]"
        }
        recordTrackedSystemSettingChange(context, settingIdentity, "enabled_accessibility_services", originalServicesValue, next)
        val command = "current=\$(settings get secure enabled_accessibility_services); " +
            "if $expectedCondition; then settings put secure enabled_accessibility_services '$next'; " +
            "else echo 'ACCESSIBILITY_LIST_CHANGED' >&2; exit 3; fi"
        shellText(adb, command)
    }
    if (!accessibilityOn) {
        recordTrackedSystemSettingChange(context, settingIdentity, "accessibility_enabled", originalAccessibilityValue, "1")
        shellText(adb, "settings put secure accessibility_enabled 1")
    }

    val verifiedRaw = shellText(adb, "settings get secure enabled_accessibility_services").trim()
    val verifiedServices = verifiedRaw.takeUnless { it.isBlank() || it == "null" }?.split(":").orEmpty()
    val verifiedEnabled = shellText(adb, "settings get secure accessibility_enabled").trim() == "1"
    require(verifiedServices.count(::isOurService) == 1 &&
        verifiedServices.filterNot(::isOurService) == others && verifiedEnabled) {
        "Телевизор не подтвердил включение HomeKeyService или список служб изменился. Проверь настройки специальных возможностей."
    }
    return "HomeKeyService включён и проверен. Другие службы специальных возможностей не включались. " +
        "Список служб проверяется перед записью, чтобы не затереть изменения пользователя. " +
        "Служба нужна только пультам, которые отправляют KEYCODE_ALL_APPS вместо обычной кнопки Home."
}

private fun copyLauncherWallpaperUris(context: Context, uris: List<Uri>): List<File> {
    require(uris.isNotEmpty()) { "Не выбраны изображения" }
    require(uris.size <= 100) { "Можно выбрать не более 100 обоев" }
    val staging = File(context.cacheDir, "launcher-wallpapers-stage")
    if (staging.exists()) staging.deleteRecursively()
    require(staging.mkdirs()) { "Не удалось создать временную папку обоев" }
    var totalBytes = 0L
    try {
        uris.forEachIndexed { index, uri ->
            val displayName = try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            } catch (_: Exception) { null }
            val mime = context.contentResolver.getType(uri)?.lowercase()
            val extension = when (mime) {
                "image/jpeg", "image/jpg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                else -> displayName?.substringAfterLast('.', "")?.lowercase()
                    ?.takeIf { it in setOf("jpg", "jpeg", "png", "webp") } ?: "jpg"
            }
            val target = File(staging, "wallpaper-${(index + 1).toString().padStart(3, '0')}.$extension")
            val input = context.contentResolver.openInputStream(uri) ?: throw Exception("Не удалось открыть изображение №${index + 1}")
            var fileBytes = 0
            input.use { source ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        fileBytes += count
                        totalBytes += count
                        require(fileBytes <= 10 * 1024 * 1024) { "Изображение №${index + 1} больше 10 МБ" }
                        require(totalBytes <= 50L * 1024 * 1024) { "Общий размер коллекции больше 50 МБ" }
                        output.write(buffer, 0, count)
                    }
                }
            }
            require(fileBytes >= 64) { "Изображение №${index + 1} пустое" }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(target.absolutePath, bounds)
            require(bounds.outWidth in 1..12000 && bounds.outHeight in 1..12000) {
                "Файл №${index + 1} не является поддерживаемым изображением или имеет слишком большое разрешение"
            }
        }
        val destination = File(context.filesDir, "launcher_wallpapers")
        if (destination.exists()) require(destination.deleteRecursively()) { "Не удалось заменить старую коллекцию обоев" }
        if (!staging.renameTo(destination)) {
            require(destination.mkdirs()) { "Не удалось создать папку коллекции обоев" }
            staging.listFiles()?.forEach { file -> file.copyTo(File(destination, file.name), overwrite = true) }
            staging.deleteRecursively()
        }
        return destination.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()
    } catch (e: Exception) {
        staging.deleteRecursively()
        throw e
    }
}

private fun uploadWallpaperCollection(adb: Dadb, files: List<File>, minutes: Int, order: String): String {
    require(files.isNotEmpty()) { "Сначала выбери изображения для ротации" }
    require(files.size <= 100) { "В коллекции не может быть больше 100 файлов" }
    require(order in setOf("sequential", "shuffle")) { "Неверный порядок обоев" }
    val packageName = "com.gathin.tvhome"
    require(shellText(adb, "pm path $packageName").contains("package:")) {
        "Clean Your TV Launcher не установлен."
    }
    val config = readCurrentLauncherConfig(adb)
    val originalConfig = JSONObject(config.toString())
    val allowed = Regex("wallpaper-[0-9]{3}\\.(jpg|jpeg|png|webp)")
    files.forEach { file ->
        require(file.isFile && file.length() in 64..(10 * 1024 * 1024).toLong() && allowed.matches(file.name)) {
            "Недопустимый файл обоев: ${file.name}"
        }
    }
    require(files.map { it.name }.toSet().size == files.size) { "В коллекции повторяются имена файлов" }
    val directory = "/sdcard/Android/data/$packageName/files"
    val destination = "$directory/wallpapers"
    val staging = "$directory/wallpapers.restore"
    val previous = "$directory/wallpapers.previous"
    require(!shellText(adb, "if [ -e $previous ]; then echo present; else echo absent; fi").trim().equals("present")) {
        "На телевизоре осталась резервная папка предыдущего восстановления ($previous). Она сохранена; сначала проверь её."
    }
    shellText(adb, "rm -rf $staging && mkdir -p $staging || exit 1")
    val remoteFiles = files.map { file -> file to "/data/local/tmp/cyt-${file.name}" }
    var previousMoved = false
    var newCollectionActive = false
    try {
        remoteFiles.forEach { (file, remote) ->
            when (val result = adb.push(file, remote)) {
                is dadb.SyncResult.Success -> Unit
                is dadb.SyncResult.Failure -> throw Exception("Не удалось передать ${file.name}: $result")
            }
            val target = "$staging/${file.name}"
            val size = file.length()
            shellText(adb, "cp $remote $target && test \"\$(wc -c < $target)\" -eq $size || exit 1")
        }
        shellText(adb, "test \"\$(find $staging -type f | wc -l)\" -eq ${files.size} || exit 1")
        val hadPrevious = shellText(adb, "if [ -d $destination ]; then echo yes; else echo no; fi").trim() == "yes"
        if (hadPrevious) {
            shellText(adb, "mv $destination $previous || exit 1")
            previousMoved = true
        }
        try {
            shellText(adb, "mv $staging $destination || exit 1")
            newCollectionActive = true
            // Verify the active directory after the move, not only the staging copy.
            // This is a read-only check; never retry the collection mutation itself.
            val verifyCommand = buildString {
                append("test \"\$(find $destination -type f | wc -l)\" -eq ${files.size}")
                files.forEach { file ->
                    append(" && test \"\$(wc -c < $destination/${file.name})\" -eq ${file.length()}")
                }
                append(" && echo verified")
            }
            require(readOnlyShellText(adb, verifyCommand).trim() == "verified") {
                "Телевизор не подтвердил состав и размеры восстановленной коллекции обоев. Прежняя коллекция будет возвращена."
            }
            config.put("wallpaper_rotation_minutes", minutes.coerceIn(0, 1440))
                .put("wallpaper_order", order)
                .put("wallpaper", true)
            val restart = writeLauncherConfig(adb, config)
            var cleanupNote = ""
            if (previousMoved) {
                try {
                    shellText(adb, "rm -rf $previous")
                    previousMoved = false
                } catch (_: Exception) {
                    cleanupNote = " Прежняя копия сохранена в $previous; проверь её перед следующей загрузкой."
                }
            }
            return "Загружено обоев: ${files.size}. Ротация: ${if (minutes <= 0) "выключена" else "каждые $minutes мин."}, порядок: ${if (order == "shuffle") "случайный" else "по порядку"}. $restart$cleanupNote"
        } catch (e: Exception) {
            val rollbackErrors = mutableListOf<String>()
            try {
                if (newCollectionActive) shellText(adb, "rm -rf $destination")
                if (previousMoved) shellText(adb, "mv $previous $destination || exit 1")
            } catch (rollback: Exception) {
                rollbackErrors += "Не удалось вернуть прежнюю коллекцию обоев: ${errorText(rollback)}. Резервная папка: $previous"
            }
            try {
                writeLauncherConfig(adb, originalConfig)
            } catch (rollback: Exception) {
                rollbackErrors += "Не удалось восстановить прежнюю конфигурацию Launcher: ${errorText(rollback)}"
            }
            if (rollbackErrors.isNotEmpty()) {
                throw Exception("Загрузка коллекции завершилась ошибкой: ${errorText(e)}. Откат неполный: ${rollbackErrors.joinToString(" ")}", e)
            }
            throw e
        }
    } finally {
        remoteFiles.forEach { (_, remote) -> try { shellText(adb, "rm -f $remote") } catch (_: Exception) { } }
        try { shellText(adb, "rm -rf $staging") } catch (_: Exception) { }
    }
}
private fun clearWallpaperCollectionOnTv(adb: Dadb): String {
    val packageName = "com.gathin.tvhome"
    require(shellText(adb, "pm path $packageName").contains("package:")) {
        "Clean Your TV Launcher не установлен."
    }
    val directory = "/sdcard/Android/data/$packageName/files"
    try {
        shellText(adb, "content delete --uri content://$packageName.theme/wallpapers")
    } catch (_: Exception) {
        shellText(adb, "rm -rf $directory/wallpapers 2>/dev/null; mkdir -p $directory/wallpapers")
    }
    val config = readCurrentLauncherConfig(adb)
        .put("wallpaper_rotation_minutes", 0)
    val restart = writeLauncherConfig(adb, config)
    return "Коллекция ротации удалена с телевизора, автоматическая смена выключена. Копии на телефоне сохранены — их можно загрузить повторно. $restart"
}

private fun applyWallpaperRotationSettings(adb: Dadb, minutes: Int, order: String): String {
    require(order in setOf("sequential", "shuffle")) { "Неверный порядок обоев" }
    val config = readCurrentLauncherConfig(adb)
        .put("wallpaper_rotation_minutes", minutes.coerceIn(0, 1440))
        .put("wallpaper_order", order)
    if (minutes > 0) config.put("wallpaper", true)
    val restart = writeLauncherConfig(adb, config)
    return "Ротация обоев: ${if (minutes <= 0) "выключена" else "каждые $minutes мин."}. $restart"
}

private fun <T> retryTvReadOnly(action: () -> T): T =
    TvAutomationEngine.retryReadOnlyCommand(
        maxAttempts = 2,
        retryDelayMillis = 350L,
        wait = { delay ->
            try {
                Thread.sleep(delay)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            }
        },
        shouldRetry = { error ->
            val message = error.message.orEmpty().lowercase()
            error is java.io.IOException ||
                error is java.net.SocketException ||
                error is java.net.SocketTimeoutException ||
                error is java.io.EOFException ||
                message.contains("пустой ответ команды чтения") ||
                message.contains("не удалось надёжно прочитать размер и свободное место")
        },
        action = action
    )

private fun readOnlyShellText(adb: Dadb, command: String): String =
    retryTvReadOnly {
        shellText(adb, command).also { output ->
            require(output.isNotBlank()) { "Пустой ответ команды чтения: $command" }
        }
    }

private fun readTvDiagnostics(adb: Dadb): String {
    fun safe(command: String): String = try {
        readOnlyShellText(adb, command)
    } catch (_: Exception) { "Недоступно" }

    val memory = safe("cat /proc/meminfo | head -n 3")
    val storage = safe("df -h /data")
    val uptime = safe("cat /proc/uptime")
    val battery = safe("dumpsys battery | grep -E 'level|temperature|status'")
    val appStorage = safe("du -sh /data/app")
    val userStorage = safe("du -sh /data/user/0")

    return buildString {
        appendLine("ОПЕРАТИВНАЯ ПАМЯТЬ")
        appendLine(memory)
        appendLine()
        appendLine("ХРАНИЛИЩЕ /DATA")
        appendLine(storage)
        appendLine("Папка установленных приложений: ${appStorage}")
        appendLine("Пользовательские данные приложений: ${userStorage}")
        appendLine()
        appendLine("БАТАРЕЯ (если доступна)")
        appendLine(battery)
        appendLine()
        appendLine("ВРЕМЯ РАБОТЫ")
        appendLine(uptime.substringBefore(" ").plus(" секунд"))
    }
}


private fun readDataStorageSnapshot(adb: Dadb): TvAutomationEngine.DataStorageSnapshot =
    retryTvReadOnly {
        // -P prevents wrapped df rows on narrow Android shells. Fall back to
        // the plain toybox form when this build does not support POSIX output mode.
        val output = shellText(adb, "df -kP /data 2>/dev/null || df -k /data")
        TvAutomationEngine.parseDataStorageSnapshot(output)
            ?: throw Exception(
                "Ответ df не распознан для /data: " +
                    output.replace(Regex("""[\r\n]+"""), " ").take(400)
            )
    }

private fun trimTvApplicationCaches(adb: Dadb): String {
    val before = readDataStorageSnapshot(adb)
    require(before.usedPercent >= 90) {
        "Очистка кэша не требуется: занято только ${before.usedPercent}% хранилища."
    }
    val commandOutput = shellText(adb, "pm trim-caches 512M")
    require(!commandOutput.contains("unknown command", true) &&
        !commandOutput.contains("error:", true) &&
        !commandOutput.contains("exception", true)
    ) { "Android не подтвердил выполнение безопасной очистки кэша: ${commandOutput.take(300)}" }
    val after = readDataStorageSnapshot(adb)
    val freedBytes = (after.availableBytes - before.availableBytes).coerceAtLeast(0L)
    val freedMb = freedBytes / (1024L * 1024L)
    return if (freedBytes > 0L) {
        "Системная очистка кэша завершена. Освобождено примерно $freedMb МБ. Занято /data: ${before.usedPercent}% → ${after.usedPercent}%."
    } else {
        "Команда очистки кэша выполнена, но свободное место не увеличилось. Занято /data: ${after.usedPercent}%."
    }
}

private fun readTvIdentity(adb: Dadb): String {
    fun prop(name: String) = try { readOnlyShellText(adb, "getprop $name").trim() } catch (_: Exception) { "неизвестно" }
    val manufacturer = prop("ro.product.manufacturer")
    val model = prop("ro.product.model")
    val device = prop("ro.product.device")
    val fingerprint = prop("ro.build.fingerprint")
    require(listOf(manufacturer, model, device, fingerprint).none { it == "неизвестно" }) {
        "Не удалось надёжно определить телевизор. Точка не создана, чтобы не привязать её к неизвестному устройству."
    }
    return listOf(manufacturer, model, device, fingerprint).joinToString("|")
}

private fun shellSingleQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"

private data class PortableRestorePoint(
    val fingerprint: String,
    val userDisabled: Set<String>,
    val managedUsers: Set<String>,
    val managedSystems: Set<String>,
    val autoStartComponents: Set<String>
)

private fun buildRestorePointBackupJson(
    fingerprint: String,
    userDisabled: Set<String>,
    managedUsers: Set<String>,
    managedSystems: Set<String>,
    autoStartComponents: Set<String>
): String {
    val identity = fingerprint.split("|")
    require(identity.size == 4 && identity.none { it.isBlank() || it == "неизвестно" }) {
        "В точке нет полной идентификации телевизора"
    }
    val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    val componentPattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+")
    require(userDisabled.size <= 5000 && managedUsers.size <= 5000 && managedSystems.size <= 5000 && autoStartComponents.size <= 5000) {
        "Слишком много записей в точке восстановления"
    }
    require((userDisabled + managedUsers + managedSystems).all { packagePattern.matches(it) }) {
        "В точке есть некорректное имя пакета"
    }
    require(managedSystems.none { isProtectedSystemPackage(it) }) {
        "Точка содержит защищённый системный пакет"
    }
    require(autoStartComponents.all { componentPattern.matches(it) }) {
        "В точке есть некорректный компонент автозапуска"
    }
    return JSONObject()
        .put("format", "tv-apk-installer-restore-point")
        .put("schemaVersion", 2)
        .put("exportedAt", System.currentTimeMillis())
        .put("deviceFingerprint", fingerprint)
        .put("userDisabledPackages", JSONArray(userDisabled.sorted()))
        .put("managedUserPackages", JSONArray(managedUsers.sorted()))
        .put("managedSystemPackages", JSONArray(managedSystems.sorted()))
        .put("autoStartComponents", JSONArray(autoStartComponents.sorted()))
        .toString(2)
}

private fun readBoundedUtf8(input: java.io.InputStream, maxBytes: Int): String {
    require(maxBytes > 0) { "Некорректный лимит чтения" }
    val output = ByteArrayOutputStream()
    input.use { stream ->
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            require(output.size() + count <= maxBytes) { "Файл превышает допустимый размер ${maxBytes / 1024} КБ" }
            output.write(buffer, 0, count)
        }
    }
    return output.toByteArray().toString(Charsets.UTF_8)
}

private fun parseRestorePointBackup(jsonText: String): PortableRestorePoint {
    require(jsonText.length <= 2_000_000) { "Файл точки восстановления слишком большой" }
    val root = JSONObject(jsonText)
    require(root.optString("format") == "tv-apk-installer-restore-point") {
        "Это не файл точки восстановления TV APK Installer"
    }
    require(root.optInt("schemaVersion") == 2) { "Неподдерживаемая версия точки восстановления" }
    val fingerprint = root.optString("deviceFingerprint")
    val identity = fingerprint.split("|")
    require(identity.size == 4 && identity.none { it.isBlank() || it == "неизвестно" }) {
        "В файле отсутствует полная идентификация телевизора"
    }
    fun readSet(key: String): Set<String> {
        val array = root.getJSONArray(key)
        require(array.length() <= 5000) { "Слишком много записей в разделе $key" }
        return (0 until array.length()).map { array.getString(it) }.toSet()
    }
    val userDisabled = readSet("userDisabledPackages")
    val managedUsers = readSet("managedUserPackages")
    val managedSystems = readSet("managedSystemPackages")
    val autoStart = readSet("autoStartComponents")
    val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    val componentPattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+")
    require((userDisabled + managedUsers + managedSystems).all { packagePattern.matches(it) }) {
        "Файл содержит некорректное имя пакета"
    }
    require(managedSystems.none { isProtectedSystemPackage(it) }) {
        "Файл содержит защищённый системный пакет"
    }
    require(autoStart.all { componentPattern.matches(it) }) {
        "Файл содержит некорректный компонент автозапуска"
    }
    return PortableRestorePoint(fingerprint, userDisabled, managedUsers, managedSystems, autoStart)
}


private data class PortableRestoreBundle(val point: PortableRestorePoint, val restoreScript: String)

private fun sha256Hex(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun buildPortableRestorePowerShell(
    fingerprint: String,
    managedUsers: Set<String>,
    snapshotUsers: Set<String>,
    managedSystems: Set<String>,
    snapshotSystems: Set<String>,
    managedAutoStart: Set<String>,
    snapshotAutoStart: Set<String>
): String {
    val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    val componentPattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+")
    val users = managedUsers + snapshotUsers
    val systems = managedSystems + snapshotSystems
    val components = managedAutoStart + snapshotAutoStart
    require(users.all { packagePattern.matches(it) } && systems.all { packagePattern.matches(it) && !isProtectedSystemPackage(it) }) {
        "В ZIP есть некорректный или защищённый пакет"
    }
    require(components.all { componentPattern.matches(it) }) { "В ZIP есть некорректный компонент" }
    val identity = fingerprint.split("|")
    require(identity.size == 4 && identity.none { it.isBlank() || it == "неизвестно" }) { "Нет полной идентификации телевизора" }
    return buildString {
        appendLine("# TV APK Installer portable restore bundle")
        appendLine("\$ErrorActionPreference = 'Stop'")
        appendLine("if (-not (Get-Command adb -ErrorAction SilentlyContinue)) { throw 'Android platform-tools (adb) не найдены.' }")
        appendLine("adb get-state | Out-Null")
        appendLine("if (\$LASTEXITCODE -ne 0) { throw 'Телевизор не подключён или не авторизован в ADB.' }")
        appendLine("\$actual = @((adb shell getprop ro.product.manufacturer).Trim(), (adb shell getprop ro.product.model).Trim(), (adb shell getprop ro.product.device).Trim(), (adb shell getprop ro.build.fingerprint).Trim()) -join '|'")
        appendLine("\$expected = '" + fingerprint + "'")
        appendLine("if (\$actual -cne \$expected) { throw 'Модель или прошивка не совпадает с точкой. Ничего не изменено.' }")
        appendLine("\$pmHelp = adb shell pm help 2>&1 | Out-String")
        appendLine("if (\$LASTEXITCODE -ne 0 -or \$pmHelp -notmatch '(?m)\\bdisable-user\\b') { throw 'Этот телевизор не подтвердил поддержку изменения состояния пакетов. Ничего не изменено.' }")
        appendLine("adb shell pm list packages -d | Out-Null")
        appendLine("if (\$LASTEXITCODE -ne 0) { throw 'Не удалось проверить список отключённых пакетов. Ничего не изменено.' }")
        TvAutomationEngine.portableRestoreConfirmationGuard("powershell").forEach(::appendLine)
        appendLine("\$failed = 0")
        appendLine("function Set-TvState([string]\$Target, [bool]\$Disabled) {")
        appendLine("  if (\$Disabled) { adb shell pm disable-user --user 0 \$Target | Out-Null } else { adb shell pm enable --user 0 \$Target | Out-Null }")
        appendLine("  if (\$LASTEXITCODE -ne 0) { Write-Warning ('Не удалось изменить: ' + \$Target); \$script:failed++ }")
        appendLine("}")
        users.sorted().forEach { pkg -> appendLine("Set-TvState '" + pkg + "' " + if (pkg in snapshotUsers) "\$true" else "\$false") }
        systems.sorted().forEach { pkg -> appendLine("Set-TvState '" + pkg + "' " + if (pkg in snapshotSystems) "\$true" else "\$false") }
        components.sorted().forEach { component -> appendLine("Set-TvState '" + component + "' " + if (component in snapshotAutoStart) "\$true" else "\$false") }
        appendLine("if (\$failed -ne 0) { throw ('Восстановление выполнено частично. Ошибок: ' + \$failed) }")
        appendLine("Write-Host 'Сценарий завершён. Проверь состояние телевизора.'")
    }
}

private fun buildPortableRestoreBundleZip(
    restorePointJson: String,
    restoreSh: String,
    restorePs1: String
): ByteArray {
    val point = parseRestorePointBackup(restorePointJson)
    val entries = linkedMapOf(
        "restore-point.json" to restorePointJson.toByteArray(Charsets.UTF_8),
        "restore.sh" to restoreSh.toByteArray(Charsets.UTF_8),
        "restore.ps1" to restorePs1.toByteArray(Charsets.UTF_8),
        "README.txt" to ("TV APK Installer — переносимая точка восстановления\n\n" +
            "Содержимое: restore-point.json — снимок состояния; restore.sh — сценарий Bash; " +
            "restore.ps1 — сценарий PowerShell.\n" +
            "Перед запуском сценария установи Android platform-tools, подключи телевизор по ADB " +
            "и подтверди авторизацию. Скрипты сверяют производителя, модель, устройство и fingerprint прошивки.\n" +
            "Импорт ZIP в приложение только загружает точку; команды из архива автоматически не запускаются.\n").toByteArray(Charsets.UTF_8)
    )
    val manifest = JSONObject()
        .put("format", "tv-apk-installer-restore-bundle")
        .put("schemaVersion", 1)
        .put("createdAt", System.currentTimeMillis())
        .put("deviceFingerprint", point.fingerprint)
        .put("entries", JSONArray().also { array ->
            entries.forEach { (name, content) ->
                array.put(JSONObject().put("name", name).put("size", content.size).put("sha256", sha256Hex(content)))
            }
        }).toString(2).toByteArray(Charsets.UTF_8)
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        (linkedMapOf("manifest.json" to manifest) + entries).forEach { (name, content) ->
            zip.putNextEntry(ZipEntry(name).apply { time = 0L })
            zip.write(content)
            zip.closeEntry()
        }
    }
    return output.toByteArray().also { require(it.size <= 8 * 1024 * 1024) { "ZIP точки восстановления слишком большой" } }
}

private fun parsePortableRestoreBundleZip(bytes: ByteArray): PortableRestoreBundle {
    require(bytes.size in 1..(8 * 1024 * 1024)) { "Размер ZIP недопустим" }
    val files = linkedMapOf<String, ByteArray>()
    var total = 0
    ZipInputStream(bytes.inputStream()).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            require(!entry.isDirectory) { "Папки в ZIP не поддерживаются" }
            require(entry.name in setOf("manifest.json", "restore-point.json", "restore.sh", "restore.ps1", "README.txt")) {
                "В ZIP найден неизвестный файл: " + entry.name.take(80)
            }
            require(entry.name !in files) { "Повторяющийся файл в ZIP: " + entry.name }
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = zip.read(buffer)
                if (count < 0) break
                total += count
                require(total <= 8 * 1024 * 1024) { "Распакованный ZIP слишком большой" }
                out.write(buffer, 0, count)
            }
            files[entry.name] = out.toByteArray()
            zip.closeEntry()
        }
    }
    val manifestBytes = files["manifest.json"] ?: throw Exception("В ZIP отсутствует manifest.json")
    val manifest = JSONObject(manifestBytes.toString(Charsets.UTF_8))
    require(manifest.optString("format") == "tv-apk-installer-restore-bundle" && manifest.optInt("schemaVersion") == 1) {
        "Неподдерживаемый формат ZIP-архива"
    }
    val listed = linkedMapOf<String, Pair<Int, String>>()
    val array = manifest.getJSONArray("entries")
    for (i in 0 until array.length()) {
        val item = array.getJSONObject(i)
        val name = item.getString("name")
        require(name in setOf("restore-point.json", "restore.sh", "restore.ps1", "README.txt") && name !in listed) {
            "Некорректная запись в манифесте"
        }
        listed[name] = item.getInt("size") to item.getString("sha256")
    }
    require(listed.keys == setOf("restore-point.json", "restore.sh", "restore.ps1", "README.txt")) {
        "Манифест неполный или содержит неизвестные записи"
    }
    require(files.keys == listed.keys + "manifest.json") { "Состав ZIP не совпадает с манифестом" }
    listed.forEach { (name, expected) ->
        val content = files[name] ?: throw Exception("В ZIP отсутствует " + name)
        require(content.size == expected.first && sha256Hex(content) == expected.second) {
            "Проверка целостности " + name + " не пройдена"
        }
    }
    val point = parseRestorePointBackup(files.getValue("restore-point.json").toString(Charsets.UTF_8))
    require(manifest.optString("deviceFingerprint") == point.fingerprint) { "Отпечаток в манифесте не совпадает с точкой" }
    return PortableRestoreBundle(point, files.getValue("restore.sh").toString(Charsets.UTF_8))
}

private fun buildPortableRestoreScript(
    fingerprint: String,
    managedUsers: Set<String>,
    snapshotUsers: Set<String>,
    managedSystems: Set<String>,
    snapshotSystems: Set<String>,
    managedAutoStart: Set<String>,
    snapshotAutoStart: Set<String>
): String {
    val identity = fingerprint.split("|")
    require(identity.size == 4 && identity.none { it.isBlank() || it == "неизвестно" }) {
        "В точке нет полной идентификации телевизора"
    }
    val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    val componentPattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+")
    val userUniverse = managedUsers + snapshotUsers
    val systemUniverse = managedSystems + snapshotSystems
    val autoUniverse = managedAutoStart + snapshotAutoStart
    require(userUniverse.all { packagePattern.matches(it) }) { "В списке пользовательских пакетов есть некорректное имя" }
    require(systemUniverse.all { packagePattern.matches(it) && !isProtectedSystemPackage(it) }) {
        "В списке системных пакетов есть защищённый или некорректный пакет"
    }
    require(autoUniverse.all { componentPattern.matches(it) }) { "В списке автозапуска есть некорректный компонент" }
    require(userUniverse.isNotEmpty() || systemUniverse.isNotEmpty() || autoUniverse.isNotEmpty()) {
        "В точке нет изменений TV APK Installer для экспорта"
    }

    return buildString {
        appendLine("#!/usr/bin/env bash")
        appendLine("# TV APK Installer portable restore script")
        appendLine("# Restores only package/component states tracked by TV APK Installer.")
        appendLine("# Requires Android platform-tools (adb), an authorized TV and Bash.")
        appendLine("set -uo pipefail")
        appendLine()
        appendLine("command -v adb >/dev/null 2>&1 || { echo 'adb не найден: установи Android platform-tools.' >&2; exit 2; }")
        appendLine("adb get-state >/dev/null 2>&1 || { echo 'Телевизор не подключён или не авторизован в ADB.' >&2; exit 2; }")
        appendLine("actual_identity=$(printf '%s|%s|%s|%s' \\")
        appendLine("  \"$(adb shell getprop ro.product.manufacturer | tr -d '\\r')\" \\")
        appendLine("  \"$(adb shell getprop ro.product.model | tr -d '\\r')\" \\")
        appendLine("  \"$(adb shell getprop ro.product.device | tr -d '\\r')\" \\")
        appendLine("  \"$(adb shell getprop ro.build.fingerprint | tr -d '\\r')\")")
        appendLine("expected_identity=${shellSingleQuote(fingerprint)}")
        appendLine("if [[ \$actual_identity != \$expected_identity ]]; then")
        appendLine("  echo 'ОШИБКА: модель или прошивка не совпадает с точкой восстановления. Ничего не изменено.' >&2")
        appendLine("  exit 3")
        appendLine("fi")
        appendLine()
        appendLine("pm_help=\$(adb shell pm help 2>&1) || { echo 'Не удалось проверить Package Manager. Ничего не изменено.' >&2; exit 4; }")
        appendLine("if ! grep -Eq '(^|[[:space:]])disable-user([[:space:]]|$)' <<< \"\$pm_help\"; then")
        appendLine("  echo 'Телевизор не подтвердил поддержку изменения состояния пакетов. Ничего не изменено.' >&2")
        appendLine("  exit 4")
        appendLine("fi")
        appendLine("adb shell pm list packages -d >/dev/null 2>&1 || { echo 'Не удалось проверить список отключённых пакетов. Ничего не изменено.' >&2; exit 4; }")
        TvAutomationEngine.portableRestoreConfirmationGuard("bash").forEach(::appendLine)
        appendLine()
        appendLine("failed=0")
        appendLine("restore_state() {")
        appendLine("  local target=\$1 state=\$2")
        appendLine("  if [[ \$state == disabled ]]; then")
        appendLine("    adb shell pm disable-user --user 0 \"\$target\" >/dev/null || { echo \"Не удалось отключить: \$target\" >&2; failed=1; }")
        appendLine("  else")
        appendLine("    adb shell pm enable --user 0 \"\$target\" >/dev/null || { echo \"Не удалось включить: \$target\" >&2; failed=1; }")
        appendLine("  fi")
        appendLine("}")
        appendLine()
        appendLine("# Пользовательские приложения")
        userUniverse.sorted().forEach { pkg ->
            appendLine("restore_state ${shellSingleQuote(pkg)} ${if (pkg in snapshotUsers) "disabled" else "enabled"}")
        }
        appendLine()
        appendLine("# Системные пакеты, отключённые самим приложением")
        systemUniverse.sorted().forEach { pkg ->
            appendLine("restore_state ${shellSingleQuote(pkg)} ${if (pkg in snapshotSystems) "disabled" else "enabled"}")
        }
        appendLine()
        appendLine("# Компоненты автозапуска")
        autoUniverse.sorted().forEach { component ->
            appendLine("restore_state ${shellSingleQuote(component)} ${if (component in snapshotAutoStart) "disabled" else "enabled"}")
        }
        appendLine()
        appendLine("if [[ \$failed -ne 0 ]]; then")
        appendLine("  echo 'Восстановление выполнено частично. Повтори скрипт после проверки ошибок.' >&2")
        appendLine("  exit 1")
        appendLine("fi")
        appendLine("echo 'Готово: сохранённое состояние пакетов и автозапуска восстановлено.'")
    }
}

private fun readTvDetails(adb: Dadb): String {
    fun prop(name: String) = try { readOnlyShellText(adb, "getprop $name").ifBlank { "неизвестно" } } catch (_: Exception) { "неизвестно" }
    fun safe(command: String) = try { readOnlyShellText(adb, command).ifBlank { "неизвестно" } } catch (_: Exception) { "недоступно" }
    return buildString {
        appendLine("Производитель: ${prop("ro.product.manufacturer")}")
        appendLine("Бренд: ${prop("ro.product.brand")}")
        appendLine("Модель: ${prop("ro.product.model")}")
        appendLine("Устройство: ${prop("ro.product.device")}")
        // OEMs often keep the real TV identity in vendor/odm properties while
        // the generic system product reports only "Smart TV" or "Android TV".
        listOf("vendor", "odm", "product", "system").forEach { partition ->
            appendLine("Доп. производитель: ${prop("ro.product.${partition}.manufacturer")}")
            appendLine("Доп. бренд: ${prop("ro.product.${partition}.brand")}")
            appendLine("Доп. модель: ${prop("ro.product.${partition}.model")}")
            appendLine("Доп. устройство: ${prop("ro.product.${partition}.device")}")
        }
        appendLine("Android: ${prop("ro.build.version.release")} (SDK ${prop("ro.build.version.sdk")})")
        appendLine("Тип: ${prop("ro.build.characteristics")}")
        appendLine("Сборка: ${prop("ro.build.display.id")}")
        appendLine("Патч безопасности: ${prop("ro.build.version.security_patch")}")
        appendLine("Разрешение: ${safe("wm size")}")
        appendLine("Плотность: ${safe("wm density")}")
        appendLine("Сеть: ${safe("ip route | head -n 2")}")
        appendLine("Отпечаток: ${prop("ro.build.fingerprint")}")
    }.trim()
}


private fun buildSupportReport(tvDetails: String, diagnostics: String): String {
    val safeDeviceLines = tvDetails.lineSequence().filter { line ->
        val key = line.substringBefore(":").trim()
        key in setOf("Производитель", "Модель", "Устройство", "Android", "Тип", "Сборка", "Патч безопасности", "Разрешение", "Плотность")
    }.toList()
    return buildString {
        appendLine("TV APK Installer $APP_VERSION — отчёт диагностики")
        appendLine("Отчёт подготовлен локально на телефоне. IP-адреса, сетевые маршруты, серийные номера и отпечатки прошивки не включаются.")
        appendLine()
        appendLine("УСТРОЙСТВО")
        if (safeDeviceLines.isEmpty()) appendLine("Данные ТВ ещё не считаны.")
        else safeDeviceLines.forEach(::appendLine)
        appendLine()
        appendLine("ДИАГНОСТИКА")
        appendLine(diagnostics.ifBlank { "Диагностика ещё не запускалась." })
    }.trim()
}

private fun readTvPlatformSignals(adb: Dadb): TvPlatformSignals {
    fun prop(name: String): String = runCatching {
        readOnlyShellText(adb, "getprop $name").trim()
    }.getOrDefault("")
    // Some OEM firmware leaves generic values in the system partition and
    // publishes the real identity only through vendor/odm/product properties.
    fun identityProperty(key: String, preferFireModel: Boolean = false): String {
        val values = (listOf("ro.product.$key") +
            listOf("vendor", "odm", "product", "system").map { "ro.product.$it.$key" })
            .map(::prop)
            .filter { it.isNotBlank() && !it.equals("unknown", true) }
            .distinct()
        if (preferFireModel) {
            values.firstOrNull { it.startsWith("AFT", true) }?.let { return it }
        }
        val generic = setOf("generic", "smart tv", "android tv", "tv", "unknown")
        return values.firstOrNull { it.lowercase(java.util.Locale.ROOT) !in generic }
            ?: values.firstOrNull().orEmpty()
    }
    val packages = readAllPackages(adb).toSet()
    val features = runCatching {
        readOnlyShellText(adb, "pm list features").lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("feature:") }
            .map { it.removePrefix("feature:").trim() }
            .filter { it.isNotBlank() }
            .toSet()
    }.getOrDefault(emptySet())
    return TvPlatformSignals(
        manufacturer = identityProperty("manufacturer"),
        brand = identityProperty("brand"),
        model = identityProperty("model", preferFireModel = true),
        buildCharacteristics = prop("ro.build.characteristics"),
        installedPackages = packages,
        systemFeatures = features
    )
}

private fun readPackageDisableCapability(adb: Dadb): Boolean {
    val help = try { readOnlyShellText(adb, "pm help") } catch (_: Exception) { return false }
    val commandAdvertised = Regex("""(?m)^.*\bdisable-user\b.*$""").containsMatchIn(help)
    if (!commandAdvertised) return false
    return try {
        readDisabledPackages(adb)
        true
    } catch (_: Exception) {
        false
    }
}

private fun readTvCompatibilityReport(adb: Dadb): String {
    val signals = readTvPlatformSignals(adb)
    val platform = TvPlatformClassifier.classify(signals)
    val manufacturer = signals.manufacturer
    val brand = signals.brand
    val hasGoogleTvHome = "com.google.android.apps.tv.launcherx" in signals.installedPackages
    val isTcl = brand.equals("tcl", true) || manufacturer.equals("tcl", true)
    val isTclChina = (isTcl || brand.equals("ffalcon", true) || manufacturer.equals("ffalcon", true)) &&
        "com.google.android.gms" !in signals.installedPackages
    fun probe(label: String, command: String, success: (String) -> Boolean): String {
        val output = try { readOnlyShellText(adb, command).trim() } catch (_: Exception) { "" }
        return "$label: " + if (output.isNotBlank() && success(output)) "доступно" else "не подтверждено"
    }
    val sdk = try { readOnlyShellText(adb, "getprop ro.build.version.sdk").trim().toIntOrNull() } catch (_: Exception) { null }
    val packageDisable = readPackageDisableCapability(adb)
    return buildString {
        appendLine("ПРОВЕРКА СОВМЕСТИМОСТИ")
        appendLine("Версия Android SDK: ${sdk?.toString() ?: "не определена"}")
        appendLine("Платформа: " + when {
            isTclChina -> "TCL/FFalcon China без Google Mobile Services — автоматическая передача Home заблокирована"
            platform == TvPlatformKind.FIRE_TV -> "Amazon Fire OS — вне целевой платформы Android TV / Google TV"
            platform == TvPlatformKind.GOOGLE_TV -> "Google TV — распознана"
            platform == TvPlatformKind.ANDROID_TV -> "Android TV — распознана"
            else -> "Android TV / Google TV не подтверждена — автоматические действия заблокированы"
        })
        if (isTcl && hasGoogleTvHome) {
            appendLine("Пульт TCL Google TV: кнопки Settings, Netflix и YouTube могут быть привязаны к штатному Google TV Home. Проверь их работу перед переключением.")
        } else if (hasGoogleTvHome) {
            appendLine("Пульт Google TV: кнопка Settings может открывать панель штатного Home и перестать работать после его замены.")
        }
        appendLine(probe("Package Manager", "pm list packages", { it.contains("package:") }))
        appendLine("Отключение пакетов с проверкой результата: " + if (packageDisable) "поддерживается" else "не подтверждено — пакетная очистка заблокирована")
        appendLine(probe("Команды cmd package", "cmd package help", { it.isNotBlank() && !it.contains("not found", true) }))
        appendLine(probe("Системные настройки", "settings get secure android_id", { it.isNotBlank() }))
        appendLine(probe("Сведения о питании", "dumpsys power", { it.contains("power", true) }))
        appendLine()
        append("Проверка платформы и команд предварительная. Каждая операция дополнительно проверяется на телевизоре; неподтверждённое отключение не будет считаться успешным.")
    }
}

private fun sendTvKey(adb: Dadb, keyCode: Int): String {
    require(keyCode in 0..300) { "Недопустимый код клавиши" }
    return shellText(adb, "input keyevent $keyCode")
}

private fun openTvAppInfo(adb: Dadb, packageName: String): String {
    require(packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "Некорректное имя пакета" }
    return shellText(adb, "am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:$packageName")
}

private data class RecoveryApkEntry(
    val file: File,
    val folder: String,
    val packageName: String,
    val versionCode: Long,
    val signerSha256: String,
    val sizeBytes: Long,
    val sha256: String
)

internal fun preserveRecoveryApks(
    sourceDir: File,
    recoveryDir: File,
    backupFiles: List<File>
): Boolean {
    if (backupFiles.isEmpty() || recoveryDir.exists()) return false
    val sourceRoot = runCatching { sourceDir.canonicalFile }.getOrNull() ?: return false
    val fingerprints = backupFiles.map { source ->
        val canonical = runCatching { source.canonicalFile }.getOrNull() ?: return false
        if (canonical.parentFile != sourceRoot || !canonical.isFile ||
            canonical.extension.equals("apk", true).not() ||
            canonical.length() !in 1..(64L * 1024L * 1024L)
        ) return false
        val digest = runCatching {
            MessageDigest.getInstance("SHA-256").digest(canonical.readBytes())
                .joinToString("") { "%02x".format(it) }
        }.getOrNull() ?: return false
        Triple(canonical.name, canonical.length(), digest)
    }
    val moved = sourceDir.renameTo(recoveryDir)
    if (!moved) {
        val copied = runCatching {
            sourceDir.copyRecursively(recoveryDir, overwrite = false)
            true
        }.getOrDefault(false)
        if (!copied) return false
    }
    val targetRoot = runCatching { recoveryDir.canonicalFile }.getOrNull()
    val verified = targetRoot != null && fingerprints.all { (name, expectedSize, expectedDigest) ->
        val target = File(targetRoot, name)
        target.parentFile == targetRoot && target.isFile &&
            target.length() == expectedSize &&
            runCatching {
                MessageDigest.getInstance("SHA-256").digest(target.readBytes())
                    .joinToString("") { "%02x".format(it) }
            }.getOrNull()?.equals(expectedDigest, true) == true
    }
    if (!verified) {
        if (moved) {
            // Do not strand an unverified moved directory outside the caller's retained rollback path.
            recoveryDir.renameTo(sourceDir)
        } else {
            // A failed copy is disposable because the verified source directory remains intact.
            recoveryDir.deleteRecursively()
        }
    }
    return verified
}

private const val CLEAN_YOUR_TV_RECOVERY_SIGNER =
    "576418154bec6505bfc709ccaa6ae85b6e09d98eb89f4a25147ca1b4b0505132"

private fun expectedRecoverySigner(
    entry: RecoveryApkEntry,
    catalog: CleanYourTvTrust.VerifiedCatalog?
): String? {
    if (entry.folder.startsWith("cleanyourtv-recovery-")) {
        return if (entry.packageName == "com.gathin.tvhome" ||
            entry.packageName == "tv.cleanyour.curtain"
        ) CLEAN_YOUR_TV_RECOVERY_SIGNER else null
    }
    if (!entry.folder.startsWith("catalog-recovery-") || catalog == null ||
        catalog.expiresAtMillis <= System.currentTimeMillis()
    ) return null
    val module = catalog.modules.singleOrNull { it.packageName == entry.packageName } ?: return null
    if (module.type != "app" || module.tier !in setOf("verified", "community")) return null
    return module.versions.singleOrNull { it.versionCode == entry.versionCode && !it.revoked }?.signerSha256
}

private fun restoreRecoveryApk(
    context: Context,
    adb: Dadb,
    entry: RecoveryApkEntry,
    catalog: CleanYourTvTrust.VerifiedCatalog?
): String {
    val root = context.filesDir.canonicalFile
    val file = entry.file.canonicalFile
    val folder = file.parentFile
    require(folder != null && folder.parentFile == root &&
        folder.name == entry.folder &&
        folder.name.matches(Regex("(?:catalog|cleanyourtv)-recovery-\\d+")) &&
        file.isFile && file.extension.equals("apk", true) &&
        file.length() in 1..(200L * 1024L * 1024L)
    ) { "Путь или размер аварийной копии не прошёл проверку" }

    require(file.length() == entry.sizeBytes && recoveryFileSha256(file).equals(entry.sha256, true)) {
        "SHA-256 аварийного APK не совпадает с результатом сканирования. Восстановление заблокировано."
    }

    val info = context.packageManager.getPackageArchiveInfo(
        file.absolutePath,
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    ) ?: throw Exception("APK повреждён или не читается")
    require(info.packageName == entry.packageName) { "Имя пакета изменилось после сканирования" }
    @Suppress("DEPRECATION")
    val signatures = if (Build.VERSION.SDK_INT >= 28) {
        info.signingInfo?.apkContentsSigners?.toList().orEmpty()
    } else info.signatures?.toList().orEmpty()
    require(signatures.size == 1) { "У APK должен быть ровно один сертификат подписанта" }
    val signer = MessageDigest.getInstance("SHA-256").digest(signatures.single().toByteArray())
        .joinToString("") { "%02x".format(it) }
    @Suppress("DEPRECATION")
    val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    require(versionCode == entry.versionCode && signer.equals(entry.signerSha256, true)) {
        "Сведения APK изменились после сканирования"
    }

    val expected = expectedRecoverySigner(entry, catalog)
        ?: throw Exception("Издатель этой копии не подтверждён действующим доверенным каталогом или закреплённой подписью Clean Your TV")
    require(signer.equals(expected, true)) {
        "Сертификат APK не совпадает с доверенным сертификатом издателя. Установка запрещена."
    }

    val remote = shellText(adb, "pm path " + entry.packageName)
        .lineSequence().map { it.removePrefix("package:").trim() }
        .filter { it.startsWith("/") && !it.contains("..") }.distinct().toList()
    require(remote.size <= 1) { "Установленный пакет состоит из split APK; безопасный аварийный откат невозможен." }
    val args = if (remote.isEmpty()) emptyArray() else arrayOf("-r", "-d")
    when (val result = adb.install(file, *args)) {
        is InstallResult.Success -> Unit
        is InstallResult.Failure -> throw Exception("ADB отклонил восстановление: " + result.reason)
    }
    val installedPath = shellText(adb, "pm path " + entry.packageName)
    require(installedPath.contains("package:")) { "После восстановления пакет не найден на телевизоре" }
    val details = shellText(adb, "dumpsys package " + entry.packageName)
    val installedCode = Regex("versionCode=(\\d+)").find(details)?.groupValues?.get(1)?.toLongOrNull()
    require(installedCode == entry.versionCode) {
        "После восстановления ожидался versionCode " + entry.versionCode + ", получен " + installedCode
    }
    val installedSigner = remoteInstalledApkSignerSha256(context, adb, entry.packageName)
    require(installedSigner.equals(expected, true)) {
        "Подпись установленного пакета после восстановления не совпадает с доверенным сертификатом"
    }
    return "Восстановлена доверенная копия " + entry.packageName +
        ", versionCode " + entry.versionCode + ". APK оставлен в аварийном архиве."
}

private fun installedSignerSha256(context: Context, packageName: String): String {
    require(packageName.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+"))) {
        "Некорректное имя установленного пакета"
    }
    @Suppress("DEPRECATION")
    val info = if (Build.VERSION.SDK_INT >= 33) {
        context.packageManager.getPackageInfo(
            packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        )
    } else {
        context.packageManager.getPackageInfo(
            packageName,
            if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        )
    }
    @Suppress("DEPRECATION")
    val signatures = if (Build.VERSION.SDK_INT >= 28) {
        info.signingInfo?.apkContentsSigners?.toList().orEmpty()
    } else {
        info.signatures?.toList().orEmpty()
    }
    require(signatures.size == 1) {
        "У установленного пакета должен быть ровно один сертификат подписанта"
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(signatures.single().toByteArray())
        .joinToString("") { "%02x".format(it) }
}

private fun recoveryFileSha256(file: File): String {
    require(file.isFile && file.length() in 1..(200L * 1024L * 1024L)) {
        "Размер аварийного APK не прошёл проверку"
    }
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= 200L * 1024L * 1024L) { "APK превышает лимит хеширования" }
            digest.update(buffer, 0, count)
        }
    }
    require(total == file.length()) { "Размер APK изменился во время проверки" }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun verifyRecoveryFileUnchanged(entry: RecoveryApkEntry, file: File = entry.file): Boolean {
    return runCatching {
        val canonical = file.canonicalFile
        canonical == entry.file.canonicalFile &&
            canonical.isFile &&
            canonical.length() == entry.sizeBytes &&
            recoveryFileSha256(canonical).equals(entry.sha256, true)
    }.getOrDefault(false)
}

private fun listRecoveryApks(context: Context): List<RecoveryApkEntry> {
    val root = context.filesDir.canonicalFile
    val dirs = root.listFiles()?.filter { dir ->
        dir.isDirectory &&
            dir.name.matches(Regex("(?:catalog|cleanyourtv)-recovery-\\d+")) &&
            runCatching { dir.canonicalFile.parentFile == root }.getOrDefault(false)
    }?.sortedByDescending { it.lastModified() }?.take(50).orEmpty()
    var totalHashedBytes = 0L
    val scanBudgetBytes = 512L * 1024L * 1024L
    val entries = mutableListOf<RecoveryApkEntry>()
    for (dir in dirs) {
        val files = dir.listFiles()?.filter { it.isFile && it.extension.equals("apk", true) &&
            it.length() in 1..(200L * 1024L * 1024L) &&
            runCatching { it.canonicalFile.parentFile == dir.canonicalFile }.getOrDefault(false)
        }?.sortedByDescending { it.lastModified() }?.take(10).orEmpty()
        for (apk in files) {
            val size = apk.length()
            if (entries.size >= 100 || totalHashedBytes + size > scanBudgetBytes) break
            val entry = runCatching {
                val pm = context.packageManager
                val info = pm.getPackageArchiveInfo(
                    apk.absolutePath,
                    if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
                ) ?: return@runCatching null
                @Suppress("DEPRECATION")
                val signatures = if (Build.VERSION.SDK_INT >= 28) {
                    info.signingInfo?.apkContentsSigners?.toList().orEmpty()
                } else info.signatures?.toList().orEmpty()
                require(signatures.size == 1) { "APK должен иметь ровно одну подпись" }
                val signerDigest = MessageDigest.getInstance("SHA-256").digest(signatures.single().toByteArray())
                    .joinToString("") { "%02x".format(it) }
                @Suppress("DEPRECATION")
                val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
                val fileDigest = recoveryFileSha256(apk)
                RecoveryApkEntry(apk, dir.name, info.packageName, code, signerDigest, size, fileDigest)
            }.getOrNull()
            if (entry != null) {
                entries += entry
                totalHashedBytes += size
            }
        }
        if (entries.size >= 100 || totalHashedBytes >= scanBudgetBytes) break
    }
    return entries
}

private fun recoveryCleanupCandidates(
    entries: List<RecoveryApkEntry>,
    catalog: CleanYourTvTrust.VerifiedCatalog?,
    nowMillis: Long = System.currentTimeMillis()
): List<RecoveryApkEntry> {
    val cutoff = nowMillis - 30L * 24L * 60L * 60L * 1000L
    return entries
        .filter { entry ->
            val expected = expectedRecoverySigner(entry, catalog)
            expected != null && expected.equals(entry.signerSha256, true) &&
                entry.file.isFile && entry.file.lastModified() < cutoff
        }
        .groupBy { it.packageName }
        .values
        .flatMap { packageEntries ->
            val trusted = packageEntries.sortedByDescending { it.file.lastModified() }
            trusted.drop(1).filter { it.file.lastModified() < cutoff }
        }
}

private fun listUndoBackups(context: Context): List<File> {
    val dir = File(context.filesDir, "backups")
    return dir.listFiles()?.filter { file ->
        file.isFile && file.length() > 0L &&
            file.name.matches(Regex("undo-[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+-\\d+\\.zip"))
    }?.sortedByDescending { it.lastModified() } ?: emptyList()
}

private fun undoBackupPackage(file: File): String =
    file.name.removePrefix("undo-").substringBeforeLast("-")

private fun undoBackupDate(file: File): String {
    val timestamp = file.name.removeSuffix(".zip").substringAfterLast("-").toLongOrNull()
        ?: file.lastModified()
    return java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
        .format(java.util.Date(timestamp))
}

private fun readPackageUninstallCapability(adb: Dadb): Boolean {
    val help = try { readOnlyShellText(adb, "pm help") } catch (_: Exception) { return false }
    val commandAdvertised = Regex("""(?m)^.*\buninstall\b.*$""").containsMatchIn(help)
    if (!commandAdvertised) return false
    return try {
        readAllPackages(adb)
        true
    } catch (_: Exception) {
        false
    }
}

private fun uninstallUserApp(adb: Dadb, packageName: String, context: Context): String {
    require(readPackageUninstallCapability(adb)) {
        "Package Manager не подтвердил поддержку удаления пакетов. Удаление отменено без изменений."
    }
    require(packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "Некорректное имя пакета" }
    require(packageName in readUserPackages(adb)) { "Разрешено удалять только пользовательские приложения" }

    // Preserve every split APK before uninstall. If backup cannot be completed,
    // abort deletion so the user is not left without a reinstall source.
    val backupDir = File(context.filesDir, "backups")
    if (!backupDir.exists() && !backupDir.mkdirs()) {
        throw Exception("Не удалось создать папку резервных копий. Удаление отменено.")
    }
    val tempDir = File(context.cacheDir, "undo-" + packageName.replace('.', '_') + "-" + System.currentTimeMillis())
    if (!tempDir.mkdirs()) throw Exception("Не удалось создать временную папку. Удаление отменено.")
    val archive = File(backupDir, "undo-" + packageName + "-" + System.currentTimeMillis() + ".zip")
    try {
        val remotePaths = shellText(adb, "pm path $packageName").lineSequence()
            .map { it.removePrefix("package:").trim() }
            .filter { it.startsWith("/") && !it.contains("..") }
            .distinct()
            .toList()
        require(remotePaths.isNotEmpty() && remotePaths.size <= 32) {
            "Не удалось получить полный список APK приложения. Удаление отменено."
        }
        val localFiles = remotePaths.mapIndexed { index, remote ->
            val file = File(tempDir, "split-" + index + ".apk")
            when (val result = adb.pull(file, remote)) {
                is dadb.SyncResult.Success -> Unit
                is dadb.SyncResult.Failure -> throw Exception("Не удалось сохранить APK: " + result)
            }
            require(file.isFile && file.length() in 1..(256L * 1024L * 1024L)) {
                "Резервная копия APK неполная или слишком большая. Удаление отменено."
            }
            file
        }
        require(localFiles.sumOf { it.length() } <= 512L * 1024L * 1024L) {
            "Размер резервной копии превышает 512 МБ. Удаление отменено."
        }
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry("applications.txt"))
            zip.write(packageName.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            localFiles.forEachIndexed { index, file ->
                val entryName = if (index == 0) "base.apk" else "split-" + index + ".apk"
                zip.putNextEntry(ZipEntry("apks/" + packageName + "/" + entryName))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        require(archive.isFile && archive.length() > 0L) {
            "Не удалось проверить резервную копию. Удаление отменено."
        }
        val result = shellText(adb, "pm uninstall --user 0 $packageName")
        require(result.contains("Success", ignoreCase = true) && packageName !in readUserPackages(adb)) {
            "Android не подтвердил удаление. Резервная копия сохранена: " + archive.name + ". Ответ: " + result
        }
        return "Приложение удалено: " + packageName + ". Резервная копия APK сохранена: " + archive.name
    } catch (e: Exception) {
        if (archive.exists() && archive.length() == 0L) archive.delete()
        throw e
    } finally {
        tempDir.deleteRecursively()
    }
}

private fun readAllPackages(adb: Dadb): List<String> =
    readOnlyShellText(adb, "pm list packages").lineSequence()
        .map { it.removePrefix("package:").trim() }
        .filter { it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) }
        .distinct().sorted().toList()

private fun readUserPackages(adb: Dadb): List<String> =
    readOnlyShellText(adb, "pm list packages -3").lineSequence()
        .map { it.removePrefix("package:").trim() }
        .filter { it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) }
        .distinct().sorted().toList()
private fun changePackageState(adb: Dadb, packageName: String, enabled: Boolean): String {
    require(packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "Некорректное имя пакета" }
    return shellText(adb, if (enabled) "pm enable --user 0 $packageName" else "pm disable-user --user 0 $packageName")
}

private fun launchTvApp(adb: Dadb, packageName: String): String {
    require(packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "Некорректное имя пакета" }
    return shellText(adb, "monkey -p $packageName -c android.intent.category.LAUNCHER 1")
}

private const val CLEAN_TV_LAUNCHER_PACKAGE = "com.gathin.tvhome"

private const val CLEAN_TV_HOME_KEY_SERVICE =
    "com.gathin.tvhome/com.gathin.tvhome.HomeKeyService"

/**
 * Adds the launcher's HomeKeyService to Android's enabled accessibility services
 * without replacing any service already enabled by the TV owner.
 */
private fun enableCleanYourTvHomeKeyService(adb: Dadb): String {
    val packagePath = shellText(adb, "pm path $CLEAN_TV_LAUNCHER_PACKAGE")
    require(packagePath.lineSequence().any { it.trim().startsWith("package:") }) {
        "Clean Your TV Launcher не установлен; HomeKeyService не включена."
    }
    val packageDetails = readOnlyShellText(adb, "dumpsys package $CLEAN_TV_LAUNCHER_PACKAGE")
    require(packageDetails.contains("HomeKeyService")) {
        "Установленная версия Clean Your TV Launcher не объявляет HomeKeyService. Обнови модуль."
    }

    val currentRaw = shellText(adb, "settings get secure enabled_accessibility_services")
    val current = currentRaw.split(':')
        .map { it.trim() }
        .filter { it.isNotBlank() && it != "null" }
    fun isHomeKeyService(component: String): Boolean =
        component == CLEAN_TV_HOME_KEY_SERVICE ||
            component == "com.gathin.tvhome/.HomeKeyService"

    val merged = if (current.any(::isHomeKeyService)) current else current + CLEAN_TV_HOME_KEY_SERVICE
    if (merged != current) {
        val value = merged.joinToString(":")
        val quotedValue = "'" + value.replace("'", "'\\''") + "'"
        shellText(adb, "settings put secure enabled_accessibility_services $quotedValue")
    }

    val confirmed = shellText(adb, "settings get secure enabled_accessibility_services")
        .split(':').map { it.trim() }.any(::isHomeKeyService)
    require(confirmed) {
        "Android не подтвердил добавление HomeKeyService. Остальные службы не изменялись."
    }

    val accessibilityEnabled = shellText(adb, "settings get secure accessibility_enabled")
    require(accessibilityEnabled == "1") {
        "HomeKeyService добавлена без удаления других служб, но общий переключатель специальных возможностей выключен. Включи специальные возможности на ТВ."
    }
    return "HomeKeyService включена; существующие службы специальных возможностей сохранены."
}

private const val HOME_WATCHDOG_DIR = "/data/local/tmp/cleanyourtv"
private const val HOME_WATCHDOG_SECONDS = 120

private data class HomeWatchdog(val token: String) {
    val tokenFile: String get() = HOME_WATCHDOG_DIR + "/home-ok-" + token
    val processPattern: String get() = "[c]leanyourtv-rollback-" + token
}

private fun armHomeWatchdog(
    adb: Dadb,
    stockPackage: String,
    stockComponent: String,
    enableStockPackageOnRollback: Boolean = true
): HomeWatchdog {
    if (enableStockPackageOnRollback) {
        require(readPackageDisableCapability(adb)) {
            "Package Manager не подтвердил поддержку изменения состояния пакетов. Защитный откат не может быть безопасно настроен."
        }
    }
    require(stockPackage.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")))
    require(stockComponent.startsWith("$stockPackage/") &&
        stockComponent.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+")))
    val token = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
    val watchdog = HomeWatchdog(token)
    val restorePackageCommand = if (enableStockPackageOnRollback) {
        "pm enable --user 0 " + stockPackage + "; "
    } else ""
    val body = "sleep " + HOME_WATCHDOG_SECONDS + " & wait; [ -f " + watchdog.tokenFile + " ] && exit 0; " +
        restorePackageCommand +
        "cmd package set-home-activity --user 0 " + stockComponent + "; " +
        "am start -W -a android.intent.action.MAIN -c android.intent.category.HOME"
    val logFile = HOME_WATCHDOG_DIR + "/watchdog-" + token + ".log"
    val processName = "cleanyourtv-rollback-" + token
    val variantA = "nohup setsid sh -c '" + body + "' " + processName + " >" + logFile + " 2>&1 &"
    val variantB = "( sh -c '" + body + "' " + processName + " >" + logFile + " 2>&1 & )"

    shellText(adb, "mkdir -p " + HOME_WATCHDOG_DIR + " && rm -f " + watchdog.tokenFile)
    fun alive(): Boolean = runCatching {
        shellText(adb, "pgrep -f '" + watchdog.processPattern + "'").isNotBlank()
    }.getOrDefault(false)
    fun stopStray() {
        runCatching { shellText(adb, "pkill -f '" + watchdog.processPattern + "'") }
    }

    runCatching { shellText(adb, variantA) }
    if (alive()) return watchdog
    stopStray()
    runCatching { shellText(adb, variantB) }
    if (alive()) return watchdog

    stopStray()
    throw Exception(
        "Не удалось запустить и проверить аварийный таймер Home. Штатный Launcher не отключён; переключение отменено."
    )
}

private fun confirmHomeWatchdog(adb: Dadb, watchdog: HomeWatchdog) {
    shellText(adb, "touch " + watchdog.tokenFile + " && test -f " + watchdog.tokenFile)
    // The token file is authoritative: even if pkill is unavailable, the sleeping
    // watchdog exits without changing Home when its timer expires.
    runCatching { shellText(adb, "pkill -f '" + watchdog.processPattern + "'") }
}

private const val CLEAN_TV_LAUNCHER_COMPONENT = "com.gathin.tvhome/.MainActivity"
private val KNOWN_STOCK_HOME_PACKAGES = setOf(
    "com.google.android.tvlauncher",
    "com.google.android.apps.tv.launcherx",
    "com.google.android.leanbacklauncher",
    "com.mitv.tvhome"
)

// Android may return either package/.Activity or package/package.Activity.
private fun sameHomeComponent(first: String, second: String): Boolean {
    fun canonical(component: String): String {
        val pkg = component.substringBefore("/")
        val activity = component.substringAfter("/", "")
        return "$pkg/" + if (activity.startsWith(".")) pkg + activity else activity
    }
    return canonical(first) == canonical(second)
}

private fun resolveHomeComponent(adb: Dadb, packageFilter: String? = null): String? {
    val base = "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME"
    val output = try {
        shellText(adb, if (packageFilter == null) base else "$base $packageFilter")
    } catch (_: Exception) {
        return null
    }
    return output.lineSequence().map { it.trim() }.lastOrNull {
        it.matches(Regex("[A-Za-z_][A-Za-z0-9_.]*/[A-Za-z0-9_.$]+"))
    }
}

private fun isFireOsDevice(adb: Dadb): Boolean {
    fun prop(name: String): String = try { readOnlyShellText(adb, "getprop $name").trim() } catch (_: Exception) { "" }
    val manufacturer = prop("ro.product.manufacturer")
    val brand = prop("ro.product.brand")
    val model = prop("ro.product.model")
    if (manufacturer.equals("Amazon", true) || brand.equals("Amazon", true) ||
        model.startsWith("AFT", true)) return true
    return try {
        val packages = readOnlyShellText(adb, "pm list packages")
        packages.lineSequence().any {
            it.trim() == "package:com.amazon.tv.launcher" ||
                it.trim() == "package:com.amazon.firehomestarter"
        }
    } catch (_: Exception) { false } ||
        resolveHomeComponent(adb)?.substringBefore("/") in setOf(
            "com.amazon.tv.launcher", "com.amazon.firehomestarter"
        )
}

private fun isTclChinaDevice(adb: Dadb): Boolean {
    fun prop(name: String): String = try { readOnlyShellText(adb, "getprop $name").trim() } catch (_: Exception) { "" }
    val brand = prop("ro.product.brand")
    val manufacturer = prop("ro.product.manufacturer")
    val tclFamily = setOf("tcl", "ffalcon").any {
        it.equals(brand, true) || it.equals(manufacturer, true)
    }
    if (!tclFamily) return false
    // Upstream distinguishes TCL_CN firmware by the absence of Google Mobile Services.
    // If Package Manager cannot be queried, do not guess that this is a China firmware.
    return try {
        readOnlyShellText(adb, "pm list packages").lineSequence()
            .none { it.trim() == "package:com.google.android.gms" }
    } catch (_: Exception) { false }
}

private fun isSberSaluteTv(adb: Dadb): Boolean {
    fun prop(name: String): String = runCatching {
        readOnlyShellText(adb, "getprop $name").trim()
    }.getOrDefault("")
    return prop("ro.product.manufacturer").equals("SaluteTV", true) &&
        prop("ro.product.brand").equals("SaluteTV", true) &&
        prop("ro.product.model") == "SaluteTV" &&
        prop("ro.product.device") == "at30a6" &&
        prop("ro.build.version.sdk") == "33" &&
        prop("ro.build.fingerprint").startsWith("SaluteTV/SaluteTV/at30a6:13/")
}

private fun resolveLauncherComponent(adb: Dadb, packageName: String): String? {
    val command = "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $packageName"
    val output = runCatching { shellText(adb, command) }.getOrNull() ?: return null
    return output.lineSequence().map { it.trim() }.lastOrNull {
        it.startsWith("$packageName/") &&
            it.matches(Regex("[A-Za-z_][A-Za-z0-9_.]*/[A-Za-z0-9_.$]+"))
    }
}

private fun isLeran32Sn4500(adb: Dadb): Boolean {
    fun prop(name: String): String = runCatching {
        readOnlyShellText(adb, "getprop $name").trim()
    }.getOrDefault("")
    val manufacturer = prop("ro.product.manufacturer")
    val brand = prop("ro.product.brand")
    val model = prop("ro.product.model")
    val device = prop("ro.product.device")
    val sdk = prop("ro.build.version.sdk")
    val fingerprint = prop("ro.build.fingerprint")
    return manufacturer.equals("LERAN", true) &&
        brand.equals("LERAN", true) &&
        model == "32SN4500" &&
        device == "32SN4500.PT320AT02-5" &&
        sdk == "30" &&
        fingerprint.startsWith("LERAN/32SN4500.PT320AT02-5/32SN4500.PT320AT02-5:11/")
}

// Haier MatrixTV EE (omonia / HR9676EU) has SetupWraith's RecoveryActivity
// registered as a HOME contender. Disabling LauncherX lets SetupWraith take
// over, so this exact hardware path must keep the stock launcher enabled.
private fun isHaierMatrixTvEe(adb: Dadb): Boolean {
    fun prop(name: String): String = runCatching {
        readOnlyShellText(adb, "getprop $name").trim()
    }.getOrDefault("")
    return prop("ro.product.manufacturer").equals("Haier", true) &&
        prop("ro.product.brand").equals("Haier", true) &&
        prop("ro.product.device").equals("omonia", true) &&
        prop("ro.build.version.sdk") == "34" &&
        prop("ro.build.fingerprint").startsWith("Haier/HR9676EU/omonia:14/")
}

private fun handOverToCleanYourTvLauncher(context: Context, adb: Dadb): String {
    require(!isFireOsDevice(adb)) {
        "Обнаружена Fire OS. Система Amazon защищает собственный домашний экран и игнорирует стандартную передачу Home. Автоматическое переключение заблокировано; штатный Launcher не будет отключён."
    }
    require(!isTclChinaDevice(adb)) {
        "Обнаружена китайская прошивка TCL/FFalcon без Google Mobile Services. По правилам Clean Your TV такая система не поддерживает безопасную передачу Home. Штатный экран оставлен без изменений."
    }
    val currentHome = resolveHomeComponent(adb)
        ?: throw Exception("Не удалось определить текущий домашний экран. Ничего не изменено.")
    val currentPackage = currentHome.substringBefore("/")
    if (currentPackage == CLEAN_TV_LAUNCHER_PACKAGE) {
        val homeKeySetup = enableCleanYourTvHomeKeyService(adb)
        // Apply profile key mappings last: service activation and HOME handover may
        // rewrite Accessibility state, so the gear-key handler is restored afterwards.
        val finalKeySetup = applyFinalProfileRemoteKeyMappings(context, adb)
        val storeResult = if (isSberSaluteTv(adb)) {
            runCatching { ensureSberAppStoreShortcut(context, adb) }
                .getOrElse { "Не удалось автоматически добавить магазин Sber: ${errorText(it)}" }
        } else ""
        return listOf("Clean Your TV Launcher уже назначен домашним экраном.", homeKeySetup, finalKeySetup, storeResult)
            .filter { it.isNotBlank() }.joinToString(" ")
    }
    val tclManufacturer = runCatching { readOnlyShellText(adb, "getprop ro.product.manufacturer").trim() }.getOrDefault("")
    val tclBrand = runCatching { readOnlyShellText(adb, "getprop ro.product.brand").trim() }.getOrDefault("")
    val tclDevice = runCatching { readOnlyShellText(adb, "getprop ro.product.device").trim() }.getOrDefault("")
    val tclProduct = runCatching { readOnlyShellText(adb, "getprop ro.product.name").trim() }.getOrDefault("")
    val isTclG10 = (tclManufacturer.equals("TCL", true) || tclBrand.equals("TCL", true)) &&
        (tclDevice.equals("G10", true) || tclProduct.startsWith("G10_4K", true))
    // These narrowly-scoped paths keep the stock HOME package enabled.
    // Haier MatrixTV EE must retain LauncherX because SetupWraith otherwise
    // claims HOME through RecoveryActivity after LauncherX is disabled.
    val keepStockLauncherEnabled =
        (currentPackage == "com.yandex.tv.home" && isLeran32Sn4500(adb)) ||
            (currentPackage == "com.google.android.apps.tv.launcherx" && isHaierMatrixTvEe(adb))
    val verifiedSberStockHome =
        currentPackage == "ru.sberdevices.starlauncher" && isSberSaluteTv(adb)
    require(currentPackage in KNOWN_STOCK_HOME_PACKAGES || keepStockLauncherEnabled || verifiedSberStockHome) {
        "Текущий Home — $currentHome. Автоматическое переключение для этого пакета не проверено. Штатный экран оставлен без изменений."
    }
    val stockComponent = resolveHomeComponent(adb, currentPackage)
        ?: throw Exception("Не удалось получить компонент штатного Home $currentPackage. Штатный экран оставлен без изменений.")
    require(stockComponent.startsWith("$currentPackage/")) {
        "Телевизор вернул неожиданный компонент для штатного Home: $stockComponent. Переключение отменено."
    }

    // Activate the launcher's key handler before recording or changing the HOME assignment.
    // This preserves the stock HOME path if the TV cannot enable the accessibility service.
    val homeKeySetup = enableCleanYourTvHomeKeyService(adb)
    // G10 previously used a separate logcat bridge. Prepare the shared TCL helpers
    // before HOME handover so the stock launcher is never disabled before both bind.
    if (isTclG10) {
        applyFinalProfileRemoteKeyMappings(context, adb)
        val accessibility = readOnlyShellText(adb, "dumpsys accessibility")
        require(accessibility.contains("HomeKeyService") && accessibility.contains("InputKeyService")) {
            "Обнаружен TCL G10. Штатный Launcher пока не отключён: Android не подтвердил привязку " +
                "HomeKeyService и InputKeyService. Штатный экран оставлен без изменений."
        }
    }

    // Save recovery data and the exact TV identity before the first state-changing command.
    // A saved Home component must never be replayed against a different television.
    val handoverDeviceIdentity = readTvIdentity(adb)
    val recoveryRecordSaved = prefs(context).edit()
        .putString("launcher_handover_device_identity", handoverDeviceIdentity)
        .putString("launcher_handover_stock_package", currentPackage)
        .putString("launcher_handover_stock_component", stockComponent)
        .putBoolean("launcher_handover_keep_stock_enabled", keepStockLauncherEnabled)
        .putBoolean("launcher_handover_active", false)
        .commit()
    check(recoveryRecordSaved) {
        "Не удалось надёжно сохранить запись восстановления Home. Переключение отменено; штатный Launcher не изменён."
    }

    // A failed launch happens before any TV state is changed. Clear the
    // provisional recovery record so the UI cannot offer a misleading rollback.
    val start = try {
        shellText(adb, "am start -W -n $CLEAN_TV_LAUNCHER_COMPONENT")
    } catch (launchError: Exception) {
        prefs(context).edit()
            .remove("launcher_handover_stock_package")
            .remove("launcher_handover_stock_component")
            .remove("launcher_handover_device_identity")
            .remove("launcher_handover_keep_stock_enabled")
            .remove("launcher_handover_active")
            .apply()
        throw Exception("Не удалось запустить Clean Your TV Launcher. Штатный экран не изменён: ${errorText(launchError)}", launchError)
    }
    if (!start.contains("Status: ok", ignoreCase = true) || start.contains("Error:", ignoreCase = true)) {
        prefs(context).edit()
            .remove("launcher_handover_stock_package")
            .remove("launcher_handover_stock_component")
            .remove("launcher_handover_device_identity")
            .remove("launcher_handover_keep_stock_enabled")
            .remove("launcher_handover_active")
            .apply()
        throw Exception("Новый Launcher не прошёл проверку запуска. Штатный экран не отключался. Ответ: $start")
    }

    val homeWatchdog = try {
        armHomeWatchdog(
            adb,
            currentPackage,
            stockComponent,
            enableStockPackageOnRollback = !keepStockLauncherEnabled
        )
    } catch (watchdogError: Exception) {
        prefs(context).edit()
            .remove("launcher_handover_stock_package")
            .remove("launcher_handover_stock_component")
            .remove("launcher_handover_device_identity")
            .remove("launcher_handover_keep_stock_enabled")
            .remove("launcher_handover_active")
            .apply()
        throw watchdogError
    }
    try {
        // Set the preferred HOME while the stock launcher is still enabled.
        // Some Google TV firmware (including TCL tcl9618) routes HOME to the
        // setup wizard's RecoveryActivity as soon as the stock launcher is disabled.
        // Verifying the preference first means we never disable the only confirmed HOME.
        shellText(adb, "cmd package set-home-activity --user 0 $CLEAN_TV_LAUNCHER_COMPONENT")
        val preferredHome = resolveHomeComponent(adb)
        require(preferredHome?.startsWith("$CLEAN_TV_LAUNCHER_PACKAGE/") == true) {
            "Android не подтвердил Clean Your TV Launcher до отключения штатного Home (получено: ${preferredHome ?: "нет ответа"}). Штатный Launcher не отключён."
        }

        if (!keepStockLauncherEnabled) {
            changePackageStateVerified(adb, currentPackage, false)
        }
        val after = resolveHomeComponent(adb)
        require(after?.startsWith("$CLEAN_TV_LAUNCHER_PACKAGE/") == true) {
            "После отключения штатного Home Android выбрал другой экран (получено: ${after ?: "нет ответа"})."
        }
        // Persist the recoverable state BEFORE cancelling the TV-side dead-man timer.
        // If the phone disappears between these operations, the timer restores stock Home
        // while the local recovery record remains available for the next connection.
        val activeRecordSaved = prefs(context).edit()
            .putBoolean("launcher_handover_active", true)
            .commit()
        check(activeRecordSaved) {
            "Не удалось сохранить состояние передачи Home. Аварийный таймер остаётся активен и восстановит штатный Launcher."
        }
        confirmHomeWatchdog(adb, homeWatchdog)
        val sberStoreResult = if (verifiedSberStockHome) {
            runCatching { ensureSberAppStoreShortcut(context, adb) }
                .getOrElse { "Магазин Sber не добавлен автоматически: ${errorText(it)}" }
        } else ""
        // This is deliberately the last device-configuration operation: preserve
        // the TV-key mapping and restore the Settings panel only after all helpers
        // and HOME handover have completed.
        val finalKeySetup = applyFinalProfileRemoteKeyMappings(context, adb)
        return if (keepStockLauncherEnabled) {
            val reason = if (isHaierMatrixTvEe(adb)) {
                "Google LauncherX оставлен включённым, чтобы SetupWraith не перехватил HOME."
            } else {
                "Yandex Home оставлен установленным и включённым."
            }
            "Clean Your TV Launcher назначен главным экраном. $reason $finalKeySetup Возврат доступен через кнопку аварийного восстановления."
        } else {
            listOf(
                "Clean Your TV Launcher назначен главным экраном. Штатный пакет $currentPackage сохранён в записи отката.",
                homeKeySetup,
                finalKeySetup,
                sberStoreResult
            ).filter { it.isNotBlank() }.joinToString(" ")
        }
    } catch (handoverError: Exception) {
        val rollbackResult = try {
            if (!keepStockLauncherEnabled) {
                changePackageStateVerified(adb, currentPackage, true)
            }
            shellText(adb, "cmd package set-home-activity --user 0 $stockComponent")
            val restored = resolveHomeComponent(adb)
            require(restored?.startsWith("$currentPackage/") == true) {
                "Android вернул неожиданный Home: ${restored ?: "нет ответа"}"
            }
            confirmHomeWatchdog(adb, homeWatchdog)
            prefs(context).edit()
                .remove("launcher_handover_stock_package")
                .remove("launcher_handover_stock_component")
                .remove("launcher_handover_device_identity")
                .remove("launcher_handover_keep_stock_enabled")
                .remove("launcher_handover_active")
                .apply()
            "Штатный Home восстановлен автоматически."
        } catch (rollbackError: Exception) {
            "Автоматический откат не подтверждён: ${errorText(rollbackError)}. Запись восстановления сохранена — повтори откат после подключения к телевизору."
        }
        throw Exception("${errorText(handoverError)}\n$rollbackResult", handoverError)
    }
}

private fun restoreStockHomeAfterHandover(context: Context, adb: Dadb): String {
    val store = prefs(context)
    val stockPackage = store.getString("launcher_handover_stock_package", null)
        ?: throw Exception("Нет сохранённой записи переключения Home.")
    val stockComponent = store.getString("launcher_handover_stock_component", null)
        ?: throw Exception("В записи отката отсутствует компонент штатного Home.")
    val savedIdentity = store.getString("launcher_handover_device_identity", null)
    val currentIdentity = readTvIdentity(adb)
    if (savedIdentity != null) {
        require(savedIdentity == currentIdentity) {
            "Запись переключения Home создана для другого телевизора или прошивки. Подключение проверено, откат остановлен."
        }
    } else {
        // A legacy handover has no device identity. The current Home name alone cannot
        // prove that this is the same TV, so never replay its saved component automatically.
        throw IllegalStateException(
            "Старая запись переключения Home не содержит отпечаток телевизора. " +
                "Автоматический откат заблокирован, чтобы не изменить другой ТВ. " +
                "Выбери штатный домашний экран вручную в настройках Android."
        )
    }
    val keepStockLauncherEnabled = store.getBoolean("launcher_handover_keep_stock_enabled", false)
    val validKnownStock = stockPackage in KNOWN_STOCK_HOME_PACKAGES && !keepStockLauncherEnabled
    val validLeranStock = stockPackage == "com.yandex.tv.home" &&
        keepStockLauncherEnabled && isLeran32Sn4500(adb)
    val validHaierStock = stockPackage == "com.google.android.apps.tv.launcherx" &&
        keepStockLauncherEnabled && isHaierMatrixTvEe(adb)
    val validSberStock = stockPackage == "ru.sberdevices.starlauncher" &&
        !keepStockLauncherEnabled && isSberSaluteTv(adb)
    require((validKnownStock || validLeranStock || validHaierStock || validSberStock) &&
        stockComponent.startsWith("$stockPackage/")) {
        "Запись отката не прошла проверку безопасности. Ничего не изменено."
    }
    require(shellText(adb, "pm path $stockPackage").contains("package:")) {
        "Штатный Launcher $stockPackage больше не установлен. Установи его средствами производителя или выбери другой Home."
    }
    if (!keepStockLauncherEnabled) {
        // Re-enable the stock launcher before asking Package Manager to restore HOME.
        changePackageStateVerified(adb, stockPackage, true)
    }
    val homeCandidates = shellText(
        adb,
        "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME -p $stockPackage"
    )
    require(homeCandidates.lineSequence().any { it.trim() == stockComponent }) {
        "Штатный лаунчер включён, но его HOME activity ещё недоступна: $stockComponent. " +
            "Запись отката сохранена — повтори восстановление."
    }
    shellText(adb, "cmd package set-home-activity --user 0 $stockComponent")
    val restored = resolveHomeComponent(adb)
    require(restored != null && sameHomeComponent(restored, stockComponent)) {
        "Не удалось подтвердить возврат штатного Home. Получено: ${restored ?: "нет ответа"}. Запись отката сохранена."
    }
    store.edit()
        .remove("launcher_handover_stock_package")
        .remove("launcher_handover_stock_component")
        .remove("launcher_handover_device_identity")
        .remove("launcher_handover_keep_stock_enabled")
        .remove("launcher_handover_active")
        .apply()
    return "Штатный домашний экран восстановлен: $restored. Clean Your TV Launcher не удалялся."
}


private data class AutoStartReceiver(val component: String, val packageName: String)

private fun findAutoStartReceivers(adb: Dadb): List<AutoStartReceiver> {
    val userPackages = readUserPackages(adb).toSet()
    val actions = listOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.LOCKED_BOOT_COMPLETED")
    val found = linkedMapOf<String, AutoStartReceiver>()
    actions.forEach { action ->
        val output = shellText(adb, "cmd package query-receivers --brief --components -a $action")
        output.lineSequence().forEach { line ->
            val component = Regex("([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+)")
                .find(line)?.groupValues?.get(1) ?: return@forEach
            val packageName = component.substringBefore("/")
            if (packageName in userPackages) found[component] = AutoStartReceiver(component, packageName)
        }
    }
    return found.values.sortedBy { it.component }
}

private fun setAutoStartReceiverEnabled(adb: Dadb, component: String, enabled: Boolean): String {
    require(readPackageDisableCapability(adb)) {
        "Package Manager не подтвердил поддержку изменения состояния компонентов. Операция заблокирована без изменений на ТВ."
    }
    require(component.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+"))) {
        "Некорректный компонент автозапуска"
    }
    val command = if (enabled) "pm enable --user 0 $component" else "pm disable-user --user 0 $component"
    return shellText(adb, command)
}

private fun readDisabledUserPackages(adb: Dadb): Set<String> =
    retryTvReadOnly {
        PackageListParser.parse(shellText(adb, "pm list packages -3 -d"))
    }

private fun readDisabledPackages(adb: Dadb): Set<String> =
    retryTvReadOnly {
        PackageListParser.parse(shellText(adb, "pm list packages -d"))
    }

/**
 * Executes a package state change and verifies the resulting state against Package Manager.
 * A successful shell exit alone is not treated as proof that Android applied the change.
 */
private fun changePackageStateVerified(adb: Dadb, packageName: String, enabled: Boolean): String {
    require(readPackageDisableCapability(adb)) {
        "Package Manager не подтвердил поддержку изменения состояния пакетов. Операция заблокирована без изменений на ТВ."
    }
    val result = changePackageState(adb, packageName, enabled)
    val disabled = packageName in readDisabledPackages(adb)
    val expected = if (enabled) !disabled else disabled
    require(expected) {
        "Android не подтвердил " + (if (enabled) "включение" else "отключение") + " пакета " + packageName
    }
    return result
}


private fun createTvBackup(adb: Dadb, context: Context): File {
    val packages = readUserPackages(adb)
    val tempDir = File(context.cacheDir, "tv-backup-temp")
    if (tempDir.exists() && !tempDir.deleteRecursively()) {
        throw Exception("Не удалось очистить временную папку резервной копии")
    }
    if (!tempDir.mkdirs()) throw Exception("Не удалось создать временную папку резервной копии")

    var archive: File? = null
    try {
        val backupDir = File(context.cacheDir, "backups")
        if (!backupDir.exists() && !backupDir.mkdirs()) {
            throw Exception("Не удалось создать папку резервных копий")
        }
        val outputArchive = File(backupDir, "tv-backup-${System.currentTimeMillis()}.zip")
        archive = outputArchive
        val failures = mutableListOf<String>()
        var savedApks = 0

        ZipOutputStream(FileOutputStream(outputArchive)).use { zip ->
            fun addText(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            addText("device-info.txt", readTvDetails(adb))
            addText("applications.txt", packages.joinToString("\n"))
            packages.forEach { pkg ->
                val localFiles = mutableListOf<File>()
                try {
                    val paths = shellText(adb, "pm path $pkg").lineSequence()
                        .map { it.removePrefix("package:").trim() }
                        .filter { it.startsWith("/") }
                        .toList()
                    if (paths.isEmpty()) throw Exception("Пути APK не найдены")

                    // Pull every split first. A failed package is never left in the ZIP
                    // as an incomplete set that could later be mistaken for restorable.
                    paths.forEachIndexed { index, remotePath ->
                        val local = File(tempDir, "${pkg.replace('.', '_')}_${index}.apk")
                        when (val pullResult = adb.pull(local, remotePath)) {
                            is dadb.SyncResult.Success -> Unit
                            is dadb.SyncResult.Failure -> throw Exception(pullResult.toString())
                        }
                        if (!local.exists() || local.length() == 0L) throw Exception("Пустой APK")
                        localFiles += local
                    }
                    localFiles.forEach { local ->
                        zip.putNextEntry(ZipEntry("apks/$pkg/${local.name}"))
                        local.inputStream().use { input -> input.copyTo(zip) }
                        zip.closeEntry()
                        savedApks++
                    }
                } catch (e: Exception) {
                    failures.add("$pkg: ${e.message ?: "ошибка копирования"}")
                } finally {
                    localFiles.forEach { it.delete() }
                }
            }
            addText(
                "backup-report.txt",
                "Всего пользовательских приложений: ${packages.size}\nСохранено APK-файлов: $savedApks\nОшибок по приложениям: ${failures.size}\n\n" +
                    if (failures.isEmpty()) "Ошибок нет" else failures.joinToString("\n")
            )
        }
        require(savedApks > 0) {
            "Не удалось сохранить ни одного APK. ZIP не создан; проверь разрешения ADB на телевизоре."
        }
        return outputArchive
    } catch (error: Exception) {
        archive?.delete()
        throw error
    } finally {
        tempDir.deleteRecursively()
    }
}

private fun restoreTvBackup(adb: Dadb, context: Context, archive: File): String {
    val maxArchiveBytes = 512L * 1024L * 1024L
    val maxApkBytes = 256L * 1024L * 1024L
    val maxTotalBytes = 512L * 1024L * 1024L
    val maxEntries = 512
    val maxPerPackage = 32
    require(archive.isFile && archive.length() in 1..maxArchiveBytes) {
        "Архив отсутствует, пуст или превышает 512 МиБ"
    }
    data class ApkFile(val name: String, val file: File)
    val dir = File(context.cacheDir, "tv-restore-" + System.currentTimeMillis())
    if (dir.exists()) dir.deleteRecursively()
    if (!dir.mkdirs()) throw Exception("Не удалось создать временную папку восстановления")
    val grouped = linkedMapOf<String, MutableList<ApkFile>>()
    val names = mutableSetOf<String>()
    var entries = 0
    var totalBytes = 0L
    var metadataBytes = 0L
    try {
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                if (entries > maxEntries) throw Exception("В архиве больше 512 записей")
                if (!names.add(entry.name)) throw Exception("Повторяющаяся запись ZIP: " + entry.name)
                if (entry.name.startsWith("/") || entry.name.contains("\\") ||
                    entry.name.split("/").any { it == ".." || it == "." }) {
                    throw Exception("Недопустимый путь в ZIP: " + entry.name)
                }
                if (entry.isDirectory) {
                    val parts = entry.name.removeSuffix("/").split("/")
                    val validDir = entry.name == "apks/" || entry.name == "metadata/" ||
                        (parts.size == 2 && parts[0] == "apks" &&
                            parts[1].matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")))
                    if (!validDir) throw Exception("Неизвестная папка в ZIP: " + entry.name)
                    // ZIP directory entries must be empty; reject hidden payloads instead of silently draining them.
                    if (zip.read() != -1) throw Exception("ZIP-каталог содержит неожиданные данные: " + entry.name)
                } else {
                    val parts = entry.name.split("/")
                    val apkEntry = parts.size == 3 && parts[0] == "apks"
                    if (apkEntry) {
                        val pkg = parts[1]
                        val fileName = parts[2]
                        if (!pkg.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) ||
                            !fileName.matches(Regex("[A-Za-z0-9._-]+\\.apk", RegexOption.IGNORE_CASE))) {
                            throw Exception("Недопустимое имя APK: " + entry.name)
                        }
                        val list = grouped.getOrPut(pkg) { mutableListOf() }
                        if (list.size >= maxPerPackage) throw Exception("Слишком много APK для " + pkg)
                        val target = File(dir, pkg.replace('.', '_') + "_" + list.size + ".apk")
                        var fileBytes = 0L
                        val header = ByteArray(4)
                        var headerSize = 0
                        target.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                fileBytes += count
                                totalBytes += count
                                if (fileBytes > maxApkBytes) throw Exception("APK больше 256 МиБ: " + fileName)
                                if (totalBytes > maxTotalBytes) throw Exception("Распакованные APK превышают 512 МиБ")
                                var pos = 0
                                while (headerSize < header.size && pos < count) {
                                    header[headerSize++] = buffer[pos++]
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                        if (fileBytes < 4L || header[0] != 0x50.toByte() || header[1] != 0x4b.toByte()) {
                            target.delete()
                            throw Exception("Файл не похож на APK/ZIP: " + fileName)
                        }
                        list.add(ApkFile(fileName, target))
                    } else {
                        val allowed = entry.name == "device-info.txt" ||
                            entry.name == "applications.txt" ||
                            entry.name == "backup-report.txt" ||
                            (parts.size == 2 && parts[0] == "metadata" &&
                                parts[1].matches(Regex("[A-Za-z0-9._-]+\\.txt", RegexOption.IGNORE_CASE)))
                        if (!allowed) throw Exception("Неизвестная запись в архиве: " + entry.name)
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            metadataBytes += count
                            if (metadataBytes > 2L * 1024L * 1024L) throw Exception("Метаданные больше 2 МиБ")
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        if (grouped.isEmpty()) throw Exception("В архиве не найдены APK из резервной копии")
        var installed = 0
        val failures = mutableListOf<String>()
        grouped.forEach { (pkg, apks) ->
            try {
                val ordered = apks.sortedWith(
                    compareBy<ApkFile> { if (it.name.equals("base.apk", true)) 0 else 1 }
                        .thenBy { apks.indexOf(it) }
                ).map { it.file }
                val result = if (ordered.size > 1) adb.installMultiple(ordered) else adb.install(ordered.first())
                when (result) {
                    is InstallResult.Success -> installed++
                    is InstallResult.Failure -> failures.add(pkg + ": " + result.reason)
                }
            } catch (e: Exception) {
                failures.add(pkg + ": " + (e.message ?: "ошибка установки"))
            }
        }
        return "Восстановлено приложений: " + installed + " из " + grouped.size +
            ". Ошибок: " + failures.size +
            if (failures.isEmpty()) "" else "\n" + failures.take(10).joinToString("\n")
    } finally {
        dir.deleteRecursively()
    }
}
private fun isProtectedSystemPackage(packageName: String): Boolean =
    TvAutomationEngine.isProtectedSystemPackage(packageName)

private fun detectTvProfile(details: String): String = TvPlatformClassifier.profileLabel(details)

private data class PackageFact(
    val packageName: String,
    val name: String,
    val description: String,
    val category: String
)

private fun refreshCleanYourTvProfileCatalog(context: Context): String {
    val url = URL("https://raw.githubusercontent.com/1StMaGe911/Tv-apk-installer/main/app/src/main/assets/cleanyourtv/profile-meta.json")
    val connection = (url.openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 15000
        readTimeout = 25000
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "TV-APK-Installer")
        setRequestProperty("Accept", "application/json")
    }
    val bytes = try {
        require(connection.url.protocol == "https") { "Каталог разрешено загружать только по HTTPS" }
        require(connection.responseCode == HttpURLConnection.HTTP_OK) {
            "GitHub вернул HTTP ${connection.responseCode}"
        }
        connection.inputStream.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= 8 * 1024 * 1024) { "Каталог профилей превышает 8 МБ" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    } finally {
        connection.disconnect()
    }
    val json = String(bytes, Charsets.UTF_8)
    val root = JSONObject(json)
    val profiles = root.optJSONObject("profiles")
        ?: throw Exception("В каталоге отсутствует раздел profiles")
    require(profiles.length() in 10..500) { "Некорректное число профилей: ${profiles.length()}" }
    val parsed = parseTvModelProfileCount(root)
    require(parsed >= 10) { "Не удалось проверить структуру профилей" }

    val directory = File(context.filesDir, "cleanyourtv-catalog")
    if (!directory.exists() && !directory.mkdirs()) throw Exception("Не удалось создать папку каталога")
    val temporary = File(directory, "profile-meta.json.tmp")
    val destination = File(directory, "profile-meta.json")
    temporary.writeBytes(bytes)
    require(temporary.length() == bytes.size.toLong()) { "Не удалось проверить запись каталога" }
    val previous = File(directory, "profile-meta.json.previous")
    if (previous.exists()) previous.delete()
    val hadPrevious = destination.exists()
    if (hadPrevious && !destination.renameTo(previous)) {
        temporary.delete()
        throw Exception("Не удалось сохранить предыдущую версию каталога")
    }
    if (!temporary.renameTo(destination)) {
        temporary.delete()
        if (hadPrevious) previous.renameTo(destination)
        throw Exception("Не удалось сохранить новый каталог; предыдущая версия восстановлена")
    }
    if (previous.exists()) previous.delete()
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
    prefs(context).edit()
        .putString("cleanyourtv_profile_catalog_sha256", digest)
        .putLong("cleanyourtv_profile_catalog_updated_at", System.currentTimeMillis())
        .commit()
    return "Каталог профилей обновлён: $parsed профилей. SHA-256: $digest. Справочник описаний пакетов остаётся встроенным."
}

private fun parseTvModelProfileCount(root: JSONObject): Int {
    val profiles = root.optJSONObject("profiles") ?: return 0
    var valid = 0
    val keys = profiles.keys()
    while (keys.hasNext()) {
        val id = keys.next()
        val item = profiles.optJSONObject(id) ?: continue
        if (id.isNotBlank() && item.optJSONObject("match") != null &&
            item.optJSONObject("packages") != null) valid++
    }
    return valid
}

private fun buildHelpAddTvReport(tvDetails: String): String {
    val base = buildSupportReport(tvDetails, "Отчёт для добавления модели телевизора в каталог Clean Your TV.")
    return base + "\n\nЗАПРОС НА ДОБАВЛЕНИЕ МОДЕЛИ\n" +
        "Пожалуйста, проверьте сведения выше и удалите любые данные, которыми не хотите делиться, перед отправкой. " +
        "Список установленных пакетов, IP-адрес, серийный номер и полный отпечаток прошивки не включаются автоматически."
}

private fun loadPackageFacts(context: Context): Map<String, PackageFact> {
    return try {
        // Automatic global approvals must come only from the facts catalog bundled
        // into this signed app build. A writable app-data cache is useful for display
        // metadata, but it must never expand the set of packages disabled automatically.
        context.assets.open("cleanyourtv/facts.tsv").bufferedReader().useLines { lines ->
            lines.drop(1).mapNotNull { line ->
                val columns = line.split('\t', limit = 4)
                if (columns.size < 4 || columns[0].isBlank()) null
                else PackageFact(columns[0], columns[1], columns[2], columns[3])
            }.associateBy { it.packageName }
        }
    } catch (_: Exception) {
        emptyMap()
    }
}


private data class TvProfilePackage(val category: String, val ask: Boolean)

private data class TvModelProfile(
    val id: String,
    val platform: String,
    val models: Set<String>,
    val devices: Set<String>,
    val brand: String,
    val sdkMin: Int?,
    val sdkMax: Int?,
    val fingerprintPrefix: String?,
    val neverDisable: Set<String>,
    val packages: Map<String, TvProfilePackage>,
    val remoteKeyMappings: List<String>,
    val liveTvPackage: String?,
    val testedBy: String,
    val testedFirmware: String,
    val rebootTested: Boolean,
    val automaticDisableTrusted: Boolean
)

private data class TvProfileMatch(
    val profile: TvModelProfile,
    val matchLabel: String
)

private fun loadTvModelProfiles(context: Context): List<TvModelProfile> {
    return try {
        val bundledSource = context.assets.open("cleanyourtv/profile-meta.json")
            .bufferedReader().use { it.readText() }
        val bundledProfiles = JSONObject(bundledSource).optJSONObject("profiles")
            ?: return emptyList()

        // A previously downloaded catalog can be stale. Always prefer the signed,
        // app-bundled profile for IDs it contains. Remote-only profiles remain
        // review-only and never override a bundled profile's reviewed package rules.
        val cached = File(context.filesDir, "cleanyourtv-catalog/profile-meta.json")
        val remoteProfiles = if (cached.isFile && cached.length() in 1..(8L * 1024 * 1024)) {
            runCatching {
                JSONObject(cached.readText(Charsets.UTF_8)).optJSONObject("profiles")
            }.getOrNull()
        } else null

        val profileIds = linkedSetOf<String>()
        val bundledKeys = bundledProfiles.keys()
        while (bundledKeys.hasNext()) profileIds += bundledKeys.next()
        remoteProfiles?.keys()?.let { remoteKeys ->
            while (remoteKeys.hasNext()) profileIds += remoteKeys.next()
        }

        val result = mutableListOf<TvModelProfile>()
        for (id in profileIds) {
            val isBundledProfile = bundledProfiles.has(id)
            val item = if (isBundledProfile) bundledProfiles.optJSONObject(id)
                else remoteProfiles?.optJSONObject(id)
            if (item == null) continue
            val match = item.optJSONObject("match") ?: JSONObject()
            fun stringSet(array: JSONArray?): Set<String> {
                if (array == null) return emptySet()
                return buildSet {
                    for (i in 0 until array.length()) {
                        val value = array.optString(i).trim()
                        if (value.isNotEmpty()) add(value)
                    }
                }
            }
            fun nullableInt(key: String): Int? =
                if (match.has(key) && !match.isNull(key)) match.optInt(key).takeIf { it >= 0 } else null

            val packageMap = linkedMapOf<String, TvProfilePackage>()
            val packageJson = item.optJSONObject("packages") ?: JSONObject()
            val packageKeys = packageJson.keys()
            while (packageKeys.hasNext()) {
                val packageName = packageKeys.next()
                val packageInfo = packageJson.optJSONObject(packageName) ?: continue
                packageMap[packageName] = TvProfilePackage(
                    packageInfo.optString("category", "other"),
                    // Only app-bundled, signed profile rules may approve automation.
                    !isBundledProfile || packageInfo.optBoolean("ask", true)
                )
            }
            val tested = item.optJSONObject("tested") ?: JSONObject()
            result += TvModelProfile(
                id = id,
                platform = item.optString("platform", "Android TV"),
                models = stringSet(match.optJSONArray("models")),
                devices = stringSet(match.optJSONArray("devices")),
                brand = match.optString("brand", ""),
                sdkMin = nullableInt("sdkMin"),
                sdkMax = nullableInt("sdkMax"),
                fingerprintPrefix = match.optString("fingerprintPrefix").takeIf { it.isNotBlank() && it != "null" },
                neverDisable = stringSet(item.optJSONArray("neverDisable")) +
                    stringSet(item.optJSONArray("stockLaunchers")).map { it.substringBefore('/') } +
                    listOf(item.optString("liveTv", ""), item.optString("setupWraith", ""))
                        .filter { it.isNotBlank() && it != "null" }.toSet(),
                packages = packageMap,
                remoteKeyMappings = if (isBundledProfile) {
                    val mappings = item.optJSONArray("remoteKeyMappings") ?: JSONArray()
                    (0 until mappings.length()).mapNotNull { index ->
                        mappings.optString(index).takeIf { it.isNotBlank() }
                    }
                } else emptyList(),
                liveTvPackage = if (isBundledProfile) item.optString("liveTv").takeIf { it.isNotBlank() && it != "null" } else null,
                testedBy = tested.optString("by", "").takeIf { it.isNotBlank() && it != "null" } ?: "не указано",
                testedFirmware = tested.optString("firmware", "").takeIf { it.isNotBlank() && it != "null" } ?: "не указана",
                rebootTested = tested.optBoolean("rebootTested", false),
                automaticDisableTrusted = isBundledProfile
            )
        }
        result
    } catch (_: Exception) {
        emptyList()
    }
}

private fun matchTvModelProfile(
    details: String,
    profiles: List<TvModelProfile>,
    facts: Map<String, PackageFact> = emptyMap()
): TvProfileMatch? {
    fun fields(label: String): List<String> = details.lineSequence()
        .filter { it.trim().startsWith("$label:", ignoreCase = true) }
        .map { it.substringAfter(":").trim() }
        .filter { it.isNotBlank() && !it.equals("неизвестно", ignoreCase = true) }
        .distinct()
        .toList()
    fun field(label: String) = fields(label).firstOrNull().orEmpty()

    val manufacturers = fields("Производитель") + fields("Доп. производитель")
    val brands = fields("Бренд") + fields("Доп. бренд")
    val models = fields("Модель") + fields("Доп. модель")
    // Android fingerprints use brand/product/device:release/build/... .
    // Some TVs omit ro.product.device in the report; use only the device
    // segment of a well-formed fingerprint as a fallback, never the product name.
    val reportedDevices = fields("Устройство") + fields("Доп. устройство")
    val fingerprintDevice = field("Отпечаток").let { value ->
        val parts = value.substringBefore(':').split('/')
        if (':' in value && parts.size == 3 && parts.all { it.isNotBlank() })
            parts[2].trim() else ""
    }
    val devices = reportedDevices.ifEmpty {
        listOfNotNull(fingerprintDevice.takeIf { it.isNotBlank() })
    }
    val manufacturer = manufacturers.firstOrNull().orEmpty()
    val productBrand = brands.firstOrNull().orEmpty()
    val sdk = Regex("SDK\\s+(\\d+)", RegexOption.IGNORE_CASE)
        .find(field("Android"))?.groupValues?.getOrNull(1)?.toIntOrNull()
    val fingerprint = field("Отпечаток")
    val reportedBrands = (manufacturers + brands)
        .map(TvAutomationEngine::normalizeProfileBrandIdentifier)
        .filter { it.length >= 3 }
    fun matchesReportedBrand(candidate: String): Boolean =
        TvAutomationEngine.matchesReportedProfileBrand(candidate, reportedBrands)

    val exactCandidates = profiles.mapNotNull { profile ->
        val modelHit = profile.models.any { expected ->
            models.any { actual -> TvAutomationEngine.isSameHardwareIdentifier(expected, actual) }
        }
        val deviceHit = profile.devices.any { expected ->
            devices.any { actual -> TvAutomationEngine.isSameHardwareIdentifier(expected, actual) }
        }
        val fingerprintHit = profile.fingerprintPrefix?.let { fingerprint.startsWith(it, ignoreCase = true) } == true
        val hasIdentityRule = profile.models.isNotEmpty() || profile.devices.isNotEmpty() || profile.fingerprintPrefix != null
        if (!hasIdentityRule || !(modelHit || deviceHit || fingerprintHit)) return@mapNotNull null
        if (!TvAutomationEngine.isProfileSdkCompatible(sdk, profile.sdkMin, profile.sdkMax)) return@mapNotNull null
        if (!TvAutomationEngine.isProfileBrandCompatible(profile.brand, manufacturers + brands)) {
            return@mapNotNull null
        }

        val brandHit = matchesReportedBrand(profile.brand)
        // Exact model/device identity must beat a broader firmware-family HOME-only profile.
        val score = (if (modelHit) 200 else 0) + (if (deviceHit) 100 else 0) +
            (if (fingerprintHit) 50 else 0) + (if (brandHit) 10 else 0)
        val label = when {
            modelHit -> "точная модель"
            fingerprintHit -> "совпадение прошивки"
            else -> "совпадение кода устройства"
        }
        Triple(score, profile, label)
    }
    val bestExactIndex = TvAutomationEngine.uniqueBestCandidateIndex(exactCandidates.map { it.first })
    if (bestExactIndex != null) {
        val best = exactCandidates[bestExactIndex]
        return TvProfileMatch(best.second, best.third)
    }
    // An exact identity match with tied scores is ambiguous. Do not fall through
    // to a broader brand profile, because that could authorize unsafe automation.
    if (exactCandidates.isNotEmpty()) return null

    // Use reviewed profile brands instead of a fixed brand list. This enables the
    // upstream careful-set path for manufacturers represented by only 1–2 profiles.
    if (reportedBrands.isEmpty()) return null
    val reviewPending = setOf(
        "amazon-fire-tv-aftdec012e", "google-chromecast-gtv-hd",
        "hisense-smarttv-4k-ffm-android11", "hisense-smarttv-4k-ffm-lushan",
        "karbonn-swtv-20ae", "ok-ai-pont-ikebukuro", "philips-50pud7406",
        "skyworth-sw-22sa", "skyworth-swtv-22ae-fhd", "sony-bravia-4k-ur3",
        "sony-bravia-4k-vh1", "sony-kd-43x80l", "xiaomi-mi-box-3",
        "xiaomi-mitv-mftr0", "xiaomi-mitv-moeu0", "xiaomi-mitv-mooq2",
        "xiaomi-mitv-mssp1", "motorola-mt4310",
        "epson-ls800", "lumio-vision-7", "nvidia-shield-tv-2017",
        "oneplus-tv-cebu", "oneplus-tv-dosa", "philips-google-tv-ta1",
        "philips-google-tv-ta7", "sber-salute-tv-at30a6", "sony-bravia-vu1",
        "sony-bravia-vu3", "tcl-50dp660", "tcl-g08-eu-android12",
        "xiaomi-mi-box-s-android12", "xiaomi-mitv-mssp2", "xiaomi-mitv-mssp0",
        "xiaomi-mitv-ayfr0", "xiaomi-mitv-astp0", "redmi-mitv-mftp0",
        "aqua-matrixtv-ee-50", "jvc-lt55mb508", "sharp-2t-c32gh3000i",
        "thomson-43rt1055", "hisense-fire-tv-aftcibfbd1"
    )
    val reviewedProfiles = profiles.filter { it.id !in reviewPending }
    val brand = reviewedProfiles.asSequence()
        .map { it.brand.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
        .mapNotNull { candidate ->
            val normalized = TvAutomationEngine.normalizeProfileBrandIdentifier(candidate)
            if (normalized.length < 3 || !matchesReportedBrand(candidate)) null
            else candidate to normalized.length
        }
        .maxByOrNull { it.second }?.first ?: return null
    val brandProfiles = reviewedProfiles.filter { it.brand.equals(brand, ignoreCase = true) }
    if (brandProfiles.isEmpty()) return null

    // The upstream careful set is intentionally limited to six curator-reviewed packages.
    val carefulPackages = setOf(
        "com.google.android.feedback",
        "com.android.printspooler",
        "com.android.tv.feedbackconsent",
        "com.android.adservices.api",
        "com.android.ondevicepersonalization.services",
        "com.android.federatedcompute.services"
    )
    val carefulCategories = setOf("ads", "tracking", "preloads")
    val safetyWords = Regex(
        "talkback|accessib|marvin|remote|pairing|autopair|btservice|bluetooth|(^|_)rcu(_|$)|keyhandler|globalkey|virtualkey|fivekey|smartkey|keyintercept|inputkey",
        RegexOption.IGNORE_CASE
    )
    val roleWords = Regex("setup|launcher|input|tuner|voice|update|key", RegexOption.IGNORE_CASE)
    val tvStack = listOf(
        "com.mediatek", "com.droidlogic", "com.realtek", "org.droidtv",
        "com.hisense.smartsense", "com.vt", "com.mstar", "com.cvte",
        "com.amlogic", "mitv.service"
    )

    // Count default-off occurrences across all reviewed lists; any ask-first entry vetoes it.
    val offCount = mutableMapOf<String, Int>()
    val askedSomewhere = mutableSetOf<String>()
    reviewedProfiles.forEach { profile ->
        profile.packages.forEach { (pkg, rule) ->
            if (rule.ask) askedSomewhere += pkg
            else offCount[pkg] = (offCount[pkg] ?: 0) + 1
        }
    }
    val named = reviewedProfiles.flatMap { it.neverDisable }.toSet()
    // Stock launcher, setup wizard and Live TV identities are protected separately in metadata.
    // The parser folds these into neverDisable; keep the explicit union here for clarity/future schemas.
    val careful = if (brandProfiles.size < 3) {
        carefulPackages.filter { pkg ->
            val presentAndSafeInEveryBrandProfile = brandProfiles.all { profile ->
                val rule = profile.packages[pkg]
                rule != null && !rule.ask && rule.category in carefulCategories
            }
            val packageSegments = pkg.split(".").drop(1)
            presentAndSafeInEveryBrandProfile &&
                (offCount[pkg] ?: 0) >= 10 &&
                pkg !in askedSomewhere &&
                pkg !in named &&
                packageSegments.none { safetyWords.containsMatchIn(it) || roleWords.containsMatchIn(it) } &&
                tvStack.none { pkg == it || pkg.startsWith("$it.") } &&
                facts[pkg]?.category?.let { it in carefulCategories } == true
        }
    } else emptyList()

    // Brands with fewer than three reviewed profiles receive no broad fallback:
    // only the exact upstream careful set may be exposed, and never stock Home takeover.
    if (brandProfiles.size < 3 && careful.isEmpty()) return null
    val surePackages = if (brandProfiles.size < 3) {
        careful.associateWith { pkg ->
            TvProfilePackage(facts[pkg]?.category ?: "other", false)
        }
    } else {
        val globallyProtected = reviewedProfiles.flatMap { it.neverDisable }.toSet()
        val votes = linkedMapOf<String, MutableMap<String, Int>>()
        brandProfiles.forEach { profile ->
            profile.packages.forEach { (packageName, rule) ->
                if (!rule.ask) {
                    val categories = votes.getOrPut(packageName) { linkedMapOf() }
                    categories[rule.category] = (categories[rule.category] ?: 0) + 1
                }
            }
        }
        votes.mapNotNull { (packageName, categoryVotes) ->
            val totalVotes = categoryVotes.values.sum()
            if (totalVotes < 3 || packageName in globallyProtected) return@mapNotNull null
            val category = categoryVotes.entries.maxWithOrNull(
                compareBy<Map.Entry<String, Int>> { it.value }.thenBy { it.key }
            )?.key ?: return@mapNotNull null
            packageName to TvProfilePackage(category, false)
        }.toMap()
    }

    val conservativeProfile = TvModelProfile(
        id = if (brandProfiles.size < 3) "brand-careful-set-${brand.lowercase()}" else "brand-sure-set-${brand.lowercase()}",
        platform = if (brandProfiles.size < 3) "Android TV — особо осторожный набор бренда"
            else "Android TV / Fire TV — общий профиль бренда",
        models = emptySet(),
        devices = emptySet(),
        brand = brand,
        sdkMin = null,
        sdkMax = null,
        fingerprintPrefix = null,
        remoteKeyMappings = emptyList(),
        liveTvPackage = null,
        neverDisable = reviewedProfiles.flatMap { it.neverDisable }.toSet(),
        packages = surePackages,
        testedBy = if (brandProfiles.size < 3) "Осторожный набор по правилам Clean Your TV; профилей бренда: ${brandProfiles.size}"
            else "Общие правила ${brandProfiles.size} проверенных профилей бренда",
        testedFirmware = if (brandProfiles.size < 3) "Только шесть заранее проверенных пакетов; точная модель не найдена"
            else "Пересечение рекомендаций; точная модель не найдена",
        rebootTested = false,
        automaticDisableTrusted = brandProfiles.all { it.automaticDisableTrusted }
    )
    return TvProfileMatch(
        conservativeProfile,
        if (brandProfiles.size < 3) "особо осторожный набор бренда — только проверенные пакеты"
        else "осторожный набор бренда — пакеты с минимум тремя совпадениями"
    )
}

private fun tvProfileDisplayName(id: String): String = id
    .replace('-', ' ').replace('_', ' ')
    .split(' ').filter { it.isNotBlank() }
    .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }

private fun cleanupCategoryLabel(category: String): String = when (category) {
    "accessibility" -> "Специальные возможности"
    "ads" -> "Реклама и рекомендации"
    "brand" -> "Сервисы производителя"
    "casting" -> "Трансляция и передача"
    "demo" -> "Демо-компоненты"
    "home" -> "Домашний экран"
    "launcher" -> "Оболочка и запуск"
    "other" -> "Прочие компоненты"
    "preloads" -> "Предустановленные приложения"
    "screensaver" -> "Заставка"
    "streaming" -> "Стриминг и видео"
    "system" -> "Системные компоненты"
    "tracking" -> "Телеметрия и аналитика"
    "updates" -> "Обновления"
    "voice" -> "Голосовые функции"
    else -> category
}

private fun findCleanupCandidates(
    packages: List<String>,
    facts: Map<String, PackageFact>,
    profile: TvModelProfile? = null
): List<String> {
    val neverDisable = profile?.neverDisable ?: emptySet()
    return packages.filter { pkg ->
        TvAutomationEngine.isCleanupCandidate(
            packageName = pkg,
            factCategory = facts[pkg]?.category,
            profileCategory = profile?.packages?.get(pkg)?.category,
            neverDisablePackages = neverDisable
        )
    }.distinct().sorted()
}


@Composable
private fun DashboardTile(
    title: String,
    subtitle: String,
    symbol: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.height(118.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) Color(0xFF30230F) else Color(0xFF17130C)
        ),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (selected) Color(0xFFD6A84F) else Color(0xFF5A4525)
        )
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(13.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(symbol, fontSize = 23.sp)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, color = Color(0xFFF4D58A), style = MaterialTheme.typography.titleSmall)
                Text(subtitle, color = Color(0xFFBDB4A3), fontSize = 10.sp, maxLines = 1)
            }
        }
    }
}

@Composable
fun TvInstallerApp() {
    val context = LocalContext.current
    val displayLocale = LocalConfiguration.current.locales[0]
    val activity = context as ComponentActivity
    val uriHandler = LocalUriHandler.current

    val settings = remember { prefs(context) }
    val packageFacts = remember { loadPackageFacts(context) }
    var tvModelProfiles by remember { mutableStateOf(loadTvModelProfiles(context)) }

    var ip by remember {
        mutableStateOf(settings.getString("ip", "") ?: "")
    }
    var port by remember {
        mutableStateOf(settings.getString("port", "5555") ?: "5555")
    }
    var tvName by remember { mutableStateOf("") }
    var discoveredDevices by remember { mutableStateOf(emptyList<TvDevice>()) }
    var pendingMaintenanceAfterDeviceSelection by remember { mutableStateOf(false) }

    var status by remember { mutableStateOf("Не подключено") }
    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var selectedName by remember { mutableStateOf("APK не выбран") }

    var busy by remember { mutableStateOf(false) }
    var maintenanceProgress by remember { mutableStateOf("") }
    var verifiedCatalog by remember { mutableStateOf<CleanYourTvTrust.VerifiedCatalog?>(null) }
    var installedCatalogVersions by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var installedCatalogScanAt by remember { mutableStateOf("") }
    var tvDetails by remember { mutableStateOf("Подключись к телевизору и выполни определение устройства.") }
    var tvCompatibilityReport by remember { mutableStateOf("") }
    var packageDisableSupported by remember { mutableStateOf(false) }
    var diagnosticsCompatibility by remember { mutableStateOf("Совместимость ещё не проверялась.") }
    val matchedTvProfile = remember(tvDetails, tvModelProfiles) { matchTvModelProfile(tvDetails, tvModelProfiles, packageFacts) }
    var diagnostics by remember { mutableStateOf("Диагностика ещё не выполнялась.") }
    var automationReport by remember { mutableStateOf("") }
    var dataStorageUsedPercent by remember { mutableStateOf<Int?>(null) }
    var pendingCacheTrim by remember { mutableStateOf(false) }
    var pendingCombinedCacheTrim by remember { mutableStateOf(false) }
    var installLauncherAfterMaintenance by remember { mutableStateOf(false) }
    var maintenanceReadyToInstallLauncher by remember { mutableStateOf(false) }
    var maintenanceDeviceIdentityForLauncher by remember { mutableStateOf<String?>(null) }
    var maintenanceHistorySavedForCurrentRun by remember { mutableStateOf(false) }
    var pendingLauncherInstallHistoryUpdate by remember { mutableStateOf(false) }
    var userPackages by remember { mutableStateOf(listOf<String>()) }
    var allPackages by remember { mutableStateOf(listOf<String>()) }
    var disabledOnDevice by remember { mutableStateOf(emptySet<String>()) }
    var autoStartReceivers by remember { mutableStateOf(listOf<AutoStartReceiver>()) }
    var disabledAutoStart by remember { mutableStateOf(settings.getStringSet("disabled_autostart_components", emptySet())?.toSet() ?: emptySet()) }
    var pendingAutoStartDisable by remember { mutableStateOf<String?>(null) }
    var autoStartLoaded by remember { mutableStateOf(false) }
    var systemPackageFilter by remember { mutableStateOf("") }
    var pendingSystemDisable by remember { mutableStateOf<String?>(null) }
    var pendingRestoreManagedChanges by remember { mutableStateOf(false) }
    var selectedCleanupPackages by remember { mutableStateOf(emptySet<String>()) }
    var showCleanupPlan by remember { mutableStateOf(false) }
    var cleanupJournal by remember { mutableStateOf(loadCleanupJournal(context)) }
    var cleanupJournalCorrupt by remember { mutableStateOf(hasCorruptCleanupJournal(context)) }
    var cleanupHistory by remember { mutableStateOf(loadCleanupHistory(context)) }
    var maintenanceRunHistory by remember { mutableStateOf(loadMaintenanceRunHistory(context)) }
    var showAllMaintenanceHistory by remember { mutableStateOf(false) }
    var maintenanceHistoryCorrupt by remember {
        mutableStateOf(MaintenanceHistoryWritePolicy.isCorrupt(prefs(context).getString("maintenance_run_history", null)))
    }
    var trackedPackageChanges by remember { mutableStateOf(runCatching { loadTrackedPackageChanges(context) }.getOrDefault(emptyList())) }
    var trackedAutoStartChanges by remember { mutableStateOf(runCatching { loadTrackedAutoStartChanges(context) }.getOrDefault(emptyList())) }
    var trackedSystemSettingChanges by remember { mutableStateOf(runCatching { loadTrackedSystemSettingChanges(context) }.getOrDefault(emptyList())) }
    var pendingTrackedPackageRollback by remember { mutableStateOf(false) }
    var pendingCleanupRollback by remember { mutableStateOf(false) }
    var pendingCleanupResumePackages by remember { mutableStateOf<List<String>?>(null) }
    var pendingCleanupHistoryUndo by remember { mutableStateOf<CleanupHistoryEntry?>(null) }
    var privacyAuditExpanded by remember { mutableStateOf(false) }
    var profileCatalogExpanded by remember { mutableStateOf(false) }
    var pendingCleanupPackages by remember { mutableStateOf(emptyList<String>()) }
    var pendingCleanupAutoExecute by remember { mutableStateOf(false) }
    var disabledPackages by remember { mutableStateOf(settings.getStringSet("disabled_packages", emptySet())?.toSet() ?: emptySet()) }
    var managedSystemDisabledPackages by remember { mutableStateOf(settings.getStringSet("managed_system_disabled_packages", emptySet())?.toSet() ?: emptySet()) }
    var packageFilter by remember { mutableStateOf("") }
    var restorePoint by remember { mutableStateOf(settings.getStringSet("restore_point_user_disabled", emptySet())?.toSet() ?: emptySet()) }
    var restorePointManagedUserPackages by remember { mutableStateOf(settings.getStringSet("restore_point_managed_user_packages", emptySet())?.toSet() ?: emptySet()) }
    var restorePointManagedSystemPackages by remember { mutableStateOf(settings.getStringSet("restore_point_managed_system_packages", emptySet())?.toSet() ?: emptySet()) }
    var restorePointAutoStartComponents by remember { mutableStateOf(settings.getStringSet("restore_point_autostart_components", emptySet())?.toSet() ?: emptySet()) }
    var restorePointExists by remember { mutableStateOf(settings.getBoolean("restore_point_exists", false)) }
    var restorePointSchemaVersion by remember { mutableStateOf(settings.getInt("restore_point_schema_version", 1)) }
    var restorePointDeviceFingerprint by remember { mutableStateOf(settings.getString("restore_point_device_fingerprint", null)) }
    var pendingPortableRestoreScript by remember { mutableStateOf<String?>(null) }
    var pendingPortableRestoreBundle by remember { mutableStateOf<ByteArray?>(null) }


    var usbMode by remember { mutableStateOf(false) }
    var usbDevices by remember { mutableStateOf(emptyList<UsbDevice>()) }
    var showCleanYourTv by remember { mutableStateOf(false) }
    var showRemoteControl by remember { mutableStateOf(false) }
    var pendingAppUninstall by remember { mutableStateOf<String?>(null) }
    var localUndoBackups by remember { mutableStateOf(listUndoBackups(context)) }
    var recoveryApks by remember { mutableStateOf(listRecoveryApks(context)) }
    var pendingRecoveryDelete by remember { mutableStateOf<RecoveryApkEntry?>(null) }
    var pendingRecoveryExport by remember { mutableStateOf<RecoveryApkEntry?>(null) }
    var pendingRecoveryRestore by remember { mutableStateOf<RecoveryApkEntry?>(null) }
    var pendingRecoveryCleanup by remember { mutableStateOf(false) }
    var pendingUndoBackupExport by remember { mutableStateOf<File?>(null) }
    var pendingUndoBackupRestore by remember { mutableStateOf<File?>(null) }
    var pendingUndoBackupDelete by remember { mutableStateOf<File?>(null) }
    var pendingModuleRemoval by remember { mutableStateOf(false) }
    var pendingLauncherHandover by remember { mutableStateOf(false) }
    var pendingMaintenanceHomeHandover by remember { mutableStateOf(false) }
    var hasLauncherHandover by remember { mutableStateOf(settings.getString("launcher_handover_stock_package", null) != null) }
    var launcherColumns by remember { mutableStateOf(settings.getInt("launcher_columns", 6)) }
    var launcherRowsBelowDock by remember { mutableStateOf(settings.getInt("launcher_rows_below_dock", 1)) }
    var launcherDockTitle by remember { mutableStateOf(settings.getBoolean("launcher_dock_title", true)) }
    var launcherDockRow by remember { mutableStateOf(settings.getBoolean("launcher_dock_row", true)) }
    var launcherAnimations by remember { mutableStateOf(settings.getBoolean("launcher_animations", true)) }
    var launcherAdvancedEffects by remember { mutableStateOf(settings.getBoolean("launcher_advanced_effects", false)) }
    var launcherAppLibrary by remember { mutableStateOf(settings.getBoolean("launcher_app_library", false)) }
    var launcherIconOnlyButtons by remember { mutableStateOf(settings.getBoolean("launcher_icon_only_buttons", true)) }
    var customWallpaperFile by remember { mutableStateOf<File?>(null) }
    var customWallpaperName by remember { mutableStateOf("Изображение не выбрано") }
    var customWallpaperDim by remember { mutableStateOf(0f) }
    var launcherDockPackages by remember { mutableStateOf(settings.getString("launcher_dock_packages", "") ?: "") }
    var launcherHiddenPackages by remember { mutableStateOf(settings.getString("launcher_hidden_packages", "") ?: "") }
    var launcherAvailablePackages by remember { mutableStateOf(emptyList<String>()) }
    var launcherFillDock by remember { mutableStateOf(settings.getBoolean("launcher_fill_dock", false)) }
    var launcherAppFilter by remember { mutableStateOf("") }
    var launcherIdleClockMinutes by remember { mutableStateOf(settings.getInt("launcher_idle_clock_minutes", 0)) }
    var launcherClockWallpaper by remember { mutableStateOf(settings.getBoolean("launcher_clock_wallpaper", false)) }
    var launcherClockWallpaperDim by remember { mutableStateOf(settings.getInt("launcher_clock_wallpaper_dim", 50).toFloat()) }
    var launcherClockGlow by remember { mutableStateOf(settings.getBoolean("launcher_clock_glow", true)) }
    var launcherBackOpensClock by remember { mutableStateOf(settings.getBoolean("launcher_back_opens_clock", false)) }
    var launcherClockFormat by remember { mutableStateOf(settings.getString("launcher_clock_format", "system") ?: "system") }
    var launcherWallpaperRotationMinutes by remember { mutableStateOf(settings.getInt("launcher_wallpaper_rotation_minutes", 0).coerceIn(0, 120)) }
    var launcherWallpaperOrder by remember { mutableStateOf(settings.getString("launcher_wallpaper_order", "shuffle") ?: "shuffle") }
    var pendingWallpaperCollectionClear by remember { mutableStateOf(false) }
    var launcherRemoteKeyMappings by remember { mutableStateOf(settings.getString("launcher_remote_key_mappings", "") ?: "") }
    var pendingRemoteKeyEnable by remember { mutableStateOf(false) }
    var pendingHomeKeyServiceEnable by remember { mutableStateOf(false) }
    var launcherHomeLongPressHome by remember { mutableStateOf(settings.getBoolean("launcher_home_long_press_home", false)) }
    var pendingLauncherConfigExport by remember { mutableStateOf<String?>(null) }
    var pendingLauncherBackupFile by remember { mutableStateOf<File?>(null) }
    var pendingLauncherBackupHasWallpaper by remember { mutableStateOf(false) }
    var pendingLauncherBackupCollectionCount by remember { mutableStateOf(0) }
    var pendingRestoreUri by remember { mutableStateOf<Uri?>(null) }
    var showRebootConfirm by remember { mutableStateOf(false) }
    var showChangelog by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var activeSection by remember { mutableStateOf<String?>(null) }
    var isDarkTheme by remember { mutableStateOf(settings.getBoolean("dark_theme", true)) }
    var autoCacheTrimEnabled by remember { mutableStateOf(settings.getBoolean("auto_cache_trim", false)) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()

    val Bg = if (isDarkTheme) Color(0xFF080808) else Color(0xFFF5F2EA)
    val Panel = if (isDarkTheme) Color(0xFF17130C) else Color(0xFFFFFFFF)
    val Accent = Color(0xFFD6A84F)
    val GoldLight = if (isDarkTheme) Color(0xFFF4D58A) else Color(0xFF8A641D)
    val TextMain = if (isDarkTheme) Color(0xFFF7F1E5) else Color(0xFF211B12)
    val TextMuted = if (isDarkTheme) Color(0xFFBDB4A3) else Color(0xFF665D50)

    var versionStatus by remember {
        mutableStateOf("Проверка ещё не выполнялась")
    }
    var releaseUrl by remember { mutableStateOf<String?>(null) }
    var updateApkUrl by remember { mutableStateOf<String?>(null) }
    var updateApkSha256 by remember { mutableStateOf<String?>(null) }
    var updateApkSize by remember { mutableStateOf(0L) }
    var downloadedUpdatePath by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        Thread {
            runCatching { cleanupStaleLauncherTemporaryFiles(context) }
            runCatching { cleanupInstalledUpdateApk(context) }
            val result = try {
                checkLatestVersion()
            } catch (e: Exception) {
                UpdateInfo("Не удалось проверить обновления: ${errorText(e)}", null, null, 0L)
            }
            activity.runOnUiThread {
                versionStatus = result.status
                releaseUrl = result.releaseUrl
                updateApkUrl = result.apkUrl
                updateApkSha256 = result.expectedSha256
                updateApkSize = result.apkSize
            }
        }.start()
    }

    val devices = remember {
        mutableStateListOf<TvDevice>().apply {
            addAll(loadDevices(context))
        }
    }

    val history = remember {
        mutableStateListOf<String>().apply {
            addAll(loadHistory(context))
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        selectedUri = uri
        selectedName = uri?.lastPathSegment ?: "APK не выбран"
    }

    val settingsBackupExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destinationUri ->
        if (destinationUri != null) {
            try {
                context.contentResolver.openOutputStream(destinationUri)?.bufferedWriter()?.use {
                    it.write(exportAppSettings(context))
                } ?: throw Exception("Не удалось создать файл")
                status = "Резервная копия настроек сохранена"
            } catch (e: Exception) {
                status = "Ошибка экспорта настроек: ${errorText(e)}"
            }
        }
    }

    val corruptJournalExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destinationUri ->
        if (destinationUri != null) {
            try {
                val rawJournal = prefs(context).getString("cleanup_operation_journal", null)
                    ?: throw Exception("Исходный журнал отсутствует")
                context.contentResolver.openOutputStream(destinationUri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(rawJournal)
                } ?: throw Exception("Не удалось создать файл")
                status = "Исходный журнал сохранён без изменений"
            } catch (e: Exception) {
                status = "Ошибка экспорта журнала: ${errorText(e)}"
            }
        }
    }

    val cleanupHistoryExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destinationUri ->
        if (destinationUri != null) {
            try {
                val archive = JSONArray().apply {
                    cleanupHistory.forEach { entry ->
                        put(JSONObject()
                            .put("createdAt", entry.createdAt)
                            .put("deviceIdentity", entry.deviceIdentity)
                            .put("plannedCount", entry.plannedCount)
                            .put("changedPackages", JSONArray(entry.changedPackages))
                            .put("baselineDisabledCount", entry.baselineDisabledCount)
                            .put("outcome", entry.outcome))
                    }
                }
                val document = JSONObject()
                    .put("format", "tv-apk-installer-cleanup-history")
                    .put("version", 1)
                    .put("exportedAt", System.currentTimeMillis())
                    .put("operations", archive)
                context.contentResolver.openOutputStream(destinationUri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(document.toString(2))
                } ?: throw Exception("Не удалось создать файл")
                status = "История очистки экспортирована (${cleanupHistory.size} операций)"
            } catch (e: Exception) {
                status = "Ошибка экспорта истории: ${errorText(e)}"
            }
        }
    }


    val maintenanceRunHistoryExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destinationUri ->
        if (destinationUri != null) {
            try {
                val entries = JSONArray().apply {
                    maintenanceRunHistory.forEach { entry ->
                        put(JSONObject().put("createdAt", entry.createdAt).put("deviceIdentity", entry.deviceIdentity)
                            .put("memoryBefore", entry.memoryBefore).put("memoryAfter", entry.memoryAfter)
                            .put("storageBefore", entry.storageBefore).put("storageAfter", entry.storageAfter)
                            .put("storageAvailableBytesBefore", entry.storageAvailableBytesBefore).put("storageAvailableBytesAfter", entry.storageAvailableBytesAfter)
                            .put("cacheTrimAttempted", entry.cacheTrimAttempted).put("cacheTrimOutcome", entry.cacheTrimOutcome)
                            .put("detectedCandidates", entry.detectedCandidates).put("approvedCandidates", entry.approvedCandidates)
                            .put("reviewCandidates", entry.reviewCandidates).put("blockedCandidates", entry.blockedCandidates)
                            .put("warnings", JSONArray(entry.warnings))
                            .put("warningsBefore", JSONArray(entry.warningsBefore))
                            .put("cleanupOutcome", entry.cleanupOutcome)
                            .put("changedPackages", JSONArray(entry.changedPackages))
                            .put("launcherInstallOutcome", entry.launcherInstallOutcome))
                    }
                }
                val document = JSONObject().put("format", "tv-apk-installer-maintenance-history")
                    .put("version", 1).put("exportedAt", System.currentTimeMillis()).put("runs", entries)
                context.contentResolver.openOutputStream(destinationUri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(document.toString(2))
                } ?: throw Exception("Не удалось создать файл")
                status = "История обслуживания экспортирована (${maintenanceRunHistory.size} запусков)"
            } catch (e: Exception) { status = "Ошибка экспорта истории обслуживания: ${errorText(e)}" }
        }
    }

    val corruptMaintenanceHistoryExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destinationUri ->
        if (destinationUri != null) {
            try {
                val rawHistory = prefs(context).getString("maintenance_run_history", null)
                    ?: throw Exception("Исходная история больше не найдена")
                context.contentResolver.openOutputStream(destinationUri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(rawHistory)
                } ?: throw Exception("Не удалось создать файл")
                status = "Исходная повреждённая история экспортирована без изменений"
            } catch (e: Exception) {
                status = "Ошибка экспорта исходной истории: ${errorText(e)}"
            }
        }
    }

    val settingsBackupImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) {
            try {
                val json = context.contentResolver.openInputStream(sourceUri)?.let { readBoundedUtf8(it, 4 * 1024 * 1024) }
                    ?: throw Exception("Не удалось прочитать файл")
                importAppSettings(context, json)
                status = "Настройки восстановлены. Перезапускаю приложение..."
                activity.recreate()
            } catch (e: Exception) {
                status = "Ошибка восстановления: ${errorText(e)}"
            }
        }
    }



    fun runTask(
        action: () -> String,
        onFinished: (String) -> Unit = {}
    ) {
        if (busy) return
        busy = true

        Thread {
            val result = try {
                action()
            } catch (e: Exception) {
                "Ошибка: ${errorText(e)}"
            }

            activity.runOnUiThread {
                status = result
                maintenanceProgress = ""
                busy = false
                onFinished(result)
            }
        }.start()
    }

    fun updateMaintenanceProgress(message: String) {
        activity.runOnUiThread { maintenanceProgress = message }
    }

    fun runAutomaticTvMaintenance() {
        // Re-check the recovery gate at the action boundary; the disabled dashboard
        // button is only a UI affordance and must not be the sole safety check.
        if (!MaintenanceDashboardPolicy.canStartMaintenance(
                busy = busy,
                cleanupJournalCorrupt = hasCorruptCleanupJournal(context),
                hasPendingCleanupJournal = loadCleanupJournal(context) != null
            )
        ) {
            cleanupJournalCorrupt = hasCorruptCleanupJournal(context)
            cleanupJournal = loadCleanupJournal(context)
            status = if (cleanupJournalCorrupt) {
                "Обслуживание заблокировано: сначала проверь повреждённый журнал восстановления."
            } else {
                "Обслуживание заблокировано: сначала заверши проверку или восстановление предыдущей операции."
            }
            return
        }
        val host = ip.trim()
        val adbPort = port.toIntOrNull()
        val requestedPort = adbPort?.takeIf { it in 1..65535 } ?: 5555
        val progressTracker = MaintenanceProgressTracker()
        maintenanceHistorySavedForCurrentRun = false
        maintenanceProgress = progressTracker.advance(MaintenanceStage.CONNECTING)
        runTask({
            // First probe the remembered endpoint. If it is stale or the TV changed
            // address, discover the single unambiguous ADB device and continue in
            // this same maintenance run instead of asking the user to reconnect.
            val target = if (host.isNotBlank()) {
                runCatching {
                    Dadb.create(host, requestedPort, getAdbKey(context)).use { }
                    TvDevice(tvName.ifBlank { "Android TV" }, host, requestedPort)
                }.getOrElse {
                    val found = discoverAdbDevices(context)
                    TvAutomationEngine.uniqueDiscoveredDevice(found) ?: run {
                        activity.runOnUiThread {
                            discoveredDevices = found
                            pendingMaintenanceAfterDeviceSelection = found.size > 1
                            if (found.size > 1) activeSection = "wifi"
                        }
                        throw Exception(
                            if (found.isEmpty()) "Сохранённый адрес ТВ недоступен, а автопоиск не нашёл устройство. Включи ADB по сети."
                            else "Найдено несколько ТВ. Выбери нужное устройство по IP — обслуживание продолжится автоматически."
                        )
                    }
                }
            } else {
                val found = discoverAdbDevices(context)
                TvAutomationEngine.uniqueDiscoveredDevice(found) ?: run {
                    activity.runOnUiThread {
                        discoveredDevices = found
                        pendingMaintenanceAfterDeviceSelection = found.size > 1
                        if (found.size > 1) activeSection = "wifi"
                    }
                    throw Exception(
                        if (found.isEmpty()) "Автопоиск не нашёл Android TV. Включи ADB по сети."
                        else "Найдено несколько ТВ. Выбери нужное устройство по IP — обслуживание продолжится автоматически."
                    )
                }
            }
            settings.edit().putString("ip", target.ip).putString("port", target.port.toString()).apply()
            activity.runOnUiThread {
                tvName = target.name
                ip = target.ip
                port = target.port.toString()
                discoveredDevices = emptyList()
            }
            connectWithRetry(context, target.ip, target.port) { adb ->
                updateMaintenanceProgress(progressTracker.advance(MaintenanceStage.IDENTIFYING))
                val details = readTvDetails(adb)
                val platform = TvPlatformClassifier.classify(readTvPlatformSignals(adb))
                require(platform == TvPlatformKind.ANDROID_TV || platform == TvPlatformKind.GOOGLE_TV) {
                    when (platform) {
                        TvPlatformKind.FIRE_TV -> "Обслуживание остановлено: Fire OS не входит в целевую платформу Android TV / Google TV."
                        else -> "Обслуживание остановлено: тип Android TV / Google TV не подтверждён. Никакие действия очистки не выполнялись."
                    }
                }
                updateMaintenanceProgress(progressTracker.advance(MaintenanceStage.DIAGNOSTICS))
                var diagnosticsSnapshot = readTvDiagnostics(adb)
                var healthAssessment = TvAutomationEngine.assessHealth(diagnosticsSnapshot)
                val healthBeforeMaintenance = healthAssessment
                val storageSnapshotBefore = runCatching { readDataStorageSnapshot(adb) }.getOrNull()
                val deviceIdentityForHistory = runCatching { readTvIdentity(adb) }.getOrDefault("неизвестно")
                updateMaintenanceProgress(progressTracker.advance(MaintenanceStage.CACHE_POLICY))
                var cacheTrimWasAttempted = false
                val autoCacheTrimEnabledNow = settings.getBoolean("auto_cache_trim", false)
                val autoCacheTrimMessage = if (TvAutomationEngine.shouldAutomaticallyTrimCache(
                        autoCacheTrimEnabledNow,
                        healthAssessment.dataUsedPercent
                    )
                ) {
                    cacheTrimWasAttempted = true
                    val trimAttempt = runCatching { trimTvApplicationCaches(adb) }
                    if (trimAttempt.isSuccess) {
                        val refreshed = runCatching { readTvDiagnostics(adb) }
                        if (refreshed.isSuccess) {
                            diagnosticsSnapshot = refreshed.getOrThrow()
                            healthAssessment = TvAutomationEngine.assessHealth(diagnosticsSnapshot)
                        }
                        "Автоматическая очистка кэша: ${trimAttempt.getOrThrow()}" +
                            if (refreshed.isFailure) " Повторная диагностика недоступна: ${errorText(refreshed.exceptionOrNull()!!)}" else ""
                    } else {
                        "Автоматическая очистка кэша не выполнена: ${errorText(trimAttempt.exceptionOrNull()!!)}"
                    }
                } else if (autoCacheTrimEnabledNow && healthAssessment.dataUsedPercent == null) {
                    "Автоматическая очистка кэша пропущена: нет достоверных данных о заполнении /data."
                } else ""
                updateMaintenanceProgress(progressTracker.advance(MaintenanceStage.APP_SCAN))
                val compatibility = readTvCompatibilityReport(adb)
                val disableSupported = readPackageDisableCapability(adb)
                val users = readUserPackages(adb)
                val installed = readAllPackages(adb)
                val disabled = readDisabledPackages(adb)
                val profileMatch = matchTvModelProfile(details, tvModelProfiles, packageFacts)
                val profile = profileMatch?.profile
                // Automatically apply this exact TV profile's key rules when Launcher is installed.
                val remoteKeySetup = applyProfileRemoteKeyMappingsIfAvailable(context, adb, profile)
                val candidates = findCleanupCandidates(installed, packageFacts, profile).toSet()
                val bundledAdAndTrackingPackages = packageFacts.values.asSequence()
                    .filter { it.category.equals("ads", ignoreCase = true) || it.category.equals("tracking", ignoreCase = true) }
                    .map { it.packageName }
                    .toSet()
                val rememberedDeviceApprovals = runCatching {
                    settings.getStringSet(
                        TvAutomationEngine.cleanupApprovalPreferenceKey(deviceIdentityForHistory),
                        emptySet()
                    )?.toSet().orEmpty()
                }.getOrDefault(emptySet())
                val approved = TvAutomationEngine.automaticallyApprovedPackages(
                    packageReviewFlags = profile?.packages?.mapValues { it.value.ask }.orEmpty(),
                    trustedProfile = profile?.automaticDisableTrusted == true,
                    knownGlobalPackages = bundledAdAndTrackingPackages + rememberedDeviceApprovals
                )
                val protected = installed.filter { isProtectedSystemPackage(it) }.toSet()
                updateMaintenanceProgress(progressTracker.advance(MaintenanceStage.PLAN))
                val plan = TvAutomationEngine.buildPlan(
                    installedPackages = installed.toSet(),
                    disabledPackages = disabled,
                    detectedCandidates = candidates,
                    profileApprovedPackages = approved,
                    protectedPackages = protected,
                    neverDisablePackages = profile?.neverDisable ?: emptySet()
                )

                val storageSnapshotAfter = runCatching { readDataStorageSnapshot(adb) }.getOrNull()
                val cacheTrimOutcome = when {
                    !cacheTrimWasAttempted -> if (autoCacheTrimEnabledNow) "Пропущено: порог или достоверные данные не достигнуты" else "Выключено пользователем"
                    autoCacheTrimMessage.contains("не выполнена", ignoreCase = true) -> autoCacheTrimMessage
                    else -> autoCacheTrimMessage.ifBlank { "Команда выполнена; состояние перепроверено" }
                }
                val historyEntry = MaintenanceRunHistoryEntry(
                    createdAt = System.currentTimeMillis(), deviceIdentity = deviceIdentityForHistory,
                    memoryBefore = healthBeforeMaintenance.memoryAvailablePercent,
                    memoryAfter = healthAssessment.memoryAvailablePercent,
                    storageBefore = healthBeforeMaintenance.dataUsedPercent,
                    storageAfter = healthAssessment.dataUsedPercent,
                    storageAvailableBytesBefore = storageSnapshotBefore?.availableBytes,
                    storageAvailableBytesAfter = storageSnapshotAfter?.availableBytes,
                    cacheTrimAttempted = cacheTrimWasAttempted, cacheTrimOutcome = cacheTrimOutcome,
                    detectedCandidates = plan.detectedCount, approvedCandidates = plan.approvedCount,
                    reviewCandidates = plan.reviewCount, blockedCandidates = plan.blockedCount,
                    warnings = healthAssessment.warnings,
                    warningsBefore = healthBeforeMaintenance.warnings
                )
                updateMaintenanceProgress(progressTracker.advance(MaintenanceStage.REPORT))
                val historySaved = appendMaintenanceRunHistory(context, historyEntry)
                val report = buildString {
                    appendLine(MaintenanceReportStatus.title(historySaved))
                    if (!historySaved) {
                        appendLine("⚠ Не удалось сохранить запись в истории обслуживания.")
                        if (installLauncherAfterMaintenance) {
                            appendLine("Launcher не установлен: запись диагностики не удалось сохранить в истории обслуживания. Проверь историю и повтори запуск.")
                        }
                    }
                    appendLine("Модель/профиль: ${profile?.id ?: "точный профиль не найден"}")
                    remoteKeySetup?.let { appendLine(it) }
                    appendLine("Установлено пакетов: ${installed.size}; пользовательских: ${users.size}")
                    appendLine()
                    appendLine("ДИАГНОСТИКА СОСТОЯНИЯ ТВ")
                    appendLine(diagnosticsSnapshot)
                    appendLine()
                    if (autoCacheTrimMessage.isNotBlank()) appendLine(autoCacheTrimMessage)
                    appendLine("ОЦЕНКА РЕСУРСОВ: ${healthAssessment.summary}")
                    appendLine("Очистка кэша: $cacheTrimOutcome")
                    healthAssessment.memoryAvailablePercent?.let {
                        appendLine("Доступно RAM: ${healthBeforeMaintenance.memoryAvailablePercent?.let { before -> "$before% → $it% (${formatPercentDelta(before, it)})" } ?: "$it%"}")
                    }
                    healthAssessment.dataUsedPercent?.let {
                        appendLine("Занято /data: ${healthBeforeMaintenance.dataUsedPercent?.let { before -> "$before% → $it% (${formatPercentDelta(before, it)})" } ?: "$it%"}")
                    }
                    appendLine(
                        "Свободное место /data: " +
                            "${storageSnapshotBefore?.availableBytes?.let { String.format(java.util.Locale.getDefault(), "%.1f МБ", it / 1048576.0) } ?: "н/д"} → " +
                            "${storageSnapshotAfter?.availableBytes?.let { String.format(java.util.Locale.getDefault(), "%.1f МБ", it / 1048576.0) } ?: "н/д"} " +
                            "(${TvAutomationEngine.formatStorageDelta(storageSnapshotBefore?.availableBytes, storageSnapshotAfter?.availableBytes)})"
                    )
                    healthAssessment.uptimeDays?.let { appendLine("Время без перезагрузки: $it дн.") }
                    healthAssessment.warnings.forEach { appendLine("⚠ $it") }
                    appendLine("Уже отключено: ${disabled.size}")
                    appendLine("Кандидатов по справочнику: ${plan.detectedCount}")
                    appendLine("Безопасно разрешено точным профилем: ${plan.approvedCount}")
                    appendLine("Требуют ручной оценки: ${plan.reviewCount}")
                    if (plan.reviewPackages.isNotEmpty()) {
                        appendLine("Доступны для ручного выбора в разделе управления приложениями:")
                        plan.reviewPackages.forEach { appendLine("• $it") }
                    }
                    appendLine("Защищено или исключено: ${plan.blockedCount}")
                    appendLine("Отключение пакетов: ${if (disableSupported) "поддерживается" else "не подтверждено — действия заблокированы"}")
                    if (plan.safeToDisable.isEmpty()) appendLine("Автоматических изменений не предложено.")
                    else appendLine("Подготовлен предварительный план из ${plan.safeToDisable.size} пакетов. Ничего ещё не изменено.")
                }
                updateMaintenanceProgress(progressTracker.advance(MaintenanceStage.REVIEW_READY))
                activity.runOnUiThread {
                    tvDetails = details
                    diagnostics = diagnosticsSnapshot
                    dataStorageUsedPercent = healthAssessment.dataUsedPercent
                    tvCompatibilityReport = compatibility
                    packageDisableSupported = disableSupported
                    userPackages = users
                    allPackages = installed
                    disabledOnDevice = disabled
                    selectedCleanupPackages = if (disableSupported) plan.safeToDisable else emptySet()
                    automationReport = report
                    maintenanceDeviceIdentityForLauncher = deviceIdentityForHistory
                    maintenanceHistorySavedForCurrentRun = historySaved
                    maintenanceRunHistory = loadMaintenanceRunHistory(context)
                                                maintenanceHistoryCorrupt = MaintenanceHistoryWritePolicy.isCorrupt(prefs(context).getString("maintenance_run_history", null))
                    pendingCleanupPackages = if (disableSupported) plan.safeToDisable.toList() else emptyList()
                    pendingCleanupAutoExecute = disableSupported &&
                        TvAutomationEngine.shouldAutoExecuteApprovedCleanup(
                            safePackages = plan.safeToDisable
                        )
                    // Keep optional cache trimming separate from package cleanup consent.
                    // When safe packages exist, run them now and leave cache trim as a separate opt-in.
                    pendingCombinedCacheTrim = plan.safeToDisable.isEmpty() &&
                        !cacheTrimWasAttempted &&
                        healthAssessment.dataUsedPercent?.let { it >= 90 } == true
                    // The user's one-button action authorizes only the pre-approved package plan.
                    // New / review-only packages never enter safeToDisable and remain untouched.
                    // Review-only candidates are shown in the report but are not part of
                    // the one-button approved plan. They must not prevent the bundled
                    // Launcher/Curtain APKs from being installed after the TV scan.
                    val hasPendingCleanupWork =
                        CombinedMaintenanceLauncherPolicy.requiresCleanupBeforeLauncherInstall(
                            disableSupported = disableSupported,
                            approvedPackageCount = plan.safeToDisable.size,
                            pendingCacheTrim = pendingCombinedCacheTrim
                        )
                    if (hasPendingCleanupWork) {
                        showSettings = false
                        activeSection = "clean"
                    } else if (installLauncherAfterMaintenance) {
                        if (historySaved) {
                            maintenanceReadyToInstallLauncher = true
                        } else {
                            installLauncherAfterMaintenance = false
                            maintenanceReadyToInstallLauncher = false
                            // The returned report already contains the history failure and install-block reason.
                        }
                    }
                }
                report
            }
        }, onFinished = { result ->
            if (result.startsWith("Ошибка:") && !pendingMaintenanceAfterDeviceSelection) {
                installLauncherAfterMaintenance = false
                maintenanceReadyToInstallLauncher = false
            }
        })
    }

    val restorePointJsonExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destinationUri ->
        if (destinationUri != null) {
            try {
                val json = buildRestorePointBackupJson(
                    fingerprint = restorePointDeviceFingerprint ?: throw Exception("Создай точку заново"),
                    userDisabled = restorePoint,
                    managedUsers = restorePointManagedUserPackages,
                    managedSystems = restorePointManagedSystemPackages,
                    autoStartComponents = restorePointAutoStartComponents
                )
                context.contentResolver.openOutputStream(destinationUri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(json)
                } ?: throw Exception("Не удалось создать файл")
                status = "Точка восстановления экспортирована в JSON"
            } catch (e: Exception) {
                status = "Ошибка экспорта точки: ${errorText(e)}"
            }
        }
    }

    val restorePointJsonImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) {
            try {
                val json = context.contentResolver.openInputStream(sourceUri)?.let { readBoundedUtf8(it, 2 * 1024 * 1024) }
                    ?: throw Exception("Не удалось прочитать файл")
                val point = parseRestorePointBackup(json)
                restorePoint = point.userDisabled
                restorePointManagedUserPackages = point.managedUsers
                restorePointManagedSystemPackages = point.managedSystems
                restorePointAutoStartComponents = point.autoStartComponents
                restorePointDeviceFingerprint = point.fingerprint
                restorePointSchemaVersion = 2
                restorePointExists = true
                settings.edit()
                    .putStringSet("restore_point_user_disabled", point.userDisabled)
                    .putStringSet("restore_point_managed_user_packages", point.managedUsers)
                    .putStringSet("restore_point_managed_system_packages", point.managedSystems)
                    .putStringSet("restore_point_autostart_components", point.autoStartComponents)
                    .putString("restore_point_device_fingerprint", point.fingerprint)
                    .putInt("restore_point_schema_version", 2)
                    .putBoolean("restore_point_exists", true)
                    .apply()
                status = "Точка импортирована. При восстановлении будет проверена модель и прошивка телевизора."
            } catch (e: Exception) {
                status = "Ошибка импорта точки: ${errorText(e)}"
            }
        }
    }

    val portableRestoreBundleExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { destinationUri ->
        val bundle = pendingPortableRestoreBundle
        if (destinationUri != null && bundle != null) {
            try {
                context.contentResolver.openOutputStream(destinationUri)?.use { it.write(bundle) }
                    ?: throw Exception("Не удалось создать ZIP-файл")
                status = "ZIP-архив точки восстановления сохранён. Внутри есть JSON, Bash и PowerShell сценарии."
            } catch (e: Exception) {
                status = "Ошибка экспорта ZIP: ${errorText(e)}"
            }
        }
        pendingPortableRestoreBundle = null
    }

    val portableRestoreBundleImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) {
            try {
                val bytes = context.contentResolver.openInputStream(sourceUri)?.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= 8 * 1024 * 1024) { "ZIP-файл превышает допустимый размер 8 МБ" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                } ?: throw Exception("Не удалось прочитать ZIP-файл")
                val bundle = parsePortableRestoreBundleZip(bytes)
                val point = bundle.point
                restorePoint = point.userDisabled
                restorePointManagedUserPackages = point.managedUsers
                restorePointManagedSystemPackages = point.managedSystems
                restorePointAutoStartComponents = point.autoStartComponents
                restorePointDeviceFingerprint = point.fingerprint
                restorePointSchemaVersion = 2
                restorePointExists = true
                settings.edit()
                    .putStringSet("restore_point_user_disabled", point.userDisabled)
                    .putStringSet("restore_point_managed_user_packages", point.managedUsers)
                    .putStringSet("restore_point_managed_system_packages", point.managedSystems)
                    .putStringSet("restore_point_autostart_components", point.autoStartComponents)
                    .putString("restore_point_device_fingerprint", point.fingerprint)
                    .putInt("restore_point_schema_version", 2)
                    .putBoolean("restore_point_exists", true)
                    .apply()
                status = "ZIP проверен по SHA-256. Точка импортирована; модель и прошивка будут проверены перед восстановлением."
            } catch (e: Exception) {
                status = "Ошибка импорта ZIP: ${errorText(e)}"
            }
        }
    }

    val portableRestoreScriptExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/x-shellscript")
    ) { destinationUri ->
        val script = pendingPortableRestoreScript
        if (destinationUri != null && script != null) {
            try {
                context.contentResolver.openOutputStream(destinationUri)?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(script)
                } ?: throw Exception("Не удалось создать файл")
                status = "Переносимый сценарий восстановления сохранён."
            } catch (e: Exception) {
                status = "Ошибка экспорта сценария: ${errorText(e)}"
            }
        }
        pendingPortableRestoreScript = null
    }

    val launcherConfigExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { destinationUri ->
        val content = pendingLauncherConfigExport
        if (destinationUri != null && content != null) {
            try {
                val output = context.contentResolver.openOutputStream(destinationUri)
                    ?: throw Exception("Не удалось открыть файл для записи")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                status = "Конфигурация Clean Your TV сохранена."
            } catch (e: Exception) {
                status = "Ошибка сохранения конфигурации: ${errorText(e)}"
            }
        }
        pendingLauncherConfigExport = null
    }

    val launcherConfigImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) {
            val host = ip.trim()
            val p = port.toIntOrNull()
            if (host.isBlank() || p == null || p !in 1..65535) {
                status = "Проверь IP и порт ADB"
            } else runTask({
                val input = context.contentResolver.openInputStream(sourceUri)
                    ?: throw Exception("Не удалось открыть JSON-файл")
                val jsonText = readBoundedUtf8(input, 1024 * 1024)
                val config = JSONObject(jsonText)
                require(config.length() > 0) { "Конфигурация пустая" }
                connectWithRetry(context, host, p) { adb ->
                    val restart = writeLauncherConfig(adb, config)
                    "Конфигурация Clean Your TV восстановлена. $restart"
                }
            })
        }
    }

    val launcherBackupExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { destinationUri ->
        val file = pendingLauncherBackupFile
        if (destinationUri != null && file != null) {
            try {
                val expectedLength = file.length()
                val expectedDigest = sha256BackupFile(file)
                val output = context.contentResolver.openOutputStream(destinationUri)
                    ?: throw Exception("Не удалось открыть ZIP-файл для записи")
                file.inputStream().use { input -> output.use { input.copyTo(it) } }
                val savedDigest = context.contentResolver.openInputStream(destinationUri)?.use { sha256BackupStream(it) }
                    ?: throw Exception("Не удалось повторно открыть сохранённую ZIP-копию для проверки")
                require(file.length() == expectedLength && savedDigest.contentEquals(expectedDigest)) {
                    "Сохранённый ZIP-архив отличается от исходной резервной копии. Проверь место сохранения."
                }
                status = buildString {
                    append("Резервная копия сохранена: config.json")
                    if (pendingLauncherBackupHasWallpaper) append(", текущие обои")
                    else append("; обои не удалось прочитать с телевизора")
                    if (pendingLauncherBackupCollectionCount > 0) append(", коллекция обоев: $pendingLauncherBackupCollectionCount")
                    append(".")
                }
            } catch (e: Exception) {
                status = "Ошибка сохранения ZIP: ${errorText(e)}"
            }
        } else {
            status = "Сохранение резервной копии отменено."
        }
        file?.delete()
        pendingLauncherBackupFile = null
        pendingLauncherBackupHasWallpaper = false
        pendingLauncherBackupCollectionCount = 0
    }

    val launcherBackupImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) {
            val host = ip.trim()
            val p = port.toIntOrNull()
            if (host.isBlank() || p == null || p !in 1..65535) {
                status = "Проверь IP и порт ADB"
            } else runTask({
                connectWithRetry(context, host, p) { adb ->
                    restoreLauncherBackup(context, sourceUri, adb)
                }
            })
        }
    }

    val wallpaperCollectionPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { selectedUris ->
        if (selectedUris.isNotEmpty()) {
            val host = ip.trim()
            val p = port.toIntOrNull()
            if (host.isBlank() || p == null || p !in 1..65535) {
                status = "Проверь IP и порт ADB"
            } else runTask({
                val files = copyLauncherWallpaperUris(context, selectedUris)
                settings.edit()
                    .putInt("launcher_wallpaper_rotation_minutes", launcherWallpaperRotationMinutes)
                    .putString("launcher_wallpaper_order", launcherWallpaperOrder)
                    .apply()
                connectWithRetry(context, host, p) { adb ->
                    uploadWallpaperCollection(adb, files, launcherWallpaperRotationMinutes, launcherWallpaperOrder)
                }
            })
        }
    }

    val customWallpaperPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) {
            runTask({
                val file = prepareCustomWallpaper(context, sourceUri)
                val name = context.contentResolver.query(sourceUri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: "Собственные обои"
                activity.runOnUiThread {
                    customWallpaperFile = file
                    customWallpaperName = name
                }
                "Изображение подготовлено: $name (${file.length() / 1024} КБ). Теперь можно применить его к Launcher."
            })
        }
    }

    val undoBackupExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { destinationUri ->
        val source = pendingUndoBackupExport
        pendingUndoBackupExport = null
        if (destinationUri != null && source != null) {
            runTask({
                context.contentResolver.openOutputStream(destinationUri)?.use { output ->
                    source.inputStream().use { input -> input.copyTo(output) }
                } ?: throw Exception("Не удалось экспортировать ZIP-файл")
                "Резервная копия " + undoBackupPackage(source) + " экспортирована"
            })
        }
    }

    val recoveryApkExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
    ) { destinationUri ->
        val entry = pendingRecoveryExport
        pendingRecoveryExport = null
        if (destinationUri != null && entry != null) {
            runTask({
                val source = entry.file.canonicalFile
                val root = context.filesDir.canonicalFile
                val parent = source.parentFile
                require(parent != null && parent.parentFile == root &&
                    parent.name == entry.folder &&
                    parent.name.matches(Regex("(?:catalog|cleanyourtv)-recovery-\\d+")) &&
                    source.isFile && source.extension.equals("apk", true)) {
                    "Путь аварийной копии не прошёл проверку"
                }
                require(verifyRecoveryFileUnchanged(entry, source)) {
                    "APK изменён или повреждён; экспорт отменён"
                }
                context.contentResolver.openOutputStream(destinationUri)?.use { output ->
                    source.inputStream().buffered().use { input -> input.copyTo(output) }
                    output.flush()
                } ?: throw Exception("Не удалось сохранить APK")
                // Read the saved document back: a successful write alone does not prove
                // that a cloud/document provider stored the complete, unchanged APK.
                val exportedDigest = MessageDigest.getInstance("SHA-256")
                var exportedBytes = 0L
                context.contentResolver.openInputStream(destinationUri)?.buffered()?.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        exportedBytes += count
                        require(exportedBytes <= entry.sizeBytes) {
                            "Экспортированный APK больше исходной копии; проверка не пройдена"
                        }
                        exportedDigest.update(buffer, 0, count)
                    }
                } ?: throw Exception("Не удалось повторно прочитать сохранённый APK для проверки")
                val exportedSha256 = exportedDigest.digest().joinToString("") { "%02x".format(it) }
                require(exportedBytes == entry.sizeBytes && exportedSha256.equals(entry.sha256, true)) {
                    "Проверка экспортированного APK не пройдена: размер или SHA-256 не совпадает"
                }
                "APK ${entry.packageName} versionCode ${entry.versionCode} экспортирован и повторно проверен по размеру и SHA-256"
            })
        }
    }

    val backupRestorePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) pendingRestoreUri = sourceUri
    }

    val backupSaver = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { destinationUri ->
        if (destinationUri != null) {
            val host = ip.trim()
            val p = port.toIntOrNull()
            if (host.isBlank() || p == null || p !in 1..65535) {
                status = "Сначала укажи IP и порт ADB"
            } else {
                runTask({
                    val archivePath = connectWithRetry(context, host, p) { adb ->
                        createTvBackup(adb, context).absolutePath
                    }
                    val archive = File(archivePath)
                    try {
                        val report = ZipInputStream(archive.inputStream().buffered()).use { zip ->
                            var found: String? = null
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                if (entry.name == "backup-report.txt") {
                                    found = zip.readBytes().toString(Charsets.UTF_8)
                                    break
                                }
                            }
                            found
                        } ?: throw Exception("В ZIP отсутствует отчёт о резервной копии")
                        context.contentResolver.openOutputStream(destinationUri)?.use { output ->
                            archive.inputStream().use { input -> input.copyTo(output) }
                        } ?: throw Exception("Не удалось сохранить ZIP-файл")

                        val saved = Regex("Сохранено APK-файлов: (\\d+)").find(report)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val failed = Regex("Ошибок по приложениям: (\\d+)").find(report)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val total = Regex("Всего пользовательских приложений: (\\d+)").find(report)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        if (failed == 0) {
                            "Резервная копия сохранена полностью. Приложений: $total, APK-файлов: $saved."
                        } else {
                            val details = report.substringAfter("\n\n", "").take(1200)
                            "Сохранена ЧАСТИЧНАЯ копия. Приложений: $total, APK-файлов: $saved, с ошибками: $failed. Проверь backup-report.txt в ZIP.\n$details"
                        }
                    } finally {
                        archive.delete()
                    }
                })
            }
        }
    }


    val installCleanYourTvModules: () -> Unit = {
        val host = ip.trim()
        val p = port.toIntOrNull()
        if (host.isBlank() || p == null || p !in 1..65535) {
            status = "Сначала укажи IP и порт ADB и подключись к телевизору"
        } else {
            runTask({
                data class VerifiedCleanModule(
                    val file: File,
                    val packageName: String,
                    val versionName: String,
                    val versionCode: Long,
                    val minSdk: Int,
                    val abis: Set<String>,
                    val signerSha256: String
                )

                // Проверяем оба APK полностью до первого изменения на телевизоре.
                // Assets поставляются CI из закреплённого upstream v0.4.8 и сверяются
                // по размеру, SHA-256, package name и сертификату разработчика.
                fun preparePinnedModule(
                    assetName: String,
                    outputName: String,
                    expectedSize: Long,
                    expectedSha256: String,
                    expectedPackage: String,
                    expectedSignerSha256: String
                ): VerifiedCleanModule {
                    val outputFile = File(context.cacheDir, outputName)
                    context.assets.open("cleanyourtv-modules/$assetName").use { input ->
                        outputFile.outputStream().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                require(total <= expectedSize) {
                                    "Файл $assetName превышает доверенный размер. Установка отменена."
                                }
                                output.write(buffer, 0, count)
                            }
                            output.flush()
                        }
                    }
                    require(outputFile.length() == expectedSize) {
                        "Размер модуля $assetName не совпадает с доверенным значением"
                    }
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(outputFile.readBytes())
                        .joinToString("") { "%02x".format(it) }
                    require(digest.equals(expectedSha256, ignoreCase = true)) {
                        "Проверка SHA-256 не пройдена для $assetName. Установка отменена."
                    }

                    val packageInfo = context.packageManager.getPackageArchiveInfo(
                        outputFile.absolutePath,
                        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                        else PackageManager.GET_SIGNATURES
                    ) ?: throw Exception("Android не смог прочитать APK $assetName")
                    require(packageInfo.packageName == expectedPackage) {
                        "Неверный package name у $assetName: ${packageInfo.packageName}"
                    }
                    @Suppress("DEPRECATION")
                    val signatures = if (Build.VERSION.SDK_INT >= 28) {
                        packageInfo.signingInfo?.apkContentsSigners?.toList().orEmpty()
                    } else {
                        packageInfo.signatures?.toList().orEmpty()
                    }
                    val signerDigests = signatures.map { signature ->
                        java.security.MessageDigest.getInstance("SHA-256")
                            .digest(signature.toByteArray())
                            .joinToString("") { "%02x".format(it) }
                    }
                    require(signerDigests.any { it.equals(expectedSignerSha256, ignoreCase = true) }) {
                        "Подпись разработчика $assetName не совпадает с закреплённым сертификатом. Установка отменена."
                    }
                    val versionCode = if (Build.VERSION.SDK_INT >= 28) {
                        packageInfo.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        packageInfo.versionCode.toLong()
                    }
                    val nativeAbis = linkedSetOf<String>()
                    java.util.zip.ZipFile(outputFile).use { apkZip ->
                        val entries = apkZip.entries()
                        while (entries.hasMoreElements()) {
                            val entryName = entries.nextElement().name
                            if (entryName.startsWith("lib/")) {
                                val abi = entryName.removePrefix("lib/").substringBefore('/')
                                if (abi.isNotBlank() && abi != entryName) nativeAbis += abi
                            }
                        }
                    }
                    return VerifiedCleanModule(
                        outputFile,
                        expectedPackage,
                        packageInfo.versionName ?: "неизвестна",
                        versionCode,
                        packageInfo.applicationInfo?.minSdkVersion ?: 1,
                        nativeAbis,
                        expectedSignerSha256
                    )
                }

                val modules = listOf(
                    preparePinnedModule(
                        "cleanyourtv-launcher.apk",
                        "cleanyourtv-launcher.apk",
                        540541L,
                        "9fcc21c0eb81548c2432b3bf89c1d9c6b6ad17dcf7f7fc2e8d90d7ccbea7d60e",
                        "com.gathin.tvhome",
                        "576418154bec6505bfc709ccaa6ae85b6e09d98eb89f4a25147ca1b4b0505132"
                    ),
                    preparePinnedModule(
                        "cleanyourtv-curtain.apk",
                        "cleanyourtv-curtain.apk",
                        65955L,
                        "eb21e112c97121a3ed7f4db1c7fbf2169bc172a14bb3f8ca781079de4651662e",
                        "tv.cleanyour.curtain",
                        "576418154bec6505bfc709ccaa6ae85b6e09d98eb89f4a25147ca1b4b0505132"
                    )
                )

                connectWithRetry(context, host, p) { adb ->
                    val platform = TvPlatformClassifier.classify(readTvPlatformSignals(adb))
                    require(platform == TvPlatformKind.ANDROID_TV || platform == TvPlatformKind.GOOGLE_TV) {
                        "Установка Clean Your TV Launcher разрешена только после подтверждения Android TV / Google TV. Определено: $platform."
                    }
                    val sdkText = readOnlyShellText(adb, "getprop ro.build.version.sdk").trim()
                    val deviceSdk = sdkText.toIntOrNull()
                        ?: throw Exception("Не удалось определить версию Android TV (SDK: $sdkText)")
                    val incompatible = modules.filter { deviceSdk < it.minSdk }
                    require(incompatible.isEmpty()) {
                        "Эта версия Android TV слишком старая для модулей: " +
                            incompatible.joinToString { "${it.packageName} требует Android SDK ${it.minSdk}, на ТВ SDK $deviceSdk" }
                    }
                    val deviceAbiText = retryTvReadOnly { shellText(adb, "getprop ro.product.cpu.abilist").trim() }
                        .ifBlank { retryTvReadOnly { shellText(adb, "getprop ro.product.cpu.abi").trim() } }
                    val deviceAbis = deviceAbiText.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
                    val abiIncompatible = modules.filter { it.abis.isNotEmpty() && it.abis.none { abi -> abi in deviceAbis } }
                    require(abiIncompatible.isEmpty()) {
                        "Архитектура ТВ не поддерживается модулями: " +
                            abiIncompatible.joinToString { "${it.packageName} поддерживает ${it.abis.joinToString()} " } +
                            "(телевизор: ${deviceAbis.joinToString().ifBlank { "не определена" }})."
                    }
                    val storageStatus = requireTvStorageForApk(adb, modules.sumOf { it.file.length() })

                    data class PreviousModuleState(
                        val module: VerifiedCleanModule,
                        val backupApk: File?,
                        val versionCode: Long?,
                        val signerSha256: String?
                    )

                    // Сохраняем прежние APK до установки. Для этих модулей ожидается один APK
                    // на пакет; если устройство сообщает split-набор, не начинаем обновление,
                    // потому что не сможем гарантировать точный откат.
                    val rollbackDir = File(context.cacheDir, "cleanyourtv-rollback-${System.currentTimeMillis()}")
                    require(rollbackDir.mkdirs()) { "Не удалось подготовить резервную папку. Установка отменена." }
                    var keepRollbackFiles = false
                    try {
                        val previousStates = modules.map { module ->
                            // `pm path` exits with code 1 when a package is not installed.
                            // Check Package Manager's package list first; an empty filtered
                            // result is a normal first-install state, not an ADB failure.
                            val matchingInstalledPackages = PackageListParser.parse(
                                shellText(adb, "pm list packages ${module.packageName}")
                            )
                            val pathResult = if (module.packageName in matchingInstalledPackages) {
                                readOnlyShellText(adb, "pm path ${module.packageName}")
                            } else {
                                ""
                            }
                            val remotePaths = pathResult.lineSequence()
                                .map { it.removePrefix("package:").trim() }
                                .filter { it.startsWith("/") && !it.contains("..") }
                                .distinct()
                                .toList()
                            if (remotePaths.isEmpty()) {
                                PreviousModuleState(module, null, null, null)
                            } else {
                                require(remotePaths.size == 1) {
                                    "У ${module.packageName} найдено несколько APK/split-файлов. " +
                                        "Безопасное резервирование такого набора не поддерживается; установка отменена."
                                }
                                val details = readOnlyShellText(adb, "dumpsys package ${module.packageName}")
                                val currentCode = Regex("versionCode=(\\d+)").find(details)
                                    ?.groupValues?.get(1)?.toLongOrNull()
                                    ?: throw Exception("Не удалось безопасно определить установленную версию ${module.packageName}. Установка остановлена.")
                                if (currentCode > module.versionCode) {
                                    throw Exception(
                                        "${module.packageName} на телевизоре новее встроенного модуля " +
                                            "(установлен код $currentCode, встроен ${module.versionCode}). " +
                                            "Чтобы не выполнить откат версии, установка остановлена."
                                    )
                                }
                                val currentSigner = remoteInstalledApkSignerSha256(context, adb, module.packageName)
                                val backup = File(rollbackDir, "${module.packageName.substringAfterLast('.')}.apk")
                                when (val pulled = adb.pull(backup, remotePaths.single())) {
                                    is dadb.SyncResult.Success -> Unit
                                    is dadb.SyncResult.Failure -> throw Exception(
                                        "Не удалось сохранить прежний ${module.packageName}; установка отменена: $pulled"
                                    )
                                }
                                require(backup.isFile && backup.length() in 1..(64L * 1024L * 1024L)) {
                                    "Резервная копия ${module.packageName} неполная или слишком большая."
                                }
                                // Validate the exact file retained for rollback before any
                                // module is changed; a separate signature read from the TV
                                // does not prove that this pulled backup is intact.
                                @Suppress("DEPRECATION")
                                val backupFlags = if (Build.VERSION.SDK_INT >= 28) {
                                    PackageManager.GET_SIGNING_CERTIFICATES
                                } else {
                                    PackageManager.GET_SIGNATURES
                                }
                                val backupInfo = context.packageManager.getPackageArchiveInfo(
                                    backup.absolutePath,
                                    backupFlags
                                ) ?: throw Exception(
                                    "Резервная копия ${module.packageName} не распознана как APK. Установка отменена."
                                )
                                require(backupInfo.packageName == module.packageName) {
                                    "В резервной копии ожидался пакет ${module.packageName}, получен ${backupInfo.packageName}. Установка отменена."
                                }
                                @Suppress("DEPRECATION")
                                val backupSignatures = if (Build.VERSION.SDK_INT >= 28) {
                                    backupInfo.signingInfo?.apkContentsSigners?.toList().orEmpty()
                                } else {
                                    backupInfo.signatures?.toList().orEmpty()
                                }
                                require(backupSignatures.size == 1) {
                                    "Не удалось однозначно проверить сертификат резервной копии ${module.packageName}. Установка отменена."
                                }
                                val backupSigner = MessageDigest.getInstance("SHA-256")
                                    .digest(backupSignatures.single().toByteArray())
                                    .joinToString("") { "%02x".format(it) }
                                require(backupSigner.equals(currentSigner, true)) {
                                    "Подпись резервной копии ${module.packageName} не совпадает с установленной на ТВ. Установка отменена."
                                }
                                @Suppress("DEPRECATION")
                                val backupVersionCode = if (Build.VERSION.SDK_INT >= 28) {
                                    backupInfo.longVersionCode
                                } else {
                                    backupInfo.versionCode.toLong()
                                }
                                require(backupVersionCode == currentCode) {
                                    "Версия резервной копии ${module.packageName} не совпадает с установленной на ТВ. Установка отменена."
                                }
                                PreviousModuleState(module, backup, currentCode, currentSigner)
                            }
                        }

                        try {
                            // Оба APK уже прошли проверки SHA-256, подписи и совместимости.
                            // InstallResult обязателен: нельзя считать неудачную установку успешной.
                            modules.forEach { module ->
                                when (val result = adb.install(module.file, "-r")) {
                                    is InstallResult.Success -> Unit
                                    is InstallResult.Failure -> throw Exception(
                                        "Установка ${module.packageName} не выполнена: ${result.reason}"
                                    )
                                }
                                ensurePackageInstalledForMainUser(adb, module.packageName)
                            }

                            val verification = modules.map { module ->
                                val pathResult = readOnlyShellText(adb, "pm path ${module.packageName}")
                                require(pathResult.contains("package:")) {
                                    "После установки пакет ${module.packageName} не найден: $pathResult"
                                }
                                val details = readOnlyShellText(adb, "dumpsys package ${module.packageName}")
                                val installedCode = Regex("versionCode=(\\d+)").find(details)
                                    ?.groupValues?.get(1)?.toLongOrNull()
                                require(installedCode == module.versionCode) {
                                    "Версия ${module.packageName} после установки не совпадает с проверенным APK."
                                }
                                val installedSigner = remoteInstalledApkSignerSha256(context, adb, module.packageName)
                                require(installedSigner.equals(module.signerSha256, true)) {
                                    "Подпись APK ${module.packageName}, установленного на телевизоре, не совпадает с закреплённым сертификатом."
                                }
                                ensurePackageInstalledForMainUser(adb, module.packageName)
                                "${module.packageName}: ${module.versionName} (код ${module.versionCode}), подпись и user 0 проверены"
                            }
                            val homeKeySetup = runCatching {
                                enableCleanYourTvHomeKeyService(adb)
                            }.getOrElse {
                                "Автовключение HomeKeyService не подтверждено: ${errorText(it)}"
                            }
                            val keyProfile = matchTvModelProfile(
                                readTvDetails(adb), tvModelProfiles, packageFacts
                            )?.profile
                            // Apply profile-specific remote keys immediately after installing Launcher.
                            val remoteKeySetup = applyProfileRemoteKeyMappingsIfAvailable(context, adb, keyProfile)
                            val installedBefore = previousStates.count { it.backupApk != null }
                            "Оба модуля Clean Your TV проверены и установлены. " +
                                verification.joinToString("; ") +
                                ". " + homeKeySetup +
                                (remoteKeySetup?.let { ". ${it}" } ?: "") +
                                ". " + storageStatus +
                                ". Android TV SDK: $deviceSdk; ABI: ${deviceAbis.joinToString().ifBlank { "не определена" }}. " +
                                if (installedBefore == 2) "Обе прежние версии сохранены до успешной проверки." else
                                    "Отсутствующие модули установлены, существующие обновлены."
                        } catch (installError: Exception) {
                            val rollbackErrors = mutableListOf<String>()
                            // Возвращаем оба пакета в исходное состояние, даже если ошибка
                            // возникла при проверке после успешной установки.
                            previousStates.asReversed().forEach { previous ->
                                try {
                                    val backup = previous.backupApk
                                    if (backup == null) {
                                        val result = shellText(adb, "pm uninstall ${previous.module.packageName}")
                                        require(result.contains("Success", ignoreCase = true) ||
                                            result.contains("not installed", ignoreCase = true)) {
                                            "Ответ удаления нового пакета: $result"
                                        }
                                        require(!shellText(adb, "pm path ${previous.module.packageName}").contains("package:")) {
                                            "Новый пакет всё ещё присутствует после отката удаления."
                                        }
                                    } else {
                                        when (val result = adb.install(backup, "-r", "-d")) {
                                            is InstallResult.Success -> Unit
                                            is InstallResult.Failure -> throw Exception(result.reason)
                                        }
                                        val restoredPath = shellText(adb, "pm path ${previous.module.packageName}")
                                        require(restoredPath.contains("package:")) { "Прежний пакет не появился после отката." }
                                        val restoredDetails = shellText(adb, "dumpsys package ${previous.module.packageName}")
                                        val restoredCode = Regex("versionCode=(\\d+)").find(restoredDetails)
                                            ?.groupValues?.get(1)?.toLongOrNull()
                                        require(restoredCode == previous.versionCode) {
                                            "После отката ожидался versionCode ${previous.versionCode}, получен $restoredCode."
                                        }
                                        val restoredSigner = remoteInstalledApkSignerSha256(context, adb, previous.module.packageName)
                                        require(previous.signerSha256 != null && restoredSigner.equals(previous.signerSha256, true)) {
                                            "После отката подпись ${previous.module.packageName} не совпала с сертификатом исходной версии."
                                        }
                                        ensurePackageInstalledForMainUser(adb, previous.module.packageName)
                                    }
                                } catch (rollbackError: Exception) {
                                    rollbackErrors += "${previous.module.packageName}: ${errorText(rollbackError)}"
                                }
                            }
                            var recoveryNote = ""
                            if (rollbackErrors.isNotEmpty()) {
                                val recoveryDir = File(context.filesDir, "cleanyourtv-recovery-${System.currentTimeMillis()}")
                                val backupFiles = previousStates.mapNotNull { it.backupApk }
                                val preserved = preserveRecoveryApks(rollbackDir, recoveryDir, backupFiles)
                                if (preserved) {
                                    recoveryNote = " Резервные APK сохранены и проверены по размеру и SHA-256 в ${recoveryDir.absolutePath} для ручного восстановления."
                                } else if (backupFiles.isEmpty()) {
                                    recoveryNote = " Исходных APK для восстановления не было; повторить неудачное удаление нового пакета можно вручную."
                                } else {
                                    keepRollbackFiles = rollbackDir.exists()
                                    val retainedDir = if (rollbackDir.exists()) rollbackDir else recoveryDir
                                    recoveryNote = " Не удалось подтвердить сохранность резервных APK по размеру и SHA-256. Папка с оставшимися файлами: ${retainedDir.absolutePath}; проверь их перед восстановлением."
                                }
                            }
                            throw Exception(
                                "Установка Clean Your TV не завершилась; выполнена попытка отката к прежнему состоянию. " +
                                    "Причина: ${errorText(installError)}" +
                                    if (rollbackErrors.isEmpty()) " Исходные версии/отсутствие пакетов проверены после отката." else
                                        " Ошибки отката: ${rollbackErrors.joinToString("; ")}." + recoveryNote
                            )
                        }
                    } finally {
                        if (!keepRollbackFiles) rollbackDir.deleteRecursively()
                    }

                }
            }, { result ->
                // A failed rollback may have preserved recovery APKs. Refresh the
                // recovery inventory immediately so the user can export or restore them.
                recoveryApks = listRecoveryApks(context)
                if (pendingLauncherInstallHistoryUpdate) {
                    val identity = maintenanceDeviceIdentityForLauncher
                    if (identity != null) {
                        val installFailed = result.startsWith("Ошибка:")
                        val outcome = if (installFailed) {
                            "Ошибка установки/проверки: ${result.removePrefix("Ошибка:").trim()}"
                        } else {
                            "Launcher и Curtain установлены и проверены; переключение Home ожидает подтверждения"
                        }
                        automationReport = automationReport +
                            "\n\nРЕЗУЛЬТАТ УСТАНОВКИ CLEAN YOUR TV LAUNCHER / CURTAIN\n" + outcome
                        if (updateLatestMaintenanceLauncherHistory(context, identity, outcome)) {
                            maintenanceRunHistory = loadMaintenanceRunHistory(context)
                        } else {
                            status = "$result\n⚠ Не удалось записать результат установки в историю обслуживания."
                        }
                        if (!installFailed) {
                            pendingMaintenanceHomeHandover = true
                            pendingLauncherHandover = true
                            // The confirmation dialog is hosted in the modules section.
                            // Navigate there so the one-button flow cannot leave the prompt hidden.
                            activeSection = "modules"
                        }
                    }
                    pendingLauncherInstallHistoryUpdate = false
                }
            })
        }
    }

    LaunchedEffect(installLauncherAfterMaintenance, maintenanceReadyToInstallLauncher, busy) {
        if (installLauncherAfterMaintenance && maintenanceReadyToInstallLauncher && !busy) {
            installLauncherAfterMaintenance = false
            maintenanceReadyToInstallLauncher = false
            pendingLauncherInstallHistoryUpdate = maintenanceDeviceIdentityForLauncher != null
            installCleanYourTvModules()
        }
    }

    val installCatalogModule: (CleanYourTvTrust.CatalogModule) -> Unit = { selectedModule ->
        val host = ip.trim()
        val adbPort = port.toIntOrNull()
        if (host.isBlank() || adbPort == null || adbPort !in 1..65535) {
            status = "Сначала укажи IP и порт ADB и подключись к телевизору"
        } else {
            runTask({
                val catalog = verifiedCatalog ?: CleanYourTvTrust.loadBundled(context)
                require(catalog.expiresAtMillis > System.currentTimeMillis()) {
                    "Подписанный каталог истёк. Сначала загрузи свежий каталог."
                }
                val module = catalog.modules.firstOrNull { it.id == selectedModule.id }
                    ?: throw Exception("Модуль отсутствует в проверенном каталоге")
                require(module.packageName == selectedModule.packageName) { "Package name модуля изменился" }
                require(module.type == "app") { "Автоматическая установка поддерживает только Android-приложения; тип ${module.type} требует отдельного обработчика." }
                require(module.tier == "verified" || module.tier == "community") {
                    "Этот модуль нельзя устанавливать: уровень доверия ${module.tier}"
                }
                val version = module.versions.filterNot { it.revoked }.maxByOrNull { it.versionCode }
                    ?: throw Exception("Все версии этого модуля отозваны или отсутствуют в подписанном каталоге")

                val apk = CatalogArtifactDownloader.download(context, version) { received, total ->
                    if (received == total || received % (512L * 1024L) < 64L * 1024L) {
                        activity.runOnUiThread {
                            status = "Загрузка ${module.name}: ${received / 1024} / ${total / 1024} КБ"
                        }
                    }
                }
                require(apk.isFile && apk.length() == version.size) { "Загруженный APK не прошёл проверку размера" }
                @Suppress("DEPRECATION")
                val archiveFlags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
                val packageInfo = context.packageManager.getPackageArchiveInfo(
                    apk.absolutePath, archiveFlags or PackageManager.GET_PERMISSIONS
                ) ?: throw Exception("Android не смог прочитать загруженный APK")
                require(packageInfo.packageName == module.packageName) {
                    "APK содержит пакет ${packageInfo.packageName}, ожидался ${module.packageName}"
                }
                @Suppress("DEPRECATION")
                val signatures = if (Build.VERSION.SDK_INT >= 28) {
                    packageInfo.signingInfo?.apkContentsSigners?.toList().orEmpty()
                } else packageInfo.signatures?.toList().orEmpty()
                val signerDigests = signatures.map { signature ->
                    MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                }
                require(signerDigests.size == 1 && signerDigests.single().equals(version.signerSha256, ignoreCase = true)) {
                    "Сертификат подписанта APK не совпадает с подписанным каталогом"
                }
                @Suppress("DEPRECATION")
                val archiveVersionCode = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode
                    else packageInfo.versionCode.toLong()
                require(archiveVersionCode == version.versionCode) { "versionCode APK не совпадает с каталогом" }
                val archiveMinSdk = packageInfo.applicationInfo?.minSdkVersion ?: 1
                require(archiveMinSdk <= version.minSdk) {
                    "APK требует Android SDK ${archiveMinSdk}, каталог заявляет ${version.minSdk}. Установка отменена."
                }
                val catalogPermissions = version.permissions.map { it.first }.toSet()
                val apkPermissions = packageInfo.requestedPermissions?.toSet().orEmpty()
                val undeclaredPermissions = apkPermissions - catalogPermissions
                require(undeclaredPermissions.isEmpty()) {
                    "APK запрашивает разрешения, не описанные в подписанном каталоге: ${undeclaredPermissions.joinToString()}"
                }
                val apkAbis = linkedSetOf<String>()
                java.util.zip.ZipFile(apk).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val name = entries.nextElement().name
                        if (name.startsWith("lib/")) {
                            val abi = name.removePrefix("lib/").substringBefore('/')
                            if (abi.isNotBlank() && abi != name) apkAbis += abi
                        }
                    }
                }

                connectWithRetry(context, host, adbPort) { adb ->
                    val sdkText = readOnlyShellText(adb, "getprop ro.build.version.sdk").trim()
                    val deviceSdk = sdkText.toIntOrNull()
                        ?: throw Exception("Не удалось определить Android SDK телевизора")
                    require(deviceSdk >= version.minSdk && deviceSdk >= archiveMinSdk) {
                        "Модулю требуется Android SDK ${maxOf(version.minSdk, archiveMinSdk)}, на ТВ SDK $deviceSdk"
                    }
                    val deviceAbis = readOnlyShellText(adb, "getprop ro.product.cpu.abilist").trim()
                        .ifBlank { retryTvReadOnly { shellText(adb, "getprop ro.product.cpu.abi").trim() } }
                        .split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
                    require(version.abis.isEmpty() || version.abis.any { it in deviceAbis }) {
                        "Каталог не заявляет поддержку архитектур ТВ. APK: ${version.abis.joinToString()}; ТВ: ${deviceAbis.joinToString()}"
                    }
                    require(apkAbis.isEmpty() || apkAbis.any { it in deviceAbis }) {
                        "Архитектура APK не подходит телевизору. APK: ${apkAbis.joinToString()}; ТВ: ${deviceAbis.joinToString()}"
                    }
                    val storageStatus = requireTvStorageForApk(adb, apk.length())

                    val remote = readOnlyShellText(adb, "pm path ${module.packageName}")
                        .lineSequence().map { it.removePrefix("package:").trim() }
                        .filter { it.startsWith("/") && !it.contains("..") }.distinct().toList()
                    require(remote.size <= 1) {
                        "Установленный пакет состоит из нескольких split APK. Безопасное резервирование пока не поддерживается."
                    }
                    var previousCode: Long? = null
                    var backup: File? = null
                    val rollbackDir = File(context.cacheDir, "catalog-rollback-${System.currentTimeMillis()}")
                    require(rollbackDir.mkdirs()) { "Не удалось создать папку отката" }
                    var keepBackup = false
                    try {
                        if (remote.isNotEmpty()) {
                            val details = readOnlyShellText(adb, "dumpsys package ${module.packageName}")
                            previousCode = Regex("versionCode=(\\d+)").find(details)?.groupValues?.get(1)?.toLongOrNull()
                                ?: throw Exception("Не удалось определить текущую версию установленного пакета")
                            require(previousCode!! <= version.versionCode) {
                                "На телевизоре установлена более новая версия (код $previousCode). Откат запрещён."
                            }
                            backup = File(rollbackDir, "previous.apk")
                            when (val pulled = adb.pull(backup!!, remote.single())) {
                                is dadb.SyncResult.Success -> Unit
                                is dadb.SyncResult.Failure -> throw Exception("Не удалось сохранить прежнюю версию: $pulled")
                            }
                            require(backup!!.isFile && backup!!.length() in 1..(200L * 1024L * 1024L)) {
                                "Резервная копия установленного APK неполная"
                            }
                            val backupInfo = context.packageManager.getPackageArchiveInfo(
                                backup!!.absolutePath,
                                if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                                else PackageManager.GET_SIGNATURES
                            ) ?: throw Exception("Резервный APK повреждён или не читается")
                            require(backupInfo.packageName == module.packageName) {
                                "Резервная копия относится к другому пакету: ${backupInfo.packageName}"
                            }
                            @Suppress("DEPRECATION")
                            val backupSignatures = if (Build.VERSION.SDK_INT >= 28) {
                                backupInfo.signingInfo?.apkContentsSigners?.toList().orEmpty()
                            } else backupInfo.signatures?.toList().orEmpty()
                            require(backupSignatures.size == 1) {
                                "У резервной копии должен быть ровно один сертификат подписанта"
                            }
                            val backupSignerSha256 = MessageDigest.getInstance("SHA-256")
                                .digest(backupSignatures.single().toByteArray())
                                .joinToString("") { "%02x".format(it) }
                            require(backupSignerSha256.equals(version.signerSha256, ignoreCase = true)) {
                                "Сертификат резервной копии не совпадает с доверенным сертификатом издателя из подписанного каталога"
                            }
                            @Suppress("DEPRECATION")
                            val backupCode = if (Build.VERSION.SDK_INT >= 28) backupInfo.longVersionCode
                                else backupInfo.versionCode.toLong()
                            require(backupCode == previousCode) {
                                "Версия резервной копии ($backupCode) не совпадает с установленной ($previousCode)"
                            }
                        }
                        try {
                            when (val result = adb.install(apk, "-r")) {
                                is InstallResult.Success -> Unit
                                is InstallResult.Failure -> throw Exception(result.reason)
                            }
                            val installedPath = readOnlyShellText(adb, "pm path ${module.packageName}")
                            require(installedPath.contains("package:")) { "После установки пакет не найден" }
                            val installedDetails = readOnlyShellText(adb, "dumpsys package ${module.packageName}")
                            val installedCode = Regex("versionCode=(\\d+)").find(installedDetails)?.groupValues?.get(1)?.toLongOrNull()
                            require(installedCode == version.versionCode) {
                                "После установки обнаружена неожиданная версия: $installedCode"
                            }
                            ensurePackageInstalledForMainUser(adb, module.packageName)
                            val installedSigner = remoteInstalledApkSignerSha256(context, adb, module.packageName)
                            require(installedSigner.equals(version.signerSha256, true)) {
                                "Сертификат APK, установленного на телевизоре, не совпадает с подписанным каталогом"
                            }
                            "${module.name} ${version.versionName} установлен. Пакет: ${module.packageName}; " +
                                "versionCode: ${version.versionCode}; SHA-256 и сертификат проверены; " +
                                storageStatus + "; " +
                                "Android SDK: $deviceSdk; ABI: ${deviceAbis.joinToString()}"
                        } catch (installError: Exception) {
                            try {
                                if (backup == null) {
                                    val result = shellText(adb, "pm uninstall ${module.packageName}")
                                    require(result.contains("Success", true) || result.contains("not installed", true)) {
                                        "Не удалось удалить новый пакет при откате: $result"
                                    }
                                    require(!shellText(adb, "pm path ${module.packageName}").contains("package:")) {
                                        "Новый пакет остался после отката"
                                    }
                                } else {
                                    when (val result = adb.install(backup!!, "-r", "-d")) {
                                        is InstallResult.Success -> Unit
                                        is InstallResult.Failure -> throw Exception(result.reason)
                                    }
                                    val restored = shellText(adb, "dumpsys package ${module.packageName}")
                                    val restoredCode = Regex("versionCode=(\\d+)").find(restored)?.groupValues?.get(1)?.toLongOrNull()
                                    require(restoredCode == previousCode) { "Откат не восстановил прежнюю версию" }
                                    require(
                                        remoteInstalledApkSignerSha256(context, adb, module.packageName)
                                            .equals(version.signerSha256, true)
                                    ) { "Откат восстановил неожиданную подпись пакета на телевизоре" }
                                    ensurePackageInstalledForMainUser(adb, module.packageName)
                                }
                            } catch (rollbackError: Exception) {
                                val recovery = File(context.filesDir, "catalog-recovery-${System.currentTimeMillis()}")
                                keepBackup = true
                                val moved = rollbackDir.renameTo(recovery)
                                throw Exception(
                                    "Установка не завершилась: ${errorText(installError)}. " +
                                        "Откат тоже не прошёл: ${errorText(rollbackError)}. " +
                                        if (moved) "Резервный APK сохранён: ${recovery.absolutePath}" else
                                            "Резервная копия оставлена в ${rollbackDir.absolutePath}"
                                )
                            }
                            throw Exception("Установка не завершилась; исходное состояние восстановлено. Причина: ${errorText(installError)}")
                        }
                    } finally {
                        if (!keepBackup) rollbackDir.deleteRecursively()
                    }
                }
            })
        }
    }

    fun saveCurrentDevice() {
        val host = ip.trim()
        val p = port.toIntOrNull()

        if (host.isBlank() || p == null || p !in 1..65535) {
            status = "Проверь IP и порт"
            return
        }

        settings.edit()
            .putString("ip", host)
            .putString("port", p.toString())
            .apply()

        val device = TvDevice(
            tvName.ifBlank { host },
            host,
            p
        )

        devices.removeAll {
            it.ip == host && it.port == p
        }
        devices.add(device)
        saveDevices(context, devices)
        status = "Телевизор сохранён"
    }

    MaterialTheme(
        colorScheme = if (isDarkTheme) darkColorScheme(
            background = Bg, onBackground = TextMain, surface = Panel, onSurface = TextMain,
            surfaceVariant = Color(0xFF292216), onSurfaceVariant = TextMuted,
            primary = Accent, onPrimary = Color(0xFF171006), secondary = GoldLight,
            onSecondary = Color(0xFF171006), outline = Color(0xFF6B542B)
        ) else lightColorScheme(
            background = Bg, onBackground = TextMain, surface = Panel, onSurface = TextMain,
            surfaceVariant = Color(0xFFECE5D7), onSurfaceVariant = TextMuted,
            primary = Accent, onPrimary = Color(0xFF171006), secondary = GoldLight,
            onSecondary = Color.White, outline = Color(0xFF9A7A3E)
        )
    ) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.focusGroup(),
                    drawerContainerColor = Panel,
                    drawerContentColor = TextMain
                ) {
                    Text("TV APK INSTALLER", modifier = Modifier.padding(20.dp), color = GoldLight, style = MaterialTheme.typography.titleLarge)
                    Text("ОСНОВНЫЕ РАЗДЕЛЫ", modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = TextMuted, style = MaterialTheme.typography.labelSmall)
                    NavigationDrawerItem(label = { Text("Главная") }, selected = !showSettings && activeSection == null,
                        icon = { Icon(Icons.Default.Tv, contentDescription = null) },
                        onClick = { showSettings = false; activeSection = null; drawerScope.launch { drawerState.close() } })
                    NavigationDrawerItem(label = { Text("Wi-Fi ADB") }, selected = activeSection == "wifi",
                        icon = { Text("📶") },
                        onClick = { showSettings = false; activeSection = "wifi"; drawerScope.launch { drawerState.close() } })
                    NavigationDrawerItem(label = { Text("USB OTG") }, selected = activeSection == "usb",
                        icon = { Text("🔌") },
                        onClick = { showSettings = false; activeSection = "usb"; drawerScope.launch { drawerState.close() } })
                    NavigationDrawerItem(label = { Text("Clean Your TV") }, selected = activeSection == "clean",
                        icon = { Text("🧹") },
                        onClick = { showSettings = false; activeSection = "clean"; drawerScope.launch { drawerState.close() } })
                    NavigationDrawerItem(label = { Text("Модули Clean Your TV") }, selected = activeSection == "modules",
                        icon = { Text("🧩") },
                        onClick = { showSettings = false; activeSection = "modules"; drawerScope.launch { drawerState.close() } })
                    NavigationDrawerItem(label = { Text("Оформление Launcher") }, selected = activeSection == "appearance",
                        icon = { Text("🎨") },
                        onClick = { showSettings = false; activeSection = "appearance"; drawerScope.launch { drawerState.close() } })
                    NavigationDrawerItem(label = { Text("Пульт TV") }, selected = activeSection == "remote",
                        icon = { Text("🎮") },
                        onClick = { showSettings = false; activeSection = "remote"; drawerScope.launch { drawerState.close() } })
                    NavigationDrawerItem(label = { Text("Установить APK") }, selected = activeSection == "apk",
                        icon = { Text("📦") },
                        onClick = { showSettings = false; activeSection = "apk"; drawerScope.launch { drawerState.close() } })
                    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Color.DarkGray)
                    NavigationDrawerItem(label = { Text("Настройки и обновления") }, selected = showSettings,
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        onClick = { showSettings = true; activeSection = null; drawerScope.launch { drawerState.close() } })
                }
            }
        ) {
        Scaffold(containerColor = Bg) { padding ->
        if (showSettings) {
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { drawerScope.launch { drawerState.open() } }) { Icon(Icons.Default.Menu, contentDescription = "Меню") }
                    Text("Настройки", style = MaterialTheme.typography.headlineSmall, color = GoldLight)
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Тёмная тема", color = TextMain, style = MaterialTheme.typography.titleMedium)
                            Text(if (isDarkTheme) "Чёрно-золотое оформление" else "Светлое оформление", color = TextMuted, fontSize = 12.sp)
                        }
                        Switch(checked = isDarkTheme, onCheckedChange = { enabled ->
                            isDarkTheme = enabled
                            settings.edit().putBoolean("dark_theme", enabled).apply()
                        })
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Автоматическая очистка кэша", color = TextMain, style = MaterialTheme.typography.titleMedium)
                            Text("При запуске общей проверки, если /data заполнен на 90% или больше, Android очистит только временный кэш приложений. Приложения, данные и настройки не удаляются. Работает только после включения этой опции.", color = TextMuted, fontSize = 12.sp)
                        }
                        Switch(checked = autoCacheTrimEnabled, onCheckedChange = { enabled ->
                            autoCacheTrimEnabled = enabled
                            settings.edit().putBoolean("auto_cache_trim", enabled).apply()
                        })
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Резервная копия настроек", style = MaterialTheme.typography.titleMedium, color = TextMain)
                        Text("Сохраняет список телевизоров, IP и порт, тему, историю установок и настройки Clean Your TV. APK-файлы и данные телевизора не включаются.", color = TextMuted)
                        OutlinedButton(onClick = { settingsBackupExporter.launch("tv-apk-installer-settings.json") }, modifier = Modifier.fillMaxWidth()) {
                            Text("Создать резервную копию")
                        }
                        Button(onClick = { settingsBackupImporter.launch(arrayOf("application/json", "text/*")) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Восстановить настройки")
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Обратная связь", style = MaterialTheme.typography.titleMedium, color = TextMain)
                        Text("Сообщить об ошибке или предложить улучшение.", color = TextMuted)
                        OutlinedButton(onClick = { uriHandler.openUri("https://github.com/1StMaGe911/Tv-apk-installer/issues/new") }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Feedback, contentDescription = null); Spacer(Modifier.width(8.dp)); Text("Написать отзыв")
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Связь с автором", style = MaterialTheme.typography.titleMedium, color = TextMain)
                        Text("Открыть страницу автора проекта на GitHub.", color = TextMuted)
                        OutlinedButton(onClick = { uriHandler.openUri("https://github.com/1StMaGe911") }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Person, contentDescription = null); Spacer(Modifier.width(8.dp)); Text("Связаться с автором")
                        }
                    }
                }
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = Panel
                    )
                ) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "Обновления приложения",
                            style = MaterialTheme.typography.titleMedium
                        )

                        Text(
                            "Текущая версия: $APP_VERSION",
                            color = Color.LightGray
                        )

                        OutlinedButton(
                            onClick = { showChangelog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Что нового в обновлениях")
                        }

                        if (showChangelog) {
                            AlertDialog(
                                onDismissRequest = { showChangelog = false },
                                title = { Text("История обновлений") },
                                text = {
                                    Column(
                                        modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Text("v0.9.67 • Надёжное восстановление подключения к ТВ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("При потере связи приложение повторяет попытки подключения. Если сохранённый адрес телевизора изменился, оно ищет ADB-устройства в локальной сети: к одному найденному телевизору подключается автоматически, а при нескольких предлагает выбрать нужный. Если поиск ничего не дал, показывает подсказки по восстановлению связи. Команды обслуживания повторно не запускаются.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.11 • Диагностика совместимости ADB", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("После определения телевизора приложение проверяет доступность Package Manager, команд отключения пакетов, cmd package, системных настроек и сведений о питании. Результат показывается отдельно и не считается гарантией поддержки всех функций прошивки.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.10 • Предварительный план очистки", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Перед выполнением можно просмотреть точный список пакетов, разрешённых профилем модели, и отдельно увидеть пропущенные правилами безопасности. Фактическое отключение и восстановление подтверждаются через Android Package Manager.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.9 • Проверка результата очистки", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("После каждой команды отключения и восстановления приложение дополнительно проверяет фактическое состояние пакета через Android Package Manager. Успешный код ADB сам по себе больше не считается подтверждением изменения.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.8 • Журнал безопасной очистки и откат незавершённой операции", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Перед отключением создаётся локальный журнал с идентификатором телевизора и планом. Каждый успешно отключённый пакет записывается сразу; после аварийного закрытия приложение предлагает восстановить только эти компоненты и только на том же телевизоре.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.7 • Встроенные модули Clean Your TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Launcher и Curtain теперь встроены в APK приложения и устанавливаются после проверки размера и SHA-256. Отдельный APK импортировать не нужно.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.6 • Сезонная тема Diwali", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена праздничная тема Diwali из актуального каталога Clean Your TV. Она показывается только до даты окончания, указанной в исходной конфигурации темы.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.5 • Полная тема Quiet", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена недостающая официальная тема Quiet — чистый чёрный фон без обоев и с настройками для спокойной работы Launcher. Исправлена загрузка темы, которая в исходном проекте намеренно не содержит wallpaper.jpg.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.4 • Аудит приватности и каталог профилей", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен локальный аудит установленных пакетов по категориям справочника Clean Your TV, подробные описания и просмотр каталога профилей устройств.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.3 • Исправление передачи Home", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Очищается временная запись отката, если Clean Your TV Launcher не запускается до изменения штатного Home. Неуспешное переключение не оставляет ложный статус активного отката.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.2 • Безопасное переключение домашнего экрана", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлено проверяемое назначение Clean Your TV Launcher главным экраном: сначала тестируется запуск, сохраняется точный штатный Home, затем отключается только распознанный системный пакет и проверяется результат. При сбое выполняется автоматический возврат; отдельная кнопка позволяет восстановить штатный экран позже или после обрыва ADB.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.1 • Расширенная защита Android TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Расширен список критически важных пакетов Android и TV middleware по правилам Clean Your TV. Ручное отключение системного пакета теперь повторно проверяет защиту и профиль конкретной модели непосредственно перед ADB-командой; компоненты neverDisable заблокированы даже при ручном выборе.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.9.0 • Переносимый сценарий восстановления", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен экспорт Bash-сценария для восстановления с компьютера через ADB. Сценарий содержит только изменения, отслеживаемые TV APK Installer, проверяет производителя, модель, устройство и отпечаток прошивки до выполнения команд, а ошибки показывает отдельно.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.9 • Быстрое восстановление системных изменений", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена отдельная команда для восстановления всех системных пакетов и компонентов автозапуска, отключённых самим приложением. Перед действием показывается подтверждение; успешные элементы удаляются из списка ожидания, а ошибки остаются доступными для повторной попытки.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.8 • Расширенная точка восстановления", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Точка сохраняет не только отключённые пользовательские приложения, но и изменения, выполненные самим TV APK Installer: отключённые системные пакеты и компоненты автозапуска. При восстановлении сравнивается модель и отпечаток прошивки; защищённые системные компоненты не отключаются. Старые точки без полного снимка нужно создать заново.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.7 • Безопасное восстановление и сохранение настроек", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Точки восстановления привязаны к модели и отпечатку прошивки, поэтому приложение останавливает восстановление при несовпадении устройства. При применении темы сохраняются персональные виджеты, параметры входов и запуска ТВ; неизвестные ключи конфигурации, отсутствующие в старой теме, также сохраняются.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.6 • Выбор рекомендаций очистки", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен выбор компонентов, проверенных для точного профиля модели (ask=false), и пакетное отключение после подтверждения. Перед отключением список повторно сверяется с телевизором; защищённые компоненты и neverDisable исключаются. Отключённые пакеты можно восстановить.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.5 • Возврат оформления", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Перед установкой готовой темы автоматически сохраняется ZIP-копия прежней конфигурации, обоев и локальной коллекции. Добавлена кнопка возврата к состоянию до последней темы.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.4 • Сохранение персональных настроек", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Установка готовой темы сохраняет закреплённые и скрытые приложения, назначения кнопок, настройки часов и параметры ротации обоев. Если текущую конфигурацию прочитать не удалось, установка прекращается без перезаписи настроек.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.2 • USB ADB и управление коллекцией обоев", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлено прямое USB ADB-подключение для устройств, которые предоставляют ADB USB-интерфейс, с системным запросом разрешения, RSA-авторизацией и установкой выбранного APK по USB. Также добавлено безопасное удаление коллекции wallpapers с телевизора с подтверждением; локальные копии на телефоне сохраняются.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.1 • Настройка долгого нажатия Home", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена настройка home_long_press_home для HomeKeyService: можно направить длительное нажатие кнопки Home в Clean Your TV. Настройка включается отдельно и требует HomeKeyService.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.8.0 • Полная копия коллекции обоев", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("ZIP-резервная копия теперь включает локальную коллекцию wallpapers, а восстановление возвращает изображения на телевизор и телефон вместе с config.json и активными обоями. Коллекции, добавленные вне приложения, могут не попасть в архив.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.9 • Коллекция и ротация обоев", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен выбор и загрузка до 100 изображений в wallpapers Launcher, локальное хранение коллекции на телефоне, интервал ротации и случайный/последовательный порядок. Повторная загрузка заменяет коллекцию на телевизоре.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.8 • Поддержка Home / All Apps", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена отдельная опциональная активация HomeKeyService для пультов, которые отправляют KEYCODE_ALL_APPS вместо обычной кнопки Home. Включение требует подтверждения и не меняет остальные службы специальных возможностей.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.7 • Полная резервная копия Launcher", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена ZIP-резервная копия config.json и текущего wallpaper.jpg, если файл доступен через ThemeProvider. Восстановление возвращает конфигурацию и активные обои; папка ротации пока не включена.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.6 • Резервная копия конфигурации Launcher", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлены экспорт и восстановление config.json Clean Your TV через системный выбор файлов. Резервная копия включает настройки темы, дока, скрытых приложений, часов и назначений кнопок; изображения обоев сохраняются отдельно.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.5 • Назначение кнопок пульта", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен редактор app_keys: назначение клавиш и scancode на приложения, действия и входы ТВ. Добавлено включение InputKeyService через ADB с подтверждением, поддержка автозапуска на TCL и очистка назначений без удаления других служб специальных возможностей.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.4 • Часы и системная заставка", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлены настройки автоматических часов, обоев и затемнения на экране часов, свечения, формата времени и действия кнопки Назад. Можно установить или отключить системную заставку ClockDream Clean Your TV с сохранением других заставок.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.3 • Управление доком и приложениями", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлено чтение TV-приложений, выбор приложений в док, скрытие плиток на главном экране и настройка заполнения свободных мест. Изменения записываются в текущий config.json без удаления или отключения приложений.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.2 • Собственные обои и ThemeProvider", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен выбор изображения из галереи, подготовка обоев с ограничением разрешения и размера, настройка затемнения и применение через ThemeProvider Clean Your TV. Исправлена передача только поддерживаемых файлов config.json и wallpaper.jpg.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.1 • Готовые темы и обои", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена загрузка готовых тем Clean Your TV (Cinema, Arcade, Console, Horizon, Library, Mist, Quiet) с передачей конфигурации и обоев на телевизор через ADB и ThemeProvider. После применения Launcher перезапускается.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.7.0 • Настройка внешнего вида Clean Your TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлены настройки сетки, дока, анимаций, эффектов, компактной верхней панели и библиотеки приложений. Параметры записываются в config.json Launcher через ThemeProvider/ADB и применяются после перезапуска.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.9 • Управление модулями Clean Your TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлено безопасное удаление модулей Launcher и Curtain с подтверждением, проверкой установленных пакетов и отчётом об остатках.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.8 • Профили и безопасность Clean Your TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Показываются сведения о тестировании профиля и прошивке. Для пакетов с флагом ручной оценки добавлено отдельное предупреждение; защищённые компоненты исключены из кандидатов.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.7 • Профили моделей", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлено распознавание 173 профилей устройств Clean Your TV и дополнительные списки пакетов с защитой neverDisable.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.6 • Справочник Clean Your TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен локальный справочник из 1 113 описаний пакетов Clean Your TV. Раздел очистки показывает назначение и категорию известных совпадений. Подсказки информационные: ничего не отключается автоматически.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.5 • Модули Clean Your TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен импорт исходного APK Clean Your TV 0.4.8: извлечение и установка Launcher и Curtain, проверка пакетов, запуск Launcher и переход к системному выбору домашнего экрана. Штатный Launcher не отключается автоматически.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.4 • Навигация и USB OTG", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Кнопка в заголовке каждого раздела открывает левое меню. Во вкладке USB OTG убраны IP, порт, подключение по ADB и список сохранённых телевизоров.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.3 • Левое меню разделов", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Все инструменты перенесены в левое боковое меню. Для каждого рабочего раздела добавлен отдельный экран подключения к телевизору и выбор сохранённых устройств.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.2 • Отдельные экраны разделов", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Плитки открывают отдельные экраны подключения и меню выбранного инструмента. Добавлен выбор сохранённого телевизора.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.1 • Главный экран-плитки", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Главный экран переработан: основные функции собраны в крупные интерактивные карточки быстрого доступа.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.6.0 • Центр управления и пульт", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлены расширенный паспорт телевизора, анализ хранилища, управление пользовательскими приложениями (информация и удаление с подтверждением), а также экранный ADB-пульт с навигацией, громкостью, меню и системными клавишами.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.5.6 • Управление автозапуском", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен поиск компонентов автозапуска пользовательских приложений и их включение/отключение через ADB с подтверждением.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.5.5 • Резервная копия настроек", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлены экспорт и восстановление настроек приложения. Проверка обновлений перенесена в раздел настроек.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.5.4 • Меню и темы", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлены боковое меню, настройки и переключение светлой/тёмной темы.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.5.3 • История обновлений", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлен этот раздел с описанием изменений версий прямо в приложении.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.5.2 • Запуск приложений", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("В Clean Your TV добавлена кнопка запуска установленных пользовательских приложений через Wi-Fi ADB.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.5.1 • Управление телевизором", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлены команды открытия главного экрана, настроек Android TV и перезагрузки телевизора с подтверждением.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.5.0 • Диагностика", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Добавлена диагностика оперативной памяти, хранилища, батареи и времени работы устройства.", color = TextMain)
                                        HorizontalDivider(color = Color.DarkGray)
                                        Text("v0.4.9 • Резервное копирование", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                        Text("Улучшено создание ZIP-резервной копии: сведения об устройстве, список приложений и APK пользовательских приложений, включая split APK.", color = TextMain)
                                    }
                                },
                                confirmButton = {
                                    TextButton(onClick = { showChangelog = false }) { Text("Закрыть") }
                                }
                            )
                        }

                        Text(
                            versionStatus,
                            color = Color.LightGray
                        )

                        Button(
                            enabled = !busy,
                            onClick = {
                                busy = true

                                Thread {
                                    val result = try {
                                        checkLatestVersion()
                                    } catch (e: Exception) {
                                        UpdateInfo(
                                            "Ошибка: ${errorText(e)}",
                                            null,
                                            null,
                                            0L
                                        )
                                    }

                                    activity.runOnUiThread {
                                        versionStatus = result.status
                                        releaseUrl = result.releaseUrl
                                        updateApkUrl = result.apkUrl
                                        updateApkSha256 = result.expectedSha256
                                        updateApkSize = result.apkSize
                                        downloadedUpdatePath = null
                                        status = result.status
                                        busy = false
                                    }
                                }.start()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Проверить обновления")
                        }

                        if (updateApkUrl != null) {
                            Text(
                                if (versionStatus.contains("Доступно обновление"))
                                    "APK доступен для загрузки • ${if (downloadedUpdatePath == null) "ещё не скачан" else "скачан"}"
                                else "",
                                color = GoldLight,
                                fontSize = 12.sp
                            )
                            Button(
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val url = updateApkUrl ?: return@Button
                                    val sha256 = updateApkSha256 ?: run {
                                        status = "Нет проверенной SHA-256. Загрузка отменена."
                                        return@Button
                                    }
                                    val expectedSize = updateApkSize
                                    runTask(
                                        action = { downloadUpdateApk(context, url, sha256, expectedSize).absolutePath },
                                        onFinished = { result ->
                                            if (!result.startsWith("Ошибка")) {
                                                downloadedUpdatePath = result
                                                status = "Обновление скачано. Нажми «Установить обновление»."
                                            }
                                        }
                                    )
                                }
                            ) {
                                Text(if (busy) "Загрузка..." else "Скачать обновление")
                            }
                        }

                        if (downloadedUpdatePath != null) {
                            Button(
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val path = downloadedUpdatePath ?: return@Button
                                    val apk = File(path)
                                    if (!apk.exists()) {
                                        downloadedUpdatePath = null
                                        status = "Файл обновления не найден. Скачай его заново."
                                    } else if (android.os.Build.VERSION.SDK_INT >= 26 &&
                                        !activity.packageManager.canRequestPackageInstalls()
                                    ) {
                                        status = "Разреши установку неизвестных приложений для TV APK Installer и вернись сюда."
                                        activity.startActivity(
                                            Intent(
                                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                AndroidUri.parse("package:${activity.packageName}")
                                            )
                                        )
                                    } else {
                                        val expectedSize = updateApkSize
                                        val expectedSha256 = updateApkSha256
                                        if (expectedSha256.isNullOrBlank()) {
                                            downloadedUpdatePath = null
                                            status = "Нет контрольной суммы релиза. Скачай обновление заново."
                                            return@Button
                                        }
                                        runTask(
                                            action = {
                                                verifyDownloadedUpdateApk(apk, expectedSize, expectedSha256)
                                                "APK повторно проверен: размер и SHA-256 совпадают."
                                            },
                                            onFinished = { result ->
                                                if (result.startsWith("Ошибка")) {
                                                    downloadedUpdatePath = null
                                                } else {
                                                    try {
                                                        val contentUri = FileProvider.getUriForFile(
                                                            context,
                                                            "${context.packageName}.fileprovider",
                                                            apk
                                                        )
                                                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                                                            setDataAndType(contentUri, "application/vnd.android.package-archive")
                                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                        }
                                                        activity.startActivity(installIntent)
                                                    } catch (e: Exception) {
                                                        status = "Не удалось открыть установщик: ${errorText(e)}"
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            ) {
                                Text("Установить обновление")
                            }
                        }

                        if (releaseUrl != null) {
                            OutlinedButton(
                                onClick = {
                                    releaseUrl?.let { uriHandler.openUri(it) }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Открыть страницу релиза")
                            }
                        }
                    }
                }

            }

        } else if (activeSection != null) {
            val section = activeSection ?: "wifi"
            val sectionTitle = when (section) {
                "wifi" -> "Wi-Fi ADB"
                "usb" -> "USB OTG"
                "clean" -> "Clean Your TV"
                "remote" -> "Пульт TV"
                "modules" -> "Модули Clean Your TV"
                "appearance" -> "Оформление Clean Your TV"
                "apk" -> "Установка APK"
                else -> "Раздел"
            }
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { drawerScope.launch { drawerState.open() } }) {
                        Icon(Icons.Default.Menu, contentDescription = "Открыть меню разделов", tint = GoldLight)
                    }
                    Text(sectionTitle, color = GoldLight, style = MaterialTheme.typography.headlineSmall)
                }
                if (section == "usb") {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("USB OTG / USB ADB", color = GoldLight, style = MaterialTheme.typography.titleMedium)
                            Text("Подключи Android TV или приставку кабелем OTG к телефону. Для прямого ADB телевизор должен работать как USB-устройство и предоставлять интерфейс ADB (FF/42/01). Большинство обычных USB-портов телевизора работают только как HOST и не поддерживают такое подключение.", color = TextMuted, fontSize = 12.sp)
                            OutlinedButton(enabled = !busy, onClick = {
                                val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
                                usbDevices = manager.deviceList.values.toList()
                                status = if (usbDevices.isEmpty()) "USB-устройства не обнаружены. Проверь OTG-кабель и поддержку USB Host телефоном."
                                else "Обнаружено USB-устройств: ${usbDevices.size}. Проверь, есть ли у нужного устройства интерфейс ADB."
                            }, modifier = Modifier.fillMaxWidth()) { Text("Найти USB-устройства") }
                            if (usbDevices.isEmpty()) {
                                Text("Сначала выполни поиск USB-устройств.", color = TextMuted, fontSize = 12.sp)
                            }
                            usbDevices.forEach { device ->
                                Card(colors = CardDefaults.cardColors(containerColor = Bg), modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(device.productName?.toString()?.takeIf { it.isNotBlank() } ?: device.deviceName, color = TextMain, style = MaterialTheme.typography.titleSmall)
                                        Text("VID:PID ${"%04X".format(device.vendorId)}:${"%04X".format(device.productId)} • Device ID: ${device.deviceId}", color = TextMuted, fontSize = 11.sp)
                                        val hasAdb = UsbDadb.hasAdbInterface(device)
                                        Text(
                                            if (hasAdb) "Найден ADB USB-интерфейс (FF/42/01)"
                                            else "ADB USB-интерфейс не найден",
                                            color = if (hasAdb) GoldLight else Color(0xFFFFB4A9),
                                            fontSize = 12.sp
                                        )
                                        if (hasAdb) {
                                            OutlinedButton(enabled = !busy, onClick = {
                                                val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
                                                if (!manager.hasPermission(device)) {
                                                    val permissionIntent = PendingIntent.getBroadcast(
                                                        context,
                                                        device.deviceId,
                                                        Intent("${context.packageName}.USB_PERMISSION").setPackage(context.packageName),
                                                        PendingIntent.FLAG_UPDATE_CURRENT or
                                                            (if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                                                    )
                                                    manager.requestPermission(device, permissionIntent)
                                                    status = "Подтверди доступ к USB в системном окне, затем снова нажми «Подключиться по USB»."
                                                } else {
                                                    runTask({
                                                        getAdbKey(context)
                                                        val keyFile = File(File(context.filesDir, "adb"), "adbkey")
                                                        UsbDadb.connect(context, device, keyFile).use { adb ->
                                                            val model = shellText(adb, "getprop ro.product.model").trim().ifBlank { "Android TV" }
                                                            val manufacturer = shellText(adb, "getprop ro.product.manufacturer").trim()
                                                            "USB ADB подключён: ${manufacturer} ${model}".trim()
                                                        }
                                                    })
                                                }
                                            }, modifier = Modifier.fillMaxWidth()) { Text("Подключиться по USB") }
                                            OutlinedButton(enabled = !busy && selectedUri != null, onClick = {
                                                val uri = selectedUri
                                                if (uri == null) {
                                                    status = "Сначала выбери APK в разделе «Установка APK»."
                                                } else {
                                                    val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
                                                    if (!manager.hasPermission(device)) {
                                                        val permissionIntent = PendingIntent.getBroadcast(
                                                            context,
                                                            device.deviceId,
                                                            Intent("${context.packageName}.USB_PERMISSION"),
                                                            PendingIntent.FLAG_UPDATE_CURRENT or
                                                                (if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                                                        )
                                                        manager.requestPermission(device, permissionIntent)
                                                        status = "Подтверди доступ к USB, затем снова нажми «Установить выбранный APK по USB»."
                                                    } else {
                                                        runTask({
                                                            val apkFile = File(context.cacheDir, "selected_usb_app.apk")
                                                            context.contentResolver.openInputStream(uri)?.use { input ->
                                                                apkFile.outputStream().use { output -> input.copyTo(output) }
                                                            } ?: throw Exception("Не удалось прочитать выбранный APK")
                                                            getAdbKey(context)
                                                            val keyFile = File(File(context.filesDir, "adb"), "adbkey")
                                                            UsbDadb.connect(context, device, keyFile).use { adb ->
                                                                installApkAndVerify(context, adb, apkFile, "USB ADB")
                                                            }
                                                        }, onFinished = { result ->
                                                            if (result.startsWith("APK успешно установлен и проверен")) {
                                                                history.add(0, "$selectedName — USB ${device.productName ?: device.deviceName}")
                                                                while (history.size > 30) history.removeAt(history.lastIndex)
                                                                saveHistory(context, history)
                                                            }
                                                        })
                                                    }
                                                }
                                            }, modifier = Modifier.fillMaxWidth()) { Text("Установить выбранный APK по USB") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("ПОДКЛЮЧЕНИЕ К ТЕЛЕВИЗОРУ", color = GoldLight, style = MaterialTheme.typography.titleMedium)
                            Text("Этот инструмент подключается к выбранному Android TV через ADB. Включи «Отладку по сети» в настройках телевизора.", color = TextMuted, fontSize = 12.sp)
                            OutlinedTextField(value = tvName, onValueChange = { tvName = it }, label = { Text("Название телевизора") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                            OutlinedTextField(value = ip, onValueChange = { ip = it }, label = { Text("IP телевизора") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                            OutlinedTextField(value = port, onValueChange = { port = it }, label = { Text("Порт ADB") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                            OutlinedButton(enabled = !busy, onClick = {
                                discoveredDevices = emptyList()
                                runTask(action = {
                                    val found = discoverAdbDevices(context)
                                    activity.runOnUiThread { discoveredDevices = found }
                                    if (found.isEmpty()) {
                                        "ADB-устройства не найдены. Включи отладку по сети и проверь, что телефон и ТВ находятся в одной локальной сети."
                                    } else {
                                        "Найдено ADB-устройств: ${found.size}. Выбери телевизор из списка ниже."
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (busy) "Поиск устройств..." else "Найти телевизоры в локальной сети")
                            }
                            if (discoveredDevices.isNotEmpty()) {
                                Text("НАЙДЕННЫЕ ADB-УСТРОЙСТВА", color = GoldLight, style = MaterialTheme.typography.labelLarge)
                                discoveredDevices.forEach { device ->
                                    OutlinedButton(
                                        enabled = !busy,
                                        onClick = {
                                            tvName = device.name
                                            ip = device.ip
                                            port = device.port.toString()
                                            discoveredDevices = emptyList()
                                            if (pendingMaintenanceAfterDeviceSelection) {
                                                pendingMaintenanceAfterDeviceSelection = false
                                                activeSection = null
                                                status = "Выбрано ${device.name} (${device.ip}:${device.port}). Продолжаю обслуживание…"
                                                runAutomaticTvMaintenance()
                                            } else {
                                                status = "Выбрано устройство ${device.name}. Нажми «Подключиться»."
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("${device.name} — ${device.ip}:${device.port}")
                                    }
                                }
                            }
                            Button(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) {
                                    status = "Проверь IP и порт"
                                } else {
                                    settings.edit().putString("ip", host).putString("port", p.toString()).apply()
                                    runTask(action = {
                                        try {
                                            connectWithRetry(context, host, p) { "ADB подключён: $host:$p" }
                                        } catch (firstError: Exception) {
                                            val rawError = errorText(firstError)
                                            val diagnosis = AdbConnectionDiagnostics.classify(host, p, rawError)
                                            if (!diagnosis.retryable) throw firstError

                                            // The saved IP may have changed after DHCP renewal.
                                            // Discover only devices that advertise ADB via local DNS-SD.
                                            val found = discoverAdbDevices(context)
                                            val target = TvAutomationEngine.uniqueDiscoveredDevice(found)
                                            if (target == null) {
                                                if (found.size > 1) {
                                                    activity.runOnUiThread { discoveredDevices = found }
                                                    throw Exception(
                                                        "Сохранённый адрес $host:$p недоступен. Найдено несколько ADB-телевизоров. Выбери нужный по IP в списке ниже."
                                                    )
                                                }
                                                throw Exception(
                                                    AdbConnectionDiagnostics.format(host, p, rawError) +
                                                        " Автопоиск в локальной сети не обнаружил телевизор. Проверь, что ТВ включён и отладка по сети активна."
                                                )
                                            }

                                            val connected = connectWithRetry(context, target.ip, target.port) {
                                                "ADB подключён после автопоиска: ${target.name} — ${target.ip}:${target.port}"
                                            }
                                            activity.runOnUiThread {
                                                tvName = target.name
                                                ip = target.ip
                                                port = target.port.toString()
                                                settings.edit()
                                                    .putString("ip", target.ip)
                                                    .putString("port", target.port.toString())
                                                    .apply()
                                            }
                                            connected
                                        }
                                    }, onFinished = { result ->
                                        if (!result.startsWith("Ошибка")) {
                                            if (section == "clean") showCleanYourTv = true
                                            if (section == "remote") showRemoteControl = true
                                            if (section != "modules" && section != "appearance") activeSection = null
                                        }
                                    })
                                }
                            }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Refresh, null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (busy) "Подключение..." else "Подключиться")
                            }
                            OutlinedButton(enabled = !busy, onClick = { saveCurrentDevice() }, modifier = Modifier.fillMaxWidth()) {
                                Text("Сохранить этот телевизор")
                            }
                            if (section == "apk") {
                                HorizontalDivider(color = Color.DarkGray)
                                Text("После подключения можно выбрать APK и установить его на телевизор.", color = TextMuted, fontSize = 12.sp)
                                OutlinedButton(onClick = { activeSection = null; picker.launch("application/vnd.android.package-archive") }, modifier = Modifier.fillMaxWidth()) {
                                    Text("Выбрать APK-файл")
                                }
                            }
                        }
                    }
                }
                if (section == "modules") {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            
                            OutlinedButton(enabled = !busy, onClick = {
                                runTask({
                                    val catalog = CleanYourTvTrust.loadBundled(context)
                                    activity.runOnUiThread { verifiedCatalog = catalog }
                                    val usable = catalog.modules.count { it.tier == "verified" || it.tier == "community" }
                                    "Подпись каталога Clean Your TV подтверждена. Последовательность: ${catalog.sequence}; модулей: ${catalog.modules.size}; доступно по уровню доверия: $usable; срок действия до: ${java.time.Instant.ofEpochMilli(catalog.expiresAtMillis)}. Подпись: ${catalog.trustedComment}"
                                })
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text("Проверить сохранённый каталог (офлайн)")
                            }
                            OutlinedButton(enabled = !busy, onClick = {
                                runTask({
                                    val catalog = CleanYourTvTrust.loadLatest(context)
                                    activity.runOnUiThread { verifiedCatalog = catalog }
                                    val usable = catalog.modules.count { it.tier == "verified" || it.tier == "community" }
                                    "Свежий каталог загружен с официального GitHub и проверен по цепочке minisign. Последовательность: ${catalog.sequence}; модулей: ${catalog.modules.size}; доступно по уровню доверия: $usable; действует до: ${java.time.Instant.ofEpochMilli(catalog.expiresAtMillis)}. Защита от отката сохранена."
                                })
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text("Загрузить и проверить свежий каталог")
                            }
                            OutlinedButton(
                                enabled = !busy && verifiedCatalog != null,
                                onClick = {
                                    val host = ip.trim()
                                    val adbPort = port.toIntOrNull()
                                    if (host.isBlank() || adbPort == null || adbPort !in 1..65535) {
                                        status = "Укажи IP и порт ADB телевизора"
                                    } else {
                                        runTask({
                                            val catalog = verifiedCatalog
                                                ?: throw Exception("Сначала проверь подписанный каталог")
                                            connectWithRetry(context, host, adbPort) { adb ->
                                                val installed = linkedMapOf<String, Long>()
                                                catalog.modules.forEach { module ->
                                                    val pathOutput = readOnlyShellText(adb, "pm path ${module.packageName}")
                                                    if (pathOutput.lineSequence().any { it.startsWith("package:") }) {
                                                        val details = readOnlyShellText(adb, "dumpsys package ${module.packageName}")
                                                        val code = Regex("versionCode=(\\d+)").find(details)
                                                            ?.groupValues?.get(1)?.toLongOrNull()
                                                            ?: throw Exception("Не удалось прочитать versionCode: ${module.packageName}")
                                                        installed[module.packageName] = code
                                                    }
                                                }
                                                activity.runOnUiThread {
                                                    installedCatalogVersions = installed
                                                    installedCatalogScanAt = java.time.Instant.now().toString()
                                                }
                                                "Сканирование завершено: установлено дополнений ${installed.size} из ${catalog.modules.size}. " +
                                                    installed.entries.joinToString { "${it.key}: v${it.value}" }
                                            }
                                        })
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Сканировать установленные модули на ТВ")
                            }
                            if (installedCatalogScanAt.isNotBlank()) {
                                Text(
                                    "Последняя проверка устройства: $installedCatalogScanAt • обнаружено: ${installedCatalogVersions.size}",
                                    color = TextMuted,
                                    fontSize = 10.sp
                                )
                            }
                            verifiedCatalog?.let { catalog ->
                                Text(
                                    "КАТАЛОГ ДОПОЛНЕНИЙ • версия ${catalog.sequence}",
                                    color = GoldLight,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    "Срок действия: ${java.time.Instant.ofEpochMilli(catalog.expiresAtMillis)}. " +
                                        "Подпись каталога проверена. Установка доступна только для уровней Verified и Community.",
                                    color = TextMuted,
                                    fontSize = 11.sp
                                )
                                catalog.modules.forEach { module ->
                                    val catalogHead = module.versions.maxByOrNull { it.versionCode }
                                    val latest = module.versions.filterNot { it.revoked }.maxByOrNull { it.versionCode }
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFF211B10)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(module.name, color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                            Text(module.summary, color = TextMain, fontSize = 12.sp)
                                            Text(
                                                "${module.packageName} • ${module.publisher} • ${module.tier.uppercase()}",
                                                color = TextMuted,
                                                fontSize = 10.sp
                                            )
                                            Text(module.description, color = TextMuted, fontSize = 11.sp)
                                            if (module.versions.size > 1) {
                                                Text("ИСТОРИЯ ВЕРСИЙ", color = GoldLight, fontSize = 10.sp)
                                                module.versions.sortedByDescending { it.versionCode }.forEach { entry ->
                                                    Text(
                                                        "${entry.versionName} • код ${entry.versionCode} • ${entry.size / 1024} КБ" +
                                                            if (entry.revoked) " • ОТОЗВАНА" else "",
                                                        color = if (entry.revoked) Color(0xFFFF8A80) else TextMuted,
                                                        fontSize = 10.sp
                                                    )
                                                }
                                            }
                                            val installedCode = installedCatalogVersions[module.packageName]
                                            val latestCode = latest?.versionCode
                                            val updateAvailable = installedCode != null && latestCode != null && latestCode > installedCode
                                            val installedLabel = when {
                                                installedCode == null -> "Не установлено на ТВ"
                                                updateAvailable -> "Установлена версия $installedCode • доступно обновление до $latestCode"
                                                latestCode != null && installedCode == latestCode -> "Установлена актуальная версия $installedCode"
                                                latestCode != null && installedCode > latestCode -> "На ТВ версия $installedCode новее каталога ($latestCode); установка заблокирована"
                                                else -> "Установлена версия $installedCode"
                                            }
                                            Text(installedLabel, color = if (updateAvailable) Color(0xFFFFD98A) else TextMuted, fontSize = 11.sp)
                                            if (latest != null) {
                                                Text(
                                                    "Версия ${latest.versionName} (код ${latest.versionCode}) • ${latest.size / 1024} КБ • min SDK ${latest.minSdk}",
                                                    color = TextMain,
                                                    fontSize = 11.sp
                                                )
                                                Text(
                                                    "Сеть: ${latest.networkStatement}",
                                                    color = TextMuted,
                                                    fontSize = 10.sp
                                                )
                                                if (latest.permissions.isNotEmpty()) {
                                                    Text("Разрешения:", color = GoldLight, fontSize = 11.sp)
                                                    latest.permissions.forEach { permission ->
                                                        Text(
                                                            "• ${permission.first}: ${permission.second}",
                                                            color = TextMuted,
                                                            fontSize = 10.sp
                                                        )
                                                    }
                                                }
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(onClick = { uriHandler.openUri(module.source) }) {
                                                    Text("Источник проекта")
                                                }
                                                Button(
                                                    enabled = !busy && latest != null &&
                                                        (module.tier == "verified" || module.tier == "community") &&
                                                        latest?.revoked == false &&
                                                        catalog.expiresAtMillis > System.currentTimeMillis() &&
                                                        (installedCode == null || latestCode != null && installedCode < latestCode),
                                                    onClick = { installCatalogModule(module) }
                                                ) {
                                                    Text(
                                                        when {
                                                            installedCode == null -> "Проверить и установить"
                                                            updateAvailable -> "Проверить и обновить"
                                                            latestCode != null && installedCode >= latestCode -> "Уже актуально"
                                                            else -> "Установить"
                                                        }
                                                    )
                                                }
                                            }
                                            if (module.tier != "verified" && module.tier != "community") {
                                                Text(
                                                    "Установка заблокирована уровнем доверия: ${module.tier}",
                                                    color = Color(0xFFFFD98A),
                                                    fontSize = 10.sp
                                                )
                                            }
                                            if (catalogHead?.revoked == true) {
                                                Text(
                                                    if (latest == null) "Все версии модуля отозваны; установка заблокирована."
                                                    else "Последняя версия ${catalogHead.versionName} (код ${catalogHead.versionCode}) отозвана. Для установки выбрана самая новая неотозванная версия ${latest.versionName} (код ${latest.versionCode}).",
                                                    color = Color(0xFFFF8A80),
                                                    fontSize = 10.sp
                                                )
                                            }
                                        }
                                    }
                                }
                            } ?: Text(
                                "Каталог дополнений пока не загружен. Сначала проверь встроенную подпись или загрузи свежий каталог.",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
Text("МОДУЛИ CLEAN YOUR TV", color = GoldLight, style = MaterialTheme.typography.titleMedium)
                            Text("В APK встроены официальные Clean Your TV Launcher и Curtain из закреплённой версии 0.4.8. Перед установкой проверяются SHA-256, подпись разработчика, package name и совместимость Android TV. Перед обновлением сохраняются прежние APK; при ошибке приложение проверяет откат. Более новые версии модулей на телевизоре не заменяются более старыми. Импортировать оригинальный APK не нужно.", color = TextMuted, fontSize = 12.sp)
                            Button(enabled = !busy, onClick = { installCleanYourTvModules() }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (busy) "Установка модулей..." else "Установить / обновить модули автоматически")
                            }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim(); val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Укажи IP и порт ADB"
                                else runTask({ connectWithRetry(context, host, p) { adb ->
                                    fun moduleVersion(packageName: String): String {
                                        val pathResult = readOnlyShellText(adb, "pm path $packageName")
                                        if (!pathResult.contains("package:")) return "не установлен"
                                        val details = readOnlyShellText(adb, "dumpsys package $packageName")
                                        val versionName = Regex("versionName=([^\\s]+)").find(details)?.groupValues?.get(1) ?: "неизвестна"
                                        val versionCode = Regex("versionCode=(\\d+)").find(details)?.groupValues?.get(1)
                                        return if (versionCode != null) "$versionName (код $versionCode)" else versionName
                                    }
                                    val launcherVersion = moduleVersion("com.gathin.tvhome")
                                    val curtainVersion = moduleVersion("tv.cleanyour.curtain")
                                    "Состояние модулей на телевизоре:\\nLauncher: $launcherVersion\\nCurtain: $curtainVersion"
                                } })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Проверить версии и состояние модулей") }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim(); val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Укажи IP и порт ADB"
                                else runTask({ connectWithRetry(context, host, p) { adb ->
                                    shellText(adb, "monkey -p com.gathin.tvhome -c android.intent.category.LAUNCHER 1")
                                    "Запрос запуска Clean Your TV Launcher отправлен на телевизор."
                                } })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Открыть Launcher") }
                            Button(enabled = !busy, onClick = { pendingLauncherHandover = true }, modifier = Modifier.fillMaxWidth()) {
                                Text("Безопасно назначить Clean Your TV Launcher главным")
                            }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim(); val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Укажи IP и порт ADB"
                                else runTask({ connectWithRetry(context, host, p) { adb ->
                                    shellText(adb, "am start -a android.settings.HOME_SETTINGS")
                                    "Открыты системные настройки выбора домашнего экрана. Штатный Launcher не отключён."
                                } })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Выбор домашнего экрана вручную") }
                            if (hasLauncherHandover) {
                                OutlinedButton(enabled = !busy, onClick = {
                                    val host = ip.trim(); val p = port.toIntOrNull()
                                    if (host.isBlank() || p == null || p !in 1..65535) status = "Укажи IP и порт ADB"
                                    else runTask({ connectWithRetry(context, host, p) { adb ->
                                        restoreStockHomeAfterHandover(context, adb)
                                    } }, { result ->
                                        if (result.startsWith("Штатный домашний экран восстановлен")) hasLauncherHandover = false
                                    })
                                }, modifier = Modifier.fillMaxWidth()) { Text("Аварийно вернуть штатный домашний экран") }
                            }
                            if (pendingLauncherHandover) {
                                AlertDialog(
                                    onDismissRequest = {
                                        pendingLauncherHandover = false
                                        if (pendingMaintenanceHomeHandover) {
                                            val identity = maintenanceDeviceIdentityForLauncher
                                            val outcome = "Launcher и Curtain установлены и проверены; переключение Home отменено пользователем"
                                            if (identity != null && updateLatestMaintenanceLauncherHistory(context, identity, outcome)) {
                                                maintenanceRunHistory = loadMaintenanceRunHistory(context)
                                            } else {
                                                status = "Переключение Home отменено, но результат не удалось записать в историю обслуживания."
                                            }
                                            automationReport = automationReport +
                                                "\n\nРЕЗУЛЬТАТ ПЕРЕКЛЮЧЕНИЯ HOME\n" + outcome
                                            pendingMaintenanceHomeHandover = false
                                        }
                                    },
                                    title = { Text("Переключить главный экран?") },
                                    text = { Text("Сначала приложение проверит запуск Clean Your TV Launcher и сохранит способ возврата. На LERAN 32SN4500 Yandex Home останется установленным и включённым — изменится только предпочтительный главный экран Android. На других поддерживаемых моделях штатный Launcher может быть отключён. При ошибке будет предпринята попытка автоматического отката. Продолжить?") },
                                    confirmButton = {
                                        TextButton(enabled = !busy, onClick = {
                                            pendingLauncherHandover = false
                                            val maintenanceHandover = pendingMaintenanceHomeHandover
                                            val host = ip.trim(); val p = port.toIntOrNull()
                                            if (host.isBlank() || p == null || p !in 1..65535) {
                                                status = "Укажи IP и порт ADB"
                                                if (maintenanceHandover) {
                                                    val identity = maintenanceDeviceIdentityForLauncher
                                                    val outcome = "Ошибка переключения Home: не указан корректный адрес ADB"
                                                    if (identity != null && updateLatestMaintenanceLauncherHistory(context, identity, outcome)) {
                                                        maintenanceRunHistory = loadMaintenanceRunHistory(context)
                                                    } else {
                                                        status = "Не удалось записать ошибку переключения Home в историю обслуживания."
                                                    }
                                                    automationReport = automationReport + "\n\nРЕЗУЛЬТАТ ПЕРЕКЛЮЧЕНИЯ HOME\n" + outcome
                                                    pendingMaintenanceHomeHandover = false
                                                }
                                            } else runTask({ connectWithRetry(context, host, p) { adb ->
                                                handOverToCleanYourTvLauncher(context, adb)
                                            } }, { result ->
                                                hasLauncherHandover = settings.getString("launcher_handover_stock_package", null) != null
                                                if (maintenanceHandover) {
                                                    val identity = maintenanceDeviceIdentityForLauncher
                                                    val outcome = maintenanceHomeHandoverHistoryOutcome(result)
                                                    if (identity != null && updateLatestMaintenanceLauncherHistory(context, identity, outcome)) {
                                                        maintenanceRunHistory = loadMaintenanceRunHistory(context)
                                                    } else if (identity != null) {
                                                        status = "$result\n⚠ Не удалось записать результат переключения Home в историю обслуживания."
                                                    }
                                                    automationReport = automationReport + "\n\nРЕЗУЛЬТАТ ПЕРЕКЛЮЧЕНИЯ HOME\n" + outcome
                                                    pendingMaintenanceHomeHandover = false
                                                }
                                            })
                                        }) { Text("Проверить и переключить") }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = {
                                            pendingLauncherHandover = false
                                            if (pendingMaintenanceHomeHandover) {
                                                val identity = maintenanceDeviceIdentityForLauncher
                                                val outcome = "Launcher и Curtain установлены и проверены; переключение Home отменено пользователем"
                                                if (identity != null && updateLatestMaintenanceLauncherHistory(context, identity, outcome)) {
                                                    maintenanceRunHistory = loadMaintenanceRunHistory(context)
                                                } else {
                                                    status = "Переключение Home отменено, но результат не удалось записать в историю обслуживания."
                                                }
                                                automationReport = automationReport +
                                                    "\n\nРЕЗУЛЬТАТ ПЕРЕКЛЮЧЕНИЯ HOME\n" + outcome
                                                pendingMaintenanceHomeHandover = false
                                            }
                                        }) { Text("Отмена") }
                                    }
                                )
                            }
                            Text("Автоматическое переключение работает только с распознанными штатными пакетами Google TV / Android TV / Xiaomi TV. Перед отключением проверяется запуск нового Launcher, исходный компонент сохраняется для отката, а результат назначения Home проверяется повторно. Если производитель использует неизвестный Launcher, автоматическое переключение заблокировано — используй системный выбор Home.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            OutlinedButton(enabled = !busy, onClick = { pendingModuleRemoval = true }, modifier = Modifier.fillMaxWidth()) { Text("Удалить модули Clean Your TV") }
                            Text("Удаление затронет только пакеты Clean Your TV для пользователя телевизора. Перед удалением выбери штатный домашний экран в системных настройках.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            Text("В исходном APK Clean Your TV 0.4.8 доступны два извлекаемых Android-модуля: Launcher и Curtain. Профили устройств, справочник пакетов, локальный аудит приватности, резервирование конфигурации и просмотр профилей доступны в отдельных разделах приложения. Другие дополнительные APK-модули не входят в выбранный исходный APK и не устанавливаются автоматически.", color = TextMuted, fontSize = 11.sp)
                        }
                    }
                    if (pendingModuleRemoval) {
                        AlertDialog(
                            onDismissRequest = { pendingModuleRemoval = false },
                            title = { Text("Удалить модули Clean Your TV?") },
                            text = { Text("Будут удалены только пакеты com.gathin.tvhome и tv.cleanyour.curtain для пользователя телевизора. TV APK Installer и другие приложения не затрагиваются. Сначала выбери штатный домашний экран в системных настройках. Продолжить?") },
                            confirmButton = {
                                TextButton(enabled = !busy, onClick = {
                                    pendingModuleRemoval = false
                                    val host = ip.trim()
                                    val p = port.toIntOrNull()
                                    if (host.isBlank() || p == null || p !in 1..65535) {
                                        status = "Сначала укажи IP и порт ADB"
                                    } else runTask({ connectWithRetry(context, host, p) { adb ->
                                        require(readPackageUninstallCapability(adb)) {
                                            "Package Manager не подтвердил поддержку удаления пакетов. Модули Clean Your TV не удалены."
                                        }
                                        val modulePackages = listOf("tv.cleanyour.curtain", "com.gathin.tvhome")
                                        val installedModules = modulePackages.filter { pkg ->
                                            readOnlyShellText(adb, "pm path $pkg").contains("package:")
                                        }
                                        require(installedModules.isNotEmpty()) { "Модули Clean Your TV на телевизоре не найдены." }
                                        val removed = mutableListOf<String>()
                                        val errors = mutableListOf<String>()
                                        installedModules.forEach { pkg ->
                                            val installed = try { readOnlyShellText(adb, "pm path $pkg").contains("package:") } catch (_: Exception) { false }
                                            if (installed) {
                                                try {
                                                    val result = shellText(adb, "pm uninstall --user 0 $pkg")
                                                    if (result.contains("Success", ignoreCase = true)) removed.add(pkg) else errors.add("$pkg: $result")
                                                } catch (e: Exception) { errors.add("$pkg: ${e.message}") }
                                            }
                                        }
                                        val left = listOf("com.gathin.tvhome", "tv.cleanyour.curtain").filter { pkg ->
                                            try { shellText(adb, "pm path $pkg").contains("package:") } catch (_: Exception) { false }
                                        }
                                        "Удалено модулей: ${removed.size}. Осталось установлено: ${left.size}." +
                                            if (errors.isEmpty() && left.isEmpty()) " Clean Your TV удалён." else "\nПроблемы: ${(errors + left.map { "$it всё ещё установлен" }).joinToString("; ")}"
                                    } })
                                }) { Text("Удалить") }
                            },
                            dismissButton = { TextButton(onClick = { pendingModuleRemoval = false }) { Text("Отмена") } }
                        )
                    }
                }
                if (section == "appearance") {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("ВНЕШНИЙ ВИД CLEAN YOUR TV", color = GoldLight, style = MaterialTheme.typography.titleMedium)
                            Text("Настройки записываются в config.json установленного Clean Your TV Launcher. После применения Launcher перезапустится. Если модуль ещё не установлен, сначала открой раздел «Модули Clean Your TV».", color = TextMuted, fontSize = 12.sp)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                Text("Приложений в ряду: $launcherColumns", color = TextMain)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(onClick = { launcherColumns = (launcherColumns - 1).coerceAtLeast(4) }) { Text("−") }
                                    OutlinedButton(onClick = { launcherColumns = (launcherColumns + 1).coerceAtMost(8) }) { Text("+") }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                Text("Рядов под доком: $launcherRowsBelowDock", color = TextMain)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(onClick = { launcherRowsBelowDock = (launcherRowsBelowDock - 1).coerceAtLeast(0) }) { Text("−") }
                                    OutlinedButton(onClick = { launcherRowsBelowDock = (launcherRowsBelowDock + 1).coerceAtMost(3) }) { Text("+") }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Название выбранного приложения", color = TextMain)
                                    Text("Показывать название над доком", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherDockTitle, onCheckedChange = { launcherDockTitle = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Отдельная полоса дока", color = TextMain)
                                    Text("Отключи, чтобы приложения были одной сеткой", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherDockRow, onCheckedChange = { launcherDockRow = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Анимации", color = TextMain)
                                    Text("Плавное перемещение фокуса", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherAnimations, onCheckedChange = { launcherAnimations = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Расширенные эффекты", color = TextMain)
                                    Text("Увеличение и подсветка плиток", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherAdvancedEffects, onCheckedChange = { launcherAdvancedEffects = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Библиотека приложений", color = TextMain)
                                    Text("Дополнительный список всех установленных приложений", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherAppLibrary, onCheckedChange = { launcherAppLibrary = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Компактные кнопки верхней панели", color = TextMain)
                                    Text("Только значки вместо подписей", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherIconOnlyButtons, onCheckedChange = { launcherIconOnlyButtons = it })
                            }
                            Button(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) {
                                    status = "Проверь IP и порт ADB"
                                } else {
                                    settings.edit()
                                        .putInt("launcher_columns", launcherColumns)
                                        .putInt("launcher_rows_below_dock", launcherRowsBelowDock)
                                        .putBoolean("launcher_dock_title", launcherDockTitle)
                                        .putBoolean("launcher_dock_row", launcherDockRow)
                                        .putBoolean("launcher_animations", launcherAnimations)
                                        .putBoolean("launcher_advanced_effects", launcherAdvancedEffects)
                                        .putBoolean("launcher_app_library", launcherAppLibrary)
                                        .putBoolean("launcher_icon_only_buttons", launcherIconOnlyButtons)
                                        .apply()
                                    runTask({
                                        connectWithRetry(context, host, p) { adb ->
                                            applyLauncherAppearance(adb, launcherColumns, launcherRowsBelowDock, launcherDockTitle, launcherDockRow,
                                                launcherAnimations, launcherAdvancedEffects, launcherAppLibrary, launcherIconOnlyButtons)
                                        }
                                    })
                                }
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (busy) "Применение..." else "Применить оформление на телевизоре")
                            }
                            Text("СВОИ ОБОИ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("Выбери фотографию или изображение из галереи. Оно будет уменьшено до разумного разрешения и передано в Clean Your TV Launcher как wallpaper.jpg.", color = TextMuted, fontSize = 11.sp)
                            OutlinedButton(enabled = !busy, onClick = { customWallpaperPicker.launch(arrayOf("image/*")) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Выбрать изображение из галереи")
                            }
                            Text(customWallpaperName, color = TextMain, fontSize = 12.sp)
                            Text("Затемнение обоев: ${customWallpaperDim.toInt()}%", color = TextMain)
                            Slider(value = customWallpaperDim, onValueChange = { customWallpaperDim = it }, valueRange = 0f..80f, steps = 7)
                            Button(enabled = !busy && customWallpaperFile != null, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) {
                                    status = "Проверь IP и порт ADB"
                                } else runTask({
                                    val base = downloadCleanYourTvTheme(context, "cinema")
                                    val config = makeCustomWallpaperConfig(context, base.first, customWallpaperDim.toInt())
                                    connectWithRetry(context, host, p) { adb ->
                                        pushLauncherTheme(adb, "custom", config, customWallpaperFile!!)
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (busy) "Применение..." else "Применить мои обои")
                            }
                            Text("Собственные обои используют оформление Cinema как основу. Для возврата к готовому оформлению выбери любую готовую тему ниже.", color = TextMuted, fontSize = 11.sp)
                            Text("ПРИЛОЖЕНИЯ И ДОК", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("Настрой порядок приложений в доке и скрой ненужные плитки только на главном экране Clean Your TV. Приложения не удаляются и не отключаются.", color = TextMuted, fontSize = 11.sp)
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    connectWithRetry(context, host, p) { adb ->
                                        val found = readLauncherApps(adb)
                                        val current = try { readCurrentLauncherConfig(adb) } catch (_: Exception) { null }
                                        val dockText = current?.optJSONArray("dock_apps")?.let { array ->
                                            (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }.joinToString(", ")
                                        } ?: ""
                                        val hiddenText = current?.optJSONArray("hidden_apps")?.let { array ->
                                            (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }.joinToString(", ")
                                        } ?: ""
                                        val fill = current?.optBoolean("fill_dock", true) ?: true
                                        activity.runOnUiThread {
                                            launcherAvailablePackages = found
                                            if (current != null) {
                                                launcherDockPackages = dockText
                                                launcherHiddenPackages = hiddenText
                                                launcherFillDock = fill
                                                launcherIdleClockMinutes = current.optInt("home_idle_clock_minutes", 0).coerceIn(0, 60)
                                                launcherClockWallpaper = current.optBoolean("clock_wallpaper", false)
                                                launcherClockWallpaperDim = current.optInt("clock_wallpaper_dim", 50).coerceIn(0, 90).toFloat()
                                                launcherClockGlow = current.optBoolean("clock_glow", true)
                                                launcherBackOpensClock = current.optBoolean("back_opens_clock", false)
                                                launcherClockFormat = current.optString("clock_format", "system").takeIf { it in setOf("system", "12", "24") } ?: "system"
                                                launcherWallpaperRotationMinutes = current.optInt("wallpaper_rotation_minutes", 0).coerceIn(0, 120)
                                                launcherWallpaperOrder = current.optString("wallpaper_order", "shuffle").takeIf { it in setOf("sequential", "shuffle") } ?: "shuffle"
                                                launcherHomeLongPressHome = current.optBoolean("home_long_press_home", false)
                                                launcherRemoteKeyMappings = current.optJSONArray("app_keys")?.let { array ->
                                                    (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }.joinToString("\n")
                                                } ?: ""
                                                settings.edit()
                                                    .putString("launcher_dock_packages", dockText)
                                                    .putString("launcher_hidden_packages", hiddenText)
                                                    .putBoolean("launcher_fill_dock", fill)
                                                    .putInt("launcher_idle_clock_minutes", launcherIdleClockMinutes)
                                                    .putBoolean("launcher_clock_wallpaper", launcherClockWallpaper)
                                                    .putInt("launcher_clock_wallpaper_dim", launcherClockWallpaperDim.toInt())
                                                    .putBoolean("launcher_clock_glow", launcherClockGlow)
                                                    .putBoolean("launcher_back_opens_clock", launcherBackOpensClock)
                                                    .putString("launcher_clock_format", launcherClockFormat)
                                                    .putInt("launcher_wallpaper_rotation_minutes", launcherWallpaperRotationMinutes)
                                                    .putString("launcher_wallpaper_order", launcherWallpaperOrder)
                                                    .putBoolean("launcher_home_long_press_home", launcherHomeLongPressHome)
                                                    .putString("launcher_remote_key_mappings", launcherRemoteKeyMappings)
                                                    .apply()
                                            }
                                        }
                                        "Найдено приложений с TV-запуском: ${found.size}. " +
                                            if (current != null) "Текущие настройки дока и скрытых приложений загружены."
                                            else "Список получен, но config.json прочитать не удалось — существующие настройки не заменены."
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Загрузить приложения с телевизора") }
                            OutlinedTextField(
                                value = launcherAppFilter,
                                onValueChange = { launcherAppFilter = it },
                                label = { Text("Поиск приложения") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            if (launcherAvailablePackages.isNotEmpty()) {
                                Text("Найденные приложения • нажми «В док» или «Скрыть»", color = TextMuted, fontSize = 11.sp)
                                launcherAvailablePackages.filter { launcherAppFilter.isBlank() || it.contains(launcherAppFilter.trim(), ignoreCase = true) }.take(60).forEach { pkg ->
                                    val dockSet = launcherDockPackages.split(Regex("[,;\\s]+")).filter { it.isNotBlank() }.toSet()
                                    val hiddenSet = launcherHiddenPackages.split(Regex("[,;\\s]+")).filter { it.isNotBlank() }.toSet()
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                        Text(pkg, color = TextMain, fontSize = 10.sp, modifier = Modifier.weight(1f))
                                        TextButton(onClick = {
                                            val next = if (pkg in dockSet) dockSet - pkg else dockSet + pkg
                                            launcherDockPackages = next.joinToString(", ")
                                        }) { Text(if (pkg in dockSet) "Убрать" else "В док") }
                                        TextButton(onClick = {
                                            val next = if (pkg in hiddenSet) hiddenSet - pkg else hiddenSet + pkg
                                            launcherHiddenPackages = next.joinToString(", ")
                                        }) { Text(if (pkg in hiddenSet) "Показать" else "Скрыть") }
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = launcherDockPackages,
                                onValueChange = { launcherDockPackages = it },
                                label = { Text("Порядок дока — package names через запятую") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                maxLines = 4
                            )
                            OutlinedTextField(
                                value = launcherHiddenPackages,
                                onValueChange = { launcherHiddenPackages = it },
                                label = { Text("Скрытые приложения — package names") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                maxLines = 4
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Заполнять свободные места дока", color = TextMain)
                                    Text("Свободные слоты займут приложения из общей сетки", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherFillDock, onCheckedChange = { launcherFillDock = it })
                            }
                            Button(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) {
                                    status = "Проверь IP и порт ADB"
                                } else {
                                    val dock = try { parseLauncherPackageList(launcherDockPackages) } catch (e: Exception) { status = errorText(e); return@Button }
                                    val hidden = try { parseLauncherPackageList(launcherHiddenPackages) } catch (e: Exception) { status = errorText(e); return@Button }
                                    settings.edit()
                                        .putString("launcher_dock_packages", launcherDockPackages)
                                        .putString("launcher_hidden_packages", launcherHiddenPackages)
                                        .putBoolean("launcher_fill_dock", launcherFillDock)
                                        .apply()
                                    runTask({
                                        connectWithRetry(context, host, p) { adb ->
                                            applyLauncherAppLists(adb, dock, hidden, launcherFillDock)
                                        }
                                    })
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Применение..." else "Применить док и список приложений") }
                            Text("Список сохраняется в текущей конфигурации Launcher. Очистка поля дока возвращает док из темы; чтобы вернуть конкретную плитку, удали её package name из поля скрытых приложений.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            Text("РОТАЦИЯ ОБОЕВ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("Выбери несколько изображений — они сохранятся в приложении на телефоне и загрузятся в папку wallpapers Launcher. Поддерживаются JPEG, PNG и WebP: до 100 файлов, 10 МБ каждый, 50 МБ суммарно.", color = TextMuted, fontSize = 11.sp)
                            Text("Менять обои каждые: ${if (launcherWallpaperRotationMinutes <= 0) "выключено" else "$launcherWallpaperRotationMinutes мин."}", color = TextMain)
                            Slider(
                                value = launcherWallpaperRotationMinutes.toFloat(),
                                onValueChange = { launcherWallpaperRotationMinutes = ((it / 5f).toInt() * 5).coerceIn(0, 120) },
                                valueRange = 0f..120f,
                                steps = 23
                            )
                            Text("Порядок показа", color = TextMain)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(onClick = { launcherWallpaperOrder = "shuffle" }, modifier = Modifier.weight(1f)) {
                                    Text(if (launcherWallpaperOrder == "shuffle") "✓ Случайный" else "Случайный")
                                }
                                OutlinedButton(onClick = { launcherWallpaperOrder = "sequential" }, modifier = Modifier.weight(1f)) {
                                    Text(if (launcherWallpaperOrder == "sequential") "✓ По порядку" else "По порядку")
                                }
                            }
                            Button(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else {
                                    settings.edit()
                                        .putInt("launcher_wallpaper_rotation_minutes", launcherWallpaperRotationMinutes)
                                        .putString("launcher_wallpaper_order", launcherWallpaperOrder)
                                        .apply()
                                    runTask({
                                        connectWithRetry(context, host, p) { adb ->
                                            applyWallpaperRotationSettings(adb, launcherWallpaperRotationMinutes, launcherWallpaperOrder)
                                        }
                                    })
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Применить интервал и порядок обоев") }
                            OutlinedButton(enabled = !busy, onClick = { wallpaperCollectionPicker.launch("image/*") }, modifier = Modifier.fillMaxWidth()) {
                                Text("Выбрать и загрузить изображения")
                            }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    val directory = File(context.filesDir, "launcher_wallpapers")
                                    val files = directory.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()
                                    connectWithRetry(context, host, p) { adb ->
                                        uploadWallpaperCollection(adb, files, launcherWallpaperRotationMinutes, launcherWallpaperOrder)
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Повторно загрузить сохранённую коллекцию") }
                            OutlinedButton(enabled = !busy, onClick = { pendingWallpaperCollectionClear = true }, modifier = Modifier.fillMaxWidth()) {
                                Text("Очистить коллекцию на телевизоре")
                            }
                            if (pendingWallpaperCollectionClear) {
                                AlertDialog(
                                    onDismissRequest = { pendingWallpaperCollectionClear = false },
                                    title = { Text("Удалить коллекцию обоев с ТВ?") },
                                    text = { Text("Будут удалены изображения из папки wallpapers на телевизоре и выключена автоматическая ротация. Копии изображений на телефоне останутся — их можно будет загрузить снова. Продолжить?") },
                                    confirmButton = {
                                        TextButton(enabled = !busy, onClick = {
                                            val host = ip.trim()
                                            val p = port.toIntOrNull()
                                            if (host.isBlank() || p == null || p !in 1..65535) {
                                                status = "Проверь IP и порт ADB"
                                                pendingWallpaperCollectionClear = false
                                            } else {
                                                pendingWallpaperCollectionClear = false
                                                runTask({
                                                    connectWithRetry(context, host, p) { adb -> clearWallpaperCollectionOnTv(adb) }
                                                })
                                            }
                                        }) { Text("Удалить") }
                                    },
                                    dismissButton = { TextButton(onClick = { pendingWallpaperCollectionClear = false }) { Text("Отмена") } }
                                )
                            }
                            Text("Для ротации требуется коллекция изображений и интервал больше нуля. При повторной загрузке коллекция на телевизоре заменяется выбранной на телефоне.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            Text("ЧАСЫ И ЗАСТАВКА", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("Настрой часы на главном экране и системную заставку Clean Your TV. Авточасы появляются после бездействия, а системная заставка запускается по таймеру Android TV.", color = TextMuted, fontSize = 11.sp)
                            Text("Показывать часы после бездействия: ${if (launcherIdleClockMinutes <= 0) "выключено" else "через $launcherIdleClockMinutes мин."}", color = TextMain)
                            Slider(
                                value = launcherIdleClockMinutes.toFloat(),
                                onValueChange = { launcherIdleClockMinutes = ((it / 5f).toInt() * 5).coerceIn(0, 60) },
                                valueRange = 0f..60f,
                                steps = 11
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Показывать обои на экране часов", color = TextMain)
                                    Text("Использовать текущие обои Launcher", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherClockWallpaper, onCheckedChange = { launcherClockWallpaper = it })
                            }
                            Text("Затемнение обоев часов: ${launcherClockWallpaperDim.toInt()}%", color = TextMain)
                            Slider(
                                value = launcherClockWallpaperDim,
                                onValueChange = { launcherClockWallpaperDim = it },
                                valueRange = 0f..90f,
                                steps = 8,
                                enabled = launcherClockWallpaper
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Цветное свечение часов", color = TextMain)
                                    Text("На OLED можно отключить для чистого чёрного фона", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherClockGlow, onCheckedChange = { launcherClockGlow = it })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Кнопка Назад открывает часы", color = TextMain)
                                    Text("Только на главном экране Launcher", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherBackOpensClock, onCheckedChange = { launcherBackOpensClock = it })
                            }
                            Text("Формат времени", color = TextMain)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(onClick = { launcherClockFormat = "system" }, modifier = Modifier.weight(1f)) { Text(if (launcherClockFormat == "system") "✓ Системный" else "Системный") }
                                OutlinedButton(onClick = { launcherClockFormat = "12" }, modifier = Modifier.weight(1f)) { Text(if (launcherClockFormat == "12") "✓ 12 ч" else "12 ч") }
                                OutlinedButton(onClick = { launcherClockFormat = "24" }, modifier = Modifier.weight(1f)) { Text(if (launcherClockFormat == "24") "✓ 24 ч" else "24 ч") }
                            }
                            Button(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else {
                                    settings.edit()
                                        .putInt("launcher_idle_clock_minutes", launcherIdleClockMinutes)
                                        .putBoolean("launcher_clock_wallpaper", launcherClockWallpaper)
                                        .putInt("launcher_clock_wallpaper_dim", launcherClockWallpaperDim.toInt())
                                        .putBoolean("launcher_clock_glow", launcherClockGlow)
                                        .putBoolean("launcher_back_opens_clock", launcherBackOpensClock)
                                        .putString("launcher_clock_format", launcherClockFormat)
                                        .apply()
                                    runTask({
                                        connectWithRetry(context, host, p) { adb ->
                                            applyLauncherClockSettings(adb, launcherIdleClockMinutes, launcherClockWallpaper,
                                                launcherClockWallpaperDim.toInt(), launcherClockGlow, launcherBackOpensClock, launcherClockFormat)
                                        }
                                    })
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Применение..." else "Применить настройки часов") }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    connectWithRetry(context, host, p) { adb -> configureClockDream(context, adb, true) }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Установить системную заставку Clean Your TV") }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    connectWithRetry(context, host, p) { adb -> configureClockDream(context, adb, false) }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Отключить заставку Clean Your TV") }
                            Text("Системная заставка использует тайм-аут Android TV. После включения откроются настройки заставки, где можно выбрать время запуска. Другие заставки не удаляются.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            Text("ПОЛНАЯ РЕЗЕРВНАЯ КОПИЯ LAUNCHER", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("ZIP содержит config.json, текущий wallpaper.jpg (если доступен) и коллекцию ротации, сохранённую этим приложением на телефоне. Обои из сторонних источников, не сохранённые здесь, могут не попасть в архив.", color = TextMuted, fontSize = 11.sp)
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    connectWithRetry(context, host, p) { adb ->
                                        val (archive, hasWallpaper, collectionCount) = exportLauncherBackup(context, adb)
                                        activity.runOnUiThread {
                                            pendingLauncherBackupFile = archive
                                            pendingLauncherBackupHasWallpaper = hasWallpaper
                                            pendingLauncherBackupCollectionCount = collectionCount
                                        }
                                        "ZIP подготовлен: конфигурация, ${if (hasWallpaper) "текущие обои" else "без файла обоев"}, коллекция: $collectionCount."
                                    }
                                }, onFinished = { result ->
                                    if (result.startsWith("Ошибка:")) {
                                        status = result
                                    } else {
                                        status = "Выбери место для сохранения ZIP-резервной копии."
                                        launcherBackupExporter.launch("cleanyourtv-backup.zip")
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Создать полную ZIP-копию") }
                            OutlinedButton(enabled = !busy, onClick = {
                                launcherBackupImporter.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                            }, modifier = Modifier.fillMaxWidth()) { Text("Восстановить ZIP-копию") }
                            Text("Восстановление заменит config.json, текущий wallpaper.jpg и коллекцию ротации, если она есть в архиве. Если коллекции в архиве нет, существующая на телевизоре коллекция не меняется.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            Text("РЕЗЕРВНАЯ КОПИЯ CONFIG.JSON", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("Экспорт сохраняет настройки темы, дока, скрытых приложений, часов и кнопок. Изображение обоев в этот JSON не входит — для него используй выбор обоев отдельно.", color = TextMuted, fontSize = 11.sp)
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    connectWithRetry(context, host, p) { adb -> readCurrentLauncherConfig(adb).toString(2) }
                                }, onFinished = { result ->
                                    if (result.startsWith("Ошибка:")) {
                                        status = result
                                    } else {
                                        pendingLauncherConfigExport = result
                                        status = "Выбери место для сохранения config.json."
                                        launcherConfigExporter.launch("cleanyourtv-config.json")
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Экспортировать конфигурацию Launcher") }
                            OutlinedButton(enabled = !busy, onClick = {
                                launcherConfigImporter.launch(arrayOf("application/json", "text/*"))
                            }, modifier = Modifier.fillMaxWidth()) { Text("Восстановить конфигурацию из JSON") }
                            Text("Перед восстановлением можно экспортировать текущую конфигурацию. Импорт заменит config.json на телевизоре и перезапустит Launcher.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            Text("КНОПКИ ПУЛЬТА", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("Одна запись на строку. Можно назначить кнопку на приложение, действие или вход телевизора. Список текущих назначений загружается вместе с настройками Launcher.", color = TextMuted, fontSize = 11.sp)
                            matchedTvProfile?.profile?.takeIf { it.remoteKeyMappings.isNotEmpty() }?.let { profile ->
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        launcherRemoteKeyMappings = profile.remoteKeyMappings.joinToString("\n")
                                        settings.edit().putString("launcher_remote_key_mappings", launcherRemoteKeyMappings).apply()
                                        status = "Загружены назначения кнопок из профиля ${profile.id}. Нажми «Сохранить и включить обработку кнопок» для применения."
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Загрузить назначения кнопок профиля ${profile.id}") }
                            }
                            OutlinedTextField(
                                value = launcherRemoteKeyMappings,
                                onValueChange = { launcherRemoteKeyMappings = it },
                                label = { Text("Назначения кнопок") },
                                placeholder = { Text("KEYCODE_BUTTON_3:com.google.android.youtube.tv\nhold:KEYCODE_BUTTON_8:org.xbmc.kodi\nKEYCODE_PROG_RED:settings") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                maxLines = 8
                            )
                            Text("Форматы: KEYCODE_NAME:package, 190:package, scan:490:package, hold:KEYCODE_NAME:package. Действия: back, home, recents, mute, sleep, screensaver, settings, wifi, library, inputs. Также поддерживаются input:<id>, guide:<package> и package/.Activity.", color = TextMuted, fontSize = 10.sp)
                            Button(enabled = !busy, onClick = { pendingRemoteKeyEnable = true }, modifier = Modifier.fillMaxWidth()) {
                                Text("Сохранить и включить обработку кнопок")
                            }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    connectWithRetry(context, host, p) { adb -> disableLauncherRemoteMappings(adb) }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Очистить назначения кнопок") }
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else runTask({
                                    connectWithRetry(context, host, p) { adb ->
                                        shellText(adb, "am start -a android.settings.ACCESSIBILITY_SETTINGS")
                                        "Открыты настройки специальных возможностей телевизора."
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Открыть настройки специальных возможностей") }
                            OutlinedButton(enabled = !busy, onClick = { pendingHomeKeyServiceEnable = true }, modifier = Modifier.fillMaxWidth()) {
                                Text("Включить HomeKeyService для кнопки Home / All Apps")
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Долгое нажатие Home открывает Clean Your TV", color = TextMain)
                                    Text("Требуется HomeKeyService; меняет обработку удержания кнопки Home", color = TextMuted, fontSize = 11.sp)
                                }
                                Switch(checked = launcherHomeLongPressHome, onCheckedChange = { launcherHomeLongPressHome = it })
                            }
                            Button(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                if (host.isBlank() || p == null || p !in 1..65535) status = "Проверь IP и порт ADB"
                                else {
                                    settings.edit().putBoolean("launcher_home_long_press_home", launcherHomeLongPressHome).apply()
                                    runTask({
                                        connectWithRetry(context, host, p) { adb ->
                                            applyLauncherHomeKeySettings(adb, launcherHomeLongPressHome)
                                        }
                                    })
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Применить поведение кнопки Home") }
                            if (pendingHomeKeyServiceEnable) {
                                AlertDialog(
                                    onDismissRequest = { pendingHomeKeyServiceEnable = false },
                                    title = { Text("Включить HomeKeyService?") },
                                    text = { Text("Дополнительная служба нужна некоторым пультам, например Xiaomi, которые отправляют KEYCODE_ALL_APPS вместо обычного Home. Она может изменить поведение кнопки Home. Включай её только если обычное назначение кнопок не срабатывает. Отключить службу можно в настройках специальных возможностей.") },
                                    confirmButton = {
                                        TextButton(enabled = !busy, onClick = {
                                            val host = ip.trim()
                                            val p = port.toIntOrNull()
                                            if (host.isBlank() || p == null || p !in 1..65535) {
                                                status = "Проверь IP и порт ADB"
                                                pendingHomeKeyServiceEnable = false
                                            } else {
                                                pendingHomeKeyServiceEnable = false
                                                runTask({
                                                    connectWithRetry(context, host, p) { adb -> enableHomeKeyService(context, adb) }
                                                })
                                            }
                                        }) { Text("Включить") }
                                    },
                                    dismissButton = { TextButton(onClick = { pendingHomeKeyServiceEnable = false }) { Text("Отмена") } }
                                )
                            }
                            Text("InputKeyService получает только события нажатий кнопок пульта. На некоторых прошивках, включая отдельные версии TCL Android 12, фильтрация может влиять на удержание кнопок громкости. Если это произойдёт, отключи InputKeyService в настройках специальных возможностей.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            if (pendingRemoteKeyEnable) {
                                AlertDialog(
                                    onDismissRequest = { pendingRemoteKeyEnable = false },
                                    title = { Text("Включить обработку кнопок пульта?") },
                                    text = { Text("Будет включён InputKeyService — служба специальных возможностей Clean Your TV. Она обрабатывает события кнопок и запускает назначенные приложения или действия, не запрашивая содержимое экрана. На некоторых прошивках может измениться поведение удержания клавиш громкости. Продолжить?") },
                                    confirmButton = {
                                        TextButton(enabled = !busy, onClick = {
                                            val mappings = try { parseLauncherRemoteMappings(launcherRemoteKeyMappings) } catch (e: Exception) {
                                                status = errorText(e)
                                                pendingRemoteKeyEnable = false
                                                return@TextButton
                                            }
                                            val host = ip.trim()
                                            val p = port.toIntOrNull()
                                            if (host.isBlank() || p == null || p !in 1..65535) {
                                                status = "Проверь IP и порт ADB"
                                                pendingRemoteKeyEnable = false
                                            } else {
                                                pendingRemoteKeyEnable = false
                                                settings.edit().putString("launcher_remote_key_mappings", launcherRemoteKeyMappings).apply()
                                                runTask({
                                                    connectWithRetry(context, host, p) { adb ->
                                                        applyLauncherRemoteMappings(context, adb, launcherRemoteKeyMappings)
                                                    }
                                                })
                                            }
                                        }) { Text("Включить") }
                                    },
                                    dismissButton = { TextButton(onClick = { pendingRemoteKeyEnable = false }) { Text("Отмена") } }
                                )
                            }
                            Text("ГОТОВЫЕ ТЕМЫ CLEAN YOUR TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Text("Темы загружаются из официального открытого проекта Clean Your TV. Для установки нужны интернет на телефоне и подключение к телевизору.", color = TextMuted, fontSize = 11.sp)
                            (listOf("cinema" to "Кино", "arcade" to "Аркада", "console" to "Консоль", "horizon" to "Горизонт", "library" to "Библиотека", "mist" to "Туман", "quiet" to "Тихий чёрный экран") +
                                if (java.time.LocalDate.now().toString() <= "2026-11-10") listOf("diwali" to "Дивали (до 10 ноября)") else emptyList()
                            ).forEach { (themeId, label) ->
                                OutlinedButton(enabled = !busy, onClick = {
                                    val host = ip.trim()
                                    val p = port.toIntOrNull()
                                    if (host.isBlank() || p == null || p !in 1..65535) {
                                        status = "Проверь IP и порт ADB"
                                    } else runTask({
                                        val files = downloadCleanYourTvTheme(context, themeId)
                                        connectWithRetry(context, host, p) { adb ->
                                            val snapshot = saveLauncherThemeRollback(context, adb)
                                            "$snapshot ${pushLauncherTheme(adb, themeId, files.first, files.second)}"
                                        }
                                    })
                                }, modifier = Modifier.fillMaxWidth()) { Text("Применить тему: $label") }
                            }
                            Text("Для установки темы передаются config.json и wallpaper.jpg. Тема меняет визуальное оформление, сохраняя закреплённые и скрытые приложения, назначения кнопок, настройки часов и параметры ротации обоев.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            OutlinedButton(enabled = !busy, onClick = {
                                val host = ip.trim()
                                val p = port.toIntOrNull()
                                val snapshot = File(context.filesDir, "launcher-theme-rollback.zip")
                                if (host.isBlank() || p == null || p !in 1..65535) {
                                    status = "Проверь IP и порт ADB"
                                } else if (!snapshot.isFile) {
                                    status = "Автоматической копии пока нет. Сначала примени любую тему — копия создаётся перед её установкой."
                                } else runTask({
                                    connectWithRetry(context, host, p) { adb ->
                                        restoreLauncherBackupFile(context, snapshot, adb)
                                    }
                                })
                            }, modifier = Modifier.fillMaxWidth()) { Text("Вернуть оформление до последней темы") }
                            Text("Перед каждой установкой темы приложение автоматически сохраняет полную ZIP-копию текущей конфигурации, обоев и доступной коллекции. Кнопка выше возвращает состояние до последней установленной темы.", color = TextMuted, fontSize = 11.sp)
                        }
                    }
                }
                if (section != "usb" && devices.isNotEmpty()) {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("СОХРАНЁННЫЕ ТЕЛЕВИЗОРЫ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            devices.toList().forEach { device ->
                                OutlinedButton(onClick = {
                                    tvName = device.name
                                    ip = device.ip
                                    port = device.port.toString()
                                    status = "Выбран ${device.name}"
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Text("${device.name} • ${device.ip}:${device.port}")
                                }
                            }
                        }
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                    Text(status, modifier = Modifier.padding(16.dp), color = if (status.startsWith("Ошибка")) Color(0xFFFF7777) else GoldLight)
                }
            }
        } else {

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(15.dp)
            ) {

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { drawerScope.launch { drawerState.open() } }) {
                        Icon(Icons.Default.Menu, contentDescription = "Открыть меню", tint = GoldLight)
                    }
                    Icon(
                        Icons.Default.Tv,
                        contentDescription = null,
                        tint = Accent,
                        modifier = Modifier.size(42.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text("TV APK Installer", fontSize = 24.sp)
                        Text(
                            "Управление Android TV",
                            color = Color.LightGray
                        )
                    }
                }

                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("АВТОМАТИЧЕСКОЕ ОБСЛУЖИВАНИЕ", color = GoldLight, style = MaterialTheme.typography.titleMedium)
                        Text("Одна кнопка проверит Android TV, оценит память и хранилище и автоматически отключит только заранее разрешённые компоненты рекламы, телеметрии, демо и предустановленных приложений. Новые и неоднозначные компоненты останутся без изменений.", color = TextMuted, fontSize = 12.sp)
                        val canStartMaintenance = MaintenanceDashboardPolicy.canStartMaintenance(
                            busy = busy,
                            cleanupJournalCorrupt = cleanupJournalCorrupt,
                            hasPendingCleanupJournal = cleanupJournal != null
                        )
                        Button(enabled = canStartMaintenance, onClick = {
                            installLauncherAfterMaintenance = false
                            runAutomaticTvMaintenance()
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text("⚡ Проверить и оптимизировать ТВ")
                        }
                        Button(enabled = canStartMaintenance, onClick = {
                            installLauncherAfterMaintenance = true
                            runAutomaticTvMaintenance()
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text("⚡ Очистить ТВ и установить Launcher")
                        }
                        if (!busy && !canStartMaintenance) {
                            Text(
                                if (cleanupJournalCorrupt) {
                                    "Новое обслуживание заблокировано: сначала проверь повреждённый журнал восстановления."
                                } else {
                                    "Новое обслуживание заблокировано: сначала заверши проверку или восстановление предыдущей операции."
                                },
                                color = Color(0xFFFFD98A),
                                fontSize = 11.sp
                            )
                        }
                        if (busy && maintenanceProgress.isNotBlank()) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(maintenanceProgress, color = GoldLight, fontSize = 11.sp)
                        }
                        if ((dataStorageUsedPercent ?: 0) >= 90) {
                            Text("Хранилище заполнено на ${dataStorageUsedPercent}%. Можно безопасно попросить Android освободить только кэш приложений.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                            OutlinedButton(
                                enabled = canStartMaintenance,
                                onClick = { pendingCacheTrim = true },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Очистить кэш приложений") }
                        }
                        Text("Выбранное устройство: ${if (ip.isBlank()) "не выбрано" else "$tvName • $ip:$port"}", color = TextMuted, fontSize = 11.sp)
                    }
                }

                if (cleanupJournalCorrupt || cleanupJournal != null) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Panel),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                if (cleanupJournalCorrupt) "ТРЕБУЕТСЯ ПРОВЕРКА ЖУРНАЛА ВОССТАНОВЛЕНИЯ"
                                else "ЕСТЬ НЕЗАВЕРШЁННАЯ ОПЕРАЦИЯ",
                                color = Color(0xFFFFD98A),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                if (cleanupJournalCorrupt) {
                                    "Журнал восстановления повреждён или не читается. Новая очистка заблокирована; исходные данные сохранены."
                                } else {
                                    val journal = cleanupJournal!!
                                    "Операция от ${java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", displayLocale).format(java.util.Date(journal.createdAt))}: подтверждено ${journal.completedPackages.size} из ${journal.plannedPackages.size}. Перед продолжением требуется сверка состояния телевизора."
                                },
                                color = TextMain,
                                fontSize = 11.sp
                            )
                            OutlinedButton(
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    showSettings = false
                                    activeSection = "clean"
                                }
                            ) {
                                Text(if (cleanupJournalCorrupt) "Проверить журнал восстановления" else "Продолжить проверку или восстановление")
                            }
                        }
                    }
                }

                if (pendingCacheTrim) {
                    AlertDialog(
                        onDismissRequest = { pendingCacheTrim = false },
                        title = { Text("Очистить только кэш приложений?") },
                        text = {
                            Text("Android выполнит штатную команду Package Manager и попробует обеспечить не менее 512 МБ свободного места. Приложения не удаляются, личные данные и настройки не очищаются. Временные файлы кэша могут быть созданы приложениями заново. Продолжить?")
                        },
                        confirmButton = {
                            TextButton(enabled = MaintenanceDashboardPolicy.canStartMaintenance(
                                busy = busy,
                                cleanupJournalCorrupt = cleanupJournalCorrupt,
                                hasPendingCleanupJournal = cleanupJournal != null
                            ), onClick = {
                                pendingCacheTrim = false
                                val host = ip.trim()
                                val adbPort = port.toIntOrNull()
                                if (host.isBlank() || adbPort == null || adbPort !in 1..65535) {
                                    status = "Сначала выбери телевизор и проверь IP/порт ADB"
                                } else runTask({
                                    connectWithRetry(context, host, adbPort) { adb ->
                                        val result = trimTvApplicationCaches(adb)
                                        val diagnosticsSnapshot = readTvDiagnostics(adb)
                                        val healthAssessment = TvAutomationEngine.assessHealth(diagnosticsSnapshot)
                                        activity.runOnUiThread {
                                            diagnostics = diagnosticsSnapshot
                                            dataStorageUsedPercent = healthAssessment.dataUsedPercent
                                        }
                                        result + if (healthAssessment.warnings.isEmpty()) {
                                            "\nПовторная оценка ресурсов: ${healthAssessment.summary}."
                                        } else {
                                            "\n" + healthAssessment.warnings.joinToString("\n")
                                        }
                                    }
                                })
                            }) { Text("Очистить кэш") }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingCacheTrim = false }) { Text("Отмена") }
                        }
                    )
                }

                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("ЦЕНТР УПРАВЛЕНИЯ", color = GoldLight, style = MaterialTheme.typography.titleMedium)
                        Text("Все инструменты находятся в левом боковом меню. Открой меню ☰ и выбери нужный раздел.", color = TextMuted)
                        Text("Для Wi-Fi ADB, Clean Your TV, пульта и установки APK предусмотрено отдельное подключение к телевизору.", color = TextMuted, fontSize = 12.sp)
                        Button(onClick = { drawerScope.launch { drawerState.open() } }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Menu, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Открыть меню разделов")
                        }
                    }
                }

                if (showRemoteControl) {
                    Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("ПУЛЬТ УПРАВЛЕНИЯ", color = GoldLight, style = MaterialTheme.typography.titleMedium)
                            Text("Команды отправляются через Wi-Fi ADB на выбранный IP и порт. Сначала включи отладку и подключи телевизор.", color = TextMuted, fontSize = 11.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Spacer(Modifier.weight(1f))
                                OutlinedButton(enabled = !busy, onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 19); "Пульт: вверх" } }) }) { Text("▲") }
                                Spacer(Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 21); "Пульт: влево" } }) }) { Text("◀") }
                                Button(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 23); "Пульт: OK" } }) }) { Text("OK") }
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 22); "Пульт: вправо" } }) }) { Text("▶") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Spacer(Modifier.weight(1f))
                                OutlinedButton(enabled = !busy, onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 20); "Пульт: вниз" } }) }) { Text("▼") }
                                Spacer(Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 4); "Пульт: назад" } }) }) { Text("Назад") }
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 3); "Пульт: домой" } }) }) { Text("Домой") }
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 82); "Пульт: меню" } }) }) { Text("Меню") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 25); "Громкость уменьшена" } }) }) { Text("Громкость −") }
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 24); "Громкость увеличена" } }) }) { Text("Громкость +") }
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 164); "Звук переключён" } }) }) { Text("Mute") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 223); "Команда сна отправлена (если поддерживается)" } }) }) { Text("Сон") }
                                OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { runTask({ connectWithRetry(context, ip.trim(), port.toIntOrNull() ?: 5555) { adb -> sendTvKey(adb, 26); "Команда питания отправлена (если поддерживается)" } }) }) { Text("Питание") }
                            }
                            Text("Поддержка клавиш зависит от прошивки. Команды «Сон» и «Питание» могут быть заблокированы производителем.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                        }
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = Panel
                    )
                ) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "Мои телевизоры",
                            style = MaterialTheme.typography.titleMedium
                        )

                        if (devices.isEmpty()) {
                            Text(
                                "Сохранённых телевизоров пока нет",
                                color = Color.LightGray
                            )
                        }

                        devices.toList().forEach { device ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(device.name)
                                    Text(
                                        "${device.ip}:${device.port}",
                                        color = Color.LightGray,
                                        fontSize = 12.sp
                                    )
                                }

                                TextButton(
                                    onClick = {
                                        tvName = device.name
                                        ip = device.ip
                                        port = device.port.toString()
                                        usbMode = false
                                        status = "Выбран ${device.name}"
                                    }
                                ) {
                                    Text("Выбрать")
                                }

                                IconButton(
                                    onClick = {
                                        devices.remove(device)
                                        saveDevices(context, devices)
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Удалить"
                                    )
                                }
                            }
                            HorizontalDivider(color = Color.DarkGray)
                        }
                    }
                }

                if (showCleanYourTv) {
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Clean Your TV — управление устройством", style = MaterialTheme.typography.titleMedium)
                        Text(tvDetails, color = Color.LightGray, fontSize = 13.sp)
                        Text("Профиль устройства: ${detectTvProfile(tvDetails)}", color = GoldLight, fontSize = 13.sp)
                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                runTask({ refreshCleanYourTvProfileCatalog(context) }) { result ->
                                    if (result.startsWith("Каталог профилей обновлён")) {
                                        tvModelProfiles = loadTvModelProfiles(context)
                                    }
                                }
                            }
                        ) { Text("Проверить обновления каталога профилей") }
                        Text(
                            "Обновление загружает только JSON-каталог по HTTPS, проверяет структуру и число профилей, затем сохраняет его локально. Если обновление недоступно, встроенный каталог продолжает работать.",
                            color = TextMuted, fontSize = 10.sp
                        )
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { profileCatalogExpanded = !profileCatalogExpanded }
                        ) {
                            Text(if (profileCatalogExpanded) "Скрыть каталог профилей (${tvModelProfiles.size})" else "Каталог профилей устройств (${tvModelProfiles.size})")
                        }
                        if (profileCatalogExpanded) {
                            tvModelProfiles.sortedBy { it.id }.forEach { profile ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(tvProfileDisplayName(profile.id), color = GoldLight, fontSize = 12.sp)
                                    Text(
                                        "${profile.platform} • моделей: ${profile.models.size} • пакетов: ${profile.packages.size} • защищено: ${profile.neverDisable.size}",
                                        color = TextMain, fontSize = 10.sp
                                    )
                                    Text(
                                        "Бренд: ${profile.brand.ifBlank { "не указан" }} • SDK: ${profile.sdkMin?.toString() ?: "—"}–${profile.sdkMax?.toString() ?: "—"} • проверено: ${profile.testedBy} / ${profile.testedFirmware}",
                                        color = TextMuted, fontSize = 10.sp
                                    )
                                }
                                HorizontalDivider(color = Color.DarkGray)
                            }
                            Text("Профили показывают данные и правила из открытого каталога. Если устройство не совпадает с условиями профиля, его правила не применяются автоматически.", color = Color(0xFFFFD98A), fontSize = 10.sp)
                        }
                        OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                            val report = buildSupportReport(tvDetails, diagnostics)
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "TV APK Installer — отчёт диагностики")
                                putExtra(Intent.EXTRA_TEXT, report)
                            }
                            runCatching { activity.startActivity(Intent.createChooser(share, "Поделиться отчётом")) }
                                .onFailure { status = "Не удалось открыть меню отправки отчёта: ${it.message ?: "ошибка"}" }
                        }) { Text("Сформировать и поделиться отчётом") }
                        OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                            val report = buildHelpAddTvReport(tvDetails)
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "Clean Your TV — помощь с добавлением модели ТВ")
                                putExtra(Intent.EXTRA_TEXT, report)
                            }
                            runCatching { activity.startActivity(Intent.createChooser(share, "Поделиться данными модели")) }
                                .onFailure { status = "Не удалось открыть меню отправки: ${it.message ?: "ошибка"}" }
                        }) { Text("Помочь добавить эту модель ТВ") }

                        HorizontalDivider(color = Color.DarkGray)
                        Text("АВТОЗАПУСК ПРИ ВКЛЮЧЕНИИ TV", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                        Text("Поиск получателей BOOT_COMPLETED и LOCKED_BOOT_COMPLETED среди пользовательских приложений. Системные пакеты не изменяются.", color = Color.LightGray, fontSize = 11.sp)
                        OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                            val host = ip.trim()
                            val p = port.toIntOrNull() ?: 5555
                            runTask({
                                connectWithRetry(context, host, p) { adb ->
                                    val found = findAutoStartReceivers(adb)
                                    activity.runOnUiThread {
                                        autoStartReceivers = found
                                        autoStartLoaded = true
                                    }
                                    "Найдено компонентов автозапуска: ${found.size}"
                                }
                            })
                        }) { Text(if (autoStartLoaded) "Обновить список автозапуска" else "Найти автозапуск") }
                        if (!autoStartLoaded) {
                            Text("Сначала подключись к телевизору и нажми «Найти автозапуск».", color = TextMuted, fontSize = 11.sp)
                        } else if (autoStartReceivers.isEmpty() && disabledAutoStart.isEmpty()) {
                            Text("Получатели автозапуска не найдены или команда не поддерживается этой прошивкой.", color = TextMuted, fontSize = 11.sp)
                        }
                        autoStartReceivers.forEach { receiver ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(receiver.packageName, color = TextMain, fontSize = 12.sp)
                                Text(receiver.component.substringAfter("/"), color = TextMuted, fontSize = 11.sp)
                                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                    pendingAutoStartDisable = receiver.component
                                }) { Text("Отключить автозапуск этого компонента") }
                            }
                            HorizontalDivider(color = Color.DarkGray)
                        }
                        if (disabledAutoStart.isNotEmpty()) {
                            Text("Отключено в TV APK Installer: ${disabledAutoStart.size}", color = GoldLight)
                            disabledAutoStart.sorted().forEach { component ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(component, color = TextMuted, fontSize = 11.sp)
                                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                        val host = ip.trim()
                                        val p = port.toIntOrNull() ?: 5555
                                        runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                setAutoStartReceiverEnabledTracked(context, adb, component, true)
                                                "Автозапуск восстановлен: $component"
                                            }
                                        }, { result ->
                                            if (!result.startsWith("Ошибка")) {
                                                disabledAutoStart = disabledAutoStart - component
                                                settings.edit().putStringSet("disabled_autostart_components", disabledAutoStart).apply()
                                                autoStartReceivers = autoStartReceivers + AutoStartReceiver(component, component.substringBefore("/"))
                                            }
                                        })
                                    }) { Text("Восстановить автозапуск") }
                                }
                            }
                        }
                        if (pendingAutoStartDisable != null) {
                            AlertDialog(
                                onDismissRequest = { pendingAutoStartDisable = null },
                                title = { Text("Отключить автозапуск?") },
                                text = { Text("Компонент: ${pendingAutoStartDisable}\n\nПриложение может перестать выполнять фоновые задачи после включения телевизора. Само приложение не удаляется. Продолжить?") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val component = pendingAutoStartDisable ?: return@TextButton
                                        pendingAutoStartDisable = null
                                        val host = ip.trim()
                                        val p = port.toIntOrNull() ?: 5555
                                        runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                setAutoStartReceiverEnabledTracked(context, adb, component, false)
                                                "Автозапуск отключён: $component"
                                            }
                                        }, { result ->
                                            if (!result.startsWith("Ошибка")) {
                                                disabledAutoStart = disabledAutoStart + component
                                                settings.edit().putStringSet("disabled_autostart_components", disabledAutoStart).apply()
                                                autoStartReceivers = autoStartReceivers.filterNot { it.component == component }
                                            }
                                        })
                                    }) { Text("Отключить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingAutoStartDisable = null }) { Text("Отмена") }
                                }
                            )
                        }

                        Text("УПРАВЛЕНИЕ ТЕЛЕВИЗОРОМ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                            val host = ip.trim()
                            val p = port.toIntOrNull() ?: 5555
                            runTask({
                                connectWithRetry(context, host, p) { adb ->
                                    shellText(adb, "input keyevent 3")
                                    "На телевизоре открыт главный экран"
                                }
                            })
                        }) { Text("Открыть главный экран TV") }
                        OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                            val host = ip.trim()
                            val p = port.toIntOrNull() ?: 5555
                            runTask({
                                connectWithRetry(context, host, p) { adb ->
                                    shellText(adb, "am start -a android.settings.SETTINGS")
                                    "Открыты настройки телевизора"
                                }
                            })
                        }) { Text("Открыть настройки Android TV") }
                        OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                            showRebootConfirm = true
                        }) { Text("Перезагрузить телевизор") }
                        Text("Команды выполняются через Wi-Fi ADB. Перезагрузка требует отдельного подтверждения.", color = Color.LightGray, fontSize = 11.sp)

                        if (showRebootConfirm) {
                            AlertDialog(
                                onDismissRequest = { showRebootConfirm = false },
                                title = { Text("Перезагрузить телевизор?") },
                                text = { Text("Текущая ADB-сессия будет разорвана, телевизор перезапустится. После загрузки подключись снова.") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        showRebootConfirm = false
                                        val host = ip.trim()
                                        val p = port.toIntOrNull() ?: 5555
                                        runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                adb.shell("reboot")
                                                "Команда перезагрузки отправлена"
                                            }
                                        })
                                    }) { Text("Перезагрузить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showRebootConfirm = false }) { Text("Отмена") }
                                }
                            )
                        }

                        val activeProfile = matchedTvProfile?.profile
                        val cleanupCandidates = findCleanupCandidates(allPackages, packageFacts, activeProfile)
                        val verifiedCleanupCandidates = cleanupCandidates.filter {
                            packageDisableSupported &&
                                activeProfile?.automaticDisableTrusted == true &&
                                activeProfile.packages.containsKey(it) &&
                                it !in (activeProfile.neverDisable) &&
                                it !in disabledOnDevice &&
                                !isProtectedSystemPackage(it)
                        }
                        val autoApprovedCleanupCandidates = verifiedCleanupCandidates.filter {
                            activeProfile?.packages?.get(it)?.ask == false
                        }
                        val knownCandidates = cleanupCandidates.count { packageFacts.containsKey(it) || activeProfile?.packages?.containsKey(it) == true }
                        val privacyAudit = allPackages.mapNotNull { pkg ->
                            val fact = packageFacts[pkg]
                            val profileFact = activeProfile?.packages?.get(pkg)
                            val category = fact?.category ?: profileFact?.category ?: return@mapNotNull null
                            val name = fact?.name ?: pkg
                            val description = fact?.description ?: "Компонент указан в профиле этой модели; назначение следует проверить."
                            Triple(pkg, category, "$name — $description")
                        }
                        val privacyGroups = privacyAudit.groupBy { it.second }.toSortedMap()
                        val privacySensitive = privacyAudit.count { it.second in setOf("ads", "tracking", "voice", "brand") }
                        Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("АУДИТ ПРИВАТНОСТИ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    if (allPackages.isEmpty()) "Сначала определи устройство: аудит читает список установленных пакетов через ADB."
                                    else "Локальная проверка без отправки данных в интернет. Найдено ${privacyAudit.size} известных компонентов из ${allPackages.size}; рекламные, аналитические, голосовые и брендовые — ${privacySensitive}.",
                                    color = TextMuted, fontSize = 11.sp
                                )
                                privacyGroups.forEach { (category, entries) ->
                                    Text("${cleanupCategoryLabel(category)}: ${entries.size}", color = TextMain, fontSize = 12.sp)
                                }
                                OutlinedButton(
                                    enabled = allPackages.isNotEmpty(),
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { privacyAuditExpanded = !privacyAuditExpanded }
                                ) { Text(if (privacyAuditExpanded) "Скрыть результаты аудита" else "Подробный отчёт по пакетам") }
                                if (privacyAuditExpanded) {
                                    privacyGroups.forEach { (category, entries) ->
                                        Text(cleanupCategoryLabel(category).uppercase(), color = GoldLight, style = MaterialTheme.typography.labelMedium)
                                        entries.sortedBy { it.first }.forEach { (pkg, _, detail) ->
                                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(pkg, color = TextMain, fontSize = 11.sp)
                                                Text(detail, color = TextMuted, fontSize = 10.sp)
                                                if (pkg in disabledOnDevice) Text("Отключён на телевизоре", color = Color(0xFFFFD98A), fontSize = 10.sp)
                                            }
                                        }
                                    }
                                    Text("Категории и описания взяты из открытого справочника Clean Your TV и профиля устройства. Это инвентаризация известных пакетов, а не доказательство передачи данных конкретным приложением и не заключение о безопасности.", color = Color(0xFFFFD98A), fontSize = 10.sp)
                                }
                            }
                        }

                        if (cleanupJournalCorrupt) {
                            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("ЖУРНАЛ ВОССТАНОВЛЕНИЯ НЕ ЧИТАЕТСЯ", color = Color(0xFFFF8A80), style = MaterialTheme.typography.titleSmall)
                                    Text("Исходный журнал сохранён без изменений. Новая очистка заблокирована, автоматический откат не запускается. Нужна проверка данных журнала.", color = TextMain, fontSize = 12.sp)
                                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                        cleanupJournalCorrupt = hasCorruptCleanupJournal(context)
                                        cleanupJournal = loadCleanupJournal(context)
                                    }) { Text("Повторно проверить журнал") }
                                    OutlinedButton(
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = { corruptJournalExporter.launch("tv-apk-corrupt-cleanup-journal.json") }
                                    ) { Text("Экспортировать исходный журнал (JSON)") }
                                }
                            }
                        }

                        cleanupJournal?.let { journal ->
                            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("НЕЗАВЕРШЁННАЯ ОЧИСТКА", color = Color(0xFFFFD98A), style = MaterialTheme.typography.titleSmall)
                                    Text("Журнал от ${java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", displayLocale).format(java.util.Date(journal.createdAt))}. Отмечено завершёнными: ${journal.completedPackages.size} из ${journal.plannedPackages.size}.", color = TextMain, fontSize = 12.sp)
                                    journal.inFlightPackage?.let { pkg ->
                                        Text("Операция прервалась на пакете: $pkg. Его фактическое состояние неизвестно до повторной проверки.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                                    }
                                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                        val host = journal.host
                                        val p = journal.port
                                        if (host.isBlank() || p !in 1..65535) {
                                            status = "В журнале нет корректного адреса исходного телевизора"
                                        } else runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                require(readTvIdentity(adb) == journal.deviceIdentity) {
                                                    "Подключён другой телевизор. Проверка восстановления отменена."
                                                }
                                                val installed = readAllPackages(adb).toSet()
                                                val disabledNow = readDisabledPackages(adb)
                                                val plan = TvAutomationEngine.buildCleanupRecoveryPlan(
                                                    plannedPackages = journal.plannedPackages.toSet(),
                                                    completedPackages = (journal.completedPackages + listOfNotNull(journal.inFlightPackage)).toSet(),
                                                    installedPackages = installed,
                                                    disabledPackages = disabledNow,
                                                    baselineDisabledPackages = journal.baselineDisabledPackages.toSet(),
                                                    restoredPackages = journal.restoredPackages.toSet()
                                                )
                                                buildString {
                                                    append("Проверка завершена без изменений на ТВ. ")
                                                    append("Подтверждено отключённых: ${plan.confirmedCompletedPackages.size}; ")
                                                    append("можно безопасно повторить: ${plan.retryablePackages.size}; ")
                                                    append("конфликтов: ${plan.conflictPackages.size}.")
                                                    if (plan.retryablePackages.isNotEmpty()) append("\nКандидаты для продолжения: ${plan.retryablePackages.sorted().joinToString()}")
                                                    if (plan.conflictPackages.isNotEmpty()) append("\nНужна ручная проверка: ${plan.conflictPackages.sorted().joinToString()}")
                                                }
                                            }
                                        })
                                    }) { Text("Проверить состояние телевизора") }
                                    Text("Восстановление разрешено только на исходном телевизоре (проверяется производитель, модель, устройство и отпечаток прошивки).", color = TextMuted, fontSize = 11.sp)
                                    when (journal.cacheTrimState) {
                                        "running" -> Text("Кэш: операция прервалась или её результат не сохранён. Статус неизвестен; откат пакетов не возвращает кэш. Проверь хранилище ТВ перед повторной очисткой.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                                        "failed" -> Text("Кэш: очистка завершилась ошибкой. ${journal.cacheTrimOutcome}", color = Color(0xFFFF8A80), fontSize = 11.sp)
                                        "completed" -> Text("Кэш: команда очистки завершилась. ${journal.cacheTrimOutcome}", color = TextMuted, fontSize = 11.sp)
                                        else -> Unit
                                    }
                                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { pendingCleanupRollback = true }) {
                                        Text("Откатить незавершённую очистку")
                                    }
                                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                        val host = journal.host
                                        val p = journal.port
                                        if (host.isBlank() || p !in 1..65535) {
                                            status = "В журнале нет корректного адреса исходного телевизора"
                                        } else runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                require(readTvIdentity(adb) == journal.deviceIdentity) {
                                                    "Подключён другой телевизор. Продолжение отменено."
                                                }
                                                require(readPackageDisableCapability(adb)) {
                                                    "Телевизор не подтвердил поддержку безопасного отключения пакетов."
                                                }
                                                val installed = readAllPackages(adb).toSet()
                                                val disabledNow = readDisabledPackages(adb)
                                                val details = readTvDetails(adb)
                                                val profile = matchTvModelProfile(details, tvModelProfiles, packageFacts)?.profile
                                                val freshCandidates = findCleanupCandidates(installed.toList(), packageFacts, profile).toSet()
                                                val approved = TvAutomationEngine.automaticallyApprovedPackages(
                                                    packageReviewFlags = profile?.packages?.mapValues { it.value.ask }.orEmpty(),
                                                    trustedProfile = profile?.automaticDisableTrusted == true
                                                ) intersect freshCandidates
                                                val attempted = (journal.completedPackages + listOfNotNull(journal.inFlightPackage)).toSet()
                                                val recovery = TvAutomationEngine.buildCleanupRecoveryPlan(
                                                    plannedPackages = journal.plannedPackages.toSet(),
                                                    completedPackages = attempted,
                                                    installedPackages = installed,
                                                    disabledPackages = disabledNow,
                                                    baselineDisabledPackages = journal.baselineDisabledPackages.toSet(),
                                                    restoredPackages = journal.restoredPackages.toSet()
                                                )
                                                require(recovery.conflictPackages.isEmpty()) {
                                                    "Найдены противоречия в журнале: ${recovery.conflictPackages.sorted().joinToString()}. Сначала выполни ручную проверку."
                                                }
                                                val resume = TvAutomationEngine.buildCleanupResumePlan(
                                                    retryablePackages = recovery.retryablePackages,
                                                    installedPackages = installed,
                                                    disabledPackages = disabledNow,
                                                    profileApprovedPackages = approved,
                                                    protectedPackages = installed.filter { isProtectedSystemPackage(it) }.toSet(),
                                                    neverDisablePackages = profile?.neverDisable.orEmpty(),
                                                    baselineDisabledPackages = journal.baselineDisabledPackages.toSet(),
                                                    restoredPackages = journal.restoredPackages.toSet()
                                                )
                                                require(resume.rejectedPackages.isEmpty() && resume.safeToRetryPackages.isNotEmpty()) {
                                                    "Нет пакетов, которые можно безопасно продолжить. Отклонено: ${resume.rejectedPackages.sorted().joinToString()}"
                                                }
                                                "Проверка готова. Безопасно продолжить: ${resume.safeToRetryPackages.sorted().joinToString()}"
                                            }
                                        }) { result ->
                                            val prefix = "Проверка готова. Безопасно продолжить: "
                                            if (result.startsWith(prefix)) {
                                                pendingCleanupResumePackages = result.removePrefix(prefix).split(", ").filter { it.isNotBlank() }
                                            }
                                        }
                                    }) { Text("Подготовить безопасное продолжение") }
                                    pendingCleanupResumePackages?.let { packages ->
                                        AlertDialog(
                                            onDismissRequest = { pendingCleanupResumePackages = null },
                                            title = { Text("Продолжить прерванную очистку?") },
                                            text = { Text("Будут повторно проверены и отключены только эти пакеты: ${packages.joinToString()}. Перед каждым действием журнал будет сохранён, а после него состояние проверено. Продолжить?") },
                                            confirmButton = {
                                                TextButton(enabled = !busy, onClick = {
                                                    pendingCleanupResumePackages = null
                                                    val host = journal.host
                                                    val p = journal.port
                                                    runTask({
                                                        connectWithRetry(context, host, p) { adb ->
                                                            require(readTvIdentity(adb) == journal.deviceIdentity) {
                                                                "Подключён другой телевизор. Продолжение отменено."
                                                            }
                                                            require(readPackageDisableCapability(adb)) {
                                                                "Телевизор не подтвердил поддержку безопасного отключения пакетов."
                                                            }
                                                            val installed = readAllPackages(adb).toSet()
                                                            val disabledNow = readDisabledPackages(adb)
                                                            val details = readTvDetails(adb)
                                                            val profile = matchTvModelProfile(details, tvModelProfiles, packageFacts)?.profile
                                                            val freshCandidates = findCleanupCandidates(installed.toList(), packageFacts, profile).toSet()
                                                            val approved = TvAutomationEngine.automaticallyApprovedPackages(
                                                                packageReviewFlags = profile?.packages?.mapValues { it.value.ask }.orEmpty(),
                                                                trustedProfile = profile?.automaticDisableTrusted == true
                                                            ) intersect freshCandidates
                                                            val attempted = (journal.completedPackages + listOfNotNull(journal.inFlightPackage)).toSet()
                                                            val recovery = TvAutomationEngine.buildCleanupRecoveryPlan(
                                                                plannedPackages = journal.plannedPackages.toSet(),
                                                                completedPackages = attempted,
                                                                installedPackages = installed,
                                                                disabledPackages = disabledNow,
                                                                baselineDisabledPackages = journal.baselineDisabledPackages.toSet(),
                                                                restoredPackages = journal.restoredPackages.toSet()
                                                            )
                                                            require(recovery.conflictPackages.isEmpty()) {
                                                                "Состояние телевизора изменилось после предварительной проверки. Обнаружены конфликты: ${recovery.conflictPackages.sorted().joinToString()}. Ничего не изменено."
                                                            }
                                                            val resume = TvAutomationEngine.buildCleanupResumePlan(
                                                                retryablePackages = recovery.retryablePackages,
                                                                installedPackages = installed,
                                                                disabledPackages = disabledNow,
                                                                profileApprovedPackages = approved,
                                                                protectedPackages = installed.filter { isProtectedSystemPackage(it) }.toSet(),
                                                                neverDisablePackages = profile?.neverDisable.orEmpty(),
                                                                baselineDisabledPackages = journal.baselineDisabledPackages.toSet(),
                                                                restoredPackages = journal.restoredPackages.toSet()
                                                            )
                                                            require(resume.rejectedPackages.isEmpty() && resume.safeToRetryPackages == packages.toSet()) {
                                                                "Список безопасных пакетов изменился после подтверждения. Ничего не изменено; выполни проверку ещё раз."
                                                            }
                                                            var currentJournal = journal
                                                            val failures = mutableListOf<String>()
                                                            for ((index, pkg) in resume.safeToRetryPackages.sorted().withIndex()) {
                                                                updateMaintenanceProgress("Продолжаем очистку: пакет ${index + 1} из ${resume.safeToRetryPackages.size}: $pkg")
                                                                currentJournal = currentJournal.copy(inFlightPackage = pkg)
                                                                check(saveCleanupJournal(context, currentJournal)) {
                                                                    "Не удалось сохранить журнал перед изменением $pkg. Команда не отправлена."
                                                                }
                                                                activity.runOnUiThread { cleanupJournal = currentJournal }
                                                                runCatching { changePackageStateVerified(adb, pkg, false) }
                                                                val installedAfter = readAllPackages(adb).toSet()
                                                                val disabledAfter = readDisabledPackages(adb)
                                                                if (pkg in installedAfter && pkg in disabledAfter) {
                                                                    currentJournal = currentJournal.copy(
                                                                        completedPackages = (currentJournal.completedPackages + pkg).distinct(),
                                                                        inFlightPackage = null
                                                                    )
                                                                    check(saveCleanupJournal(context, currentJournal)) {
                                                                        "Пакет $pkg отключён, но результат не удалось сохранить. Журнал оставлен для проверки."
                                                                    }
                                                                    activity.runOnUiThread { cleanupJournal = currentJournal }
                                                                } else {
                                                                    failures += pkg
                                                                    // Keep inFlightPackage: command result is uncertain and must be reconciled later.
                                                                    break
                                                                }
                                                            }
                                                            if (failures.isEmpty()) {
                                                                val finalInstalled = readAllPackages(adb).toSet()
                                                                val finalDisabled = readDisabledPackages(adb)
                                                                // A package deliberately restored by rollback is no longer expected to be disabled.
                                                                val expectedDisabled = currentJournal.plannedPackages.toSet() -
                                                                    currentJournal.baselineDisabledPackages.toSet() -
                                                                    currentJournal.restoredPackages.toSet()
                                                                val verification = TvAutomationEngine.verifyCleanupState(
                                                                    plannedPackages = expectedDisabled,
                                                                    installedPackages = finalInstalled,
                                                                    disabledPackages = finalDisabled
                                                                )
                                                                val confirmed = verification.confirmedDisabledPackages.toList().sorted()
                                                                currentJournal = currentJournal.copy(completedPackages = confirmed, inFlightPackage = null)
                                                                check(saveCleanupJournal(context, currentJournal)) {
                                                                    "Не удалось сохранить итоговую проверку. Журнал оставлен."
                                                                }
                                                                val cleanupOutcome = if (verification.notConfirmedPackages.isEmpty()) {
                                                                    "Очистка завершена после восстановления"
                                                                } else {
                                                                    "Очистка продолжена частично"
                                                                }
                                                                check(appendCleanupHistory(context, currentJournal, cleanupOutcome, confirmed)) {
                                                                    "Не удалось сохранить историю очистки. Журнал оставлен."
                                                                }
                                                                check(updateLatestMaintenanceCleanupHistory(
                                                                    context,
                                                                    currentJournal.deviceIdentity,
                                                                    cleanupOutcome,
                                                                    confirmed
                                                                )) {
                                                                    "Не удалось обновить историю обслуживания. Журнал оставлен."
                                                                }
                                                                if (verification.notConfirmedPackages.isEmpty()) {
                                                                    check(clearCleanupJournal(context)) {
                                                                        "Операция завершена, но журнал не удалось очистить. Он сохранён для проверки."
                                                                    }
                                                                    activity.runOnUiThread {
                                                                        cleanupJournal = null
                                                                        cleanupHistory = loadCleanupHistory(context)
                                                                        maintenanceRunHistory = loadMaintenanceRunHistory(context)
                    maintenanceHistoryCorrupt = MaintenanceHistoryWritePolicy.isCorrupt(prefs(context).getString("maintenance_run_history", null))
                                                                    }
                                                                    "Продолжение очистки завершено. Проверено пакетов: ${confirmed.size}."
                                                                } else {
                                                                    activity.runOnUiThread {
                                                                        cleanupJournal = currentJournal
                                                                        maintenanceRunHistory = loadMaintenanceRunHistory(context)
                    maintenanceHistoryCorrupt = MaintenanceHistoryWritePolicy.isCorrupt(prefs(context).getString("maintenance_run_history", null))
                                                                    }
                                                                    "Очистка продолжена частично. Не подтверждены: ${verification.notConfirmedPackages.sorted().joinToString()}"
                                                                }
                                                            } else {
                                                                activity.runOnUiThread { cleanupJournal = currentJournal }
                                                                "Очистка остановлена: состояние пакета ${failures.joinToString()} не подтверждено. Журнал сохранён."
                                                            }
                                                        }
                                                    })
                                                }) { Text("Подтвердить продолжение") }
                                            },
                                            dismissButton = {
                                                TextButton(onClick = { pendingCleanupResumePackages = null }) { Text("Отмена") }
                                            }
                                        )
                                    }

                                    if (pendingCleanupRollback) {
                                        AlertDialog(
                                            onDismissRequest = { pendingCleanupRollback = false },
                                            title = { Text("Восстановить отключённые пакеты?") },
                                            text = { Text("Будут включены только пакеты, которые эта операция успела отключить: ${(journal.completedPackages + listOfNotNull(journal.inFlightPackage)).distinct().joinToString()}. Сначала будет проверено, что подключён именно исходный телевизор и сверено фактическое состояние пакетов. Продолжить?") },
                                            confirmButton = {
                                                TextButton(enabled = !busy, onClick = {
                                                    pendingCleanupRollback = false
                                                    val host = journal.host
                                                    val p = journal.port
                                                    if (host.isBlank() || p !in 1..65535) {
                                                        status = "В журнале нет корректного адреса исходного телевизора"
                                                    } else runTask({
                                                        connectWithRetry(context, host, p) { adb ->
                                                            require(readTvIdentity(adb) == journal.deviceIdentity) {
                                                                "Это не тот телевизор, на котором началась очистка. Откат отменён."
                                                            }
                                                            val installed = readAllPackages(adb).toSet()
                                                            val disabledNowOnTv = readDisabledPackages(adb)
                                                            val recoveryPlan = TvAutomationEngine.buildCleanupRecoveryPlan(
                                                                plannedPackages = journal.plannedPackages.toSet(),
                                                                completedPackages = (journal.completedPackages + listOfNotNull(journal.inFlightPackage)).toSet(),
                                                                installedPackages = installed,
                                                                disabledPackages = disabledNowOnTv,
                                                                baselineDisabledPackages = journal.baselineDisabledPackages.toSet(),
                                                                restoredPackages = journal.restoredPackages.toSet()
                                                            )
                                                            // Only packages whose disable operation is recorded as attempted AND is
                                                            // confirmed disabled on this TV are eligible for rollback.
                                                            val rollbackPackages = recoveryPlan.confirmedCompletedPackages.toList().sorted()
                                                            val recoveryConflicts = recoveryPlan.conflictPackages.toList().sorted()
                                                            val restored = mutableListOf<String>()
                                                            val failures = mutableListOf<String>()
                                                            var durableRollbackJournal = journal
                                                            rollbackPackages.forEach { pkg ->
                                                                durableRollbackJournal = durableRollbackJournal.copy(
                                                                    completedPackages = (rollbackPackages - restored.toSet()).toList(),
                                                                    inFlightPackage = pkg,
                                                                    restoredPackages = (journal.restoredPackages + restored).distinct()
                                                                )
                                                                check(saveCleanupJournal(context, durableRollbackJournal)) {
                                                                    "Не удалось сохранить этап восстановления для $pkg. Команда включения не отправлена."
                                                                }
                                                                if (pkg !in installed) {
                                                                    failures.add("$pkg (пакет отсутствует)")
                                                                } else {
                                                                    try {
                                                                        val before = readDisabledPackages(adb)
                                                                        if (pkg in before) changePackageStateVerified(adb, pkg, true)
                                                                    } catch (_: Exception) {
                                                                        // ADB may report an error after the device applied the change.
                                                                    }
                                                                    val verifiedDisabled = try {
                                                                        readDisabledPackages(adb)
                                                                    } catch (error: Exception) {
                                                                        throw IllegalStateException(
                                                                            "Связь с ТВ потеряна или состояние пакетов недоступно. " +
                                                                                "Журнал сохранён. Подключись повторно и запусти восстановление: $pkg",
                                                                            error
                                                                        )
                                                                    }
                                                                    if (pkg !in verifiedDisabled) {
                                                                        restored.add(pkg)
                                                                    } else {
                                                                        failures.add("$pkg (остался отключён)")
                                                                    }
                                                                }
                                                                val stillPending = rollbackPackages - restored.toSet()
                                                                durableRollbackJournal = durableRollbackJournal.copy(
                                                                    completedPackages = stillPending.toList(),
                                                                    inFlightPackage = null,
                                                                    restoredPackages = (journal.restoredPackages + restored).distinct()
                                                                )
                                                                check(saveCleanupJournal(context, durableRollbackJournal)) {
                                                                    "Не удалось надёжно сохранить результат восстановления $pkg. Журнал оставлен для повторной проверки."
                                                                }
                                                            }
                                                            val actualDisabledAfterRestore = readDisabledPackages(adb)
                                                            val rollbackVerification = TvAutomationEngine.verifyRollbackState(
                                                                rollbackPackages = rollbackPackages.toSet(),
                                                                installedPackages = installed,
                                                                disabledPackages = actualDisabledAfterRestore
                                                            )
                                                            val verifiedRestored = rollbackVerification.restoredPackages.toList().sorted()
                                                            // Keep journal conflicts unresolved; never clear the recovery record
                                                            // merely because the packages eligible for rollback were restored.
                                                            val remaining = (rollbackVerification.remainingPackages + recoveryConflicts).toList().distinct().sorted()
                                                            val rollbackOutcome = if (remaining.isEmpty()) "Откат завершён" else "Откат частичный"
                                                            val historyUpdated = updateLatestMaintenanceCleanupHistory(
                                                                context, journal.deviceIdentity, rollbackOutcome, verifiedRestored
                                                            )
                                                            val durableVerifiedJournal = durableRollbackJournal.copy(
                                                                completedPackages = remaining,
                                                                inFlightPackage = null,
                                                                restoredPackages = (journal.restoredPackages + verifiedRestored).distinct()
                                                            )
                                                            if (remaining.isNotEmpty()) {
                                                                check(saveCleanupJournal(context, durableVerifiedJournal)) {
                                                                    "Не удалось сохранить итоговую проверку восстановления. Журнал оставлен для повторной попытки."
                                                                }
                                                            }
                                                            activity.runOnUiThread {
                                                                maintenanceRunHistory = loadMaintenanceRunHistory(context)
                    maintenanceHistoryCorrupt = MaintenanceHistoryWritePolicy.isCorrupt(prefs(context).getString("maintenance_run_history", null))
                                                                cleanupJournal = if (remaining.isEmpty()) null else durableVerifiedJournal
                                                                disabledOnDevice = actualDisabledAfterRestore
                                                                disabledPackages = disabledPackages - verifiedRestored.toSet()
                                                                managedSystemDisabledPackages = managedSystemDisabledPackages - verifiedRestored.toSet()
                                                                settings.edit().putStringSet("disabled_packages", disabledPackages)
                                                                    .putStringSet("managed_system_disabled_packages", managedSystemDisabledPackages).apply()
                                                            }
                                                            if (remaining.isEmpty()) {
                                                                check(appendCleanupHistory(context, journal, "Восстановлено", (journal.restoredPackages + verifiedRestored).distinct())) {
                                                                    "Не удалось сохранить историю восстановления. Журнал оставлен для безопасного повтора."
                                                                }
                                                                check(clearCleanupJournal(context)) {
                                                                    "Пакеты восстановлены, но не удалось удалить журнал. Он сохранён для повторной проверки."
                                                                }
                                                                activity.runOnUiThread { cleanupHistory = loadCleanupHistory(context) }
                                                                "Откат завершён: восстановлено ${restored.size} пакетов." +
                                                                    (if (recoveryConflicts.isNotEmpty()) " Требуют ручной проверки: ${recoveryConflicts.joinToString()}." else "") +
                                                                    (if (historyUpdated) "" else " Не удалось обновить историю обслуживания.")
                                                            } else {
                                                                "Откат частичный: восстановлено ${restored.size}. Осталось: ${remaining.joinToString()}. Ошибки: ${failures.joinToString()}" +
                                                                    (if (recoveryConflicts.isNotEmpty()) " Противоречия журнала: ${recoveryConflicts.joinToString()}." else "") +
                                                                    (if (historyUpdated) "" else " Не удалось обновить историю обслуживания.")
                                                            }
                                                        }
                                                    }, { cleanupJournal = loadCleanupJournal(context); cleanupJournalCorrupt = hasCorruptCleanupJournal(context) })
                                                }) { Text("Восстановить") }
                                            },
                                            dismissButton = { TextButton(onClick = { pendingCleanupRollback = false }) { Text("Отмена") } }
                                        )
                                    }
                                }
                            }
                        }
                        if (cleanupHistory.isNotEmpty()) {
                            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("ИСТОРИЯ ОЧИСТКИ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                    OutlinedButton(
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = { cleanupHistoryExporter.launch("tv-apk-cleanup-history.json") }
                                    ) { Text("Экспортировать историю (JSON)") }
                                    cleanupHistory.forEach { entry ->
                                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Text(
                                                "${java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", displayLocale).format(java.util.Date(entry.createdAt))} · ${entry.outcome}",
                                                color = TextMain, fontSize = 12.sp
                                            )
                                            Text(
                                                "Изменено: ${entry.changedPackages.size} из ${entry.plannedCount}; до операции отключено: ${entry.baselineDisabledCount}",
                                                color = TextMuted, fontSize = 10.sp
                                            )
                                            if (entry.changedPackages.isNotEmpty()) {
                                                Text(entry.changedPackages.joinToString(), color = TextMuted, fontSize = 10.sp)
                                                if (entry.outcome.contains("Очистка", ignoreCase = true)) {
                                                    OutlinedButton(
                                                        enabled = !busy,
                                                        modifier = Modifier.fillMaxWidth(),
                                                        onClick = { pendingCleanupHistoryUndo = entry }
                                                    ) { Text("Отменить эту очистку") }
                                                }
                                            }
                                            if (pendingCleanupHistoryUndo?.createdAt == entry.createdAt) {
                                                val undoEntry = entry
                                                AlertDialog(
                                                    onDismissRequest = { pendingCleanupHistoryUndo = null },
                                                    title = { Text("Отменить выбранную очистку?") },
                                                    text = {
                                                        Column(
                                                            modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                                        ) {
                                                            Text("Будут включены только пакеты, которые эта операция отключила и которые сейчас всё ещё отключены.", color = TextMain)
                                                            Text("Перед изменениями приложение проверит, что подключён тот же телевизор.", color = TextMuted, fontSize = 11.sp)
                                                            undoEntry.changedPackages.forEach { Text("• $it", color = TextMuted, fontSize = 11.sp) }
                                                        }
                                                    },
                                                    confirmButton = {
                                                        TextButton(enabled = !busy, onClick = {
                                                            pendingCleanupHistoryUndo = null
                                                            val host = ip.trim()
                                                            val p = port.toIntOrNull()
                                                            if (host.isBlank() || p == null || p !in 1..65535) {
                                                                status = "Проверь IP и порт ADB"
                                                            } else {
                                                                runTask({
                                                                    connectWithRetry(context, host, p) { adb ->
                                                                        require(readTvIdentity(adb) == undoEntry.deviceIdentity) {
                                                                            "История относится к другому телевизору или другой прошивке. Ничего не изменено."
                                                                        }
                                                                        val installedNow = readAllPackages(adb).toSet()
                                                                        val disabledNow = readDisabledPackages(adb)
                                                                        val missing = undoEntry.changedPackages.filter { it !in installedNow }
                                                                        val candidates = undoEntry.changedPackages.filter { it in installedNow && it in disabledNow }
                                                                        val failures = mutableListOf<String>()
                                                                        candidates.forEach { pkg ->
                                                                            try {
                                                                                changePackageStateVerified(adb, pkg, true)
                                                                            } catch (e: Exception) {
                                                                                failures.add("$pkg (${errorText(e)})")
                                                                            }
                                                                        }
                                                                        val verified = readDisabledPackages(adb)
                                                                        val restored = candidates.filter { it !in verified }
                                                                        val stillDisabled = candidates - restored.toSet()
                                                                        activity.runOnUiThread {
                                                                            disabledOnDevice = verified
                                                                            disabledPackages = disabledPackages - restored.toSet()
                                                                            managedSystemDisabledPackages = managedSystemDisabledPackages - restored.toSet()
                                                                            settings.edit()
                                                                                .putStringSet("disabled_packages", disabledPackages)
                                                                                .putStringSet("managed_system_disabled_packages", managedSystemDisabledPackages)
                                                                                .apply()
                                                                        }
                                                                        "Отмена очистки: включено ${restored.size} пакетов. Уже включены: ${undoEntry.changedPackages.size - candidates.size}. Не установлены: ${missing.size}. Остались отключёнными: ${stillDisabled.size}. Ошибки: ${failures.size}" +
                                                                            if (failures.isNotEmpty()) "\n" + failures.joinToString("\n") else ""
                                                                    }
                                                                })
                                                            }
                                                        }) { Text("Подтвердить отмену") }
                                                    },
                                                    dismissButton = {
                                                        TextButton(onClick = { pendingCleanupHistoryUndo = null }) { Text("Назад") }
                                                    }
                                                )
                                            }
                                            Divider(color = Color.DarkGray)
                                        }
                                    }
                                    Text("Хранится до 30 последних завершённых операций на этом устройстве.", color = TextMuted, fontSize = 10.sp)
                                }
                            }
                        }

                        Text("Проверка всего списка: " + allPackages.size + " пакетов. Совпадений: " + cleanupCandidates.size + ", из них в справочнике: " + knownCandidates + ".", color = Color.LightGray, fontSize = 12.sp)
                        Text("Справочник Clean Your TV: " + packageFacts.size + " общих пакетов" + (activeProfile?.let { " + ${it.packages.size} по модели" } ?: "") + ". Подсказки не являются командой на отключение.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                        if (allPackages.isEmpty()) Text("Полный список пакетов ещё не считан. Нажми «Определить устройство».", color = Color.LightGray, fontSize = 11.sp)
                        if (autoApprovedCleanupCandidates.isNotEmpty()) {
                            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                selectedCleanupPackages = autoApprovedCleanupCandidates.toSet()
                            }) { Text("Выбрать автоматически разрешённые (${autoApprovedCleanupCandidates.size})") }
                        }
                        if (selectedCleanupPackages.isNotEmpty()) {
                            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                showCleanupPlan = true
                            }) { Text("Сформировать план очистки (${selectedCleanupPackages.size})") }
                        }
                        if (showCleanupPlan) {
                            val planPackages = selectedCleanupPackages.sorted()
                            val allowedPlan = planPackages.filter { it in verifiedCleanupCandidates }
                            val blockedPlan = planPackages - allowedPlan.toSet()
                            AlertDialog(
                                onDismissRequest = { showCleanupPlan = false },
                                title = { Text("План очистки") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                                        Text("Будет отключено: ${allowedPlan.size}. Пропущено по правилам безопасности: ${blockedPlan.size}.", color = TextMain)
                                        val automaticPlan = allowedPlan.filter { activeProfile?.packages?.get(it)?.ask == false }
                                        val manualPlan = allowedPlan.filter { activeProfile?.packages?.get(it)?.ask == true }
                                        if (automaticPlan.isNotEmpty()) {
                                            Text("РАЗРЕШЕНО ПРОФИЛЕМ", color = GoldLight, style = MaterialTheme.typography.labelMedium)
                                            automaticPlan.forEach { Text("• $it", color = TextMain, fontSize = 11.sp) }
                                        }
                                        if (manualPlan.isNotEmpty()) {
                                            Text("ВЫБРАНО ВРУЧНУЮ — ТОЛЬКО ПО ТВОЕМУ ВЫБОРУ", color = Color(0xFFFFD98A), style = MaterialTheme.typography.labelMedium)
                                            manualPlan.forEach { Text("• $it", color = TextMain, fontSize = 11.sp) }
                                        }
                                        if (blockedPlan.isNotEmpty()) {
                                            Text("НЕ БУДУТ ИЗМЕНЕНЫ", color = Color(0xFFFFD98A), style = MaterialTheme.typography.labelMedium)
                                            blockedPlan.forEach { Text("• $it", color = TextMuted, fontSize = 11.sp) }
                                        }
                                        Text("План предварительный: перед выполнением приложение повторно сверит пакеты, профиль телевизора и защитные правила. Пакеты будут отключены, а не удалены.", color = TextMuted, fontSize = 11.sp)
                                    }
                                },
                                confirmButton = {
                                    TextButton(enabled = !busy && allowedPlan.isNotEmpty(), onClick = {
                                        pendingCleanupPackages = allowedPlan
                                        showCleanupPlan = false
                                    }) { Text("Перейти к подтверждению") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showCleanupPlan = false }) { Text("Закрыть") }
                                }
                            )
                        }
                        cleanupCandidates.forEach { candidate ->
                            val profileRule = activeProfile?.packages?.get(candidate)
                            val fact = packageFacts[candidate] ?: profileRule?.let { profileFact ->
                                PackageFact(candidate, candidate, "Рекомендация из профиля ${activeProfile.id}. Проверь назначение компонента перед действием.", profileFact.category)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (fact != null) {
                                    Checkbox(
                                        checked = candidate in selectedCleanupPackages,
                                        onCheckedChange = { checked ->
                                            selectedCleanupPackages = if (checked) selectedCleanupPackages + candidate
                                            else selectedCleanupPackages - candidate
                                        },
                                        enabled = !busy && candidate !in disabledOnDevice &&
                                            activeProfile?.automaticDisableTrusted == true &&
                                            profileRule != null && candidate !in (activeProfile?.neverDisable ?: emptySet())
                                    )
                                } else {
                                    Spacer(Modifier.width(48.dp))
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.weight(1f)) {
                                    Text(candidate, color = GoldLight, fontSize = 12.sp)
                                    if (candidate in disabledOnDevice) Text("Уже отключено на телевизоре.", color = Color(0xFFFFD98A), fontSize = 10.sp)
                                    if (fact != null) {
                                        Text(fact.name + " • " + cleanupCategoryLabel(fact.category), color = TextMain, fontSize = 11.sp)
                                        if (profileRule?.ask == true) Text("Не отключается автоматически. Можно выбрать вручную; действие будет выполнено только после отдельного подтверждения.", color = Color(0xFFFFD98A), fontSize = 10.sp)
                                        Text(fact.description, color = Color.LightGray, fontSize = 10.sp)
                                    } else {
                                        Text("Совпадение по названию пакета; назначение не подтверждено справочником.", color = Color.LightGray, fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                        if (cleanupCandidates.isNotEmpty()) Text(if (packageDisableSupported) "Компоненты ask=false можно выбрать автоматически. Компоненты ask=true доступны только для ручного выбора и отдельного подтверждения. Защищённые системные пакеты исключены. Перед каждой операцией результат проверяется через Package Manager." else "Пакетная очистка заблокирована: устройство ещё не подтвердило поддержку команды отключения и чтения фактического состояния пакетов. Повтори определение устройства.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                        val executePendingCleanup: () -> Unit = {
                                        val selected = pendingCleanupPackages
                                        val includeCacheTrim = pendingCombinedCacheTrim
                                        pendingCombinedCacheTrim = false
                                        val managedUsersBeforeCleanup = disabledPackages.toSet()
                                        val managedSystemsBeforeCleanup = managedSystemDisabledPackages.toSet()
                                        val managedAutoStartBeforeCleanup = disabledAutoStart.toSet()
                                        pendingCleanupPackages = emptyList()
                                        val host = ip.trim()
                                        val p = port.toIntOrNull()
                                        if (host.isBlank() || p == null || p !in 1..65535) {
                                            status = "Сначала укажи IP и порт ADB"
                                        } else {
                                            val executionTracker = MaintenanceExecutionTracker()
                                            updateMaintenanceProgress(executionTracker.advance(MaintenanceExecutionStage.PREPARING))
                                            runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                if (selected.isEmpty()) {
                                                    require(includeCacheTrim) {
                                                        "Не выбраны пакеты для отключения и не запрошена очистка кэша."
                                                    }
                                                    updateMaintenanceProgress("Снимаем показатели до очистки кэша…")
                                                    val deviceIdentity = runCatching { readTvIdentity(adb) }.getOrDefault("неизвестно")
                                                    val diagnosticsBefore = runCatching { readTvDiagnostics(adb) }.getOrDefault("")
                                                    val healthBefore = TvAutomationEngine.assessHealth(diagnosticsBefore)
                                                    val storageBefore = runCatching { readDataStorageSnapshot(adb) }.getOrNull()

                                                    updateMaintenanceProgress(executionTracker.advance(MaintenanceExecutionStage.APPLYING))
                                                    val trimAttempt = runCatching { trimTvApplicationCaches(adb) }
                                                    val cacheOutcome = trimAttempt.fold(
                                                        { "Очистка кэша выполнена: $it" },
                                                        { "Очистка кэша не выполнена: ${errorText(it)}" }
                                                    )
                                                    updateMaintenanceProgress(executionTracker.advance(MaintenanceExecutionStage.VERIFYING))
                                                    val refreshedDiagnostics = runCatching { readTvDiagnostics(adb) }.getOrNull()
                                                    val refreshedHealth = refreshedDiagnostics?.let { TvAutomationEngine.assessHealth(it) }
                                                    val storageAfter = runCatching { readDataStorageSnapshot(adb) }.getOrNull()
                                                    val historyEntry = MaintenanceRunHistoryEntry(
                                                        createdAt = System.currentTimeMillis(),
                                                        deviceIdentity = deviceIdentity,
                                                        memoryBefore = healthBefore.memoryAvailablePercent,
                                                        memoryAfter = refreshedHealth?.memoryAvailablePercent,
                                                        storageBefore = healthBefore.dataUsedPercent,
                                                        storageAfter = refreshedHealth?.dataUsedPercent,
                                                        storageAvailableBytesBefore = storageBefore?.availableBytes,
                                                        storageAvailableBytesAfter = storageAfter?.availableBytes,
                                                        cacheTrimAttempted = true,
                                                        cacheTrimOutcome = cacheOutcome,
                                                        detectedCandidates = 0,
                                                        approvedCandidates = 0,
                                                        reviewCandidates = 0,
                                                        blockedCandidates = 0,
                                                        warnings = refreshedHealth?.warnings.orEmpty(),
                                                        warningsBefore = healthBefore.warnings
                                                    )
                                                    updateMaintenanceProgress(executionTracker.advance(MaintenanceExecutionStage.REPORTING))
                                                    val historySaved = appendMaintenanceRunHistory(context, historyEntry)
                                                    updateMaintenanceProgress(executionTracker.finish(historySaved && trimAttempt.isSuccess && refreshedDiagnostics != null))
                                                    activity.runOnUiThread {
                                                        refreshedDiagnostics?.let { diagnostics = it }
                                                        dataStorageUsedPercent = refreshedHealth?.dataUsedPercent
                                                        maintenanceRunHistory = loadMaintenanceRunHistory(context)
                                                        maintenanceHistoryCorrupt = MaintenanceHistoryWritePolicy.isCorrupt(
                                                            prefs(context).getString("maintenance_run_history", null)
                                                        )
                                                    }
                                                    return@connectWithRetry buildString {
                                                        appendLine(cacheOutcome)
                                                        if (!historySaved) appendLine("⚠ Не удалось сохранить результат в истории обслуживания.")
                                                        refreshedHealth?.let {
                                                            appendLine("Повторная оценка ресурсов: ${it.summary}.")
                                                            it.warnings.forEach { warning -> appendLine("⚠ $warning") }
                                                        } ?: appendLine("Повторная диагностика недоступна; показатели после очистки не записаны.")
                                                        append(
                                                            "Свободное место /data: " +
                                                                "${storageBefore?.availableBytes?.let { String.format(java.util.Locale.getDefault(), "%.1f МБ", it / 1048576.0) } ?: "н/д"} → " +
                                                                "${storageAfter?.availableBytes?.let { String.format(java.util.Locale.getDefault(), "%.1f МБ", it / 1048576.0) } ?: "н/д"} " +
                                                                "(${TvAutomationEngine.formatStorageDelta(storageBefore?.availableBytes, storageAfter?.availableBytes)})"
                                                        )
                                                    }
                                                }
                                                updateMaintenanceProgress("Повторно проверяем совместимость и список пакетов…")
                                                require(readPackageDisableCapability(adb)) {
                                                    "Прошивка не подтвердила поддержку отключения пакетов и чтения их состояния. Очистка отменена без изменений."
                                                }
                                                val installed = readAllPackages(adb).toSet()
                                                val deviceIdentity = readTvIdentity(adb)
                                                val rememberedDeviceApprovals = settings.getStringSet(
                                                    TvAutomationEngine.cleanupApprovalPreferenceKey(deviceIdentity),
                                                    emptySet()
                                                )?.toSet().orEmpty()
                                                val freshDetails = readTvDetails(adb)
                                                val freshProfile = matchTvModelProfile(freshDetails, tvModelProfiles, packageFacts)?.profile
                                                val freshCandidates = findCleanupCandidates(installed.toList(), packageFacts, freshProfile).toSet()
                                                val freshGlobalApprovals = packageFacts.values.asSequence()
                                                    .filter { it.category.equals("ads", ignoreCase = true) || it.category.equals("tracking", ignoreCase = true) }
                                                    .map { it.packageName }
                                                    .toSet() + rememberedDeviceApprovals
                                                val alreadyDisabled = readDisabledPackages(adb)
                                                val safeSelected = selected.filter { pkg ->
                                                    val reviewFlags = freshProfile?.packages?.mapValues { it.value.ask }.orEmpty()
                                                    val trustedModelApproval = freshProfile?.automaticDisableTrusted == true &&
                                                        freshProfile.packages[pkg]?.ask == false
                                                    val explicitReviewApproval = TvAutomationEngine.explicitlySelectedReviewPackageAllowed(
                                                        packageName = pkg,
                                                        packageReviewFlags = reviewFlags,
                                                        trustedProfile = freshProfile?.automaticDisableTrusted == true,
                                                        explicitlySelected = pkg in selected,
                                                        protectedPackages = emptySet(),
                                                        neverDisablePackages = freshProfile?.neverDisable ?: emptySet()
                                                    )
                                                    val globalApproval = pkg in freshGlobalApprovals && freshProfile?.packages?.get(pkg)?.ask != true
                                                    pkg in installed && pkg !in alreadyDisabled && pkg in freshCandidates &&
                                                        (globalApproval || trustedModelApproval || explicitReviewApproval) &&
                                                        !isProtectedSystemPackage(pkg) && pkg !in (freshProfile?.neverDisable ?: emptySet())
                                                }
                                                require(safeSelected.size == selected.size) {
                                                    "Список пакетов телевизора изменился или часть компонентов защищена. Повтори определение устройства и проверь рекомендации."
                                                }
                                                updateMaintenanceProgress("Создаём точку восстановления…")
                                                // A previous failed cleanup may still need rollback. Never overwrite
                                                // its only durable recovery journal with a new operation.
                                                require(!hasCorruptCleanupJournal(context)) {
                                                    "Журнал восстановления повреждён или не читается. Исходные данные сохранены; новая очистка заблокирована. Экспортируй диагностический отчёт и восстанови журнал вручную."
                                                }
                                                require(loadCleanupJournal(context) == null) {
                                                    "Предыдущая очистка ещё не завершена или ожидает отката. Сначала проверь журнал и заверши восстановление; новый запуск очистки заблокирован, чтобы не потерять возможность отката."
                                                }
                                                // Capture and persist a full restore point before the first package mutation.
                                                val baselineDisabledSet = readDisabledPackages(adb)
                                                val baselineDisabled = baselineDisabledSet.toList().sorted()
                                                val restoreUserSnapshot = readDisabledUserPackages(adb)
                                                val managedUsersSnapshot = managedUsersBeforeCleanup.intersect(baselineDisabledSet)
                                                val managedSystemsSnapshot = managedSystemsBeforeCleanup.intersect(baselineDisabledSet)
                                                val managedAutoStartSnapshot = managedAutoStartBeforeCleanup
                                                val restorePointSaved = settings.edit()
                                                    .putStringSet("restore_point_user_disabled", restoreUserSnapshot)
                                                    .putStringSet("restore_point_managed_user_packages", managedUsersSnapshot)
                                                    .putStringSet("restore_point_managed_system_packages", managedSystemsSnapshot)
                                                    .putStringSet("restore_point_autostart_components", managedAutoStartSnapshot)
                                                    .putString("restore_point_device_fingerprint", deviceIdentity)
                                                    .putInt("restore_point_schema_version", 2)
                                                    .putBoolean("restore_point_exists", true)
                                                    .commit()
                                                require(restorePointSaved) {
                                                    "Не удалось надёжно сохранить точку восстановления. Очистка отменена без изменений."
                                                }
                                                activity.runOnUiThread {
                                                    restorePoint = restoreUserSnapshot
                                                    restorePointManagedUserPackages = managedUsersSnapshot
                                                    restorePointManagedSystemPackages = managedSystemsSnapshot
                                                    restorePointAutoStartComponents = managedAutoStartSnapshot
                                                    restorePointDeviceFingerprint = deviceIdentity
                                                    restorePointSchemaVersion = 2
                                                    restorePointExists = true
                                                }
                                                updateMaintenanceProgress("Сохраняем журнал до любых изменений…")
                                                var journal = CleanupJournal(
                                                    deviceIdentity = deviceIdentity,
                                                    host = host,
                                                    port = p,
                                                    plannedPackages = safeSelected,
                                                    completedPackages = emptyList(),
                                                    createdAt = System.currentTimeMillis(),
                                                    baselineDisabledPackages = baselineDisabled,
                                                    schemaVersion = 3
                                                )
                                                check(saveCleanupJournal(context, journal)) {
                                                    "Не удалось надёжно сохранить журнал очистки. Изменения на ТВ не выполнялись."
                                                }
                                                activity.runOnUiThread { cleanupJournal = journal }
                                                updateMaintenanceProgress(executionTracker.advance(MaintenanceExecutionStage.APPLYING))
                                                val combinedCacheResult = if (includeCacheTrim) {
                                                    // Persist the in-flight marker before sending the cache-trim command.
                                                    journal = journal.copy(cacheTrimState = "running", cacheTrimOutcome = "")
                                                    check(saveCleanupJournal(context, journal)) {
                                                        "Не удалось записать начало очистки кэша. Команда не отправлена."
                                                    }
                                                    activity.runOnUiThread { cleanupJournal = journal }
                                                    updateMaintenanceProgress("Очищаем только кэш приложений…")
                                                    val trimAttempt = runCatching { trimTvApplicationCaches(adb) }
                                                    val outcome = trimAttempt.fold(
                                                        { "Очистка кэша: " + it },
                                                        { "Очистка кэша не выполнена: " + errorText(it) }
                                                    )
                                                    journal = journal.copy(
                                                        cacheTrimState = if (trimAttempt.isSuccess) "completed" else "failed",
                                                        cacheTrimOutcome = outcome
                                                    )
                                                    check(saveCleanupJournal(context, journal)) {
                                                        "Не удалось сохранить результат очистки кэша. Журнал оставлен для проверки."
                                                    }
                                                    activity.runOnUiThread { cleanupJournal = journal }
                                                    outcome
                                                } else ""
                                                val failures = mutableListOf<String>()
                                                safeSelected.forEachIndexed { index, pkg ->
                                                    updateMaintenanceProgress("Отключаем и проверяем пакет ${index + 1} из ${safeSelected.size}: $pkg")
                                                    journal = journal.copy(inFlightPackage = pkg)
                                                    check(saveCleanupJournal(context, journal)) {
                                                        "Не удалось сохранить этап операции для $pkg. Отключение отменено."
                                                    }
                                                    try {
                                                        changePackageStateVerified(adb, pkg, false)
                                                    } catch (_: Exception) {
                                                        // The final Package Manager snapshot is authoritative.
                                                    }
                                                    val isDisabledAfterAttempt = pkg in readDisabledPackages(adb)
                                                    if (!isDisabledAfterAttempt) failures.add(pkg)
                                                    journal = journal.copy(
                                                        completedPackages = (journal.completedPackages + listOfNotNull(pkg.takeIf { isDisabledAfterAttempt })).distinct(),
                                                        inFlightPackage = null
                                                    )
                                                    check(saveCleanupJournal(context, journal)) {
                                                        "Не удалось надёжно сохранить результат для $pkg. Операция остановлена; журнал оставлен для восстановления."
                                                    }
                                                }
                                                updateMaintenanceProgress("Проверяем итоговое состояние пакетов и системы…")
                                                updateMaintenanceProgress(executionTracker.advance(MaintenanceExecutionStage.VERIFYING))
                                                val finalInstalledState = readAllPackages(adb).toSet()
                                                val finalDisabledState = readDisabledPackages(adb)
                                                val cleanupVerification = TvAutomationEngine.verifyCleanupState(
                                                    plannedPackages = safeSelected.toSet(),
                                                    installedPackages = finalInstalledState,
                                                    disabledPackages = finalDisabledState
                                                )
                                                val confirmedDisabled = cleanupVerification.confirmedDisabledPackages.toList().sorted()
                                                failures.clear()
                                                failures.addAll(cleanupVerification.notConfirmedPackages.sorted().map { "$it (не подтверждено итоговым состоянием)" })
                                                journal = journal.copy(completedPackages = confirmedDisabled, inFlightPackage = null)
                                                check(saveCleanupJournal(context, journal)) {
                                                    "Не удалось сохранить итоговую проверку пакетов. Журнал оставлен для восстановления."
                                                }
                                                var approvalPersistenceWarning = false
                                                if (failures.isEmpty()) {
                                                    // Remember only packages that were selected by the user and
                                                    // actually confirmed disabled on this exact TV.
                                                    if (confirmedDisabled.isNotEmpty()) {
                                                        val approvalKey = TvAutomationEngine.cleanupApprovalPreferenceKey(deviceIdentity)
                                                        val previousApprovals = settings.getStringSet(approvalKey, emptySet())
                                                            ?.toMutableSet() ?: mutableSetOf()
                                                        previousApprovals.addAll(confirmedDisabled)
                                                        if (!settings.edit().putStringSet(approvalKey, previousApprovals).commit()) {
                                                            approvalPersistenceWarning = true
                                                        }
                                                    }
                                                    check(appendCleanupHistory(context, journal, "Очистка завершена", confirmedDisabled)) {
                                                        "Не удалось сохранить историю очистки. Журнал оставлен для безопасного повтора."
                                                    }
                                                    check(clearCleanupJournal(context)) {
                                                        "Очистка завершена, но не удалось удалить журнал операции. Он сохранён для безопасной повторной проверки."
                                                    }
                                                    activity.runOnUiThread {
                                                        cleanupJournal = null
                                                        cleanupHistory = loadCleanupHistory(context)
                                                    }
                                                } else {
                                                    activity.runOnUiThread { cleanupJournal = journal }
                                                }
                                                updateMaintenanceProgress(executionTracker.advance(MaintenanceExecutionStage.REPORTING))
                                                val postCleanupDiagnostics = runCatching { readTvDiagnostics(adb) }.getOrNull()
                                                val postCleanupHealth = postCleanupDiagnostics?.let { TvAutomationEngine.assessHealth(it) }
                                                val cleanupOutcome = when {
                                                    failures.isEmpty() -> "Очистка завершена"
                                                    confirmedDisabled.isNotEmpty() -> "Очистка частично выполнена"
                                                    else -> "Очистка не выполнена"
                                                }
                                                val historyUpdated = updateLatestMaintenanceCleanupHistory(
                                                    context, deviceIdentity, cleanupOutcome, confirmedDisabled
                                                )
                                                activity.runOnUiThread {
                                                    maintenanceRunHistory = loadMaintenanceRunHistory(context)
                                                    maintenanceHistoryCorrupt = MaintenanceHistoryWritePolicy.isCorrupt(prefs(context).getString("maintenance_run_history", null))
                                                    if (confirmedDisabled.isNotEmpty()) {
                                                        val userDisabledNow = confirmedDisabled.filter { it in userPackages }.toSet()
                                                        val systemDisabledNow = confirmedDisabled.filter { it !in userPackages }.toSet()
                                                        disabledPackages = disabledPackages + userDisabledNow
                                                        managedSystemDisabledPackages = managedSystemDisabledPackages + systemDisabledNow
                                                        selectedCleanupPackages = selectedCleanupPackages - confirmedDisabled.toSet()
                                                        settings.edit()
                                                            .putStringSet("disabled_packages", disabledPackages)
                                                            .putStringSet("managed_system_disabled_packages", managedSystemDisabledPackages)
                                                            .apply()
                                                    }
                                                    disabledOnDevice = finalDisabledState
                                                    if (postCleanupDiagnostics != null) diagnostics = postCleanupDiagnostics
                                                }
                                                if (!historyUpdated) failures.add("не удалось сохранить результат пакетной операции в истории обслуживания")
                                                updateMaintenanceProgress(executionTracker.finish(historyUpdated && failures.isEmpty()))
                                                val verificationSummary = "\nИтоговая проверка на ТВ: ${confirmedDisabled.size} из ${safeSelected.size} пакетов действительно установлено и отключено."
                                                val healthSummary = postCleanupHealth?.let { health ->
                                                    "\nСостояние после оптимизации: ${health.summary}" +
                                                        if (health.warnings.isEmpty()) "" else "\n" + health.warnings.joinToString("\n")
                                                }.orEmpty()
                                                (if (combinedCacheResult.isBlank()) "" else combinedCacheResult + "\n") +
                                                    "Отключено: ${confirmedDisabled.size} из ${safeSelected.size}. Ошибок: ${failures.size}" +
                                                    (if (failures.isEmpty()) "" else "\nНе удалось отключить: ${failures.joinToString()}") +
                                                    verificationSummary + healthSummary +
                                                    (if (approvalPersistenceWarning) "\n⚠ Очистка выполнена, но разрешения для следующих запусков не сохранены." else "")
                                            }
                                        }, onFinished = { result ->
                                            val cleanupVerified =
                                                TvAutomationEngine.cleanupResultAllowsLauncherInstall(result)
                                            if (installLauncherAfterMaintenance) {
                                                if (TvAutomationEngine.combinedLauncherFlowAllowsInstall(maintenanceHistorySavedForCurrentRun, result)) {
                                                    maintenanceReadyToInstallLauncher = true
                                                } else {
                                                    installLauncherAfterMaintenance = false
                                                    maintenanceReadyToInstallLauncher = false
                                                    status = if (!maintenanceHistorySavedForCurrentRun && cleanupVerified) {
                                                        "$result\nLauncher не установлен: исходная диагностика не сохранена в истории обслуживания."
                                                    } else {
                                                        "$result\nLauncher не установлен: этап очистки не завершился успешно."
                                                    }
                                                }
                                            }
                                        })
                                        }
                                    }
                        LaunchedEffect(pendingCleanupAutoExecute) {
                            if (pendingCleanupAutoExecute) {
                                pendingCleanupAutoExecute = false
                                executePendingCleanup()
                            }
                        }
                        if (pendingCleanupPackages.isNotEmpty() || pendingCombinedCacheTrim) {
                            AlertDialog(
                                onDismissRequest = {
                                    pendingCleanupPackages = emptyList()
                                    pendingCleanupAutoExecute = false
                                    pendingCombinedCacheTrim = false
                                    installLauncherAfterMaintenance = false
                                    maintenanceReadyToInstallLauncher = false
                                },
                                title = {
                                    Text(
                                        when {
                                            pendingCombinedCacheTrim && pendingCleanupPackages.isEmpty() -> "Очистить кэш приложений?"
                                            pendingCombinedCacheTrim -> "Выполнить комплексную оптимизацию?"
                                            else -> "Отключить выбранные компоненты?"
                                        }
                                    )
                                },
                                text = {
                                    Text(
                                        when {
                                            pendingCombinedCacheTrim && pendingCleanupPackages.isEmpty() ->
                                                "Хранилище /data заполнено не менее чем на 90%. Будет выполнена только штатная очистка кэша приложений. Пакеты не отключаются, приложения и личные данные не удаляются. Продолжить?"
                                            pendingCombinedCacheTrim ->
                                                "Дополнительно будет выполнена штатная очистка только кэша приложений (без удаления приложений и личных данных).\n\nБудут отключены, но не удалены, только эти пакеты:\n\n${pendingCleanupPackages.joinToString("\n")}\n\nПеред изменениями приложение автоматически создаст полную точку восстановления и журнал для точечного отката. Системные функции телевизора могут зависеть от этих компонентов. Продолжить?"
                                            else ->
                                                "Будут отключены, но не удалены, только эти пакеты:\n\n${pendingCleanupPackages.joinToString("\n")}\n\nПеред изменениями приложение автоматически создаст полную точку восстановления: состояние отключённых приложений, системных пакетов и отслеживаемого автозапуска. Также будет сохранён журнал для точечного отката. Системные функции телевизора могут зависеть от этих компонентов. Продолжить?"
                                        }
                                    )
                                },
                                confirmButton = {
                                    TextButton(enabled = !busy, onClick = executePendingCleanup) { Text(if (pendingCleanupPackages.isEmpty()) "Очистить кэш" else "Отключить выбранные") }
                                },
                                dismissButton = {
                                    TextButton(onClick = {
                                        pendingCleanupPackages = emptyList()
                                        pendingCleanupAutoExecute = false
                                        pendingCombinedCacheTrim = false
                                        installLauncherAfterMaintenance = false
                                        maintenanceReadyToInstallLauncher = false
                                    }) { Text("Отмена") }
                                }
                            )
                        }
                        OutlinedButton(
                            enabled = !busy && restorePointExists && restorePointSchemaVersion >= 2 && !restorePointDeviceFingerprint.isNullOrBlank(),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                try {
                                    val fingerprint = restorePointDeviceFingerprint
                                        ?: throw Exception("Создай точку восстановления заново")
                                    pendingPortableRestoreScript = buildPortableRestoreScript(
                                        fingerprint = fingerprint,
                                        managedUsers = disabledPackages,
                                        snapshotUsers = restorePointManagedUserPackages,
                                        managedSystems = managedSystemDisabledPackages,
                                        snapshotSystems = restorePointManagedSystemPackages,
                                        managedAutoStart = disabledAutoStart,
                                        snapshotAutoStart = restorePointAutoStartComponents
                                    )
                                    portableRestoreScriptExporter.launch("tv-apk-installer-restore.sh")
                                } catch (e: Exception) {
                                    status = "Не удалось подготовить сценарий: ${errorText(e)}"
                                }
                            }
                        ) { Text("Экспортировать сценарий восстановления ADB") }
                        Text("Сценарий возвращает только изменения, отслеживаемые TV APK Installer, и проверяет модель и отпечаток прошивки перед командами. Для запуска на компьютере нужны Bash и Android platform-tools.", color = TextMuted, fontSize = 11.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !busy && restorePointExists && restorePointSchemaVersion >= 2 && !restorePointDeviceFingerprint.isNullOrBlank(),
                                modifier = Modifier.weight(1f),
                                onClick = { restorePointJsonExporter.launch("tv-apk-installer-restore-point.json") }
                            ) { Text("Экспорт точки JSON") }
                            OutlinedButton(
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                                onClick = { restorePointJsonImporter.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
                            ) { Text("Импорт точки JSON") }
                        }
                        Text("JSON-файл переносит саму точку между установками приложения. Импорт не меняет телевизор; при запуске восстановления отпечаток модели и прошивки сверяется с подключённым устройством.", color = TextMuted, fontSize = 11.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !busy && restorePointExists && restorePointSchemaVersion >= 2 && !restorePointDeviceFingerprint.isNullOrBlank(),
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    try {
                                        val fingerprint = restorePointDeviceFingerprint ?: throw Exception("Создай точку заново")
                                        val json = buildRestorePointBackupJson(
                                            fingerprint, restorePoint, restorePointManagedUserPackages,
                                            restorePointManagedSystemPackages, restorePointAutoStartComponents
                                        )
                                        val bash = buildPortableRestoreScript(
                                            fingerprint, disabledPackages, restorePointManagedUserPackages,
                                            managedSystemDisabledPackages, restorePointManagedSystemPackages,
                                            disabledAutoStart, restorePointAutoStartComponents
                                        )
                                        val powershell = buildPortableRestorePowerShell(
                                            fingerprint, disabledPackages, restorePointManagedUserPackages,
                                            managedSystemDisabledPackages, restorePointManagedSystemPackages,
                                            disabledAutoStart, restorePointAutoStartComponents
                                        )
                                        pendingPortableRestoreBundle = buildPortableRestoreBundleZip(json, bash, powershell)
                                        portableRestoreBundleExporter.launch("tv-apk-installer-restore-bundle.zip")
                                    } catch (e: Exception) {
                                        status = "Не удалось подготовить ZIP: ${errorText(e)}"
                                    }
                                }
                            ) { Text("Экспорт ZIP-пакета") }
                            OutlinedButton(
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                                onClick = { portableRestoreBundleImporter.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
                            ) { Text("Импорт ZIP-пакета") }
                        }
                        Text("ZIP содержит манифест, контрольные суммы SHA-256, снимок и сценарии для Bash и PowerShell. Архив проверяется перед импортом; сценарии не запускаются автоматически.", color = TextMuted, fontSize = 11.sp)

                        Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                            val host = ip.trim(); val p = port.toIntOrNull()
                            if (host.isBlank() || p == null) status = "Сначала укажи IP и порт ADB"
                            else runTask({
                                connectWithRetry(context, host, p) { adb ->
                                    val details = readTvDetails(adb)
                                    val compatibility = readTvCompatibilityReport(adb)
                                    val packageDisable = readPackageDisableCapability(adb)
                                    val packages = readUserPackages(adb)
                                    val installed = readAllPackages(adb)
                                    val disabled = readDisabledPackages(adb)
                                    activity.runOnUiThread {
                                        tvDetails = details
                                        tvCompatibilityReport = compatibility
                                        packageDisableSupported = packageDisable
                                        userPackages = packages
                                        allPackages = installed
                                        disabledOnDevice = disabled
                                    }
                                    "Устройство определено. Пользовательских приложений: ${packages.size}; всего пакетов: ${installed.size}; отключено на устройстве: ${disabled.size}"
                                }
                            })
                        }) { Text("Определить устройство и найти приложения") }
                        Button(
                            enabled = MaintenanceDashboardPolicy.canStartMaintenance(
                                busy = busy,
                                cleanupJournalCorrupt = cleanupJournalCorrupt,
                                hasPendingCleanupJournal = cleanupJournal != null
                            ),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                installLauncherAfterMaintenance = false
                                runAutomaticTvMaintenance()
                            }
                        ) { Text("⚡ ОПТИМИЗИРОВАТЬ ТВ") }
                        Button(
                            enabled = MaintenanceDashboardPolicy.canStartMaintenance(
                                busy = busy,
                                cleanupJournalCorrupt = cleanupJournalCorrupt,
                                hasPendingCleanupJournal = cleanupJournal != null
                            ),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                installLauncherAfterMaintenance = true
                                runAutomaticTvMaintenance()
                            }
                        ) { Text("⚡ ОЧИСТИТЬ ТВ И УСТАНОВИТЬ LAUNCHER") }
                        Text(
                            "Одна кнопка запускает диагностику, проверку совместимости и безопасный план. Очистка кэша выполняется автоматически только при включённой настройке; отключение приложений — после отдельного подтверждения.",
                            color = TextMuted,
                            fontSize = 10.sp
                        )
                        if (busy && maintenanceProgress.isNotBlank()) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(maintenanceProgress, color = GoldLight, fontSize = 11.sp)
                        }
                        if (automationReport.isNotBlank()) {
                            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("АВТОМАТИЧЕСКИЙ ПЛАН", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                    Text(automationReport, color = TextMain, fontSize = 11.sp)
                                    if (selectedCleanupPackages.isNotEmpty()) {
                                        Text("Подготовлено безопасных кандидатов: ${selectedCleanupPackages.size}. Ни один пакет не отключён автоматически.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                                    }
                                }
                            }
                        }

                        if (maintenanceHistoryCorrupt) {
                            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                    Text("ИСТОРИЯ ОБСЛУЖИВАНИЯ ПОВРЕЖДЕНА", color = Color(0xFFFFB4AB), style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        "Приложение обнаружило некорректный JSON. Исходные данные сохранены без перезаписи. Экспортируйте их для ручного восстановления. Новые записи истории временно не сохраняются.",
                                        color = TextMuted, fontSize = 11.sp
                                    )
                                    OutlinedButton(
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = { corruptMaintenanceHistoryExporter.launch("tv-apk-maintenance-history-corrupt.json") }
                                    ) { Text("Экспортировать исходные данные") }
                                }
                            }
                        }

                        if (maintenanceRunHistory.isNotEmpty()) {
                            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                    Text("ИСТОРИЯ ОБСЛУЖИВАНИЯ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(),
                                        onClick = { maintenanceRunHistoryExporter.launch("tv-apk-maintenance-history.json") }
                                    ) { Text("Экспортировать отчёт (JSON)") }
                                    if (maintenanceRunHistory.size > 5) {
                                        OutlinedButton(
                                            enabled = !busy,
                                            modifier = Modifier.fillMaxWidth(),
                                            onClick = { showAllMaintenanceHistory = !showAllMaintenanceHistory }
                                        ) {
                                            Text(if (showAllMaintenanceHistory) "Свернуть историю" else "Показать все записи (${maintenanceRunHistory.size})")
                                        }
                                    }
                                    (if (showAllMaintenanceHistory) maintenanceRunHistory else maintenanceRunHistory.take(5)).forEach { entry ->
                                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Text("${java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", displayLocale).format(java.util.Date(entry.createdAt))}", color = TextMain, fontSize = 11.sp)
                                            Text("Устройство: ${entry.deviceIdentity.ifBlank { "Не определено" }}", color = TextMuted, fontSize = 10.sp)
                                            Text("Кэш: ${entry.cacheTrimOutcome}", color = TextMuted, fontSize = 10.sp)
                                            Text("RAM доступно: ${entry.memoryBefore?.let { "$it%" } ?: "н/д"} → ${entry.memoryAfter?.let { "$it%" } ?: "н/д"} (${formatPercentDelta(entry.memoryBefore, entry.memoryAfter)}); /data занято: ${entry.storageBefore?.let { "$it%" } ?: "н/д"} → ${entry.storageAfter?.let { "$it%" } ?: "н/д"} (${formatPercentDelta(entry.storageBefore, entry.storageAfter)})",
                                                color = TextMuted, fontSize = 10.sp)
                                            val freeBefore = entry.storageAvailableBytesBefore?.let { String.format(displayLocale, "%.0f МБ", it / 1048576.0) } ?: "н/д"
                                            val freeAfter = entry.storageAvailableBytesAfter?.let { String.format(displayLocale, "%.0f МБ", it / 1048576.0) } ?: "н/д"
                                            Text("Свободно /data: $freeBefore → $freeAfter (${TvAutomationEngine.formatStorageDelta(entry.storageAvailableBytesBefore, entry.storageAvailableBytesAfter)})", color = TextMuted, fontSize = 10.sp)
                                            Text("Кандидаты: ${entry.detectedCandidates}; одобрено: ${entry.approvedCandidates}; ручная проверка: ${entry.reviewCandidates}; защищено: ${entry.blockedCandidates}",
                                                color = TextMuted, fontSize = 10.sp)
                                            Text("Пакетные операции: ${entry.cleanupOutcome}", color = TextMain, fontSize = 10.sp)
                                            Text("Clean Your TV Launcher / Curtain: ${entry.launcherInstallOutcome}", color = TextMain, fontSize = 10.sp)
                                            if (entry.changedPackages.isNotEmpty()) Text("Изменено: ${entry.changedPackages.joinToString()}", color = TextMuted, fontSize = 10.sp)

                                            if (entry.warningsBefore.isNotEmpty()) Text("До обслуживания: ${entry.warningsBefore.joinToString(" · ")}", color = Color(0xFFFFD98A), fontSize = 10.sp)
                                            if (entry.warnings.isNotEmpty()) Text("После обслуживания: ${entry.warnings.joinToString(" · ")}", color = Color(0xFFFFD98A), fontSize = 10.sp)
                                        }
                                    }
                                }
                            }
                        }
                        if (tvCompatibilityReport.isNotBlank()) {
                            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text("СОВМЕСТИМОСТЬ УСТРОЙСТВА", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                                    Text(tvCompatibilityReport, color = TextMuted, fontSize = 11.sp)
                                }
                            }
                        }
                        OutlinedTextField(value = packageFilter, onValueChange = { packageFilter = it },
                            label = { Text("Поиск приложения по имени пакета") }, modifier = Modifier.fillMaxWidth(), singleLine = true)

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                                val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                runTask({
                                    connectWithRetry(context, host, p) { adb ->
                                        val snapshot = readDisabledUserPackages(adb)
                                        val actualDisabled = readDisabledPackages(adb)
                                        val deviceFingerprint = readTvIdentity(adb)
                                        val managedUsers = disabledPackages.intersect(actualDisabled)
                                        val managedSystems = managedSystemDisabledPackages.intersect(actualDisabled)
                                        val managedAutoStart = disabledAutoStart.toSet()
                                        activity.runOnUiThread {
                                            restorePoint = snapshot
                                            restorePointManagedUserPackages = managedUsers
                                            restorePointManagedSystemPackages = managedSystems
                                            restorePointAutoStartComponents = managedAutoStart
                                            restorePointExists = true
                                            restorePointSchemaVersion = 2
                                            restorePointDeviceFingerprint = deviceFingerprint
                                            settings.edit()
                                                .putStringSet("restore_point_user_disabled", snapshot)
                                                .putStringSet("restore_point_managed_user_packages", managedUsers)
                                                .putStringSet("restore_point_managed_system_packages", managedSystems)
                                                .putStringSet("restore_point_autostart_components", managedAutoStart)
                                                .putString("restore_point_device_fingerprint", deviceFingerprint)
                                                .putInt("restore_point_schema_version", 2)
                                                .putBoolean("restore_point_exists", true).apply()
                                        }
                                        "Точка создана. Отключено пользовательских: ${snapshot.size}; под управлением приложения: ${managedUsers.size + managedSystems.size}; автозапуск: ${managedAutoStart.size}"
                                    }
                                })
                            }) { Text("Создать точку") }
                            OutlinedButton(enabled = !busy && restorePointExists, modifier = Modifier.weight(1f), onClick = {
                                val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                val snapshot = restorePoint
                                runTask({
                                    connectWithRetry(context, host, p) { adb ->
                                        require(restorePointSchemaVersion >= 2) {
                                            "Эта точка создана старой версией приложения и не содержит полного списка изменений. Создай новую точку перед восстановлением."
                                        }
                                        val savedFingerprint = restorePointDeviceFingerprint
                                            ?: throw Exception("Эта старая точка не привязана к конкретному телевизору. Создай новую точку перед восстановлением.")
                                        val currentFingerprint = readTvIdentity(adb)
                                        require(currentFingerprint == savedFingerprint) {
                                            "Точка создана для другого телевизора или другой сборки прошивки. Восстановление остановлено; создай новую точку на этом устройстве."
                                        }
                                        require(readPackageDisableCapability(adb)) {
                                            "Package Manager не подтвердил поддержку изменения состояния пакетов. Точка восстановления не применена."
                                        }
                                        // Do not start a second state-changing operation while an earlier
                                        // manual recovery is pending on this same TV. Strict journal loaders
                                        // also fail closed and preserve malformed source data.
                                        val pendingPackageRecovery = loadTrackedPackageChanges(context)
                                            .count { it.deviceIdentity == currentFingerprint }
                                        val pendingAutoStartRecovery = loadTrackedAutoStartChanges(context)
                                            .count { it.deviceIdentity == currentFingerprint }
                                        val pendingSystemSettingRecovery = loadTrackedSystemSettingChanges(context)
                                            .count { it.deviceIdentity == currentFingerprint }
                                        val pendingHomeRecovery =
                                            settings.getString("launcher_handover_device_identity", null) == currentFingerprint &&
                                                settings.getString("launcher_handover_stock_package", null) != null
                                        require(
                                            pendingPackageRecovery == 0 &&
                                                pendingAutoStartRecovery == 0 &&
                                                pendingSystemSettingRecovery == 0 &&
                                                !pendingHomeRecovery
                                        ) {
                                            "Сначала заверши или откати ожидающие ручные изменения для этого телевизора " +
                                                "(пакеты: $pendingPackageRecovery, автозапуск: $pendingAutoStartRecovery, " +
                                                "настройки: $pendingSystemSettingRecovery, главный экран: ${if (pendingHomeRecovery) "ожидает" else "нет"}). " +
                                                "Точка восстановления не применена."
                                        }
                                        val currentUserDisabled = readDisabledUserPackages(adb)
                                        val currentDisabledAll = readDisabledPackages(adb)
                                        val installed = readAllPackages(adb).toSet()
                                        val currentManagedUsers = disabledPackages.toSet()
                                        val currentManagedSystems = managedSystemDisabledPackages.toSet()
                                        val currentManagedAutoStart = disabledAutoStart.toSet()
                                        val failures = mutableListOf<String>()
                                        (currentUserDisabled - snapshot).forEach { pkg ->
                                            try { changePackageStateTracked(context, adb, pkg, true) } catch (_: Exception) { failures.add(pkg) }
                                        }
                                        (snapshot - currentUserDisabled).forEach { pkg ->
                                            if (pkg in installed) try { changePackageStateTracked(context, adb, pkg, false) } catch (_: Exception) { failures.add(pkg) }
                                            else failures.add("${pkg} (не установлен)")
                                        }
                                        val managedUserUniverse = currentManagedUsers + restorePointManagedUserPackages
                                        managedUserUniverse.forEach { pkg ->
                                            val shouldBeDisabled = pkg in restorePointManagedUserPackages
                                            val isDisabledNow = pkg in currentUserDisabled
                                            if (pkg !in installed && shouldBeDisabled) failures.add("${pkg} (не установлен)")
                                            else if (pkg in installed && shouldBeDisabled && !isDisabledNow) {
                                                try { changePackageStateTracked(context, adb, pkg, false) } catch (_: Exception) { failures.add(pkg) }
                                            } else if (pkg in installed && !shouldBeDisabled && isDisabledNow) {
                                                try { changePackageStateTracked(context, adb, pkg, true) } catch (_: Exception) { failures.add(pkg) }
                                            }
                                        }
                                        val managedSystemUniverse = currentManagedSystems + restorePointManagedSystemPackages
                                        managedSystemUniverse.forEach { pkg ->
                                            val shouldBeDisabled = pkg in restorePointManagedSystemPackages
                                            val isDisabledNow = pkg in currentDisabledAll
                                            if (pkg !in installed && shouldBeDisabled) failures.add("${pkg} (не установлен)")
                                            else if (isProtectedSystemPackage(pkg)) failures.add("${pkg} (защищённый компонент, пропущен)")
                                            else if (pkg in installed && shouldBeDisabled && !isDisabledNow) {
                                                try { changePackageStateTracked(context, adb, pkg, false) } catch (_: Exception) { failures.add(pkg) }
                                            } else if (pkg in installed && !shouldBeDisabled && isDisabledNow) {
                                                try { changePackageStateTracked(context, adb, pkg, true) } catch (_: Exception) { failures.add(pkg) }
                                            }
                                        }
                                        (currentManagedAutoStart - restorePointAutoStartComponents).forEach { component ->
                                            if (component.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+"))) try { setAutoStartReceiverEnabledTracked(context, adb, component, true) } catch (_: Exception) { failures.add(component) }
                                        }
                                        (restorePointAutoStartComponents - currentManagedAutoStart).forEach { component ->
                                            if (component.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+"))) try { setAutoStartReceiverEnabledTracked(context, adb, component, false) } catch (_: Exception) { failures.add(component) }
                                        }
                                        
                                        // Verify the resulting package state, not just shell command completion.
                                        val verifiedUserDisabled = readDisabledUserPackages(adb)
                                        val expectedUserDisabled = snapshot.intersect(installed)
                                        (expectedUserDisabled - verifiedUserDisabled).forEach { failures.add("$it (не удалось подтвердить отключение)") }
                                        (verifiedUserDisabled - expectedUserDisabled).forEach { failures.add("$it (остался отключён)") }
                                        val verifiedAllDisabled = readDisabledPackages(adb)
                                        managedSystemUniverse.forEach { pkg ->
                                            val shouldBeDisabled = pkg in restorePointManagedSystemPackages
                                            if ((pkg in verifiedAllDisabled) != shouldBeDisabled) {
                                                failures.add("$pkg (состояние системного пакета не подтверждено)")
                                            }
                                        }
val actualAfterRestore = readDisabledPackages(adb)
                                        activity.runOnUiThread {
                                            disabledOnDevice = actualAfterRestore
                                            if (failures.isEmpty()) {
                                                disabledPackages = restorePointManagedUserPackages
                                                managedSystemDisabledPackages = restorePointManagedSystemPackages
                                                disabledAutoStart = restorePointAutoStartComponents
                                                settings.edit()
                                                    .putStringSet("disabled_packages", disabledPackages)
                                                    .putStringSet("managed_system_disabled_packages", managedSystemDisabledPackages)
                                                    .putStringSet("disabled_autostart_components", disabledAutoStart)
                                                    .apply()
                                            }
                                        }
                                        if (failures.isEmpty()) "Состояние приложений и автозапуска восстановлено по точке"
                                        else "Восстановление выполнено частично. Можно повторить; не удалось: ${failures.joinToString()}"
                                    }
                                })
                            }) { Text("Восстановить точку") }
                        }
                        Text(
                            if (restorePointExists) "Точка сохранена: отключённых пользовательских приложений — ${restorePoint.size}; изменения TV APK Installer — ${restorePointManagedUserPackages.size + restorePointManagedSystemPackages.size}; автозапуск — ${restorePointAutoStartComponents.size}"
                            else "Точка восстановления ещё не создана",
                            color = Color.LightGray, fontSize = 11.sp
                        )

                        Button(
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
                                backupSaver.launch("TV-backup-$stamp.zip")
                            }
                        ) {
                            Text(if (busy) "Создание копии..." else "Создать резервную копию APK")
                        }

                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { backupRestorePicker.launch(arrayOf("application/zip", "application/octet-stream")) }
                        ) { Text("Восстановить приложения из ZIP") }
                        Text(
                            "В ZIP сохраняются APK пользовательских приложений (в том числе split APK), список пакетов и сведения об устройстве. Данные внутри приложений и системные настройки без root не копируются.",
                            color = Color(0xFFFFD98A), fontSize = 11.sp
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Аварийные копии модулей", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { recoveryApks = listRecoveryApks(context) }) { Text("Обновить") }
                        }
                        Text(
                            "Копии сохраняются автоматически, если откат установки не удался. Перед восстановлением требуется сверить издателя с доверенным каталогом.",
                            color = TextMuted, fontSize = 11.sp
                        )
                        val recoveryCleanupCandidates = recoveryCleanupCandidates(recoveryApks, verifiedCatalog)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Можно безопасно удалить: ${recoveryCleanupCandidates.size} старых копий",
                                color = TextMuted, fontSize = 10.sp
                            )
                            Spacer(Modifier.weight(1f))
                            TextButton(
                                enabled = !busy && recoveryCleanupCandidates.isNotEmpty(),
                                onClick = { pendingRecoveryCleanup = true }
                            ) { Text("Очистить старые") }
                        }
                        Text(
                            "Очистка затрагивает только доверенные копии старше 30 дней и сохраняет самую новую проверенную копию каждого пакета. Неизвестные и неподтверждённые APK не удаляются.",
                            color = TextMuted, fontSize = 10.sp
                        )
                        if (recoveryApks.isEmpty()) {
                            Text("Аварийных APK-копий не найдено.", color = TextMuted, fontSize = 11.sp)
                        } else {
                            Text("Найдено APK: ${recoveryApks.size}", color = TextMuted, fontSize = 11.sp)
                            recoveryApks.forEach { entry ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(entry.packageName, color = TextMain, fontSize = 12.sp)
                                    Text(
                                        "Версия code ${entry.versionCode} • ${entry.sizeBytes / 1024} КБ • ${entry.folder}",
                                        color = TextMuted, fontSize = 10.sp
                                    )
                                    Text("SHA-256 сертификата: ${entry.signerSha256}", color = TextMuted, fontSize = 9.sp)
                                    Text("SHA-256 APK: ${entry.sha256}", color = TextMuted, fontSize = 9.sp)
                                    Text("Хэш файла повторно проверяется перед восстановлением, экспортом и удалением.", color = TextMuted, fontSize = 10.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(
                                            enabled = !busy,
                                            modifier = Modifier.weight(1f),
                                            onClick = { pendingRecoveryRestore = entry }
                                        ) { Text("Восстановить") }
                                        OutlinedButton(
                                            enabled = !busy,
                                            onClick = {
                                                pendingRecoveryExport = entry
                                                recoveryApkExporter.launch("${entry.packageName}-${entry.versionCode}.apk")
                                            }
                                        ) { Text("Экспорт") }
                                        OutlinedButton(
                                            enabled = !busy,
                                            onClick = { pendingRecoveryDelete = entry }
                                        ) { Text("Удалить") }
                                    }
                                }
                                HorizontalDivider(color = Color.DarkGray)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Локальные копии перед удалением", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { localUndoBackups = listUndoBackups(context) }) { Text("Обновить") }
                        }
                        if (localUndoBackups.isEmpty()) {
                            Text("Локальных копий пока нет. При удалении пользовательского приложения APK автоматически сохраняются здесь.", color = TextMuted, fontSize = 11.sp)
                        } else {
                            Text("Сохранено копий: " + localUndoBackups.size, color = TextMuted, fontSize = 11.sp)
                            localUndoBackups.forEach { backup ->
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(undoBackupPackage(backup), color = TextMain, fontSize = 12.sp)
                                    Text(undoBackupDate(backup) + " • " + (backup.length() / 1024) + " КБ", color = TextMuted, fontSize = 10.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { pendingUndoBackupRestore = backup }) { Text("Восстановить") }
                                        OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                                            pendingUndoBackupExport = backup
                                            undoBackupExporter.launch(backup.name)
                                        }) { Text("Экспорт") }
                                        OutlinedButton(enabled = !busy, onClick = { pendingUndoBackupDelete = backup }) { Text("Удалить") }
                                    }
                                }
                                HorizontalDivider(color = Color.DarkGray)
                            }
                        }
                        Text("Журнал ручных изменений", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                        Text("Журнал хранит исходные и текущие состояния пакетов, автозапуска, системной заставки, служб специальных возможностей и передачу главного экрана. Перед откатом сверяется фактическое состояние; чужие изменения не перезаписываются.", color = TextMuted, fontSize = 11.sp)
                        Text("Пакеты: ${trackedPackageChanges.size} • автозапуск: ${trackedAutoStartChanges.size} • настройки: ${trackedSystemSettingChanges.size} • возврат Home: ${if (hasLauncherHandover) "ожидает" else "нет"}", color = TextMain, fontSize = 12.sp)
                        trackedPackageChanges.take(8).forEach { entry ->
                            Text(
                                "${entry.packageName}: ${if (entry.wasDisabled) "изначально отключён" else "изначально включён"} → ${if (entry.isDisabled) "сейчас отключён" else "сейчас включён"}",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        if (trackedPackageChanges.size > 8) Text("И ещё ${trackedPackageChanges.size - 8} записей", color = TextMuted, fontSize = 11.sp)
                        trackedAutoStartChanges.take(8).forEach { entry ->
                            Text(
                                "${entry.component}: ${entry.wasState} → ${entry.isState}",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        if (trackedAutoStartChanges.size > 8) Text("И ещё ${trackedAutoStartChanges.size - 8} записей автозапуска", color = TextMuted, fontSize = 11.sp)
                        trackedSystemSettingChanges.take(8).forEach { entry -> Text("secure/${entry.key}: ${entry.wasValue ?: "отсутствовало"} → ${entry.isValue}", color = TextMuted, fontSize = 11.sp) }
                        if (hasLauncherHandover) Text("Главный экран: вернуть ${settings.getString("launcher_handover_stock_component", "штатный компонент")}", color = TextMuted, fontSize = 11.sp)
                        if (trackedSystemSettingChanges.size > 8) Text("И ещё ${trackedSystemSettingChanges.size - 8} записей системных настроек", color = TextMuted, fontSize = 11.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = !busy, onClick = {
                                trackedPackageChanges = loadTrackedPackageChanges(context)
                                trackedAutoStartChanges = loadTrackedAutoStartChanges(context)
                                trackedSystemSettingChanges = loadTrackedSystemSettingChanges(context)
                                hasLauncherHandover = settings.getString("launcher_handover_stock_package", null) != null
                            }) { Text("Обновить журнал") }
                            OutlinedButton(enabled = !busy && (trackedPackageChanges.isNotEmpty() || trackedAutoStartChanges.isNotEmpty() || trackedSystemSettingChanges.isNotEmpty() || hasLauncherHandover), onClick = {
                                pendingTrackedPackageRollback = true
                            }) { Text("Предпросмотр отката") }
                        }
                        if (pendingTrackedPackageRollback) {
                            AlertDialog(
                                onDismissRequest = { pendingTrackedPackageRollback = false },
                                title = { Text("Откат ручных изменений") },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("Перед откатом приложение сверит модель и отпечаток прошивки телевизора, установку каждого пакета и его фактическое состояние. Если Clean Your TV Launcher назначен главным экраном, будет восстановлен сохранённый штатный Home.")
                                        Text("Будут изменены только пакеты, состояние которых совпадает с последним записанным состоянием. Конфликты и отсутствующие пакеты останутся в журнале.")
                                        trackedPackageChanges.take(20).forEach { entry ->
                                            Text("${entry.packageName}: вернуть в состояние «${if (entry.wasDisabled) "отключён" else "включён"}»", fontSize = 11.sp)
                                        }
                                        if (trackedPackageChanges.size > 20) Text("Показаны первые 20 из ${trackedPackageChanges.size} записей.", fontSize = 11.sp)
                                         trackedAutoStartChanges.take(20).forEach { entry ->
                                             Text("${entry.component}: вернуть состояние «${entry.wasState}»", fontSize = 11.sp)
                                         }
                                         if (trackedAutoStartChanges.size > 20) Text("Показаны первые 20 из ${trackedAutoStartChanges.size} записей автозапуска.", fontSize = 11.sp)
                                          trackedSystemSettingChanges.take(20).forEach { entry -> Text("secure/${entry.key}: вернуть «${entry.wasValue ?: "отсутствовало"}»", fontSize = 11.sp) }
                                          if (trackedSystemSettingChanges.size > 20) Text("Показаны первые 20 из ${trackedSystemSettingChanges.size} системных настроек.", fontSize = 11.sp)
                                          if (hasLauncherHandover) Text("Вернуть штатный Home: ${settings.getString("launcher_handover_stock_component", "сохранённый компонент")}", fontSize = 11.sp)
                                    }
                                },
                                confirmButton = {
                                    TextButton(enabled = !busy, onClick = {
                                        pendingTrackedPackageRollback = false
                                        val host = ip.trim()
                                        val p = port.toIntOrNull() ?: 5555
                                        if (host.isBlank() || p !in 1..65535) {
                                            status = "Сначала укажи IP и порт ADB"
                                        } else runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                val homeResult = if (settings.getString("launcher_handover_stock_package", null) != null) {
                                                    try { restoreStockHomeAfterHandover(context, adb) }
                                                    catch (e: Exception) { "Откат главного экрана не выполнен: ${errorText(e)}. Запись сохранена." }
                                                } else "Главный экран: отдельная передача не выполнялась."
                                                val packagesResult = rollbackTrackedPackageChanges(context, adb)
                                                val autoStartResult = rollbackTrackedAutoStartChanges(context, adb)
                                                val systemSettingsResult = rollbackTrackedSystemSettingChanges(context, adb)
                                                "$homeResult\n$packagesResult\n$autoStartResult\n$systemSettingsResult"
                                            }
                                        }, {
                                            runCatching { loadTrackedPackageChanges(context) }
                                                .onSuccess { trackedPackageChanges = it; trackedAutoStartChanges = loadTrackedAutoStartChanges(context); trackedSystemSettingChanges = loadTrackedSystemSettingChanges(context); hasLauncherHandover = settings.getString("launcher_handover_stock_package", null) != null }
                                                .onFailure { status = "Журнал не прочитан: ${errorText(it)}" }
                                        })
                                    }) { Text("Проверить и откатить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingTrackedPackageRollback = false }) { Text("Отмена") }
                                }
                            )
                        }
                        Text("Пользовательские приложения: ${userPackages.size}", color = GoldLight)
                        if (userPackages.isEmpty()) Text("Сначала выполни определение устройства. Системные пакеты здесь не показываются.", color = Color.LightGray, fontSize = 12.sp)
                        userPackages.filter { it.contains(packageFilter, ignoreCase = true) }.forEach { pkg ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(pkg, fontSize = 12.sp, color = TextMain)
                                OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                    val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                    runTask({ connectWithRetry(context, host, p) { adb ->
                                        launchTvApp(adb, pkg)
                                        "Запущено приложение: $pkg"
                                    } })
                                }) { Text("Запустить приложение") }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                                        val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                        runTask({ connectWithRetry(context, host, p) { adb ->
                                            openTvAppInfo(adb, pkg)
                                            "Открыта информация о приложении: $pkg"
                                        } })
                                    }) { Text("Информация") }
                                    OutlinedButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = {
                                        pendingAppUninstall = pkg
                                    }) { Text("Удалить") }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(enabled = !busy && pkg !in disabledPackages, onClick = {
                                        val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                        runTask({ connectWithRetry(context, host, p) { adb -> changePackageStateTracked(context, adb, pkg, false) } }, { result ->
                                            if (!result.startsWith("Ошибка")) {
                                                disabledPackages = disabledPackages + pkg
                                                settings.edit().putStringSet("disabled_packages", disabledPackages).apply()
                                            }
                                        })
                                    }) { Text("Отключить") }
                                    OutlinedButton(enabled = !busy && pkg in disabledPackages, onClick = {
                                        val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                        runTask({ connectWithRetry(context, host, p) { adb -> changePackageStateTracked(context, adb, pkg, true) } }, { result ->
                                            if (!result.startsWith("Ошибка")) {
                                                disabledPackages = disabledPackages - pkg
                                                settings.edit().putStringSet("disabled_packages", disabledPackages).apply()
                                            }
                                        })
                                    }) { Text("Восстановить") }
                                }
                            }
                            HorizontalDivider(color = Color.DarkGray)
                        }
                        if (pendingRecoveryRestore != null) {
                            AlertDialog(
                                onDismissRequest = { pendingRecoveryRestore = null },
                                title = { Text("Аварийное восстановление APK") },
                                text = {
                                    Text(
                                        "Будет установлена копия " + pendingRecoveryRestore?.packageName +
                                            " (versionCode " + pendingRecoveryRestore?.versionCode + "). Перед установкой приложение заново проверит APK, сертификат издателя и пакет. Android также проверит совместимость подписи с уже установленным приложением. Данные приложения не восстанавливаются; аварийная копия останется на устройстве."
                                    )
                                },
                                confirmButton = {
                                    TextButton(enabled = !busy, onClick = {
                                        val entry = pendingRecoveryRestore ?: return@TextButton
                                        pendingRecoveryRestore = null
                                        val host = ip.trim()
                                        val adbPort = port.toIntOrNull()
                                        if (host.isBlank() || adbPort == null || adbPort !in 1..65535) {
                                            status = "Сначала укажи IP и порт ADB и подключись к телевизору"
                                        } else runTask({
                                            val catalog = if (entry.folder.startsWith("catalog-recovery-")) {
                                                verifiedCatalog ?: CleanYourTvTrust.loadBundled(context)
                                            } else verifiedCatalog
                                            connectWithRetry(context, host, adbPort) { adb ->
                                                restoreRecoveryApk(context, adb, entry, catalog)
                                            }
                                        }, {
                                            recoveryApks = listRecoveryApks(context)
                                        })
                                    }) { Text("Проверить и восстановить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingRecoveryRestore = null }) { Text("Отмена") }
                                }
                            )
                        }
                        if (pendingRecoveryCleanup) {
                            AlertDialog(
                                onDismissRequest = { pendingRecoveryCleanup = false },
                                title = { Text("Очистить старые аварийные копии?") },
                                text = {
                                    val candidates = recoveryCleanupCandidates(recoveryApks, verifiedCatalog)
                                    val bytes = candidates.sumOf { it.sizeBytes }
                                    Text(
                                        "Будут удалены только ${candidates.size} доверенных APK старше 30 дней (примерно ${bytes / (1024 * 1024)} МБ). Самая новая проверенная копия каждого пакета останется. Неизвестные, неподтверждённые и единственные копии не затрагиваются."
                                    )
                                },
                                confirmButton = {
                                    TextButton(enabled = !busy, onClick = {
                                        pendingRecoveryCleanup = false
                                        val root = context.filesDir.canonicalFile
                                        val candidates = recoveryCleanupCandidates(listRecoveryApks(context), verifiedCatalog)
                                        var removed = 0
                                        var failed = 0
                                        candidates.forEach { entry ->
                                            val file = runCatching { entry.file.canonicalFile }.getOrNull()
                                            val parent = file?.parentFile
                                            val valid = file != null && parent != null &&
                                                parent.parentFile == root &&
                                                parent.name == entry.folder &&
                                                parent.name.matches(Regex("(?:catalog|cleanyourtv)-recovery-\\d+")) &&
                                                file.isFile && file.extension.equals("apk", true) &&
                                                expectedRecoverySigner(entry, verifiedCatalog)?.equals(entry.signerSha256, true) == true
                                            val unchanged = valid && verifyRecoveryFileUnchanged(entry, file!!)
                                            if (unchanged && file!!.delete()) removed++ else failed++
                                        }
                                        recoveryApks = listRecoveryApks(context)
                                        status = "Очистка завершена: удалено $removed, ошибок $failed. Последние доверенные копии сохранены."
                                    }) { Text("Очистить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingRecoveryCleanup = false }) { Text("Отмена") }
                                }
                            )
                        }
                        if (pendingRecoveryDelete != null) {
                            AlertDialog(
                                onDismissRequest = { pendingRecoveryDelete = null },
                                title = { Text("Удалить аварийную копию?") },
                                text = { Text("APK будет удалён без возможности восстановления. Убедись, что он больше не нужен для ручного ремонта телевизора.") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val entry = pendingRecoveryDelete ?: return@TextButton
                                        pendingRecoveryDelete = null
                                        val target = runCatching { entry.file.canonicalFile }.getOrNull()
                                        val root = context.filesDir.canonicalFile
                                        val parent = target?.parentFile
                                        val validFolder = target != null && parent?.parentFile == root &&
                                            parent.name == entry.folder &&
                                            parent.name.matches(Regex("(?:catalog|cleanyourtv)-recovery-\\d+"))
                                        val unchanged = validFolder && verifyRecoveryFileUnchanged(entry, target!!)
                                        if (unchanged && target!!.delete()) {
                                            recoveryApks = listRecoveryApks(context)
                                            status = "Аварийная копия удалена после проверки SHA-256"
                                        } else status = "Ошибка: APK изменён, повреждён или путь не прошёл проверку. Удаление отменено."
                                    }) { Text("Удалить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingRecoveryDelete = null }) { Text("Отмена") }
                                }
                            )
                        }
                        if (pendingUndoBackupRestore != null) {
                            AlertDialog(
                                onDismissRequest = { pendingUndoBackupRestore = null },
                                title = { Text("Восстановить приложение?") },
                                text = { Text("Будет установлена копия APK приложения " + (pendingUndoBackupRestore?.let { undoBackupPackage(it) } ?: "") + ". Данные приложения не восстанавливаются. Архив останется сохранённым.") },
                                confirmButton = {
                                    TextButton(enabled = !busy, onClick = {
                                        val backup = pendingUndoBackupRestore ?: return@TextButton
                                        pendingUndoBackupRestore = null
                                        val host = ip.trim()
                                        val p = port.toIntOrNull() ?: 5555
                                        if (host.isBlank() || p !in 1..65535) status = "Сначала укажи IP и порт ADB"
                                        else runTask({
                                            connectWithRetry(context, host, p) { adb -> restoreTvBackup(adb, context, backup) }
                                        })
                                    }) { Text("Восстановить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingUndoBackupRestore = null }) { Text("Отмена") }
                                }
                            )
                        }
                        if (pendingUndoBackupDelete != null) {
                            AlertDialog(
                                onDismissRequest = { pendingUndoBackupDelete = null },
                                title = { Text("Удалить резервную копию?") },
                                text = { Text("Архив " + (pendingUndoBackupDelete?.name ?: "") + " будет удалён без возможности восстановления.") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val backup = pendingUndoBackupDelete ?: return@TextButton
                                        pendingUndoBackupDelete = null
                                        if (backup.parentFile?.canonicalFile == File(context.filesDir, "backups").canonicalFile && backup.delete()) {
                                            localUndoBackups = listUndoBackups(context)
                                            status = "Резервная копия удалена"
                                        } else status = "Ошибка: не удалось удалить резервную копию"
                                    }) { Text("Удалить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingUndoBackupDelete = null }) { Text("Отмена") }
                                }
                            )
                        }
                        if (pendingRestoreUri != null) {
                            AlertDialog(
                                onDismissRequest = { pendingRestoreUri = null },
                                title = { Text("Восстановить приложения?") },
                                text = { Text("Будут установлены APK из выбранной резервной копии. Приложения могут обновиться или заменить текущие версии. Данные приложений и системные настройки в архив не входят.") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val uri = pendingRestoreUri ?: return@TextButton
                                        pendingRestoreUri = null
                                        val host = ip.trim()
                                        val p = port.toIntOrNull()
                                        if (host.isBlank() || p == null || p !in 1..65535) {
                                            status = "Сначала укажи IP и порт ADB"
                                        } else {
                                            runTask({
                                                val archive = File(context.cacheDir, "tv-backup-restore.zip")
                                                context.contentResolver.openInputStream(uri)?.use { input ->
                                                    archive.outputStream().use { output -> input.copyTo(output) }
                                                } ?: throw Exception("Не удалось прочитать ZIP-архив")
                                                try {
                                                    connectWithRetry(context, host, p) { adb -> restoreTvBackup(adb, context, archive) }
                                                } finally {
                                                    archive.delete()
                                                }
                                            }, { result ->
                                                if (!result.startsWith("Ошибка")) {
                                                    userPackages = emptyList()
                                                    allPackages = emptyList()
                                                    status = result + ". Повтори определение устройства для обновления списка."
                                                }
                                            })
                                        }
                                    }) { Text("Восстановить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingRestoreUri = null }) { Text("Отмена") }
                                }
                            )
                        }
                        if (pendingAppUninstall != null) {
                            AlertDialog(
                                onDismissRequest = { pendingAppUninstall = null },
                                title = { Text("Удалить приложение?") },
                                text = { Text("Будет удалено пользовательское приложение: $pendingAppUninstall. Системные приложения этим действием не затрагиваются. Продолжить?") },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val pkg = pendingAppUninstall ?: return@TextButton
                                        pendingAppUninstall = null
                                        val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                        runTask({ connectWithRetry(context, host, p) { adb ->
                                            uninstallUserApp(adb, pkg, context)
                                            "Приложение удалено: $pkg"
                                        } }, { result ->
                                            if (!result.startsWith("Ошибка")) {
                                                userPackages = userPackages - pkg
                                                allPackages = allPackages - pkg
                                                disabledPackages = disabledPackages - pkg
                                                settings.edit().putStringSet("disabled_packages", disabledPackages).apply()
                                            }
                                        })
                                    }) { Text("Удалить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingAppUninstall = null }) { Text("Отмена") }
                                }
                            )
                        }
                        Text("ЦЕНТР УПРАВЛЕНИЯ ПРИЛОЖЕНИЯМИ", color = GoldLight, style = MaterialTheme.typography.titleSmall)
                        Text("Найдено пользовательских приложений: ${userPackages.size}. Доступны запуск, информация, отключение, восстановление и удаление с подтверждением.", color = TextMuted, fontSize = 11.sp)
                        Text("Системные приложения: ${(allPackages - userPackages.toSet()).size}", color = GoldLight)
                        Text("Осторожно: отключение системных компонентов может нарушить запуск телевизора, звук, сеть или обновления. Защищённые компоненты отключить нельзя.", color = Color(0xFFFFD98A), fontSize = 11.sp)
                        OutlinedTextField(
                            value = systemPackageFilter,
                            onValueChange = { systemPackageFilter = it },
                            label = { Text("Поиск системного пакета") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        (allPackages - userPackages.toSet())
                            .filter { it.contains(systemPackageFilter, ignoreCase = true) }
                            .take(150)
                            .forEach { pkg ->
                                val protectedByProfile = pkg in (matchedTvProfile?.profile?.neverDisable ?: emptySet())
                                val protected = isProtectedSystemPackage(pkg) || protectedByProfile
                                val isDisabled = pkg in disabledOnDevice
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(pkg, fontSize = 12.sp, color = TextMain)
                                    if (protected) {
                                        Text(if (protectedByProfile && !isProtectedSystemPackage(pkg)) "Защищённый компонент профиля этой модели" else "Критически важный системный компонент", color = GoldLight, fontSize = 11.sp)
                                    } else {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (isDisabled) {
                                                OutlinedButton(enabled = !busy, onClick = {
                                                    val host = ip.trim()
                                                    val p = port.toIntOrNull() ?: 5555
                                                    runTask({
                                                        connectWithRetry(context, host, p) { adb ->
                                                            changePackageStateTracked(context, adb, pkg, true)
                                                            "Системный пакет восстановлен: $pkg"
                                                        }
                                                    }, { result ->
                                                        if (!result.startsWith("Ошибка")) {
                                                    disabledOnDevice = disabledOnDevice - pkg
                                                    managedSystemDisabledPackages = managedSystemDisabledPackages - pkg
                                                    settings.edit().putStringSet("managed_system_disabled_packages", managedSystemDisabledPackages).apply()
                                                }
                                                    })
                                                }) { Text("Восстановить") }
                                            } else {
                                                OutlinedButton(enabled = !busy, onClick = {
                                                    pendingSystemDisable = pkg
                                                }) { Text("Отключить") }
                                            }
                                        }
                                    }
                                }
                                HorizontalDivider(color = Color.DarkGray)
                            }
                        if ((allPackages - userPackages.toSet()).size > 150) {
                            Text("Показаны первые 150 совпадений. Уточни поиск, чтобы найти остальные пакеты.", color = Color.LightGray, fontSize = 11.sp)
                        }
                        if (pendingSystemDisable != null) {
                            AlertDialog(
                                onDismissRequest = { pendingSystemDisable = null },
                                title = { Text("Отключить системное приложение?") },
                                text = {
                                    Text("Пакет: ${pendingSystemDisable}\n\nОтключение может нарушить работу телевизора. Продолжай только если точно знаешь назначение пакета.")
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        val pkg = pendingSystemDisable ?: return@TextButton
                                        pendingSystemDisable = null
                                        val host = ip.trim()
                                        val p = port.toIntOrNull() ?: 5555
                                        runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                require(!isProtectedSystemPackage(pkg)) {
                                                    "Этот пакет относится к критически важным компонентам Android/TV и не может быть отключён."
                                                }
                                                val freshDetails = readTvDetails(adb)
                                                val freshProfile = matchTvModelProfile(freshDetails, tvModelProfiles, packageFacts)?.profile
                                                require(pkg !in (freshProfile?.neverDisable ?: emptySet())) {
                                                    "Профиль этой модели запрещает отключать $pkg. Команда отменена."
                                                }
                                                changePackageStateTracked(context, adb, pkg, false)
                                                "Системный пакет отключён: $pkg"
                                            }
                                        }, { result ->
                                            if (!result.startsWith("Ошибка")) {
                                                disabledOnDevice = disabledOnDevice + pkg
                                                managedSystemDisabledPackages = managedSystemDisabledPackages + pkg
                                                settings.edit().putStringSet("managed_system_disabled_packages", managedSystemDisabledPackages).apply()
                                            }
                                        })
                                    }) { Text("Отключить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingSystemDisable = null }) { Text("Отмена") }
                                }
                            )
                        }
                        if (managedSystemDisabledPackages.isNotEmpty() || disabledAutoStart.isNotEmpty()) {
                            Text("Изменения системных компонентов под управлением приложения: системных пакетов — ${managedSystemDisabledPackages.size}; автозапуск — ${disabledAutoStart.size}", color = GoldLight, fontSize = 11.sp)
                            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                pendingRestoreManagedChanges = true
                            }) { Text("Восстановить системные компоненты и автозапуск") }
                        }
                        if (pendingRestoreManagedChanges) {
                            AlertDialog(
                                onDismissRequest = { pendingRestoreManagedChanges = false },
                                title = { Text("Восстановить системные изменения?") },
                                text = { Text("Будут включены только системные пакеты и компоненты автозапуска, которые отключало это приложение. Защищённые компоненты не будут отключаться. Продолжить?") },
                                confirmButton = {
                                    TextButton(enabled = !busy, onClick = {
                                        pendingRestoreManagedChanges = false
                                        val systems = managedSystemDisabledPackages.toSet()
                                        val components = disabledAutoStart.toSet()
                                        val host = ip.trim()
                                        val p = port.toIntOrNull() ?: 5555
                                        if (host.isBlank() || p !in 1..65535) {
                                            status = "Сначала укажи IP и порт ADB"
                                        } else runTask({
                                            connectWithRetry(context, host, p) { adb ->
                                                require(readPackageDisableCapability(adb)) {
                                                    "Package Manager не подтвердил поддержку изменения состояния пакетов. Восстановление системных компонентов остановлено."
                                                }
                                                val installed = readAllPackages(adb).toSet()
                                                val restoredSystems = mutableSetOf<String>()
                                                val restoredComponents = mutableSetOf<String>()
                                                val failures = mutableListOf<String>()
                                                systems.forEach { pkg ->
                                                    if (pkg !in installed) failures.add("$pkg (не установлен)")
                                                    else if (isProtectedSystemPackage(pkg)) failures.add("$pkg (защищённый компонент)")
                                                    else try {
                                                        changePackageStateTracked(context, adb, pkg, true)
                                                        restoredSystems.add(pkg)
                                                    } catch (_: Exception) { failures.add(pkg) }
                                                }
                                                components.forEach { component ->
                                                    if (component.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+"))) try {
                                                        setAutoStartReceiverEnabledTracked(context, adb, component, true)
                                                        restoredComponents.add(component)
                                                    } catch (_: Exception) { failures.add(component) }
                                                    else failures.add("$component (неверный идентификатор)")
                                                }
                                                val actualDisabledAfterRestore = readDisabledPackages(adb)
                                                activity.runOnUiThread {
                                                    managedSystemDisabledPackages = managedSystemDisabledPackages - restoredSystems
                                                    disabledAutoStart = disabledAutoStart - restoredComponents
                                                    disabledOnDevice = actualDisabledAfterRestore
                                                    settings.edit()
                                                        .putStringSet("managed_system_disabled_packages", managedSystemDisabledPackages)
                                                        .putStringSet("disabled_autostart_components", disabledAutoStart)
                                                        .apply()
                                                }
                                                if (failures.isEmpty()) "Системные компоненты и автозапуск восстановлены"
                                                else "Восстановлено частично. Осталось повторить: ${failures.joinToString()}"
                                            }
                                        })
                                    }) { Text("Восстановить") }
                                },
                                dismissButton = {
                                    TextButton(onClick = { pendingRestoreManagedChanges = false }) { Text("Отмена") }
                                }
                            )
                        }
                        if (disabledPackages.isNotEmpty()) {
                            Text("Отключено этим приложением: ${disabledPackages.size}", color = GoldLight)
                            Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                val host = ip.trim(); val p = port.toIntOrNull() ?: 5555
                                val restoreList = disabledPackages.toList()
                                runTask({
                                    connectWithRetry(context, host, p) { adb ->
                                        require(readPackageDisableCapability(adb)) {
                                            "Package Manager не подтвердил поддержку изменения состояния пакетов. Восстановление остановлено."
                                        }
                                        val failed = mutableListOf<String>()
                                        restoreList.forEach { pkg -> try { changePackageStateTracked(context, adb, pkg, true) } catch (_: Exception) { failed.add(pkg) } }
                                        if (failed.isEmpty()) "Все приложения восстановлены" else "Не удалось восстановить: ${failed.joinToString()}"
                                    }
                                }, { result ->
                                    if (result == "Все приложения восстановлены") {
                                        disabledPackages = emptySet()
                                        settings.edit().remove("disabled_packages").apply()
                                    }
                                })
                            }) { Text("Восстановить все отключённые") }
                        }
                        Text("Показываются только пользовательские приложения. Системные службы и лаунчер не затрагиваются. Отключение приложения может нарушить его работу.", color = Color.LightGray, fontSize = 11.sp)
                    }
                }
                }

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = Panel
                    )
                ) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Android,
                                contentDescription = null,
                                tint = Accent
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "Установка APK",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }

                        Text(
                            selectedName,
                            color = Color.LightGray
                        )

                        OutlinedButton(
                            onClick = {
                                picker.launch(
                                    "application/vnd.android.package-archive"
                                )
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Выбрать APK")
                        }

                        Button(
                            enabled = !busy && selectedUri != null,
                            onClick = {
                                val uri = selectedUri
                                val host = ip.trim()
                                val p = port.toIntOrNull()

                                if (uri == null) {
                                    status = "Сначала выбери APK"
                                } else if (
                                    host.isBlank() || p == null ||
                                    p !in 1..65535
                                ) {
                                    status = "Проверь IP и порт телевизора"
                                } else {
                                    runTask(
                                        action = {
                                            val apkFile = File(
                                                context.cacheDir,
                                                "selected_app.apk"
                                            )

                                            context.contentResolver
                                                .openInputStream(uri)
                                                ?.use { input ->
                                                    apkFile.outputStream().use {
                                                        output ->
                                                        input.copyTo(output)
                                                    }
                                                }
                                                ?: throw Exception(
                                                    "Не удалось прочитать APK"
                                                )

                                            connectWithRetry(
                                                context,
                                                host,
                                                p
                                            ) { adb ->
                                                installApkAndVerify(context, adb, apkFile, "Wi-Fi ADB")
                                            }
                                        },
                                        onFinished = { result ->
                                            if (result.startsWith("APK успешно установлен и проверен")) {
                                                val entry =
                                                    "$selectedName — $host:$p"

                                                history.add(0, entry)
                                                while (history.size > 30) {
                                                    history.removeAt(
                                                        history.lastIndex
                                                    )
                                                }
                                                saveHistory(context, history)
                                            }
                                        }
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (busy) "Выполняется..." else "Установить APK"
                            )
                        }
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = Panel
                    )
                ) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "История установок",
                            style = MaterialTheme.typography.titleMedium
                        )

                        if (history.isEmpty()) {
                            Text(
                                "История пока пуста",
                                color = Color.LightGray
                            )
                        }

                        history.forEach {
                            Text(it, color = Color.LightGray, fontSize = 13.sp)
                            HorizontalDivider(color = Color.DarkGray)
                        }

                        if (history.isNotEmpty()) {
                            TextButton(
                                onClick = {
                                    history.clear()
                                    saveHistory(context, history)
                                }
                            ) {
                                Text("Очистить историю")
                            }
                        }
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = Panel
                    )
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            "Статус",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            status,
                            color = if (status.startsWith("Ошибка")) {
                                Color(0xFFFF7777)
                            } else {
                                Color.LightGray
                            }
                        )
                    }
                }

                Text(
                    "Важно: установка APK поддерживается на Android TV " +
                        "и Android-приставках. Hisense VIDAA не является " +
                        "Android TV и не поддерживает установку Android APK.",
                    color = Color.LightGray,
                    fontSize = 12.sp
                )

                Text(
                    "TV APK Installer • $APP_VERSION",
                    color = Color.Gray,
                    fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
            }
        }
        }
        }
    }
}
