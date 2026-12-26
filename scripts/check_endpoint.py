"""Compare the two endpoint times with the APK's local models and Kotlin admission rule.

After :app:compileDebugUnitTestKotlin, pass one archive day or the private HTML report, optionally --all
for the rest of the local archive. No network, device actions or transcript outputs.
"""
import argparse
from collections import Counter
from pathlib import Path
import struct
import subprocess
import time
import wave

import numpy as np

from check_command_audio import ASSETS, ROOT, classpath, endpoint_input, original_segment, sh
from check_recorded_commands import read_manifest, recording_path, load_audio
from collect_test_audio import check_wav, sample_info


def detector(gap, threshold, shortest, longest):
    cfg = sh.VadModelConfig()
    v = cfg.silero_vad
    v.model = str(ASSETS / "silero_vad.onnx")
    v.threshold, v.min_silence_duration = threshold, gap
    v.min_speech_duration, v.max_speech_duration = shortest, longest
    return sh.VoiceActivityDetector(cfg, buffer_size_in_seconds=15)


def play(files, proc, model):
    gap, threshold, shortest, longest, early_gap, frame = struct.unpack(">5fi", proc.stdout.read(24))
    stats = Counter()
    leads, costs, savings = [], [], []

    def inference(samples):
        begin = time.perf_counter()
        stream = model.create_stream()
        stream.accept_waveform(16000, samples)
        model.decode_stream(stream)
        return stream.result.text, (time.perf_counter() - begin) * 1000

    def event(prefix, start, samples):
        proc.stdin.write(prefix + struct.pack(">ii", start, len(samples)) + np.asarray(samples, dtype=">f").tobytes())
        proc.stdin.flush()
        return struct.unpack(">?", proc.stdout.read(1))[0]

    inference(np.zeros(16000, dtype="f"))
    for index, path in enumerate(files):
        check_wav(path)
        media = sample_info(path.name)[3] == "media"
        proc.stdin.write(bytes((0, int(media))))
        with wave.open(str(path), "rb") as wav:
            samples = np.frombuffer(wav.readframes(wav.getnframes()), "<i2").reshape(-1, 2)[:, 1].astype("f") / 32768
        stats["files"] += 1
        stats["frames"] += len(samples)
        primary = detector(gap, threshold, shortest, longest)
        early = detector(early_gap, threshold, shortest, longest)
        pending = None
        data = np.pad(samples, (0, 16000 + (-len(samples) - 16000) % frame))
        detected = endpoint_input(proc.stdin, proc.stdout, data, frame)
        for j, block in enumerate(detected.reshape(-1, frame)):
            primary.accept_waveform(block)
            early.accept_waveform(block)
            while not early.empty():
                flags = int(not primary.empty()) + 2 * int(primary.is_speech_detected())
                start, clip = original_segment(early.front, detected, data)
                early.pop()
                if event(bytes((1, flags)), start, clip):
                    if media or pending is not None:
                        raise AssertionError("Unexpected speculative work")
                    pending = (j, start, clip, *inference(clip))
                    stats["prepared"] += 1
            while not primary.empty():
                start, clip = original_segment(primary.front, detected, data)
                primary.pop()
                hit = event(b"\x02", start, clip)
                stats["primary"] += 1
                stats["media" if media else "daily"] += 1
                if hit:
                    at, offset, guess, text, cost = pending
                    if start != offset or not np.array_equal(guess, clip) or at >= j:
                        raise AssertionError("Stale or different audio accepted")
                    if text != inference(clip)[0]:
                        raise AssertionError("Transcript changed")
                    lead = (j-at)*frame/16
                    leads.append(lead)
                    costs.append(cost)
                    savings.append(min(cost, lead))
                    stats["reused"] += 1
                elif pending is not None:
                    # A pause within one utterance must discard the provisional text.
                    stats["discarded"] += 1
                pending = None
        if pending is not None:
            stats["unfinished"] += 1
        if (index + 1) % 50 == 0:
            print("Completed", index + 1, "of", len(files), flush=True)
    print("Checked", dict(stats), "seconds", round(stats["frames"]/16000, 2))
    for metric, values in (("lead", leads), ("decode", costs), ("estimated overlap", savings)):
        if values:
            print(metric, "ms p10 / median / p90", *np.percentile(values, [10, 50, 90]).round(1))
    if stats["daily"] and not stats["reused"]:
        raise AssertionError("No reusable utterances")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("--all", action="store_true", help="Also check the remaining WAV files at this sensitivity")
    args = parser.parse_args()
    if args.report.is_dir():
        if args.all:
            parser.error("--all only applies to a labelled HTML report")
        folder = args.report.resolve()
        references = {p for p in folder.glob("*.wav")
                      if p.resolve().is_relative_to(folder) and sample_info(p.name)}
    else:
        folder = args.report.resolve().parent
        references = set()
        for case in read_manifest(args.report):
            load_audio(folder, case)
            references.add(recording_path(folder, case))
    levels = {sample_info(f.name)[2] for f in references}
    if len(levels) != 1:
        raise ValueError("Expected one sensitivity for the comparison")
    level = levels.pop()
    batches = {"recordings" if args.report.is_dir() else "labelled files": sorted(references)}
    if args.all:
        batches["other files"] = sorted(p for p in folder.glob("*/*.wav")
            if p.resolve().is_relative_to(folder) and p.resolve() not in references and
            sample_info(p.name) and sample_info(p.name)[2] == level)
    model = sh.OfflineRecognizer.from_sense_voice(
        str(ROOT / "app/build/generated/commandCues/commands.onnx"), str(ASSETS / "tokens.txt"),
        language="zh", num_threads=3, use_itn=False)
    for label, files in batches.items():
        print(sh.__version__, label, len(files), flush=True)
        with subprocess.Popen(["java", "-cp", classpath(), "com.voicecontrol.app.EndpointReplay", level],
                              cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
            try:
                play(files, proc, model)
            finally:
                proc.stdin.close()
            if proc.wait():
                raise RuntimeError("Kotlin endpoint check failed")


if __name__ == "__main__":
    main()
