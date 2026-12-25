"""Pull only completed debug samples. --remove-verified removes verified originals one at a time."""
import argparse
import hashlib
import os
import re
import shutil
import subprocess
import tempfile
import wave
from datetime import datetime
from pathlib import Path

DEVICE_DIR = "no_backup/voice_samples"
SAFE = re.compile(r"voice_(\d{13})_L(10|[1-9])_(media|daily)\.wav")
MAX = 60 * 16000 * 4 + 44


def sample_info(name):
    """PC archives add a readable time. Never accept that prefix for phone operations."""
    return SAFE.fullmatch(re.sub(r"^\d{2}-\d{2}-\d{2}_", "", name))


def check_wav(path):
    size = path.stat().st_size
    if not 44 < size <= MAX:
        raise ValueError("Unexpected WAV length")
    with wave.open(str(path), "rb") as f:
        if (f.getframerate(), f.getnchannels(), f.getsampwidth(), f.getcomptype()) != (16000, 2, 2, "NONE"):
            raise ValueError("Unexpected WAV format")
        if size != 44 + 4 * f.getnframes():
            raise ValueError("Incomplete WAV")
    return hashlib.sha256(path.read_bytes()).hexdigest()


def collect(invoke, dest, name, remove=False):
    m = SAFE.fullmatch(name)
    if not m:
        return False
    stamp = datetime.fromtimestamp(int(m[1]) / 1000)
    dest = dest / stamp.strftime("%Y-%m-%d")
    dest.mkdir(parents=True, exist_ok=True)
    remote = f"{DEVICE_DIR}/{name}"
    local = dest / (stamp.strftime("%H-%M-%S_") + name)

    def digest():
        result = invoke("sha256sum", remote).decode("ascii").split()
        if len(result) != 2 or result[1] != remote or not re.fullmatch("[a-f0-9]{64}", result[0]):
            raise ValueError("Cannot verify source")
        return result[0]

    source_hash = digest()
    if not local.exists():
        if shutil.disk_usage(dest).free < MAX + 256_000_000:
            raise OSError("Insufficient PC space")
        blob = invoke("cat", remote)
        if len(blob) > MAX or hashlib.sha256(blob).hexdigest() != source_hash:
            raise ValueError("Transfer mismatch")
        with tempfile.NamedTemporaryFile(dir=dest, suffix=".part", delete=False) as f:
            tmp = Path(f.name)
            try:
                f.write(blob)
                f.flush()
                os.fsync(f.fileno())
                f.close()
                if check_wav(tmp) != source_hash:
                    raise ValueError("Local file mismatch")
                # Do not overwrite another file, even in a second simultaneous import.
                os.link(tmp, local)
            finally:
                f.close()
                tmp.unlink(missing_ok=True)
    if check_wav(local) != source_hash or digest() != source_hash:
        raise ValueError("Archive mismatch; original retained")
    if remove:
        if invoke("rm", remote).strip():
            raise OSError("Device did not confirm removal")
    return True


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--serial", required=True)
    p.add_argument("--adb", default=r"D:\AndroidToolchain\sdk\platform-tools\adb.exe")
    p.add_argument("--remove-verified", action="store_true")
    args = p.parse_args()
    dest = Path(os.environ["LOCALAPPDATA"]) / "VoiceControl" / "VoiceSamples"

    def run(*command):
        return subprocess.run([args.adb, "-s", args.serial, "exec-out", "run-as",
                               "com.voicecontrol.app", *command], stdout=subprocess.PIPE,
                              check=True, timeout=45).stdout

    names = run("ls", "-1", DEVICE_DIR).decode("utf8").splitlines()
    if any(":" in name for name in names):
        raise RuntimeError("No readable test sample directory. Check device and debug version.")
    count = sum(collect(run, dest, name, args.remove_verified) for name in names)
    print(count, "verified files in", dest)


if __name__ == "__main__":
    main()
