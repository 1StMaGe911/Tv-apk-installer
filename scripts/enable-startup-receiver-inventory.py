from pathlib import Path
import re

root = Path(__file__).resolve().parents[1] / "vendor" / "cleanyourtv-app"

def once(path, old, new):
    s = path.read_text(encoding="utf-8")
    if new in s:
        return
    if s.count(old) != 1:
        raise SystemExit(f"Expected one integration anchor in {path}: {old!r}; found {s.count(old)}")
    path.write_text(s.replace(old, new), encoding="utf-8")

src = r'''package tv.cleanyour.core.probe

import tv.cleanyour.core.model.RawShell
import tv.cleanyour.core.model.ShellLine
import tv.cleanyour.core.session.ExecSpec
import tv.cleanyour.core.session.RetryClass
import tv.cleanyour.core.session.TvSession

enum class StartupComponentState { DEFAULT, ENABLED, DISABLED, UNKNOWN }
data class StartupReceiver(val component: String, val packageName: String, val lockedBoot: Boolean, val userInstalled: Boolean, val enabledState: StartupComponentState = StartupComponentState.UNKNOWN)
data class StartupReceiverInventory(val receivers: List<StartupReceiver>, val bootQuerySupported: Boolean?, val lockedBootQuerySupported: Boolean?)

object StartupReceiverParser {
    private const val MARK = "@@cyt-boot@@ "
    private val component = Regex("^([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)/([A-Za-z0-9_.$]+)$")

    fun parse(stdout: String): StartupReceiverInventory {
        val sections = linkedMapOf<String, MutableList<String>>()
        var current: String? = null
        for (raw in stdout.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.startsWith("@@cyt-state@@ ")) {
                current = null
                continue
            }
            if (line.startsWith(MARK)) {
                val name = line.removePrefix(MARK)
                if (name !in setOf("user", "boot", "locked") || name in sections) throw ProbeException(ProbeStage.PACKAGES, "unexpected boot receiver section")
                current = name
                sections[name] = mutableListOf()
            } else current?.let { sections.getValue(it) += line }
        }
        if (!sections.keys.containsAll(listOf("user", "boot", "locked"))) throw ProbeException(ProbeStage.PACKAGES, "boot receiver output is incomplete")
        fun supported(name: String): Boolean? {
            val lines = sections.getValue(name)
            return when {
                lines.any { it.trim() == "__cyt_query_unsupported__" } -> false
                lines.any { component.matches(it.trim()) } -> true
                lines.any { it.trim().isNotEmpty() && !it.trim().startsWith("No activities found") } -> true
                else -> null
            }
        }
        val userPackages = sections.getValue("user").mapNotNull { line -> line.trim().removePrefix("package:").takeIf { it != line.trim() && it.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")) } }.toSet()
        val stateBlocks = Regex("(?ms)^@@cyt-state@@ ([A-Za-z0-9_.]+)\\s*\\n(.*?)(?=^@@cyt-state@@ |\\z)")
            .findAll(stdout).associate { it.groupValues[1] to it.groupValues[2] }
        fun componentState(packageName: String, componentName: String): StartupComponentState {
            val dump = stateBlocks[packageName] ?: return StartupComponentState.UNKNOWN
            val enabledHeader = Regex("(?m)^\\s*enabledComponents:\\s*$").find(dump) ?: return StartupComponentState.UNKNOWN
            val disabledHeader = Regex("(?m)^\\s*disabledComponents:\\s*$").find(dump) ?: return StartupComponentState.UNKNOWN
            fun entriesAfter(header: MatchResult): Set<String> {
                val start = (header.range.last + 1).coerceIn(0, dump.length)
                val nextHeader = Regex("(?m)^\\\\s*(?:enabledComponents|disabledComponents):\\\\s*$")
                    .findAll(dump, start)
                    .firstOrNull()
                val end = (nextHeader?.range?.first ?: dump.length).coerceIn(start, dump.length)
                return dump.substring(start, end).lineSequence()
                    .map { it.trim().trim(',', '[', ']', '{', '}') }
                    .filter { it.startsWith(packageName + "/") }
                    .toSet()
            }
            // Some Android/vendor builds print these sections in the opposite order.
            // Bound each section by the next header instead of assuming enabled comes first.
            val enabled = entriesAfter(enabledHeader)
            val disabled = entriesAfter(disabledHeader)
            return when {
                componentName in enabled -> StartupComponentState.ENABLED
                componentName in disabled -> StartupComponentState.DISABLED
                else -> StartupComponentState.DEFAULT
            }
        }
        val receivers = linkedMapOf<String, StartupReceiver>()
        for ((name, locked) in listOf("boot" to false, "locked" to true)) {
            for (line in sections.getValue(name)) {
                val value = line.trim()
                val match = component.matchEntire(value) ?: continue
                val pkg = match.groupValues[1]
                receivers.putIfAbsent(value, StartupReceiver(value, pkg, locked, pkg in userPackages, componentState(pkg, value)))
            }
        }
        return StartupReceiverInventory(receivers.values.take(300), supported("boot"), supported("locked"))
    }
}

@OptIn(RawShell::class)
class AdbStartupReceiverReader {
    suspend fun read(session: TvSession): StartupReceiverInventory {
        val result = session.exec(SCRIPT, ExecSpec(timeoutMs = 25_000, stdoutCap = 96 * 1024, retry = RetryClass.IDEMPOTENT_READ))
        if (result.truncated) throw ProbeException(ProbeStage.PACKAGES, "boot receiver output exceeded limit")
        return StartupReceiverParser.parse(result.stdout)
    }
    companion object {
        internal val SCRIPT = ShellLine(
            "echo '@@cyt-boot@@ user'; { pm list packages -3 2>/dev/null; cmd package list packages -3 2>/dev/null; } | sort -u; " +
                "echo '@@cyt-boot@@ boot'; " +
                "if cmd package query-receivers --brief -a android.intent.action.BOOT_COMPLETED 2>/dev/null; then :; else echo '__cyt_query_unsupported__'; fi; " +
                "echo '@@cyt-boot@@ locked'; " +
                "if cmd package query-receivers --brief -a android.intent.action.LOCKED_BOOT_COMPLETED 2>/dev/null; then :; else echo '__cyt_query_unsupported__'; fi; " +
                "for pkg in $( { cmd package query-receivers --brief -a android.intent.action.BOOT_COMPLETED 2>/dev/null; cmd package query-receivers --brief -a android.intent.action.LOCKED_BOOT_COMPLETED 2>/dev/null; } | sed -n 's#^\\([^/]*\\)/.*#\\1#p' | sort -u | head -n 300 ); do " +
                "echo '@@cyt-state@@' \"\$pkg\"; dumpsys package \"\$pkg\" 2>/dev/null | awk '/^[[:space:]]*enabledComponents:/ {p=1; print; next} /^[[:space:]]*disabledComponents:/ {p=2; print; next} /^[[:space:]]*[A-Za-z][A-Za-z0-9 _-]*:$/ {p=0} p {print}'; done"
        )
    }
}
'''
p = root / "core/probe/src/main/kotlin/tv/cleanyour/core/probe/StartupReceivers.kt"
p.parent.mkdir(parents=True, exist_ok=True)
if not p.exists(): p.write_text(src, encoding="utf-8")

