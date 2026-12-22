#!/usr/bin/env python3
"""Install the bundled launcher even when HOME takeover is safely deferred by the Wi-Fi wizard guard.

The launcher APK install is independent from changing the default HOME. On TVs where
SetupWraith owns (or may own) saved Wi-Fi, install the launcher but keep the stock
launcher and setup wizard enabled; do not set HOME or disable either component.
"""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"


def replace_once(path: Path, old: str, new: str) -> None:
    source = path.read_text(encoding="utf-8")
    if new in source:
        return
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one occurrence in {path}: {old!r}; found {count}")
    path.write_text(source.replace(old, new, 1), encoding="utf-8")


setup = upstream / "core" / "flows" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "SetupMachine.kt"
replace_once(
    setup,
    """        val installOnlyForHaier = block in setOf(HomeBlock.WIZARD_WIFI, HomeBlock.WIZARD_WIFI_UNKNOWN) &&
            deviceFacts?.let { facts ->
                facts.sdk == 34 &&
                    (facts.brand.equals("Haier", ignoreCase = true) || facts.manufacturer.equals("Haier", ignoreCase = true)) &&
                    facts.fingerprint.startsWith("Haier/HR", ignoreCase = true)
            } == true""",
    """        val installOnlyForHaier = block in setOf(HomeBlock.WIZARD_WIFI, HomeBlock.WIZARD_WIFI_UNKNOWN) &&
            deviceFacts?.let { facts ->
                facts.sdk == 34 &&
                    (facts.brand.equals("Haier", ignoreCase = true) || facts.manufacturer.equals("Haier", ignoreCase = true)) &&
                    facts.fingerprint.startsWith("Haier/HR", ignoreCase = true)
            } == true
        // TCL G13 / Android 14 Google TV family (including S4K/S5K variants):
        // install the bundled launcher while SetupWraith owns Wi-Fi, but do not switch HOME.
        // Match the platform fingerprint, not the marketing model: these TVs report "Smart TV".
        val installOnlyForTclG13 = block in setOf(HomeBlock.WIZARD_WIFI, HomeBlock.WIZARD_WIFI_UNKNOWN) &&
            deviceFacts?.let { facts ->
                facts.sdk == 34 &&
                    facts.device.equals("G13", ignoreCase = true) &&
                    (facts.brand.equals("TCL", ignoreCase = true) || facts.manufacturer.equals("TCL", ignoreCase = true)) &&
                    facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", ignoreCase = true) &&
                    profile()?.let { p ->
                        p.id == "tcl-43s5k" &&
                            p.stockLaunchers.any { it.pkg.value == "com.google.android.apps.tv.launcherx" } &&
                            p.setupWraith?.value == "com.google.android.tungsten.setupwraith"
                    } == true
            } == true""",
)



# Launcher install eligibility is patched above, alongside the wizard ownership guard.

# Verify that install-only eligibility becomes a real APK install operation, while HOME
# and SetupWraith remain untouched until the Wi-Fi ownership guard permits takeover.
planner_tests = upstream / "core" / "planner" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "PlannerTest.kt"
replace_once(
    planner_tests,
    """    @Test fun setupOnTheMiTvIsDebloatThenLauncherThenTheGuardedSection() {""",
    """    @Test fun wizardWifiInstallOnlyReallyInstallsLauncherWithoutTouchingHomeOrWizard() {
        val snap = snapshot(extra = mapOf(wizard to PackageState(EnabledState.ENABLED, true, 1, null, false, false, null, false)))
        val request = setup(
            profile = profile(quirks = setOf(Quirk.HOME_TAKEOVER_SETUPWRAITH), setupWraith = wizard),
            choices = choices(installLauncher = true, takeover = false, wizardWifi = WizardWifi.OWNER),
        )
        val p = plan(request, snapshot = snap)
        assertTrue(ops(p).any { it is Op.Install || it is Op.InstallStream }, "the bundled launcher APK must be installed")
        assertTrue(ops(p).none { it is Op.SetHome }, "HOME must not change while SetupWraith owns Wi-Fi")
        assertTrue(ops(p).none { it == Op.Disable(stock.pkg) }, "the stock launcher must remain enabled")
        assertTrue(ops(p).none { it == Op.Disable(wizard) }, "SetupWraith must remain enabled")
        assertTrue(p.sections.isEmpty(), "an install-only plan must not create a HOME takeover section")
    }

    @Test fun setupOnTheMiTvIsDebloatThenLauncherThenTheGuardedSection() {""",
)

tests = upstream / "core" / "flows" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "SetupMachineTest.kt"
replace_once(
    tests,
    """            if (c.block != HomeBlock.NONE) assertNull(setup.config, "${c.name}: no look without the new home screen")""",
    """            if (c.block != HomeBlock.NONE && !tclG13Trial) assertNull(setup.config, "${c.name}: no look without the new home screen")""",
)
replace_once(
    tests,
    """            val acme = base.copy(brand = "Acme", manufacturer = "Acme")
            add(Case("unknown TV, wizard owns the Wi-Fi", null, acme, owns, HomeBlock.WIZARD_WIFI))""",
    """            val acme = base.copy(brand = "Acme", manufacturer = "Acme")
            add(Case("TCL 32S4K / G13 AU07, wizard owns Wi-Fi: install only", "tcl-43s5k",
                facts("G13", "TCL", sdk = 34).copy(fingerprint = "TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU07:user/release-keys"),
                owns, HomeBlock.WIZARD_WIFI))
            add(Case("TCL 43S5K / G13 AU10, wizard owns Wi-Fi: install only", "tcl-43s5k",
                facts("G13", "TCL", sdk = 34).copy(fingerprint = "TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys"),
                owns, HomeBlock.WIZARD_WIFI))
            add(Case("unknown TV, wizard owns the Wi-Fi", null, acme, owns, HomeBlock.WIZARD_WIFI))""",
)
print("Safe deferred HOME flow patched: launcher installs, while HOME takeover remains blocked by wizard Wi-Fi ownership.")

