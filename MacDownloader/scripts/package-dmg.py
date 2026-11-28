#!/usr/bin/env python3
"""Verify the built Mac application and create the drag-to-Applications installer."""
import argparse
import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
PROJECT = ROOT / "MacDownloader"
OUTPUT = ROOT / "outputs"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output-dir', type=Path, default=OUTPUT)
    output = parser.parse_args().output_dir.expanduser().absolute()
    release = json.loads((PROJECT / "Release.json").read_text())
    app = output / "飞羽下载.app"
    with (app / "Contents/Info.plist").open("rb") as stream:
        info = plistlib.load(stream)
    if (info["CFBundleIdentifier"] != "io.feather.videodownloader"
            or info["CFBundleShortVersionString"] != release["version"]
            or info["CFBundleVersion"] != release["build"]):
        raise SystemExit("Built application identity or version does not match Release.json")
    subprocess.run(["codesign", "--verify", "--deep", "--strict", app], check=True)
    installer = output / f"FeiyuDownload-{release['version']}-macOS-arm64.dmg"
    with tempfile.TemporaryDirectory(dir=output) as temporary:
        directory = Path(temporary)
        profile = directory / "profile"
        profile.mkdir()
        env = {**os.environ, "FEATHER_TEST_DATA": str(profile)}
        executable = app / "Contents/MacOS/FeatherApp"
        for check in ("--smoke-test", "--ui-lifecycle-test", "--history-deletion-test"):
            subprocess.run([executable, check], env=env, timeout=120, check=True)
        stage = directory / "installer"
        stage.mkdir()
        subprocess.run(["ditto", app, stage / app.name], check=True)
        (stage / "Applications").symlink_to("/Applications")
        shutil.copy2(PROJECT / "Resources/使用说明.txt", stage)
        candidate = directory / installer.name
        subprocess.run(["hdiutil", "create", "-volname", "飞羽下载", "-srcfolder", stage,
                        "-format", "UDZO", candidate], check=True)
        subprocess.run(["hdiutil", "verify", candidate], check=True)
        candidate.replace(installer)
    print("DMG_READY", installer)


if __name__ == "__main__":
    main()