# The pinned Clean Your TV revision already contains this read-only inventory.
# Verify it instead of injecting duplicate imports, state events, and machine methods.
common = root / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/ManageCommon.kt"
machine = root / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/ManageMachine.kt"
common_source = common.read_text(encoding="utf-8")
machine_source = machine.read_text(encoding="utf-8")
probe_source = p.read_text(encoding="utf-8") if p.is_file() else ""
required = [
    ("ManageCommon.kt", "startupReceiverReader", common_source),
    ("ManageMachine.kt", "CheckStartupReceivers", machine_source),
    ("ManageMachine.kt", "checkStartupReceivers", machine_source),
    ("StartupReceivers.kt", "class AdbStartupReceiverReader", probe_source),
]
missing = [f"{name}: {token}" for name, token, source in required if token not in source]
if missing:
    raise SystemExit("Pinned read-only startup inventory is incomplete:\\n- " + "\\n- ".join(missing))

print("Read-only startup receiver inventory verified; no duplicate source injection performed.")


# Keep the startup inventory out of the Manage feature list: open it in its own dialog.
screens_ui = root / "feature/manage/src/main/kotlin/tv/cleanyour/feature/manage/ManageScreens.kt"
nl = chr(10)
# The pinned upstream already has a startup-receiver inventory UI; keep that implementation.


