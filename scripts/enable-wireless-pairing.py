#!/usr/bin/env python3
"""Restore Android 11+ Wireless Debugging pairing UI and route paired ADB sessions."""

from pathlib import Path
import re

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new in data:
        return
    count = data.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one occurrence in {path}: {old[:120]!r}; found {count}")
    path.write_text(data.replace(old, new, 1), encoding="utf-8")

# Use one TLS-capable transport and the same paired identity for TLS and ADB AUTH.
app_graph = upstream / "app/src/main/kotlin/tv/cleanyour/app/AppGraph.kt"
replace_once(app_graph,
    "import tv.cleanyour.android.platform.PackageManagerApkInspector\n",
    "import tv.cleanyour.android.platform.PackageManagerApkInspector\nimport ru.tvapk.installer.WirelessAdbPairing\nimport ru.tvapk.installer.WirelessAdbSocketFactory\nimport tv.cleanyour.core.model.Endpoint\n")
replace_once(app_graph,
    "val sessions = AdbSessionManager(PlainSocketFactory(), signer, tls = null, clock = clock, scope = workScope, log = { CytLog.i(it) })",
    """private val wirelessAdbTransport = WirelessAdbSocketFactory(app)
    val sessions = AdbSessionManager(
        wirelessAdbTransport, signer, tls = wirelessAdbTransport, clock = clock, scope = workScope,
        log = { CytLog.i(it) },
        signerForEndpoint = { endpoint -> if (endpoint is Endpoint.Tls || WirelessAdbPairing.endpointForHost(app, endpoint.host) != null) WirelessAdbPairing.adbSigner(app) else signer },
    )""")
replace_once(app_graph,
    "        restarts = restarts,       // 0.4.8\n    )",
    """        restarts = restarts,       // 0.4.8
        endpointForTv = { tv ->
            WirelessAdbPairing.endpointForTv(app, tv)
                ?: tvs.tvs.value.firstOrNull { saved -> saved.endpoints.any { it.host == tv.host } }
                    ?.endpoints?.filterIsInstance<Endpoint.Tls>()?.firstOrNull { it.host == tv.host }
        },
    )""")
replace_once(app_graph,
    "    init {\n        // At start and off the main thread: the key (the first launch makes it),",
    "    init {\n        WirelessAdbPairing.configure(app)\n        // At start and off the main thread: the key (the first launch makes it),")

# Setup knows whether this phone has already paired with the discovered TV.
setup = upstream / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/SetupMachine.kt"
replace_once(setup,
    "    val inputKeyService: Boolean = true,\n)",
    "    val inputKeyService: Boolean = true,\n    val endpointForTv: (FoundTv) -> Endpoint? = { null },\n)")
replace_once(setup,
    "        is SetupIntent.ChangeFamily -> if (state is SetupState.OpenDoor) {\n            val f = if (event.family in Families.all) event.family else Families.ofBrand(event.family)\n            state.copy(family = f, banner = bannerFor(f, state.tv))\n        } else state\n",
    "        is SetupIntent.ChangeFamily -> if (state is SetupState.OpenDoor) {\n            val f = if (event.family in Families.all) event.family else Families.ofBrand(event.family)\n            state.copy(family = f, banner = bannerFor(f, state.tv))\n        } else state\n        SetupIntent.PairingCompleted -> when (state) { is SetupState.PairingNeeded -> door(state.tv); is SetupState.OpenDoor -> door(state.tv); else -> state }\n")
replace_once(setup,
    "    private fun door(tv: FoundTv): SetupState {\n        val pairingOnly = (tv.pairingService != null || tv.connectService != null) && tv.port5555Open != true",
    "    private fun door(tv: FoundTv): SetupState {\n        if (deps.endpointForTv(tv) is Endpoint.Tls) {\n            val family = Families.of(tv)\n            return SetupState.OpenDoor(tv, family, step = 2, phase = DoorPhase.CONNECTING, fingerprint = null, banner = bannerFor(family, tv), waitedMs = 0)\n        }\n        val pairingOnly = (tv.pairingService != null || tv.connectService != null) && tv.port5555Open != true")
replace_once(setup,
    "        val waitingForPort = s is SetupState.OpenDoor && s.tv.host.isNotEmpty() && s.phase == DoorPhase.STEPS && !blocked",
    "        val waitingForPort = s is SetupState.OpenDoor && s.tv.host.isNotEmpty() && s.phase == DoorPhase.STEPS && !blocked && deps.endpointForTv(s.tv) == null")
