"""Compare endpoint timing on private test WAVs without sending actions or printing speech.

Run after :app:compileDebugUnitTestKotlin. Pass one archive day, not the phone.
Each file is an independent replay in ordinary command mode with a simulated
numbered page after a swipe. Dictation, grid transitions and the real foreground
page cannot be reconstructed. This is neither handset latency nor accuracy.
"""
import argparse
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
import subprocess
import wave

import numpy as np
from scipy.signal import lfilter

from check_command_audio import ROOT, Replay, classpath, sh
from collect_test_audio import check_wav, sample_info


@dataclass(frozen=True)
class Cut:
    peak: int
    tail: int
    ready: int
    action: str


def paired(before, after):
    """Use timing only to find correspondences, then require an unchanged action."""
    def near(a, group):
        return [b for b in group if abs(a.peak - b.peak) <= 20]

    for old in before:
        hits = near(old, after)
        if len(hits) != 1 or len(near(hits[0], before)) != 1:
            continue
        new = hits[0]
        if old.action == "-" or old.action != new.action or abs(old.tail - new.tail) > 40:
            continue
        end = max(old.tail, new.tail)
        if end <= min(old.ready, new.ready):
            yield old.ready - end, new.ready - end


def preserves_order(before, after):
    """Track removals and reversals separately from newly separated actions."""
    candidates = iter(after)
    return all(action in candidates for action in before)


class TimedCommands(Replay):
    def route(self, phrase, primary_size, check, primary=None):
        result = super().route(phrase, primary_size, check, primary)
        if result[2] != "-":
            self.planned.append(result[2])
        if primary is not None:
            start = primary[0] // self.frame
            stop = (primary[0] + primary_size + self.frame - 1) // self.frame
            envelope = self.envelope[start:stop]
            if len(envelope):
                peak = int(envelope.argmax())
                active = np.flatnonzero(envelope > max(.00045, .025 * envelope[peak]))
                if len(active):
                    self.spans.append(((start + peak) * 20, (start + int(active[-1]) + 1) * 20,
                                       len(self.events), result[2]))
        return result

    def measure(self, samples, baseline):
        self.spans = []
        self.envelope = np.sqrt((samples.reshape(-1, self.frame) ** 2).mean(axis=1))
        # Include soft fallback and split / merged utterances in the separate
        # action audit. They cannot be silently treated as a faster response.
        self.planned = []
        self.run_pcm(samples, baseline=baseline)
        return [Cut(peak, tail, self.events[index][0], action)
                for peak, tail, index, action in self.spans]


def check(folder, require_preserved=False):
    folder = folder.resolve(strict=True)
    groups = defaultdict(list)
    for f in sorted(folder.glob("*.wav")):
        match = sample_info(f.name)
        if match and f.resolve().is_relative_to(folder):
            check_wav(f)
            groups[match[2], match[3]].append(f)
    comparisons = []
    total = frames = changed = lost_order = extra = 0
    for (level, mode), files in groups.items():
        params = ["--labels", "--after-swipe"] + (["--playback"] if mode == "media" else [])
        cmd = ["java", "-cp", classpath(), "com.voicecontrol.app.CommandReplay", level, *params]
        with subprocess.Popen(cmd, cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
            try:
                engine = TimedCommands(proc)
                if engine.frame != 320:
                    raise ValueError("This comparison assumes 20 ms ordinary frames.")
                for path in files:
                    with wave.open(str(path), "rb") as wav:
                        raw = np.frombuffer(wav.readframes(wav.getnframes()), "<i2").reshape(-1, 2)[:, 0]
                    # Use the raw input with phone gain and high-pass filter once. No appended silence.
                    raw = raw[:len(raw) // engine.frame * engine.frame]
                    if not len(raw):
                        continue
                    samples = lfilter([.962, -.962], [1, -.962],
                                      raw.astype("f") / 32768 * engine.gain).clip(-1, 1).astype("f")
                    total += 1
                    frames += len(samples)
                    old = engine.measure(samples, True)
                    previous = engine.planned
                    new = engine.measure(samples, False)
                    if previous != engine.planned:
                        changed += 1
                        if preserves_order(previous, engine.planned):
                            extra += len(engine.planned) - len(previous)
                        else:
                            lost_order += 1
                        if mode == "media" or int(level) >= 9:
                            raise AssertionError("Unchanged listening mode produced a different action sequence")
                    comparisons.extend(paired(old, new))
            finally:
                proc.stdin.close()
            if proc.wait():
                raise RuntimeError("Kotlin command replay failed")
    print(sh.__version__, "files", total, "seconds", frames / 16000, "paired actions", len(comparisons))
    print("Files with changed simulated actions to review (not scored for accuracy)", changed,
          "including missing or reordered actions", lost_order,
          "additional actions in preserved sequences", extra)
    if not comparisons:
        raise ValueError("No unambiguous pairs")
    a, b = np.array(comparisons).T
    print("Estimated end to segmentation, median / p90 ms, previous", *np.percentile(a, [50, 90]),
          "current", *np.percentile(b, [50, 90]))
    print("Paired differences, median ms", np.median(a - b), "faster / equal / slower",
          (a > b).sum(), (a == b).sum(), (a < b).sum())
    print("Endpoint wait >= 500 ms, previous / current", (a >= 500).sum(), (b >= 500).sum(),
          ">= 1000 ms", (a >= 1000).sum(), (b >= 1000).sum())
    if require_preserved and lost_order:
        raise AssertionError("Missing or reordered simulated actions. Review them before accepting the speedup.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--require-preserved", action="store_true",
                        help="fail if a previous action was dropped, changed or reordered in a file")
    args = parser.parse_args()
    check(args.folder, args.require_preserved)
