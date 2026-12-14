"""CPU LiteRT side of the disposable host evaluator (see docs/gigaam-htp.md).
The Java client runs the unmodified frontend, RNNT and publication code. The
server owns all 54 encoder caches and resets them on position zero. Local Unix
socket only; no waveform, features or transcript is written.
"""
import socket
import struct
import sys
from pathlib import Path

import numpy as np
from ai_edge_litert.interpreter import Interpreter

model, sock_path = sys.argv[1:]
it = Interpreter(model_path=model, num_threads=2)
it.allocate_tensors()
inputs = {x["name"]: x for x in it.get_input_details()}
outputs = {x["name"]: x["index"] for x in it.get_output_details()}
zeros = {name: np.zeros(x["shape"], x["dtype"]) for name, x in inputs.items()
         if name.startswith("cache_") and name != "cache_valid"}
assert len(zeros) == 54
state = zeros
with socket.socket(socket.AF_UNIX) as server:
    server.bind(sock_path)
    try:
        server.listen(1)
        client, _ = server.accept()
        with client, client.makefile("rb") as stream:
            while header := stream.read(12):
                valid, position, cache_valid = struct.unpack(">3i", header)
                features = np.frombuffer(stream.read(4 * 768 * 4), ">f4").reshape(1, 4, 768)
                feed = dict(zeros if position == 0 else state, features=features,
                            feature_lengths=[valid], context_frames=[4], position=[position], cache_valid=[cache_valid])
                for name, value in feed.items():
                    x = inputs[name]
                    it.set_tensor(x["index"], np.asarray(value, dtype=x["dtype"]))
                it.invoke()
                state = {k: it.get_tensor(outputs["next_" + k]) for k in zeros}
                encoded = it.get_tensor(outputs["encoded"])
                if not np.isfinite(encoded).all():
                    raise ValueError("non-finite encoder output; stop rather than score invalid logits")
                counters = (int(it.get_tensor(outputs[k])[0]) for k in
                            ("encoded_lengths", "next_position", "next_cache_valid"))
                client.sendall(struct.pack(">3i", *counters) + encoded.astype(">f4").tobytes())
    finally:
        Path(sock_path).unlink(missing_ok=True)
