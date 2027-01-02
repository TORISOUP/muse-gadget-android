"""Only audited, revision-pinned voice and corpus files enter the pipeline."""

import hashlib
import json
import re
import urllib.request
from importlib.util import find_spec
from pathlib import Path
from urllib.parse import unquote

import yaml

MANIFEST = Path(__file__).with_name("datasets_manifest.json")
LICENSES = {
    "CC-BY-3.0": "https://creativecommons.org/licenses/by/3.0/",
    "CC-BY-4.0": "https://creativecommons.org/licenses/by/4.0/",
    "MIT": "https://opensource.org/license/mit",
    "Apache-2.0": "https://www.apache.org/licenses/LICENSE-2.0",
    "Public-Domain": "https://creativecommons.org/publicdomain/mark/1.0/",
    "CC0-1.0": "https://creativecommons.org/publicdomain/zero/1.0/",
    "PD-USGov": "https://commons.wikimedia.org/wiki/Template:PD-USGov-POTUS",
}
COMMONS = {"piano": ("ogg", "CC0-1.0", "{{cc-zero}}"), "address": ("oga", "PD-USGov", "{{PD-USGov-POTUS}}")}
REPOS = {
    "ami": "datasets/edinburghcstr/ami",
    "kokoro": "hexgrad/Kokoro-82M",
    "tiny_voca": "gachimoto/tiny-voca-ja",
    "piper": "rhasspy/piper-voices",
    "fleurs": "datasets/google/fleurs",
    "librispeech_asr": "datasets/openslr/librispeech_asr",
    "musan": "datasets/FluidInference/musan",
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def validate(name, dataset):
    if dataset["license"] not in LICENSES or not dataset["credit"].strip():
        raise ValueError(f"Unaudited license or credit: {name}")
    if name == "mei":
        if dataset["url"] != "https://pypi.org/project/pyopenjtalk-plus/0.4.1.post11/":
            raise ValueError("Unexpected HTS package")
        cards = {"LICENSE_mei_normal.htsvoice"}
    elif name == "tohoku":
        cards = {"COPYRIGHT.txt"}
        voices = {f"tohoku-f01-{tone}.htsvoice" for tone in ("neutral", "angry", "happy", "sad")}
        if (
            dataset["license"] != "CC-BY-4.0"
            or not re.fullmatch(
                r"https://raw\.githubusercontent\.com/icn-lab/htsvoice-tohoku-f01/[0-9a-f]{40}/",
                dataset["url"],
            )
            or set(dataset["files"]) != cards | voices
            or any(dataset["files"][voice]["split"] != "train" for voice in voices)
        ):
            raise ValueError("Expected pinned Tohoku F01 training voices and license")
    elif name in COMMONS:
        ext, license_id, _ = COMMONS[name]
        audio = f"{name}.{ext}"
        cards = {f"{name}.txt"}
        page = re.fullmatch(
            r"https://commons\.wikimedia\.org/w/index\.php\?title=File:([^&]+)&oldid=\d+", dataset["url"]
        )
        if not page or dataset["license"] != license_id or set(dataset["files"]) != cards | {audio}:
            raise ValueError(f"Unexpected Commons source: {name}")
        entry = dataset["files"][audio]
        if entry["split"] != "eval" or not re.fullmatch(
            r"https://upload\.wikimedia\.org/wikipedia/commons/[0-9a-f]/[0-9a-f]{2}/"
            + re.escape(unquote(page[1])),
            unquote(entry["url"]),
        ):
            raise ValueError(f"Unmatched or non-evaluation audio: {name}")
    else:
        folder = "noise/free-sound/" if name == "musan" else ""
        if name not in REPOS or not re.fullmatch(
            re.escape(f"https://huggingface.co/{REPOS[name]}/resolve/") + "[0-9a-f]{40}/" + folder,
            dataset["url"],
        ):
            raise ValueError(f"Unapproved or unpinned source: {name}")
        cards = {"LICENSE", "ANNOTATIONS"} if name == "musan" else {"README.md"}
        if name == "tiny_voca" and (
            dataset["license"] != "Apache-2.0"
            or {rel: entry["split"] for rel, entry in dataset["files"].items()}
            != {"README.md": "license", "onnx/model.json": "train", "onnx/model.onnx": "train"}
        ):
            raise ValueError("Expected only the Tiny Voca Japanese synthesizer and license")
        if name == "piper":
            for model in dataset["files"]:
                if model.endswith(".onnx"):
                    cards.add(str(Path(model).with_name("MODEL_CARD")))
                    if model + ".json" not in dataset["files"]:
                        raise ValueError(f"Missing configuration: {model}")
    if cards != {p for p, f in dataset["files"].items() if f["split"] == "license"}:
        raise ValueError(f"Missing license evidence: {name}")
    for path, f in dataset["files"].items():
        if not re.fullmatch("[a-zA-Z0-9_./-]+", path) or ".." in path or path.startswith("/"):
            raise ValueError(path)
        if not re.fullmatch("[a-f0-9]{64}", f["sha256"]) or f["split"] not in {
            "license",
            "train",
            "calibration",
            "eval",
            "shared",
        }:
            raise ValueError(f"Invalid manifest entry: {path}")


def check_card(path, expected, files=()):
    text = path.read_text()
    if path.stem in COMMONS:
        _, license_id, marker = COMMONS[path.stem]
        if expected != license_id or marker not in text.splitlines():
            raise ValueError(f"Commons license mismatch: {path}")
    elif path.name == "COPYRIGHT.txt":
        marker = "Creative Commons Attribution 4.0 license (CC-BY 4.0)"
        if expected != "CC-BY-4.0" or marker not in text:
            raise ValueError("Tohoku F01 license mismatch")
    elif path.name == "LICENSE":
        if (
            expected != "Public-Domain"
            or "All selected recordings were marked as in the Public Domain" not in text
        ):
            raise ValueError("MUSAN noise license mismatch")
    elif path.name == "ANNOTATIONS":
        allowed = {f"{stem}.wav" for stem in text.splitlines()[1:]}
        if (
            not text.startswith("Background noises:")
            or not set(files) - {"LICENSE", "ANNOTATIONS"} <= allowed
        ):
            raise ValueError("Unlisted MUSAN noise")
    elif path.name == "README.md":
        license_id = yaml.safe_load(text.split("---", 2)[1])["license"]
        if license_id not in (expected.lower(), [expected.lower()]):
            raise ValueError(f"License mismatch in {path}")
    elif path.name == "MODEL_CARD":
        if expected not in {
            "CC BY 4.0",
            "CC BY 4.0 (Hi-Fi Multi-Speaker English TTS Dataset, NVIDIA Corporation)",
            "https://creativecommons.org/licenses/by/4.0/",
            "public domain",
            "CC0",
        } or re.findall(r"^\* License: (.+)$", text, re.MULTILINE) != [expected]:
            raise ValueError(f"Piper data license mismatch: {path}")
    elif "Creative Commons Attribution 3.0" not in text or expected != "CC-BY-3.0":
        raise ValueError("Mei license mismatch")


def fetch(work, smoke):
    manifest = json.loads(MANIFEST.read_text())
    seen = {}
    for name, dataset in manifest.items():
        validate(name, dataset)
        for f in dataset["files"].values():
            if (
                f["split"] in ("train", "calibration", "eval")
                and seen.setdefault(f["sha256"], f["split"]) != f["split"]
            ):
                raise ValueError("Duplicate data across splits")
    files = {}
    for card in (True, False):
        for name, dataset in manifest.items():
            if smoke and not any(f.get("smoke") for f in dataset["files"].values()):
                continue
            for rel, f in dataset["files"].items():
                if (f["split"] == "license") != card or (smoke and not card and not f.get("smoke")):
                    continue
                path = work / "data" / name / rel
                if name == "mei":
                    path = Path(find_spec("pyopenjtalk").origin).parent / "htsvoice" / rel
                elif not path.exists():
                    print("Fetching", name, rel, flush=True)
                    path.parent.mkdir(parents=True, exist_ok=True)
                    tmp = path.with_suffix(".part")
                    if name in COMMONS:
                        url = dataset["url"] + "&action=raw" if card else f["url"]
                        request = urllib.request.Request(
                            url, headers={"User-Agent": "WakewordDatasetAudit/1.0"}
                        )
                        with urllib.request.urlopen(request) as response:
                            tmp.write_bytes(response.read())
                    else:
                        urllib.request.urlretrieve(dataset["url"] + rel, tmp)
                    if digest(tmp) != f["sha256"]:
                        raise ValueError(f"Download checksum mismatch: {rel}")
                    tmp.replace(path)
                if digest(path) != f["sha256"]:
                    raise ValueError(f"Checksum mismatch: {path}")
                if card:
                    check_card(path, f.get("data_license", dataset["license"]), dataset["files"])
                else:
                    files.setdefault(name, {})[path] = f["split"]
    return files


CACHE_INPUTS = (
    "datasets_manifest.json",
    "synthesis.py",
    "step2_synthesize_and_features.py",
    "additional_speech.py",
    "c_ext/build.py",
)
CACHE_ARTIFACTS = (
    "step2_v2.pkl",
    "extra_v2.pkl",
    "ambient_train.npy",
    "ambient_cal.npy",
    "teacher_soft_v3.pt",
)


def cache_fingerprint(root=MANIFEST.parent):
    h = hashlib.sha256()
    for rel in CACHE_INPUTS:
        h.update(rel.encode())
        h.update(b"\0")
        h.update(digest(Path(root) / rel).encode())
        h.update(b"\n")
    return h.hexdigest()


def prepare_cache(cache, root=MANIFEST.parent):
    if cache is None:
        return None
    cache_dir = Path(cache)
    fp = cache_fingerprint(root)
    meta_path = cache_dir / "cache_meta.json"
    has_artifacts = cache_dir.is_dir() and any((cache_dir / name).exists() for name in CACHE_ARTIFACTS)
    if meta_path.is_file():
        saved = json.loads(meta_path.read_text()).get("fingerprint")
        if saved != fp:
            raise ValueError(f"Feature cache fingerprint mismatch in {cache_dir}")
    elif has_artifacts:
        raise ValueError(f"Feature cache {cache_dir} is missing cache_meta.json")
    else:
        cache_dir.mkdir(parents=True, exist_ok=True)
        meta_path.write_text(json.dumps({"fingerprint": fp}, indent=2) + "\n")
    return cache_dir
