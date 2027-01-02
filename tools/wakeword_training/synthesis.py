"""Local TTS. Explicit Kokoro phonemes keep pronunciations and accents reviewable."""

from itertools import cycle, islice

import numpy as np
import torch

# Each pair is (surface form, Kokoro v1 phonemes).
POS = {
    "ja": [
        ("ヘイ ミューズ", "hei mʲɨːzɨ"),
        ("ヘイミューズ", "heːmʲɨːzɨ"),
        ("ヘイ、ミューズ", "heː, mʲɨːzɨ"),
        ("ヘイ ミューズ", "hei mʲɨːz"),
        ("ヘイ ミューズ", "he↗i mʲɨ↘ːzɨ"),
        ("ヘイ ミューズ", "heː mjˈuːz"),
    ],
    "en": [("Hey Muse", "hˈA mjˈuːz"), ("Hey, Muse", "hA, mjˈuz")],
}
NEAR = {
    "ja": [
        ("へい、ニュース", "hei, ɲɨːsɨ"),
        ("へい、水", "hei mʲizɨ"),
        ("へー、ミュージアム", "heː mʲɨːʥiamɯ"),
        ("えー、ミュージック", "eː mʲɨːʥiʔkɯ"),
        ("へい、ジュース", "hei ʥɨːsɨ"),
        ("へい、まい", "hei mai"),
        ("ミューズ", "mʲɨːzɨ"),
        ("ヘイ", "hei"),
        ("ミュージカル", "mʲɨːʥikaɾɯ"),
    ],
    "en": [
        ("hey music", "hˈA mjˈuzɪk"),
        ("hey news", "hˈA nˈuz"),
        ("hey mute", "hˈA mjˈut"),
        ("hey views", "hˈA vjˈuz"),
        ("hey use", "hˈA jˈuz"),
        ("a muse", "ə mjˈuz"),
        ("hey user", "hˈA jˈuzɚ"),
        ("amuse", "əmjˈuz"),
        ("hey", "hˈA"),
        ("muse", "mjˈuz"),
    ],
}


def phrases(lang, smoke, repeats, train=False):
    for positive, table in ((True, POS), (False, NEAR)):
        options = table[lang]
        n = (4 if positive else len(options)) if smoke else repeats * max(len(options), 8)
        if smoke and positive and train:
            n *= 4 if lang == "ja" else 2
        for text, phonemes in islice(cycle(options), n):
            yield positive, text, phonemes


@torch.inference_mode()
def synthesize(files, device, rng, smoke):
    import pyopenjtalk
    from kokoro import KModel
    from piper_tts import PiperVoice, SynthesisConfig

    root = next(p.parent for p in files["kokoro"] if p.name == "config.json")
    model = (
        KModel(
            repo_id="hexgrad/Kokoro-82M",
            config=str(root / "config.json"),
            model=str(root / "kokoro-v1_0.pth"),
        )
        .eval()
        .to(device)
    )
    voices = {
        p.stem: torch.load(p, weights_only=True, map_location="cpu")
        for p in files["kokoro"]
        if p.suffix == ".pt"
    }
    for path, split in files["kokoro"].items():
        if path.suffix != ".pt":
            continue
        voice = path.stem
        lang = "ja" if voice.startswith("j") else "en"
        train = split == "train"
        partners = [
            p.stem
            for p, role in files["kokoro"].items()
            if role == "train"
            and p.suffix == ".pt"
            and p != path
            and (p.stem.startswith("j") == (lang == "ja"))
        ]
        for positive, text, phones in phrases(lang, smoke, 24 if train and lang == "ja" else 5, train):
            if set(phones) - model.vocab.keys():
                raise ValueError(f"Unknown phoneme in {phones}")
            style = voices[voice]
            if train and rng.random() < 0.6:
                style = torch.lerp(style, voices[rng.choice(partners)], float(rng.uniform(0.1, 0.8)))
            if train and lang == "ja" and positive and rng.random() < 0.2:
                en = [
                    p.stem
                    for p, role in files["kokoro"].items()
                    if p.suffix == ".pt" and role == "train" and p.stem.startswith("a")
                ]
                style = torch.lerp(style, voices[rng.choice(en)], 0.35)
                phones = "heː mjˈuːz"
            audio = model(phones, style[len(phones) - 1], speed=float(rng.uniform(0.82, 1.24)))
            yield split, lang, positive, "kokoro", voice, text, audio.numpy(), 24000
    del model
    # Reserve a disjoint range of speaker IDs. The highest IDs never enter mixtures.
    for path, role in files["piper"].items():
        if path.suffix != ".onnx":
            continue
        piper = PiperVoice.load(path)
        speakers = [0]
        if role == "shared":
            speakers = [0, 880] if smoke else [*range(128), *range(880, 904)]
        for sid in speakers:
            split = "train" if sid < 880 else "eval"
            for positive, text, _ in phrases("en", smoke, 1 if role == "shared" else 4):
                cfg = SynthesisConfig(speaker_id=sid, length_scale=float(rng.uniform(0.82, 1.18)))
                samples = np.concatenate([x.audio_float_array for x in piper.synthesize(text, cfg)])
                yield (
                    split,
                    "en",
                    positive,
                    "piper",
                    f"{path.stem}/{sid}",
                    text,
                    samples,
                    piper.config.sample_rate,
                )
        del piper
    for positive, text, _ in phrases("ja", smoke, 5):
        audio, rate = pyopenjtalk.tts(
            text, speed=float(rng.uniform(0.85, 1.2)), half_tone=float(rng.uniform(-2, 2))
        )
        yield "eval", "ja", positive, "openjtalk", "mei", text, audio, rate
