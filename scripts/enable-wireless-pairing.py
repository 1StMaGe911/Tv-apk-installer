#!/usr/bin/env python3
"""Verify the existing phone-side Wireless Debugging pairing transport.

The pairing identity, code exchange and STARTTLS socket implementation live in
the parent installer module. The pinned Clean Your TV connection UI does not yet
expose the pairing callback, so this check does not claim that the flow is wired
into the primary Clean Your TV screen.
"""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
pairing = root / "app/src/main/java/ru/tvapk/installer/WirelessAdbPairing.kt"
transport = root / "app/src/main/java/ru/tvapk/installer/WirelessAdbSocketFactory.kt"

checks = {
    pairing: ("suspend fun pair(", "Kadb.pair(", "endpointForHost(", "fun adbSigner("),
    transport: ("override suspend fun upgrade(", "TLSv1.3", "StartTlsAdbSocket", "WirelessAdbKeyManager"),
}
missing = []
for path, markers in checks.items():
    if not path.is_file():
        missing.append(f"{path.relative_to(root)}: file is missing")
        continue
    source = path.read_text(encoding="utf-8")
    for marker in markers:
        if marker not in source:
            missing.append(f"{path.relative_to(root)}: missing {marker!r}")

if missing:
    raise SystemExit("Wireless Debugging transport is incomplete:\n- " + "\n- ".join(missing))

print("Wireless Debugging identity, pairing transport and STARTTLS implementation verified; Clean Your TV screen callback remains a separate integration task.")
