"""PC-only acoustic experiment. Synthetic project clips only. No app models or data are written.

Compare four swipe directions vs all other sounds. Fit thresholds only on dev speakers.
Run after :app:compileDebugUnitTestKotlin with check_command_audio dependencies + soundfile.
For PCM-only comparison, use --templates-only. Add --stress-room for a held-out
test with synthetic reflections and higher noise, without changing calibration.
"""
import argparse
import json
import os
from pathlib import Path
import subprocess

import numpy as np
import soundfile as sf
from scipy.fft import dct
from scipy.ndimage import gaussian_filter1d
from scipy.signal import resample_poly

from check_command_audio import ROOT, Replay, classpath

CORPUS = ROOT / "_test/m6"
ACTIONS = ("swipe_up", "swipe_down", "swipe_left", "swipe_right")
LEVELS = (-24, -48, -60)


def clips(split):
    path = CORPUS / "out" / f"manifest_m6gen_{split}.json"
    for r in json.loads(path.read_text(encoding="utf8")):
        if r.get("perturbation") or not r["speaker"].startswith(("zh-cn-", "zh-tw-")):
            continue
        if r["split"] != split or not r["source"].startswith("tts:"):
            raise ValueError("Only synthetic voices assigned to this split are allowed")
        wav = Path(r["pcm_path"]).resolve()
        if not wav.is_relative_to((CORPUS / "data" / split).resolve()) or wav.suffix != ".wav":
            raise ValueError("Expected a project-generated sample in its assigned split")
        x, rate = sf.read(wav, dtype="float32")
        label = r["intent"] if r["intent"] in ACTIONS else "-"
        yield r["speaker"], r["text_expected"], label, resample_poly(x, 16000, rate)


def acoustic(x):
    # Derive a time-normalized spectral envelope. Input is PCM only, never a transcript.
    frames = np.lib.stride_tricks.sliding_window_view(x, 400)[::160]
    energy = np.mean(frames ** 2, axis=1)
    active = np.flatnonzero(energy > max(np.max(energy) * .006, np.percentile(energy, 10) * 2))
    if len(active) < 10:
        return np.zeros(32 * 16)
    frames = frames[active[0]:active[-1]+1]
    power = abs(np.fft.rfft(frames * np.hanning(400), n=512)) ** 2
    edges = np.round(np.geomspace(3, 241, 27)).astype(int)
    bands = np.add.reduceat(power, edges, axis=1)[:, :-1]
    cep = dct(np.log(bands + bands.max() * 1e-5 + 1e-12), norm="ortho", axis=1)[:, 1:17]
    cep -= cep.mean(axis=0)
    idx = np.arange(len(cep))
    fixed = np.linspace(0, len(cep)-1, 32)
    features = np.array([np.interp(fixed, idx, c) for c in cep.T]).ravel()
    return features / max(np.linalg.norm(features), 1e-10)


def scores(train, batch):
    base = np.array([acoustic(s) for _, _, _, s in train])
    labels = np.array([label for _, _, label, _ in train])
    similarity = np.array([acoustic(sample) for sample in batch]) @ base.T
    return np.stack([similarity[:, labels == cls].max(axis=1) for cls in (*ACTIONS, "-")], axis=1)


def classify(matrix, minimum, gap):
    result = []
    for row in matrix:
        i = int(row.argmax())
        margin = row[i] - np.partition(row, -2)[-2]
        result.append(ACTIONS[i] if i < len(ACTIONS) and row[i] >= minimum and margin >= gap else "-")
    return result


def counts(goals, predictions):
    correct = wrong_direction = false_positive = missed = 0
    for goal, seen in zip(goals, predictions, strict=True):
        if goal == "-":
            false_positive += seen != "-"
        elif seen == "-":
            missed += 1
        elif seen != goal:
            wrong_direction += 1
        else:
            correct += 1
    return correct, wrong_direction, false_positive, missed


def envelope(x):
    """Frame features, with the steady spectral floor estimated per utterance."""
    frames = np.lib.stride_tricks.sliding_window_view(x, 400)[::160]
    power = abs(np.fft.rfft(frames * np.hanning(400), n=512)) ** 2
    edges = np.round(np.geomspace(6, 250, 34) - 4).astype(int)
    bands = np.add.reduceat(power, edges, axis=1)[:, :-1]
    floor = np.median(bands, axis=0)
    bands = np.maximum(bands - 1.15 * floor, 0)
    energy = bands.sum(axis=1)
    active = np.flatnonzero(energy > max(energy.max() * .002, np.percentile(energy, 10) * 8))
    if len(active) < 10:
        return np.zeros((40, 8), dtype="f")
    bands = bands[active[0]:active[-1]+1]
    smooth = gaussian_filter1d(bands, 1.5, axis=0)
    log_power = np.log(smooth + np.maximum(1.25 * floor, bands.max() * 1e-5) + 1e-10)
    cep = dct(log_power, norm="ortho", axis=1)[:, :8]
    cep[:, 0] *= .35
    cep -= cep.mean(axis=0)
    fixed = np.linspace(0, len(cep)-1, 40)
    scaled = np.stack([np.interp(fixed, np.arange(len(cep)), c) for c in cep.T], axis=1)
    return (scaled / np.maximum(np.linalg.norm(scaled, axis=1, keepdims=True), 1e-6)).astype("f")


