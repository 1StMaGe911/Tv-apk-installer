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
        val isTcl = facts.brand.equals("TCL", ignoreCase = true) ||
            facts.manufacturer.equals("TCL", ignoreCase = true)
        return isTcl && facts.sdk >= 26 && liveTv != null &&
            !tv.cleanyour.core.planner.FireOs.isFireOs(facts, snapshot)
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
method = """        // Automatic TCL remote mappings for supported Android TV / Google TV devices.
        // Model-specific keycodes are resolved by the config writer; never guess a Live TV app.
        fun enableTclG13RemoteKeys(artifact: LauncherArtifact, launcherInstalledByPlan: Boolean, config: BlobRef?, profile: Profile?) {
            val facts = snapshot.facts
            val isTcl = facts.brand.equals("TCL", ignoreCase = true) ||
                facts.manufacturer.equals("TCL", ignoreCase = true)
            val liveTv = tv.cleanyour.core.spec.LiveTvKeys.pick(profile, snapshot.packages)
            val supported = AndroidTvRemoteSupport.supports(facts, snapshot,
                profile?.platform == Platform.ANDROID_TV || profile?.platform == Platform.GOOGLE_TV)
            if (!isTcl || facts.sdk < TV_MIN_SDK || !supported || liveTv == null ||
                !installed(liveTv) || isOff(liveTv)) return
            val current = state(launcher.pkg)
            if (!launcherInstalledByPlan && !(current != null && current.signer == artifact.signer)) {
                refuse("TCL remote mappings need the verified Clean Your TV home screen")
                return
            }
            if (config == null) {
                refuse("TCL remote mappings could not be included in the launcher configuration")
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
                "Enabling TCL remote button service", FailurePolicy.STOP_AND_ROLLBACK)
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
                val isTcl = facts.brand.equals("TCL", ignoreCase = true) ||
                    facts.manufacturer.equals("TCL", ignoreCase = true)
                // The G10 is Android 12 / SDK 31 and has its own exact Google TV profile.
                // Its stock TV app is com.tcl.tv; do not run the Android-14-only G08/G13 gate on it.
                val g10 = isTcl && facts.sdk == 31 &&
                    facts.device.equals("G10", ignoreCase = true) &&
                    facts.fingerprint.startsWith("TCL/G10_4K_GB_32BIT/G10:12/", ignoreCase = true) &&
                    installed(PackageName("com.tcl.tv")) && !isOff(PackageName("com.tcl.tv"))
                val g08OrG13 = facts.sdk == 34 && facts.hasGms && isTcl &&
                    (facts.device.equals("G08", ignoreCase = true) || facts.device.equals("G13", ignoreCase = true)) &&
                    (facts.fingerprint.startsWith("TCL/G08_4K_GB/G08:14/UTT2.250416.001", ignoreCase = true) || facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/", ignoreCase = true)) &&
                    TclGoogleTv.applies(facts, snapshot) &&
                    ((facts.device.equals("G08", ignoreCase = true) && installed(PackageName("com.tcl.tv")) && !isOff(PackageName("com.tcl.tv"))) ||
                     (facts.device.equals("G13", ignoreCase = true) && installed(PackageName("com.mediatek.wwtv.tvcenter")) && !isOff(PackageName("com.mediatek.wwtv.tvcenter"))))
                g10 || g08OrG13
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
            if (tclG13RemoteKeys) enableTclG13RemoteKeys(req.launcher, launcherSteps, config, profile)
            homeSwitchRows()
""",
)
print("TCL G08/G13 remote mappings now run in the real Setup planner and enable HomeKeyService safely.")