# Keep the app-settings shortcut visible across destinations, not only on the Manage home screen.
app_root = root / "app/src/main/kotlin/tv/cleanyour/app/AppRoot.kt"
once(app_root, "import androidx.compose.foundation.layout.Box" + nl,
     "import androidx.compose.foundation.layout.Box" + nl)
once(app_root, "import tv.cleanyour.feature.setup.SetupFlow" + nl,
     "import tv.cleanyour.feature.setup.SetupFlow" + nl
     + "import tv.cleanyour.ui.design.component.CytIconButton" + nl
     + "import tv.cleanyour.ui.design.icon.CytIcons" + nl)
shortcut = """        if (backStack.lastOrNull() !is Dest.Manage) {
            Box(Modifier.align(Alignment.TopEnd).padding(top = 52.dp, end = 16.dp)) {
                CytIconButton(CytIcons.Settings, context.getString(tv.cleanyour.feature.manage.R.string.manage_settings_cd), onClick = {
                    if (backStack.lastOrNull() != Dest.AppSettings) go("appsettings")
                })
            }
        }
"""
anchor = "        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(16.dp))"
if shortcut.strip() not in app_root.read_text(encoding="utf-8"):
    once(app_root, anchor, shortcut + anchor)


# Record a completed startup receiver inventory read in the per-TV history.
once(app_root,
'''import ru.tvapk.installer.TvAppsScreen''',
'''import ru.tvapk.installer.TvAppsScreen
import ru.tvapk.installer.TvAppsHistory''')
once(app_root,
'''                entry<Dest.Manage> { key ->
                    val m = rememberMachine("manage:${key.tvId}") { graph.manage(it, key.tvId?.let(::TvId)) }
                    val state by m.state.collectAsStateWithLifecycle()
                    LaunchedEffect(m) { m.effects.collect { onManageEffect(it) } }''',
'''                entry<Dest.Manage> { key ->
                    val m = rememberMachine("manage:${key.tvId}") { graph.manage(it, key.tvId?.let(::TvId)) }
                    val state by m.state.collectAsStateWithLifecycle()
                    var startupCheckWasLoading by remember(key.tvId) { mutableStateOf(false) }
                    LaunchedEffect(state.startupReceiversLoading, state.startupReceivers, state.startupReceiversError) {
                        if (startupCheckWasLoading && !state.startupReceiversLoading &&
                            state.startupReceivers != null && !state.startupReceiversError) {
                            val selectedTvId = state.current?.id?.value ?: key.tvId
                            val inventory = state.startupReceivers
                            if (selectedTvId != null && inventory != null) {
                                val boot = when (inventory.bootQuerySupported) { true -> "доступно"; false -> "не поддерживается"; null -> "неизвестно" }
                                val locked = when (inventory.lockedBootQuerySupported) { true -> "доступно"; false -> "не поддерживается"; null -> "неизвестно" }
                                TvAppsHistory.record(context, selectedTvId, "Проверен автозапуск",
                                    "Найдено компонентов: ${inventory.receivers.size}; после загрузки: $boot; до разблокировки: $locked")
                            }
                        }
                        startupCheckWasLoading = state.startupReceiversLoading
                    }
                    LaunchedEffect(m) { m.effects.collect { onManageEffect(it) } }''')
print("Startup inventory now opens in a separate dialog; app settings shortcut is global.")
