#!/usr/bin/env python3
"""Add the owner-requested Haier Evo disable to the exact AQUA MatrixTV EE profile."""
from pathlib import Path
import json

ROOT = Path(__file__).resolve().parents[1]
UPSTREAM = ROOT / "vendor" / "cleanyourtv-app"
PROFILE_ID = "aqua-matrixtv-ee-50"
PACKAGE = "ru.haier.evo"
FACT = PACKAGE + "\tHaier Evo services\tHaier HOME and accessibility helper; disabled only for the exact MatrixTV EE profile\tbrand"

UPSTREAM_META = UPSTREAM / "core/spec/src/main/resources/tv/cleanyour/core/spec/profile-meta.json"
UPSTREAM_FACTS = UPSTREAM / "core/spec/src/main/resources/tv/cleanyour/core/spec/facts.tsv"
APP_META = ROOT / "app/src/main/assets/cleanyourtv/profile-meta.json"
APP_FACTS = ROOT / "app/src/main/assets/cleanyourtv/facts.tsv"


def update_meta(path: Path) -> None:
    data = json.loads(path.read_text(encoding="utf-8"))
    profile = data.get("profiles", {}).get(PROFILE_ID)
    if profile is None:
        raise SystemExit(f"{path}: missing exact profile {PROFILE_ID}")
    if PACKAGE in profile.get("neverDisable", []):
        raise SystemExit(f"{path}: {PACKAGE} is protected by neverDisable; refusing contradictory profile")
    if profile.get("match", {}).get("devices") != ["omonia"]:
        raise SystemExit(f"{path}: profile is not restricted to device omonia")
    if "Haier content, IoT, cleaner, e-manual" not in profile.get("groups", {}):
        raise SystemExit(f"{path}: expected Haier content group is missing")
    packages = profile.setdefault("packages", {})
    expected = {"category": "brand", "ask": False}
    existing = packages.get(PACKAGE)
    if existing is not None and existing != expected:
        raise SystemExit(f"{path}: conflicting metadata for {PACKAGE}: {existing}")
    packages[PACKAGE] = expected
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def add_fact(path: Path) -> None:
    lines = path.read_text(encoding="utf-8").splitlines()
    matching = [line for line in lines if line.split("\t", 1)[0] == PACKAGE]
    if matching:
        if matching != [FACT]:
            raise SystemExit(f"{path}: conflicting fact for {PACKAGE}: {matching}")
        return
    comments = [line for line in lines if line.startswith("#")]
    records = [line for line in lines if line and not line.startswith("#")]
    records.append(FACT)
    records.sort(key=lambda line: line.split("\t", 1)[0])
    path.write_text("\n".join(comments + records) + "\n", encoding="utf-8")


def main() -> None:
    update_meta(UPSTREAM_META)
    update_meta(APP_META)
    add_fact(UPSTREAM_FACTS)
    add_fact(APP_FACTS)
    print(f"Registered {PACKAGE} for the exact {PROFILE_ID} guarded HOME takeover; other Haier profiles are unchanged.")


if __name__ == "__main__":
    main()