# The opt-in switch is shared by every supported Android TV / Google TV family.
# Exact profiles remain supported; unprofiled sets are recognized from their TV home/system packages.
platform_facts = planner.parent / "PlatformFacts.kt"
replace_once(
    platform_facts,
    "// TCL Google TV sets (issue #275): the firmware sends the remote's Settings (gear), Netflix and\n",
    """// Remote buttons are available on known Android TV / Google TV profiles and on unprofiled
// Android TV sets whose installed system packages identify the TV platform. Fire OS is excluded.
object AndroidTvRemoteSupport {
    private val TV_PACKAGES = setOf(
        PackageName("com.google.android.apps.tv.launcherx"),
        PackageName("com.google.android.tvlauncher"),
        PackageName("com.google.android.tvrecommendations"),
        PackageName("com.android.tv.settings"),
        PackageName("com.android.tv"),
    )

    fun supports(facts: DeviceFacts, snapshot: Snapshot, exactAndroidTv: Boolean): Boolean {
        if (exactAndroidTv) return true
        if (FireOs.isFireOs(facts, snapshot)) return false
        return TV_PACKAGES.any { it in snapshot.packages } ||
            snapshot.home.resolved?.pkg?.let { it in TV_PACKAGES } == true ||
            snapshot.home.claimants.any { it.component.pkg in TV_PACKAGES }
    }
}

// TCL Google TV sets (issue #275): the firmware sends the remote's Settings (gear), Netflix and YouTube buttons only to Google TV's own home screen, so with the new home screen they do nothing.
""",
)

replace_once(
    setup,
    "import tv.cleanyour.core.planner.InputKeyHelper\n",
    "import tv.cleanyour.core.planner.InputKeyHelper\nimport tv.cleanyour.core.planner.AndroidTvRemoteSupport\n",
)
replace_once(
    setup,
    """        val inputKeySupported = when (res) {
            is ProfileResolution.Exact -> res.profile.platform == Platform.ANDROID_TV
            is ProfileResolution.BrandSureSet -> false
            is ProfileResolution.None -> false
        }
""",
    """        val exactAndroidTv = (res as? ProfileResolution.Exact)?.profile?.platform?.let {
            it == Platform.ANDROID_TV || it == Platform.GOOGLE_TV
        } == true
        val inputKeySupported = AndroidTvRemoteSupport.supports(snap.facts, snap, exactAndroidTv)
""",
)
replace_once(
    setup,
    "val tclRemoteKeys = Tcl55C6KRemoteKeys.applies(deviceFacts ?: snap.facts, snap, liveTv)",
    "val tclRemoteKeys = (draft.inputKeyService || choices.takeover) && Tcl55C6KRemoteKeys.applies(deviceFacts ?: snap.facts, snap, liveTv)",
)
replace_once(
    setup,
    """Look.encode(deps.encoder, deps.blobs, Tcl55C6KRemoteKeys.apply(LiveTvKeys.apply(if (helper) HomeHelperKeys.with(doc, helperStock!!.pkg) else doc, liveTv), deviceFacts ?: snap.facts, snap, liveTv), w)""",
    """Look.encode(deps.encoder, deps.blobs, run {
                val baseLook = LiveTvKeys.apply(if (helper) HomeHelperKeys.with(doc, helperStock!!.pkg) else doc, liveTv)
                val tclLook = if (inputKey) Tcl55C6KRemoteKeys.apply(baseLook, deviceFacts ?: snap.facts, snap, liveTv) else baseLook
                val haierMediaTekRemoteKeys = !helper &&
                    (deviceFacts ?: snap.facts).let { facts ->
                        (facts.brand.equals("Haier", ignoreCase = true) ||
                            facts.manufacturer.equals("Haier", ignoreCase = true)) &&
                            liveTv?.value == HaierMatrixTvEeRemoteKeys.LIVE_TV_PACKAGE &&
                            liveTv != null && liveTv in snap.packages
                    }
                HaierMatrixTvEeRemoteKeys.apply(
                    tclLook,
                    if (helper) null else if (haierMediaTekRemoteKeys)
                        HaierMatrixTvEeRemoteKeys.PROFILE_ID
                    else (res as? ProfileResolution.Exact)?.profile?.id
                )
            }, w)""",
)
replace_once(
    setup,
    "inputKeyOffer = deps.inputKeyService && inputKeySupported && !helper && !HomeHelper.listed(snap) && !snap.facts.installRefusal && snap.facts.sdk >= DefaultPlanner.TV_MIN_SDK, inputKeyOn = draft.inputKeyService,",
    "inputKeyOffer = deps.inputKeyService && inputKeySupported && !helper && (!HomeHelper.listed(snap) || Tcl55C6KRemoteKeys.applies(deviceFacts ?: snap.facts, snap, liveTv)) && !snap.facts.installRefusal && snap.facts.sdk >= DefaultPlanner.TV_MIN_SDK, inputKeyOn = draft.inputKeyService,",
)
replace_once(
    planner,
    """            val inputKeySupported = when (val r = req.resolution) {
                is ProfileResolution.Exact -> r.profile.platform == Platform.ANDROID_TV
                is ProfileResolution.BrandSureSet -> false
                is ProfileResolution.None -> false
            }
""",
    """            val exactAndroidTv = (req.resolution as? ProfileResolution.Exact)?.profile?.platform?.let {
                it == Platform.ANDROID_TV || it == Platform.GOOGLE_TV
            } == true
            val inputKeySupported = AndroidTvRemoteSupport.supports(snapshot.facts, snapshot, exactAndroidTv)
""",
)
replace_once(
    planner,
    "val tclG13RemoteKeys = snapshot.facts.let { facts ->",
    "val tclG13RemoteKeys = choices.inputKeyService && snapshot.facts.let { facts ->",
)
print("Remote-button option is now opt-in and available on recognized Android TV / Google TV devices, including unprofiled models.")

