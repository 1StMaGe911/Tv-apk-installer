#!/usr/bin/env python3
"""Restore a profile-protected stock launcher during Undo Everything.

A profile may forbid DefaultState for the stock HOME package. That rule must
not prevent Undo from turning the original HOME package back on after this app
disabled it: Enable is the safe, explicit restoration operation.
"""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"
planner = upstream / "core/planner/src/main/kotlin/tv/cleanyour/core/planner/DefaultPlanner.kt"
test = upstream / "core/planner/src/test/kotlin/tv/cleanyour/core/planner/UndoSafetyTest.kt"

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new in data:
        return
    count = data.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one occurrence in {path}: found {count}")
    path.write_text(data.replace(old, new), encoding="utf-8")

replace_once(
    planner,
    """                        val inverse = renderer.inverse(c.op, prior)?.let { protectedInverse(t.pkg, it) } ?: continue
                        // Restoring the package that will receive HOME is a prerequisite, not a
                        // best-effort cleanup. Continuing after a failed Enable/DefaultState would
                        // only produce the misleading later error "Failed to set default home".
                        val restorePolicy = if (originalHome?.pkg == t.pkg) FailurePolicy.STOP_AND_ROLLBACK else FailurePolicy.CONTINUE""",
    """                        val inverse = renderer.inverse(c.op, prior)?.let { candidate ->
                            // Restore a HOME package and a setup wizard explicitly with Enable.
                            // DefaultState may leave a disabled wizard unavailable on some TVs.
                            val restoreStockHome = originalHome?.pkg == t.pkg &&
                                candidate is Op.DefaultState && isOff(t.pkg) &&
                                t.pkg in managedProfile?.neverDisable.orEmpty()
                            val restoreSetupWizard = t.pkg.value in Denylist.setupWizards && isOff(t.pkg)
                            protectedInverse(t.pkg, if (restoreStockHome || restoreSetupWizard) Op.Enable(t.pkg) else candidate)
                        } ?: continue
                        // Restoring the package that will receive HOME is a prerequisite, not a
                        // best-effort cleanup. Continuing after a failed Enable would only produce
                        // the misleading later error "Failed to set default home".
                        val restorePolicy = if (originalHome?.pkg == t.pkg) FailurePolicy.STOP_AND_ROLLBACK else FailurePolicy.CONTINUE"""
)

new_test = """
    // A profile may protect the original stock HOME from DefaultState. Undo must still
    // restore it explicitly with Enable after this app disabled it, before assigning HOME.
    @Test fun undoEnablesProfileProtectedOriginalHome() {
        val profile = PlannerFixtures.profile(neverDisable = setOf(stock.pkg))
        val source = object : ProfileSource {
            override suspend fun all() = listOf(profile)
            override suspend fun resolve(facts: DeviceFacts) = ProfileResolution.Exact(profile)
        }
        val planner = PlannerFixtures.planner(profiles = source)
        val changes = listOf(
            change(0, Op.Disable(stock.pkg), Prior(packageState = EnabledState.DEFAULT)),
            change(1, Op.SetHome(launcher), Prior(home = stock)),
        )
        val ours = snapshot(
            disabled = setOf(stock.pkg.value),
            home = launcher,
            claimants = listOf(launcher),
            extra = mapOf(installedLauncher()),
        )
        val plan = undo(ours, changes, planner)
        val ops = plan.steps.map { it.op }
        assertTrue(Op.Enable(stock.pkg) in ops, "protected stock HOME must be enabled: $ops")
        assertTrue(ops.none { it == Op.DefaultState(stock.pkg) }, "must not request protected DefaultState: $ops")
        val restore = plan.steps.first { it.op == Op.Enable(stock.pkg) }
        assertEquals(FailurePolicy.STOP_AND_ROLLBACK, restore.onFailure)
        assertTrue(Op.SetHome(stock) in ops, "stock HOME is assigned only after it is enabled: $ops")
    }
"""
test_data = test.read_text(encoding="utf-8")
if "fun undoEnablesProfileProtectedOriginalHome()" not in test_data:
    if not test_data.endswith("}\n"):
        raise SystemExit("Unexpected end of UndoSafetyTest.kt")
    test.write_text(test_data[:-2] + new_test + "}\n", encoding="utf-8")


