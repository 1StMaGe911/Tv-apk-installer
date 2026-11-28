#!/usr/bin/env python3
"""Keep startup receiver management read-only until reversible state capture is supported upstream.

The pinned Clean Your TV implementation exposes a read-only BOOT_COMPLETED /
LOCKED_BOOT_COMPLETED inventory. It does not yet collect the original component
enabled state or reliably distinguish user-installed receivers on every firmware.
Do not add controls that could disable an app component without a verified restore
record. The existing inventory remains available in the Manage screen.
"""
from pathlib import Path

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"
probe = upstream / "core/probe/src/main/kotlin/tv/cleanyour/core/probe/StartupReceivers.kt"
machine = upstream / "core/flows/src/main/kotlin/tv/cleanyour/core/flows/ManageMachine.kt"

if not probe.is_file() or not machine.is_file():
    raise SystemExit("Startup receiver inventory source is missing; refusing to build without diagnostics.")

probe_source = probe.read_text(encoding="utf-8")
machine_source = machine.read_text(encoding="utf-8")
if "class AdbStartupReceiverReader" not in probe_source or "CheckStartupReceivers" not in machine_source:
    raise SystemExit("Read-only startup receiver inventory is incomplete.")

print("Startup receiver controls remain read-only; no component will be disabled without a verified restore record.")
