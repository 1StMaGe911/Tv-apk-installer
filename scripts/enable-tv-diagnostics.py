#!/usr/bin/env python3
"""Add read-only Android TV diagnostics to the main menu."""
from pathlib import Path
root = Path(__file__).resolve().parents[1]
up = root / "vendor" / "cleanyourtv-app"
app = up / "app/src/main/kotlin/tv/cleanyour/app/AppRoot.kt"
manage = up / "feature/manage/src/main/kotlin/tv/cleanyour/feature/manage/ManageScreens.kt"

def replace_once(path, old, new):
    s = path.read_text(encoding="utf-8")
    if new in s: return
    n = s.count(old)
    if n != 1: raise SystemExit("Expected one match in " + str(path) + "; found " + str(n))
    path.write_text(s.replace(old, new), encoding="utf-8")

replace_once(app, "import ru.tvapk.installer.InstallHistoryScreen",
             "import ru.tvapk.installer.InstallHistoryScreen\nimport ru.tvapk.installer.TvDiagnosticsScreen")
replace_once(app, "    @Serializable data object InstallHistory : Dest",
             "    @Serializable data object TvDiagnostics : Dest\n    @Serializable data object InstallHistory : Dest")
replace_once(app, '        "installhistory" -> Dest.InstallHistory',
             '        "installhistory" -> Dest.InstallHistory\n        "tvdiagnostics" -> Dest.TvDiagnostics')
replace_once(app,
'''ManageScreen(state, m::dispatch, onInstallApk = { go("installapk") }, onTvApps = { state.current?.id?.let { backStack.add(Dest.TvApps(it.value)) } }, onInstallHistory = { go("installhistory") })''',
'''ManageScreen(state, m::dispatch, onInstallApk = { go("installapk") }, onTvApps = { state.current?.id?.let { backStack.add(Dest.TvApps(it.value)) } }, onInstallHistory = { go("installhistory") }, onTvDiagnostics = { go("tvdiagnostics") })''')
replace_once(app, "                entry<Dest.InstallHistory> {",
'''                entry<Dest.TvDiagnostics> {
                    TvDiagnosticsScreen(onBack = { go("back") })
                }
                entry<Dest.InstallHistory> {''')
replace_once(manage,
'''onInstallApk: () -> Unit = {}, onTvApps: () -> Unit = {}, onInstallHistory: () -> Unit = {}) {''',
'''onInstallApk: () -> Unit = {}, onTvApps: () -> Unit = {}, onInstallHistory: () -> Unit = {}, onTvDiagnostics: () -> Unit = {}) {''')
replace_once(manage,
'''            ListRow("История установок", subtitle = "Результаты установки APK, дата, телевизор и ошибки", onClick = onInstallHistory)''',
'''            ListRow("История установок", subtitle = "Результаты установки APK, дата, телевизор и ошибки", onClick = onInstallHistory)
            ListRow("Диагностика ТВ", subtitle = "Оперативная память, процессор, температура и хранилище", onClick = onTvDiagnostics)''')