# Setup wizard restoration is an explicit Enable even when its recorded prior state
# was DEFAULT; it is a prerequisite and must stop Undo if it cannot be restored.
wizard_test = """
    @Test fun undoExplicitlyEnablesSetupWizardFromDefaultState() {
        val wizard = PackageName("com.google.android.tungsten.setupwraith")
        val changes = listOf(
            change(0, Op.Disable(stock.pkg), Prior(packageState = EnabledState.ENABLED)),
            change(1, Op.Disable(wizard), Prior(packageState = EnabledState.DEFAULT)),
            change(2, Op.SetHome(launcher), Prior(home = stock)),
        )
        val ours = snapshot(
            disabled = setOf(stock.pkg.value, wizard.value),
            home = launcher,
            claimants = listOf(launcher),
            extra = mapOf(
                installedLauncher(),
                wizard to PackageState(EnabledState.DISABLED_USER, true, 1, null, false, false, null, false),
            ),
        )
        val plan = undo(ours, changes)
        val steps = plan.steps
        val restore = steps.first { it.op == Op.Enable(wizard) }
        assertEquals(FailurePolicy.STOP_AND_ROLLBACK, restore.onFailure)
        assertTrue(steps.indexOf(restore) < steps.indexOfFirst { it.op == Op.SetHome(stock) },
            "setup wizard must be enabled before stock HOME is assigned: $steps")
        assertTrue(steps.none { it.op == Op.DefaultState(wizard) },
            "must explicitly enable the disabled setup wizard: $steps")
    }
"""
wizard_test_data = test.read_text(encoding="utf-8")
if "fun undoExplicitlyEnablesSetupWizardFromDefaultState()" not in wizard_test_data:
    if not wizard_test_data.endswith("}\n"):
        raise SystemExit("Unexpected end of UndoSafetyTest.kt")
    test.write_text(wizard_test_data[:-2] + wizard_test + "}\n", encoding="utf-8")


# A failed restoration of either the original HOME package or its setup wizard must
# stop Undo. CONTINUE let the plan proceed to SetHome while LauncherX/SetupWraith
# were still disabled, then allowed a second Undo to see an incomplete journal.
replace_once(
    planner,
    """                        val restorePolicy = if (originalHome?.pkg == t.pkg) FailurePolicy.STOP_AND_ROLLBACK else FailurePolicy.CONTINUE""",
    """                        val setupWizardsToRestore = (changes + journals).mapNotNull { record ->
                            (record.op as? Op.Disable)?.pkg?.takeIf { it.value in Denylist.setupWizards }
                        }.toSet()
                        val isRequiredForHome = originalHome?.pkg == t.pkg || t.pkg in setupWizardsToRestore
                        val restorePolicy = if (isRequiredForHome) FailurePolicy.STOP_AND_ROLLBACK else FailurePolicy.CONTINUE"""
)

# Restart the HOME that was restored, not our launcher. In remove mode our launcher
# may already be uninstalled; in keep mode force-stopping it leaves the stock HOME
# without the explicit restart that the undo progress claims to perform.
replace_once(
    planner,
    """            if (clearedLook) {
                step(Op.RestartHome(launcher), null, GROUP_UNDO, "Restarting the home screen", FailurePolicy.CONTINUE)
                restoreAccessibility(GROUP_UNDO)
            }""",
    """            if (clearedLook) {
                val homeToRestart = originalHome?.takeIf { it != launcher }
                    ?: snapshot.home.resolved?.takeIf { it != launcher }
                    ?: launcher
                step(Op.RestartHome(homeToRestart), null, GROUP_UNDO, "Restarting the home screen", FailurePolicy.CONTINUE)
                restoreAccessibility(GROUP_UNDO)
            }"""
)

