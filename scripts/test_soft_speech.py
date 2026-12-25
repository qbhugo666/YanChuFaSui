"""Level comparisons use synthetic PCM, with no model, recording or phone required."""
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import wave

import numpy as np

from check_soft_speech import compare, decoder_id, labelled, prepare, quiet_probes, quiet_windows, scores


class SoftSpeechReplayTest(unittest.TestCase):
    def test_night_check_preserves_real_samples_and_removes_duplicate_windows(self):
        raw = np.tile(np.array([23, -17], dtype="<i2"), 16000)
        with tempfile.TemporaryDirectory() as folder:
            clip = Path(folder) / "04-01-01_voice_1700000000000_L8_daily.wav"
            with wave.open(str(clip), "wb") as wav:
                wav.setparams((2, 2, 16000, 0, "NONE", ""))
                wav.writeframes(np.column_stack((raw, raw * 3)).tobytes() * 2)
            probe, = quiet_probes(Path(folder))
            self.assertEqual((probe.expected, probe.flags), ("-", ("--labels", "--after-swipe")))
            np.testing.assert_array_equal(raw, probe.raw)

    def test_report_tracks_decoder_but_still_allows_new_graph_on_same_samples(self):
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "tokens.txt"
            file.write_bytes(b"old")
            old = dict(conditions={}, cases={}, decoder=decoder_id([file]))
            file.write_bytes(b"new")
            new = dict(old, decoder=decoder_id([file]))
            self.assertNotEqual(old["decoder"], new["decoder"])
            self.assertNotIn(folder, str(new["decoder"]))
            self.assertEqual(compare(old, new), ([], [], []))

    def test_only_low_level_nonzero_room_audio_is_mixed_without_attenuation(self):
        with tempfile.TemporaryDirectory() as folder:
            for hour, amplitude in ((1, 0), (2, 25), (3, 500), (7, 25)):
                clip = Path(folder) / f"{hour:02d}-01-01_voice_1700000000000_L8_daily.wav"
                with wave.open(str(clip), "wb") as wav:
                    wav.setparams((2, 2, 16000, 0, "NONE", ""))
                    wav.writeframes(np.full((64000, 2), amplitude, dtype="<i2").tobytes())
            room, = quiet_windows(Path(folder))
            raw = np.full(8000, 2000, dtype="<i2")
            a = prepare(raw, 1, 0, 320, room)
            b = prepare(raw, 1, 24, 320, room)
            np.testing.assert_array_equal(a[:16000], b[:16000])
            self.assertNotEqual(a[0], 0)
            self.assertLess(b[16000], a[16000])
            self.assertEqual(room.max(), 25 / 32768)

    def test_actual_channel_replays_once_and_simulated_duplicates_require_the_original(self):
        with tempfile.TemporaryDirectory() as folder:
            report = Path(folder) / "local.html"
            clip = report.with_name("voice_1700000000000_L8_daily.wav")
            raw = np.arange(5600, dtype="<i2")
            audio = np.column_stack((raw, -raw)).tobytes()
            with wave.open(str(clip), "wb") as wav:
                wav.setparams((2, 2, 16000, 0, "NONE", ""))
                wav.writeframes(audio)
            case = dict(file=clip.name, startFrame=2560, frames=3040, expected=None,
                        sha256=hashlib.sha256(audio).hexdigest())
            simulated = dict(case, playback=True)
            with patch("check_soft_speech.read_manifest", return_value=[case, simulated]):
                sample, = labelled([report])
                np.testing.assert_array_equal(sample.raw, raw)
            for invalid in ([simulated], [case, case], [dict(case, sha256="wrong")]):
                with patch("check_soft_speech.read_manifest", return_value=invalid):
                    with self.assertRaises(ValueError):
                        list(labelled([report]))

    def test_rebuild_from_device_samples_once_and_keep_linear_range(self):
        raw = np.zeros(12345, dtype="<i2")
        raw[0] = 4096
        l5 = prepare(raw, 1, 0, 320)
        self.assertEqual(len(l5) % 320, 0)
        self.assertTrue(np.all(l5[:16000] == 0))
        self.assertAlmostEqual(l5[16000], .962 * 4096 / 32768, places=6)
        self.assertAlmostEqual(prepare(raw, 1.75, 0, 320)[16000], 1.75 * l5[16000], places=6)
        self.assertAlmostEqual(prepare(raw, 1, 24, 320)[16000],
                               .962 * round(4096 * 10 ** (-24 / 20)) / 32768, places=6)
        with self.assertRaises(ValueError):
            prepare(l5, 1, 0, 320)

    def test_reference_audio_and_incompatible_conditions_cannot_be_silently_compared(self):
        old = {"conditions": {"reference": None}, "cases": {"a": {"result": "matched"}}}
        with self.assertRaises(ValueError):
            compare(old, dict(old, conditions={"reference": "private"}))
        with self.assertRaises(ValueError):
            compare(old, dict(old, cases={}))

    def test_success_cannot_hide_misses_or_wrong_actions_elsewhere(self):
        ok, miss, wrong = (dict(result=key, primary=False) for key in ("matched", "missed", "wrong"))
        before = {"conditions": {}, "cases": {"old": ok, "new": miss, "other": miss}}
        after = {"conditions": {}, "cases": {"old": miss, "new": ok, "other": wrong}}
        self.assertEqual(compare(before, after), (["old"], [("new", "primary absent")], ["other"]))

    def test_changed_wrong_action_is_still_a_regression(self):
        before = {"conditions": {}, "cases": {"test": dict(result="wrong", wrong_action="a")}}
        after = {"conditions": {}, "cases": {"test": dict(result="wrong", wrong_action="b")}}
        self.assertEqual(compare(before, after), ([], [], ["test"]))
        self.assertEqual(compare(before, before), ([], [], []))

    def test_no_action_cases_do_not_inflate_command_hits(self):
        rows = [dict(negative=True, result="matched"), dict(negative=True, result="wrong"),
                dict(negative=False, primary=False, decodes=0, result="missed"),
                dict(negative=False, primary=False, decodes=1, result="matched")]
        self.assertEqual(scores(rows), dict(negative=2, unexpected=1, commands=2, missed=1,
                                            matched=1, no_decode=1, primary_absent=2, soft_hits=1))


if __name__ == "__main__":
    unittest.main()
