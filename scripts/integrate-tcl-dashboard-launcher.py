#!/usr/bin/env python3
"""Integrate the latest owner-built, signed TCL Dashboard launcher into Clean Your TV."""
from pathlib import Path
import hashlib
import os
import re
import shutil
import sys

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"
apk = Path(sys.argv[1]).resolve()

launcher_signer = os.environ["LAUNCHER_SIGNER_SHA256"].lower()
launcher_commit = os.environ["LAUNCHER_COMMIT"].lower()
version_code = int(os.environ["LAUNCHER_VERSION_CODE"])
version_name = os.environ["LAUNCHER_VERSION_NAME"]
if not re.fullmatch(r"[0-9a-f]{40}", launcher_commit):
    raise SystemExit("Invalid launcher source commit in build metadata.")
if not re.fullmatch(r"[0-9a-f]{64}", launcher_signer):
    raise SystemExit("Invalid launcher signing certificate in build metadata.")
if version_code <= 0 or not version_name.strip():
    raise SystemExit("Invalid launcher version in build metadata.")

curtain_signer = "576418154bec6505bfc709ccaa6ae85b6e09d98eb89f4a25147ca1b4b0505132"
actual_sha = hashlib.sha256(apk.read_bytes()).hexdigest()

def replace_pattern(path: Path, pattern: str, replacement: str) -> None:
    data = path.read_text(encoding="utf-8")
    updated, count = re.subn(pattern, lambda _: replacement, data, count=1, flags=re.MULTILINE)
    if count != 1:
        raise SystemExit(f"Expected one matching launcher pin in {path}: {pattern!r}; found {count}")
    path.write_text(updated, encoding="utf-8")

pins = upstream / "core/trust/src/main/kotlin/tv/cleanyour/core/trust/Pins.kt"
replace_pattern(pins, r'const val UPSTREAM_COMMIT = "[0-9a-f]{40}"',
                f'const val UPSTREAM_COMMIT = "{launcher_commit}"')
replace_pattern(pins, r'const val SIZE = [0-9_]+L', f'const val SIZE = {apk.stat().st_size}L')
replace_pattern(pins, r'const val VERSION_CODE = [0-9]+L',
                f'const val VERSION_CODE = {version_code}L')
replace_pattern(pins, r'const val VERSION_NAME = "[^"]+"',
                f'const val VERSION_NAME = "{version_name}"')
replace_pattern(pins, r'launcher [^"]+ \(versionCode [0-9]+\)',
                f'launcher {version_name} (versionCode {version_code})')
replace_pattern(pins, r'const val SHA256 = "[0-9a-f]{64}"',
                f'const val SHA256 = "{actual_sha}"')
replace_pattern(pins, r'const val SIGNER_SHA256 = "[0-9a-f]{64}"',
                f'const val SIGNER_SHA256 = "{launcher_signer}"')
replace_pattern(pins, r'const val SIGNER_SHA256 = PinnedLauncher\.SIGNER_SHA256',
                f'const val SIGNER_SHA256 = "{curtain_signer}"')

asset = upstream / "android/platform/src/main/assets/bundled/cleanyourtv-launcher.apk"
asset.parent.mkdir(parents=True, exist_ok=True)
shutil.copyfile(apk, asset)

launcher_test = upstream / "core/trust/src/test/kotlin/tv/cleanyour/core/trust/LauncherPinTest.kt"
replace_pattern(launcher_test, r'b06ab21105c49900cb1ed76b24414dba1e21d0db', launcher_commit)
replace_pattern(launcher_test, r'assertEquals\([0-9]+L, artifact\.versionCode\)',
                f'assertEquals({version_code}L, artifact.versionCode)')
replace_pattern(launcher_test, r'assertEquals\("[^"]+", artifact\.versionName\)',
                f'assertEquals("{version_name}", artifact.versionName)')

curtain_test = upstream / "core/trust/src/test/kotlin/tv/cleanyour/core/trust/CurtainPinTest.kt"
replace_pattern(curtain_test,
    r'assertTrue\(launcher\.toString\(\), launcher\.any \{ it\.startsWith\("sha256"\) \} && launcher\.none \{ it\.startsWith\("signer"\) \}\)',
    'assertTrue(launcher.toString(), launcher.any { it.startsWith("sha256") } && launcher.any { it.startsWith("signer") })')
replace_pattern(curtain_test,
    r'@Test fun oneSignerForBothTvApps\(\) \{\s*assertEquals\(PinnedLauncher\.SIGNER_SHA256, PinnedCurtain\.SIGNER_SHA256\)',
    '@Test fun independentSignersForTvApps() {\n        assertEquals("' + curtain_signer + '", PinnedCurtain.SIGNER_SHA256)\n        assertTrue(PinnedLauncher.SIGNER_SHA256 != PinnedCurtain.SIGNER_SHA256)')

probe_test = upstream / "core/probe/src/test/kotlin/tv/cleanyour/core/probe/SignerAndWifiTest.kt"
replace_pattern(probe_test,
    r'private val k1 = Sha256\("[0-9a-f]{64}"\)',
    f'private val k1 = Sha256("{launcher_signer}")')
replace_pattern(probe_test,
    r'assertEquals\(k1, ApkSigners\.signerSha256\(File\(bundled, "cleanyourtv-curtain\.apk"\)\.readBytes\(\)\)\)',
    f'assertEquals(Sha256("{curtain_signer}"), ApkSigners.signerSha256(File(bundled, "cleanyourtv-curtain.apk").readBytes()))')

print(f"Integrated TCL Dashboard launcher {launcher_commit}; version {version_name} ({version_code}); SHA-256 {actual_sha}.")
