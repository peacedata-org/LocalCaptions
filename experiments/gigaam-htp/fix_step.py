"""Specialize the pinned streaming ONNX for the HTP spike (not a shipping model).

python fix_step.py INPUT.onnx OUTPUT.onnx [--steady]
--steady is only for full packets AFTER the cache fills. It is not a streaming ASR.
"""
import argparse
import tempfile
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("source", type=Path)
parser.add_argument("output", type=Path)
parser.add_argument("--steady", action="store_true")
args = parser.parse_args()
model = onnx.load(args.source)
g = model.graph
assert g.input[0].name == "features" and len(g.input) == 59 and len(g.output) == 58
g.input[0].type.tensor_type.shape.dim[1].dim_value = 4
if args.steady:
    # Position is periodic for aligned, full steps; the caller owns the absolute clock.
    for i, value in zip(list(g.input)[1:5], (4, 4, 32, 32), strict=True):
        g.initializer.append(onnx.numpy_helper.from_array(np.array([value], np.int64), i.name))
        g.input.remove(i)
    del g.output[1:4]
else:
    # Keep the existing Java input signature; do NOT freeze valid length, position or caches.
    g.initializer.append(onnx.numpy_helper.from_array(np.array([4], np.int64), "fixed_context"))
    for node in g.node:
        for index, name in enumerate(node.input):
            if name == "context_frames":
                node.input[index] = "fixed_context"

with tempfile.TemporaryDirectory(dir=args.output.parent) as tmp:
    raw = Path(tmp) / "raw.onnx"
    onnx.save(model, raw)
    del g, model
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
    opts.optimized_model_filepath = str(args.output)
    ort.InferenceSession(str(raw), opts, providers=["CPUExecutionProvider"])
