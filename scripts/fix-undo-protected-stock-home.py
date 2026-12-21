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
                            // A profile's never-disable rule can refuse DefaultState even though
                            // this very app disabled the original stock HOME. Restore that HOME
                            // explicitly with Enable; it is safer than leaving the TV without it.
                            val restoreStockHome = originalHome?.pkg == t.pkg &&
                                candidate is Op.DefaultState && isOff(t.pkg) &&
                                t.pkg in managedProfile?.neverDisable.orEmpty()
                            protectedInverse(t.pkg, if (restoreStockHome) Op.Enable(t.pkg) else candidate)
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

print("Undo restores a profile-protected stock HOME with Enable; regression test added.")