# The upstream profile is sourced from the 43S5K example folder, but its match is the
# shared TCL G13 / Android 14 platform. Never report that folder name as the TV's model.
log_codes = upstream / "core" / "flows" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "LogCodes.kt"
replace_once(
    log_codes,
    """        is ProfileResolution.Exact -> "${if (res.profile.isCandidate) "candidate" else "exact"} ${res.profile.id}" """.rstrip(),
    """        is ProfileResolution.Exact -> {
            val id = if (res.profile.id == "tcl-43s5k") "TCL G13 family" else res.profile.id
            "${if (res.profile.isCandidate) "candidate" else "exact"} $id"
        }""",
)

log_tests = upstream / "core" / "flows" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "LogCodesTest.kt"
replace_once(
    log_tests,
    """        assertEquals("exact xiaomi-mitv-axso0", LogCodes.profile(ProfileResolution.Exact(miProfile)))""",
    """        assertEquals("exact xiaomi-mitv-axso0", LogCodes.profile(ProfileResolution.Exact(miProfile)))
        val tclG13 = miProfile.copy(id = "tcl-43s5k")
        assertEquals("exact TCL G13 family", LogCodes.profile(ProfileResolution.Exact(tclG13)))""",
)


# After an install-only run on the verified TCL G13 / Android 14 family, keep the setup
# draft and ADB hold briefly, then re-probe saved-Wi-Fi ownership. This never forces HOME:
# OWNER/UNKNOWN keep waiting; NOT_OWNER triggers the ordinary planner and GateKeeper path.
replace_once(
    setup,
    "    private var draftJob: Job? = null",
    "    private var draftJob: Job? = null\n    private var tclHomeRetryJob: Job? = null\n    private var tclHomeRetryPending = false",
)
replace_once(
    setup,
    "            SetupIntent.Finish -> if (after is SetupState.Done && mutableExtras.value.finishing == null) scope.launch { finish(after.tvId) }",
    """            SetupIntent.Finish -> if (after is SetupState.Done && mutableExtras.value.finishing == null) scope.launch {
                tclHomeRetryPending = false
                tclHomeRetryJob?.cancel()
                tclHomeRetryJob = null
                tv?.takeIf { it.wizard != null }?.let { record ->
                    val cleared = record.copy(wizard = null, lastSeenAt = deps.clock.nowMs())
                    tv = cleared
                    attempt { deps.tvs.upsert(cleared) }
                }
                holdSession(after)
                finish(after.tvId)
            }""",
)
replace_once(
    setup,
    "            is SetupState.Probing, is SetupState.Found, is SetupState.Working, is SetupState.Check -> true\n            else -> false",
    "            is SetupState.Probing, is SetupState.Found, is SetupState.Working, is SetupState.Check -> true\n            is SetupState.Done -> tclHomeRetryPending\n            else -> false",
)
replace_once(
    setup,
    """        val done = record.copy(
            wizard = null,""",
    """        // Defer only this exact TCL G13 / Android 14 install-only case. A fresh snapshot
        // must later prove SetupWraith does not own saved Wi-Fi before HOME is reconsidered.
        val deferTclHomeRetry = !homeOn && plan?.sections?.isEmpty() == true &&
            plan.steps.any { it.op is Op.Install || it.op is Op.InstallStream } &&
            wizardWifi in setOf(WizardWifi.OWNER, WizardWifi.UNKNOWN) && record.wizard != null &&
            profile()?.let { p ->
                p.id == "tcl-43s5k" &&
                    p.stockLaunchers.any { it.pkg.value == "com.google.android.apps.tv.launcherx" } &&
                    p.setupWraith?.value == "com.google.android.tungsten.setupwraith"
            } == true &&
            deviceFacts?.let { facts ->
                facts.sdk == 34 && facts.device.equals("G13", true) &&
                    (facts.brand.equals("TCL", true) || facts.manufacturer.equals("TCL", true)) &&
                    facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true)
            } == true
        tclHomeRetryPending = deferTclHomeRetry
        val done = record.copy(
            wizard = if (deferTclHomeRetry) record.wizard else null,""",
)
replace_once(
    setup,
    "        send(Ev.ShowDone(tvId, DoneSummary(off, homeOn, restorePointAt, skippedNames, recommended, restorePointEarlier)))",
    "        val doneSummary = DoneSummary(off, homeOn, restorePointAt, skippedNames, recommended, restorePointEarlier)\n        send(Ev.ShowDone(tvId, doneSummary))",
)
replace_once(
    setup,
    """        }
    }

    // 0.4.8 (Restarts): the TV's Home and its boot_id""",
    """        }
        if (deferTclHomeRetry) startTclHomeRetry(tvId, done, record.wizard!!, doneSummary)
    }

    // A screen-scoped, bounded retry. Leaving the wizard cancels this job and the machine's
    // existing scope finalizer releases the held ADB session.
    private fun startTclHomeRetry(tvId: TvId, record: Tv, draft: WizardDraft, summary: DoneSummary) {
        tclHomeRetryJob?.cancel()
        tclHomeRetryJob = scope.launch {
            val finished = withTimeoutOrNull(10 * 60_000L) {
                while (tclHomeRetryPending) {
                    delay(10_000L)
                    if ((state.value as? SetupState.Done)?.tvId != tvId) return@withTimeoutOrNull false
                    val live = session ?: return@withTimeoutOrNull false
                    val fresh = attempt { deps.runner.freshSnapshot(live) }.getOrNull() ?: continue
                    snapshot = fresh
                    wifiOf = null
                    // OWNER and UNKNOWN both keep the stock launcher and SetupWraith untouched.
                    if (wizardWifi(live, fresh) != WizardWifi.NOT_OWNER) continue
                    replan(record.copy(wizard = draft), fresh = false)
                    val found = state.value as? SetupState.Found
                    if (found?.tvId == tvId && mutableExtras.value.homePossible && found.plan.sections.isNotEmpty()) {
                        tclHomeRetryPending = false
                        tclHomeRetryJob = null
                        // Reuse the normal GateKeeper + engine + rollback path.
                        makeItClean(found.plan, null)
                        return@withTimeoutOrNull true
                    }
                    // Wi-Fi is safe, but another planner rule still blocks takeover. End on Done.
                    tclHomeRetryPending = false
                    val current = tv ?: record
                    val cleared = current.copy(wizard = null, lastSeenAt = deps.clock.nowMs())
                    tv = cleared
                    attempt { deps.tvs.upsert(cleared) }
                    send(Ev.ShowDone(tvId, summary))
                    holdSession(state.value)
                    return@withTimeoutOrNull false
                }
                false
            }
            if (finished == null && tclHomeRetryPending) {
                // Timeout: keep the installed launcher and stock HOME as they are.
                tclHomeRetryPending = false
                val current = tv ?: record
                val cleared = current.copy(wizard = null, lastSeenAt = deps.clock.nowMs())
                tv = cleared
                attempt { deps.tvs.upsert(cleared) }
                holdSession(state.value)
            }
        }
    }

    // 0.4.8 (Restarts): the TV's Home and its boot_id""",
)
print("TCL G13 deferred HOME retry patch applied (bounded, screen-scoped, Wi-Fi ownership guarded).")


