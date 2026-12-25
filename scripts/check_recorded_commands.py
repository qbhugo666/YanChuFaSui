"""Local regression using approved, labelled spans in a VoiceSamples HTML report.

Run after :app:compileDebugUnitTestKotlin using the APK's sherpa-onnx version.
No device, training, network or UI actions. By default print counts, never transcripts.
Default to the original VAD spans. --continuous reruns segmentation on each complete WAV.
"""
import argparse
from collections import Counter, defaultdict
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time
import wave

import numpy as np
from check_command_audio import Replay, ROOT, classpath, sh


def read_manifest(path):
    marker = 'id="validation-cases" type="application/json">'
    text = path.read_text(encoding="utf-8").split(marker, 1)
    if len(text) != 2:
        raise ValueError("Expected a local report with labelled WAV offsets")
    manifest, _ = json.JSONDecoder().raw_decode(text[1])
    if manifest["rate"] != 16000 or manifest["earlyFrames"] != 2560:
        raise ValueError("Unexpected recording format")
    return manifest["cases"]


def recording_path(folder, case):
    path = (folder / case["file"]).resolve()
    if not path.is_relative_to(folder) or path.suffix.lower() != ".wav":
        raise ValueError("The recording must be in the report folder")
    return path


def load_audio(folder, case):
    path = recording_path(folder, case)
    start, n = case["startFrame"], case["frames"]
    if not (start >= 2560 and 0 < n <= 8 * 16000):
        raise ValueError("Invalid sample range")
    lead = min(start, 12800)
    with wave.open(str(path), "rb") as wav:
        if wav.getparams()[:3] != (2, 2, 16000):
            raise ValueError("Expected stereo 16-bit 16 kHz PCM")
        wav.setpos(start - lead)
        pcm = wav.readframes(lead + n + 1600)
    span = pcm[4 * (lead - 2560):4 * (lead + n)]
    if len(span) != 4 * (2560 + n) or hashlib.sha256(span).hexdigest() != case["sha256"]:
        raise ValueError("Label and audio mismatch")
    return np.frombuffer(pcm, "<i2").reshape(-1, 2)[:, 1].astype("f") / 32768, lead, n


# These are simulated page conditions, not evidence of what the app actually clicked.
def scenario(word, playback=False):
    flags, action = _page(word)
    if type(playback) is not bool:
        raise ValueError("A recording must explicitly mark playback as true or false")
    return ((*flags, "--playback") if playback else flags), action


def _page(word):
    if word in ("下一个", "发送"):
        return ("--target=" + word,), "tap_text"
    if word == "重置":
        return ("--labels", "--final-reminder"), "reset_round"
    if word in ("双击", "向右滑动", "向左滑动", "向上滑动", "向下滑动", "最近任务"):
        return ("--labels",), {
            "双击": "double_tap", "向右滑动": "swipe_right", "向左滑动": "swipe_left",
            "向上滑动": "swipe_up", "向下滑动": "swipe_down", "最近任务": "open_recents",
        }[word]
    if word in ("删除", "清空", "清空输入框", "长按", "锁屏"):
        return (), {"删除": "text_delete", "清空": "text_clear", "清空输入框": "text_clear",
                    "长按": "long_press", "锁屏": "lock_screen"}[word]
    return ("--labels", "--after-swipe"), {
        "点击三": "tap_number:3", "点击四": "tap_number:4", "十二": "tap_number:12",
        "重复一次": "repeat:1", "重复两次": "repeat:2", "重复三次": "repeat:3", None: "-"
    }[word]


class TimedReplay(Replay):
    def decode(self, samples):
        start = time.perf_counter()
        text = super().decode(samples)
        self.times_ms.append(1000 * (time.perf_counter() - start))
        return text

    def replay(self, samples, lead, n):
        self.stdin.write(b"\0")
        frames = np.pad(samples, (0, -len(samples) % self.frame)).reshape(-1, self.frame)
        for j, frame in enumerate(frames):
            # Recreate a single VAD delivery. The Android decision code chooses any second slice.
            flags = 1 if j == len(frames) - 1 else 2
            self.stdin.write(bytes((1, flags)) + frame.astype(">f").tobytes())
            self.stdin.flush()
            if len(self.stdout.read(1)) != 1:
                raise RuntimeError("JVM stopped during replay")
        self.times_ms = []
        primary = samples[lead:lead+n]
        first = self.decode(primary)
        if self.reject_filler(first, primary):
            return "-", first
        check = sh.VoiceActivityDetector(self.cfg, buffer_size_in_seconds=15)
        _, _, plan = self.route(first, n, check, (lead, primary))
        return plan, first


