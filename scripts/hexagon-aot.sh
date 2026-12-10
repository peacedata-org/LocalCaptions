#!/usr/bin/env bash
# AOT-compile Nemotron graph B for SM8850 (Hexagon v81) into the experimental -PhexagonSpike=true APK.
#
#   QAIRT_SDK_ROOT=~/qairt/qairt/2.52.0.261104 scripts/hexagon-aot.sh
#
# Needs uv, the QAIRT SDK 2.52.0.261104 (the version LiteRT 2.4.1 pins; licence: third_party/hexagon/qairt) and
# libc++.so.1 for its x86_64 libraries (system package or LIBCXX_DIR). WHEELS=<dir> installs ai-edge-litert offline.
set -euo pipefail
cd "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
sdk="${QAIRT_SDK_ROOT:?set QAIRT_SDK_ROOT to the QAIRT 2.52.0.261104 SDK}"
venv=.venv-hexagon
[[ -x $venv/bin/python ]] || { uv venv -q -p 3.12 $venv; uv pip install -q -p $venv/bin/python ${WHEELS:+--find-links "$WHEELS"} ai-edge-litert==2.4.1; }
export QAIRT_LIB_PATH="$sdk/lib/x86_64-linux-clang"
export LD_LIBRARY_PATH="${LIBCXX_DIR:+$LIBCXX_DIR:}$QAIRT_LIB_PATH"
out=app/src/hexagon/assets/models/nemotron-htp
mkdir -p "$out"
$venv/bin/python -I - app/src/main/assets/models/nemotron/nemotron3_diar_encoder_low_latency_fp16.tflite "$out" <<'EOF'
import pathlib, sys
from ai_edge_litert.aot import aot_compile
from ai_edge_litert.aot.vendors.qualcomm import target
src, out = sys.argv[1], pathlib.Path(sys.argv[2])
result = aot_compile.aot_compile(src, output_dir=out, target=target.Target(target.SocModel.SM8850), keep_going=False)
(_, model), = result.models_with_backend
pathlib.Path(model.path).rename(out / (pathlib.Path(src).stem + '_sm8850.tflite'))
EOF
sha256sum "$out"/*.tflite
