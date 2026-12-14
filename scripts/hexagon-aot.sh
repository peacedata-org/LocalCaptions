#!/usr/bin/env bash
# AOT-compile Nemotron graph B for SM8650/v75 and SM8850/v81 for the standard APK.
#
#   QAIRT_SDK_ROOT=~/qairt/qairt/2.52.0.261104 CALIB=~/.cache/hexagon-parity/fp32 scripts/hexagon-aot.sh [fp16|mixed] [SM8650|SM8850]
#
# mixed (experiment only): FULLY_CONNECTED in W8A8, BATCH_MATMUL and CONV_2D in A16W8 (int8 per-channel weights; int8 resp.
#   int16 activations),
#   everything else — attention mask add, softmax, normalisation, GELU — stays float and runs in FP16 on HTP.
#   Calibration: CALIB = per-step graph B input dump (sessions.txt + NNNN/in_{packed,bias,cos,sin}.raw, written by the
#   host Nemotron evaluator on eval-data/speaker), conversation-0/2/4/6, every 4th step. docs/hexagon-spike.md.
# fp16 (default): the original FP16 graph as is.
#
# Needs uv, the QAIRT SDK 2.52.0.261104 (the version LiteRT 2.4.1 pins; licence: third_party/hexagon/qairt) and
# libc++.so.1 for its x86_64 libraries (system package or LIBCXX_DIR). WHEELS=<dir> installs the wheels offline.
set -euo pipefail
cd "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
variant="${1:-fp16}"
targets=("${2:-SM8650}"); [[ $# -ge 2 ]] || targets+=(SM8850)
sdk="${QAIRT_SDK_ROOT:?set QAIRT_SDK_ROOT to the QAIRT 2.52.0.261104 SDK}"
venv() { # dir, packages...
  local dir=$1; shift
  [[ -x $dir/bin/python ]] || { uv venv -q -p 3.12 "$dir"; uv pip install -q -p "$dir/bin/python" ${WHEELS:+--find-links "$WHEELS"} "$@"; }
}
venv .venv-hexagon ai-edge-litert==2.4.1
fp16=app/src/main/assets/models/nemotron/nemotron3_diar_encoder_low_latency_fp16.tflite
out=app/src/hexagon/assets/models/nemotron-htp
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
case $variant in
  fp16) src=$fp16 ;;
  mixed)
    out=artifacts/hexagon-mixed
    calib="${CALIB:?set CALIB to the graph B input dump (docs/hexagon-spike.md)}"
    # The quantizer depends on ai-edge-litert-nightly, which overwrites the ai_edge_litert package: separate venv.
    venv .venv-hexagon-quant ai-edge-quantizer==0.5.0 ai-edge-litert-nightly==2.5.0.dev20261209
    src=$tmp/nemotron3_diar_encoder_low_latency_mixed.tflite
    .venv-hexagon-quant/bin/python -I scripts/hexagon/fold_fp16.py "$fp16" "$tmp/fp32.tflite"
    .venv-hexagon-quant/bin/python -I scripts/hexagon/mixed_quant.py "$tmp/fp32.tflite" "$calib" "$src" \
      conversation-0,conversation-2,conversation-4,conversation-6 4 'FULLY_CONNECTED:8;BATCH_MATMUL:16;CONV_2D:16'
    ;;
  *) echo "unknown variant $variant (mixed|fp16)" >&2; exit 2 ;;
esac
export QAIRT_LIB_PATH="$sdk/lib/x86_64-linux-clang"
export LD_LIBRARY_PATH="${LIBCXX_DIR:+$LIBCXX_DIR:}$QAIRT_LIB_PATH"
mkdir -p "$out"
.venv-hexagon/bin/python -I - "$src" "$tmp/aot" "$out" "${targets[@]}" <<'EOF'
import pathlib, shutil, sys
from ai_edge_litert.aot import aot_compile
from ai_edge_litert.aot.vendors.qualcomm import target
src, tmp, out = sys.argv[1], pathlib.Path(sys.argv[2]), pathlib.Path(sys.argv[3])
for soc in sys.argv[4:]:
    if soc not in ('SM8650', 'SM8850'): sys.exit(f'Unknown SoC: {soc}')
    result = aot_compile.aot_compile(src, output_dir=tmp / soc, target=target.Target(target.SocModel[soc]), keep_going=False)
    (_, model), = result.models_with_backend
    shutil.move(model.path, out / f'nemotron3_diar_encoder_htp_{soc.lower()}.tflite')
EOF
sha256sum "$out"/*.tflite
