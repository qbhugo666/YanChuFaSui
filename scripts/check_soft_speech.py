"""Compare input levels on local labelled recordings, with no network or device.

Use after :app:compileDebugUnitTestKotlin. Record a --save baseline, then replay
the same command with --compare. Reports contain hashes and decision categories,
never audio, file paths, recognized text or personal voice features.

This measures isolated raw phrases through VAD, a second listen where applicable,
and simulated routing. It deliberately does not inject pre-cut VAD output. A gain
change is not a new human recording. Use check_recorded_commands.py --continuous
separately for natural conversations, background sound and neighbouring commands.

Example (use a private directory for both JSON files):
    python -B scripts/check_soft_speech.py FIRST.html SECOND.html --save BEFORE.json
    python -B scripts/check_soft_speech.py FIRST.html SECOND.html --compare BEFORE.json --save AFTER.json
    python -B scripts/check_soft_speech.py FIRST.html SECOND.html --loss 24 --quiet-room ARCHIVE
    python -B scripts/check_soft_speech.py --quiet-only ARCHIVE

Use VOICECONTROL_ORIGINAL_GRAPH=1 for a pre-cue baseline, then unset it for
the generated model. Keep matching compiled classes for each run.

An initial capture with wrong actions is saved, then exits nonzero for review.
Comparison fails for lost successes and changed wrong actions even if totals rise.
"""
import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
import hashlib
from itertools import islice
import json
import os
from pathlib import Path
import subprocess
import wave

import numpy as np
from scipy.signal import lfilter

from check_command_audio import Replay, ROOT, classpath, sh
from check_recorded_commands import load_audio, read_manifest, recording_path, scenario
from collect_test_audio import check_wav, sample_info


@dataclass(frozen=True)
class Item:
    uid: str
    expected: str
    raw: np.ndarray
    training: bool
    media: bool
    flags: tuple


def labelled(reports):
    """One genuine recording per label. A daily clip retested with --playback is not a new sample."""
    seen = {}
    simulated = {}
    for report in reports:
        folder = report.resolve().parent
        for case in read_manifest(report):
            path = recording_path(folder, case)
            info = sample_info(path.name)
            if not info:
                raise ValueError("Expected an original test WAV filename")
            media = info[3] == "media"
            flags, expected = scenario(case["expected"], case.get("playback", False))
            if case.get("goal", expected) != expected:
                raise ValueError("Marked action does not match the simulated screen")
            uid = case["sha256"]
            if media != ("--playback" in flags):
                simulated[uid] = expected  # covered by the original tool with a different page context
                continue
            if uid in seen:
                raise ValueError("Repeated original recording")
            seen[uid] = expected
            load_audio(folder, case)  # verify the approved stereo span, including 160 ms before VAD
            with wave.open(str(path), "rb") as wav:
                wav.setpos(case["startFrame"] - 2560)
                raw = np.frombuffer(wav.readframes(2560 + case["frames"]), "<i2").reshape(-1, 2)[:, 0]
            yield Item(uid, expected, raw, bool(case.get("reference")), media, flags)
    if any(seen.get(uid) != expected for uid, expected in simulated.items()):
        raise ValueError("A simulated playback entry has no corresponding original")


def quiet_windows(folder, seconds=4):
    """Pick actual low-level audio before any recognition. It may still contain human speech."""
    if seconds not in (2, 4):
        raise ValueError("Expected a two-second probe or four-second mixing window")
    frames = seconds * 16000
    folder = folder.resolve(strict=True)
    for path in sorted(folder.rglob("*_daily.wav")):
        if not path.resolve().is_relative_to(folder) or not sample_info(path.name):
            continue
        if not path.name[:2].isdigit() or int(path.name[:2]) >= 6:
            continue
        check_wav(path)
        with wave.open(str(path), "rb") as wav:
            while len(data := wav.readframes(frames)) == frames * 4:
                window = np.frombuffer(data, "<i2").reshape(-1, 2)[:, 0].astype("f") / 32768
                peak_rms = np.sqrt((window.reshape(-1, 320) ** 2).mean(axis=1)).max()
                if np.mean(window == 0) < .95 and peak_rms < 10 ** (-58 / 20):
                    yield window


def quiet_probes(folder):
    """Check unexpected actions after a swipe. A trigger needs human review, not automatic labelling."""
    seen = set()
    for window in quiet_windows(folder, seconds=2):
        raw = np.rint(window * 32768).astype("<i2")
        uid = hashlib.sha256(raw.tobytes()).hexdigest()
        if uid not in seen:
            seen.add(uid)
            yield Item(uid, "-", raw, False, False, ("--labels", "--after-swipe"))


