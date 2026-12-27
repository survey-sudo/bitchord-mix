"""Writes the patches that ModelPatch.kt applies on the phone.

Patch: gzip of "BTSPLIT1", then records of int64 offset + int32 length (big endian). A record copies
that range of the original; offset -1 means the bytes follow in the patch instead.
"""
import gzip
import hashlib
import struct


def patch(original, target, *models):
    """Copy every serialized node and tensor the original also has; the rest goes in the patch.

    [target] may hold several models one after the other, given in that order.
    """
    ops, at, pos = [], 0, 0

    def emit(offset, length, data=b""):
        if offset >= 0 and ops and ops[-1][0] >= 0 and ops[-1][0] + ops[-1][1] == offset:
            ops[-1][1] += length
        elif offset < 0 and ops and ops[-1][0] < 0:
            ops[-1][1] += length
            ops[-1][2] += data
        else:
            ops.append([offset, length, data])

    for item in [i for m in models for i in [*m.graph.node, *m.graph.initializer]]:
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


def write(source, model, patch_path, model_path=None):
    """Write the patch from [source] bytes to [model] and print what ModelPatch.kt pins."""
    target = model.SerializeToString()
    data, records = patch(source, target, model)
    with open(patch_path, "wb") as out:
        out.write(data)
    if model_path:
        with open(model_path, "wb") as out:
            out.write(target)
    print(f"patch {len(data)} bytes, {records} records")
    print(f"model {len(target)} bytes sha256 {hashlib.sha256(target).hexdigest()}")
