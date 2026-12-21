#!/usr/bin/env python3
"""Enable the verified TCL G13 remote mappings in the real Setup planner."""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
flows = root / "vendor/cleanyourtv-app/core/flows/src/main/kotlin/tv/cleanyour/core/flows"
planner = root / "vendor/cleanyourtv-app/core/planner/src/main/kotlin/tv/cleanyour/core/planner/DefaultPlanner.kt"

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new in data:
        return
    count = data.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one occurrence in {path}: {old!r}; found {count}")
    path.write_text(data.replace(old, new), encoding="utf-8")

remote = flows / "Tcl55C6KRemoteKeys.kt"
replace_once(
    remote,
    """    private const val TV_KEYCODE = 4001
    private const val G08_FINGERPRINT = "TCL/G08_4K_GB/G08:14/UTT2.250416.001"
    private const val G13_FINGERPRINT = "TCL/G13_2K_GB/G13:14/"
    private const val TCL_LIVE_TV = "com.tcl.tv"
    private const val MEDIATEK_LIVE_TV = "com.mediatek.wwtv.tvcenter"

    private enum class RemoteProfile(val liveTv: String) {
        G08(TCL_LIVE_TV),
        G13(MEDIATEK_LIVE_TV),
    }
""",
    """    private const val G08_TV_KEYCODE = 4001
    private const val G13_TV_KEYCODE = 172
    private const val G08_FINGERPRINT = "TCL/G08_4K_GB/G08:14/UTT2.250416.001"
    private const val G13_FINGERPRINT = "TCL/G13_2K_GB/G13:14/"
    private const val TCL_LIVE_TV = "com.tcl.tv"
    private const val MEDIATEK_LIVE_TV = "com.mediatek.wwtv.tvcenter"

    private enum class RemoteProfile(val tvKeycode: Int, val liveTv: String) {
        G08(G08_TV_KEYCODE, TCL_LIVE_TV),
        // The tested G13 remote reports KEYCODE_GUIDE (172), not the G08 vendor code 4001.
        G13(G13_TV_KEYCODE, MEDIATEK_LIVE_TV),
    }

    fun applies(facts: DeviceFacts, snapshot: Snapshot, liveTv: PackageName?): Boolean {
        val profile = profileOf(facts) ?: return false
        return facts.hasGms && facts.sdk == 34 &&
            TclGoogleTv.applies(facts, snapshot) && liveTv?.value == profile.liveTv
    }
""",
)
replace_once(
    remote,
    """        val profile = profileOf(facts) ?: return doc
        if (!facts.hasGms ||
            facts.sdk != 34 ||
            !TclGoogleTv.applies(facts, snapshot) ||
            liveTv?.value != profile.liveTv
        ) return doc
""",
    """        if (!applies(facts, snapshot, liveTv)) return doc
        val profile = profileOf(facts) ?: return doc
""",
)
replace_once(remote, "if (TV_KEYCODE in doc.settingsKeyKeycodes.orEmpty()) return doc",
             "if (profile.tvKeycode in doc.settingsKeyKeycodes.orEmpty()) return doc")
replace_once(remote, "if (code == TV_KEYCODE) text.substringAfter(':', \"\") else null",
             "if (code == profile.tvKeycode) text.substringAfter(':', \"\") else null")
replace_once(remote, 'entries + "$TV_KEYCODE:${profile.liveTv}"',
             'entries + "${profile.tvKeycode}:${profile.liveTv}"')

setup = flows / "SetupMachine.kt"
replace_once(
    setup,
    """        val inputKey = deps.inputKeyService && draft.inputKeyService && !helper
        val look = if (!possible && !helper && !inputKey) null else attempt { val (doc, w) = drafts.docOf(sheet, dock, cards, lookContext)
""",
    """        val inputKey = deps.inputKeyService && draft.inputKeyService && !helper
        // The TCL G13 profile needs its HomeKeyService-backed Settings and TV mappings even when
        // this run is only refreshing an already-active Clean Your TV home screen.
        val tclRemoteKeys = Tcl55C6KRemoteKeys.applies(deviceFacts ?: snap.facts, snap, liveTv)
        val look = if (!possible && !helper && !inputKey && !tclRemoteKeys) null else attempt { val (doc, w) = drafts.docOf(sheet, dock, cards, lookContext)
""",
)

