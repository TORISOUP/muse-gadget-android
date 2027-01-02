"""Training-only speech variations and independent non-wake recordings."""

from itertools import cycle, islice

import numpy as np
import torch

from step2_synthesize_and_features import (
    CONDITIONS,
    RATE,
    SIZE,
    STEPS,
    augment,
    corpus,
    highpass_80hz,
    pcm16,
    standby_features,
)
from synthesis import NEAR, POS, phrases

# Vary the name and confuser, keep the same style, opening, tempo and scene.
PAIRS = [
    ("hei, ", "mʲɨːzɨ", "ɲɨːsɨ"),
    ("hei ", "mʲɨːzɨ", "ɲɨːsɨ"),
    ("hei ", "mʲɨːz", "ɲɨːs"),
    ("heː, ", "mʲɯːzɯ", "ɲɯːsɯ"),
    ("heː ", "mʲɯːzɯ", "ɲɯːsɯ"),
    ("he↗i, ", "mʲɨ↘ːzɨ", "ɲɨ↘ːsɨ"),
    ("he↗i ", "mʲɨ↘ːzɨ", "ɲɨ↘ːsɨ"),
    ("heː ", "mʲɨːz", "ɲɨːs"),
    ("hˈA ", "mjˈuːz", "nˈuːz"),
    ("hˈA, ", "mjˈuz", "mjˈut"),
    ("hˈA ", "mjˈuːz", "mjˈuːzɪk"),
    ("hA, ", "mjˈuz", "vjˈuz"),
]


def piper_calibration(files, native, bg):
    import onnxruntime
    from piper_tts import PiperVoice, SynthesisConfig

    rng = np.random.default_rng(291)
    onnxruntime.set_seed(291)
    (model,) = [p for p, role in files["piper"].items() if p.suffix == ".onnx" and role == "shared"]
    piper = PiperVoice.load(model)

    clips = []
    for sid in range(400, 408):
        for positive, text, _ in phrases("en", False, 1):
            cfg = SynthesisConfig(speaker_id=sid, length_scale=float(rng.uniform(0.82, 1.18)))
            audio = np.concatenate([x.audio_float_array for x in piper.synthesize(text, cfg)])
            for condition in CONDITIONS:
                noise = bg[rng.integers(len(bg))] if "speech" in condition else None
                pcm, _ = augment(audio, piper.config.sample_rate, condition, noise, rng)
                clips.append(("en", positive, native.features(pcm)))
    return clips


def extra_recordings(files):
    for name in ("fleurs", "librispeech_asr", "ami"):
        for path, split in files[name].items():
            if split == "eval" or (name == "fleurs" and path.name != "train.tar.gz"):
                continue
            for index, audio in enumerate(corpus(path)):
                role = "calibration" if name == "fleurs" and index % 10 == 0 else split
                yield name, role, audio


def ambient_features(files, native):
    # Several minutes at a time preserve PCAN's continuous noise estimate.
    windows = {"train": [], "calibration": []}
    buffer = {key: [] for key in windows}
    size = {key: 0 for key in windows}

    def flush(role):
        samples = np.concatenate(buffer[role])
        frames = native.features(pcm16(samples))
        n = len(frames) // (STEPS * 3)
        windows[role].append(frames[: n * (STEPS * 3)].reshape(n, (STEPS * 3), 40))
        buffer[role].clear()
        size[role] = 0

    for _, role, audio in extra_recordings(files):
        buffer[role].append(audio)
        size[role] += len(audio)
        if size[role] >= 120 * RATE:
            flush(role)
    for role in windows:
        if size[role] >= SIZE:
            flush(role)
    return tuple(np.concatenate(windows[role]) for role in ("train", "calibration"))


def training_styles(files, seed):
    from kokoro import KModel

    rng = np.random.default_rng(seed)
    torch.manual_seed(seed)
    root = next(p.parent for p in files["kokoro"] if p.name == "config.json")
    model = KModel(
        repo_id="hexgrad/Kokoro-82M", config=str(root / "config.json"), model=str(root / "kokoro-v1_0.pth")
    ).eval()
    styles = {
        p.stem: torch.load(p, weights_only=True, map_location="cpu")
        for p, role in files["kokoro"].items()
        if p.suffix == ".pt" and role == "train"
    }
    japanese = [s for s in styles if s.startswith("j")]
    return model, styles, japanese, rng


