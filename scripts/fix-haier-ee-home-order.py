#!/usr/bin/env python3
"""Use the owner-tested SetupWraith-before-LauncherX order on the exact Haier EE profile."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = ROOT / "vendor" / "cleanyourtv-app"
PROFILE_ID = "aqua-matrixtv-ee-50"


def replace_all_expected(path: Path, old: str, new: str, expected: int) -> None:
    source = path.read_text(encoding="utf-8")
    if new in source:
        return
    count = source.count(old)
    if count != expected:
        raise SystemExit(f"Expected exactly {expected} planner anchors in {path}; found {count}")
    path.write_text(source.replace(old, new), encoding="utf-8")


def replace_once(path: Path, old: str, new: str) -> None:
    replace_all_expected(path, old, new, 1)


planner = UPSTREAM / "core/planner/src/main/kotlin/tv/cleanyour/core/planner/DefaultPlanner.kt"
replace_all_expected(
    planner,
    """                if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)""",
    f"""                if (profile?.id == "{PROFILE_ID}") {{
                    // MatrixTV EE's tested sequence: remove RecoveryActivity while LauncherX
                    // still owns HOME, then disable LauncherX before assigning our HOME.
                    if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
                    if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                }} else {{
                    if (!keepStockEnabled) disable(stock.pkg, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, "Switching off the TV's own home screen")
                    if (wizard != null) disable(wizard, GROUP_HOME, FailurePolicy.STOP_AND_ROLLBACK, NARRATION_WIZARD)
                }}""",
    2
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


# Haier MatrixTV EE's Android 14 PackageManager does not reliably assign HOME
# when set-home-activity receives only a package name: it can leave ResolverActivity
# selected. The owner's successful terminal command used the full component.
renderer = UPSTREAM / "core/ops/src/main/kotlin/tv/cleanyour/core/ops/ShellRenderer.kt"
replace_once(
    renderer,
    """            // Android's PackageManager shell accepts a package name here and resolves its actual
            // HOME activity itself. This is also the least assumption-heavy form for vendor ROMs
            // whose launcher activity component may differ from the profile's reported class.
            // The planner enables the target in its own guarded step before assigning this role.
            val packageName = pkg(op.component.pkg)
            Rendered(op, lines(ShellLine("cmd package set-home-activity --user 0 $packageName")), null,""",
    """            // Pass the exact HOME component. Some Android 14 vendor builds leave ResolverActivity
            // selected when only a package name is supplied. The planner enables the target first.
            val component = comp(op.component)
            Rendered(op, lines(ShellLine("cmd package set-home-activity --user 0 $component")), null,""",
)

set_home_tests = UPSTREAM / "core/ops/src/test/kotlin/tv/cleanyour/core/ops/SetHomeRenderingTest.kt"
replace_once(
    set_home_tests,
    """    @Test fun assignsHomeRoleByPackageAfterPlannerEnablesTarget() {
        val op = Op.SetHome(Component(PackageName("ru.sberdevices.starlauncher"), ".ui.mainscreen.MainActivity"))
        assertEquals(
            "cmd package set-home-activity --user 0 ru.sberdevices.starlauncher",
            renderer.render(op).lines.single().text,
        )
    }""",
    """    @Test fun assignsHomeRoleByExactComponentAfterPlannerEnablesTarget() {
        val op = Op.SetHome(Component(PackageName("ru.sberdevices.starlauncher"), ".ui.mainscreen.MainActivity"))
        assertEquals(
            "cmd package set-home-activity --user 0 ru.sberdevices.starlauncher/.ui.mainscreen.MainActivity",
            renderer.render(op).lines.single().text,
        )
    }""",
)
replace_once(
    set_home_tests,
    """            "cmd package set-home-activity --user 0 com.vendor.home",
            renderer.render(op).lines.single().text,""",
    """            "cmd package set-home-activity --user 0 com.vendor.home/Home\\$Nested",
            renderer.render(op).lines.single().text,""",
)
print("SetHome now assigns the exact activity component and regression tests assert the full component.")

# Keep the Undo Everything golden aligned with the renderer. The package in this
# fixture can vary between upstream revisions, so patch only the final package/component
# token and preserve the fixture's original package name.
golden = UPSTREAM / "core/planner/src/test/resources/golden-plans/undo-everything-remove-launcher.txt"
golden_source = golden.read_text(encoding="utf-8")
golden_lines = golden_source.splitlines(keepends=True)
matching = [
    i for i, line in enumerate(golden_lines)
    if line.startswith("  cmd package set-home-activity --user 0 ")
]
if len(matching) == 1:
    i = matching[0]
    line = golden_lines[i]
    ending = "\\n" if line.endswith("\\n") else ""
    command = line[:-1] if ending else line
    package_or_component = command.rsplit(" ", 1)[-1]
    if "/" not in package_or_component:
        golden_lines[i] = command + "/.MainActivity" + ending
        golden.write_text("".join(golden_lines), encoding="utf-8")
elif len(matching) > 1:
    raise SystemExit(f"Expected at most one SetHome command in {golden}; found {len(matching)}")
else:
    raise SystemExit(f"Expected one SetHome command in {golden}; found none")

# The current upstream planner also removes its HOME watchdog marker on rollback.
# Keep this golden in sync, deriving the marker suffix from the existing home-ok path.
golden_source = golden.read_text(encoding="utf-8")
if "watchdog-" not in golden_source:
    marker_lines = [
        line for line in golden_source.splitlines()
        if line.startswith("      'rm' '-f' '/data/local/tmp/cleanyourtv/home-ok-")
    ]
    if len(marker_lines) != 1:
        raise SystemExit(f"Expected one HOME marker cleanup command in {golden}; found {len(marker_lines)}")
    marker = marker_lines[0].rsplit("home-ok-", 1)[1].split("'", 1)[0]
    golden.write_text(
        golden_source.rstrip("\\n")
        + "\\n      'rm' '-f' '/data/local/tmp/cleanyourtv/watchdog-" + marker + ".log'\\n",
        encoding="utf-8",
    )
