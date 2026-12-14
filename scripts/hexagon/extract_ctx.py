"""Extract the QNN context binaries from an AOT-compiled .tflite: extract_ctx.py <model> <out prefix>."""
import sys
from ai_edge_litert import schema_py_generated as s
from flatbuffers import flexbuffers
p,out=sys.argv[1],sys.argv[2]; buf=open(p,'rb').read(); m=s.Model.GetRootAsModel(buf,0); g=m.Subgraphs(0)
ops = {}
for i in range(g.OperatorsLength()):
    op=g.Operators(i); oc=m.OperatorCodes(op.OpcodeIndex()); name = oc.CustomCode() or max(oc.BuiltinCode(), oc.DeprecatedBuiltinCode())
    ops[name] = ops.get(name, 0) + 1
    if oc.CustomCode()==b'DISPATCH_OP':
        d=flexbuffers.Loads(bytes(op.CustomOptionsAsNumpy())); o,n=d['bytecode_offset'],d['bytecode_size']
        f=f"{out}_{d['name']}.bin"; open(f,'wb').write(buf[o:o+n]); print(f,n)
print('ops', ops)