def prepare(raw, gain, loss, frame, room=None):
    """Mirror VoiceService's left-channel gain and DC filter once, before speech detection."""
    if not 0 <= loss <= 80 or raw.dtype != np.dtype("<i2") or not raw.size:
        raise ValueError("Expected signed 16-bit audio and nonnegative attenuation up to 80 dB")
    if loss:
        raw = np.rint(raw.astype(float) * 10 ** (-loss / 20)).astype("<i2")
    signal = raw.astype("f") / 32768
    if room is None:
        pcm = np.pad(signal, (16000, 16000 + (-len(raw)-32000) % frame))
    else:
        if 16000 + len(signal) > len(room) or len(room) % frame:
            raise ValueError("The room window cannot hold this labelled span")
        pcm = room.copy()
        pcm[16000:16000 + len(signal)] += signal
    return lfilter([.962, -.962], [1, -.962], pcm * gain).clip(-1, 1).astype("f")


class Probe(Replay):
    legacy_endpoint = False

    def decode(self, samples):
        self.calls += 1
        return super().decode(samples)

    def route(self, phrase, primary_size, check, primary=None):
        self.primary |= primary_size > 0
        return super().route(phrase, primary_size, check, primary)

    def reject_filler(self, phrase, samples):
        self.primary = True
        return super().reject_filler(phrase, samples)

    def test(self, item, loss, room=None):
        self.calls = 0
        self.primary = False
        samples = prepare(item.raw, self.gain, loss, self.frame, room)
        _, chosen, _ = self.run_pcm(samples, baseline=self.legacy_endpoint)
        result = "matched" if item.expected == chosen else "missed" if chosen == "-" else "wrong"
        row = dict(result=result, primary=self.primary, decodes=self.calls, negative=item.expected == "-",
                   reference=item.training, media=item.media)
        if result == "wrong":
            # Different wrong actions on the same clip must not look like an unchanged result.
            row["wrong_action"] = hashlib.sha256(chosen.encode()).hexdigest()
        return row


def scores(rows):
    tally = Counter()
    for row in rows:
        if row["negative"]:
            tally["negative"] += 1
            tally["unexpected"] += int(row["result"] != "matched")
            continue
        tally["commands"] += 1
        tally[row["result"]] += 1
        tally["no_decode"] += int(not row["decodes"])
        tally["primary_absent"] += int(not row["primary"])
        tally["soft_hits"] += int(not row["primary"] and row["result"] == "matched")
    return dict(tally)


def compare(before, current):
    if before["conditions"] != current["conditions"] or before["cases"].keys() != current["cases"].keys():
        raise ValueError("Different source clips, test configuration, model or profile")
    lost, gained, wrong = [], [], []
    for key, new in current["cases"].items():
        old = before["cases"][key]
        if old["result"] == "matched" and new["result"] != "matched":
            lost.append(key)
        if old["result"] != "matched" and new["result"] == "matched":
            earned = "primary absent" if not old["primary"] else "primary present"
            gained.append((key, earned))
        if new["result"] == "wrong" and (old["result"] != "wrong" or
                                         new["wrong_action"] != old["wrong_action"]):
            wrong.append(key)
    return lost, gained, wrong


def digest(path):
    sha = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            sha.update(block)
    return sha.hexdigest()


def decoder_id(files):
    # Decoder changes are expected between runs, never within one run.
    return [{"file": p.name, "sha256": digest(p)} for p in files]


