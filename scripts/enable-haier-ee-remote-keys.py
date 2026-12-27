#!/usr/bin/env python3
"""Apply owner-tested Haier MatrixTV EE remote-key mappings in the automatic Setup plan."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = ROOT / "vendor" / "cleanyourtv-app"
PROFILE_ID = "aqua-matrixtv-ee-50"
PROGRAM_MAPPING = "scan:362:com.mediatek.tv.oneworld.tvcenter"


def replace_once(path: Path, old: str, new: str) -> None:
    source = path.read_text(encoding="utf-8")
    if new in source:
        return
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one anchor in {path}; found {count}: {old[:120]!r}")
    path.write_text(source.replace(old, new), encoding="utf-8")


# The Setup look must carry the two owner-tested remote assignments. This is deliberately
# keyed by the exact catalog profile; Haier AR and all TCL profiles retain their prior config.
keys_source = UPSTREAM / "core/spec/src/main/kotlin/tv/cleanyour/core/spec/HaierMatrixTvEeRemoteKeys.kt"
keys_source.parent.mkdir(parents=True, exist_ok=True)
keys_source.write_text("""package tv.cleanyour.core.spec

import kotlinx.serialization.json.JsonPrimitive

/**
 * Owner-tested remote mappings for the exact Haier MatrixTV EE profile only.
 * Gear is Android KEYCODE_NOTIFICATION (83); Program is Linux scanCode 362.
 */
object HaierMatrixTvEeRemoteKeys {
    const val PROFILE_ID = "aqua-matrixtv-ee-50"
    const val PROGRAM_MAPPING = "scan:362:com.mediatek.tv.oneworld.tvcenter"

    fun apply(doc: LauncherConfigDoc, profileId: String?): LauncherConfigDoc {
        if (profileId != PROFILE_ID) return doc
        val settings = (doc.settingsKeyKeycodes.orEmpty() + 83).distinct()
        val apps = (doc.appKeys.orEmpty().filterNot { it == PROGRAM_MAPPING } + PROGRAM_MAPPING).distinct()
        return doc.copy(
            settingsKeyKeycodes = settings,
            settingsKeyPanel = true,
            appKeys = apps,
            unknown = LinkedHashMap(doc.unknown).apply { put("key_filter", JsonPrimitive(true)) },
        )
    }
}
""", encoding="utf-8")

keys_test = UPSTREAM / "core/spec/src/test/kotlin/tv/cleanyour/core/spec/HaierMatrixTvEeRemoteKeysTest.kt"
keys_test.parent.mkdir(parents=True, exist_ok=True)
keys_test.write_text("""package tv.cleanyour.core.spec

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class HaierMatrixTvEeRemoteKeysTest {
    @Test fun exactHaierEeGetsGearPanelAndProgramMappingWithoutDroppingExistingKeys() {
        val original = LauncherConfigDoc(
            settingsKeyKeycodes = listOf(176),
            appKeys = listOf("4001:com.tcl.tv"),
            unknown = mapOf("owner_option" to JsonPrimitive("keep")),
        )
        val result = HaierMatrixTvEeRemoteKeys.apply(original, "aqua-matrixtv-ee-50")
        assertEquals(listOf(176, 83), result.settingsKeyKeycodes)
        assertEquals(true, result.settingsKeyPanel)
        assertEquals(listOf("4001:com.tcl.tv", HaierMatrixTvEeRemoteKeys.PROGRAM_MAPPING), result.appKeys)
        assertEquals(JsonPrimitive(true), result.unknown["key_filter"])
        assertEquals(JsonPrimitive("keep"), result.unknown["owner_option"])
    }

    @Test fun otherHaierAndTclProfilesAreUnchanged() {
        val original = LauncherConfigDoc(settingsKeyKeycodes = listOf(176), appKeys = listOf("4001:com.tcl.tv"))
        for (profile in listOf("haier-matrixtv-ar-yongchun", "tcl-55s470g", "tcl-c755-google-tv", null)) {
            val result = HaierMatrixTvEeRemoteKeys.apply(original, profile)
            assertEquals(original, result, "profile $profile must not receive Haier EE key mappings")
        }
    }
}
""", encoding="utf-8")

planner_test = UPSTREAM / "core/planner/src/test/kotlin/tv/cleanyour/core/planner/HaierEeRemoteKeyServicePlanTest.kt"
planner_test.parent.mkdir(parents=True, exist_ok=True)
planner_test.write_text("""package tv.cleanyour.core.planner

