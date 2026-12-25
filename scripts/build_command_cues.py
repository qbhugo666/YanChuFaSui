"""Annotate SenseVoice's speech event with a competing whole-command hypothesis.

The greedy transcript and learned parameters are unchanged. The only modified
row is the event (index 2), never a language, ITN or transcript frame. Pin the
source format because the four metadata rows are specific to this export.
"""
import argparse
import hashlib
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper


SOURCE = Path(__file__).resolve().parents[1] / "app/src/main/assets"
DEFAULT_OUTPUT = SOURCE.parents[2] / "build/generated/commandCues"
MODEL_HASH = "12ca1a2ae7ecf3e0019ef2822307ee0b5cadc9196569e379b4c4026f8205276d"
TOKENS_HASH = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
WORDS = ("双击", "轻点", "长按", "返回", "桌面", "最近任务", "显示数字", "显示网格", "隐藏显示",
         "向上滑动", "向下滑动", "向左滑动", "向右滑动", "通知中心", "控制中心", "增加音量", "降低音量",
         "上滑", "下滑", "左滑", "右滑", "网格", "编号", "下一个", "下一条",
         "重复一次", "重复两次", "重复三次", "重复四次", "重复五次",
         "重复六次", "重复七次", "重复八次", "重复九次", "重复十次")


def annotate(model, symbols):
    graph = model.graph
    source = graph.node[-1]
    if (list(source.output) != ["logits"] or model.opset_import[0].version != 13 or
            symbols.get("<|Speech|>") != 24993 or symbols.get("<unk>") != 0):
        raise ValueError("Unexpected original recognition graph")
    source.output[0] = raw = "vc/base"
    def const(name, data, dtype=np.int64):
        key = "vc/" + name
        graph.initializer.append(numpy_helper.from_array(np.array(data, dtype=dtype), key))
        return key

    def op(kind, *args, outputs=None, **attrs):
        names = outputs or ["vc/n" + str(len(graph.node))]
        graph.node.append(helper.make_node(kind, list(args), names, **attrs))
        return names[0]

    def take(x, start, end):
        return op("Slice", x, const(f"start{len(graph.node)}", [start]),
                  const(f"end{len(graph.node)}", [end]), axis1)

    zero, one, axis1, axis2 = const("z", 0), const("one", 1), const("t", [1]), const("v", [2])
    def at(x, index, axis):
        return op("Gather", x, const(f"i{len(graph.node)}", index), axis=axis)

    # The app only consults cues for short commands. Cap the work for long dictation.
    # TopK also supplies the original winner. Only nonblank CTC emissions count.
    scores, ids = "vc/scores", "vc/ids"
    k = 12
    length = at(op("Shape", raw), [1], 0)
    short = op("LessOrEqual", length, const("max", [44]))
    end = op("Where", short, "vc/max", const("skip", [5]))
    frames = op("Slice", raw, const("begin", [4]), end, axis1)
    # A four-row (metadata only) output must never reach a reduction on an empty
    # axis. The sentinel has blank ID 0 and never changes the original output.
    blank = op("ConstantOfShape", op("Shape", take(raw, 0, 1)))
    op("TopK", op("Concat", frames, blank, axis=1), const("k", [k]), outputs=[scores, ids], axis=2)
    best = at(ids, 0, 2)
    controls = op("ArgMax", take(raw, 0, 4), axis=2, keepdims=0)
    prev = op("Concat", at(controls, [3], 1), take(best, 0, -1), axis=1)
    emit = op("Not", op("Or", op("Equal", best, prev), op("Equal", best, zero)))
    position = op("CumSum", op("Cast", emit, to=TensorProto.INT64), one)

    # A candidate must cover every syllable, in order, with no missing or extra
    # syllables. Disjoint fragments of a longer request can never form a cue.
    width = max(map(len, WORDS))
    table = np.full((width + 1, len(WORDS)), -1, dtype=np.int64)
    margin = np.full_like(table, 3.5, dtype=np.float32)
    rank = np.full_like(table, 4)
    for j, word in enumerate(WORDS):
        for i, ch in enumerate(word, 1):
            table[i, j] = symbols[ch]
        if word.startswith("重复"):
            margin[3, j], rank[3, j] = 4, 5
        if word == "重复一次":
            margin[1, j], rank[1, j], rank[2, j] = 4, 12, 12
        if word.endswith("击"):
            # The final ji sound must also agree in the transcript.
            margin[len(word), j], rank[len(word), j] = 9, 8
    pos = op("Min", position, const("limit", width))
    def lookup(name, matrix):
        return op("Unsqueeze", op("Gather", const(name, matrix, matrix.dtype), pos, axis=0), const(name + "_d", [3]))
    gap = op("Unsqueeze", op("Sub", at(scores, [0], 2), scores), axis2)
    hit = op("And", op("Equal", op("Unsqueeze", ids, axis2), lookup("vocab", table)),
             op("And", op("LessOrEqual", gap, lookup("margin", margin)),
                op("Less", const("ranks", list(range(k))), lookup("rank", rank))))
    # A word competes with all its neighbours. In a tie, keep the ordinary result.
    valid = op("ReduceMax", op("Cast", hit, to=TensorProto.FLOAT), axes=[3], keepdims=0)
    valid = op("Where", op("Unsqueeze", emit, axis2), valid, const("valid", 1., np.float32))
    complete = op("Equal", at(position, [-1], 1), const("lengths", list(map(len, WORDS))))
    matches = op("Where", complete, op("ReduceMin", valid, axes=[1], keepdims=0), const("no", 0., np.float32))
    single = op("Equal", op("ReduceSum", matches, axis1, keepdims=1), "vc/valid")
    event = at(controls, [2], 1)
    active = op("And", single, op("Equal", event, const("speech", symbols["<|Speech|>"])))
    # Preserve the original event for longer sentences. Check neighbouring
    # control symbols too so CTC collapse cannot remove a transcript token.
    active = op("And", active, short)
    for index in (0, 1, 3):
        active = op("And", active, op("Greater", at(controls, [index], 1), zero))
    active = op("And", active, op("Not", op("Equal", at(controls, [0], 1), at(controls, [1], 1))))
    for index in (1, 3):
        adjacent = at(controls, [index], 1)
        active = op("And", active, op("Less", adjacent, const(f"special{index}", 25020)))
        active = op("And", active, op("Not", op("Equal", adjacent, "vc/speech")))
    # Only unused event symbols receive a higher score. Original speech rows
    # travel directly to the decoder. Do not change CTC sequence length or IDs.
    row = take(raw, 2, 3)
    free = take(op("Transpose", row, perm=[0, 2, 1]), 25020, 25055)
    change = op("Unsqueeze", op("And", active, op("Equal", matches, "vc/valid")), axis2)
    tagged = op("Where", change, const("winner", 1.e6, np.float32), free)
    left = op("Slice", row, const("lo", [0]), const("hi", [25020]), axis2)
    event_out = op("Concat", left, op("Transpose", tagged, perm=[0, 2, 1]), axis=2)
    op("Concat", take(raw, 0, 2), event_out, take(raw, 3, 2147483647), axis=1, outputs=["logits"])
    onnx.checker.check_model(model)