replace_once(
    planner,
    """        fun inputKey(artifact: LauncherArtifact, launcherInstalledByPlan: Boolean, supported: Boolean) {
""",
    """        fun inputKey(artifact: LauncherArtifact, launcherInstalledByPlan: Boolean, supported: Boolean) {
""",
)
anchor = """        // The Home button helper (RFC-HELPER-1, test build).
"""
method = """        // Exact TCL G13 remote mapping. This is separate from the Home-button redirect helper:
        // HomeKeyService reads settings_key_keycodes and app_keys from the pushed launcher config.
        fun enableTclG13RemoteKeys(artifact: LauncherArtifact, launcherInstalledByPlan: Boolean, config: BlobRef?) {
            val facts = snapshot.facts
            val liveTv = PackageName("com.mediatek.wwtv.tvcenter")
            val eligible = facts.sdk == 34 && facts.hasGms &&
                facts.device.equals("G13", ignoreCase = true) &&
                (facts.brand.equals("TCL", ignoreCase = true) || facts.manufacturer.equals("TCL", ignoreCase = true)) &&
                facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/", ignoreCase = true) &&
                TclGoogleTv.applies(facts, snapshot) && installed(liveTv) && !isOff(liveTv)
            if (!eligible) return
            val current = state(launcher.pkg)
            if (!launcherInstalledByPlan && !(current != null && current.signer == artifact.signer)) {
                refuse("the TCL G13 remote mapping needs the verified Clean Your TV home screen")
                return
            }
            if (config == null) {
                refuse("the TCL G13 remote mapping could not be included in the launcher configuration")
                return
            }
            val list = HomeHelper.list(snapshot)
            if (list != null && !SettingKey.ENABLED_ACCESSIBILITY.valueShape.matches(list)) {
                refuse("the TV's accessibility list is not in a form the app can change safely")
                return
            }
            val service = HomeHelper.SERVICE
            val listed = HelperLines.listed(list, service)
            val needsOn = HomeHelper.needsOn(snapshot)
            if (needsOn && HelperLines.others(list, service).isNotEmpty()) {
                refuse("accessibility is off and another app's service is listed; enabling it would start that service too")
                return
            }
            if (!listed && HelperLines.entries(list).size >= HelperLines.MAX_ENTRIES) {
                refuse("the TV's accessibility list is full")
                return
            }
            if (listed && !needsOn) return
            val after = if (listed) list!! else HelperLines.appended(list, service)
            if (!listed) step(Op.AccessibilityAdd(list, service), Prior(settingValue = list), GROUP_HELPER,
                "Enabling the TCL remote button service", FailurePolicy.STOP_AND_ROLLBACK)
            if (needsOn) step(Op.SettingsPut(SettingKey.ACCESSIBILITY_ENABLED, "1"),
                Prior(settingValue = snapshot.settings[SettingKey.ACCESSIBILITY_ENABLED]), GROUP_HELPER,
                "Enabling accessibility for TCL remote buttons", FailurePolicy.STOP_AND_ROLLBACK)
            accList = after
            if (needsOn) accOn = "1"
        }

"""
replace_once(planner, anchor, method + anchor)
replace_once(
    planner,
    """                look(config, req.wallpaper, overlayGone, FailurePolicy.CONTINUE, themeRoute(version))
""",
    """                look(config, req.wallpaper, overlayGone,
                    if (tclG13RemoteKeys) FailurePolicy.STOP_AND_ROLLBACK else FailurePolicy.CONTINUE,
                    themeRoute(version))
""",
)
replace_once(
    planner,
    """            if ((choices.takeover || choices.homeHelper || choices.inputKeyService) && config != null && (launcherSteps || installed(launcher.pkg))) {
""",
    """            val tclG13RemoteKeys = snapshot.facts.let { facts ->
                facts.sdk == 34 && facts.hasGms &&
                    facts.device.equals("G13", ignoreCase = true) &&
                    (facts.brand.equals("TCL", ignoreCase = true) || facts.manufacturer.equals("TCL", ignoreCase = true)) &&
                    facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/", ignoreCase = true) &&
                    TclGoogleTv.applies(facts, snapshot) &&
                    installed(PackageName("com.mediatek.wwtv.tvcenter")) &&
                    !isOff(PackageName("com.mediatek.wwtv.tvcenter"))
            }
            if ((choices.takeover || choices.homeHelper || choices.inputKeyService || tclG13RemoteKeys) &&
                config != null && (launcherSteps || installed(launcher.pkg))) {
""",
)
replace_once(
    planner,
    """            if (choices.inputKeyService) inputKey(req.launcher, launcherSteps, inputKeySupported)
            homeSwitchRows()
""",
    """            if (choices.inputKeyService && !tclG13RemoteKeys) inputKey(req.launcher, launcherSteps, inputKeySupported)
            if (tclG13RemoteKeys) enableTclG13RemoteKeys(req.launcher, launcherSteps, config)
            homeSwitchRows()
""",
)
print("TCL G13 remote mappings now run in the real Setup planner and enable HomeKeyService safely.")
