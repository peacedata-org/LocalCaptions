"""Mixed-precision static quantization of graph B: only the listed ops get int weights/activations, the rest stays float
(FP16 on HTP). usage: mixed.py <fp32.tflite> <dump> <out.tflite> <calib sessions,...> <stride> <spec>
spec: ';'-separated OP:abits (e.g. FULLY_CONNECTED:16;BATCH_MATMUL:16;CONV_2D:16), optional OP:abits:regex."""
import sys, numpy as np
from pathlib import Path
from ai_edge_quantizer import quantizer, qtyping
src, dump, out, sessions, stride, spec = sys.argv[1], Path(sys.argv[2]), sys.argv[3], set(sys.argv[4].split(',')), int(sys.argv[5]), sys.argv[6]
samples, first = [], 0
for line in (dump / 'sessions.txt').read_text().split('\n'):
    name, n = line.split(); n = int(n)
    if name in sessions:
        for i in range(first, first + n, stride):
            d = dump / f'{i:04d}'; r = lambda f, s: np.fromfile(d / f, np.float32).reshape(s)
            samples.append(dict(packed_embeds=r('in_packed.raw', (1, 541, 512)), attn_bias=r('in_bias.raw', (1, 1, 1, 541)),
                                rope_cos=r('in_cos.raw', (1, 1, 541, 64)), rope_sin=r('in_sin.raw', (1, 1, 541, 64))))
    first += n
print('calibration samples', len(samples), flush=True)
q = quantizer.Quantizer(src)
for item in spec.split(';'):
    op, bits, *rx = item.split(':')
    q.add_static_config(regex=rx[0] if rx else '.*', operation_name=getattr(qtyping.TFLOperationName, op),
                        activation_num_bits=int(bits), weight_num_bits=8)
q.quantize(q.calibrate({'serving_default': samples})).export_model(out, overwrite=True)
print('written', out, Path(out).stat().st_size)
