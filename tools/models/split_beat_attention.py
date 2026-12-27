#!/usr/bin/env python3
"""Rebuild the patch that turns beat_this_final0_q8.onnx into its low-memory form.

The model's time attention builds one time-by-time matrix per frequency band. Computing its query
rows in 16 slices gives the same numbers with a sixteenth of that matrix alive at once.
Working memory for a 30 s chunk: about 307 MB before, 68 MB after (ORT 1.29, x86, arena off).

The phone already holds the verified original, so only the changed graph nodes are shipped:
    python3 tools/models/split_beat_attention.py ORIGINAL.onnx PATCH.bin [SPLIT.onnx]
Needs `onnx`. Prints the size and SHA-256 that ModelPatch.kt pins.
"""
import sys

import numpy as np
import onnx
from onnx import helper, numpy_helper

import model_patch

PARTS, ROWS = 16, 94  # 16 x 94 covers the 1500-frame chunk; the last slice is open-ended.


def split(model):
    graph = model.graph
    producer = {out: node for node in graph.node for out in node.output}
    users = {}
    for node in graph.node:
        for name in node.input:
            users.setdefault(name, []).append(node)
    for i in range(PARTS + 1):
        edge = i * ROWS if i < PARTS else np.iinfo(np.int64).max
        graph.initializer.append(numpy_helper.from_array(np.array([edge], np.int64), f"bs_e{i}"))
    graph.initializer.append(numpy_helper.from_array(np.array([-2], np.int64), "bs_ax"))
    replacement, dropped = {}, set()
    for soft in graph.node:
        if soft.op_type != "Softmax" or "attnF" in soft.name:
            continue  # Attention over the 128 mel bands is small already.
        scores, (mix,) = producer[soft.input[0]], users[soft.output[0]]
        assert scores.op_type == mix.op_type == "MatMul" and mix.input[0] == soft.output[0], soft.name
        assert len(users[scores.output[0]]) == 1, soft.name
        block, nodes, outs = len(replacement), [], []
        for i in range(PARTS):
            p = f"bs{block}_{i}"
            nodes += [
                helper.make_node("Slice", [scores.input[0], f"bs_e{i}", f"bs_e{i + 1}", "bs_ax"], [p + "q"]),
                helper.make_node("MatMul", [p + "q", scores.input[1]], [p + "s"]),
                helper.make_node("Softmax", [p + "s"], [p + "p"], axis=-1),
                helper.make_node("MatMul", [p + "p", mix.input[1]], [p + "o"]),
            ]
            outs.append(p + "o")
        nodes.append(helper.make_node("Concat", outs, [mix.output[0]], axis=-2))
        replacement[mix.name] = nodes
        dropped |= {scores.name, soft.name, mix.name}
    assert len(replacement) == 9, len(replacement)
    order = []
    for node in graph.node:
        order += replacement.get(node.name, [] if node.name in dropped else [node])
    del graph.node[:]
    graph.node.extend(order)
    return model


def main():
    source = open(sys.argv[1], "rb").read()
    model = split(onnx.load_from_string(source))
    onnx.checker.check_model(model)
    model_patch.write(source, model, *sys.argv[2:4])


main()
