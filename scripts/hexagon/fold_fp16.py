"""Fold FP16 weights behind DEQUANTIZE into FP32 constants; own buffer per weight, unused tensors dropped (quantizer needs both)."""
import sys, numpy as np
from ai_edge_litert import schema_py_generated as s
from ai_edge_litert.tools import flatbuffer_utils as fu
m = fu.read_model(sys.argv[1])
deq = {i for i, c in enumerate(m.operatorCodes) if max(c.builtinCode, c.deprecatedBuiltinCode) == s.BuiltinOperator.DEQUANTIZE}
g = m.subgraphs[0]; keep = []
for op in g.operators:
    src, dst = g.tensors[op.inputs[0]], g.tensors[op.outputs[0]]
    if op.opcodeIndex in deq and src.type == s.TensorType.FLOAT16 and m.buffers[src.buffer].data is not None:
        b = s.BufferT(); b.data = np.frombuffer(bytes(m.buffers[src.buffer].data), np.float16).astype(np.float32).view(np.uint8)
        m.buffers.append(b); dst.buffer = len(m.buffers) - 1
    else: keep.append(op)
g.operators = keep
used = sorted({t for op in keep for t in list(op.inputs) + list(op.outputs) if t >= 0} | set(g.inputs) | set(g.outputs))
remap = {old: new for new, old in enumerate(used)}
g.tensors = [g.tensors[t] for t in used]
for op in keep: op.inputs = [remap.get(t, -1) for t in op.inputs]; op.outputs = [remap[t] for t in op.outputs]
g.inputs = [remap[t] for t in g.inputs]; g.outputs = [remap[t] for t in g.outputs]
for sig in m.signatureDefs or []:
    for io in list(sig.inputs) + list(sig.outputs): io.tensorIndex = remap[io.tensorIndex]
referenced = {t.buffer for sg in m.subgraphs for t in sg.tensors}
for i, b in enumerate(m.buffers):
    if i and i not in referenced: b.data = None
fu.write_model(m, sys.argv[2]); print('ops', len(keep), 'tensors', len(used))
