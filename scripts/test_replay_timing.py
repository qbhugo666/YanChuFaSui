"""Replay diagnostics without a phone, a model load or any personal audio."""
import io
import struct
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import numpy as np

from check_command_audio import Replay, endpoint_input, original_segment
from check_endpoint_latency import Cut, paired, preserves_order
from check_recorded_commands import aligned_action, lost_match, scenario


class ReplayTimingTest(unittest.TestCase):
    def test_one_split_or_extra_action_cannot_hide_a_drop_or_reversal(self):
        actions = ["home", "tap:4", "tap:4"]
        self.assertTrue(preserves_order(actions, ["home", "grid", "tap:4", "tap:4"]))
        self.assertFalse(preserves_order(actions, ["home", "grid", "tap:4"]))
        self.assertFalse(preserves_order(actions, ["tap:4", "home", "tap:4"]))
        self.assertFalse(preserves_order(actions, ["home", "tap:3", "tap:4"]))

    def test_timing_uses_same_unique_sound_and_action_in_both_directions(self):
        a = Cut(200, 530, 1400, "tap_number:3")
        b = Cut(220, 550, 950, "tap_number:3")
        self.assertEqual(list(paired([a], [b])), [(850, 400)])
        self.assertEqual(list(paired([b], [a])), [(400, 850)])
        for other in (Cut(200, 530, 850, "tap_number:4"),
                      Cut(200, 790, 1090, a.action), Cut(400, 530, 830, a.action)):
            self.assertFalse(list(paired([a], [other])))
        self.assertFalse(list(paired([a], [b, b])))
        self.assertFalse(list(paired([a, a], [b])))

    def test_only_detector_receives_conditioned_audio(self):
        samples = np.zeros(640, dtype="f")
        samples[5] = .1
        marked = samples.copy()
        marked[320:] = 1 / 32768
        vad = endpoint_input(io.BytesIO(), io.BytesIO(marked.astype(">f").tobytes()), samples, 320)
        part = SimpleNamespace(start=5, samples=vad[5:364])
        start, original = original_segment(part, vad, samples)
        self.assertEqual(start, 5)
        np.testing.assert_array_equal(original, samples[5:364])
        self.assertEqual(original[-1], 0)
        part.start += 1
        with self.assertRaises(AssertionError):
            original_segment(part, vad, samples)
        with self.assertRaises(RuntimeError):
            endpoint_input(io.BytesIO(), io.BytesIO(), samples, 320)

    def test_one_new_match_cannot_mask_a_lost_playback_command(self):
        prior = {"goal": "text_delete", "after": "text_delete", "playback": True}
        self.assertTrue(lost_match(prior, "text_delete", "-"))
        self.assertFalse(lost_match(prior, "text_delete", "text_delete"))
        self.assertFalse(lost_match({"goal": "repeat:2", "after": "-"}, "repeat:2", "repeat:2"))
        self.assertFalse(lost_match({}, "text_delete", "-"))

    def test_recording_comparisons_preserve_playback_and_the_original_page(self):
        self.assertEqual(scenario("删除"), ((), "text_delete"))
        self.assertEqual(scenario("删除", True), (("--playback",), "text_delete"))
        self.assertEqual(scenario("重复三次", True),
                         (("--labels", "--after-swipe", "--playback"), "repeat:3"))
        self.assertEqual(scenario("重置", True), (("--labels", "--final-reminder", "--playback"), "reset_round"))
        with self.assertRaises(ValueError):
            scenario("删除", "false")

    def test_personal_and_continuous_regressions_do_not_hide_behind_totals(self):
        sample = {"goal": "double_tap", "after": "-", "verified": ["fixed", "personal_continuous"]}
        self.assertTrue(lost_match(sample, "double_tap", "-"))
        self.assertTrue(lost_match(sample, "double_tap", "-", personal=True))
        self.assertFalse(lost_match(sample, "double_tap", "-", continuous=True))
        self.assertTrue(lost_match(sample, "double_tap", None, continuous=True, personal=True))
        self.assertFalse(lost_match(sample, "double_tap", "double_tap", continuous=True, personal=True))

    def test_alignment_uses_time_only_and_never_rewards_an_ambiguous_clip(self):
        case = {"startFrame": 10000, "frames": 8000}
        self.assertEqual(aligned_action(case, [(10256, 18256, "wrong")]), "wrong")
        self.assertEqual(aligned_action(case, [(9500, 18000, "-")]), "-")
        self.assertIsNone(aligned_action(case, [(10000, 14000, "first"), (14000, 18000, "next")]))
        self.assertIsNone(aligned_action(case, [(2000, 18000, "merged")]))
        self.assertIsNone(aligned_action(case, [(10000, 18000, "a"), (10320, 18000, "b")]))

    def test_only_a_real_second_inference_counts_even_if_it_returns_no_words(self):
        # Request one candidate, then return three empty decision strings.
        response = struct.pack(">iifihhh", 1, 0, 0.1, 0, 0, 0, 0)
        for first_size, voiced, expected in ((0, True, 0), (32, False, 0), (32, True, 1)):
            with self.subTest(first_size=first_size, voiced=voiced):
                engine = Replay.__new__(Replay)
                engine.stdin, engine.stdout = io.BytesIO(), io.BytesIO(response)
                engine.second_passes = 0
                engine.decode = lambda samples: ""
                check = SimpleNamespace(reset=lambda: None, empty=lambda: True,
                                        accept_waveform=lambda samples: None, is_speech_detected=lambda: voiced)
                engine.route("", first_size, check)
                self.assertEqual(engine.second_passes, expected)

    def test_filtered_audio_keeps_its_time_and_does_not_trigger_a_command(self):
        class Detector:
            front = SimpleNamespace(start=0, samples=np.zeros(1600, dtype="f"))

            def accept_waveform(self, frame):
                self.pending = True

            def is_speech_detected(self):
                return False

            def empty(self):
                return not self.pending

            def pop(self):
                self.pending = False

        engine = Replay.__new__(Replay)
        engine.frame, engine.cfg = 1600, None
        engine.stdin, engine.stdout = io.BytesIO(), io.BytesIO(bytes(3))
        words = iter(("first", "noise", "last"))
        engine.decode = lambda segment: next(words)
        engine.reject_filler = lambda word, segment: word == "noise"
        engine.route = lambda word, *args: (word, "", word)
        with patch("check_command_audio.sh.VoiceActivityDetector", return_value=Detector()):
            primary, reviewed, texts = engine.run_pcm(np.zeros(4800, dtype="f"), end_ms=50)
        self.assertEqual((primary, reviewed), ("first+last", "first+last"))
        self.assertEqual(texts, [["first", ""], ["noise", "filtered"], ["last", ""]])
        self.assertEqual(engine.times, [50, 150, 250])


if __name__ == "__main__":
    unittest.main()
