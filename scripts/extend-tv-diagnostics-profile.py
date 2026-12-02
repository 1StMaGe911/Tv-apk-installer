#!/usr/bin/env python3
"""Add model/profile and read-only package inventory checks to the separate TV diagnostics screen."""
from pathlib import Path
root = Path(__file__).resolve().parents[1]
legacy = root / "app/src/main/java/ru/tvapk/installer/MainActivity.kt"
screen = root / "app/src/main/java/ru/tvapk/installer/TvDiagnosticsScreen.kt"
source = legacy.read_text(encoding="utf-8")
for old, new in [
    ("private data class PackageFact(", "internal data class PackageFact("),
    ("private fun loadPackageFacts(", "internal fun loadPackageFacts("),
    ("private data class TvProfilePackage(", "internal data class TvProfilePackage("),
    ("private data class TvModelProfile(", "internal data class TvModelProfile("),
    ("private data class TvProfileMatch(", "internal data class TvProfileMatch("),
    ("private fun loadTvModelProfiles(", "internal fun loadTvModelProfiles("),
    ("private fun matchTvModelProfile(", "internal fun matchTvModelProfile("),
    ("private fun findCleanupCandidates(", "internal fun findCleanupCandidates("),
    ("private fun isProtectedSystemPackage(", "internal fun isProtectedSystemPackage("),
    ("private fun readTvDetails(", "internal fun readTvDetails("),
    ("private fun readAllPackages(", "internal fun readAllPackages("),
    ("private fun readDisabledPackages(", "internal fun readDisabledPackages("),
    ("private fun readPackageDisableCapability(", "internal fun readPackageDisableCapability("),
]:
    if new not in source:
        count = source.count(old)
        if count != 1:
            raise SystemExit(f"Expected one helper declaration {old!r}, found {count}")
        source = source.replace(old, new)
legacy.write_text(source, encoding="utf-8")
s = screen.read_text(encoding="utf-8")
def replace_once(old: str, new: str) -> None:
    global s
    if new in s: return
    count = s.count(old)
    if count != 1: raise SystemExit(f"Expected one diagnostics-screen anchor, found {count}: {old[:100]!r}")
    s = s.replace(old, new)
