#!/usr/bin/env python3
"""Build, verify and publish a GoodGYM Cam release.

Usage:
    py tools/release_android.py --notes-file notes.md
    py tools/release_android.py --no-publish

What it does:
  1. desktop counter tests + Android unit tests
  2. assembleRelease (signed via android-app/keystore.properties)
  3. verify certificate against android-app/release-cert.sha256 and versionCode/versionName
  4. create the GitHub release and update update_manifest.json
  5. verify the manifest and re-download the asset by SHA-256

Signing material must live outside the repository; the script never prints passwords.
"""

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = ROOT / "android-app"
RELEASE_REPO = "willewu/goodgym-cam-releases"
APK_REL = ANDROID / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
CERT_FILE = ANDROID / "release-cert.sha256"


def log(message):
    print(message, flush=True)


def run(cmd, cwd=None):
    log("$ " + " ".join(str(part) for part in cmd))
    return subprocess.run([str(part) for part in cmd], cwd=cwd, check=True, text=True)


def output(cmd, cwd=None):
    return subprocess.check_output([str(part) for part in cmd], cwd=cwd, text=True).strip()


def gh(*args):
    return output(["gh", *args])


def gradle(tasks):
    if os.name == "nt":
        return ["cmd", "/c", "gradlew.bat", "--console=plain", *tasks]
    return ["bash", "./gradlew", "--console=plain", *tasks]


def tool(path, *args):
    if os.name == "nt" and path.suffix.lower() == ".bat":
        return ["cmd", "/c", str(path), *args]
    return [str(path), *args]


def sdk_dir():
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(key)
        if value and Path(value).is_dir():
            return Path(value)
    local_props = ANDROID / "local.properties"
    if local_props.exists():
        for line in local_props.read_text(encoding="utf-8").splitlines():
            if line.strip().startswith("sdk.dir="):
                value = line.split("=", 1)[1].strip().replace("\\\\", "/")
                if Path(value).is_dir():
                    return Path(value)
    candidates = [
        Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk",
        Path.home() / "Android" / "Sdk",
    ]
    for candidate in candidates:
        if candidate.is_dir():
            return candidate
    raise SystemExit("找不到 Android SDK（ANDROID_HOME / local.properties）")


def build_tool(name):
    build_tools = sdk_dir() / "build-tools"
    versions = sorted(
        (path for path in build_tools.iterdir() if path.is_dir()),
        key=lambda path: [int(part) if part.isdigit() else part
                          for part in re.split(r"[.-]", path.name)],
    )
    for directory in reversed(versions):
        for candidate in (directory / name, directory / f"{name}.bat",
                          directory / f"{name}.exe"):
            if candidate.exists():
                return candidate
    raise SystemExit(f"找不到 {name}（build-tools）")