# Regression: the stock HOME and SetupWraith are prerequisites. Both inverse package
# operations must be STOP_AND_ROLLBACK, before SetHome/VerifyHome/PressHome.
test_data = test.read_text(encoding="utf-8")
if "fun undoStopsWhenStockHomeOrWizardCannotBeRestored()" not in test_data:
    block = """
    @Test fun undoStopsWhenStockHomeOrWizardCannotBeRestored() {
        val wizard = PackageName("com.google.android.tungsten.setupwraith")
        val changes = listOf(
            change(0, Op.Disable(stock.pkg), Prior(packageState = EnabledState.ENABLED)),
            change(1, Op.Disable(wizard), Prior(packageState = EnabledState.ENABLED)),
            change(2, Op.SetHome(launcher), Prior(home = stock)),
        )
        val ours = snapshot(
            disabled = setOf(stock.pkg.value, wizard.value),
            home = launcher,
            claimants = listOf(launcher),
            extra = mapOf(installedLauncher(), wizard to PackageState(EnabledState.DISABLED_USER, true, 1, null, false, false, null, false)),
        )
        val plan = undo(ours, changes)
        val steps = plan.steps
        val stockEnable = steps.first { it.op == Op.Enable(stock.pkg) }
        val wizardEnable = steps.first { it.op == Op.Enable(wizard) }
        assertEquals(FailurePolicy.STOP_AND_ROLLBACK, stockEnable.onFailure)
        assertEquals(FailurePolicy.STOP_AND_ROLLBACK, wizardEnable.onFailure)
        val setHome = steps.indexOfFirst { it.op == Op.SetHome(stock) }
        assertTrue(setHome > steps.indexOf(stockEnable), "stock HOME must be enabled before SetHome: $steps")
        assertTrue(setHome > steps.indexOf(wizardEnable), "SetupWraith must be enabled before SetHome: $steps")
        assertEquals(Op.VerifyHome(stock), steps[setHome + 1].op)
    }
"""
    if not test_data.endswith("}\n"):
        raise SystemExit("Unexpected end of UndoSafetyTest.kt")
    test_data = test_data[:-2] + block + "}\n"
    test.write_text(test_data, encoding="utf-8")

# Regression: when the look is cleared, restart the original stock HOME, not
# Clean Your TV Home (which may already have been uninstalled).
tidy_test = upstream / "core/planner/src/test/kotlin/tv/cleanyour/core/planner/UndoTidyTest.kt"
tidy_data = tidy_test.read_text(encoding="utf-8")
if "fun undoRestartsTheRestoredStockHome()" not in tidy_data:
    block = """
    @Test fun undoRestartsTheRestoredStockHome() {
        val changes = setup()
        val p = plan(PlanRequest.UndoEverything(changes, removeLauncher = false), ours, changes)
        val restarts = ops(p).filterIsInstance<Op.RestartHome>()
        assertEquals(listOf(Op.RestartHome(stock)), restarts)
    }
"""
    if not tidy_data.endswith("}\n"):
        raise SystemExit("Unexpected end of UndoTidyTest.kt")
    tidy_data = tidy_data[:-2] + block + "}\n"
    tidy_test.write_text(tidy_data, encoding="utf-8")

print("Undo restores HOME prerequisites with STOP_AND_ROLLBACK and restarts the restored stock HOME; regression tests added.")


# Update the two existing expectations for the corrected stock HOME restart.
for filename, old, new in [
    ("PlannerTest.kt",
     'Op.RemoveFile(RemotePath(RemoteDir.OVERLAY, listOf("config.json"))), Op.RestartHome(launcher),',
     'Op.RemoveFile(RemotePath(RemoteDir.OVERLAY, listOf("config.json"))), Op.RestartHome(stock),'),
    ("SetupLookTest.kt",
     'assertEquals(listOf(Op.RemoveFile(OverlayTransport.CONFIG), Op.RestartHome(launcher)), undo.takeLast(2))',
     'assertEquals(listOf(Op.RemoveFile(OverlayTransport.CONFIG), Op.RestartHome(stock)), undo.takeLast(2))'),
]:
    replace_once(upstream / "core/planner/src/test/kotlin/tv/cleanyour/core/planner" / filename, old, new)


