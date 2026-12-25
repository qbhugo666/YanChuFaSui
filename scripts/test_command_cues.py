"""Execute the production command graph on small deterministic logits. No audio or device."""
import hashlib
import unittest

import numpy as np
import onnxruntime as ort
from onnx import TensorProto, helper

import build_command_cues as cues


TOKENS = (cues.SOURCE / "tokens.txt").read_bytes()
SYMBOLS = {key: int(index) for key, index in
           (line.rsplit(" ", 1) for line in TOKENS.decode("utf8").splitlines())}
CONTROL = ("<|zh|>", "<|NEUTRAL|>", "<|Speech|>", "<|woitn|>")
BLANK = "<unk>"


def stub(opset=13):
    def tensor(name):
        return helper.make_tensor_value_info(name, TensorProto.FLOAT, ["B", "T", len(SYMBOLS)])

    graph = helper.make_graph([helper.make_node("Identity", ["source"], ["logits"])],
                              "test", [tensor("source")], [tensor("logits")])
    return helper.make_model(graph, opset_imports=[helper.make_opsetid("", opset)], ir_version=8)


def logits(*frames, controls=CONTROL):
    """A tuple in a frame gives the winning token followed by its alternatives."""
    rows = (*controls, *frames)
    result = np.full((1, len(rows), len(SYMBOLS)), -100, dtype=np.float32)
    for i, row in enumerate(rows):
        for rank, key in enumerate(row if isinstance(row, tuple) else (row,)):
            result[0, i, SYMBOLS[key]] = 20 - rank / 4
    return result


def transcript(scores):
    # SenseVoice skips the first four tokens *after* greedy CTC collapse.
    best = scores.argmax(axis=-1).tolist()
    return [(i, token) for i, token in enumerate(best)
            if token != 0 and (not i or best[i - 1] != token)][4:]


class CommandCueTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        model = stub()
        cues.annotate(model, SYMBOLS)
        options = ort.SessionOptions()
        options.intra_op_num_threads = 1
        cls.runtime = ort.InferenceSession(model.SerializeToString(), sess_options=options,
                                           providers=["CPUExecutionProvider"])

    def check(self, raw, expected=None):
        original = raw.copy()
        result, = self.runtime.run(None, {"source": raw})
        self.assertEqual(result.shape, original.shape)
        self.assertEqual(result.dtype, original.dtype)
        self.assertEqual(transcript(result[0]), transcript(original[0]))
        if expected is not None:
            token = SYMBOLS[f"<|SPECIAL_TOKEN_{cues.WORDS.index(expected) + 1}|>"]
            self.assertEqual(result[0, 2].argmax(), token)
            self.assertGreater(result[0, 2, token], original[0, 2].max())
            original[0, 2, token] = result[0, 2, token]
        # Even the other scores in the event row and nonwinning text tokens must be unchanged.
        np.testing.assert_array_equal(original, result)

    def test_real_vocabulary_and_every_competing_command(self):
        self.assertEqual(hashlib.sha256(TOKENS).hexdigest(), cues.TOKENS_HASH)
        self.assertEqual(len(set(cues.WORDS)), 35)
        for word in cues.WORDS:
            with self.subTest(word=word):
                self.check(logits(*word), word)
                # Change the transcript but leave one complete runner-up.
                self.check(logits(("啊", word[0]), *word[1:]), word)

    def test_alternatives_cannot_replace_original_transcript(self):
        self.check(logits(("双", "庄"), ("机", "击")), "双击")
        self.check(logits(("生", "向"), ("育", "右"), ("活", "滑"), "动"), "向右滑动")
        self.check(logits("双", "击", "<|SPECIAL_TOKEN_1|>"))

    def test_non_speech_is_never_overwritten(self):
        for kind in ("nospeech", "BGM", "Laughter", "Speech_Noise", "Cough", "Sneeze", "Breath"):
            with self.subTest(event=kind):
                self.check(logits("双", "击", controls=(*CONTROL[:2], f"<|{kind}|>", CONTROL[3])))

    def test_blanks_and_repeated_frames_follow_ctc(self):
        self.check(logits())  # No acoustic frames. The CTC reducer must never run on an empty axis.
        self.check(logits(BLANK))
        self.check(logits(*([BLANK] * 12)))
        self.check(logits(BLANK, "返", "返", BLANK, "回", "回", BLANK), "返回")
        self.check(logits("返", BLANK, "返", "回"))
        self.check(logits(BLANK, ("返", "向"), ("返", "下"), ("回", "滑"), ("回", "动")), "返回")

    def test_missing_extra_unordered_or_negated_syllables_do_not_compete(self):
        for text in ("双", "击双", "滑动", "向滑动", "向下慢滑动", "别双击", "不要返回",
                     "请不要向下滑动", "别重复一次", "再说一次", "双击屏幕", "返回再双击"):
            with self.subTest(text=text):
                self.check(logits(*text))

    def test_conflicting_directions_and_counts_leave_speech_untouched(self):
        self.check(logits("向", ("上", "下"), "滑", "动"))
        self.check(logits("向", ("左", "右"), "滑", "动"))
        self.check(logits("重", "复", ("三", "两"), "次"))

    def test_agreement_needs_both_sufficient_rank_and_score(self):
        self.check(logits(("作", "桌"), "面"), "桌面")
        self.check(logits(("作", "坐", "做", "左", "桌"), "面"))
        weak = logits(("作", "桌"), "面")
        weak[0, 4, SYMBOLS["桌"]] = 16.49
        self.check(weak)
        weak[0, 4, SYMBOLS["桌"]] = 16.5
        self.check(weak, "桌面")

    def test_only_complete_short_sequences_can_be_tagged(self):
        limit = ["返", "回"] + [BLANK] * 38
        self.check(logits(*limit), "返回")
        self.check(logits(*limit, BLANK))
        self.check(logits(*limit, "家"))

    def test_ctc_neighbours_cannot_merge_with_new_or_previous_event(self):
        for index in (1, 3):
            for neighbour in ("<|Speech|>", "<|SPECIAL_TOKEN_1|>"):
                controls = list(CONTROL)
                controls[index] = neighbour
                with self.subTest(index=index, adjacent=neighbour):
                    self.check(logits("双", "击", controls=controls))

    def test_missing_or_collapsed_control_positions_never_tag_the_wrong_symbol(self):
        for index in range(4):
            controls = list(CONTROL)
            controls[index] = BLANK
            with self.subTest(blank=index):
                self.check(logits("返", "回", controls=controls))
        self.check(logits("双", "击", controls=(CONTROL[0], CONTROL[0], *CONTROL[2:])))

    def test_batch_members_are_independent(self):
        conflict = logits("向", ("左", "右"), "滑", "动")
        commands = [logits(*"向右滑动"), conflict, logits(*"控制中心")]
        grouped, = self.runtime.run(None, {"source": np.concatenate(commands)})
        for i, command in enumerate(commands):
            single, = self.runtime.run(None, {"source": command})
            np.testing.assert_array_equal(grouped[i], single[0])

    def test_unexpected_graph_or_changed_tokens_are_rejected(self):
        for model, symbols in ((stub(12), SYMBOLS), (stub(), {**SYMBOLS, BLANK: 1}),
                               (stub(), {**SYMBOLS, "<|Speech|>": 0})):
            with self.assertRaises(ValueError):
                cues.annotate(model, symbols)


if __name__ == "__main__":
    unittest.main()
