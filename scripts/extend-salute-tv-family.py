#!/usr/bin/env python3
"""Add conservative HOME-only compatibility for SaluteTV firmware families."""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
src = root / "vendor/cleanyourtv-app/core/spec/src/main/kotlin/tv/cleanyour/core/spec/BundledSources.kt"
s = src.read_text(encoding="utf-8")

anchor = """    fun candidateFor(facts: DeviceFacts, home: HomeResolution? = null, packages: Map<PackageName, PackageState>? = null): Profile? ="""
family = '''    // SaluteTV family compatibility: recognize the Sber HOME shell across known Android 9
    // MediaTek and Android 13 SaluteTV firmware families, but never inherit cleanup actions.
    // The observed stock HOME component is mandatory; unknown HOME implementations are refused.
    private fun sberHomeFamily(facts: DeviceFacts, home: HomeResolution?): Profile? {
        val salute = facts.brand.equals("SaluteTV", true) || facts.manufacturer.equals("SaluteTV", true)
        if (!salute || !facts.model.equals("SaluteTV", true)) return null
        val knownFirmwareFamily =
            (facts.sdk == 28 && facts.fingerprint.startsWith("MediaTek/")) ||
            (facts.sdk == 33 && facts.fingerprint.startsWith("SaluteTV/SaluteTV/"))
        if (!knownFirmwareFamily) return null
        val launcher = home?.resolved?.takeIf { it.pkg.value == "ru.sberdevices.starlauncher" }
            ?: home?.claimants?.firstOrNull { it.component.pkg.value == "ru.sberdevices.starlauncher" }?.component
            ?: return null
        val base = bundle.profiles.firstOrNull { it.id == "sber-salute-tv-at30a6" } ?: return null
        return base.copy(
            id = "sber-salutetv-home-family",
            match = ProfileMatch(listOf("SaluteTV"), emptyList(), "SaluteTV", facts.sdk, facts.sdk,
                if (facts.sdk == 28) "MediaTek/" else "SaluteTV/SaluteTV/"),
            stockLaunchers = listOf(launcher),
            groups = emptyList(),
            neverDisable = base.neverDisable + launcher.pkg,
            suggestedDock = emptyList(),
            tested = TestedInfo("HOME-only family compatibility; cleanup list not verified",
                "SaluteTV / Android SDK ${facts.sdk} / observed Sber HOME", null, false),
        )
    }

'''
if "private fun sberHomeFamily(" not in s:
    if s.count(anchor) != 1:
        raise SystemExit("Could not locate unique candidateFor insertion point")
    s = s.replace(anchor, family + anchor, 1)

old_candidate = """        if (best(facts, candidates = false) != null || sberConfirmedProfile(facts, home) != null ||
            leranConfirmedProfile(facts, home) != null || leranHomeFamily(facts, home) != null ||
            haierHomeFamily(facts) != null) null"""
new_candidate = """        if (best(facts, candidates = false) != null || sberConfirmedProfile(facts, home) != null ||
            sberHomeFamily(facts, home) != null || leranConfirmedProfile(facts, home) != null ||
            leranHomeFamily(facts, home) != null || haierHomeFamily(facts) != null) null"""
if new_candidate not in s:
    if s.count(old_candidate) != 1:
        raise SystemExit("Could not locate unique candidateFor condition")
    s = s.replace(old_candidate, new_candidate, 1)

old_exact = """        val exact = (sberConfirmedProfile(facts, home) ?: best(facts, candidates = false) ?: leranConfirmedProfile(facts, home) ?: leranHomeFamily(facts, home) ?: haierHomeFamily(facts) ?: if (tryCandidate) best(facts, candidates = true) else null)?.takeIf { HomeFit.fits(it, home, packages) }"""
new_exact = """        val exact = (sberConfirmedProfile(facts, home) ?: best(facts, candidates = false) ?: sberHomeFamily(facts, home) ?: leranConfirmedProfile(facts, home) ?: leranHomeFamily(facts, home) ?: haierHomeFamily(facts) ?: if (tryCandidate) best(facts, candidates = true) else null)?.takeIf { HomeFit.fits(it, home, packages) }"""
if new_exact not in s:
    if s.count(old_exact) != 1:
        raise SystemExit("Could not locate unique resolveNow expression")
    s = s.replace(old_exact, new_exact, 1)

src.write_text(s, encoding="utf-8")

test = root / "vendor/cleanyourtv-app/core/spec/src/test/kotlin/tv/cleanyour/core/spec/Promotions045Test.kt"
t = test.read_text(encoding="utf-8")
test_anchor = "    @Test fun sberSaluteTvAt30a6() = check("
test_block = '''    @Test fun saluteTvOlderFirmwareGetsHomeOnlyFamilyCompatibility() {
        for ((device, fingerprint) in listOf(
            "m5621" to "MediaTek/m5621/m5621:9/PPR2.180905.006.A1/tuz_starosfw_jenkins06181401:user/release-keys",
            "m7332_eu" to "MediaTek/m7332_eu/m7332_eu:9/PPR2.180905.006.A1/tuz_starosfw_jenkins06212153:user/release-keys",
        )) {
            val f = facts("SaluteTV", device, "SaluteTV", 28, fingerprint)
            val component = tv.cleanyour.core.model.Component(
                tv.cleanyour.core.model.PackageName("ru.sberdevices.starlauncher"),
                ".ui.mainscreen.MainActivity",
            )
            val home = tv.cleanyour.core.model.HomeResolution(
                component,
                listOf(tv.cleanyour.core.model.HomeClaimant(component, 0)),
            )
            val profile = (source.resolveNow(f, home = home) as? ProfileResolution.Exact)?.profile
            assertEquals("sber-salutetv-home-family", profile?.id, "$device should receive HOME-only compatibility")
            assertEquals(true, profile?.groups?.isEmpty(), "unverified firmware must not inherit cleanup actions")
            assertEquals(component, profile?.stockLaunchers?.singleOrNull())
            assertEquals(true, profile?.neverDisable?.contains(component.pkg))
        }
        val unknownHomeFacts = facts("SaluteTV", "m5621", "SaluteTV", 28,
            "MediaTek/m5621/m5621:9/PPR2.180905.006.A1/build:user/release-keys")
        val unknownHome = source.resolveNow(unknownHomeFacts)
        assertEquals(false, (unknownHome as? ProfileResolution.Exact)?.profile?.id == "sber-salutetv-home-family",
            "do not infer the stock HOME when no Sber launcher is observed")
    }

'''
if "saluteTvOlderFirmwareGetsHomeOnlyFamilyCompatibility" not in t:
    if t.count(test_anchor) != 1:
        raise SystemExit("Could not locate unique SaluteTV regression test insertion point in Promotions045Test")
    t = t.replace(test_anchor, test_block + test_anchor, 1)
test.write_text(t, encoding="utf-8")
print("SaluteTV HOME-only family compatibility and regression tests added.")
