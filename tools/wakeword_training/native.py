import ctypes as c
from contextlib import contextmanager

import numpy as np


class Native:
    def __init__(self, work):
        self.lib = c.CDLL(str((work / "libmuse_wakeword.so").resolve()))
        ptr, size = c.c_void_p, c.c_size_t
        self.lib.features.argtypes = [ptr, size, ptr]
        self.lib.load.argtypes = [ptr, size]
        self.lib.load.restype = ptr
        self.lib.scores.argtypes = [ptr, ptr, size, ptr]
        self.lib.wakes.argtypes = [ptr, size, c.c_float]
        for func in (self.lib.ww_runner_reset, self.lib.ww_runner_destroy):
            func.argtypes = [ptr]
            func.restype = None

    def features(self, pcm):
        pcm = np.ascontiguousarray(pcm, dtype=np.int16)
        out = np.empty((pcm.size // 160 + 1, 40), np.int8)
        n = self.lib.features(pcm.ctypes.data, pcm.size, out.ctypes.data)
        if n <= 0:
            raise RuntimeError("microfrontend produced no frames")
        return out[:n]

    @contextmanager
    def runner(self, path):
        model = c.create_string_buffer(path.read_bytes())
        handle = self.lib.load(model, path.stat().st_size)
        if not handle:
            raise RuntimeError(f"Cannot load {path}")

        def stream(pcm, reset=True):
            if reset:
                self.lib.ww_runner_reset(handle)
            pcm = np.ascontiguousarray(pcm, dtype=np.int16)
            out = np.empty(pcm.size // 480 + 2, np.float32)
            n = self.lib.scores(handle, pcm.ctypes.data, pcm.size, out.ctypes.data)
            if n < 0:
                raise RuntimeError("Inference failed")
            return out[:n]

        try:
            yield stream
        finally:
            self.lib.ww_runner_destroy(handle)

    def wakes(self, probabilities, cutoff):
        p = np.ascontiguousarray(probabilities, dtype=np.float32)
        return self.lib.wakes(p.ctypes.data, p.size, cutoff)