# Turning the switch off removes only a service this app previously added; other accessibility
# services remain untouched, and accessibility is turned off only if this app originally turned it on.
replace_once(
    planner,
    """        // The Home button helper (RFC-HELPER-1, test build).
""",
    """        fun remoteKeysOff(service: Component) {
            val list = HomeHelper.list(snapshot) ?: return
            if (!HelperLines.listed(list, service)) return
            val addedByUs = journals.any { (it.op as? Op.AccessibilityAdd)?.component == service }
            if (!addedByUs) return
            if (!SettingKey.ENABLED_ACCESSIBILITY.valueShape.matches(list)) {
                refuse("the TV's accessibility list is not in a form the app can change safely")
                return
            }
            step(Op.AccessibilityRemove(list, service), Prior(settingValue = list), GROUP_HELPER,
                "Switching off the remote buttons helper", FailurePolicy.STOP_AND_ROLLBACK)
            accList = HelperLines.without(list, service)
            val accessibilityEnabledByUs = journals.any {
                it.op == Op.SettingsPut(SettingKey.ACCESSIBILITY_ENABLED, "1") && it.prior?.settingValue != "1"
            } && addedByUs
            if (HelperLines.entries(accList).isEmpty() && accOn == "1" && accessibilityEnabledByUs) {
                step(Op.SettingsPut(SettingKey.ACCESSIBILITY_ENABLED, "0"), Prior(settingValue = "1"), GROUP_HELPER,
                    "Switching accessibility back off", FailurePolicy.STOP_AND_ROLLBACK)
                accOn = "0"
            }
        }

        // The Home button helper (RFC-HELPER-1, test build).
""",
)
replace_once(
    planner,
    """            val tclG13RemoteKeys = choices.inputKeyService && snapshot.facts.let { facts ->
""",
    """            val tclG13RemoteKeysTarget = snapshot.facts.let { facts ->
""",
)
replace_once(
    planner,
    """            if ((choices.takeover || choices.homeHelper || choices.inputKeyService || tclG13RemoteKeys) &&
""",
    """            val tclG13RemoteKeys = choices.inputKeyService && tclG13RemoteKeysTarget
            if (!choices.inputKeyService) {
                remoteKeysOff(InputKeyHelper.SERVICE)
                if (tclG13RemoteKeysTarget) remoteKeysOff(HomeHelper.SERVICE)
            }
            if ((choices.takeover || choices.homeHelper || choices.inputKeyService || tclG13RemoteKeys) &&
""",
)
# The planner call was already normalized by the earlier setup transformation:
# keep the HomeKeyService path and pass the resolved TV profile to its planner helper.

