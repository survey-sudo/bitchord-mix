#!/usr/bin/env python3
"""Rebuild the patch that makes scnet.int8.onnx run in about a fifth of the memory.

    python3 tools/models/low_memory_scnet.py ORIGINAL.onnx PATCH.bin [MODEL.onnx]

What held 1 GB was not the model. ONNX Runtime plans ahead: when it knows two tensors have the same
shape, it keeps the first one's buffer until the second needs it. The Java API cannot turn that off,
but the planner needs known shapes. So the input's batch size becomes unknown, and every Reshape gets
its target from the graph input at run time. That alone goes from 1,081 to 344 MB.

Then two kinds of steps are cut, with exactly the same arithmetic:
- each LSTM runs its batch in PARTS pieces (its batch rows never interact),
- each decoder gate (Tile, Conv, Split, Sigmoid, Mul) runs in PARTS bands of frequency, one row overlap.
That gives 217 MB. Measured with ORT 1.29 on x86 with the arena off, for one [1, 4, 2049, 476] chunk.

It also takes the karaoke model (stems_scnet_q8.onnx): 731 to 191 MB for one [1, 4, 2049, 338] chunk, output
bit-identical. Its LSTMs are DynamicQuantizeLSTM, which scale each input by its own peak: cut in pieces they
give a different answer (29 dB), so they stay whole.
"""
import sys

import numpy as np
import onnx
from onnx import helper, numpy_helper, shape_inference

import model_patch

PARTS = 8


def low_memory(model):
    inferred = shape_inference.infer_shapes(model, data_prop=True).graph
    graph = model.graph
    shape = {v.name: [d.dim_value for d in v.type.tensor_type.shape.dim]
             for v in [*inferred.value_info, *inferred.input, *inferred.output]}
    constant = {i.name for i in graph.initializer}
    producer = {out: n for n in graph.node for out in n.output}
    users = {}
    for n in graph.node:
        for name in n.input:
            users.setdefault(name, []).append(n)
    added = {}

    def ints(name, value):
        added.setdefault(name, numpy_helper.from_array(np.asarray(value, np.int64), name))
        return name

    def at(value):
        return ints(f"lm_n{value}", [value])

    def edges(size):
        return [size * i // PARTS for i in range(PARTS + 1)]

    replacement, dropped = {}, set()
    counts = {"lstm": 0, "gate": 0, "reshape": 0}

    def lstm(n):
        assert not any(users.get(o) for o in n.output[1:]), "only the LSTM sequence output is used"
        cut, nodes, outs = edges(shape[n.input[0]][1]), [], []
        for i in range(PARTS):
            p = f"lm_l{counts['lstm']}_{i}"
            nodes.append(helper.make_node("Slice", [n.input[0], at(cut[i]), at(cut[i + 1]), at(1)], [p + "x"]))
            part = onnx.NodeProto()
            part.CopyFrom(n)
            part.name = p
            # The start states are zeros, which is what an LSTM uses when it is given none.
            weights = list(n.input)[1:4]
            del part.input[:], part.output[:]
            part.input.extend([p + "x", *weights])
            part.output.append(p + "y")
            nodes.append(part)
            outs.append(p + "y")
        nodes.append(helper.make_node("Concat", outs, [n.output[0]], axis=2))
        replacement[id(n)] = nodes
        counts["lstm"] += 1

    def gate(tile, conv, halves, sigmoid, product):
        size = shape[tile.input[0]][2]
        cut, nodes, outs = edges(size), [], []
        for i in range(PARTS):
            p = f"lm_g{counts['gate']}_{i}"
            low, high = max(0, cut[i] - 1), min(size, cut[i + 1] + 1)
            nodes.append(helper.make_node("Slice", [tile.input[0], at(low), at(high), at(2)], [p + "x"]))
            nodes.append(helper.make_node("Tile", [p + "x", tile.input[1]], [p + "t"]))
            part = onnx.NodeProto()
            part.CopyFrom(conv)
            part.name = p
            part.input[0] = p + "t"
            part.output[0] = p + "c"
            for a in part.attribute:
                if a.name == "pads":
                    del a.ints[:]
                    a.ints.extend([1 if i == 0 else 0, 1, 1 if i == PARTS - 1 else 0, 1])
            cutter = onnx.NodeProto()
            cutter.CopyFrom(halves)
            cutter.name = p + "s"
            cutter.input[0] = p + "c"
            local = dict(zip(halves.output, (p + "a", p + "b")))
            del cutter.output[:]
            cutter.output.extend(local.values())
            nodes += [part, cutter, helper.make_node("Sigmoid", [local[sigmoid.input[0]]], [p + "g"])]
            local[sigmoid.output[0]] = p + "g"
            nodes.append(helper.make_node("Mul", [local[x] for x in product.input], [p + "m"]))
            outs.append(p + "m")
        nodes.append(helper.make_node("Concat", outs, [product.output[0]], axis=2))
        replacement[id(product)] = nodes
        dropped.update(id(x) for x in (tile, conv, halves, sigmoid))
        counts["gate"] += 1

    for n in graph.node:
        if n.op_type == "LSTM":
            lstm(n)
        elif n.op_type == "Reshape" and n.input[1] in constant and all(shape.get(n.input[0]) or [0]):
            moved = onnx.NodeProto()
            moved.CopyFrom(n)
            moved.input[1] = f"lm_r{counts['reshape']}"
            replacement[id(n)] = [helper.make_node("Add", [n.input[1], "lm_zero"], [moved.input[1]]), moved]
            counts["reshape"] += 1
        elif n.op_type == "Conv" and n.input[0] in producer and producer[n.input[0]].op_type == "Tile":
            (halves,) = users[n.output[0]]
            (sigmoid,) = [u for o in halves.output for u in users[o] if u.op_type == "Sigmoid"]
            (product,) = users[sigmoid.output[0]]
            gate(producer[n.input[0]], n, halves, sigmoid, product)
    # The AutoMix stem model, or the karaoke one.
    assert counts in ({"lstm": 12, "gate": 3, "reshape": 54}, {"lstm": 0, "gate": 3, "reshape": 175}), counts

    order = [
        helper.make_node("Shape", [graph.input[0].name], ["lm_shape"]),
        helper.make_node("Gather", ["lm_shape", ints("lm_first", 0)], ["lm_batch"]),
        helper.make_node("Sub", ["lm_batch", ints("lm_one", 1)], ["lm_zero"]),
    ]
    for n in graph.node:
        order += replacement.get(id(n), [] if id(n) in dropped else [n])
    del graph.node[:], graph.value_info[:]
    graph.node.extend(order)
    graph.initializer.extend(added.values())
    graph.input[0].type.tensor_type.shape.dim[0].Clear()
    return model


def main():
    source = open(sys.argv[1], "rb").read()
    model = low_memory(onnx.load_from_string(source))
    onnx.checker.check_model(model)
    model_patch.write(source, model, *sys.argv[2:4])


if __name__ == "__main__":
    main()
