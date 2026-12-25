"""Offline check for one exported test WAV. No device actions. No transcript output unless requested."""
import argparse
from datetime import datetime
import os
from pathlib import Path
import subprocess
import wave

import numpy as np

from check_command_audio import ROOT, Replay, classpath
from collect_test_audio import sample_info, check_wav


def analyze(path, labels=False, slider=None, details=False, phone=False):
    name = sample_info(path.name)
    if not name:
        raise ValueError("Use the original exported WAV file name")
    check_wav(path)
    with wave.open(str(path), "rb") as f:
        channels = np.frombuffer(f.readframes(f.getnframes()), dtype="<i2").reshape(-1, 2)
    for channel, label in enumerate(("phone", "processed")):
        data = channels[:, channel].astype("f") / 32768
        print(label, "peak", round(float(np.max(np.abs(data))), 4),
              "at PCM limit", int(np.count_nonzero((data <= -1) | (data >= 32767/32768))))
    samples = channels[:, 0 if phone else 1].astype("f") / 32768
    params = [str(slider)] if slider else (["--labels"] if labels else [])
    if name[3] == "media":
        params.append("--playback")
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
    with subprocess.Popen([java, "-cp", classpath(), "com.voicecontrol.app.CommandReplay", name[2], *params],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, cwd=ROOT) as proc:
        try:
            engine = Replay(proc)
            # Apply no new gain. The right channel has already passed through the phone app filter.
            frames = np.pad(samples, (0, 16000 + (-len(samples) - 16000) % engine.frame))
            primary, reviewed, texts = engine.run_pcm(frames)
        finally:
            proc.stdin.close()
        if proc.wait():
            raise RuntimeError("Command replay failed")
    print("Phone input" if phone else "Processed input",
          "duration", round(len(samples)/16000, 2), "s. Mode", name[3], "level", name[2],
          "segments", len(texts), "command results changed", primary != reviewed)
    if details:
        print("Estimated segment end times. Primary and review transcripts")
        for t, pair in engine.events:
            print(datetime.fromtimestamp((int(name[1])+t)/1000).isoformat(timespec="milliseconds"), pair)
        print("Proposed actions only. Primary:", primary, "reviewed:", reviewed)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav", type=Path)
    state = parser.add_mutually_exclusive_group()
    state.add_argument("--labels", action="store_true")
    state.add_argument("--slider", type=int, choices=range(1, 101), metavar="N")
    parser.add_argument("--details", action="store_true")
    parser.add_argument("--phone", action="store_true", help="Compare the left channel before application gain and filtering")
    args = parser.parse_args()
    analyze(args.wav, args.labels, args.slider, args.details, args.phone)