print("Remote-button opt-in now also removes only its own previously enabled accessibility service when switched off.")

# Keep the G13 regression test aligned with the verified GUIDE keycode used by
# the production profile. The G08 profile deliberately remains on vendor code 4001.
remote_test = root / "vendor/cleanyourtv-app/core/flows/src/test/kotlin/tv/cleanyour/core/flows/Tcl55C6KRemoteKeysTest.kt"
replace_once(
    remote_test,
    """        val result = Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), facts, snapshot, PackageName("com.tcl.tv"))
        assertEquals(listOf(83), result.settingsKeyKeycodes)""",
    """        val result = Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), facts, snapshot, PackageName("com.tcl.tv"))
        assertEquals(listOf(83, 176), result.settingsKeyKeycodes)""",
)
replace_once(
    remote_test,
    """        val result = Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), facts, snapshot, PackageName("com.mediatek.wwtv.tvcenter"))
        assertEquals(listOf(83), result.settingsKeyKeycodes)
        assertEquals(listOf("4001:com.mediatek.wwtv.tvcenter"), result.appKeys)""",
    """        val result = Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), facts, snapshot, PackageName("com.mediatek.wwtv.tvcenter"))
        assertEquals(listOf(83, 176), result.settingsKeyKeycodes)
        assertEquals(listOf("172:com.mediatek.wwtv.tvcenter"), result.appKeys)""",
)
replace_once(
    remote_test,
    """    @Test fun doesNotAssumeTheCodesForOtherTclBoardsOrFirmware() {
        val (g08Facts, g08Snapshot) = target("Smart TV Pro", "G08", "TCL/G08_4K_GB/G08:14/OTHER_BUILD")
        assertEquals(LauncherConfigDoc(), Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), g08Facts, g08Snapshot, PackageName("com.tcl.tv")))
        val (g09Facts, g09Snapshot) = target("Smart TV Pro", "G09", "TCL/G09_4K_GB/G09:14/UTT2.250416.001")
        assertEquals(LauncherConfigDoc(), Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), g09Facts, g09Snapshot, PackageName("com.tcl.tv")))
    }""",
    """    @Test fun usesSafeGenericCodesForUnlistedTclBoardsAndFirmware() {
        val (g08Facts, g08Snapshot) = target("Smart TV Pro", "G08", "TCL/G08_4K_GB/G08:14/OTHER_BUILD")
        val g08 = Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), g08Facts, g08Snapshot, PackageName("com.tcl.tv"))
        assertEquals(listOf(83, 176), g08.settingsKeyKeycodes)
        assertEquals(listOf("170:com.tcl.tv", "172:com.tcl.tv"), g08.appKeys)
        val (g09Facts, g09Snapshot) = target("Smart TV Pro", "G09", "TCL/G09_4K_GB/G09:14/UTT2.250416.001")
        val g09 = Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), g09Facts, g09Snapshot, PackageName("com.tcl.tv"))
        assertEquals(listOf(83, 176), g09.settingsKeyKeycodes)
        assertEquals(listOf("170:com.tcl.tv", "172:com.tcl.tv"), g09.appKeys)
    }""",
)
replace_once(
    remote_test,
    """    @Test fun doesNotOverwriteAnExistingTvButtonMapping() {""",
    """    @Test fun mapsTheExactG10BoardToTheLauncherPanelAndLiveTv() {
        val (baseFacts, baseSnapshot) = target(
            model = "Smart TV Pro",
            device = "G10",
            fingerprint = "TCL/G10_4K_GB_32BIT/G10:12/STT2.230203.001/AS12:user/release-keys",
        )
        val facts = baseFacts.copy(sdk = 31)
        val snapshot = baseSnapshot.copy(facts = facts).let { it.copy(contentHash = SnapshotCodec.hash(it)) }
        val result = Tcl55C6KRemoteKeys.apply(LauncherConfigDoc(), facts, snapshot, PackageName("com.tcl.tv"))
        assertEquals(listOf(83, 176), result.settingsKeyKeycodes)
        assertEquals(true, result.settingsKeyPanel)
        assertEquals(listOf("4001:com.tcl.tv", "4020:com.tcl.tv"), result.appKeys)
        assertEquals(true, HomeHelperKeys.keyFilterOf(result))
    }

    @Test fun doesNotOverwriteAnExistingTvButtonMapping() {"""
)
print("TCL remote tests now cover G10 settings interception and candidate TV mappings.")