replace_once(setup,
    "            deps.sessions.open(Endpoint.PlainTcp(found.host), known?.id) { fp -> allowShown = true; send(Ev.Allow(fp)) }",
    "            val endpoint = deps.endpointForTv(found) ?: Endpoint.PlainTcp(found.host)\n            deps.sessions.open(endpoint, known?.id) { fp -> allowShown = true; send(Ev.Allow(fp)) }")

# Expose the pairing-complete transition to the connect UI.
flows = upstream / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/Flows.kt"
replace_once(flows,
    "data class ChangeFamily(val family: String) : SetupIntent; data object AskTvAgain : SetupIntent;",
    "data class ChangeFamily(val family: String) : SetupIntent; data object PairingCompleted : SetupIntent; data object AskTvAgain : SetupIntent;")

# Restore the six-digit pairing form (the former screen was only a computer-instructions dead end).
connect = upstream / "feature/connect/src/main/kotlin/tv/cleanyour/feature/connect/ConnectScreens.kt"
replace_once(connect,
    "import androidx.compose.foundation.layout.Arrangement\n",
    "import androidx.compose.foundation.layout.Arrangement\nimport androidx.compose.foundation.layout.Column\nimport androidx.compose.foundation.text.KeyboardOptions\nimport androidx.compose.material3.OutlinedTextField\nimport androidx.compose.ui.text.input.KeyboardType\nimport androidx.compose.runtime.rememberCoroutineScope\nimport androidx.compose.material3.Text\nimport androidx.compose.material3.MaterialTheme\nimport kotlinx.coroutines.launch\n")
replace_once(connect,
    "fun ConnectFlow(state: SetupState, extras: SetupExtras, actions: SetupActions, onReturning: () -> Unit, modifier: Modifier = Modifier, onCopyError: (String) -> Unit = {}) {",
    "fun ConnectFlow(state: SetupState, extras: SetupExtras, actions: SetupActions, onReturning: () -> Unit, modifier: Modifier = Modifier, onCopyError: (String) -> Unit = {}, onPairing: suspend (String, Int, Int) -> Unit = { _, _, _ -> }) {\n    var showManualPairing by rememberSaveable { mutableStateOf(false) }")
replace_once(connect,
    "is SetupState.PairingNeeded -> PairingScreen(state, extras, actions, modifier)",
    "is SetupState.PairingNeeded -> PairingScreen(state, extras, actions, modifier, onPairing, onBack = { actions.back() })")
# The upstream screen may have whitespace or argument formatting changes. Replace
# exactly the OpenDoor branch, and fail if it is absent or ambiguous.
connect_text = connect.read_text(encoding="utf-8")
if "onPairing = { showManualPairing = true }" not in connect_text:
    matches = list(re.finditer(r"(?m)^(\s*)is SetupState[.]OpenDoor -> DoorScreen\([^\n]*\)$", connect_text))
    if len(matches) != 1:
        raise SystemExit(f"Expected exactly one OpenDoor branch in {connect}: found {len(matches)}")
    match = matches[0]
    branch = match.group(1) + "is SetupState.OpenDoor -> if (showManualPairing) PairingScreen(SetupState.PairingNeeded(state.tv), extras, actions, modifier, onPairing = { code, pairingPort, connectPort -> onPairing(code, pairingPort, connectPort); showManualPairing = false }, onBack = { showManualPairing = false }) else DoorScreen(state, extras, actions, modifier, onCopyError, onBack = onReturning, onPairing = { showManualPairing = true })"
    connect.write_text(connect_text[:match.start()] + branch + connect_text[match.end():], encoding="utf-8")
# Match the pinned upstream declaration literally. Its signature includes the
# modifier parameter before onCopyError; the previous regex failed on this line.
# Earlier integration patches may already add onBack. Preserve the actual signature.
door_text = connect.read_text(encoding="utf-8")
door_matches = list(re.finditer(r"(?m)^fun DoorScreen\([^\n]*\) \{", door_text))
if len(door_matches) != 1:
    raise SystemExit(f"Expected one DoorScreen declaration, found {len(door_matches)}")
door_match = door_matches[0]
door_decl = door_match.group(0)
if "onPairing:" not in door_decl:
    if "onBack:" not in door_decl:
        door_decl = door_decl[:-3] + ", onBack: () -> Unit = { actions.back() }) {"
    door_decl = door_decl[:-3] + ", onPairing: () -> Unit = {}) {"
    connect.write_text(door_text[:door_match.start()] + door_decl + door_text[door_match.end():], encoding="utf-8")