# TCL G13: attempt a guarded HOME assignment while preserving BOTH the stock launcher
# and SetupWraith. The previous install-only path left Home bound to Google TV forever
# on firmware that continues to report wizard_owns. This trial is deliberately exact:
# it requires the observed four HOME claimants and never disables the wizard or stock HOME.
risk = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "HomeSwitchRisk.kt"
replace_once(
    risk,
    """        isLeran32Sn4500HomeTrial(facts, profile, snapshot) -> null
        // Test build:""",
    """        isLeran32Sn4500HomeTrial(facts, profile, snapshot) -> null
        // TCL G13 Android 14 trial: keep SetupWraith and Google TV HOME enabled; only
        // change the preferred HOME component under the existing watchdog/rollback.
        isTclG13WizardHomeTrial(facts, profile, snapshot, wizardWifi) -> null
        // Test build:""",
)
replace_once(
    risk,
    """    // A narrowly-scoped experimental takeover for the owner's LERAN 32SN4500.""",
    """    // Exact TCL G13 / Android 14 firmware reported by the owner. Unlike the old takeover,
    // this path never disables SetupWraith or the stock Google TV launcher. The normal
    // SetHome -> VerifyHome -> PressHome guarded section decides whether the preference holds;
    // any wrong focus triggers the existing rollback to stock HOME.
    fun isTclG13WizardHomeTrial(facts: DeviceFacts, profile: Profile?, snapshot: Snapshot,
                                wizardWifi: WizardWifi): Boolean {
        if (profile?.id != "tcl-43s5k" || facts.sdk != 34 ||
            !facts.device.equals("G13", true) ||
            !(facts.brand.equals("TCL", true) || facts.manufacturer.equals("TCL", true)) ||
            !facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true) ||
            wizardWifi == WizardWifi.NOT_OWNER ||
            profile.setupWraith?.value != "com.android.google.tungsten.setupwraith" ||
            snapshot.home.resolved?.pkg?.value != "com.google.android.apps.tv.launcherx") return false
        val claimants = snapshot.home.claimants
        val expected = setOf(
            "com.google.android.apps.tv.launcherx",
            "com.android.google.tungsten.setupwraith",
            "com.tcl.factory.view",
            "com.android.tv.settings",
        )
        return claimants.map { it.component.pkg.value }.toSet() == expected &&
            claimants.any { it.component.pkg.value == "com.android.google.tungsten.setupwraith" &&
                it.component.cls.endsWith(".RecoveryActivity") }
    }

    // A narrowly-scoped experimental takeover for the owner's LERAN 32SN4500.""",
)
planner = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "DefaultPlanner.kt"
replace_once(
    planner,
    """            val keepStockEnabled = (profile != null && Quirk.STOCK_LAUNCHER_KEEP_ENABLED in profile.quirks) ||
                !mayGoOff(stock.pkg) || deferYandexDisable""",
    """            val keepStockEnabled = HomeSwitchRisk.isTclG13WizardHomeTrial(snapshot.facts, profile, snapshot, wizardWifi) ||
                (profile != null && Quirk.STOCK_LAUNCHER_KEEP_ENABLED in profile.quirks) ||
                !mayGoOff(stock.pkg) || deferYandexDisable""",
)
print("TCL G13 guarded HOME trial enabled: launcher install + SetHome/VerifyHome while stock HOME and SetupWraith remain enabled.")


# The setup flow must recognize the exact TCL G13 trial as a valid HOME takeover.
replace_once(
    setup,
    """        val leranHomeTrial = HomeSwitchRisk.isLeran32Sn4500HomeTrial(f, p, snap)
        val stockUnknown = !ours && !leranHomeTrial && (StockHome.of(snap, stocks) == null || StockHome.unknownAboveOurs(snap, stocks))""",
    """        val leranHomeTrial = HomeSwitchRisk.isLeran32Sn4500HomeTrial(f, p, snap)
        // The TCL G13 trial has its own exact claimant check. Do not let the factory HOME
        // placeholder make StockHome classify the known Google TV HOME as unknown.
        val tclG13HomeTrial = !ours && HomeSwitchRisk.isTclG13WizardHomeTrial(f, p, snap, wifi)
        val stockUnknown = !ours && !leranHomeTrial && !tclG13HomeTrial &&
            (StockHome.of(snap, stocks) == null || StockHome.unknownAboveOurs(snap, stocks))""",
)

