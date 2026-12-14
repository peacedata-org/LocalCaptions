"""Dump *public Golos only*, position=40, for qnn-net-run --use_native_input_files.
python dump_steady_step.py STATIC_MODEL_DIR eval-data/golos-quick artifacts/step
STATIC_MODEL_DIR has the full 4-frame ORT step, original frontend and metadata.
"""
import struct
import sys
import wave
from pathlib import Path

import numpy as np
import onnxruntime as ort

models, corpus, output = map(Path, sys.argv[1:])
output.mkdir(parents=True, exist_ok=True)
opts = ort.SessionOptions()
opts.intra_op_num_threads = 2

def session(name):
    return ort.InferenceSession(str(models / f"rnnt_dynamic_stream_{name}.onnx"), opts,
                                providers=["CPUExecutionProvider"])

front, step = session("frontend"), session("step")
for wav in (corpus / "list.txt").read_text().splitlines():
    with wave.open(str(corpus / wav)) as w:
        assert (w.getframerate(), w.getsampwidth(), w.getnchannels()) == (16000, 2, 1)
        pcm = np.frombuffer(w.readframes(w.getnframes()), "<i2").astype("f") / 32768
    if len(pcm) >= 40000:
        break
else:
    raise ValueError("need >= 2.5 seconds of public audio")
with (models / "gigaam-mobile.bin").open("rb") as f:
    assert struct.unpack(">II", f.read(8)) == (0x47494734, 1)
    def floats():
        n, = struct.unpack(">I", f.read(4))
        return np.frombuffer(f.read(4*n), ">f4").astype("f")
    window, bank = floats(), floats().reshape(161, 64)
frames = np.lib.stride_tricks.sliding_window_view(pcm, 320)[::160]
power = (abs(np.fft.rfft(frames * window, axis=1))**2).astype("f")
mel = np.log(np.clip(power @ bank, 1e-9, 1e9)).T[None].astype("f")
fs = {i.name: np.zeros(i.shape, "f") for i in front.get_inputs() if i.name.startswith("front_")}
feed = {i.name: np.zeros(i.shape, "f" if i.type == "tensor(float)" else np.int64) for i in step.get_inputs()}
feed["context_frames"][:] = 4
for t in range(11):
    feat, length, *updates = front.run(None, dict(fs, features=mel[:, :, t*16:t*16+16], feature_lengths=np.array([16], np.int64)))
    fs = dict(zip(fs, updates, strict=True))
    feed.update(features=feat, feature_lengths=length)
    result = dict(zip((i.name for i in step.get_outputs()), step.run(None, feed), strict=True))
    if t == 10:
        assert (feed["position"].item(), feed["cache_valid"].item()) == (40, 32)
        files = []
        for k, v in feed.items():
            if v.dtype == np.float32:
                path = output / f"{k}.raw"
                v.astype("<f2").tofile(path)
                files.append(f"{k}:={path}")
        (output / "list").write_text(" ".join(files) + "\n")
        np.save(output / "expected", result["encoded"])
    feed.update({k[5:]: v for k, v in result.items() if k.startswith("next_")})
