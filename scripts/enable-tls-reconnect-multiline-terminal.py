#!/usr/bin/env python3
"""Add TLS-aware quiet reconnect and sequential multi-line ADB terminal execution."""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new in data:
        return
    count = data.count(old)
    if count != 1:
        raise SystemExit(f"Expected one anchor in {path}: found {count}: {old[:120]!r}")
    path.write_text(data.replace(old, new, 1), encoding="utf-8")

access = upstream / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/TvAccess.kt"
replace_once(access,
    '    private val log: FlowLog = FlowLog { },\n) {',
    '    private val log: FlowLog = FlowLog { },\n    private val tlsEndpointForTv: (Tv) -> Endpoint.Tls? = { null },\n) {')
old_quiet = '''    suspend fun quiet(tvId: TvId): TvSession? {
        live(tvId)?.let { return it }
        val tv = tvs.tvs.value.firstOrNull { it.id == tvId } ?: return null
        val net = discovery.network().value
        // RFC-REACH-1: any Wi-Fi; a network other than the setup's is no reason not to try (openKnown checks the TvId).
        if (!net.onWifi) return null
        for (endpoint in tv.endpoints.filterIsInstance<Endpoint.PlainTcp>()) {
            if (!attempt { discovery.probe5555(endpoint.host) }.getOrDefault(false)) continue
            val r = attempt { sessions.openKnown(endpoint, tvId) }.getOrNull()
            if (r is OpenResult.Ok) {
                tvs.upsert(current(tvId, tv).copy(lastSeenAt = clock.nowMs(), debugging = DebugState.ON, lastSubnet = net.subnet ?: tv.lastSubnet))
                return r.session
            }
        }
        return null
    }'''
new_quiet = '''    suspend fun quiet(tvId: TvId): TvSession? {
        live(tvId)?.let { return it }
        val tv = tvs.tvs.value.firstOrNull { it.id == tvId } ?: return null
        val net = discovery.network().value
        // RFC-REACH-1: any Wi-Fi; a network other than the setup's is no reason not to try (openKnown checks the TvId).
        if (!net.onWifi) return null

        suspend fun acceptKnown(endpoint: Endpoint): TvSession? {
            val result = attempt { sessions.openKnown(endpoint, tvId) }.getOrNull()
            if (result !is OpenResult.Ok) return null
            tvs.upsert(current(tvId, tv).copy(
                lastSeenAt = clock.nowMs(),
                debugging = DebugState.ON,
                lastSubnet = net.subnet ?: tv.lastSubnet,
            ))
            return result.session
        }

        for (endpoint in tv.endpoints.filterIsInstance<Endpoint.PlainTcp>()) {
            if (!attempt { discovery.probe5555(endpoint.host) }.getOrDefault(false)) continue
            acceptKnown(endpoint)?.let { return it }
        }

        // Wireless Debugging uses a saved TLS connect port; port 5555 is normally closed.
        val tlsEndpoint = tlsEndpointForTv(tv) ?: tv.endpoints.filterIsInstance<Endpoint.Tls>().firstOrNull()
        if (tlsEndpoint != null) acceptKnown(tlsEndpoint)?.let { return it }
        return null
    }'''
replace_once(access, old_quiet, new_quiet)

app_graph = upstream / "app/src/main/kotlin/tv/cleanyour/app/AppGraph.kt"
replace_once(app_graph,
    '    val access = TvAccess(sessions, discovery, tvs, clock, log = FlowLog { CytLog.i(it) })',
    '''    val access = TvAccess(
        sessions, discovery, tvs, clock,
        log = FlowLog { CytLog.i(it) },
        tlsEndpointForTv = { tv ->
            tv.endpoints.filterIsInstance<Endpoint.Tls>().firstOrNull()
                ?: tv.endpoints.filterIsInstance<Endpoint.PlainTcp>()
                    .firstNotNullOfOrNull { endpoint -> WirelessAdbPairing.endpointForHost(app, endpoint.host) }
        },
    )''')

manage = upstream / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/ManageMachine.kt"
old_runner = '''    // ADB terminal: run one bounded shell command on the currently selected TV session.
    // The session serializes shell calls and applies its package-manager safety guard.
    @OptIn(tv.cleanyour.core.model.RawShell::class)
    private suspend fun runTerminalCommand(tvId: TvId, raw: String) {
        val command = raw.trim()
        if (command.isEmpty() || command.length > 512 || command.contains('\\n') || command.contains('\\r')) {
            send(TerminalFinished(tvId, command.take(512), "Команда пустая, слишком длинная или содержит перенос строки.", true))
            return
        }
        send(TerminalRunning)
        val session = d.access.live(tvId)
        if (session == null) {
            send(TerminalFinished(tvId, command, "Нет активного ADB-подключения к телевизору.", true))
            return
        }
        try {
            val result = session.exec(ShellLine(command), ExecSpec(timeoutMs = 30_000, idleTimeoutMs = 10_000, stdoutCap = 64 * 1024, stderrCap = 16 * 1024))
            val output = buildString {
                if (result.stdout.isNotBlank()) append(result.stdout.trimEnd())
                if (result.stderr.isNotBlank()) {
                    if (isNotEmpty()) append("\\n")
                    append("[stderr] ").append(result.stderr.trimEnd())
                }
                if (result.exit != 0) {
                    if (isNotEmpty()) append("\\n")
                    append("[exit ").append(result.exit).append("]")
                }
                if (isEmpty()) append("Команда выполнена без вывода.")
            }.take(80_000)
            send(TerminalFinished(tvId, command, output, result.exit != 0))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            send(TerminalFinished(tvId, command, error.message ?: error::class.simpleName.orEmpty(), true))
        }
    }'''