# Regression case for the exact owner-reported TCL G13 firmware and claimant set.
replace_once(
    tests,
    """            // 0.4.5: the remote's app buttons need launcherx on the BRAVIA VU3.""",
    """            // Exact owner-reported TCL G13 / Android 14 claimant set: allow the guarded HOME trial.
            val tclG13 = base.copy(
                device = "G13", brand = "TCL", manufacturer = "TCL",
                fingerprint = "TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keysUKN2.241110.001/AU10:user/release-keys"
            )
            add(Case("TCL G13 Android 14 guarded HOME trial", "tcl-43s5k", tclG13, owns, HomeBlock.WIZARD_WIFI))
            // 0.4.5: the remote's app buttons need launcherx on the BRAVIA VU3.""",
)
replace_once(
    tests,
    """                    val withStock = s.copy(packages = s.packages + (stock.pkg to tv.cleanyour.core.model.PackageState(tv.cleanyour.core.model.EnabledState.ENABLED, true, 1, null, false, false, null, false)),
                        home = tv.cleanyour.core.model.HomeResolution(stock, listOf(tv.cleanyour.core.model.HomeClaimant(stock, 2))))""",
    """                    val tclTrial = c.name == "TCL G13 Android 14 guarded HOME trial"
                    val claimants = if (tclTrial) listOf(
                        tv.cleanyour.core.model.HomeClaimant(stock, 2),
                        tv.cleanyour.core.model.HomeClaimant(tv.cleanyour.core.model.Component(wizard, ".RecoveryActivity"), 0),
                        tv.cleanyour.core.model.HomeClaimant(tv.cleanyour.core.model.Component(tv.cleanyour.core.model.PackageName("com.tcl.factory.view"), ".FactoryActivity"), 0),
                        tv.cleanyour.core.model.HomeClaimant(tv.cleanyour.core.model.Component(tv.cleanyour.core.model.PackageName("com.android.tv.settings"), ".system.FallbackHome"), -1000)
                    ) else listOf(tv.cleanyour.core.model.HomeClaimant(stock, 2))
                    val withStock = s.copy(packages = s.packages + (stock.pkg to tv.cleanyour.core.model.PackageState(tv.cleanyour.core.model.EnabledState.ENABLED, true, 1, null, false, false, null, false)),
                        home = tv.cleanyour.core.model.HomeResolution(stock, claimants))""",
)


# 0.9.206: reliable TCL G13 matching plus an explicit, guarded beta HOME trial.
# The beta trial is opt-in. It keeps the stock launcher, SetupWraith and other HOME
# claimants enabled; the existing watchdog/VerifyHome/PressHome path rolls back on failure.
risk = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "HomeSwitchRisk.kt"
replace_once(
    risk,
    """        if (profile?.id != "tcl-43s5k" || facts.sdk != 34 ||
            !facts.device.equals("G13", true) ||
            !(facts.brand.equals("TCL", true) || facts.manufacturer.equals("TCL", true)) ||
            !facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true) ||
            wizardWifi == WizardWifi.NOT_OWNER ||
            profile.setupWraith?.value != "com.android.google.tungsten.setupwraith" ||
            snapshot.home.resolved?.pkg?.value != "com.google.android.apps.tv.launcherx") return false
        val claimants = snapshot.home.claimants
        val expected = setOf(
            "com.google.android.apps.tv.launcherx",
            "com.android.google.tungsten.setupwraith",
            "com.tcl.factory.view",
            "com.android.tv.settings",
        )
        return claimants.map { it.component.pkg.value }.toSet() == expected &&
            claimants.any { it.component.pkg.value == "com.android.google.tungsten.setupwraith" &&
                it.component.cls.endsWith(".RecoveryActivity") }""",
    """        // Match device identity and the two essential HOME claimants, not the complete
        // claimant set: Android/vendor updates can add harmless fallback claimants.
        if (facts.sdk != 34 ||
            !facts.device.equals("G13", true) ||
            !(facts.brand.equals("TCL", true) || facts.manufacturer.equals("TCL", true)) ||
            !facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true) ||
            wizardWifi == WizardWifi.NOT_OWNER ||
            profile?.stockLaunchers?.none { it.pkg.value == "com.google.android.apps.tv.launcherx" } != false ||
            snapshot.home.resolved?.pkg?.value != "com.google.android.apps.tv.launcherx") return false
        val claimants = snapshot.home.claimants
        return claimants.any { it.component.pkg.value == "com.google.android.apps.tv.launcherx" } &&
            claimants.any { it.component.pkg.value == "com.android.google.tungsten.setupwraith" &&
                it.component.cls.endsWith(".RecoveryActivity") }""",
)

planner_api = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "Planner.kt"
replace_once(
    planner_api,
    """    val curtain: Boolean = true,   // RFC-CURTAIN-1: show the progress on the TV
    val wizardWifi: WizardWifi = WizardWifi.UNKNOWN,   // RFC-LAUNCHER-1 (D3): may the takeover switch the setup wizard off
    val homeHelper: Boolean = false,   // RFC-HELPER-1: the Home button helper instead of the home screen switch
    val inputKeyService: Boolean = false)""",
    """    val curtain: Boolean = true,   // RFC-CURTAIN-1: show the progress on the TV
    val wizardWifi: WizardWifi = WizardWifi.UNKNOWN,   // RFC-LAUNCHER-1 (D3): may the takeover switch the setup wizard off
    val homeHelper: Boolean = false,
    val betaHomeTrial: Boolean = false,
    val inputKeyService: Boolean = false)""",
)