def build(dest):
    path = SOURCE / "sensevoice.int8.onnx"
    tokens = (SOURCE / "tokens.txt").read_bytes()
    with path.open("rb") as src:
        digest = hashlib.file_digest(src, "sha256").hexdigest()
    if digest != MODEL_HASH or hashlib.sha256(tokens).hexdigest() != TOKENS_HASH:
        raise ValueError("SenseVoice export changed. Verify event, blank ID and vocabulary before rebuilding.")
    vocab = tokens.decode("utf8").splitlines()
    symbols = {t: int(n) for t, n in (line.rsplit(" ", 1) for line in vocab)}
    if len(WORDS) != len(set(WORDS)) or len(WORDS) != 35:
        raise ValueError("Expected 35 distinct speech cue labels")
    for n, word in enumerate(WORDS, 1):
        index = 25019 + n
        if vocab[index] != f"<|SPECIAL_TOKEN_{n}|> {index}":
            raise ValueError("Unexpected reserved vocabulary")
    model = onnx.load(path)
    annotate(model, symbols)
    dest.mkdir(parents=True, exist_ok=True)
    onnx.save(model, dest / "commands.onnx")
    # Keep tokens.txt byte-for-byte. Only the event field can instantiate a cue.
    # The generated index and model share a single ordered list of actions.
    kotlin = dest / "kotlin"
    kotlin.mkdir(exist_ok=True)
    mapping = "".join(f'            "<|SPECIAL_TOKEN_{i}|>" -> CommandCue("{w}")\n'
                      for i, w in enumerate(WORDS, 1))
    (kotlin / "CommandCue.kt").write_text(
        "package com.voicecontrol.app\n\n"
        "// Generated from the exported graph's event table. Never parse transcript text here.\n"
        "internal class CommandCue private constructor(val word: String) {\n"
        "    companion object {\n"
        "        fun fromEvent(event: String?): CommandCue? = when (event) {\n"
        + mapping +
        "            else -> null\n"
        "        }\n"
        "    }\n"
        "}\n", encoding="utf8", newline="\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=DEFAULT_OUTPUT)
    build(parser.parse_args().out)
