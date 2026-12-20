#!/usr/bin/env python3
"""Fail the build if the phone companion app is exposed as an Android TV app or HOME."""
from pathlib import Path
import xml.etree.ElementTree as ET

manifest = Path("app/src/main/AndroidManifest.xml")
root = ET.parse(manifest).getroot()
android = "{http://schemas.android.com/apk/res/android}"
activity = root.find("./application/activity[@android:name='tv.cleanyour.app.MainActivity']".replace("android:", android))
if activity is None:
    raise SystemExit("MainActivity was not found in the application manifest")

main_filters = []
for intent_filter in activity.findall("intent-filter"):
    actions = {node.get(android + "name") for node in intent_filter.findall("action")}
    categories = {node.get(android + "name") for node in intent_filter.findall("category")}
    if "android.intent.action.MAIN" in actions:
        main_filters.append(categories)

if len(main_filters) != 1 or main_filters[0] != {"android.intent.category.LAUNCHER"}:
    raise SystemExit(
        "Phone-only manifest violation: MainActivity must expose exactly one MAIN/LAUNCHER "
        "filter and must not expose LEANBACK_LAUNCHER or HOME."
    )

if root.find("./uses-feature[@android:name='android.software.leanback']".replace("android:", android)) is not None:
    raise SystemExit("Phone-only manifest must not declare the Android TV leanback feature")

print("Phone-only manifest verified: MainActivity is LAUNCHER-only; no Android TV or HOME entry points.")