def run(args):
    cp = classpath().split(os.pathsep)
    if args.classes:
        cp[:2] = [str((args.classes / sub).resolve(strict=True)) for sub in ("debug", "debugUnitTest")]
    env = os.environ.copy()
    env.pop("VOICECONTROL_REFERENCE", None)
    if args.reference:
        env["VOICECONTROL_REFERENCE"] = str(args.reference.resolve(strict=True))
    clips = list(islice(quiet_probes(args.quiet_only), 128)) if args.quiet_only else list(labelled(args.report))
    rooms = []
    if args.quiet_room:
        rooms = list(islice(quiet_windows(args.quiet_room), 32))
        if not rooms:
            raise ValueError("No quiet, nonzero four-second overnight windows found")
        clips = [c for c in clips if not c.media]
        print("Mixing room audio at its original level. Eligible windows", len(rooms))
    if not clips:
        raise ValueError("No approved original samples")
    conditions = dict(format=1, sherpa=sh.__version__,
                      reference=digest(args.reference) if args.reference else None,
                      corpus=sorted((c.uid + str((c.expected, c.flags, c.training))) for c in clips),
                      assets=[digest(ROOT / "app/src/main/assets" / name)
                              for name in ("silero_vad.onnx", "sensevoice.int8.onnx", "tokens.txt")])
    if rooms:
        conditions["rooms"] = [hashlib.sha256(pcm.tobytes()).hexdigest() for pcm in rooms]
    rows = {}
    decoder = None
    by_flags = defaultdict(list)
    for clip in clips:
        by_flags[clip.flags].append(clip)
    for level in args.levels:
        for flags, cases in by_flags.items():
            cmd = ["java", "-cp", os.pathsep.join(cp), "com.voicecontrol.app.CommandReplay", str(level), *flags]
            with subprocess.Popen(cmd, cwd=ROOT, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
                try:
                    engine = Probe(proc)
                    # Archived JVMs before EndpointInput have no opcode 7. A current build must use it.
                    engine.legacy_endpoint = bool(args.classes and not (
                        args.classes / "debug/com/voicecontrol/app/EndpointInput.class").is_file())
                    if decoder is None:
                        decoder = decoder_id(engine.model_files)
                    for loss in args.loss:
                        for case in cases:
                            key = f"{level}/{loss}/{case.uid}"
                            room = rooms[int(case.uid[:16], 16) % len(rooms)] if rooms else None
                            rows[key] = engine.test(case, loss, room)
                            if args.details and rows[key]["result"] == "wrong":
                                print("Wrong action", key[:18], rows[key]["wrong_action"][:12], flush=True)
                finally:
                    proc.stdin.close()
                if proc.wait():
                    raise RuntimeError("Replay JVM failed")
        for loss in args.loss:
            batch = [r for k, r in rows.items() if k.startswith(f"{level}/{loss}/")]
            print(f"Level {level}, loss {loss} dB", scores(batch), flush=True)
            if args.reference:
                print("Not reference clips", scores(r for r in batch if not r["reference"]), flush=True)
    if decoder_id(engine.model_files) != decoder:
        raise RuntimeError("Decoder changed during replay. Use one completed build for each run.")
    return dict(conditions=conditions, decoder=decoder, cases=rows)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("report", nargs="*", type=Path)
    p.add_argument("--reference", type=Path, help="Include an explicit local reference. Defaults to generic behaviour.")
    p.add_argument("--classes", type=Path, help="Optional snapshot containing debug and debugUnitTest classes")
    p.add_argument("--levels", type=int, choices=range(1, 11), nargs="+", default=[5, 8])
    p.add_argument("--loss", type=int, nargs="+", help="0 = original, positive dB = synthetic loss")
    p.add_argument("--save", type=Path, help="Create a local result, never overwrite an existing file")
    p.add_argument("--compare", type=Path, help="Fail for every lost success or new wrong action")
    p.add_argument("--details", action="store_true", help="Print IDs of clips and wrong actions, not words")
    p.add_argument("--quiet-room", type=Path,
                   help="Mix ordinary recordings with unattenuated quiet overnight clips from this archive")
    p.add_argument("--quiet-only", type=Path,
                   help="Check up to 128 distinct overnight windows at original level. Inspect any trigger.")
    args = p.parse_args()
    if args.quiet_only:
        if args.report or args.quiet_room or args.loss not in (None, [0]):
            p.error("--quiet-only uses just the unmodified archive, without labelled reports or loss")
        args.loss = [0]
    elif not args.report:
        p.error("Supply labelled reports or --quiet-only ARCHIVE")
    elif args.loss is None:
        args.loss = [0, 12, 24, 36]
    if len(set(args.levels)) != len(args.levels) or len(set(args.loss)) != len(args.loss):
        p.error("Each level and attenuation must appear once")
    if any(not 0 <= loss <= 80 for loss in args.loss):
        p.error("Loss must be from 0 to 80 dB")
    if args.save and args.save.exists():
        p.error("Refusing to overwrite a saved comparison")
    baseline = json.loads(args.compare.read_text(encoding="utf-8")) if args.compare else None
    actual = run(args)
    if args.save:
        with args.save.open("x", encoding="utf-8") as out:
            json.dump(actual, out, ensure_ascii=True, sort_keys=True)
    if baseline:
        lost, gained, wrong = compare(baseline, actual)
        print("Gained", len(gained), dict(Counter(group for _, group in gained)))
        print("Lost", len(lost), "new wrong", len(wrong))
        if lost or wrong:
            print("Changed cases", [key[:18] for key in sorted(set(lost + wrong))])
            raise SystemExit(1)
    elif any(row["result"] == "wrong" for row in actual["cases"].values()):
        raise SystemExit("Review unexpected actions before accepting this baseline")


if __name__ == "__main__":
    main()