replace_once(connect,
    "StepsContent(state, actions, name?.takeUnless { it == state.tv.host }, brandsOpen, onBrands = { brandsOpen = !brandsOpen })",
    "StepsContent(state, actions, name?.takeUnless { it == state.tv.host }, brandsOpen, onBrands = { brandsOpen = !brandsOpen })\n                TertiaryButton(\"Сопряжение по коду\", onPairing, Modifier.padding(top = 12.dp))")
old_pairing = '''@Composable
fun PairingScreen(state: SetupState.PairingNeeded, extras: SetupExtras, actions: SetupActions, modifier: Modifier = Modifier) {
    var steps by rememberSaveable { mutableStateOf(false) }
    ScreenScaffold(Glow.Tv, modifier, topBar = { CytTopBar(onBack = { actions.back() }) }) {
        // "Show me" opens a sheet, "Back" goes back: neither acts on the TV, so neither is guarded.
        // 0.4.6: "Report a problem" opens the GitHub form with how the TV was found (no TV read yet).
        val title = stringResource(R.string.pairing_title)
        StopCard(
            title, stringResource(R.string.pairing_body), Modifier.padding(top = 20.dp),
            primaryLabel = stringResource(R.string.pairing_show_steps), onPrimary = { steps = true },
            secondaryLabel = stringResource(R.string.action_back), onSecondary = { actions.back() },
            detailsLabel = stringResource(R.string.connect_report), onDetails = { actions.report(title) },
            primaryGuarded = false,
        )
    }
    if (steps) CytBottomSheet({ steps = false }) { PairingStepsContent() }
}'''
new_pairing = '''@Composable
fun PairingScreen(
    state: SetupState.PairingNeeded,
    extras: SetupExtras,
    actions: SetupActions,
    modifier: Modifier = Modifier,
    onPairing: suspend (String, Int, Int) -> Unit,
    onBack: () -> Unit,
) {
    var code by rememberSaveable { mutableStateOf("") }
    var pairingPort by rememberSaveable { mutableStateOf(state.tv.pairingService?.port?.toString().orEmpty()) }
    var connectPort by rememberSaveable { mutableStateOf(state.tv.connectService?.port?.toString().orEmpty()) }
    var busy by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    ScreenScaffold(Glow.Tv, modifier, topBar = { CytTopBar(onBack = onBack) }) {
        Column(modifier = Modifier.fillMaxWidth().padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ScreenTitle("Сопряжение телевизора")
            Lead("На телевизоре открой «Беспроводная отладка» → «Сопряжение устройства с помощью кода». Введи код и оба порта с экрана ТВ.", Modifier.padding(top = 4.dp))
            OutlinedTextField(
                value = code, onValueChange = { code = it.filter(Char::isDigit).take(6); error = null },
                modifier = Modifier.fillMaxWidth(), label = { Text("Код сопряжения (6 цифр)") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
            OutlinedTextField(
                value = pairingPort, onValueChange = { pairingPort = it.filter(Char::isDigit).take(5); error = null },
                modifier = Modifier.fillMaxWidth(), label = { Text("Порт сопряжения") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            OutlinedTextField(
                value = connectPort, onValueChange = { connectPort = it.filter(Char::isDigit).take(5); error = null },
                modifier = Modifier.fillMaxWidth(), label = { Text("Порт беспроводной отладки (TLS)") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Text("Порты разные: первый указан рядом с шестизначным кодом, второй — на главном экране «Беспроводная отладка».",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            PrimaryButton(if (busy) "Сопряжение…" else "Сопрячь и подключить", onClick = {
                val parsedPairingPort = pairingPort.toIntOrNull()
                val parsedConnectPort = connectPort.toIntOrNull()
                when {
                    busy -> Unit
                    code.length != 6 -> error = "Введи шестизначный код с экрана телевизора"
                    parsedPairingPort == null || parsedPairingPort !in 1..65535 -> error = "Укажи порт рядом с кодом сопряжения"
                    parsedConnectPort == null || parsedConnectPort !in 1..65535 -> error = "Укажи порт с главного экрана беспроводной отладки"
                    parsedPairingPort == parsedConnectPort -> error = "Порт сопряжения и порт подключения должны различаться"
                    else -> {
                        busy = true; error = null
                        scope.launch {
                            try { onPairing(code, parsedPairingPort, parsedConnectPort) }
                            catch (failure: Throwable) { error = failure.message ?: "Не удалось выполнить сопряжение" }
                            finally { busy = false }
                        }
                    }
                }
            }, modifier = Modifier.fillMaxWidth())
            TertiaryButton(stringResource(R.string.action_back), onBack, Modifier.padding(top = 4.dp))
        }
    }
}'''
replace_once(connect, old_pairing, new_pairing)