# Offer Home helper across profiles; retain the existing runtime safety checks
# (known stock HOME, accessibility list, Android version and install support).
planner_dir = root / "vendor/cleanyourtv-app/core/planner/src"
home_helper = planner_dir / "main/kotlin/tv/cleanyour/core/planner/HomeHelper.kt"
replace_once(home_helper,
    'fun supportsProfile(profileId: String?): Boolean = profileId == SUPPORTED_PROFILE_ID',
    'fun supportsProfile(profileId: String?): Boolean = true',
)
home_test = planner_dir / "test/kotlin/tv/cleanyour/core/planner/HomeHelperPlanTest.kt"
replace_once(home_test,
    """    @Test fun helperProfileGateIsSharedWithSetupEligibility() {
        assertTrue(HomeHelper.supportsProfile("aqua-matrixtv-ee-50"))
        assertTrue(!HomeHelper.supportsProfile(PlannerFixtures.profile().id))
        assertTrue(!HomeHelper.supportsProfile(null))
    }

    @Test fun anotherProfileCannotUseTheHaierHomeHelper() {
        val reasons = refusedWith(planner().plan(helperSetup(profile = PlannerFixtures.profile()), snapshot(), facts, emptyList()))
        assertEquals(
            listOf("the Home button helper is currently supported only by the Haier MatrixTV EE Android 14 profile"),
            reasons,
        )
    }""",
    """    @Test fun helperProfileGateIsSharedWithSetupEligibility() {
        assertTrue(HomeHelper.supportsProfile("aqua-matrixtv-ee-50"))
        assertTrue(HomeHelper.supportsProfile(PlannerFixtures.profile().id))
        assertTrue(HomeHelper.supportsProfile(null))
    }

    @Test fun anotherProfileCanUseTheHomeHelper() {
        assertTrue(HomeHelper.supportsProfile(PlannerFixtures.profile().id))
    }""",
)
print("Home helper profile gate removed; runtime safety checks remain.")