# A missing SetHome prior is not proof that the TV had no stock HOME. Older journals and
# interrupted handovers can contain a null prior while the fresh TV snapshot still has the
# exact profile and our Disable record identifies its stock launcher. Resolve that case using
# the same trusted evidence as the placeholder path; never fall back to generic launchers.
replace_once(
    planner,
    """        fun homeToRestore(recorded: Component?, records: List<ChangeRecord>): Component? {
            if (recorded == null || !StockHome.isPlaceholder(recorded)) return recorded
            val all = journals + records
            fun claims(pkg: PackageName) = snapshot.home.claimants.any { it.component.pkg == pkg }
            fun ourDisable(pkg: PackageName) = all.any { (it.op as? Op.Disable)?.pkg == pkg }
            return HomePlaceholder.stockFromRecords(records) ?: StockHome.of(snapshot, managedStockLaunchers)
                ?: managedProfile?.stockLaunchers.orEmpty().firstOrNull { installed(it.pkg) && (claims(it.pkg) || ourDisable(it.pkg)) }
        }""",
    """        fun homeToRestore(recorded: Component?, records: List<ChangeRecord>): Component? {
            // A real recorded component is authoritative. A null prior, like a legacy placeholder,
            // needs recovery from the watchdog, the fresh HOME snapshot, or this exact TV profile.
            if (recorded != null && !StockHome.isPlaceholder(recorded)) return recorded
            val all = journals + records
            fun claims(pkg: PackageName) = snapshot.home.claimants.any { it.component.pkg == pkg }
            fun ourDisable(pkg: PackageName) = all.any { (it.op as? Op.Disable)?.pkg == pkg }
            return (if (recorded != null) HomePlaceholder.stockFromRecords(records) else null)
                ?: StockHome.of(snapshot, managedStockLaunchers)
                ?: managedProfile?.stockLaunchers.orEmpty().firstOrNull { installed(it.pkg) && (claims(it.pkg) || ourDisable(it.pkg)) }
        }"""
)

# Regression: a null SetHome prior must still restore the exact profile stock launcher
# when the journal proves that this app disabled it. The stock package is enabled before HOME.
test = upstream / "core/planner/src/test/kotlin/tv/cleanyour/core/planner/UndoSafetyTest.kt"
test_data = test.read_text(encoding="utf-8")
if "fun aNullHomePriorFallsBackToTheExactProfileStockLauncher()" not in test_data:
    block = """
    @Test fun aNullHomePriorFallsBackToTheExactProfileStockLauncher() {
        val changes = listOf(
            change(0, Op.Disable(stock.pkg), Prior(packageState = EnabledState.ENABLED)),
            change(1, Op.SetHome(launcher), Prior(home = null)),
        )
        val ours = snapshot(
            disabled = setOf(stock.pkg.value),
            home = launcher,
            claimants = listOf(launcher),
            extra = mapOf(installedLauncher()),
        )
        val source = object : ProfileSource {
            override suspend fun all() = listOf(PlannerFixtures.profile())
            override suspend fun resolve(facts: DeviceFacts) = ProfileResolution.Exact(PlannerFixtures.profile())
        }
        val plan = undo(ours, changes, PlannerFixtures.planner(profiles = source))
        val ops = plan.steps.map { it.op }
        assertTrue(Op.Enable(stock.pkg) in ops, "the journal proves this app disabled the profile stock HOME: $ops")
        assertTrue(Op.SetHome(stock) in ops, "a null SetHome prior must recover the exact profile stock HOME: $ops")
        val enable = plan.steps.first { it.op == Op.Enable(stock.pkg) }
        assertEquals(FailurePolicy.STOP_AND_ROLLBACK, enable.onFailure)
        assertTrue(ops.indexOf(Op.Enable(stock.pkg)) < ops.indexOf(Op.SetHome(stock)),
            "stock HOME must be enabled before it receives HOME: $ops")
    }
"""
    if not test_data.endswith("}\n"):
        raise SystemExit("Unexpected end of UndoSafetyTest.kt")
    test.write_text(test_data[:-2] + block + "}\n", encoding="utf-8")