@torch.no_grad()
def japanese_examples(files, native, bg):
    model, styles, japanese, rng = training_styles(files, 293)
    positive = [x[1] for x in POS["ja"]] + [
        "heː mʲɯːzɯ",
        "he↗i, mʲɯ↘ːzɯ",
        "hei mʲɯːz",
        "heː mʲuːzɯ",
        "hei, mʲɯːzɯ",
        "hˈA mʲɨːzɨ",
    ]
    negative = [x[1] for x in NEAR["ja"]] + [
        "heː, ɲɯːsɯ",
        "heː mʲɯːʥiʔkɯ",
        "heː ʥɯːsɯ",
        "mʲɯːzɯ",
        "hei mʲɯːʥiamɯ",
        "heː, mizɯ",
    ]
    if set("".join(positive + negative)) - model.vocab.keys():
        raise ValueError("Unknown accent phoneme")
    for sid, style in styles.items():
        if sid.startswith("j"):
            continue
        for good, phones in ((True, positive), (False, negative)):
            for text in islice(cycle(phones), 24 if good else 27):
                fraction = float(rng.uniform(0.05, 0.65))
                blend = torch.lerp(style, styles[rng.choice(japanese)], fraction)
                audio = model(text, blend[len(text) - 1], speed=float(rng.uniform(0.8, 1.25))).numpy()
                for condition in ["clean", *rng.choice(CONDITIONS, 6)]:
                    noise = bg[rng.integers(len(bg))] if "speech" in condition else None
                    pcm, end = augment(
                        audio, 24000, condition, noise, rng, wide_pitch=True, apply_hpf=rng.random() < 0.5
                    )
                    feat = standby_features(pcm, native, rng) if rng.random() < 0.5 else native.features(pcm)
                    yield feat, end if good else -1


@torch.no_grad()
def matched(files, native, bg):
    model, styles, japanese, rng = training_styles(files, 295)
    for sid, style in styles.items():
        for prefix, target, other in PAIRS:
            blend = style
            if prefix.startswith("he") and sid not in japanese:
                blend = torch.lerp(style, styles[rng.choice(japanese)], float(rng.uniform(0.15, 0.85)))
            speed = float(rng.uniform(0.8, 1.24))
            seed = int(rng.integers(2**32))
            for good, word in ((True, target), (False, other)):
                text = prefix + word
                if set(text) - model.vocab.keys():
                    raise ValueError(f"Unknown phoneme in {text}")
                audio = model(text, blend[len(text) - 1], speed=speed).numpy()
                for x, end in paired_scene(audio, 24000, bg, seed, native):
                    yield x, end if good else -1


# Approximate the vowels of Japanese-accented speech with English VITS phones.
# Keep m/n, z/s, single-word and suffix contrasts within each voice.
PIPER_PAIRS = [
    ("hˈeɪ mjˈuːzu", "hˈeɪ njˈuːsu"),
    ("hˈɛː mjˈuːzʊ", "hˈɛː njˈuːsʊ"),
    ("hˈeɪ, mjˈuːzu", "hˈeɪ, dʒˈuːsu"),
    ("hˈɛɪ mjˈuːz", "hˈɛɪ mˈiːzu"),
    ("hˈeɪ mjˈuːzə", "mjˈuːzə"),
    ("hˈeɪ mjˈuːzu", "hˈeɪ mjˈuːziəm"),
    ("hˈeɪ mjˈuːz", "hˈeɪ nˈuːz"),
    ("hˈeɪ, mjˈuːz", "hˈeɪ, mjˈuːzɪk"),
    ("hˈeɪ mjˈuːz", "hˈeɪ mjˈuːt"),
    ("hˈeɪ mjˈuːz", "hˈeɪ vjˈuːz"),
    ("hˈeɪ, mjˈuːz", "mjˈuːz"),
    ("hˈeɪ mjˈuːz", "hˈeɪ jˈuːz"),
]


def paired_scene(audio, rate, bg, seed, native):
    # Let the streaming frontend estimate room noise before the call and include
    # broadband noise + 5 dB overlapping speech. Keep the exact scene across each pair.
    scene = np.random.default_rng(seed)
    for condition in ("clean", "standby", "noise", "speech5", "standby_room", "room_speech"):
        noise = bg[scene.integers(len(bg))] if "speech" in condition else None
        if not condition.startswith("standby"):
            pcm, end = augment(
                audio, rate, condition, noise, scene, wide_pitch=True, apply_hpf=condition != "clean"
            )
            yield native.features(pcm), end
            continue
        room = condition == "standby_room"
        pcm, end = augment(audio, rate, "room" if room else "clean", None, scene, wide_pitch=True)
        prefix = 2 * RATE
        floor = 10 ** scene.uniform(1.0, 2.5)
        samples = scene.normal(0, floor, prefix + SIZE)
        samples[prefix:] += pcm * scene.uniform(0.6, 2.8)
        stream = np.rint(highpass_80hz(samples)).clip(-32768, 32767).astype(np.int16)
        yield native.features(stream)[-(STEPS * 3) :], end


