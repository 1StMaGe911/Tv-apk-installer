#!/usr/bin/env python3
"""Pin the owner-built TCL Dashboard launcher into the legacy installer build tree."""
from pathlib import Path
import shutil
import sys

root = Path(__file__).resolve().parents[1]
upstream = root / "vendor" / "cleanyourtv-app"
apk = Path(sys.argv[1]).resolve()
expected_sha = "12ba48dbf21365d8128a9cd4ee873f2c87fd48fd0bfdce9fd5b0b8f2f9bb6222"
launcher_signer = "c065343f2ef1f7d5b2d2b92addb0d3efc46eb27ebeae6064103ee69f90cece01"
curtain_signer = "576418154bec6505bfc709ccaa6ae85b6e09d98eb89f4a25147ca1b4b0505132"
launcher_commit = "d898865c9bf10e9488837f1bae1da5b1e15c27f1"

import hashlib
actual_sha = hashlib.sha256(apk.read_bytes()).hexdigest()
if actual_sha != expected_sha:
    raise SystemExit(f"Launcher SHA-256 mismatch: {actual_sha}")

def replace_once(path: Path, old: str, new: str) -> None:
    data = path.read_text(encoding="utf-8")
    count = data.count(old)
    if count != 1:
        raise SystemExit(f"Expected one occurrence in {path}: {old!r}; found {count}")
    path.write_text(data.replace(old, new), encoding="utf-8")

pins = upstream / "core/trust/src/main/kotlin/tv/cleanyour/core/trust/Pins.kt"
replace_once(pins, 'const val UPSTREAM_COMMIT = "b06ab21105c49900cb1ed76b24414dba1e21d0db"', f'const val UPSTREAM_COMMIT = "{launcher_commit}"')
replace_once(pins, "const val SIZE = 540_541L", "const val SIZE = 647_209L")
replace_once(pins, "const val VERSION_CODE = 9L", "const val VERSION_CODE = 19L")
replace_once(pins, 'const val VERSION_NAME = "3.0"', 'const val VERSION_NAME = "3.10"')
replace_once(pins, "launcher 3.0 (versionCode 9)", "launcher 3.10 (versionCode 19)")
replace_once(pins, 'const val SHA256 = "9fcc21c0eb81548c2432b3bf89c1d9c6b6ad17dcf7f7fc2e8d90d7ccbea7d60e"', f'const val SHA256 = "{expected_sha}"')
replace_once(pins, 'const val SIGNER_SHA256 = "576418154bec6505bfc709ccaa6ae85b6e09d98eb89f4a25147ca1b4b0505132"', f'const val SIGNER_SHA256 = "{launcher_signer}"')
replace_once(pins, "const val SIGNER_SHA256 = PinnedLauncher.SIGNER_SHA256", f'const val SIGNER_SHA256 = "{curtain_signer}"')
replace_once(pins, "One signer to pin: SIGNER_SHA256 is the launcher's. The verifyCurtainPin task", "The curtain has its own signing certificate. The verifyCurtainPin task")

asset = upstream / "android/platform/src/main/assets/bundled/cleanyourtv-launcher.apk"
asset.parent.mkdir(parents=True, exist_ok=True)
shutil.copyfile(apk, asset)

launcher_test = upstream / "core/trust/src/test/kotlin/tv/cleanyour/core/trust/LauncherPinTest.kt"
replace_once(launcher_test, "b06ab21105c49900cb1ed76b24414dba1e21d0db", launcher_commit)
replace_once(launcher_test, "assertEquals(9L, artifact.versionCode)", "assertEquals(19L, artifact.versionCode)")
replace_once(launcher_test, 'assertEquals("3.0", artifact.versionName)', 'assertEquals("3.10", artifact.versionName)')

curtain_test = upstream / "core/trust/src/test/kotlin/tv/cleanyour/core/trust/CurtainPinTest.kt"
replace_once(curtain_test,
    'assertTrue(launcher.toString(), launcher.any { it.startsWith("sha256") } && launcher.none { it.startsWith("signer") })',
    'assertTrue(launcher.toString(), launcher.any { it.startsWith("sha256") } && launcher.any { it.startsWith("signer") })')
replace_once(curtain_test,
    '@Test fun oneSignerForBothTvApps() {\n        assertEquals(PinnedLauncher.SIGNER_SHA256, PinnedCurtain.SIGNER_SHA256)',
    '@Test fun independentSignersForTvApps() {\n        assertEquals("' + curtain_signer + '", PinnedCurtain.SIGNER_SHA256)\n        assertTrue(PinnedLauncher.SIGNER_SHA256 != PinnedCurtain.SIGNER_SHA256)')
replace_once(curtain_test, "assertEquals(Sha256(PinnedLauncher.SIGNER_SHA256), artifact.signer)", "assertEquals(Sha256(PinnedCurtain.SIGNER_SHA256), artifact.signer)")

probe_test = upstream / "core/probe/src/test/kotlin/tv/cleanyour/core/probe/SignerAndWifiTest.kt"
replace_once(probe_test,
    'private val k1 = Sha256("576418154bec6505bfc709ccaa6ae85b6e09d98eb89f4a25147ca1b4b0505132")',
    f'private val k1 = Sha256("{launcher_signer}")')
replace_once(probe_test,
    'assertEquals(k1, ApkSigners.signerSha256(File(bundled, "cleanyourtv-curtain.apk").readBytes()))',
    f'assertEquals(Sha256("{curtain_signer}"), ApkSigners.signerSha256(File(bundled, "cleanyourtv-curtain.apk").readBytes()))')

print(f"Integrated TCL Dashboard launcher {launcher_commit}; SHA-256 {actual_sha}; independent curtain signer preserved.")