planner = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "DefaultPlanner.kt"
replace_once(
    planner,
    "            if (choices.takeover) takeover(req.launcher, profile, stockLaunchers, launcherSteps, choices.wizardWifi)",
    "            if (choices.takeover) takeover(req.launcher, profile, stockLaunchers, launcherSteps, choices.wizardWifi, choices.betaHomeTrial)",
)
replace_once(
    planner,
    "        fun takeover(artifact: LauncherArtifact, profile: Profile?, stockLaunchers: List<Component>, launcherInstalledByPlan: Boolean, wizardWifi: WizardWifi) {",
    "        fun takeover(artifact: LauncherArtifact, profile: Profile?, stockLaunchers: List<Component>, launcherInstalledByPlan: Boolean, wizardWifi: WizardWifi, betaHomeTrial: Boolean = false) {",
)
replace_once(
    planner,
    """            HomeSwitchRisk.of(snapshot.facts, profile, snapshot, wizardWifi, journals = journals, patchWallGoesOff = patchWallGoesOffInPlan)?.let { refuse(it.reason); return }""",
    """            val tclNormalHome = HomeSwitchRisk.isTclG13WizardHomeTrial(snapshot.facts, profile, snapshot, wizardWifi)
            if (!betaHomeTrial && !tclNormalHome) {
                HomeSwitchRisk.of(snapshot.facts, profile, snapshot, wizardWifi, journals = journals, patchWallGoesOff = patchWallGoesOffInPlan)?.let { refuse(it.reason); return }
            }""",
)
replace_once(
    planner,
    """            if (StockHome.unknownAboveOurs(snapshot, stockLaunchers)) { refuse(REASON_UNKNOWN_HOME_ABOVE); return }""",
    """            if (!betaHomeTrial && !tclNormalHome && StockHome.unknownAboveOurs(snapshot, stockLaunchers)) { refuse(REASON_UNKNOWN_HOME_ABOVE); return }""",
)
replace_once(
    planner,
    """            val wizard = profile?.setupWraith?.takeIf {
                Denylist.isWizardAllowed(it, profile) && installed(it) && mayGoOff(it) && wizardWifi == WizardWifi.NOT_OWNER
            }""",
    """            // Beta HOME trial never disables the setup wizard, even when the TV says it does
            // not own Wi-Fi. This isolates the experiment to HOME preference assignment.
            val wizard = if (betaHomeTrial || tclNormalHome) null else profile?.setupWraith?.takeIf {
                Denylist.isWizardAllowed(it, profile) && installed(it) && mayGoOff(it) && wizardWifi == WizardWifi.NOT_OWNER
            }""",
)
replace_once(
    planner,
    """            val keepStockEnabled = HomeSwitchRisk.isTclG13WizardHomeTrial(snapshot.facts, profile, snapshot, wizardWifi) ||
                (profile != null && Quirk.STOCK_LAUNCHER_KEEP_ENABLED in profile.quirks) ||
                !mayGoOff(stock.pkg) || deferYandexDisable""",
    """            val keepStockEnabled = betaHomeTrial || HomeSwitchRisk.isTclG13WizardHomeTrial(snapshot.facts, profile, snapshot, wizardWifi) ||
                (profile != null && Quirk.STOCK_LAUNCHER_KEEP_ENABLED in profile.quirks) ||
                !mayGoOff(stock.pkg) || deferYandexDisable""",
)
replace_once(
    planner,
    """            val factoryHomes = claimants.map { it.pkg }.distinct().filter {
                it in HomePlaceholder.FACTORY_HOMES_OFF && it != stock.pkg && !isOff(it) && !planned(Op.Disable(it)) && mayGoOff(it)
            }""",
    """            val factoryHomes = if (betaHomeTrial || tclNormalHome) emptyList() else claimants.map { it.pkg }.distinct().filter {
                it in HomePlaceholder.FACTORY_HOMES_OFF && it != stock.pkg && !isOff(it) && !planned(Op.Disable(it)) && mayGoOff(it)
            }""",
)

flows = upstream / "core" / "flows" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "Flows.kt"
replace_once(
    flows,
    "    data object MakeItClean : SetupIntent; data class CredentialPassed(val pass: GatePass) : SetupIntent;",
    "    data object MakeItClean : SetupIntent; data object BetaTry : SetupIntent; data class CredentialPassed(val pass: GatePass) : SetupIntent;",
)

setup = upstream / "core" / "flows" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "SetupMachine.kt"
replace_once(
    setup,
    "    private suspend fun replan(record: Tv, fresh: Boolean = false) {",
    "    private suspend fun replan(record: Tv, fresh: Boolean = false, betaHomeTrial: Boolean = false) {",
)
replace_once(
    setup,
    "        val possible = block == HomeBlock.NONE && !helper",
    "        val standardPossible = block == HomeBlock.NONE && !helper",
)
replace_once(
    setup,
    """        val choices = Choices(
            kept = draft.kept, extraOff = draft.extraOff, dock = dock,""",
    """        val betaStockLaunchers = when (val r = resolution) {
            is ProfileResolution.Exact -> r.profile.stockLaunchers
            is ProfileResolution.BrandSureSet -> r.stockLaunchers
            is ProfileResolution.None -> r.stockLaunchers
            null -> emptyList()
        }
        // Only risk/unknown-HOME blockers are eligible. A known stock HOME must exist for rollback.
        val betaBlockAllowed = block in setOf(
            HomeBlock.UNKNOWN_HOME, HomeBlock.WIZARD_WIFI, HomeBlock.WIZARD_WIFI_UNKNOWN,
            HomeBlock.WIZARD_STAYS_ON, HomeBlock.OTHER_HOME,
        )
        val betaFacts = deviceFacts
        // Normal HOME setup for the verified TCL G13 family; the opt-in beta is separate.
        val tclG13NormalHome = !cleanOnly && !helper && betaBlockAllowed && betaFacts != null &&
            betaFacts.sdk == 34 && betaFacts.device.equals("G13", true) &&
            (betaFacts.brand.equals("TCL", true) || betaFacts.manufacturer.equals("TCL", true)) &&
            betaFacts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true) &&
            betaStockLaunchers.any { it.pkg.value == "com.google.android.apps.tv.launcherx" } &&
            snap.home.resolved?.pkg?.value == "com.google.android.apps.tv.launcherx" &&
            !betaFacts.installRefusal && !FireOs.isFireOs(betaFacts, snap) &&
            profile()?.platform != Platform.TCL_CN && !TclChina.applies(betaFacts, profile()) &&
            StockHome.of(snap, betaStockLaunchers) != null
        val betaEligible = betaHomeTrial && !cleanOnly && !helper && betaBlockAllowed && betaFacts != null &&
            !betaFacts.installRefusal && betaFacts.sdk >= DefaultPlanner.TV_MIN_SDK &&
            !FireOs.isFireOs(betaFacts, snap) &&
            profile()?.platform != Platform.TCL_CN && !TclChina.applies(betaFacts, profile()) &&
            StockHome.of(snap, betaStockLaunchers) != null
        val possible = standardPossible || betaEligible || tclG13NormalHome
        if (betaHomeTrial) deps.log.line("setup: beta HOME trial eligibility " + if (betaEligible) "yes" else "no")
        val choices = Choices(
            kept = draft.kept, extraOff = draft.extraOff, dock = dock,""",
)
replace_once(
    setup,
    "            wizardWifi = wifi,\n        )",
    "            wizardWifi = wifi,\n            betaHomeTrial = betaEligible,\n        )",
)