def aligned_action(case, decisions):
    # Boundaries move when replaying a complete recording. Never select by the
    # transcript or the desired action, and do not treat split/merged clips as hits.
    a = case["startFrame"]
    b = a + case["frames"]
    matches = [action for start, end, action in decisions
               if 4 * (min(b, end) - max(a, start)) >= 3 * (max(b, end) - min(a, start))]
    return matches[0] if len(matches) == 1 else None


class ContinuousReplay(Replay):
    def route(self, phrase, primary_size, check, primary=None):
        answer = super().route(phrase, primary_size, check, primary)
        if primary is not None:
            start = primary[0]
            self.decisions.append((start, start + primary_size, answer[2]))
        return answer

    def full_recordings(self, folder, group):
        by_file = defaultdict(list)
        for i, case, expected in group:
            load_audio(folder, case)  # Validate each reference before decoding the full file.
            by_file[recording_path(folder, case)].append((i, case, expected))
        for path, cases in by_file.items():
            with wave.open(str(path), "rb") as wav:
                pcm = np.frombuffer(wav.readframes(wav.getnframes()), "<i2").reshape(-1, 2)
            samples = pcm[:, 1].astype("f") / 32768
            self.decisions = []
            self.run_pcm(np.pad(samples, (0, 16000 + (-len(samples) - 16000) % self.frame)))
            for i, case, expected in cases:
                yield i, expected, aligned_action(case, self.decisions)


def lost_match(case, expected, action, *, continuous=False, personal=False):
    # A newly recovered clip cannot compensate for a previously working one.
    # Older reports without per-case decisions keep the aggregate threshold.
    if case.get("goal") != expected or action == expected:
        return False
    stable = case.get("verified", [])
    mode = "continuous" if continuous else "fixed"
    # Personal references may add successes but must never lose an unassisted one.
    return (not continuous and case.get("after") == expected or mode in stable or
            personal and "personal_" + mode in stable)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("--reference", type=Path, help="Local private voice reference for this run only")
    parser.add_argument("--details", action="store_true", help="Show case index and decision, no source text")
    parser.add_argument("--continuous", action="store_true", help="Run full files and report unaligned cases separately")
    parser.add_argument("--min-matches", type=int, default=0, help="Minimum accepted decisions on this labelled set")
    args = parser.parse_args()
    if args.reference:
        os.environ["VOICECONTROL_REFERENCE"] = str(args.reference.resolve(strict=True))
    personal = bool(os.environ.get("VOICECONTROL_REFERENCE", "").strip())
    path = args.report.resolve()
    groups = defaultdict(list)
    cases = read_manifest(path)
    for i, case in enumerate(cases):
        flags, expected = scenario(case["expected"], case.get("playback", False))
        groups[flags].append((i, case, expected))
    if not groups:
        raise ValueError("No labelled spans")
    result = Counter()
    lost = []
    times = [[], []]

    def record(i, expected, action):
        if action is None:
            status = "unaligned"
        else:
            status = "matched" if action == expected else "missed" if action == "-" else "wrong"
        result[status] += 1
        if lost_match(cases[i], expected, action, continuous=args.continuous, personal=personal):
            lost.append(i)
        if args.details:
            print(i, expected, action, status)

    for flags, group in groups.items():
        with subprocess.Popen(["java", "-cp", classpath(), "com.voicecontrol.app.CommandReplay", "8", *flags],
                              cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
            try:
                if args.continuous:
                    for observed in ContinuousReplay(proc).full_recordings(path.parent, group):
                        record(*observed)
                else:
                    engine = TimedReplay(proc)
                    engine.times_ms = []
                    engine.decode(np.zeros(16000, dtype="f"))
                    for i, case, expected in group:
                        action, primary = engine.replay(*load_audio(path.parent, case))
                        if "original" in case and case["original"] != primary:
                            raise ValueError(f"Primary decode changed at case {i}. Verify model and decoder versions.")
                        for dest, ms in zip(times, engine.times_ms):
                            dest.append(ms)
                        record(i, expected, action)
            finally:
                proc.stdin.close()
            if proc.wait():
                raise RuntimeError("Command replay failed")
    print("Continuous" if args.continuous else "Fixed spans", "with simulated page, no device actions:", dict(result))
    for stage, values in zip(("primary", "review"), times):
        if values:
            print(stage, len(values), "decode only, ms, median / p90", *np.percentile(values,[50,90]).round(1))
    if lost:
        print("Previously matched cases lost, by index:", lost)
    if lost or result["wrong"] or result["matched"] < args.min_matches:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
