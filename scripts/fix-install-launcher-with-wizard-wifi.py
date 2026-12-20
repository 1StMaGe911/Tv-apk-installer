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
            (deviceFacts?.let { facts ->
                facts.sdk == 34 &&
                    (facts.brand.equals("Haier", ignoreCase = true) || facts.manufacturer.equals("Haier", ignoreCase = true)) &&
                    facts.fingerprint.startsWith("Haier/HR", ignoreCase = true)
            } == true || profile()?.id == "tcl-43s5k")""",
)


# Launcher install eligibility is patched above, alongside the wizard ownership guard.

tests = upstream / "core" / "flows" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "SetupMachineTest.kt"
replace_once(
    tests,
    """            assertEquals(c.block == HomeBlock.NONE, setup.choices.installLauncher, c.name)""",
    """            assertEquals(c.block == HomeBlock.NONE ||
                (c.profile == "tcl-43s5k" && c.block in setOf(HomeBlock.WIZARD_WIFI, HomeBlock.WIZARD_WIFI_UNKNOWN)),
                setup.choices.installLauncher, c.name)""",
)
replace_once(
    tests,
    """            val acme = base.copy(brand = "Acme", manufacturer = "Acme")
            add(Case("unknown TV, wizard owns the Wi-Fi", null, acme, owns, HomeBlock.WIZARD_WIFI))""",
    """            val acme = base.copy(brand = "Acme", manufacturer = "Acme")
            add(Case("TCL G13, wizard owns the Wi-Fi: install launcher only", "tcl-43s5k", facts("G13", "TCL", sdk = 34), owns, HomeBlock.WIZARD_WIFI))
            add(Case("unknown TV, wizard owns the Wi-Fi", null, acme, owns, HomeBlock.WIZARD_WIFI))""",
)
print("Safe deferred HOME flow patched: launcher installs, while HOME takeover remains blocked by wizard Wi-Fi ownership.")
