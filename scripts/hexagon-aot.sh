#!/usr/bin/env bash
# AOT-compile Nemotron graph B for per-SoC APKs (v73/v75/v79/v81).
#
#   QAIRT_SDK_ROOT=~/qairt/qairt/2.52.0.261104 CALIB=~/.cache/hexagon-parity/fp32 scripts/hexagon-aot.sh [fp16|mixed] [SM8550|SM8650|SM8750|SM8850]
#
# mixed (experiment only): FULLY_CONNECTED in W8A8, BATCH_MATMUL and CONV_2D in A16W8 (int8 per-channel weights; int8 resp.
#   int16 activations),
#   everything else — attention mask add, softmax, normalisation, GELU — stays float and runs in FP16 on HTP.
#   Calibration: CALIB = per-step graph B input dump (sessions.txt + NNNN/in_{packed,bias,cos,sin}.raw, written by the
#   host Nemotron evaluator on eval-data/speaker), conversation-0/2/4/6, every 4th step. docs/hexagon-spike.md.
# fp16 (default): the original FP16 graph as is.
#
# Host inputs: licensed QAIRT SDK and its x86_64 libc++ libraries. Python/LiteRT run in Docker.
set -euo pipefail
cd "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
variant="${1:-fp16}"
targets=(SM8550 SM8650 SM8750 SM8850); [[ $# -lt 2 ]] || targets=("$2")
sdk="${QAIRT_SDK_ROOT:?set QAIRT_SDK_ROOT to the QAIRT 2.52.0.261104 SDK}"
if [[ ${IN_AOT_CONTAINER:-} != 1 ]]; then
  case $variant in fp16|mixed) ;; *) echo "expected fp16 or mixed" >&2; exit 2;; esac
  image=localcaptions-aot-$variant
  docker build -q -t "$image" --build-arg VARIANT="$variant" -f docker/hexagon.Dockerfile docker
  mounts=(); [[ $variant != mixed ]] || mounts+=(-v "${CALIB:?set CALIB}:/calib:ro" -e CALIB=/calib)
  exec docker run --rm -u "$(id -u):$(id -g)" -v "$PWD:/src" -v "$sdk:/sdk:ro" \
    -v "${LIBCXX_DIR:?set LIBCXX_DIR}:/libcxx:ro" -e QAIRT_SDK_ROOT=/sdk -e LIBCXX_DIR=/libcxx \
    -e IN_AOT_CONTAINER=1 "${mounts[@]}" "$image" scripts/hexagon-aot.sh "$@"
fi
fp16=app/src/main/assets/models/nemotron/nemotron3_diar_encoder_low_latency_fp16.tflite
out=app/src/hexagon
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
case $variant in
  fp16) src=$fp16 ;;
  mixed)
    out=artifacts/hexagon-mixed
    calib="${CALIB:?set CALIB to the graph B input dump (docs/hexagon-spike.md)}"
    # The quantizer depends on ai-edge-litert-nightly, which overwrites the ai_edge_litert package: separate venv.
    src=$tmp/nemotron3_diar_encoder_low_latency_mixed.tflite
    /quant/bin/python -I scripts/hexagon/fold_fp16.py "$fp16" "$tmp/fp32.tflite"
    /quant/bin/python -I scripts/hexagon/mixed_quant.py "$tmp/fp32.tflite" "$calib" "$src" \
      conversation-0,conversation-2,conversation-4,conversation-6 4 'FULLY_CONNECTED:8;BATCH_MATMUL:16;CONV_2D:16'
    ;;
  *) echo "unknown variant $variant (mixed|fp16)" >&2; exit 2 ;;
esac
export QAIRT_LIB_PATH="$sdk/lib/x86_64-linux-clang"
export LD_LIBRARY_PATH="${LIBCXX_DIR:+$LIBCXX_DIR:}$QAIRT_LIB_PATH"
mkdir -p "$out"
python -I - "$src" "$tmp/aot" "$out" "${targets[@]}" <<'EOF'
import pathlib, shutil, sys
from ai_edge_litert.aot import aot_compile
from ai_edge_litert.aot.vendors.qualcomm import target
src, tmp, out = sys.argv[1], pathlib.Path(sys.argv[2]), pathlib.Path(sys.argv[3])
for soc in sys.argv[4:]:
    if soc not in ('SM8550', 'SM8650', 'SM8750', 'SM8850'): sys.exit(f'Unknown SoC: {soc}')
    result = aot_compile.aot_compile(src, output_dir=tmp / soc, target=target.Target(target.SocModel[soc]), keep_going=False)
    (_, model), = result.models_with_backend
    dest = out / soc.lower() / 'assets/models/nemotron-htp' if out.name == 'hexagon' else out
    dest.mkdir(parents=True, exist_ok=True)
    shutil.move(model.path, dest / f'nemotron3_diar_encoder_htp_{soc.lower()}.tflite')
EOF
find "$out" -name '*.tflite' -exec sha256sum {} +
