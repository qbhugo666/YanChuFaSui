"""Offline Windows regression, no device or network. Run :app:compileDebugUnitTestKotlin first.
Requires Java 17, Windows Chinese SAPI voice, numpy, scipy, sherpa-onnx matching the APK.
Use --details for planned actions or --fillers to isolate the audio filter from transcription.
The test has no editable fields, Android UI or hardware effects.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess

import numpy as np
from scipy.signal import lfilter
import sherpa_onnx as sh

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/main/assets"
FRAME = 1600


def speak(words, rate=0):
    # Stream the selected offline SAPI voice through memory only. Never enable speaker playback.
    ps = r"""
$ErrorActionPreference = 'Stop'
$voice = New-Object -ComObject SAPI.SpVoice
$cn = @($voice.GetVoices() | Where-Object { $_.GetAttribute('Language') -eq '804' })
if(!$cn.Count) { throw 'Chinese SAPI voice missing' }
$voice.Voice = $cn[0]
$voice.Rate = [int]$env:VOICECONTROL_TEST_RATE
while ($line = [Console]::ReadLine()) {
    $stream = New-Object -ComObject SAPI.SpMemoryStream
    $stream.Format.Type = 18
    $voice.AudioOutputStream = $stream
    $word = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($line))
    [void]$voice.Speak($word, 16)
    if($stream.Format.Type -ne 18) { throw 'Expected 16 kHz mono PCM' }
    [Console]::WriteLine([Convert]::ToBase64String($stream.GetData()))
}
"""
    data = b"".join(base64.b64encode(w.encode()) + b"\n" for w in words)
    result = subprocess.run(["powershell.exe", "-NoProfile", "-Command", ps],
                            input=data, stdout=subprocess.PIPE, check=True,
                            env={**os.environ, "VOICECONTROL_TEST_RATE": str(rate)})
    lines = result.stdout.splitlines()
    assert len(lines) == len(words)
    for line in lines:
        yield np.frombuffer(base64.b64decode(line), "<i2").astype("f") / 32768


def classpath():
    jars = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    compiled = ROOT / "app/build/tmp/kotlin-classes"
    return os.pathsep.join(map(str, [compiled / "debug", compiled / "debugUnitTest", *[
        next(jars.glob(lib + "/*/*.jar")) for lib in (
            "org.jetbrains.kotlin/kotlin-stdlib/1.9.20",
            "com.belerweb/pinyin4j/2.5.0", "org.json/json/20240303")]]))


def endpoint_input(writer, reader, samples, frame):
    """Production Kotlin owns the silence decision. Only VAD may see its modified blocks."""
    if frame != 320:
        return samples
    writer.write(struct.pack(">Bi", 7, len(samples)) + samples.astype(">f").tobytes())
    writer.flush()
    data = reader.read(len(samples) * 4)
    if len(data) != len(samples) * 4:
        raise RuntimeError("Missing endpoint input. Recompile :app:compileDebugUnitTestKotlin.")
    return np.frombuffer(data, ">f").astype("f")


def original_segment(segment, detector, samples):
    start, cut = segment.start, segment.samples
    end = start + len(cut)
    if start < 0 or end > len(samples) or not np.array_equal(detector[start:end], cut):
        raise AssertionError("VAD offset does not match the continuous recording")
    return start, samples[start:end]


class Replay:
    def __init__(self, proc, room=False):
        self.stdin, self.stdout = proc.stdin, proc.stdout
        self.room = room
        self.second_passes = 0
        self.gain, gap, threshold, shortest, longest = struct.unpack(">5f", self.stdout.read(20))
        self.frame, = struct.unpack(">i", self.stdout.read(4))
        cfg = sh.VadModelConfig()
        v = cfg.silero_vad
        v.model = str(ASSETS / "silero_vad.onnx")
        v.threshold, v.min_silence_duration = threshold, gap
        v.min_speech_duration, v.max_speech_duration = shortest, longest
        self.cfg = cfg
        graph = ROOT / "app/build/generated/commandCues"
        model, tokens = graph / "commands.onnx", ASSETS / "tokens.txt"
        if os.environ.get("VOICECONTROL_ORIGINAL_GRAPH") == "1":
            model, tokens = ASSETS / "sensevoice.int8.onnx", ASSETS / "tokens.txt"
        if not model.is_file() or not tokens.is_file():
            raise RuntimeError("Run :app:compileDebugUnitTestKotlin before comparing speech output.")
        self.model_files = (model, tokens)
        self.event = ""
        self.model = sh.OfflineRecognizer.from_sense_voice(
            str(model), str(tokens),
            language="zh", num_threads=3, use_itn=False)

    def decode(self, clip):
        s = self.model.create_stream()
        s.accept_waveform(16000, clip)
        self.model.decode_stream(s)
        result = s.result
        self.event = result.event
        return result.text.replace(" ", "")

    def route(self, phrase, primary_size, check, primary=None):
        b = phrase.encode()
        cue = self.event.encode() if primary is not None and self.event.startswith("<|SPECIAL_TOKEN_") else b""
        self.event = ""
        op = 6 if cue else 2 if primary is None else 5
        self.stdin.write(struct.pack(">BH", op, len(b)) + b + struct.pack(">i", primary_size))
        if cue:
            self.stdin.write(struct.pack(">H", len(cue)) + cue)
        if primary is not None:
            self.stdin.write(struct.pack(">i", primary[0]) + np.asarray(primary[1], dtype=">f").tobytes())
        self.stdin.flush()
        decodes = int(primary_size > 0)
        while True:
            n, = struct.unpack(">i", self.stdout.read(4))
            if not n:
                break
            pad, = struct.unpack(">i", self.stdout.read(4))
            samples = np.frombuffer(self.stdout.read(n * 4), ">f").astype("f")
            check.reset()
            while not check.empty():
                check.pop()
            check.accept_waveform(samples)
            if pad < 0 or check.is_speech_detected():
                decodes += 1
                if decodes > 2:
                    raise AssertionError("More than two decodes for a single utterance")
                # Count actual second model runs, including empty results. An audio
                # candidate rejected before decoding has no second inference cost.
                if decodes == 2:
                    self.second_passes += 1
                text = self.decode(np.pad(samples, (0, pad)) if pad > 0 else samples).encode()
                self.stdin.write(struct.pack(">i", len(text)) + text)
            else:
                self.stdin.write(struct.pack(">i", -1))
            self.stdin.flush()
        return [self.stdout.read(struct.unpack(">H", self.stdout.read(2))[0]).decode() for _ in range(3)]

    def reject_filler(self, phrase, samples):
        b = phrase.encode()
        self.stdin.write(struct.pack(">BH", 4, len(b)) + b + struct.pack(">i", len(samples)))
        self.stdin.write(np.asarray(samples, dtype=">f").tobytes())
        self.stdin.flush()
        return self.stdout.read(1) == b"\x01"

    def microphone(self, sound, word, db):
        rng = np.random.default_rng(int(hashlib.sha256(word.encode()).hexdigest()[:8], 16))
        if self.room:
            # Fixed early reflections and louder background, not a real distance calibration.
            sound = sound.copy()
            for delay, fraction in ((208, .27), (512, -.18), (1072, .1), (1856, .06)):
                sound[delay:] += fraction * sound[:-delay]
        samples = np.pad(sound, (16000 + int(rng.integers(FRAME)), 24000))
        samples = np.pad(samples, (0, -len(samples) % FRAME))
        peak = np.sqrt((samples.reshape(-1, FRAME)**2).mean(axis=1)).max()
        samples *= 10 ** (db / 20) / peak
        # Common reference for all levels and frame sizes, before adding noise.
        envelope = np.sqrt((samples.reshape(-1, 320)**2).mean(axis=1))
        end_ms = (int(np.flatnonzero(envelope > envelope.max() * .025)[-1]) + 1) * 20
        floor_db = -75 if self.room else -83
        samples += rng.normal(0, 10 ** (floor_db/20), len(samples))
        samples = np.clip(np.rint(samples * 32768), -32768, 32767) / 32768
        samples = lfilter([.962, -.962], [1, -.962], samples * self.gain).clip(-1, 1).astype("f")
        return samples, end_ms

    def run(self, sound, word, db):
        samples, end_ms = self.microphone(sound, word, db)
        return self.run_pcm(samples, end_ms)

    @property
    def times(self):
        return [at for at, _ in self.events]

    def run_pcm(self, samples, end_ms=0, *, baseline=False):
        """Replay already filtered 16 kHz samples without applying the phone gain twice."""
        # One row per observation. A filtered filler also owns its timestamp.
        self.events = []
        vad = sh.VoiceActivityDetector(self.cfg, buffer_size_in_seconds=15)
        check = sh.VoiceActivityDetector(self.cfg, buffer_size_in_seconds=15)
        self.stdin.write(b"\0")
        original, enhanced = [], []
        detector = samples if baseline else endpoint_input(self.stdin, self.stdout, samples, self.frame)
        blocks = detector.reshape(-1, self.frame)
        for index, frame in enumerate(samples.reshape(-1, self.frame)):
            vad.accept_waveform(blocks[index])
            flags = int(not vad.empty()) + 2 * int(vad.is_speech_detected())
            self.stdin.write(bytes((1, flags)) + frame.astype(">f").tobytes())
            self.stdin.flush()
            n, = struct.unpack(">?", self.stdout.read(1))
            while n or not vad.empty():
                at = (index + 1) * self.frame // 16 - end_ms
                base = ""
                primary_size = 0
                primary = None
                if not vad.empty():
                    primary = original_segment(vad.front, detector, samples)
                    segment = primary[1]
                    primary_size = len(segment)
                    base = self.decode(segment)
                    vad.pop()
                    if self.reject_filler(base, segment):
                        self.events.append((at, [base, "filtered"]))
                        n = 0
                        continue
                action, extra, chosen = self.route(base, primary_size, check, primary)
                n = 0
                if action != "-":
                    original.append(action)
                if chosen != "-":
                    enhanced.append(chosen)
                self.events.append((at, [base, extra]))
        return ["+".join(x) or "-" for x in (original, enhanced)] + [[pair for _, pair in self.events]]


def check_fillers(engine):
    # Supply the transcript deliberately. A wrong ASR word must not count as correct filtering.
    words = ["嗯", "喂", "嗯嗯", "嗯啊", "啊", "哦", "嘿", "噢", "呀", "哈", "哎", "唉", "诶", "欸", "呃"]
    kept = replies = 0
    for word, sound in zip(words, speak(words), strict=True):
        sound = np.pad(sound, (16000, 18000))
        sound = lfilter([.962, -.962], [1, -.962], sound * engine.gain).clip(-1, 1).astype("f")
        vad = sh.VoiceActivityDetector(engine.cfg, buffer_size_in_seconds=15)
        for i in range(0, len(sound), FRAME):
            vad.accept_waveform(sound[i:i + FRAME])
        if vad.empty():
            print("No detected voice, excluded:", word)
            continue
        clip = np.asarray(vad.front.samples, dtype="f")
        for scale in (1, .1, .01):
            replies += 1
            kept += not engine.reject_filler(word, clip * scale)
    print("Synthesized replies kept:", kept, "/", replies)
    rng = np.random.default_rng(41)
    rejected = 0
    for kind in range(6):
        for _ in range(100):
            n = int(rng.integers(5000, 18000))
            i = np.arange(n)
            noise = rng.standard_normal(n)
            if kind == 0:
                noise.fill(0)
            elif kind == 2:
                noise *= np.sin(np.pi * i / n)
            elif kind == 3:
                noise = np.sin(2 * np.pi * 115 * i / 16000) + .06 * noise
            elif kind == 4:
                noise = lfilter([.03], [1, -.97], noise)
            elif kind == 5:
                noise = np.where(i == 1200, 1., .02 * noise)
            rejected += engine.reject_filler("嗯", noise * .02)
    print("Simulated noise clips rejected:", rejected, "/ 600")


def check_ambient(engine, levels):
    """Feed non-speech through VAD, decoding and number routing, not just the text filter."""
    t = np.arange(16000 * 6) / 16000
    actions = []
    for i in range(24):
        noise = np.random.default_rng(307 + i).normal(size=t.shape)
        kind = i % 6
        if kind == 1:
            noise = np.sin(2 * np.pi * (80 + i * 2) * t) + .04 * noise
        elif kind == 2:
            noise = lfilter([.1], [1, -.9], noise)
        elif kind == 3:
            noise *= np.square(np.sin(t * 3))
        elif kind == 4:
            noise *= .003
            noise[16000 + i * 10::8000] += 1
        elif kind == 5:
            noise = np.sin(2 * np.pi * 150 * t) * np.square(np.sin(t * 2.4)) + .04 * noise
        for db in levels:
            _, action, transcripts = engine.run(noise.astype("f"), str(i), db)
            if action != "-":
                actions.append((i, db, action, transcripts))
    print("Ambient clips / seconds / clips with actions:", 24 * len(levels), 144 * len(levels), len(actions))
    if actions:
        raise AssertionError(actions)


def check_gated_silence(engine):
    """Reproduce a mic alternating between faint noise and all-zero blocks.

    Do not flush the VAD or append an artificial finishing event. A stuck
    detector must fail even if the transcript after a manual flush is right.
    """
    cases = {"向上滑动": "swipe_up", "显示数字": "show_labels",
             "删除两个": "delete_chars:2", "返回": "go_back"}
    # A 60 ms burst at a few PCM steps, then 140 ms of digital silence.
    noise = np.random.default_rng(9).integers(-6, 7, (280, 320)).astype("f") / 32768
    noise[np.arange(280) % 10 >= 3] = 0

    def run(voice):
        pcm = noise.flatten()
        pcm[32000:32000 + len(voice)] += voice
        samples = lfilter([.962, -.962], [1, -.962], pcm * engine.gain).astype("f")
        return engine.run_pcm(samples, 2000 + len(voice) // 16)[1]

    if run(np.zeros(0, dtype="f")) != "-":
        raise AssertionError("A silent mic opening and closing triggered an action")
    delays = []
    for word, speech in zip(cases, speak(cases), strict=True):
        audio = np.pad(speech, (0, -len(speech) % 320))
        envelope = np.sqrt((audio.reshape(-1, 320)**2).mean(axis=1))
        peak = np.max(abs(audio))
        active = np.flatnonzero(envelope > peak * .012)
        clip = audio[active[0]*320:(active[-1]+1)*320] * .12 / peak
        action = run(clip)
        ends = [at for at in engine.times if at >= 0]
        if action != cases[word] or len(ends) != 1 or not 0 < ends[0] <= 800:
            raise AssertionError(("Gated mic endpoint", word, action, ends))
        delays.extend(ends)
    print("Gated mic: silence ignored, single actions", len(delays), "max endpoint ms", max(delays))


def varied_samples(engine, sequence, levels, rate):
    """One uninterrupted stream per pair. No detector reset between loud and soft commands."""
    prompts = {"重复一次": "repeat:1", "再来一次": "repeat:1", "重复三次": "repeat:3",
               "再来两遍": "repeat:2", "我以前": "-", "不要重复一次": "-"}
    names = ["向上滑动", *prompts]
    source = dict(zip(names, speak(names, rate), strict=True))

    def trim(x):
        voiced = np.flatnonzero(abs(x) > .006 * np.max(abs(x)))
        x = x[voiced[0]:voiced[-1]+1]
        # Reference level of a full 100 ms section, before inserting the two pieces.
        ref = np.sqrt((np.pad(x, (0, -len(x) % FRAME)).reshape(-1, FRAME)**2).mean(axis=1)).max()
        return x / ref

    rows = []
    for word, goal in prompts.items():
        for gap in ((350, 500, 700, 1000) if sequence else range(0, 100, 20)):
            for db in levels:
                if sequence:
                    sound = np.concatenate([trim(source[names[0]]), np.zeros(gap * 16, dtype="f"),
                                            trim(source[word]) * 10 ** ((db + 24) / 20)])
                    expect = "swipe_up" + ("+" + goal if goal != "-" else "")
                    level = -24
                else:
                    sound = np.pad(source[word], (gap * 16, 0))
                    expect, level = goal, db
                # Fix the noise seed across offsets so the variable is the timing of speech.
                rows.append([f"{word}@{gap}", expect, db, *engine.run(sound, word, level)])
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--level", type=int, choices=range(1, 11), default=8)
    parser.add_argument("--db", nargs="+", type=int, default=[-24, -48, -60])
    parser.add_argument("--details", action="store_true")
    parser.add_argument("--playback", action="store_true", help="Simulate the Android media-active flag, not hardware AEC")
    parser.add_argument("--room", action="store_true", help="Simulate room reflections and louder noise")
    parser.add_argument("--rate", type=int, choices=range(-4, 5), default=0, help="Offline SAPI speaking rate")
    parser.add_argument("--timing", action="store_true", help="Segmentation wait and second decode counts, excluding Android")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--grid", action="store_true", help="Check spoken cell selection vs tap and hold on a 60-cell grid")
    mode.add_argument("--labels", action="store_true", help="Check tap vs hold with 40 numbered buttons")
    mode.add_argument("--fillers", action="store_true", help="Test isolated filler filtering with fixed transcripts")
    mode.add_argument("--ambient", action="store_true", help="Check six types of background noise with numbered controls")
    mode.add_argument("--gated-silence", action="store_true", help="Test delayed endpoints on an intermittently muted mic")
    mode.add_argument("--repeat", action="store_true", help="Numbered screen just after a successful swipe")
    mode.add_argument("--repeat-negatives", action="store_true", help="Conversation and refusals after a swipe")
    mode.add_argument("--offsets", action="store_true", help="Shift speech by 0/20/40/60/80 ms within the capture block")
    mode.add_argument("--sequence", action="store_true", help="Loud swipe then a softer phrase without resetting capture")
    mode.add_argument("--conversation", action="store_true", help="Non-commands with ordinals, navigation and device words")
    mode.add_argument("--adjustments", action="store_true", help="One visible slider at 6, volume, clear and their negative controls")
    mode.add_argument("--editing", action="store_true", help="Focused text and final debug reminder, no device writes")
    args = parser.parse_args()
    if args.timing and (args.sequence or args.offsets):
        parser.error("Use --timing with single-utterance probes")
    words = {word: cmd["action"] for group in json.loads((ASSETS / "commands.json").read_text(
        encoding="utf8"))["groups"] for cmd in group["commands"] for word in [cmd["command"], *cmd["aliases"]]}
    if args.grid:
        words = {
            "第八格": "zoom_grid:8", "第八个": "zoom_grid:8", "第二格": "zoom_grid:2",
            "第二个": "zoom_grid:2", "第三格": "zoom_grid:3", "第三个": "zoom_grid:3",
            "第一格": "zoom_grid:1", "第十二格": "zoom_grid:12", "第四十格": "zoom_grid:40",
            "第六十格": "zoom_grid:60", "轻点": "tap", "点击二": "tap_grid:2",
            "点击第二格": "tap_grid:2", "长按第二格": "long_press_grid:2",
            "退回": "grid_back", "隐藏网格": "hide_grid",
        }
    if args.labels:
        numbers = list("一二三四五六七八九") + ["十", "十一", "十二", "十三", "十五", "二十", "二十一", "二十二", "二十八", "三十", "三十九"]
        values = [*range(1, 14), 15, 20, 21, 22, 28, 30, 39]
        words = {verb + word: f"{action}:{value}"
                 for verb, action in [("点击", "tap_number"), ("长按", "long_press_number")]
                 for word, value in zip(numbers, values, strict=True)}
    if args.repeat:
        words = {verb + ch + "次": f"repeat:{i}" for i, ch in enumerate("一二三四五六七八九十", 1)
                 for verb in ("重复", "再来")}
    if args.repeat_negatives:
        words = {w: "-" for w in (
            "我以前", "不以前", "我以前也这样", "他以前", "很久以前", "不是以前", "以前", "付以前",
            "重复一遍吗", "不要重复一次", "不重复一次", "别重复一次", "请勿重复一次", "我不想重复一次",
            "不用重复一次", "不要重复两次", "不要再来一次", "别再来一次", "不想再来一次", "再来一次机会",
            "再来一碗", "再来一个", "重复的意思", "这次", "第一次", "过一会儿", "我一次也没有", "四点十分",
            "这个东西", "第二次", "重复不了", "我说的是", "重复一切的意思", "不是重复五次",
            "重复一次是什么意思", "不要再说了")}
    if args.room and args.repeat:
        words = {verb + count + unit: "repeat:" + n for verb in ("重复", "再来")
                 for count, n in (("一", "1"), ("两", "2"), ("三", "3")) for unit in ("次", "遍")}
    if args.room and args.repeat_negatives:
        words = {word: "-" for word in (
            "我以前", "不以前", "我以前也用过", "不重复一次", "别重复一次", "请勿重复一次",
            "不要再来一次", "不是重复两次", "重复一次是什么意思", "重复一次吗", "再来一个", "再来一碗", "第一次", "第二次")}
    if args.conversation:
        words = {word: "-" for word in (
            "我以前", "不以前", "他以前", "我以前也这样", "现在几点了",
            "今天星期几", "接着说", "嗯", "我知道了", "声音好小",
            "别向上滑动", "不要向下滑动", "不要向左滑动", "别向右滑动", "不要返回",
            "别锁屏", "不要显示网格", "不要打开通知中心", "不用打开控制中心", "别显示数字",
            "不要点击二", "别点第二个", "不要长按第二个", "别再来一次", "不重复一次",
            "请勿重复一次", "我不想重复两次", "重复一次是什么意思", "再来一次机会", "这是第一格",
            "第二个问题", "这次不用了", "这里是长安", "我看到了", "他在说什么",
            "再来一碗", "谢谢你", "我以前没用过", "我们继续聊", "我只是说说",
        )}
    if args.adjustments:
        words = {
            "降低音量": "volume_down", "增加音量": "volume_up", "调低音量": "volume_down",
            "降低六": "AdjustSlider(number=6, increase=false)",
            "增加六": "AdjustSlider(number=6, increase=true)",
            "清空": "text_clear", "清空输入框": "text_clear",
            **{w: "-" for w in ("天空", "星空", "别清空", "取消", "三的亮", "别降低音量",
                               "降低饮料价格", "今天的天空", "我不想清空", "清空购物车")},
        }
    if args.editing:
        words = {
            "删一个字": "text_delete",
            "一个字": "-",
            "删除五个": "delete_chars:5",
            "删除六个": "delete_chars:6",
            "删六个": "delete_chars:6",
            "别删除一个字": "-",
            "不要删除五个字": "-",
            "删除五个文件": "-",
            "清空": "text_clear",
            "天空": "-",
            "把严改成消炎的炎": "replace_text:炎症",
            "把严肃的严改成消炎药的炎": "replace_text:炎症",
            "重置": "reset_round",
            "同志": "-",
            "充值": "-",
            "重置密码": "-",
        }
    if not (args.fillers or args.ambient or args.gated_silence or args.sequence or args.offsets):
        print(f"{sh.__version__}, {len(words)} phrases, {len(set(words.values()))} actions", flush=True)
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
    params = ["--grid"] if args.grid else ["--labels"] if args.labels or args.ambient else []
    if args.adjustments:
        params = ["6"]
    if args.editing:
        params = ["--final-reminder"]
    if args.repeat or args.repeat_negatives or args.ambient or args.gated_silence or args.sequence or args.offsets or args.conversation:
        params = ["--labels", "--after-swipe"]
    if args.playback:
        params.append("--playback")
    with subprocess.Popen([java, "-cp", classpath(), "com.voicecontrol.app.CommandReplay", str(args.level), *params],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, cwd=ROOT) as p:
        engine = Replay(p, args.room)
        if args.fillers or args.ambient or args.gated_silence:
            if args.fillers:
                check_fillers(engine)
            elif args.gated_silence:
                check_gated_silence(engine)
            else:
                check_ambient(engine, args.db)
            p.stdin.close()
            if p.wait():
                raise RuntimeError("Kotlin replay failed")
            return
        if args.sequence or args.offsets:
            rows = varied_samples(engine, args.sequence, args.db, args.rate)
        else:
            rows = []
            reviewed = dict.fromkeys(args.db, 0)
            for (word, goal), sound in zip(words.items(), speak(words, args.rate), strict=True):
                for db in args.db:
                    before = engine.second_passes
                    rows.append([word, goal, db, *engine.run(sound, word, db), *([engine.times] if args.timing else [])])
                    reviewed[db] += int(engine.second_passes > before)
        p.stdin.close()
        if p.wait():
            raise RuntimeError("Kotlin replay failed")
    for db in args.db:
        batch = [row for row in rows if row[2] == db]
        if args.timing:
            print(db, "probes with a second decode / total:", reviewed[db], "/", len(batch))
        if args.repeat_negatives or args.conversation:
            print(db, "conversation probes / unexpected actions (primary, with review):", len(batch),
                  *[sum(r[col] != "-" for r in batch) for col in (3, 4)])
            continue
        print(db, "correct / wrong / missed, primary only then with review (same build)")
        for col in (3, 4):
            correct = sum(row[col] == row[1] for row in batch)
            missed = sum(row[col] == "-" and row[1] != "-" or
                         args.sequence and row[col] == "swipe_up" and row[1].startswith("swipe_up+")
                         for row in batch)
            print(correct, len(batch)-correct-missed, missed)
        if args.timing:
            delays = [r[-1][0] for r in batch if r[4] == r[1] and len(r[-1]) == 1]
            if delays:
                print("Single correct decisions, segmentation wait (ms), n / median / p90:",
                      len(delays), *np.percentile(delays, [50, 90]))
    if args.details:
        print("details", json.dumps(rows, ensure_ascii=False))


if __name__ == "__main__":
    main()