replace_once(
    setup,
    """            SetupIntent.MakeItClean -> if (after is SetupState.Found && !mutableExtras.value.starting) {
                mutableExtras.update { it.copy(starting = true) }
                scope.launch {
                    // A Keep, dock or theme change just before the tap replans in the background; the
                    // run must be the plan with that change, never the one before it.
                    draftJob?.join()
                    makeItClean((state.value as? SetupState.Found)?.plan ?: after.plan, null)
                }
            }""",
    """            SetupIntent.MakeItClean -> if (after is SetupState.Found && !mutableExtras.value.starting) {
                mutableExtras.update { it.copy(starting = true) }
                scope.launch {
                    // A Keep, dock or theme change just before the tap replans in the background; the
                    // run must be the plan with that change, never the one before it.
                    draftJob?.join()
                    makeItClean((state.value as? SetupState.Found)?.plan ?: after.plan, null)
                }
            }
            SetupIntent.BetaTry -> if (after is SetupState.Found && !mutableExtras.value.starting) {
                mutableExtras.update { it.copy(starting = true) }
                deps.log.line("setup: beta HOME trial requested")
                scope.launch {
                    draftJob?.join()
                    val record = tv
                    if (record == null) {
                        mutableExtras.update { it.copy(starting = false) }
                        return@launch
                    }
                    replan(record, fresh = true, betaHomeTrial = true)
                    val trial = state.value as? SetupState.Found
                    if (trial != null && trial.tvId == record.id && trial.plan.summary.homeScreenPossible) {
                        deps.log.line("setup: beta HOME trial plan ready")
                        makeItClean(trial.plan, null)
                    } else {
                        deps.log.line("setup: beta HOME trial unavailable; known stock HOME not verified")
                        mutableExtras.update { it.copy(starting = false) }
                    }
                }
            }""",
)
replace_once(
    setup,
    """        val tclG13HomeTrial = !ours && HomeSwitchRisk.isTclG13WizardHomeTrial(f, p, snap, wifi)
        val stockUnknown = !ours && !leranHomeTrial && !tclG13HomeTrial &&""",
    """        val tclG13HomeTrial = !ours && HomeSwitchRisk.isTclG13WizardHomeTrial(f, p, snap, wifi)
        if (f.device.equals("G13", true)) deps.log.line("setup: TCL G13 guarded HOME match " + if (tclG13HomeTrial) "yes" else "no")
        val stockUnknown = !ours && !leranHomeTrial && !tclG13HomeTrial &&""",
)

screens = upstream / "feature" / "setup" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "feature" / "setup" / "SetupScreens.kt"
replace_once(
    screens,
    """                }
            }
        },
    ) {
        Overline(stringResource(R.string.found_overline), Modifier.padding(top = 8.dp))""",
    """                }
                if (kept != null && !extras.starting) {
                    TertiaryButton(stringResource(R.string.found_beta_home_trial), { actions.intent(SetupIntent.BetaTry) })
                }
            }
        },
    ) {
        Overline(stringResource(R.string.found_overline), Modifier.padding(top = 8.dp))""",
)
strings = upstream / "feature" / "setup" / "src" / "main" / "res" / "values" / "strings.xml"
replace_once(
    strings,
    "</resources>",
    """    <string name="found_beta_home_trial">Бета-проба: установить лаунчер и переключить HOME</string>
</resources>""",
)

print("0.9.206 guarded TCL G13 + opt-in beta HOME trial patches applied.")

# 0.9.235: include the reported C755 / G08 firmware in the same guarded HOME
# path. Do not treat all TCL devices as equivalent. Preserve stock HOME and wizard.
risk = upstream / "core/planner/src/main/kotlin/tv/cleanyour/core/planner/HomeSwitchRisk.kt"
replace_once(
    risk,
    '''        if (facts.sdk != 34 ||
            !facts.device.equals("G13", true) ||
            !(facts.brand.equals("TCL", true) || facts.manufacturer.equals("TCL", true)) ||
            !facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true) ||''',
    '''        val knownTclBuild =
            (facts.device.equals("G13", true) && facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true)) ||
            (facts.device.equals("G08", true) && facts.fingerprint.startsWith("TCL/G08_4K_GB/G08:14/UTT2.250416.001/", true))
        if (facts.sdk != 34 || !knownTclBuild ||
            !(facts.brand.equals("TCL", true) || facts.manufacturer.equals("TCL", true)) ||''',
)
# The G08 profile may have a different stock HOME activity; keep the existing
# Google HOME and SetupWraith checks in isTclG13WizardHomeTrial.
replace_once(
    setup,
    '''        val tclG13NormalHome = !cleanOnly && !helper && betaBlockAllowed && betaFacts != null &&
            betaFacts.sdk == 34 && betaFacts.device.equals("G13", true) &&
            (betaFacts.brand.equals("TCL", true) || betaFacts.manufacturer.equals("TCL", true)) &&
            betaFacts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true) &&''',
    '''        val tclG13NormalHome = !cleanOnly && !helper && betaBlockAllowed && betaFacts != null &&
            betaFacts.sdk == 34 &&
            ((betaFacts.device.equals("G13", true) && betaFacts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true)) ||
             (betaFacts.device.equals("G08", true) && betaFacts.fingerprint.startsWith("TCL/G08_4K_GB/G08:14/UTT2.250416.001/", true))) &&
            (betaFacts.brand.equals("TCL", true) || betaFacts.manufacturer.equals("TCL", true)) &&''',
)
print("TCL C755 G08 reported firmware added to guarded HOME eligibility.")