replace_once(
'''    var diagnostic by remember { mutableStateOf<TvDiagnostic?>(null) }
    val scope = rememberCoroutineScope()''',
'''    var diagnostic by remember { mutableStateOf<TvDiagnostic?>(null) }
    var profileReport by remember { mutableStateOf("Проверка модели и пакетов ещё не выполнялась.") }
    var profileBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()'''
)
replace_once(
'''    fun refresh() {
        val host = ip.trim()''',
'''    fun scanProfile() {
        val host = ip.trim()
        val adbPort = port.toIntOrNull()
        if (host.isBlank() || adbPort == null || adbPort !in 1..65535) {
            profileReport = "Проверь IP-адрес и порт ADB."
            return
        }
        scope.launch {
            profileBusy = true
            profileReport = "Считываем сведения об устройстве и установленные пакеты…"
            try {
                val report = withContext(Dispatchers.IO) {
                    Dadb.create(host, adbPort, diagnosticsKeyPair(context)).use { adb ->
                        val details = readTvDetails(adb)
                        val facts = loadPackageFacts(context)
                        val profiles = loadTvModelProfiles(context)
                        val match = matchTvModelProfile(details, profiles, facts)
                        val installed = readAllPackages(adb).toSet()
                        val disabled = readDisabledPackages(adb)
                        val candidates = findCleanupCandidates(installed.toList(), facts, match?.profile).toSet()
                        val globalApprovals = facts.values.asSequence()
                            .filter { it.category.equals("ads", true) || it.category.equals("tracking", true) }
                            .map { it.packageName }.toSet()
                        val approved = TvAutomationEngine.automaticallyApprovedPackages(
                            packageReviewFlags = match?.profile?.packages?.mapValues { it.value.ask }.orEmpty(),
                            trustedProfile = match?.profile?.automaticDisableTrusted == true,
                            knownGlobalPackages = globalApprovals
                        )
                        val protected = installed.filter { isProtectedSystemPackage(it) }.toSet()
                        val plan = TvAutomationEngine.buildPlan(
                            installedPackages = installed,
                            disabledPackages = disabled,
                            detectedCandidates = candidates,
                            profileApprovedPackages = approved,
                            protectedPackages = protected,
                            neverDisablePackages = match?.profile?.neverDisable.orEmpty()
                        )
                        val identity = details.lineSequence().filter {
                            it.startsWith("Производитель:") || it.startsWith("Бренд:") ||
                                it.startsWith("Модель:") || it.startsWith("Устройство:") ||
                                it.startsWith("Android:") || it.startsWith("Сборка:")
                        }.joinToString("\\n")
                        val reviewNames = candidates.filter { it !in approved && it !in protected }.take(5)
                        buildString {
                            appendLine(if (match == null) "Профиль модели: не найден — автоматические рекомендации не подтверждены."
                                else "Профиль: ${match.profile.id} (${match.matchLabel})")
                            appendLine("Проверенных встроенных профилей: ${profiles.size}")
                            appendLine("Установлено приложений и компонентов: ${installed.size}")
                            appendLine("Кандидаты на проверку: ${plan.detectedCount}")
                            appendLine("Безопасно рекомендованы правилами: ${plan.approvedCount}")
                            appendLine("Требуют ручной проверки: ${plan.reviewCount}")
                            appendLine("Защищены системной политикой: ${plan.blockedCount}")
                            appendLine("Уже отключены: ${plan.alreadyDisabledCount}")
                            val adbCapability = if (readPackageDisableCapability(adb)) "поддерживается" else "не подтверждено"
                            appendLine("Отключение через ADB: $adbCapability")
                            appendLine()
                            appendLine("Идентификация устройства:")
                            appendLine(identity)
                            if (reviewNames.isNotEmpty()) {
                                appendLine()
                                appendLine("Примеры кандидатов только для ручной проверки:")
                                reviewNames.forEach { appendLine("• $it") }
                            }
                            appendLine()
                            append("Проверка только для чтения. Ничего не отключено и не удалено.")
                        }
                    }
                }
                profileReport = report
            } catch (e: Exception) {
                profileReport = "Не удалось выполнить проверку. Проверь подключение ADB и разрешение отладки."
            } finally { profileBusy = false }
        }
    }

    fun refresh() {
        val host = ip.trim()'''
)
replace_once(
'''                Text("РЕСУРСЫ", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)''',
'''                Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("МОДЕЛЬ И УСТАНОВЛЕННЫЕ ПАКЕТЫ", style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text("Сверка с профилями Clean Your TV, подсчёт кандидатов, ручной проверки и защищённых компонентов. Без изменений в системе.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick = { scanProfile() }, enabled = !profileBusy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (profileBusy) "Выполняется проверка…" else "Проверить модель и приложения")
                        }
                        if (profileBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(profileReport, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(
                            onClick = {
                                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Отчёт диагностики ТВ", profileReport))
                                android.widget.Toast.makeText(context, "Отчёт скопирован", android.widget.Toast.LENGTH_SHORT).show()
                            },
                            enabled = !profileBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Скопировать отчёт")
                        }
                    }
                }
                Text("РЕСУРСЫ", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)'''
)
screen.write_text(s, encoding="utf-8")
print("Read-only model/profile/package diagnostics integrated.")


