import io
import tarfile
from functools import cache
from math import gcd

import numpy as np
import soundfile as sf
from scipy import fft as sp_fft
from scipy import signal

from synthesis import synthesize

RATE = 16000
STEPS = 75
SIZE = STEPS * 480 + 320
CONDITIONS = ("clean", "quiet", "speech10", "speech5", "speech0", "hum", "noise", "room", "room_speech")
HPF_ALPHA = 1.0 / (1.0 + 2.0 * np.pi * 80.0 / RATE)


def highpass_80hz(x):
    """First-order 80 Hz high-pass filter matching MicPcmConditioner."""
    return signal.lfilter([HPF_ALPHA, -HPF_ALPHA], [1.0, -HPF_ALPHA], x)


def spectral_tilt(x, rng):
    """Apply a gentle first-order spectral tilt while preserving RMS."""
    coef = float(rng.uniform(-0.35, 0.35))
    if abs(coef) < 0.02:
        return x
    y = x.copy()
    y[1:] = x[1:] - coef * x[:-1]
    return y * (rms(x) / rms(y))


def resample(audio, rate, target):
    divisor = gcd(rate, target)
    return signal.resample_poly(audio, target // divisor, rate // divisor)


@cache
def fir(rate, phase):
    # resample{24,48}_to_16.h at 52b34b19e8f05918dde5d38e6b9b37c0b51aba76.
    span = 190 if rate == 24000 else 380
    u = np.arange(span + 1) + 0.5 * phase
    cutoff = 2 * 7680 / rate
    taps = np.sinc(cutoff * (u - span / 2)) * (0.5 - 0.5 * np.cos(2 * np.pi * u / span))
    taps[u > span] = 0
    return taps / taps.sum()


def decimate(x, rate):
    if rate == 48000:
        return signal.lfilter(fir(rate, 0), [1], x)[::3]
    if rate != 24000:
        raise ValueError(rate)
    parts = []
    for phase in (0, 1):
        parts.append(signal.lfilter(fir(rate, phase), [1], x)[phase::3])
    output = np.empty(sum(map(len, parts)))
    output[::2], output[1::2] = parts
    return output


def read_audio(data):
    samples, rate = sf.read(io.BytesIO(data), dtype="float32")
    if samples.ndim == 2:
        samples = samples.mean(axis=1)
    return samples if rate == RATE else resample(samples, rate, RATE)


def corpus(path):
    if path.suffix in {".wav", ".ogg", ".oga"}:
        yield read_audio(path.read_bytes())
    elif path.suffix == ".parquet":
        import pyarrow.parquet as pq

        for batch in pq.ParquetFile(path).iter_batches(64, columns=["audio"]):
            for item in batch.column(0).to_pylist():
                yield read_audio(item["bytes"])
    else:
        with tarfile.open(path, "r|gz") as archive:
            for entry in archive:
                if entry.isfile() and entry.name.endswith(".wav"):
                    yield read_audio(archive.extractfile(entry).read())


def rms(x):
    return max(float(np.sqrt(np.mean(x**2))), 1e-7)


def room(rng):
    # Direct sound, early tabletop/wall reflections and an exponentially decaying tail.
    t = np.arange(6400) / RATE
    h = rng.normal(size=len(t)) * 0.025 * np.exp(-6.91 * t / rng.uniform(0.2, 0.65))
    h[0] = 1
    h[rng.integers(5, 30)] += rng.uniform(0.2, 0.65)
    h[rng.integers(45, 190)] += rng.uniform(0.1, 0.4)
    return h


def pcm16(x):
    return np.rint(np.clip(x * 32768, -32768, 32767)).astype(np.int16)


def augment(audio, rate, condition, background, rng, wide_pitch=False, apply_hpf=False):
    audio = audio.astype(np.float64)
    active = np.flatnonzero(abs(audio) > max(abs(audio)) * 0.02)
    audio = audio[max(0, active[0] - rate // 50) : active[-1] + rate // 50]
    capture = int(rng.choice([24000, 48000]))
    # Speed is varied by the synthesizer. Vary pitch/vocal-tract scale again at capture.
    low, high = (0.88, 1.13) if wide_pitch else (0.94, 1.06)
    target = round(capture * rng.uniform(low, high))
    limit = capture * 17 // 10
    n = min(round(len(audio) * target / rate), limit)
    if wide_pitch:
        fast = sp_fft.next_fast_len(n)
        n = fast if fast <= limit else n
    voice = decimate(signal.resample(audio, n), capture)
    if wide_pitch:
        voice = spectral_tilt(voice, rng)
    end = int(rng.integers(max(len(voice) + 2400, SIZE - 11200), SIZE - 4800))
    x = np.zeros(SIZE)
    x[end - len(voice) : end] = voice / rms(voice)
    if condition.startswith("room"):
        x = signal.fftconvolve(x, room(rng))[:SIZE]
    if "speech" in condition:
        noise = background
        db = 5 if condition == "room_speech" else int(condition[6:])
        x += noise / rms(noise) * 10 ** (-db / 20)
    elif condition == "hum":
        x += np.sin(2 * np.pi * rng.choice([50, 60, 100, 120]) * np.arange(SIZE) / RATE)
    elif condition == "noise":
        if background is None:
            noise = rng.normal(size=SIZE)
        elif wide_pitch and rng.random() < 0.5:
            # Mix stationary white/tilted noise so training covers broadband evaluation noise.
            raw = rng.normal(size=SIZE)
            if rng.random() < 0.5:
                raw = signal.lfilter([1.0], [1.0, -0.7], raw)
            noise = raw / rms(raw)
        else:
            noise = background / rms(background)
        scale = float(rng.uniform(0.35, 0.78)) if wide_pitch else 0.65
        x += noise * scale
    gain = 0.007 if condition == "quiet" else rng.uniform(0.04, 0.14)
    x = x * gain
    if apply_hpf:
        x = highpass_80hz(x)
    return pcm16(x), end // 480


def standby_features(pcm, native, rng, ambient=None):
    """Prepend quiet standby noise + 80 Hz HPF so microfrontend PCAN reaches steady state."""
    prefix = 2 * RATE
    sig_rms = rms(pcm.astype(np.float64))
    max_floor = max(12.0, min(10**2.3, sig_rms * 0.25))
    floor = float(rng.uniform(10.0, max_floor))
    if ambient is not None and len(ambient) >= prefix + SIZE and rng.random() < 0.4:
        start = int(rng.integers(len(ambient) - (prefix + SIZE) + 1))
        bg = ambient[start : start + prefix + SIZE].astype(np.float64)
        samples = bg / rms(bg) * floor
    else:
        samples = rng.normal(0, floor, prefix + SIZE)
    samples[prefix:] += pcm.astype(np.float64) * rng.uniform(0.75, 2.0)
    stream = np.rint(highpass_80hz(samples)).clip(-32768, 32767).astype(np.int16)
    return native.features(stream)[-(STEPS * 3) :]


def backgrounds_by_split(files):
    backgrounds = {"train": [], "calibration": [], "eval": []}
    for path, split in files.get("fleurs", {}).items():
        # The longer training split supplies continuous speech in the refinement step.
        if str(path).endswith("/train.tar.gz"):
            continue
        for i, audio in enumerate(corpus(path)):
            if split == "eval" and i >= 300:
                break
            # Keep every window of a recording together, including the ones
            # used to mix speech into near-misses and positives.
            role = "calibration" if split == "train" and i % 10 == 0 else split
            for start in range(0, len(audio) - SIZE + 1, SIZE):
                backgrounds[role].append(audio[start : start + SIZE])
    return backgrounds


def prepare(files, native, device, rng, smoke):
    backgrounds = backgrounds_by_split(files)
    training, calibration, evaluation = [], [], []
    ambient = None
    if not smoke:
        ambient = np.concatenate(
            [audio for path, role in files["musan"].items() if role == "train" for audio in corpus(path)]
        )
        for start in range(0, len(ambient) - SIZE + 1, SIZE):
            training.append((native.features(pcm16(ambient[start : start + SIZE])), -2))
    for split, lang, positive, engine, voice, text, audio, rate in synthesize(files, device, rng, smoke):
        bg = backgrounds[split]
        if split == "train":
            conditions = [
                "clean",
                *rng.choice(("quiet", "noise", "room", "hum") if smoke else CONDITIONS, 4 if smoke else 6),
            ]
        else:
            conditions = ("clean", "noise", "room") if smoke else CONDITIONS
        for condition in conditions:
            background = bg[rng.integers(len(bg))] if "speech" in condition else None
            if not smoke and split == "train" and condition == "noise":
                start = rng.integers(len(ambient) - SIZE + 1)
                background = ambient[start : start + SIZE]
            pcm, end = augment(audio, rate, condition, background, rng)
            if split == "train":
                training.append((native.features(pcm), end if positive else -1))
            elif split == "calibration":
                calibration.append((lang, positive, native.features(pcm)))
            else:
                evaluation.append((lang, positive, engine, voice, text, condition, pcm))
    for audio in backgrounds["train"][:: 8 if smoke else 1]:
        training.append((native.features(pcm16(audio)), -2))
    for audio in backgrounds["calibration"]:
        calibration.append(("background", False, native.features(pcm16(audio))))
    for _ in range(8 if smoke else 500):
        training.append((native.features(pcm16(rng.normal(0, rng.uniform(0.001, 0.12), SIZE))), -2))
    return training, calibration, evaluation
