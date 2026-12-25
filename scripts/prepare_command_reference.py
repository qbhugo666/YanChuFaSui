"""Make a private, local command reference from hand-checked recordings only.

An --examples group is a local report followed by its explicitly approved zero-based
manifest indices. Input is read via the replay tool (SHA, rate, format and bounds).
No WAV, transcript or path goes into the result. Never add the result to an APK.
"""
import argparse
import hashlib
from pathlib import Path
import struct
import subprocess

from check_recorded_commands import read_manifest, load_audio, classpath, ROOT

TAGS = {"重置": "RESET", "双击": "DOUBLE", "清空": "CLEAR", "删除": "DELETE",
        "重复一次": "ONCE", "重复两次": "TWICE", "重复三次": "THREE"}


def selected(report, indices):
    cases = read_manifest(report)
    for index in indices:
        if not 0 <= index < len(cases):
            raise ValueError("Unknown reference")
        row = cases[index]
        if row.get("simulation") or row["expected"] not in TAGS or row.get("reference") is False:
            raise ValueError("Only approved, original commands can be enrolled")
        if "after" in row and row["after"] != row.get("goal"):
            raise ValueError("Keep failed cases out of enrollment")
        samples, start, n = load_audio(report.parent, row)
        yield TAGS[row["expected"]], samples[start:start + n]


def build(groups):
    samples = []
    seen = set()
    for report, *indices in groups:
        for tag, sound in selected(Path(report).resolve(), map(int, indices)):
            data = sound.astype(">f").tobytes()
            key = hashlib.sha256(data).digest()
            if key in seen:
                raise ValueError("Same utterance selected more than once")
            seen.add(key)
            samples.append(struct.pack(">H", len(tag)) + tag.encode("ascii") +
                           struct.pack(">i", len(sound)) + data)
    if not 1 <= len(samples) <= 32:
        raise ValueError("Select 1 to 32 approved utterances")
    blob = subprocess.run(["java", "-cp", classpath(), "com.voicecontrol.app.VoiceReferenceBuilder"],
                          input=bytes([len(samples)]) + b"".join(samples), stdout=subprocess.PIPE,
                          cwd=ROOT, check=True).stdout
    if not blob.startswith(b"VCA1") or hashlib.sha256(blob[:-32]).digest() != blob[-32:]:
        raise ValueError("Invalid output")
    return blob


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--examples", nargs="+", action="append", required=True)
    p.add_argument("--output", type=Path, required=True)
    args = p.parse_args()
    dest = args.output.resolve()
    if dest.is_relative_to(ROOT.resolve()):
        raise ValueError("Use a private directory outside the repository")
    blob = build(args.examples)
    dest.parent.mkdir(parents=True, exist_ok=True)
    with dest.open("xb") as file:
        file.write(blob)
    print("Reference utterances / bytes:", blob[4], len(blob))


if __name__ == "__main__":
    main()