def local_match(reference, query):
    """Allow a small timing shift in either direction, penalizing larger offsets."""
    total = np.zeros((len(reference), len(query)), dtype="f")
    weights = np.ones(40, dtype="f")
    # In this vocabulary the direction is the second syllable. Keep both ends as
    # evidence too, so a matching direction alone cannot stand for a whole word.
    weights[7:21] = 3
    for i, weight in enumerate(weights):
        near = np.arange(max(0, i-3), min(40, i+4))
        bank = query[:, near, :].reshape(-1, query.shape[-1])
        values = (reference[:, i, :] @ bank.T).reshape(len(reference), len(query), -1)
        values -= .04 * np.abs(near - i)
        total += weight * values.max(axis=2)
    return total / weights.sum()


def align_scores(templates, train, batch):
    samples = np.array([envelope(x) for x in batch])
    similarity = (local_match(samples, templates) + local_match(templates, samples).T) * .5
    labels = np.array([r[2] for r in train])
    speakers = np.array([r[0] for r in train])
    # One vote per voice per class. Non-swipe templates compete on equal terms.
    return np.stack([
        np.mean([similarity[:, (labels == cls) & (speakers == speaker)].max(axis=1)
                 for speaker in sorted(set(speakers))], axis=0)
        for cls in (*ACTIONS, "-")], axis=1)


class ProbeMic:
    """Use the same synthetic input as sensitivity 8 without loading ASR or Java."""
    gain = 1.75
    room = False
    microphone = Replay.microphone


def aligned(engine, train, dev, test, stress_room, baseline):
    templates = np.array([envelope(engine.microphone(x, word, -48)[0])
                          for _, word, _, x in train])
    # Chosen on dev speakers only. Reject ambiguous pairs and weak matches.
    minimum, gap = .55, .02
    for name, data in (("Development", dev), ("Held out", test)):
        goals = [goal for _, _, goal, _ in data for _ in LEVELS]
        matrix = align_scores(templates, train, (engine.microphone(x, word, db)[0]
                                                for _, word, _, x in data for db in LEVELS))
        predictions = classify(matrix, minimum, gap)
        print(name, "aligned templates:", *counts(goals, predictions), flush=True)
        for i, db in enumerate(LEVELS):
            selection = slice(i, None, len(LEVELS))
            print(db, *counts(goals[selection], predictions[selection]), flush=True)
    if stress_room:
        mic = ProbeMic()
        mic.room = True
        goals = [goal for _, _, goal, _ in test for _ in LEVELS]
        noisy = [mic.microphone(x, word, db)[0] for _, word, _, x in test for db in LEVELS]
        old = classify(scores(train, noisy), *baseline)
        new = classify(align_scores(templates, train, noisy), minimum, gap)
        print("Held out with reflections, original:", *counts(goals, old))
        print("Held out with reflections, aligned:", *counts(goals, new))
        for i, db in enumerate(LEVELS):
            print(db, *counts(goals[i::len(LEVELS)], new[i::len(LEVELS)]))


def run(engine, stress_room=False):
    train, dev, test = (list(clips(split)) for split in ("train", "dev", "test"))
    voices = [set(r[0] for r in group) for group in (train, dev, test)]
    if not all(voices) or sum(map(len, voices)) != len(set.union(*voices)):
        raise ValueError("Missing or overlapping synthetic speakers")
    print("Speakers (templates, calibration, held out):", *map(len, voices), flush=True)
    dev_goals = [goal for _, _, goal, _ in dev for _ in LEVELS]
    matrix = scores(train, (engine.microphone(x, word, db)[0]
                            for _, word, _, x in dev for db in LEVELS))
    thresholds = []
    for minimum in np.arange(.1, .91, .05):
        for gap in np.arange(0., .41, .02):
            hits, wrong, false, _ = counts(dev_goals, classify(matrix, minimum, gap))
            if not wrong and not false:
                thresholds.append((hits, gap, minimum))
    _, gap, minimum = max(thresholds)
    print("Calibration threshold / margin:", round(minimum, 3), round(gap, 3), flush=True)
    cases = [(word, x, db, goal) for _, word, goal, x in test for db in LEVELS]
    goals = [item[-1] for item in cases]
    predicted = classify(scores(train, (engine.microphone(x, w, db)[0] for w, x, db, _ in cases)),
                         minimum, gap)
    print("Cases / swipes / other:", len(goals), len(goals)-goals.count("-"), goals.count("-"))
    print("Correct swipes / wrong direction / false swipe / missed")
    print("Independent templates:", *counts(goals, predicted), flush=True)
    aligned(engine, train, dev, test, stress_room, (minimum, gap))
    print("Offline only. An isolated-word test cannot establish continuous listening safety.", flush=True)
    if isinstance(engine, ProbeMic):
        return
    existing = []
    for w, x, db, _ in cases:
        plan = engine.run(x, w, db)[1]
        existing.append(plan if "swipe_" in plan else "-")
    print("Current app routing:", *counts(goals, existing))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--templates-only", action="store_true", help="Skip Java and the app ASR comparison")
    parser.add_argument("--stress-room", action="store_true", help="Add reflections on held-out template tests only")
    args = parser.parse_args()
    if args.templates_only:
        run(ProbeMic(), args.stress_room)
        raise SystemExit(0)
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
    with subprocess.Popen([java, "-cp", classpath(), "com.voicecontrol.app.CommandReplay", "8"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, cwd=ROOT) as proc:
        run(Replay(proc), args.stress_room)
        proc.stdin.close()
        if proc.wait():
            raise RuntimeError("Kotlin replay failed")
