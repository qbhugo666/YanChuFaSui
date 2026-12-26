"""Compare each built-in synthetic speech probe against a frozen, reviewed baseline.

Run after :app:compileDebugUnitTestKotlin with the same dependencies as check_command_audio.
No device, network, user data or recorded speech. No automatic re-baselining.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent


def compare(spec, rows, level=8):
    # Reject a stale or reduced corpus instead of reporting a misleading percentage.
    keys = [(word, db) for word, _, db, *_ in rows]
    fingerprint = "\n".join(f"{w}\t{goal}\t{db}" for w, goal, db, *_ in rows)
    if (len(set(keys)) != len(rows) or len(rows) != spec["cases"] or
            hashlib.sha256(fingerprint.encode()).hexdigest() != spec["spec"]):
        raise ValueError("Speech corpus changed. Review the word, action and level list first.")
    # Keep independent per-utterance results for the default and high settings.
    # The same clips and actions are required at both levels.
    if level not in (5, 8):
        raise ValueError("No frozen baseline for this sensitivity")
    reference = spec["level5"] if level == 5 else spec
    exceptions = {(w, int(db)): "-" for db, words in reference["missed"].items() for w in words}
    exceptions.update({(w, db): a for w, db, a in reference["wrong"]})
    if not exceptions.keys() <= set(keys):
        raise ValueError("Baseline contains unknown samples")
    correct = wrong = missed = 0
    regressions = []
    for word, expected, db, _, plan, *_ in rows:
        before = exceptions.get((word, db), expected)
        if plan == expected:
            correct += 1
            continue
        if plan == "-":
            missed += 1
        else:
            wrong += 1
        # A wrong count, direction, gesture, extra dispatch or new false positive fails.
        if before == expected or plan != "-" and plan != before:
            regressions.append((word, db, expected, before, plan))
    return (correct, wrong, missed), regressions


def run(flags):
    out = subprocess.run([sys.executable, str(HERE / "check_command_audio.py"), *flags],
                         cwd=HERE.parent, env={**os.environ, "PYTHONIOENCODING": "utf-8"},
                         check=True, stdout=subprocess.PIPE, encoding="utf8").stdout
    return out


def main():
    specs = json.loads((HERE / "speech_baseline.json").read_text(encoding="utf8"))
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", nargs="+", choices=[*specs, "ambient", "gated"])
    parser.add_argument("--levels", nargs="+", type=int, choices=[5, 8], default=[5, 8])
    args = parser.parse_args()
    failures = []
    for level in args.levels:
        flags = ["--level", str(level)]
        for name in args.suite or [*specs, "ambient", "gated"]:
            if name == "gated":
                print(level, run([*flags, "--gated-silence"]).strip(), flush=True)
                continue
            if name == "ambient":
                print(level, run([*flags, "--ambient", "--db", "-24", "-48", "-60", "-70"]).strip(), flush=True)
                continue
            spec = specs[name]
            output = run([*flags, *spec["flags"], "--db", *map(str, spec["db"]), "--details"])
            rows = json.loads(output.split("details ", 1)[1])
            counts, lost = compare(spec, rows, level)
            print(level, name, "correct / wrong / missed", *counts, "regressions", len(lost), flush=True)
            failures.extend((level, name, *row) for row in lost)
    if failures:
        for row in failures:
            print("level / suite / phrase / dB / expected / previous / current:", *row)
        raise SystemExit(1)


if __name__ == "__main__":
    main()
