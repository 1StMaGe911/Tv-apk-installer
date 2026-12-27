#!/usr/bin/env python3
"""Use the owner-tested SetupWraith-before-LauncherX order on the exact Haier EE profile."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = ROOT / "vendor" / "cleanyourtv-app"
PROFILE_ID = "aqua-matrixtv-ee-50"


def replace_once(path: Path, old: str, new: str) -> None:
    source = path.read_text(encoding="utf-8")
    if new in source:
        return
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one anchor in {path}; found {count}")
    path.write_text(source.replace(old, new, 1), encoding="utf-8")


planner = UPSTREAM / "core/planner/src/main/kotlin/tv/cleanyour/core/planner/DefaultPlanner.kt"
replace_once(
    planner,
    """                if (profile?.id == "${PROFILE_ID}") {
                    // MatrixTV EE's tested sequence: remove RecoveryActivity while LauncherX
                    // still owns HOME, then disable LauncherX before assigning our HOME.
                    if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
                    if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                } else {
                    if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                    if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
                }""",
    f"""            if (profile?.id == "{PROFILE_ID}") {{
                // MatrixTV EE's tested sequence: remove RecoveryActivity while LauncherX
                // still owns HOME, then disable LauncherX and assign our HOME.
                if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
                if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
            }} else {{
                if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
            }}"""
)

tests = UPSTREAM / "core/planner/src/test/kotlin/tv/cleanyour/core/planner/PlannerTest.kt"
replace_once(
    tests,
    """    @Test fun idempotentReplan() {""",
    f"""    @Test fun haierMatrixTvEeDisablesSetupWraithBeforeStockHome() {{
        val eeProfile = profile(
            quirks = setOf(Quirk.HOME_TAKEOVER_SETUPWRAITH, Quirk.EXTRA_HOME_CLAIMERS),
            setupWraith = wizard,
        ).copy(id = "{PROFILE_ID}")
        val extraClaimants = listOf(
            stock,
            Component(wizard, ".RecoveryActivity"),
            Component(PackageName("com.telink.lt"), ".BtOtaUpdate"),
            Component(PackageName("ru.haier.evo"), ".mainScreen.TvMainActivity"),
        )
        val snap = snapshot(
            home = stock,
            claimants = extraClaimants,
            extra = mapOf(wizard to PackageState(EnabledState.ENABLED, true, 1, null, false, false, null, false)),
        )
        val p = plan(setup(profile = eeProfile), snapshot = snap)
        val section = p.sections.single()
        val sectionOps = p.steps.subList(section.from, section.to + 1).map {{ it.op }}
        val wizardIndex = sectionOps.indexOf(Op.Disable(wizard))
        val stockIndex = sectionOps.indexOf(Op.Disable(stock.pkg))
        val setHomeIndex = sectionOps.indexOfFirst {{ it is Op.SetHome }}
        assertTrue(wizardIndex >= 0 && stockIndex >= 0 && setHomeIndex >= 0, sectionOps.toString())
        assertTrue(wizardIndex < stockIndex, "SetupWraith must be disabled while LauncherX still owns HOME: $sectionOps")
        assertTrue(stockIndex < setHomeIndex, "HOME is assigned only after both claimants are disabled: $sectionOps")

        // Other profiles retain the upstream operation order.
        val ordinary = plan(setup(profile = eeProfile.copy(id = "ordinary-profile")), snapshot = snap)
        val ordinarySection = ordinary.sections.single()
        val ordinaryOps = ordinary.steps.subList(ordinarySection.from, ordinarySection.to + 1).map {{ it.op }}
        assertTrue(ordinaryOps.indexOf(Op.Disable(stock.pkg)) < ordinaryOps.indexOf(Op.Disable(wizard)))
    }}

    @Test fun idempotentReplan() {{"""
)
print("Applied exact Haier EE HOME order and added a planner regression test.")
