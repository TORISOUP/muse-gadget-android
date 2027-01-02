import json
from collections import defaultdict

import numpy as np

from step1_fetch_and_audit import LICENSES, MANIFEST, digest
from step2_synthesize_and_features import RATE, corpus, pcm16

CUTOFFS = sorted({i / 100 for i in range(5, 100, 5)} | {0.13, 0.22, 0.26})


def measure(native, model, evaluation, files, smoke):
    clips = []
    streams = []
    with native.runner(model) as run:
        for lang, positive, engine, voice, _, condition, pcm in evaluation:
            clips.append((lang, positive, engine, voice, condition, run(pcm)))
        if smoke:
            rng = np.random.default_rng(100)
            streams.append(("synthetic_noise", 30.0, run(pcm16(rng.normal(0, 0.03, 30 * RATE)))))
        for name in ("fleurs", "librispeech_asr", "ami", "musan", "address", "piano"):
            for path, split in files.get(name, {}).items():
                if split != "eval":
                    continue
                samples = 0
                scores = []
                for audio in corpus(path):
                    scores.append(run(pcm16(audio), reset=samples == 0))
                    samples += len(audio)
                source = path.parents[1].name if name == "fleurs" else path.parent.name
                key = f"{name}/{path.name}" if source == name else f"{name}/{source}/{path.name}"
                streams.append((key, samples / RATE, np.concatenate(scores)))
    hours = sum(d for _, d, _ in streams) / 3600
    if not smoke and hours < 20:
        raise ValueError(f"Only {hours:.2f} negative hours")
    curve = []
    by_condition = defaultdict(dict)
    by_voice = defaultdict(dict)
    for cutoff in CUTOFFS:
        groups = defaultdict(list)
        for lang, positive, engine, voice, condition, scores in clips:
            detected = int(native.wakes(scores, cutoff) > 0)
            metric = "recall" if positive else "near_miss_rate"
            for key in (f"{lang}_{metric}", f"{lang}_{engine}_{metric}"):
                groups[key].append(detected)
            if cutoff == 0.22:
                for bucket in (by_condition[condition], by_voice[f"{engine}/{voice}"]):
                    counts = bucket.setdefault(f"{lang}_{metric}", {"accepted": 0, "total": 0})
                    counts["accepted"] += detected
                    counts["total"] += 1
        counts = {name: native.wakes(scores, cutoff) for name, _, scores in streams}
        curve.append(
            dict(
                cutoff=cutoff,
                false_wakes=counts,
                false_wakes_per_hour=sum(counts.values()) / hours,
                **{key: sum(values) / len(values) for key, values in groups.items()},
            )
        )
    return {
        "pte_sha256": digest(model),
        "negative_hours": hours,
        "seconds": {k: d for k, d, _ in streams},
        "clips": {k: len(v) for k, v in groups.items()},
        "default_by_condition": by_condition,
        "default_by_voice": by_voice,
        "curve": curve,
    }


def compare(baseline, candidate):
    # Match each upstream false-wake budget and maximize mean bilingual recall.
    result = {}
    for preset, threshold in (("low", 0.26), ("default", 0.22), ("high", 0.13)):
        previous = next(x for x in baseline["curve"] if x["cutoff"] == threshold)
        feasible = [
            x
            for x in candidate["curve"]
            if x["false_wakes_per_hour"] <= previous["false_wakes_per_hour"]
            and x["ja_recall"] > previous["ja_recall"]
            and x["en_recall"] >= previous["en_recall"]
            and all(
                x[f"{lang}_near_miss_rate"] <= previous[f"{lang}_near_miss_rate"] for lang in ("en", "ja")
            )
        ]
        best = max(
            feasible,
            key=lambda x: (x["en_recall"] + x["ja_recall"], -abs(x["cutoff"] - threshold)),
            default=None,
        )
        result[preset] = best["cutoff"] if best else None
    return result


def write_json(path, obj):
    path.write_text(json.dumps(obj, ensure_ascii=False, allow_nan=False, indent=2) + "\n")


def evaluate(native, upstream, candidate, evaluation, files, smoke, contract, output):
    baseline, trained = (measure(native, path, evaluation, files, smoke) for path in (upstream, candidate))
    report = {
        "smoke": smoke,
        "upstream": baseline,
        "candidate": trained,
        "suggested_cutoffs": None if smoke else compare(baseline, trained),
    }
    write_json(output / "evaluation.json", report)
    metadata = json.loads(upstream.with_suffix(".json").read_text())
    manifest = {
        k: metadata[k]
        for k in (
            "schema_version",
            "format",
            "executorch",
            "architecture",
            "frontend",
            "input",
            "output",
            "state_bytes",
            "state_contract",
            "detector",
        )
    }
    manifest["architecture"]["training_clip_ms"] = len(evaluation[0][-1]) * 1000 // RATE
    manifest.update(
        contract,
        model="Hey Muse Japanese and English streaming MixedNet",
        wake_phrase="Hey Muse",
        pte_size=candidate.stat().st_size,
        pte_sha256=trained["pte_sha256"],
        smoke=smoke,
    )
    write_json(candidate.with_suffix(".json"), manifest)
    datasets = json.loads(MANIFEST.read_text())
    lines = [
        "# Hey Muse — Japanese and English",
        "",
        (
            "The bilingual model uses synthesized speech, with changes to timing, pitch, "
            "level, background noise and room acoustics. Training and evaluation use separate "
            "speakers or recordings. Original recordings and synthesis tools are not bundled."
        ),
        "",
        "## Speech and audio credits",
        "",
    ]
    for name, used in files.items():
        data = datasets[name]
        url = data["url"].replace("/resolve/", "/tree/")
        if name == "tohoku":
            url += "COPYRIGHT.txt"
        license_id = data["license"]
        roles = set(used.values()) - {"shared"}
        if name == "piper":
            roles.update(("train", "eval"))
            if not smoke:
                roles.add("calibration")
        if name == "fleurs":
            roles.add("calibration")
        purposes = {"train": "training", "calibration": "calibration", "eval": "evaluation"}
        lines.extend(
            [
                f"- [{data['credit']}]({url}) — [{license_id}]({LICENSES[license_id]}), "
                + ", ".join(label for key, label in purposes.items() if key in roles)
            ]
        )
        if name == "piper":
            for voice in sorted(p for p in used if p.suffix == ".onnx"):
                card = next(key for key in data["files"] if key.endswith(f"/{voice.name}"))
                card = card.rsplit("/", 1)[0] + "/MODEL_CARD"
                source = data["files"][card]["data_license"]
                lines.append(f"  - [{voice.stem}]({url.replace('/tree/', '/blob/')}{card}) — {source}")
            if not smoke:
                lines.extend(
                    [
                        (
                            "  - Hi-Fi Multi-Speaker English TTS, Bakhturina et al., NVIDIA, "
                            "[CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), https://openslr.org/109/"
                        ),
                        "  - CSTR Alba, University of Edinburgh, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), https://datashare.ed.ac.uk/handle/10283/3270",
                        "  - LibriVox and LJ Speech (public domain), OHF-Voice datasets (CC0).",
                    ]
                )
    (output / "ATTRIBUTION.md").write_text("\n".join(lines) + "\n")
    return report