new_runner = '''    // Execute a bounded multi-line block in order over one connected TV session.
    // Each line is a separate shell request on that same ADB transport, preserving safety checks.
    // Stop on the first failure and report its original line number and command.
    @OptIn(tv.cleanyour.core.model.RawShell::class)
    private suspend fun runTerminalCommand(tvId: TvId, raw: String) {
        val command = raw.trim()
        if (command.isEmpty() || command.length > 8192) {
            send(TerminalFinished(tvId, command.take(8192), "Команда пустая или блок превышает 8192 символа.", true))
            return
        }
        val commands = command.replace("\\r\\n", "\\n").replace('\\r', '\\n')
            .lines()
            .mapIndexedNotNull { index, line ->
                val cleaned = line.trim()
                if (cleaned.isEmpty() || cleaned.startsWith("#")) null else (index + 1) to cleaned
            }
        if (commands.isEmpty()) {
            send(TerminalFinished(tvId, command, "В блоке нет команд для выполнения.", true))
            return
        }
        if (commands.size > 40) {
            send(TerminalFinished(tvId, command, "Слишком много команд: максимум 40 строк за один запуск.", true))
            return
        }
        val tooLong = commands.firstOrNull { it.second.length > 512 }
        if (tooLong != null) {
            send(TerminalFinished(tvId, command, "Строка " + tooLong.first + " длиннее 512 символов.", true))
            return
        }

        send(TerminalRunning)
        val session = d.access.live(tvId)
        if (session == null) {
            send(TerminalFinished(tvId, command, "Нет активного ADB-подключения к телевизору.", true))
            return
        }
        try {
            var failed = false
            val output = buildString {
                appendLine("Команд: " + commands.size)
                for ((lineNumber, line) in commands) {
                    appendLine()
                    appendLine("> Строка " + lineNumber + ": " + line)
                    val result = session.exec(ShellLine(line), ExecSpec(
                        timeoutMs = 30_000, idleTimeoutMs = 10_000,
                        stdoutCap = 64 * 1024, stderrCap = 16 * 1024,
                    ))
                    if (result.stdout.isNotBlank()) appendLine(result.stdout.trimEnd())
                    if (result.stderr.isNotBlank()) appendLine("[stderr] " + result.stderr.trimEnd())
                    if (result.exit != 0) {
                        appendLine("[ОШИБКА: строка " + lineNumber + ", код " + result.exit + ". Выполнение остановлено.]")
                        failed = true
                        break
                    }
                    if (result.stdout.isBlank() && result.stderr.isBlank()) appendLine("Выполнено без вывода.")
                }
                if (!failed) {
                    appendLine()
                    append("Все команды выполнены.")
                }
            }.take(80_000)
            send(TerminalFinished(tvId, command, output, failed))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            send(TerminalFinished(tvId, command, error.message ?: error::class.simpleName.orEmpty(), true))
        }
    }'''
replace_once(manage, old_runner, new_runner)

screen = upstream / "feature/manage/src/main/kotlin/tv/cleanyour/feature/manage/ManageScreens.kt"
replace_once(screen,
    '        val risky = Regex("(?i)(^|[;&|]\\\\s*)(pm\\\\s+(disable-user|disable|uninstall|clear|enable|set-home)|cmd\\\\s+package\\\\s+(uninstall|disable-user)|settings\\\\s+put|rm\\\\s+-|reboot|setprop|svc\\\\s+power)").containsMatchIn(cleaned)',
    '        val riskyPattern = Regex("(?i)(^|[;&|]\\\\s*)(pm\\\\s+(disable-user|disable|uninstall|clear|enable|set-home)|cmd\\\\s+package\\\\s+(uninstall|disable-user)|settings\\\\s+put|rm\\\\s+-|reboot|setprop|svc\\\\s+power)")\n        val risky = cleaned.lineSequence().any { riskyPattern.containsMatchIn(it.trim()) }')
replace_once(screen,
    '        Body("Команды выполняются на выбранном телевизоре через активное ADB-подключение. Каждая команда запускается отдельно.", Modifier.padding(top = 8.dp))',
    '        Body("Вставь несколько команд — каждая непустая строка выполнится по порядку через одно ADB-подключение. При ошибке выполнение остановится и покажет номер строки.", Modifier.padding(top = 8.dp))')
replace_once(screen,
    '        CytTextField(command, { command = it.take(512) }, "Введите ADB Shell-команду")',
    '        CytTextField(command, { command = it.take(8192) }, "Вставьте одну или несколько ADB Shell-команд")')

checks = {
    access: ("tlsEndpointForTv: (Tv) -> Endpoint.Tls?", "sessions.openKnown(endpoint, tvId)", "val tlsEndpoint = tlsEndpointForTv(tv)"),
    app_graph: ("tlsEndpointForTv = { tv ->", "WirelessAdbPairing.endpointForHost(app, endpoint.host)"),
    manage: ("command.length > 8192", "commands.size > 40", 'lineNumber + ": " + line', "Выполнение остановлено."),
    screen: ("cleaned.lineSequence().any", "command = it.take(8192)", "через одно ADB-подключение"),
}
missing = []
for path, markers in checks.items():
    text = path.read_text(encoding="utf-8")
    for marker in markers:
        if marker not in text:
            missing.append(f"{path.relative_to(root)}: missing {marker!r}")
if missing:
    raise SystemExit("Integration incomplete:\n- " + "\n- ".join(missing))

print("TLS-aware auto reconnect and bounded multi-line ADB terminal integration verified.")
