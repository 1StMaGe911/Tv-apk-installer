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
                    facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/", ignoreCase = true) &&
                    profile()?.let { p ->
                        p.id == "tcl-43s5k" &&
                            p.stockLaunchers.any { it.pkg.value == "com.google.android.apps.tv.launcherx" } &&
                            p.setupWraith?.value == "com.google.android.tungsten.setupwraith"
                    } == true
            } == true""",
)
replace_once(
    setup,
    "            installLauncher = !cleanOnly && (possible || helper || installOnlyForHaier),",
    "            installLauncher = !cleanOnly && (possible || helper || installOnlyForHaier || installOnlyForTclG13),",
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
    """            assertEquals(c.block == HomeBlock.NONE, setup.choices.installLauncher, c.name)""",
    """            assertEquals(c.block == HomeBlock.NONE ||
                (c.profile == "tcl-43s5k" && c.facts.device.equals("G13", true) &&
                    c.facts.sdk == 34 && c.facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/", true) &&
                    c.block in setOf(HomeBlock.WIZARD_WIFI, HomeBlock.WIZARD_WIFI_UNKNOWN)),
                setup.choices.installLauncher, c.name)""",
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
                    facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/", true)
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
            !facts.fingerprint.startsWith("TCL/G13_2K_GB/G13:14/", true) ||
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
                fingerprint = "TCL/G13_2K_GB/G13:14/UKN2.241110.001/AU10:user/release-keys"
            )
            add(Case("TCL G13 Android 14 guarded HOME trial", "tcl-43s5k", tclG13, owns, HomeBlock.NONE))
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
