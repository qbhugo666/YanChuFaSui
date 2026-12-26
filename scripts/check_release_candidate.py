"""Check the actual APK selected for upload, including same-version rebuilds.

Run after assembleRelease and apksigner verify. The release build currently
keeps class names. Update these checks deliberately if obfuscation is enabled.
"""
import argparse
import hashlib
import json
import re
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "app/build/outputs/apk/release"
REQUIRED = (
    "LabMenuMemory", "LabMenuJourney", "LabSettingsMenus",
    "CapsuleCapture", "IslandBar$CapsuleRow", "CapsuleWave",
    "EndpointInput", "CommandMatcher$PinyinQuery",
)
DEBUG_ONLY = ("TestAudioSink", "WavJournal")


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def verify(candidate):
    info = json.loads((OUT / "output-metadata.json").read_text(encoding="utf-8"))
    element, = info["elements"]
    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    if info["variantName"] != "release" or info["applicationId"] != "com.voicecontrol.app":
        raise SystemExit("Unexpected variant or application ID")
    for key in ("versionName", "versionCode"):
        value = re.escape(json.dumps(element[key]))
        if not re.search(rf"^\s*{key}\s*=\s*{value}\s*$", gradle, re.MULTILINE):
            raise SystemExit(f"Stale Gradle output: {key}")

    with ZipFile(candidate) as apk:
        dex = [apk.read(name) for name in apk.namelist()
               if re.fullmatch(r"classes\d*\.dex", name)]
        if any(Path(name).suffix.lower() in {".wav", ".pcm", ".m4a", ".mp3", ".jks", ".keystore"}
               for name in apk.namelist()):
            raise SystemExit("Unexpected recording or signing material")
    for name in REQUIRED + DEBUG_ONLY:
        descriptor = f"Lcom/voicecontrol/app/{name};".encode()
        if any(descriptor in d for d in dex) != (name in REQUIRED):
            raise SystemExit(f"Wrong release contents: {name}")
    if not any(b"@menu-steps-v1" in d for d in dex):
        raise SystemExit("Missing verified menu storage")

    sha = digest(candidate)
    if sha != digest(OUT / element["outputFile"]):
        raise SystemExit("Candidate differs from the fresh release build")
    if candidate.name != f"VoiceControl-v{element['versionName']}.apk":
        raise SystemExit("Wrong public filename")
    expected = f"{sha}  {candidate.name}"
    if candidate.with_name("SHA256SUMS.txt").read_text(encoding="utf-8").strip() != expected:
        raise SystemExit("Checksum file does not match the candidate")
    print(f"Verified code {element['versionCode']}, {candidate.stat().st_size} bytes")
    print(expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    verify(parser.parse_args().apk)
