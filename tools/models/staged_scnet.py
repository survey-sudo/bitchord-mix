#!/usr/bin/env python3
"""Build the patch that turns scnet.int8.onnx into the same model in 11 stages, run one after the other.

    python3 tools/models/staged_scnet.py ORIGINAL.onnx PATCH.bin [STAGES.bin]

The low-memory model (low_memory_scnet.py) still needs 294 MB for one chunk, mostly for results that only wait and
for a 60 MB output built in one piece. A stage loads its own weights only. Stages 1 and 10 look at most two frames
sideways in time, so they run in time slices with two spare frames on each side. Nothing in the arithmetic changes:
the output is bit-identical to the low-memory model (4 songs, tone, clicks, silence). StagedStemModel.kt runs it.

STAGES.bin: "BTSTAGE1", int32 length of the plan, the plan as text, then the models. Plan: one line per stage
"offset length slices pad inputs outputs", then one line per input and output: "name d0 d1 ...". Offsets count from
the end of the plan.
"""
import gzip
import hashlib
import struct
import sys

import onnx
from onnx import TensorProto, helper, shape_inference

import model_patch
from low_memory_scnet import low_memory

#         inputs                    outputs                 slices, spare frames
STAGES = [
    (["mix_spec"],                  ["_ni"],                1, 0),
    (["_ni"],                       ["_nm", "_np", "_ns"],  4, 2),
    (["_nm", "_np", "_ns"],         ["_10a", "_tw"],        1, 0),
    (["_10a"],                      ["_12s"],               1, 0),
    (["_12s"],                      ["_13r"],               1, 0),
    (["_13r"],                      ["_168"],               1, 0),
    (["_168"],                      ["_177"],               1, 0),
    (["_177"],                      ["_19o"],               1, 0),
    (["_19o"],                      ["_1ai"],               1, 0),
    (["_10a", "_1ai", "_tw"],       ["_1b6"],               1, 0),
    (["_1b6", "_ni"],               ["stems_spec"],         7, 2),
]


def stage(model, shape, inputs, outputs):
    """The nodes that make [outputs] from [inputs]. Dimensions stay open, so the planner cannot hold buffers back."""
    needed, nodes = set(outputs), []
    for n in reversed(model.graph.node):
        if n.output[0] == "lm_zero" or any(o in inputs for o in n.output):
            continue
        if any(o in needed for o in n.output):
            nodes.append(n)
            needed.update(x for x in n.input if x)
    assert "mix_spec" in inputs or "mix_spec" not in needed, f"{outputs} needs more than {inputs}"

    def value(name):
        return helper.make_tensor_value_info(name, TensorProto.FLOAT, [None] * len(shape[name]))

    given = [value(x) for x in inputs]
    if any("lm_zero" in n.input for n in nodes):
        given.append(helper.make_tensor_value_info("lm_zero", TensorProto.INT64, [None]))
    weights = [i for i in model.graph.initializer if i.name in needed]
    graph = helper.make_graph(nodes[::-1], "stage", given, [value(x) for x in outputs], weights)
    made = helper.make_model(graph, opset_imports=model.opset_import, ir_version=model.ir_version)
    onnx.checker.check_model(made)
    return made


def main():
    source = open(sys.argv[1], "rb").read()
    model = low_memory(onnx.load_from_string(source))
    known = onnx.load_from_string(model.SerializeToString())
    known.graph.input[0].type.tensor_type.shape.dim[0].dim_value = 1
    graph = shape_inference.infer_shapes(known, data_prop=True).graph
    shape = {v.name: [d.dim_value for d in v.type.tensor_type.shape.dim]
             for v in [*graph.value_info, *graph.input, *graph.output]}
    models = [stage(model, shape, i, o) for i, o, _, _ in STAGES]
    blobs = [m.SerializeToString() for m in models]
    plan, at = [], 0
    for (inputs, outputs, slices, spare), blob in zip(STAGES, blobs):
        plan.append(f"{at} {len(blob)} {slices} {spare} {len(inputs)} {len(outputs)}")
        plan += [" ".join([x, *map(str, shape[x])]) for x in inputs + outputs]
        at += len(blob)
    text = ("\n".join(plan) + "\n").encode()
    target = b"BTSTAGE1" + struct.pack(">i", len(text)) + text + b"".join(blobs)
    data, records = model_patch.patch(source, target, *models)
    open(sys.argv[2], "wb").write(data)
    if len(sys.argv) > 3:
        open(sys.argv[3], "wb").write(target)
    print(f"patch {len(data)} bytes, {records} records")
    print(f"stages {len(target)} bytes sha256 {hashlib.sha256(target).hexdigest()}")
    # Apply the patch as ModelPatch.kt does.
    raw, built, pos = gzip.decompress(data), b"", 8
    while pos < len(raw):
        offset, length = struct.unpack(">qi", raw[pos:pos + 12])
        pos += 12
        built += source[offset:offset + length] if offset >= 0 else raw[pos:pos + length]
        pos += length if offset < 0 else 0
    assert built == target, "the patch does not rebuild the stages"


if __name__ == "__main__":
    main()
