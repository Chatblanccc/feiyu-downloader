#!/usr/bin/env python3
"""Create a source archive matching the signed application's build snapshot."""
import argparse
import hashlib
import json
from pathlib import Path
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "outputs"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output-dir', type=Path, default=OUTPUT)
    parser.add_argument('--validation-dir', type=Path, help='Location of the frozen source-snapshot from build-app.py')
    options = parser.parse_args()
    output = options.output_dir.expanduser().absolute()
    resources = output / "飞羽下载.app/Contents/Resources"
    manifest_path = resources / "source-manifest.json"
    manifest = json.loads(manifest_path.read_text())
    version = manifest["version"]
    validation = options.validation_dir.expanduser().absolute() if options.validation_dir else ROOT / "work/validation" / ("v" + version)
    snapshot = validation / "source-snapshot"
    sources = {}
    for name, expected in manifest["files"].items():
        path = snapshot / name
        if snapshot not in path.resolve().parents or hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            raise SystemExit("Build snapshot mismatch: " + name)
        sources[name] = path
    sources["source-manifest.json"] = manifest_path
    sources["LICENSE"] = snapshot / "LICENSE"
    sources["THIRD_PARTY_NOTICES.md"] = ROOT / "THIRD_PARTY_NOTICES.md"
    sources["updates/macos/public-key.txt"] = ROOT / "updates/macos/public-key.txt"
    for path in (resources / "Licenses").iterdir():
        if path.is_file():
            sources["ThirdPartyNotices/" + path.name] = path
    sources["ThirdPartyNotices/tools-manifest.json"] = resources / "tools-manifest.json"
    ffmpeg = ROOT / "work/ffmpeg-build/ffmpeg-9.0.2.tar.xz"
    destination = output / f"FeiyuDownload-{version}-macOS-Source.zip"
    with tempfile.TemporaryDirectory(dir=output) as temporary:
        candidate = Path(temporary) / destination.name
        with zipfile.ZipFile(candidate, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, path in sorted(sources.items()):
                archive.write(path, name)
            archive.write(ffmpeg, "ThirdPartySources/" + ffmpeg.name, compress_type=zipfile.ZIP_STORED)
        with zipfile.ZipFile(candidate) as archive:
            if archive.testzip() is not None:
                raise SystemExit("Source archive integrity check failed")
        candidate.replace(destination)
    print("SOURCE_READY", destination)


if __name__ == "__main__":
    main()