# Pass the entered code to the phone-side Kadb transport and then resume Setup.
app_root = upstream / "app/src/main/kotlin/tv/cleanyour/app/AppRoot.kt"
replace_once(app_root,
    "import tv.cleanyour.core.flows.SetupState\n",
    "import tv.cleanyour.core.flows.SetupIntent\nimport tv.cleanyour.core.flows.SetupState\n")
replace_once(app_root,
    "import tv.cleanyour.feature.connect.ConnectFlow\n",
    "import ru.tvapk.installer.WirelessAdbPairing\nimport tv.cleanyour.feature.connect.ConnectFlow\n")
old_call = 'if (isConnectState(state)) ConnectFlow(state, extras, m, onReturning = { go("returning") }, onCopyError = { copyText(context, it, "error") })'
new_call = '''if (isConnectState(state)) ConnectFlow(
                        state, extras, m,
                        onReturning = { go("returning") },
                        onCopyError = { copyText(context, it, "error") },
                        onPairing = { code, pairingPort, connectPort ->
                            val pairingTv = when (val pairingState = state) {\n                                is SetupState.PairingNeeded -> pairingState.tv\n                                is SetupState.OpenDoor -> pairingState.tv
                                else -> error("Экран сопряжения уже закрыт")
                            }
                            withContext(Dispatchers.IO) { WirelessAdbPairing.pair(context, pairingTv, code, pairingPort, connectPort) }
                            m.intent(SetupIntent.PairingCompleted)
                        },
                    )'''
replace_once(app_root, old_call, new_call)

# Keep the paired RSA identity for every reconnect, not only the first connection.
manager = upstream / "adb/session/src/main/kotlin/tv/cleanyour/adb/session/AdbSessionManager.kt"
replace_once(manager,
    "    private val log: (String) -> Unit = {},\n) : SessionManager {",
    "    private val log: (String) -> Unit = {},\n    private val signerForEndpoint: (Endpoint) -> AdbSigner = { signer },\n) : SessionManager {")
replace_once(manager, "socket, signer, tls,", "socket, signerForEndpoint(endpoint), tls,")
replace_once(manager,
    "Link(socketFactory, signer, tls, onAwaitingAllow, ::noteConnectFailure, ::noteHandshakeFailure)",
    "Link(socketFactory, signer, tls, onAwaitingAllow, ::noteConnectFailure, ::noteHandshakeFailure, signerForEndpoint)")

session = upstream / "adb/session/src/main/kotlin/tv/cleanyour/adb/session/AdbTvSession.kt"
replace_once(session,
    "    val onHandshakeFailure: (Throwable) -> Unit = {},\n)",
    "    val onHandshakeFailure: (Throwable) -> Unit = {},\n    val signerForEndpoint: (Endpoint) -> AdbSigner = { signer },\n)")
replace_once(session, "socket, link.signer, link.tls,", "socket, link.signerForEndpoint(endpoint), link.tls,")

# Fail the build rather than silently publishing another pairing-less APK.
checks = {
    app_graph: ("WirelessAdbSocketFactory(app)", "signerForEndpoint =", "WirelessAdbPairing.configure(app)"),
    setup: ("SetupIntent.PairingCompleted", "deps.endpointForTv(tv)", "deps.sessions.open(endpoint, known?.id)"),
    flows: ("data object PairingCompleted : SetupIntent",),
    connect: ("onPairing: suspend (String, Int, Int) -> Unit", "Код сопряжения (6 цифр)", "Порт сопряжения", "Порт беспроводной отладки (TLS)", "Сопряжение по коду"),
    app_root: ("WirelessAdbPairing.pair(context, pairingTv, code, pairingPort, connectPort)", "SetupIntent.PairingCompleted"),
    manager: ("private val signerForEndpoint: (Endpoint) -> AdbSigner = { signer }", "socket, signerForEndpoint(endpoint), tls,"),
    session: ("link.signerForEndpoint(endpoint)",),
}
missing = []
for path, markers in checks.items():
    source = path.read_text(encoding="utf-8")
    for marker in markers:
        if marker not in source:
            missing.append(f"{path.relative_to(root)}: missing {marker!r}")
if missing:
    raise SystemExit("Wireless Debugging integration incomplete:\n- " + "\n- ".join(missing))
print("Wireless Debugging pairing UI, saved identity, TLS endpoint routing and reconnect signer verified.")