# 0.9.129: consolidate the legacy model/profile/package diagnostics into the
# one Diagnostics destination. The old bottom "Диагностика ТВ" row and its
# separate navigation route are removed; the ADB terminal remains independent.
def merge_file_once(path: Path, old_text: str, new_text: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new_text and new_text in data:
        return
    count = data.count(old_text)
    if count != 1:
        raise SystemExit(f"Expected one merge anchor in {path}, found {count}: {old_text[:120]!r}")
    path.write_text(data.replace(old_text, new_text), encoding="utf-8")

upstream = root / "vendor/cleanyourtv-app"
app_root = upstream / "app/src/main/kotlin/tv/cleanyour/app/AppRoot.kt"
manage_screens = upstream / "feature/manage/src/main/kotlin/tv/cleanyour/feature/manage/ManageScreens.kt"

# Turn the former standalone screen into an embeddable section. Its model/profile
# scan, CPU/RAM/storage rings, temperature, uptime and network cards stay intact.
merge_file_once(
    screen,
    "fun TvDiagnosticsScreen(onBack: () -> Unit) {",
    "fun TvDiagnosticsContent() {",
)
merge_file_once(
    screen,
    """    val d = diagnostic
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Диагностика ТВ", fontWeight = FontWeight.SemiBold) },
            navigationIcon = { TextButton(onClick = onBack) { Text("← Назад") } },
            actions = { TextButton(onClick = { refresh() }, enabled = !busy) { Text("Обновить") } }
        )
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.background)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),""",
    """    val d = diagnostic
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 16.dp, vertical = 12.dp),""",
)
merge_file_once(
    screen,
    """            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun DiagnosticRadialMetric""",
    """            Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun DiagnosticRadialMetric""",
)

# Remove the duplicate lower diagnostics row and its separate route.
merge_file_once(
    manage_screens,
    """            ListRow("Диагностика ТВ", subtitle = "Оперативная память, процессор, температура и хранилище", onClick = onTvDiagnostics)
""",
    "",
)
merge_file_once(
    manage_screens,
    "onTvDiagnostics: () -> Unit = {}) {",
    ") {",
)
merge_file_once(
    app_root,
    "import ru.tvapk.installer.TvDiagnosticsScreen",
    "import ru.tvapk.installer.TvDiagnosticsContent",
)
merge_file_once(
    app_root,
    "    @Serializable data object TvDiagnostics : Dest\n",
    "",
)
merge_file_once(
    app_root,
    '        "tvdiagnostics" -> Dest.TvDiagnostics\n',
    "",
)
merge_file_once(
    app_root,
    """                entry<Dest.TvDiagnostics> {
                    TvDiagnosticsScreen(onBack = { go("back") })
                }
""",
    "",
)
merge_file_once(
    app_root,
    ', onTvDiagnostics = { go("tvdiagnostics") }',
    "",
)

# The unified dashboard owns the only diagnostics button. Append the former
# model/profile diagnostics panel inside that dashboard, not as a second screen.
merge_file_once(
    manage_screens,
    "fun DiagnosticsScreen(state: ManageState, onIntent: (ManageIntent) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {",
    "fun DiagnosticsScreen(state: ManageState, onIntent: (ManageIntent) -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier, extraContent: @Composable () -> Unit = {}) {",
)
merge_file_once(
    manage_screens,
    """            if (filteredApps.isEmpty()) Body("По этому запросу приложения не найдены.", Modifier.padding(top = 8.dp))
        }
    }
}""",
    """            if (filteredApps.isEmpty()) Body("По этому запросу приложения не найдены.", Modifier.padding(top = 8.dp))
        }
        extraContent()
    }
}""",
)
merge_file_once(
    app_root,
    "import ru.tvapk.installer.TvDiagnosticsContent",
    "import ru.tvapk.installer.TvDiagnosticsContent",
)
merge_file_once(
    app_root,
    'DiagnosticsScreen(state, m::dispatch, onBack = { go("back") })',
    'DiagnosticsScreen(state, m::dispatch, onBack = { go("back") }, extraContent = { TvDiagnosticsContent() })',
)
print("0.9.129: one diagnostics screen now contains legacy model/profile checks and charts.")
