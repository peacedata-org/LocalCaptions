#!/usr/bin/env python3
"""Make an int8 variant of the GigaAM-v4 streaming model for evaluation (not shipped).

Dynamic int8 quantization of MatMul/Gemm weights in rnnt_dynamic_stream_step.onnx (948 MB, ~all of the model);
the small frontend/decoder/joint graphs and gigaam-mobile.bin are copied unchanged.

  .venv-quant/bin/python tools/quantize_gigaam.py SRC_DIR OUT_DIR [--per-channel]

Then measure on the phone:
  python3 tools/asr_eval.py run --engine gigaam-v4 --tag gigaam-v4-int8 --model-dir OUT_DIR --serial ...
"""
import argparse
import shutil
from pathlib import Path

from onnxruntime.quantization import QuantType, quantize_dynamic

STEP = "rnnt_dynamic_stream_step.onnx"


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("src", type=Path)
    p.add_argument("out", type=Path)
    p.add_argument("--per-channel", action="store_true")
    args = p.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    for f in args.src.iterdir():
        if f.is_file() and f.name != STEP:
            shutil.copy2(f, args.out / f.name)
    quantize_dynamic(args.src / STEP, args.out / STEP, weight_type=QuantType.QInt8,
                     op_types_to_quantize=["MatMul", "Gemm"], per_channel=args.per_channel)
    for f in sorted(args.out.iterdir()):
        print(f"{f.stat().st_size / 1e6:9.1f} MB  {f.name}")


if __name__ == "__main__":
    main()