import tv.cleanyour.core.model.Component
import tv.cleanyour.core.model.Op
import tv.cleanyour.core.model.PackageName
import tv.cleanyour.core.model.SettingKey
import tv.cleanyour.core.ops.ShellRenderer
import tv.cleanyour.core.planner.PlannerFixtures.choices
import tv.cleanyour.core.planner.PlannerFixtures.facts
import tv.cleanyour.core.planner.PlannerFixtures.profile
import tv.cleanyour.core.planner.PlannerFixtures.snapshot
import tv.cleanyour.core.spec.ProfileResolution
import tv.cleanyour.testing.fixtures.FakeIdGen
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HaierEeRemoteKeyServicePlanTest {
    private val service = Component(PackageName("com.gathin.tvhome"), ".HomeKeyService")
    private fun planner() = DefaultPlanner(PlannerFixtures.clock, FakeIdGen(), ShellRenderer(), OverlayTransport(), "test")
    private fun ok(result: PlanResult): Plan = assertIs<PlanResult.Ok>(result, result.toString()).plan

    @Test fun exactHaierEeAddsHomeKeyServiceWithoutRemovingExistingAccessibilityServices() {
        val tv = snapshot().withSettings(mapOf(
            SettingKey.ENABLED_ACCESSIBILITY to "com.gathin.tvhome/.InputKeyService",
            SettingKey.ACCESSIBILITY_ENABLED to "1",
        ))
        val request = PlanRequest.Setup(
            ProfileResolution.Exact(profile().copy(id = "aqua-matrixtv-ee-50")),
            choices(takeover = true),
            PlannerFixtures.artifact(),
            tv.cleanyour.core.model.Level.SIMPLE,
        )
        val plan = ok(planner().plan(request, tv, facts, emptyList()))
        assertTrue(plan.steps.any {
            it.op == Op.AccessibilityAdd("com.gathin.tvhome/.InputKeyService", service)
        }, plan.steps.map { it.op }.toString())
        assertTrue(plan.steps.none {
            it.op is Op.SettingsPut && it.op.key == SettingKey.ACCESSIBILITY_ENABLED
        }, "accessibility is already on; the plan must not toggle it")
    }

    @Test fun otherProfilesDoNotReceiveHaierEeHomeKeyService() {
        val request = PlanRequest.Setup(
            ProfileResolution.Exact(profile()),
            choices(takeover = true),
            PlannerFixtures.artifact(),
            tv.cleanyour.core.model.Level.SIMPLE,
        )
        val plan = ok(planner().plan(request, snapshot(), facts, emptyList()))
        assertTrue(plan.steps.none { it.op is Op.AccessibilityAdd && it.op.component == service })
    }
}
""", encoding="utf-8")

setup_machine = UPSTREAM / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/SetupMachine.kt"
replace_once(
    setup_machine,
    "import tv.cleanyour.core.spec.HomeHelperKeys",
    "import tv.cleanyour.core.spec.HomeHelperKeys\nimport tv.cleanyour.core.spec.HaierMatrixTvEeRemoteKeys",
)
old = """Look.encode(deps.encoder, deps.blobs, run {
                val baseLook = LiveTvKeys.apply(if (helper) HomeHelperKeys.with(doc, helperStock!!.pkg) else doc, liveTv)
                if (inputKey) Tcl55C6KRemoteKeys.apply(baseLook, deviceFacts ?: snap.facts, snap, liveTv) else baseLook
            }, w)"""
new = """Look.encode(deps.encoder, deps.blobs, run {
                val baseLook = LiveTvKeys.apply(if (helper) HomeHelperKeys.with(doc, helperStock!!.pkg) else doc, liveTv)
                val tclLook = if (inputKey) Tcl55C6KRemoteKeys.apply(baseLook, deviceFacts ?: snap.facts, snap, liveTv) else baseLook
                HaierMatrixTvEeRemoteKeys.apply(tclLook, (res as? ProfileResolution.Exact)?.profile?.id)
            }, w)"""
replace_once(setup_machine, old, new)

# Setup's planner now appends HomeKeyService for the exact EE profile independently of the
# optional Home-button redirect helper. The config above has key_filter=true and no stock redirect,
# so this service dispatches only the Settings/Program assignments and does not change HOME.
planner = UPSTREAM / "core/planner/src/main/kotlin/tv/cleanyour/core/planner/DefaultPlanner.kt"
anchor = """        // The Home button helper (RFC-HELPER-1, test build)."""
addition = """        // Exact Haier MatrixTV EE remote mappings use HomeKeyService as a key dispatcher only.
        // This is separate from HomeHelper: no stock_home_redirect is written and HOME behavior
        // remains the normal launcher takeover. Append-only accessibility changes preserve readers.
        fun haierEeRemoteKeys() {
            val list = accList
            if (list != null && !SettingKey.ENABLED_ACCESSIBILITY.valueShape.matches(list)) {
                refuse("the TV's accessibility list is not in a form the Haier EE remote-key handler can change safely")
                return
            }
            val service = HomeHelper.SERVICE
            val listed = HelperLines.listed(list, service)
            val needsOn = accOn != "1"
            if (needsOn && HelperLines.others(list, service).isNotEmpty()) {
                refuse("accessibility is off on the TV and another app's service is listed; switching it on would start that one too")
                return
            }
            if (!listed && HelperLines.entries(list).size >= HelperLines.MAX_ENTRIES) {
                refuse("the TV's accessibility list is full")
                return
            }
            if (listed && !needsOn) return
            val after = if (listed) list!! else HelperLines.appended(list, service)
            if (!listed) step(Op.AccessibilityAdd(list, service), Prior(settingValue = list), GROUP_LAUNCHER,
                "Adding the Haier MatrixTV EE remote-key handler", FailurePolicy.STOP_AND_ROLLBACK)
            if (needsOn) step(Op.SettingsPut(SettingKey.ACCESSIBILITY_ENABLED, "1"),
                Prior(settingValue = accOn), GROUP_LAUNCHER,
                "Switching on accessibility for the Haier MatrixTV EE remote-key handler", FailurePolicy.STOP_AND_ROLLBACK)
            accList = after
            if (needsOn) accOn = "1"
        }

"""
replace_once(planner, anchor, addition + anchor)

# Run after the TCL-specific path and opt-in InputKeyService so the append uses the updated list.
old = """            if (choices.inputKeyService && !tclG13RemoteKeys) inputKey(req.launcher, launcherSteps, inputKeySupported)
            if (tclG13RemoteKeys) enableTclG13RemoteKeys(req.launcher, launcherSteps, config, profile)
            homeSwitchRows()"""
new = """            if (choices.inputKeyService && !tclG13RemoteKeys) inputKey(req.launcher, launcherSteps, inputKeySupported)
            if (tclG13RemoteKeys) enableTclG13RemoteKeys(req.launcher, launcherSteps, config, profile)
            if (profile?.id == "aqua-matrixtv-ee-50" && choices.takeover && !choices.homeHelper) {
                haierEeRemoteKeys()
                if (reasons.size > refusedBefore) return
            }
            homeSwitchRows()"""
replace_once(planner, old, new)

print("Haier MatrixTV EE automatic Setup now writes the tested gear/Program mappings and binds HomeKeyService; other profiles are unchanged.")
