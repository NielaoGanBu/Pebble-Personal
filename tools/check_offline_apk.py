"""Verify locally built Pebble APKs using the Android SDK. No phone or network access."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile


def find_aapt2() -> Path:
    executable = "aapt2.exe" if os.name == "nt" else "aapt2"
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if not os.environ.get(key):
            continue
        folder = Path(os.environ[key]) / "build-tools"
        versions = [p for p in folder.glob("*") if re.fullmatch(r"\d+\.\d+\.\d+", p.name)]
        for version in sorted(versions, key=lambda p: tuple(map(int, p.name.split("."))), reverse=True):
            tool = version / executable
            if tool.is_file():
                return tool
    raise ValueError("Set ANDROID_HOME or pass --aapt2 with the Android SDK tool path.")


def check(apk: Path, aapt2: Path) -> list[str]:
    def dump(*args: str) -> str:
        output = subprocess.check_output([str(aapt2), "dump", *args], stderr=subprocess.PIPE)
        return output.decode("utf-8")

    manifest = dump("xmltree", str(apk), "--file", "AndroidManifest.xml")
    info = dump("badging", str(apk))
    package = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", info)
    if not package or package[1] not in {"com.quietledger.app.personal", "com.quietledger.app.debug"}:
        raise ValueError("Expected a Pebble APK.")
    problems = []
    permissions = re.findall(r"(?m)^uses-permission(?:-sdk-\d+)?: name='([^']+)'", info)
    if len(permissions) != len(re.findall(r"(?m)^\s*E: uses-permission\b", manifest)):
        problems.append("incomplete permission listing")
    updater_permissions = {
        "android.permission.ACCESS_NETWORK_STATE", "android.permission.INTERNET",
        "android.permission.REQUEST_INSTALL_PACKAGES",
    }
    for permission in sorted(updater_permissions - set(permissions)):
        problems.append("missing updater permission " + permission)
    allowed = updater_permissions | {
        "android.permission.FOREGROUND_SERVICE", "android.permission.POST_NOTIFICATIONS",
        "android.permission.RECEIVE_SMS", "android.permission.USE_BIOMETRIC",
        "android.permission.RECEIVE_BOOT_COMPLETED", "android.permission.WAKE_LOCK",
        "moe.shizuku.manager.permission.API_V23",
        package[1] + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
    }
    if "android.permission.POST_NOTIFICATIONS" not in permissions:
        problems.append("missing local notification permission")
    if "android.permission.USE_BIOMETRIC" not in permissions:
        problems.append("missing biometric app lock permission")
    if "android.permission.RECEIVE_SMS" not in permissions or "android.permission.BROADCAST_SMS" not in manifest:
        problems.append("missing receive permission or SMS sender protection")
    for permission in sorted(set(permissions) - allowed):
        problems.append("unexpected permission " + permission)
    if "moe.shizuku.manager.permission.API_V23" not in permissions:
        problems.append("missing Shizuku client permission")
    providers = re.findall(r"(?m)^[ \t]*E: provider\b[^\n]*\n((?:[ \t]*A: [^\n]*\n)+)", manifest)
    # Follow the manifest resource ID even when aapt2 shortens Release XML filenames.
    provider_blocks = re.findall(
        r"(?m)^([ \t]*)E: provider\b[^\n]*\n((?:\1[ \t]+[^\n]*\n)+)", manifest)
    updater = [block for _, block in provider_blocks if '="androidx.core.content.FileProvider"' in block]
    paths = re.search(r"resource (0x[0-9a-fA-F]+) xml/file_paths\s+\(\) \(file\) (\S+) type=XML",
                      dump("resources", str(apk)))
    if len(updater) != 1 or not paths or any(not re.search(
            r":" + key + r"(?:\(0x[0-9a-fA-F]+\))?=" + re.escape(value) + r"(?:\s|$)", updater[0])
            for key, value in {
                "authorities": '"' + package[1] + '.fileprovider"',
                "exported": "false", "grantUriPermissions": "true",
                "name": '"android.support.FILE_PROVIDER_PATHS"', "resource": "@" + paths[1],
            }.items()):
        problems.append("missing or incorrectly protected update FileProvider")
    else:
        config = dump("xmltree", str(apk), "--file", paths[2])
        if (re.findall(r"(?m)^\s*E: (\S+)", config) != ["paths", "cache-path"]
                or not re.search(r'(?m)^\s*A: path="updates/?"', config)
                or 'A: name="update_cache"' not in config):
            problems.append("update FileProvider must only expose cache/updates")
    shizuku = [p for p in providers if '="rikka.shizuku.ShizukuProvider"' in p]
    expected = {
        "authorities": '"' + package[1] + '.shizuku"',
        "permission": '"android.permission.INTERACT_ACROSS_USERS_FULL"',
        "exported": "true", "enabled": "true", "multiprocess": "false",
    }
    if len(shizuku) != 1 or any(not re.search(
            r":" + key + r"(?:\(0x[0-9a-fA-F]+\))?=" + re.escape(value) + r"(?:\s|$)", shizuku[0])
            for key, value in expected.items()):
        problems.append("missing or incorrectly protected Shizuku provider")
    if re.search(r'android:name(?:\(0x[0-9a-fA-F]+\))?="[^"]*PermissionGrantService"', manifest):
        problems.append("Shizuku user service should not be an Android component")
    if "com.sunyt.testdemo" in manifest or "CampusAccessibilityService" in manifest:
        problems.append("retired campus service or target package")
    if sum("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" in line for line in manifest.splitlines()) != 1:
        problems.append("expected exactly one notification listener")
    if any(item in manifest for item in ("BIND_ACCESSIBILITY_SERVICE", "android.accessibilityservice",
            "SelectToSpeakService", "alipays", "android.permission.WRITE_SECURE_SETTINGS")):
        problems.append("retired screen reader, wallet launcher or privileged settings access")
    if "android.permission.RECEIVE_BOOT_COMPLETED" not in permissions or "android.intent.action.BOOT_COMPLETED" not in manifest:
        problems.append("missing boot recovery permission or action")
    receivers = re.findall(r"(?m)^[ \t]*E: receiver\b[^\n]*\n((?:[ \t]*A: [^\n]*\n)+)", manifest)
    for name in ("ListenerBootReceiver", "StopCaptureStatusReceiver"):
        matches = [r for r in receivers if ".feature.capture." + name + '"' in r]
        flags = ["exported", "enabled"] if name == "ListenerBootReceiver" else ["exported"]
        if len(matches) != 1 or any(not re.search(r":" + flag + r"(?:\(0x[0-9a-fA-F]+\))?=false", matches[0])
                                    for flag in flags):
            problems.append("missing or incorrectly protected receiver " + name)

    with zipfile.ZipFile(apk) as archive:
        entries = archive.namelist()
        if any(re.search(r"(?i)^assets/ocr/|\.onnx$|onnx[-_]?runtime", name) for name in entries):
            problems.append("OCR model, library or obsolete runtime notice")
        if not {"assets/LICENSE", "assets/THIRD_PARTY_NOTICES.md",
                "assets/licenses/Apache-2.0.txt", "assets/licenses/Gradle-NOTICE.txt",
                "assets/licenses/Shizuku-MIT.txt"} <= set(entries):
            problems.append("missing bundled license or notice")
        if "classes.dex" not in entries:
            problems.append("missing program code")
        grant_service = b"Lcom/quietledger/app/feature/settings/PermissionGrantService;"
        found_service = False
        retired = (
            b"/feature/capture/accessibility/", b"/SelectToSpeakService;", b"/WalletSyncCoordinator;",
            b"/WeChatPageParser;", b"/AlipayBillPageParser;", b"/NeedsAccessibilityFallback;",
            b"Lai/onnxruntime/", b"/core/engine/ocr/", b"/feature/capture/ecard/",
            b"/CampusBillParser", b"/CampusLedgerWriter", b"/LegacyCampusTransfers", b"/RpaStateMachine",
            b"/CampusEcardCaptchaOcr", b"/CampusAccessibilityService", b"/CampusEcardSyncWorker",
            b"/CampusEcardApiClient", b"/CampusRpaCoordinator", b"webvpn.neu.edu.cn", b"pass.neu.edu.cn",
        )
        for name in entries:
            if re.fullmatch(r"classes\d*\.dex", name):
                code = archive.read(name)
                found_service |= grant_service in code
                if any(marker in code for marker in retired):
                    problems.append("retired feature code in " + name)
        if not found_service:
            problems.append("Shizuku user service missing or renamed")
    print(f"{package[1]} {package[3]} ({package[2]}), {apk.stat().st_size / 1048576:.2f} MiB, "
          f"{len(permissions)} permissions, {len(problems)} findings")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aapt2", type=Path, help="Android SDK build-tools aapt2 binary")
    parser.add_argument("apk", type=Path, nargs="+")
    args = parser.parse_args()
    tool = args.aapt2 or find_aapt2()
    failed = False
    for apk in args.apk:
        for issue in check(apk, tool):
            failed = True
            print("BLOCK " + issue)
    return int(failed)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        sys.exit(f"APK check incomplete. {error}")