def read_version():
    text = (ANDROID / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    code = re.search(r"versionCode\s*=\s*(\d+)", text)
    name = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    if not code or not name:
        raise SystemExit("无法从 build.gradle.kts 读取版本号")
    return int(code.group(1)), name.group(1)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            block = handle.read(1024 * 1024)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def cert_sha256(apk):
    apksigner = build_tool("apksigner")
    result = subprocess.run(tool(apksigner, "verify", "--print-certs", str(apk)),
                            capture_output=True, text=True)
    match = re.search(r"certificate SHA-256 digest:\s*([0-9a-fA-F]+)",
                      result.stdout + result.stderr)
    if result.returncode != 0 or not match:
        raise SystemExit("apksigner 校验失败：\n" + result.stdout + result.stderr)
    return match.group(1).lower()


def apk_badging(apk):
    aapt = build_tool("aapt")
    result = subprocess.run(tool(aapt, "dump", "badging", str(apk)),
                            capture_output=True, text=True)
    text = result.stdout + result.stderr
    code = re.search(r"versionCode='(\d+)'", text)
    name = re.search(r"versionName='([^']+)'", text)
    # aapt 在 Windows 上可能因图标告警返回非零，但版本行仍然有效
    if not code or not name:
        raise SystemExit("无法读取 APK 版本信息：\n" + text[:1500])
    return int(code.group(1)), name.group(1)


def fetch_manifest():
    url = f"https://api.github.com/repos/{RELEASE_REPO}/contents/update_manifest.json"
    request = urllib.request.Request(url, headers={
        "Accept": "application/vnd.github.raw+json",
        "User-Agent": "GoodGYM-release",
    })
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return json.loads(response.read().decode("utf-8"))
    except Exception:
        # 未认证 API 可能限流；退回 gh 的认证请求
        body = output(["gh", "api", "-H",
                       "Accept: application/vnd.github.raw+json", url])
        return json.loads(body)


def desktop_python():
    candidates = [
        ROOT / ".venv" / "Scripts" / "python.exe",
        ROOT / ".venv" / "bin" / "python",
    ]
    for candidate in candidates:
        if candidate.exists():
            return candidate
    return Path(sys.executable)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--notes-file", type=Path,
                        help="release notes / manifest changelog")
    parser.add_argument("--notes", help="inline release notes")
    parser.add_argument("--no-publish", action="store_true",
                        help="build and verify only")
    parser.add_argument("--skip-tests", action="store_true")
    parser.add_argument("--allow-dirty", action="store_true")
    args = parser.parse_args()

    code, name = read_version()
    log(f"version = {name} ({code})")

    if not args.no_publish:
        if not args.allow_dirty and output(["git", "status", "--porcelain"], cwd=ROOT):
            raise SystemExit("工作区不干净；提交后再发版，或使用 --allow-dirty")
        notes = args.notes
        if args.notes_file:
            notes = args.notes_file.read_text(encoding="utf-8")
        if not notes or not notes.strip():
            raise SystemExit("发布需要 --notes-file 或 --notes")

    if not args.skip_tests:
        python = desktop_python()
        log(f"desktop tests with {python}")
        run([python, "tests/test_situp_gates.py"], cwd=ROOT)
        run([python, "tests/test_pose_quality.py"], cwd=ROOT)
        log("android unit tests")
        run(gradle([":app:testDebugUnitTest"]), cwd=ANDROID)

    log("build signed release APK")
    run(gradle([":app:assembleRelease"]), cwd=ANDROID)
    if not APK_REL.exists():
        raise SystemExit(f"未生成 {APK_REL}")

    expected_cert = CERT_FILE.read_text(encoding="utf-8").strip().lower()
    actual_cert = cert_sha256(APK_REL)
    if actual_cert != expected_cert:
        raise SystemExit(f"签名证书不一致：{actual_cert} != {expected_cert}")
    apk_code, apk_name = apk_badging(APK_REL)
    if (apk_code, apk_name) != (code, name):
        raise SystemExit(f"APK 版本 {apk_name}({apk_code}) 与 Gradle 不一致")
    digest = sha256_file(APK_REL)
    size = APK_REL.stat().st_size
    log(f"APK {size} bytes  sha256={digest}  cert={actual_cert}")

    if args.no_publish:
        log("NO_PUBLISH: build and verification complete")
        return

    tag = f"v{name}"
    probe = subprocess.run(["gh", "release", "view", tag, "-R", RELEASE_REPO],
                           capture_output=True, text=True)
    if probe.returncode == 0:
        raise SystemExit(f"release {tag} 已存在，未做任何发布")

    with tempfile.TemporaryDirectory(prefix="goodgym-release-") as temp:
        temp_path = Path(temp)
        asset = temp_path / f"goodgym-cam-{name}.apk"
        shutil.copy2(APK_REL, asset)
        notes_path = temp_path / "notes.md"
        notes_path.write_text(notes, encoding="utf-8")

        log(f"create release {tag}")
        run(["gh", "release", "create", tag, asset, "-R", RELEASE_REPO,
             "--title", tag, "--notes-file", notes_path])

        apk_url = (f"https://github.com/{RELEASE_REPO}/releases/download/"
                   f"{tag}/goodgym-cam-{name}.apk")
        manifest = {
            "versionCode": code,
            "versionName": name,
            "apkUrl": apk_url,
            "mirrors": ["https://gh-proxy.com/" + apk_url],
            "changelog": notes.strip(),
            "sha256": digest,
        }
        raw = json.dumps(manifest, ensure_ascii=False, indent=2).encode("utf-8")
        payload = {
            "message": f"chore: update manifest to {tag}",
            "content": base64.b64encode(raw).decode("ascii"),
            "branch": "main",
        }
        old_sha = gh("api", f"repos/{RELEASE_REPO}/contents/update_manifest.json",
                     "--jq", ".sha")
        payload["sha"] = old_sha
        payload_path = temp_path / "manifest-payload.json"
        payload_path.write_text(json.dumps(payload), encoding="utf-8")
        log("update update_manifest.json")
        run(["gh", "api", "-X", "PUT",
             f"repos/{RELEASE_REPO}/contents/update_manifest.json",
             "--input", payload_path])

        log("verify manifest")
        remote = fetch_manifest()
        wanted = (code, name, digest)
        have = (remote.get("versionCode"), remote.get("versionName"),
                remote.get("sha256"))
        if have != wanted:
            raise SystemExit(f"远端清单不一致：{have} != {wanted}")

        log("verify release asset")
        verify_dir = temp_path / "downloaded"
        verify_dir.mkdir()
        run(["gh", "release", "download", tag, "-R", RELEASE_REPO,
             "-p", "*.apk", "-D", verify_dir, "--clobber"])
        downloaded = next(verify_dir.glob("*.apk"))
        if sha256_file(downloaded) != digest or downloaded.stat().st_size != size:
            raise SystemExit("下载回来的资产校验失败")
        log(f"OK release {tag} published and verified")


if __name__ == "__main__":
    main()
