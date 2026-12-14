"""For the spike only: store large FP32 constants in FP16 without narrowing activations.
Usage (LiteRT 2.4.1): python weight_fp16.py float32.tflite weight16.tflite
"""
import copy
import sys

import numpy as np
from ai_edge_litert import schema_py_generated as schema
from ai_edge_litert.tools import flatbuffer_utils

model = flatbuffer_utils.read_model(sys.argv[1])
graph, = model.subgraphs
code = schema.OperatorCodeT()
code.builtinCode = code.deprecatedBuiltinCode = schema.BuiltinOperator.DEQUANTIZE
code.version = 2
model.operatorCodes.append(code)
ops, buffers = [], {}
for i, tensor in enumerate(graph.tensors.copy()):
    data = model.buffers[tensor.buffer].data
    if tensor.type != schema.TensorType.FLOAT32 or data is None or data.size < 65_536:
        continue
    values = np.frombuffer(data, np.float32)
    assert np.isfinite(values).all() and np.abs(values).max() < 65_504
    source = copy.copy(tensor)
    source.name += b"_w16"
    source.type = schema.TensorType.FLOAT16
    buffers[source.buffer] = values.astype(np.float16).view(np.uint8)
    tensor.buffer = 0
    op = schema.OperatorT()
    op.opcodeIndex = len(model.operatorCodes) - 1
    op.inputs, op.outputs = [len(graph.tensors)], [i]
    ops.append(op)
    graph.tensors.append(source)
for i, data in buffers.items():
    model.buffers[i].data = data
graph.operators = ops + graph.operators
flatbuffer_utils.write_model(model, sys.argv[2])