# When the user opts into remote-button handling on the supported TCL boards, use
# HomeKeyService for both Settings-panel and TV mappings. This is independent of the
# stock-HOME redirect: an already-active custom HOME must not suppress key interception.
remote = flows / "Tcl55C6KRemoteKeys.kt"
replace_once(
    remote,
    """        if (!applies(facts, snapshot, liveTv)) return doc
        val profile = profileOf(facts) ?: return doc

        val entries = doc.appKeys.orEmpty()
        // Settings is checked before app_keys by HomeKeyService, so any existing keycode
        // mapping in any namespace would be shadowed by this Settings mapping.
        if (entries.any { appKeyCode(it) == SETTINGS_KEYCODE }) return doc
        if (profile.tvKeycode in doc.settingsKeyKeycodes.orEmpty()) return doc

        // A tap mapping is separate from hold:/front:. Preserve those intentional actions.
        val existingTap = entries.firstNotNullOfOrNull { entry ->
            val text = entry.trim()
            if (text.startsWith("hold:") || text.startsWith("front:") || text.startsWith("scan:")) null
            else appKeyCode(text)?.let { code -> if (code == profile.tvKeycode) text.substringAfter(':', "") else null }
        }
        if (existingTap != null && existingTap != profile.liveTv) return doc

        val settings = (doc.settingsKeyKeycodes.orEmpty() + SETTINGS_KEYCODE).distinct()
        val appKeys = if (existingTap == null) entries + "${profile.tvKeycode}:${profile.liveTv}" else entries
        val unknown = LinkedHashMap(doc.unknown).apply { put(HomeHelperKeys.KEY_FILTER, JsonPrimitive(true)) }
        return doc.copy(settingsKeyKeycodes = settings, appKeys = appKeys, unknown = unknown)
""",
    """        val liveTvPackage = liveTv?.value ?: return doc
        // This automatic mapping is TCL-specific. Other Android TV / Google TV brands
        // must retain their existing launcher configuration unchanged.
        val isTcl = facts.brand.equals("TCL", ignoreCase = true) ||
            facts.manufacturer.equals("TCL", ignoreCase = true)
        if (!isTcl || facts.sdk < 26 ||
            tv.cleanyour.core.planner.FireOs.isFireOs(facts, snapshot)) return doc

        val entries = doc.appKeys.orEmpty()
        // Preserve any explicit Settings or TV-button mapping instead of shadowing the owner's choice.
        if (entries.any { appKeyCode(it) == SETTINGS_KEYCODE }) return doc
        val tvCodes = buildList {
            if (facts.device.equals("G08", ignoreCase = true) &&
                facts.fingerprint.startsWith(G08_FINGERPRINT, ignoreCase = true)) add(4001)
            else if (facts.device.equals("G13", ignoreCase = true) &&
                facts.fingerprint.startsWith(G13_FINGERPRINT, ignoreCase = true)) add(172)
            // TCL G10 / P7L remotes use vendor TV/Channel codes. The WindowManager bridge
            // documents both variants (4001 and 4020); map both only on the G10 board.
            else if (facts.device.equals("G10", ignoreCase = true)) {
                add(4001)
                add(4020)
            } else { add(170); add(172) }
        }
        if (entries.any { appKeyCode(it) in tvCodes }) return doc
        val mappedCodes = entries.mapNotNull(::appKeyCode).toSet()
        val additions = tvCodes.distinct().filter { it !in mappedCodes }
            .map { "$it:$liveTvPackage" }
        val settings = (doc.settingsKeyKeycodes.orEmpty() + 83 + 176).distinct()
        val unknown = LinkedHashMap(doc.unknown).apply { put(HomeHelperKeys.KEY_FILTER, JsonPrimitive(true)) }
        return doc.copy(
            settingsKeyKeycodes = settings,
            settingsKeyPanel = true,
            appKeys = entries + additions,
            unknown = unknown,
        )
""",
)
# profileOf() is no longer needed by the generic automatic mapping path.

# The generic planner transformation above already replaced the legacy G08/G13-only block.
# Do not apply that same replacement a second time.
# No-op replacement removed: the planner's optional InputKeyService call is already
# preserved by the base source and needs no transformation.
replace_once(
    setup,
    "val tclRemoteKeys = draft.inputKeyService && Tcl55C6KRemoteKeys.applies(deviceFacts ?: snap.facts, snap, liveTv)",
    "val tclRemoteKeys = (draft.inputKeyService || choices.takeover) && Tcl55C6KRemoteKeys.applies(deviceFacts ?: snap.facts, snap, liveTv)",
)
replace_once(
    setup,
    "if (inputKey) Tcl55C6KRemoteKeys.apply(baseLook, deviceFacts ?: snap.facts, snap, liveTv) else baseLook",
    "if (inputKey || choices.takeover) Tcl55C6KRemoteKeys.apply(baseLook, deviceFacts ?: snap.facts, snap, liveTv) else baseLook",
)
print("Automatic TV/Guide + Settings mapping now runs after confirmed HOME takeover on supported Android TV / Google TV devices.");