# The observed SetupWraith package is com.google.android.tungsten, not com.android.google.
# Correct the generated runtime guard only (do not change earlier patch anchors).
replace_once(
    risk,
    'claimants.any { it.component.pkg.value == "com.android.google.tungsten.setupwraith" &&',
    'claimants.any { it.component.pkg.value == "com.google.android.tungsten.setupwraith" &&',
)


# 0.9.236: SetupWraith can make Android's resolved HOME field temporarily ambiguous
# while still appearing as a HOME claimant. Do not mistake that ambiguity for a
# missing/unknown stock launcher on the exact, owner-verified TCL G08/G13 builds.
# Require both known HOME claimants instead; the planner still keeps stock HOME and
# SetupWraith enabled and uses the ordinary SetHome/VerifyHome/rollback section.
replace_once(
    risk,
    '''            profile?.stockLaunchers?.none { it.pkg.value == "com.google.android.apps.tv.launcherx" } != false ||
            snapshot.home.resolved?.pkg?.value != "com.google.android.apps.tv.launcherx") return false''',
    '''            profile?.stockLaunchers?.none { it.pkg.value == "com.google.android.apps.tv.launcherx" } != false) return false''',
)
replace_once(
    risk,
    '''        return claimants.any { it.component.pkg.value == "com.google.android.apps.tv.launcherx" } &&
            claimants.any { it.component.pkg.value == "com.google.android.tungsten.setupwraith" &&
                it.component.cls.endsWith(".RecoveryActivity") }''',
    '''        // Android may leave home.resolved unset or stale while SetupWraith is the
        // competing claimant. The claimant list is the reliable evidence in this exact case.
        return claimants.any { it.component.pkg.value == "com.google.android.apps.tv.launcherx" } &&
            claimants.any { it.component.pkg.value == "com.google.android.tungsten.setupwraith" &&
                it.component.cls.endsWith(".RecoveryActivity") }''',
)
replace_once(
    setup,
    '''            snap.home.resolved?.pkg?.value == "com.google.android.apps.tv.launcherx" &&
            !betaFacts.installRefusal && !FireOs.isFireOs(betaFacts, snap) &&
            profile()?.platform != Platform.TCL_CN && !TclChina.applies(betaFacts, profile()) &&
            StockHome.of(snap, betaStockLaunchers) != null''',
    '''            snap.home.claimants.any { it.component.pkg.value == "com.google.android.apps.tv.launcherx" } &&
            snap.home.claimants.any { it.component.pkg.value == "com.google.android.tungsten.setupwraith" &&
                it.component.cls.endsWith(".RecoveryActivity") } &&
            !betaFacts.installRefusal && !FireOs.isFireOs(betaFacts, snap) &&
            profile()?.platform != Platform.TCL_CN && !TclChina.applies(betaFacts, profile())''',
)
print("TCL G08/G13 SetupWraith HOME detection now uses verified HOME claimants, not the ambiguous resolved-HOME field.")


# 0.9.237: on the exact verified TCL G08/G13 Android 14 builds, remove the
# Wi-Fi-owner deferral from the ordinary HOME takeover. Keep the existing guarded
# HOME sequence and rollback; after the normal HOME operation, the planner can
# disable the stock launcher and SetupWraith as it does on other supported TVs.
# This is not a beta path and does not ask the user to reconnect Wi-Fi.
planner = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "DefaultPlanner.kt"
replace_once(
    planner,
    """            // Beta HOME trial never disables the setup wizard, even when the TV says it does
            // not own Wi-Fi. This isolates the experiment to HOME preference assignment.
            val wizard = if (betaHomeTrial || tclNormalHome) null else profile?.setupWraith?.takeIf {
                Denylist.isWizardAllowed(it, profile) && installed(it) && mayGoOff(it) && wizardWifi == WizardWifi.NOT_OWNER
            }""",
    """            // On the exact verified TCL G08/G13 builds, SetupWraith's Wi-Fi-owner
            // flag is a false blocker for the ordinary guarded HOME takeover. It is
            // disabled only as part of this normal HOME section, never as a separate step.
            val wizard = profile?.setupWraith?.takeIf {
                Denylist.isWizardAllowed(it, profile) && installed(it) && mayGoOff(it) &&
                    (wizardWifi == WizardWifi.NOT_OWNER || tclNormalHome)
            }""",
)
replace_once(
    planner,
    """            val keepStockEnabled = betaHomeTrial || HomeSwitchRisk.isTclG13WizardHomeTrial(snapshot.facts, profile, snapshot, wizardWifi) ||
                (profile != null && Quirk.STOCK_LAUNCHER_KEEP_ENABLED in profile.quirks) ||
                !mayGoOff(stock.pkg) || deferYandexDisable""",
    """            val keepStockEnabled = betaHomeTrial ||
                (profile != null && Quirk.STOCK_LAUNCHER_KEEP_ENABLED in profile.quirks) ||
                !mayGoOff(stock.pkg) || deferYandexDisable""",
)
replace_once(
    planner,
    """            val factoryHomes = if (betaHomeTrial || tclNormalHome) emptyList() else claimants.map { it.pkg }.distinct().filter {
                it in HomePlaceholder.FACTORY_HOMES_OFF && it != stock.pkg && !isOff(it) && !planned(Op.Disable(it)) && mayGoOff(it)
            }""",
    """            val factoryHomes = if (betaHomeTrial) emptyList() else claimants.map { it.pkg }.distinct().filter {
                it in HomePlaceholder.FACTORY_HOMES_OFF && it != stock.pkg && !isOff(it) && !planned(Op.Disable(it)) && mayGoOff(it)
            }""",
)
print("TCL G08/G13 now use the ordinary guarded HOME cleanup path, including stock launcher and SetupWraith disablement without Wi-Fi reconnection.")


