#!/usr/bin/env python3
"""Bundle the owner-tested Haier MatrixTV AR (yongchun) automatic profile."""
from pathlib import Path
import json

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = ROOT / "vendor" / "cleanyourtv-app"
PROFILE_ID = "haier-matrixtv-ar-yongchun"
PROFILE = {
    "match": {
        "models": ["MatrixTV AR"],
        "devices": ["yongchun"],
        "brand": "Haier",
        "sdkMin": 30,
        "sdkMax": 30,
        "fingerprintPrefix": "Haier/HRT51EUR/yongchun:11/",
    },
    "platform": "ANDROID_TV",
    "stockLaunchers": ["com.google.android.tvlauncher"],
    "liveTv": "com.mediatek.wwtv.tvcenter",
    "setupWraith": None,
    "quirks": ["EXTRA_HOME_CLAIMERS"],
    "neverDisable": [
        "ru.haier.evo",
        "com.haier.appmanager.dispatcher",
        "com.haier.hkcfac",
        "com.haier.bt_pair_tips",
        "com.mediatek.autopair",
        "com.haier.tv.hmagicboard",
        "com.mediatek.tv.service",
        "com.mediatek.wwtv.tvcenter",
        "com.mediatek.tvinput",
        "com.mediatek.wwtv.setupwizard",
        "com.mediatek.wwtv.mediaplayer",
        "com.mediatek.androidbox",
        "com.mediatek.network",
        "com.mediatek.wwtv.webview",
        "com.haier.tvhousekeeper",
        "com.haier.apps",
        "com.haier.apps.evoSmart",
        "com.google.android.partnersetup",
        "com.google.android.youtube.tvmusic",
        "com.cvte.tv.at",
        "mediatek.factorymenu.ui",
        "com.mediatek.overlay.tvcenter",
        "com.mediatek.tv.oneworld.tvcenteroverlay",
    ],
    "suggestedDock": [],
    "tested": {
        "by": "Owner-tested on Haier MatrixTV AR (yongchun)",
        "firmware": "Haier/HRT51EUR/yongchun:11/RTM9.241015.197/13267231",
        "daysLivedWith": None,
        "rebootTested": False,
    },
    "groups": {
        "Retail demo and GamingBar": {"category": "demo", "ask": False},
        "Google recommendations and feedback": {"category": "ads", "ask": False},
    },
    "packages": {
        "fusion.android.tv.demo": {"category": "demo", "ask": False},
        "com.haier.gamingbar": {"category": "demo", "ask": False},
        "com.google.android.tvrecommendations": {"category": "ads", "ask": False},
        "com.google.android.feedback": {"category": "tracking", "ask": False},
    },
}
FACT = "com.haier.gamingbar\tHaier GamingBar\tPromotional gaming overlay\tdemo"
DEBLOAT = """# Haier MatrixTV AR (ro.product.model MatrixTV AR, device yongchun, brand Haier)
# Android TV 11 (API 30), firmware RTM9.241015.197, build 13267231.
#
# Owner-tested cleanup profile. The four package entries below were disabled successfully
# on this exact TV. The stock Google TV launcher is switched off only after Clean Your TV
# has been installed and selected as HOME. The Haier Evo HOME activity could not be disabled
# by shell, so the complete ru.haier.evo package stays enabled.
#
# Stock launcher: com.google.android.tvlauncher.
# Live TV: com.mediatek.wwtv.tvcenter.
# Extra HOME claimant: ru.haier.evo. Keep it enabled; the TV resolved HOME to com.gathin.tvhome
# after the Google TV launcher was disabled.
#
# KEEP: Haier Evo, its HOME/accessibility service, remote hotkey dispatcher, HKCFAC,
# Bluetooth pairing and tips, MediaTek TV services/input/channel scan/USB media/network,
# Haier housekeeper, Haier EvoSmart, privileged Haier Apps, Cast/Miracast, factory menu,
# CVTE factory test, Google partner setup and YouTube Music.
#
# Retail demo and GamingBar
fusion.android.tv.demo
com.haier.gamingbar

# Google recommendations and feedback
com.google.android.tvrecommendations
com.google.android.feedback
"""

def update_profile_meta(path: Path) -> None:
    data = json.loads(path.read_text(encoding="utf-8"))
    profiles = data.setdefault("profiles", {})
    existing = profiles.get(PROFILE_ID)
    if existing is not None and existing != PROFILE:
        raise SystemExit(f"{path}: {PROFILE_ID} exists with different metadata")
    profiles[PROFILE_ID] = PROFILE
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

def add_fact(path: Path) -> None:
    lines = path.read_text(encoding="utf-8").splitlines()
    matching = [line for line in lines if line.split("\t", 1)[0] == "com.haier.gamingbar"]
    if matching:
        if matching != [FACT]:
            raise SystemExit(f"{path}: conflicting fact for com.haier.gamingbar: {matching}")
        return
    comments = [line for line in lines if line.startswith("#")]
    records = [line for line in lines if line and not line.startswith("#")]
    records.append(FACT)
    records.sort(key=lambda line: line.split("\t", 1)[0])
    path.write_text("\n".join(comments + records) + "\n", encoding="utf-8")

def main() -> None:
    examples = UPSTREAM / "third_party" / "cleanyourtv" / "examples"
    profile_dir = examples / PROFILE_ID
    profile_dir.mkdir(parents=True, exist_ok=True)
    debloat = profile_dir / "debloat.txt"
    if debloat.exists() and debloat.read_text(encoding="utf-8") != DEBLOAT:
        raise SystemExit(f"{debloat} already exists with different content")
    debloat.write_text(DEBLOAT, encoding="utf-8")

    meta = UPSTREAM / "core/spec/src/main/resources/tv/cleanyour/core/spec/profile-meta.json"
    facts = UPSTREAM / "core/spec/src/main/resources/tv/cleanyour/core/spec/facts.tsv"
    update_profile_meta(meta)
    add_fact(facts)

    # Keep the app's read-only diagnostics catalogue in sync with the shipped planner profile.
    diagnostics_meta = ROOT / "app/src/main/assets/cleanyourtv/profile-meta.json"
    diagnostics_facts = ROOT / "app/src/main/assets/cleanyourtv/facts.tsv"
    update_profile_meta(diagnostics_meta)
    add_fact(diagnostics_facts)

    # ProfilesTest pins the upstream example count; this injected, owner-specific profile is
    # present in the deterministic build tree in addition to the pinned upstream examples.
    tests = UPSTREAM / "core/spec/src/test/kotlin/tv/cleanyour/core/spec/ProfilesTest.kt"
    source = tests.read_text(encoding="utf-8")
    source = source.replace("assertEquals(316, upstream.size)", "assertEquals(317, upstream.size)")
    source = source.replace("assertEquals(173, examples.size)", "assertEquals(174, examples.size)")
    if "assertEquals(317, upstream.size)" not in source or "assertEquals(174, examples.size)" not in source:
        raise SystemExit("ProfilesTest count anchors were not found; refusing an unverified profile injection")
    tests.write_text(source, encoding="utf-8")
    print(f"Bundled exact Haier profile: {PROFILE_ID}; automatic cleanup has 4 approved packages.")
    
if __name__ == "__main__":
    main()
