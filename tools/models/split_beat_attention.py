#!/usr/bin/env python3
"""Rebuild the patch that turns beat_this_final0_q8.onnx into its low-memory form.

The model's time attention builds one time-by-time matrix per frequency band. Computing its query
rows in 16 slices gives the same numbers with a sixteenth of that matrix alive at once.
Working memory for a 30 s chunk: about 307 MB before, 68 MB after (ORT 1.29, x86, arena off).

The phone already holds the verified original, so only the changed graph nodes are shipped:
    python3 tools/models/split_beat_attention.py ORIGINAL.onnx PATCH.bin [SPLIT.onnx]
Needs `onnx`. Prints the size and SHA-256 that BeatModelSplit.kt pins.

Patch: gzip of "BTSPLIT1", then records of int64 offset + int32 length (big endian). A record copies
that range of the original; offset -1 means the bytes follow in the patch instead.
"""
import gzip
import hashlib
import struct
import sys

import numpy as np
import onnx
from onnx import helper, numpy_helper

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


def patch(original, target, model):
    """Copy every serialized node and tensor the original also has; the rest goes in the patch."""
    ops, at, pos = [], 0, 0

    def emit(offset, length, data=b""):
        if offset >= 0 and ops and ops[-1][0] >= 0 and ops[-1][0] + ops[-1][1] == offset:
            ops[-1][1] += length
        elif offset < 0 and ops and ops[-1][0] < 0:
            ops[-1][1] += length
            ops[-1][2] += data
        else:
            ops.append([offset, length, data])

    for item in list(model.graph.node) + list(model.graph.initializer):
        raw = item.SerializeToString()
        start = target.index(raw, at)
        emit(-1, start - at, target[at:start]) if start > at else None
        found = original.find(raw, pos)
        if found < 0:
            found = original.find(raw)
        if found >= 0 and len(raw) > 32:
            emit(found, len(raw))
            pos = found
        else:
            emit(-1, len(raw), raw)
        at = start + len(raw)
    emit(-1, len(target) - at, target[at:]) if at < len(target) else None
    # Swallow the few framing bytes between two neighbouring copies when the original has them too.
    merged = []
    for op in ops:
        if len(merged) > 1 and op[0] >= 0 and merged[-1][0] < 0 and merged[-2][0] >= 0:
            a, lit = merged[-2], merged[-1]
            end = a[0] + a[1]
            if end + lit[1] == op[0] and original[end:op[0]] == lit[2]:
                merged.pop()
                a[1] += lit[1] + op[1]
                continue
        merged.append(op)
    blob = b"BTSPLIT1" + b"".join(struct.pack(">qi", o, n) + d for o, n, d in merged)
    return gzip.compress(blob, 9, mtime=0), len(merged)


def main():
    source = open(sys.argv[1], "rb").read()
    model = split(onnx.load_from_string(source))
    onnx.checker.check_model(model)
    target = model.SerializeToString()
    data, records = patch(source, target, model)
    open(sys.argv[2], "wb").write(data)
    if len(sys.argv) > 3:
        open(sys.argv[3], "wb").write(target)
    print(f"patch {len(data)} bytes, {records} records")
    print(f"split {len(target)} bytes sha256 {hashlib.sha256(target).hexdigest()}")


main()
