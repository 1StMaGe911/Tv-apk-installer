#!/usr/bin/env python3
"""Make Home Helper profile-independent without weakening its runtime safety checks."""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text(encoding="utf-8")
    if new and new in data:
        return
    count = data.count(old)
    if count == 0 and not new:
        return
    if count != 1:
        raise SystemExit(f"Expected exactly one occurrence in {path}: {old!r}; found {count}")
    path.write_text(data.replace(old, new), encoding="utf-8")

planner_home = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "HomeHelper.kt"
replace_once(
    planner_home,
    "// RFC-HELPER-1 (profile-gated production feature): the Home button helper.",
    "// RFC-HELPER-1 (profile-independent production feature): the Home button helper.",
)
replace_once(
    planner_home,
    '    const val SUPPORTED_PROFILE_ID = "aqua-matrixtv-ee-50"\n\n    fun supportsProfile(profileId: String?): Boolean = true\n',
    "",
)

default_planner = upstream / "core" / "planner" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "DefaultPlanner.kt"
replace_once(
    default_planner,
    '''            if (!HomeHelper.supportsProfile(profile?.id)) {
                refuse("the Home button helper is currently supported only by the Haier MatrixTV EE Android 14 profile")
                return
            }
''',
    "",
)

setup_machine = upstream / "core" / "flows" / "src" / "main" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "SetupMachine.kt"
replace_once(
    setup_machine,
    '''        // Match the planner gate here as well: never show a choice that will be refused only after planning.
        val profileId = (resolution as? ProfileResolution.Exact)?.profile?.id
        if (!HomeHelper.supportsProfile(profileId)) return null
''',
    "",
)
replace_once(
    setup_machine,
    "// RFC-HELPER-1 (test build): the TV's own home screen the Home button helper would send on from,",
    "// RFC-HELPER-1: the TV's own home screen the Home button helper would send on from,",
)

planner_test = upstream / "core" / "planner" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "planner" / "HomeHelperPlanTest.kt"
replace_once(
    planner_test,
    '''    @Test fun helperProfileGateIsSharedWithSetupEligibility() {
        assertTrue(HomeHelper.supportsProfile("aqua-matrixtv-ee-50"))
        assertTrue(HomeHelper.supportsProfile(PlannerFixtures.profile().id))
        assertTrue(HomeHelper.supportsProfile(null))
    }

    @Test fun anotherProfileCanUseTheHomeHelper() {
        assertTrue(HomeHelper.supportsProfile(PlannerFixtures.profile().id))
    }
''',
    '''    @Test fun profileResolutionDoesNotGateHomeHelperPlanning() {
        val requests = listOf(
            helperSetup(),
            helperSetup(profile = PlannerFixtures.profile()),
            helperSetup(profile = null),
        )
        for (request in requests) {
            ok(planner().plan(request, snapshot(), facts, emptyList()))
        }
    }

    @Test fun standardHomeTakeoverIsUnchangedWhenTheHelperIsBuiltButNotSelected() {
        val request = helperSetup(choices = choices(takeover = true).copy(homeHelper = false))
        val enabledBuild = ok(planner(build = true).plan(request, snapshot(), facts, emptyList()))
        val ordinaryBuild = ok(planner(build = false).plan(request, snapshot(), facts, emptyList()))
        val enabledHomeSequence = enabledBuild.steps.filter { it.group == DefaultPlanner.GROUP_HOME }.map { it.op }
        val ordinaryHomeSequence = ordinaryBuild.steps.filter { it.group == DefaultPlanner.GROUP_HOME }.map { it.op }
        assertEquals(ordinaryHomeSequence, enabledHomeSequence, "the standard HOME takeover sequence must stay identical")
        assertTrue(enabledHomeSequence.any { it is Op.SetHome })
        assertTrue(enabledHomeSequence.any { it is Op.VerifyHome })
        assertTrue(enabledBuild.steps.none { it.group == DefaultPlanner.GROUP_HELPER })
        assertTrue(ordinaryBuild.steps.none { it.group == DefaultPlanner.GROUP_HELPER })
    }
''',
)

flow_test = upstream / "core" / "flows" / "src" / "test" / "kotlin" / "tv" / "cleanyour" / "core" / "flows" / "HomeHelperFlowsTest.kt"
replace_once(
    flow_test,
    '''    @Test fun setupDoesNotOfferTheHelperForAnUnsupportedProfile() = runTest(timeout = 30.seconds) {
        val h = Harness()
        h.profiles.resolver = { _, _ -> ProfileResolution.None(listOf(Samples.stockLauncher)) }
        h.sessions.allowPromptFor[HOST] = "AB:CD:7F:2A"
        val m = SetupMachine(h.setupDeps(homeHelper = true), backgroundScope, SetupStart.Fresh)
        toFound(h, m)
        assertFalse(m.extras.value.helperOffer, "Xiaomi profile is not in the Home Helper support list")
        m.dispatch(SetupIntent.HomeHelper(true)); settle()
        assertTrue(m.extras.value.helperOffer, "keep the row visible so an old selection can be cleared")
        assertFalse(m.extras.value.helperOn, "unsupported profile must not plan the helper")
        assertFalse(h.planner.requests.filterIsInstance<PlanRequest.Setup>().last().choices.homeHelper)
        m.dispatch(SetupIntent.HomeHelper(false)); settle()
        assertFalse(m.extras.value.helperOffer, "hide the row after the old selection is cleared")
    }
''',
    '''    @Test fun setupOffersTheHelperWithoutAnExactModelProfile() = runTest(timeout = 30.seconds) {
        val h = Harness()
        h.profiles.resolver = { _, _ -> ProfileResolution.None(listOf(Samples.stockLauncher)) }
        h.sessions.allowPromptFor[HOST] = "AB:CD:7F:2A"
        val m = SetupMachine(h.setupDeps(homeHelper = true), backgroundScope, SetupStart.Fresh)
        toFound(h, m)
        assertTrue(m.extras.value.helperOffer, "generic Google HOME and runtime safety checks are sufficient")
        m.dispatch(SetupIntent.HomeHelper(true)); settle()
        assertTrue(m.extras.value.helperOn)
        assertTrue(h.planner.requests.filterIsInstance<PlanRequest.Setup>().last().choices.homeHelper)
        m.dispatch(SetupIntent.HomeHelper(false)); settle()
        assertFalse(h.planner.requests.filterIsInstance<PlanRequest.Setup>().last().choices.homeHelper)
    }
''',
)
print("Home Helper is now profile-independent; runtime safety checks and the standard HOME takeover path are preserved.")
