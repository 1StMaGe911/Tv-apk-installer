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
    """            installLauncher = possible || helper, takeover = possible, homeHelper = helper,""",
    """            // The Wi-Fi ownership guard blocks only the HOME handover, not a safe APK install.
            // Install now so the owner can use the launcher later; leave stock HOME and SetupWraith on.
            installLauncher = possible || helper || block == HomeBlock.WIZARD_WIFI || block == HomeBlock.WIZARD_WIFI_UNKNOWN,
            takeover = possible, homeHelper = helper,""",
)

tests = upstream / "core" / "flows" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "SetupMachineTest.kt"
replace_once(
    tests,
    """            assertEquals(!skipped, setups.last().choices.installLauncher, "$c")""",
    """            assertEquals(!skipped || c.block == HomeBlock.WIZARD_WIFI || c.block == HomeBlock.WIZARD_WIFI_UNKNOWN,
                setups.last().choices.installLauncher, "$c")""",
)
replace_once(
    tests,
    """            assertEquals(c.block == HomeBlock.NONE, setup.choices.installLauncher, c.name)""",
    """            assertEquals(c.block == HomeBlock.NONE || c.block == HomeBlock.WIZARD_WIFI || c.block == HomeBlock.WIZARD_WIFI_UNKNOWN,
                setup.choices.installLauncher, c.name)""",
)
print("Safe deferred HOME flow patched: launcher installs, while HOME takeover remains blocked by wizard Wi-Fi ownership.")