def piper_pairs(files, native, bg):
    import onnxruntime
    from piper_tts import PiperVoice, SynthesisConfig

    rng = np.random.default_rng(297)
    onnxruntime.set_seed(297)
    (model,) = [p for p, role in files["piper"].items() if p.suffix == ".onnx" and role == "shared"]
    piper = PiperVoice.load(model)
    for sid in range(128, 256):
        for pair in PIPER_PAIRS:
            cfg = SynthesisConfig(speaker_id=sid, length_scale=float(rng.uniform(0.81, 1.23)))
            seed = int(rng.integers(2**32))
            for index, phones in enumerate(pair):
                if set(phones) - piper.config.phoneme_id_map.keys():
                    raise ValueError(f"Unknown VITS phoneme in {phones}")
                audio = piper.phoneme_ids_to_audio(piper.phonemes_to_ids(list(phones)), cfg)
                for x, end in paired_scene(audio, piper.config.sample_rate, bg, seed, native):
                    yield x, end if index == 0 else -1


# Original short phrases in the oj-en-1 inventory. Each target shares the
# chosen voice, prosody and acoustic scene with its paired confuser.
TINY_PAIRS = [
    ("h eɪ i <sp>", "m j ɯᵝ ɯᵝ z ɯᵝ", "n j ɯᵝ ɯᵝ s ɯᵝ"),
    ("h eɪ eɪ", "m j ɯᵝ ɯᵝ z ɯᵝ", "n j ɯᵝ ɯᵝ s ɯᵝ"),
    ("h eɪ i ,", "m j ɯᵝ ɯᵝ z ɯᵝ", "dʑ ɯᵝ ɯᵝ s ɯᵝ"),
    ("h eɪ eɪ <sp>", "m j ɯᵝ ɯᵝ z ɯᵝ", "m i z ɯᵝ"),
    ("h eɪ i", "m j ɯᵝ ɯᵝ z ɯᵝ", "m j ɯᵝ ɯᵝ t oʊ"),
    ("h eɪ eɪ ,", "m j ɯᵝ ɯᵝ z ɯᵝ", "m j ɯᵝ ɯᵝ dʑ æ m ɯᵝ"),
    ("h eɪ i <sp>", "m j ɯᵝ ɯᵝ z ɯᵝ", "m j ɯᵝ ɯᵝ dʑ i k ɯᵝ"),
    ("h eɪ eɪ", "m j ɯᵝ ɯᵝ z ɯᵝ", ""),
    ("h eɪ i ,", "m j ɯᵝ ɯᵝ z ɯᵝ", ""),
    ("h eɪ eɪ <sp>", "m j ɯᵝ ɯᵝ z", "n j ɯᵝ ɯᵝ s ɯᵝ"),
    ("h eɪ <sp>", "m j uː z", "m j uː z ɪ k"),
    ("h eɪ ,", "m j uː z ɯᵝ", "n j uː z"),
]


def tiny_pairs(files, native, bg):
    import json

    import onnxruntime as ort

    (model,) = [p for p, role in files["tiny_voca"].items() if p.suffix == ".onnx" and role == "train"]
    config = json.loads(model.with_suffix(".json").read_text())
    if (config["step"], config["frontend"], config["voices"]) != (174000, "oj-en-1", ["F2", "M2"]):
        raise ValueError("Unexpected Tiny Voca voices or phoneme inventory")
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    opts.inter_op_num_threads = 1
    opts.add_session_config_entry("session.intra_op.allow_spinning", "0")
    rng = np.random.default_rng(299)
    ort.set_seed(299)
    engine = ort.InferenceSession(str(model), sess_options=opts, providers=["CPUExecutionProvider"])

    for voice in range(2):
        for _ in range(48):
            for opening, target, negative in TINY_PAIRS:
                prosody = {
                    "voice": np.array([voice], dtype=np.int64),
                    "speed": rng.uniform(0.8, 1.24, 1).astype(np.float32),
                    "pitch_shift": rng.uniform(-0.27, 0.27, 1).astype(np.float32),
                    "pitch_range": rng.uniform(0.55, 1.45, 1).astype(np.float32),
                }
                accent = rng.integers(2, size=2)
                seed = int(rng.integers(2**32))
                # Empty confuser means the name alone, without the call.
                for good, prefix, word in (
                    (True, opening, target),
                    (False, opening if negative else "", negative or target),
                ):
                    seq = ["<bos>", *prefix.split(), *word.split(), ".", "<eos>"]
                    tokens = np.array([[config["symbols"].index(t) for t in seq]], np.int64)
                    stress = np.zeros_like(tokens)
                    if prefix:
                        stress[0, 2] = accent[0]
                    vowel = next(i for i, t in enumerate(word.split()) if t in ("ɯᵝ", "i", "uː"))
                    stress[0, 1 + len(prefix.split()) + vowel] = accent[1]
                    audio, _ = engine.run(None, dict(tokens=tokens, stress=stress, **prosody))
                    for x, end in paired_scene(audio.squeeze(), config["sample_rate"], bg, seed, native):
                        yield x, end if good else -1