# 0.9.238: for the verified TCL normal path, assign and verify HOME first.
# Only then switch off the old HOME, factory HOME claimants and SetupWraith, followed
# by a second verification. The existing guarded section covers all these operations
# and restores the original components/HOME automatically if the takeover fails.
replace_once(
    planner,
    """            for (pkg in factoryHomes) disable(pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off ${name(pkg)}, which also answers the Home button")
            if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
            if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
            // WP4 (B5): the prior is the home screen the TV goes back to; never the chooser or a placeholder.""",
    """            if (!tclNormalHome) {
                for (pkg in factoryHomes) disable(pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off ${name(pkg)}, which also answers the Home button")
                if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
            }
            // WP4 (B5): the prior is the home screen the TV goes back to; never the chooser or a placeholder.""",
)
replace_once(
    planner,
    """            val to = if (deferYandexDisable && !isOff(stock.pkg)) {
                disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off Yandex Home after checking the new home screen")
                step(Op.VerifyHome(launcher), null, GROUP_HOME, "Checking the new home screen after switching off Yandex", FailurePolicy.STOP_AND_ROLLBACK)
            } else verifiedBeforeYandexDisable""",
    """            val to = if (tclNormalHome) {
                // TCL: the new HOME must be confirmed before disabling the old launcher or SetupWraith.
                for (pkg in factoryHomes) disable(pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off ${name(pkg)}, which also answers the Home button")
                if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
                step(Op.VerifyHome(launcher), null, GROUP_HOME, "Checking the new home screen after switching off the TV's own launcher and setup wizard", FailurePolicy.STOP_AND_ROLLBACK)
            } else if (deferYandexDisable && !isOff(stock.pkg)) {
                disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off Yandex Home after checking the new home screen")
                step(Op.VerifyHome(launcher), null, GROUP_HOME, "Checking the new home screen after switching off Yandex", FailurePolicy.STOP_AND_ROLLBACK)
            } else verifiedBeforeYandexDisable""",
)
print("TCL normal HOME takeover now verifies our HOME before disabling stock HOME/SetupWraith, then verifies again under the same rollback guard.")


# 0.9.239: align regression fixtures with the verified TCL G13 normal HOME path.
replace_once(
    tests,
    """            val setup = h.planner.requests.filterIsInstance<PlanRequest.Setup>().last()
            assertEquals(c.block, m.extras.value.homeBlock, c.name)""",
    """            val setup = h.planner.requests.filterIsInstance<PlanRequest.Setup>().last()
            val tclG13Trial = c.profile == "tcl-43s5k" && c.facts.device.equals("G13", true) &&
                c.facts.sdk == 34 && c.facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys", true) &&
                c.block in setOf(HomeBlock.WIZARD_WIFI, HomeBlock.WIZARD_WIFI_UNKNOWN)
            assertEquals(if (tclG13Trial) HomeBlock.NONE else c.block, m.extras.value.homeBlock, c.name)""",
)

replace_once(
    tests,
    """            assertEquals(c.block == HomeBlock.NONE, setup.choices.takeover, c.name)
            assertEquals(c.block == HomeBlock.NONE, setup.choices.installLauncher, c.name)""",
    """            assertEquals(c.block == HomeBlock.NONE || tclG13Trial, setup.choices.takeover, c.name)
            assertEquals(c.block == HomeBlock.NONE || tclG13Trial, setup.choices.installLauncher, c.name)""",
)

# Keep the Home Helper negative test explicitly on a profile outside the support list.
# Xiaomi profiles may themselves be supported, so use a no exact profile match.
helper_tests = upstream / "core" / "flows" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "HomeHelperFlowsTest.kt"
replace_once(
    helper_tests,
    '''    @Test fun setupDoesNotOfferTheHelperForAnUnsupportedProfile() = runTest(timeout = 30.seconds) {
        val h = Harness()
        h.sessions.allowPromptFor[HOST] = "AB:CD:7F:2A"''',
    '''    @Test fun setupDoesNotOfferTheHelperForAnUnsupportedProfile() = runTest(timeout = 30.seconds) {
        val h = Harness()
        h.profiles.resolver = { _, _ -> ProfileResolution.None(listOf(Samples.stockLauncher)) }
        h.sessions.allowPromptFor[HOST] = "AB:CD:7F:2A"''',
)
print("0.9.241 regression fixtures restrict TCL G13 to the reported AU10 firmware and force no exact profile for Home Helper.")

# 0.9.242: correct the stale SetupWraith package in the exact TCL G13 claimant set.
# Do not use replace_once here: the new package already occurs in the claimant
# predicate above, so its global idempotence check would skip this separate set entry.
risk_source = risk.read_text(encoding="utf-8")
old_expected = '            "com.android.google.tungsten.setupwraith",'
new_expected = '            "com.google.android.tungsten.setupwraith",'
if old_expected in risk_source:
    risk_source = risk_source.replace(old_expected, new_expected, 1)
elif new_expected not in risk_source:
    raise SystemExit("TCL G13 expected SetupWraith claimant entry is missing")
risk.write_text(risk_source, encoding="utf-8")
print("TCL G13 expected HOME claimant set verified with the observed SetupWraith package.")