screen = root / "app/src/main/java/ru/tvapk/installer/TvDiagnosticsScreen.kt"
screen.write_text("""
package ru.tvapk.installer

import androidx.compose.foundation.background\nimport androidx.compose.foundation.Canvas\nimport androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Color\nimport androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext\nimport kotlinx.coroutines.isActive
import java.io.File
import java.util.Locale

private fun diagnosticsKeyPair(context: android.content.Context): AdbKeyPair {
    val dir = File(context.filesDir, "adb")
    val priv = File(dir, "adbkey")
    val pub = File(dir, "adbkey.pub")
    if (!priv.exists() || !pub.exists()) { dir.mkdirs(); AdbKeyPair.generate(priv, pub) }
    return AdbKeyPair.read(priv, pub)
}

private data class TvDiagnostic(
    val model: String, val android: String, val ramUsed: Long?, val ramTotal: Long?,
    val storageUsed: Long?, val storageTotal: Long?, val cpu: Int?, val cpuFrequency: String?, val uptime: String,
    val temperature: String?
)

private fun parseMemory(raw: String): Pair<Long?, Long?> {
    fun value(key: String) = Regex("(?m)^$key:\\\\\\s+(\\\\\\d+)\\\\\\s+kB").find(raw)?.groupValues?.get(1)?.toLongOrNull()
    val total = value("MemTotal")
    val available = value("MemAvailable") ?: listOfNotNull(value("MemFree"), value("Buffers"), value("Cached")).sum().takeIf { it > 0 }
    // /proc/meminfo reports kB; convert both values to MB before display.
    return (if (total != null && available != null) ((total - available).coerceAtLeast(0) / 1024L) else null) to
        (total?.div(1024L))
}

private fun parseStorage(raw: String): Pair<Long?, Long?> {
    // First try df: Android variants differ in column layout and may wrap long device names.
    for (line in raw.substringBefore("__DATA_FS__").lineSequence()) {
        val columns = line.trim().split(Regex("\\\\\\s+"))
        val mountIndex = columns.indexOfFirst { it == "/data" || it.startsWith("/data/") }
        if (mountIndex < 0) continue
        val numbers = columns.take(mountIndex).mapNotNull { it.toLongOrNull() }
        if (numbers.size >= 3) {
            val totalKb = numbers[0]
            val usedKb = numbers[1]
            if (totalKb > 0L && usedKb >= 0L && usedKb <= totalKb) {
                return (usedKb / 1024L) to (totalKb / 1024L)
            }
        }
    }

    // Fallback: stat reports filesystem block size, total blocks and available blocks.
    val statLine = raw.substringAfter("__DATA_FS__", "")
        .lineSequence().map { it.trim().split(Regex("\\\\\\s+")) }
        .firstOrNull { it.size == 3 && it.all { value -> value.toLongOrNull() != null } }
        ?: return null to null
    val blockSize = statLine[0].toLongOrNull() ?: return null to null
    val totalBlocks = statLine[1].toLongOrNull() ?: return null to null
    val availableBlocks = statLine[2].toLongOrNull() ?: return null to null
    if (blockSize <= 0L || totalBlocks <= 0L || availableBlocks < 0L || availableBlocks > totalBlocks) {
        return null to null
    }
    val totalMb = (totalBlocks * blockSize) / (1024L * 1024L)
    val usedMb = ((totalBlocks - availableBlocks) * blockSize) / (1024L * 1024L)
    return usedMb to totalMb
}

private fun parseCpu(raw: String): Int? {
    val samples = raw.lineSequence().filter { it.startsWith("cpu ") }.mapNotNull { line ->
        val values = line.trim().split(Regex("\\\\\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (values.size < 4) null else (values.sum() to (values[3] + (values.getOrNull(4) ?: 0L)))
    }.toList()
    if (samples.size < 2) return null
    val total = samples.last().first - samples.first().first
    val idle = samples.last().second - samples.first().second
    if (total <= 0L) return null
    return (((total - idle).coerceAtLeast(0L) * 100.0) / total).toInt().coerceIn(0, 100)
}

private fun parseCpuFrequency(raw: String): String? {
    val khz = raw.lineSequence().mapNotNull { it.trim().toLongOrNull() }
        .filter { it in 100_000L..10_000_000L }.toList()
    val mhz = if (khz.isNotEmpty()) khz.average() / 1000.0 else {
        Regex("(?m)^cpu MHz\\\\\\s*:\\\\\\s*([0-9]+(?:\\\\\\.[0-9]+)?)")
            .findAll(raw).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
            .takeIf { it.isNotEmpty() }?.average() ?: return null
    }
    return if (mhz >= 1000.0) String.format(Locale.getDefault(), "%.2f ГГц", mhz / 1000.0)
        else String.format(Locale.getDefault(), "%.0f МГц", mhz)
}

private fun formatMb(mb: Long?): String {
    if (mb == null) return "—"
    return if (mb >= 1024) String.format(Locale.getDefault(), "%.1f ГБ", mb / 1024.0) else "$mb МБ"
}

private fun formatUptime(raw: String): String {
    val seconds = raw.trim().substringBefore(" ").toDoubleOrNull()?.toLong() ?: return "Нет данных"
    val days = seconds / 86400
    val hours = (seconds % 86400) / 3600
    val minutes = (seconds % 3600) / 60
    return if (days > 0) "$days дн. $hours ч." else if (hours > 0) "$hours ч. $minutes мин." else "$minutes мин."
}

private fun parseTemperature(raw: String): String? {
    val values = mutableListOf<Float>()

    // Thermalservice values are normally reported in Celsius.
    Regex("(?i)mValue\\\\s*=\\\\s*(-?[0-9]+(?:\\\\.[0-9]+)?)")
        .findAll(raw).mapNotNullTo(values) { it.groupValues[1].toFloatOrNull() }

    // Some vendor builds expose CPU/GPU/SoC temperatures through hardware_properties.
    val hardware = raw.substringAfter("__HARDWARE_PROPERTIES__", "")
    Regex("(?i)(?:CPU|GPU|SOC|skin|temperature|temp)\\\\s*[:=]\\\\s*(-?[0-9]+(?:\\\\.[0-9]+)?)")
        .findAll(hardware).mapNotNullTo(values) { it.groupValues[1].toFloatOrNull() }

    // Thermal-zone sysfs values are commonly millidegrees Celsius.
    raw.substringAfter("__THERMAL_ZONES__", "").substringBefore("__HARDWARE_PROPERTIES__")
        .lineSequence().forEach { line ->
            val match = Regex("thermal_zone[^=]*/temp=(-?[0-9]+(?:\\\\.[0-9]+)?)").find(line) ?: return@forEach
            val value = match.groupValues[1].toFloatOrNull() ?: return@forEach
            values += if (kotlin.math.abs(value) >= 1000f) value / 1000f else value
        }

    val max = values.filter { it in 0f..150f }.maxOrNull() ?: return null
    return String.format(Locale.getDefault(), "%.1f °C", max)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TvDiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val saved = remember { loadSavedTvAppsDevices(context) }
    var ip by remember { mutableStateOf(saved.firstOrNull()?.ip ?: "") }
    var port by remember { mutableStateOf(saved.firstOrNull()?.port?.toString() ?: "5555") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Подключись к телевизору, чтобы посмотреть его состояние.") }
    var diagnostic by remember { mutableStateOf<TvDiagnostic?>(null) }
    val scope = rememberCoroutineScope()
    var monitorJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun refresh() {
        val host = ip.trim()
        val adbPort = port.toIntOrNull()
        if (host.isBlank() || adbPort == null || adbPort !in 1..65535) { status = "Проверь IP-адрес и порт ADB."; return }
        monitorJob?.cancel()
        monitorJob = scope.launch {
            busy = true
            status = "Подключаемся к телевизору…"
            try {
                withContext(Dispatchers.IO) {
                    Dadb.create(host, adbPort, diagnosticsKeyPair(context)).use { adb ->
                        val model = (adb.shell("getprop ro.product.manufacturer").output.trim() + " " +
                            adb.shell("getprop ro.product.model").output.trim()).trim().ifBlank { "Android TV" }
                        val android = adb.shell("getprop ro.build.version.release").output.trim().ifBlank { "Неизвестно" }
                        mergeSavedTvAppsDevices(context, saved + TvDevice("Android TV", host, adbPort))
                        while (currentCoroutineContext().isActive) {
                            val memory = parseMemory(adb.shell("cat /proc/meminfo").output)
                            val storage = parseStorage(adb.shell("df -kP /data 2>/dev/null; echo __DATA_FS__; stat -f -c '%S %b %a' /data 2>/dev/null").output)
                            val cpu = parseCpu(adb.shell("cat /proc/stat; sleep 1; cat /proc/stat").output)
                            val cpuFrequency = parseCpuFrequency(adb.shell("cat /sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_cur_freq /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_cur_freq 2>/dev/null; grep '^cpu MHz' /proc/cpuinfo 2>/dev/null").output)
                            val uptime = formatUptime(adb.shell("cat /proc/uptime").output)
                             val temperatureRaw = adb.shell("dumpsys thermalservice 2>/dev/null; echo __THERMAL_ZONES__; for f in /sys/class/thermal/thermal_zone*/temp /sys/devices/virtual/thermal/thermal_zone*/temp; do [ -r \\\"\\$f\\\" ] && echo \\\"\\$f=\\$(cat \\\"\\$f\\\" 2>/dev/null)\\\"; done; echo __HARDWARE_PROPERTIES__; dumpsys hardware_properties 2>/dev/null").output
                            val temperature = parseTemperature(temperatureRaw)
                            val data = TvDiagnostic(model, android, memory.first, memory.second, storage.first, storage.second, cpu, cpuFrequency, uptime, temperature)
                            withContext(Dispatchers.Main) {
                                diagnostic = data
                                status = "Обновляется автоматически каждые 3 секунды"
                                busy = false
                            }
                            delay(3000)
                        }
                    }
                }
            } catch (e: Exception) {
                status = "Соединение прервано. Проверь ADB и IP-адрес."
                busy = false
            }
        }
    }

    val d = diagnostic
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Диагностика ТВ", fontWeight = FontWeight.SemiBold) },
            navigationIcon = { TextButton(onClick = onBack) { Text("← Назад") } },
            actions = { TextButton(onClick = { refresh() }, enabled = !busy) { Text("Обновить") } }
        )
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.background)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("СОСТОЯНИЕ УСТРОЙСТВА", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer)
                    Text(d?.model ?: "Ваш телевизор", style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    Text(if (d != null) "Android " + d.android + "  ·  " + ip else status,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    if (busy) { Spacer(Modifier.height(4.dp)); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                }
            }

            if (d == null) {
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Подключение к ТВ", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        saved.forEach { device ->
                            OutlinedButton(onClick = { ip = device.ip; port = device.port.toString() },
                                enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                Text(device.name + "  ·  " + device.ip + ":" + device.port)
                            }
                        }
                        OutlinedTextField(value = ip, onValueChange = { ip = it },
                            label = { Text("IP-адрес телевизора") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                        OutlinedTextField(value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) },
                            label = { Text("Порт ADB") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                        Button(onClick = { refresh() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (busy) "Подключаемся…" else "Проверить телевизор")
                        }
                    }
                }
            } else {
                Text("РЕСУРСЫ", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DiagnosticRadialMetric("Оперативная память", d.ramUsed, d.ramTotal, "занято", Modifier.weight(1f))
                    DiagnosticRadialMetric("Внутреннее хранилище", d.storageUsed, d.storageTotal, "занято", Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DiagnosticRadialMetric("Процессор", d.cpu?.toLong(), 100L, "загрузка", Modifier.weight(1f), d.cpuFrequency)
                    DiagnosticSimpleMetric("Температура", d.temperature ?: "Нет данных",
                        if (d.temperature != null) "Данные датчика ТВ" else "Датчик не предоставлен",
                        Modifier.weight(1f))
                }
                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Время работы", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(d.uptime, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                        Text("◷", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { refresh() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) "Обновляем…" else "Обновить показатели")
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun DiagnosticRadialMetric(title: String, used: Long?, total: Long?, caption: String, modifier: Modifier = Modifier, footer: String? = null) {
    val valid = used != null && total != null && total > 0L
    val fraction = if (valid) (used!!.toFloat() / total!!).coerceIn(0f, 1f) else 0f
    val progressColor = Color(0xFF20B8B0)
    val trackColor = MaterialTheme.colorScheme.surfaceVariant\n    val textColor = MaterialTheme.colorScheme.onSurfaceVariant\n    Card(modifier, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, minLines = 2)
            Box(Modifier.size(116.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val stroke = 10.dp.toPx()
                    drawArc(color = trackColor, startAngle = -90f, sweepAngle = 360f,
                        useCenter = false, style = Stroke(width = stroke, cap = StrokeCap.Round))
                    if (valid) drawArc(color = progressColor, startAngle = -90f, sweepAngle = 360f * fraction,
                        useCenter = false, style = Stroke(width = stroke, cap = StrokeCap.Round))
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (valid) "${(fraction * 100).toInt()}%" else "—",
                        style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text(caption, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(footer ?: when {
                title == "Процессор" -> "Частота недоступна"
                valid && title == "Оперативная память" -> "${used} МБ / ${total} МБ"
                valid -> "${formatMb(used)} / ${formatMb(total)}"
                else -> "Нет данных"
            },
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DiagnosticSimpleMetric(title: String, value: String, hint: String, modifier: Modifier = Modifier) {
    Card(modifier, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, minLines = 2)
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(hint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, minLines = 2)
        }
    }
}

""", encoding="utf-8")
print("Android TV diagnostics screen and main-menu route added.")