# One Japanese speaker in four speaking styles. The test voices are separate.
TOHOKU_PAIRS = [
    ("ヘイ ミューズ", "ヘイ ニュース"),
    ("ヘイミューズ", "ヘイニュース"),
    ("ヘイ、ミューズ", "ヘイ、ジュース"),
    ("ヘー、ミューズ", "ヘー、ニュース"),
    ("ヘイ ミューズ", "ヘイ 水"),
    ("ヘイミューズ", "ヘイミュージック"),
    ("ヘー ミューズ", "ヘー ミュージアム"),
    ("ヘイ、ミューズ", "ミューズ"),
    ("ヘイ ミューズ", "ヘイ"),
    ("ヘイミューズ", "ヘイミュート"),
    ("ヘー ミューズ", "ヘー ジュース"),
    ("ヘイ、ミューズ", "ヘイ、ミュージカル"),
]


def tohoku_pairs(files, native, bg):
    import pyopenjtalk

    labels = {s: pyopenjtalk.extract_fullcontext(s) for pair in TOHOKU_PAIRS for s in pair}
    rng = np.random.default_rng(301)
    for model in sorted(files["tohoku"]):
        hts = pyopenjtalk.HTSEngine(bytes(model))
        rate = hts.get_sampling_frequency()
        for _ in range(12):
            for pair in TOHOKU_PAIRS:
                speed = float(rng.uniform(0.8, 1.24))
                pitch = float(rng.uniform(-3, 3))
                seed = int(rng.integers(2**32))
                for index, text in enumerate(pair):
                    hts.set_speed(speed)
                    hts.add_half_tone(pitch)
                    audio = hts.synthesize(labels[text])
                    for x, end in paired_scene(audio, rate, bg, seed, native):
                        yield x, end if index == 0 else -1


# English only. Reserve IDs 400 and above for calibration and held-out checks.
ENGLISH_PAIRS = (
    ("Hey Muse", "hey music"),
    ("Hey, Muse", "hey, mute"),
    ("Hey Muse", "hey news"),
    ("Hey, Muse", "hey, views"),
    ("Hey Muse", "hey use"),
    ("Hey, Muse", "a muse"),
)


def english_pairs(files, native, bg):
    import json
    from pathlib import Path

    import onnxruntime as ort
    from piper_tts import PiperVoice, SynthesisConfig
    from piper_tts.config import PiperConfig

    rng = np.random.default_rng(303)
    ort.set_seed(303)
    (model,) = [p for p, role in files["piper"].items() if p.suffix == ".onnx" and role == "shared"]
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    opts.inter_op_num_threads = 1
    opts.add_session_config_entry("session.intra_op.allow_spinning", "0")
    piper = PiperVoice(
        config=PiperConfig.from_dict(json.loads(Path(str(model) + ".json").read_text())),
        session=ort.InferenceSession(str(model), sess_options=opts, providers=["CPUExecutionProvider"]),
    )
    for sid in range(256, 400):
        for pair in ENGLISH_PAIRS:
            cfg = SynthesisConfig(speaker_id=sid, length_scale=float(rng.uniform(0.8, 1.25)))
            seed = int(rng.integers(2**32))
            for index, text in enumerate(pair):
                audio = np.concatenate([chunk.audio_float_array for chunk in piper.synthesize(text, cfg)])
                for x, end in paired_scene(audio, piper.config.sample_rate, bg, seed, native):
                    yield x, end if index == 0 else -1
