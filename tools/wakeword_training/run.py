"""Train and evaluate from a clean workspace. No cloud resources are created here."""

import argparse
import pickle
import random
from pathlib import Path

import numpy as np
import torch

from c_ext.build import ET, build
from native import Native
from step1_fetch_and_audit import MANIFEST, digest, fetch, prepare_cache
from step2_synthesize_and_features import prepare
from step3_train_and_export import train
from step4_evaluate_and_attribution import evaluate, write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--ww", required=True, type=Path, help="esp32/components/muse_wakeword")
    parser.add_argument("--device", choices=["cpu", "cuda", "auto"], default="auto")
    parser.add_argument("--smoke", action="store_true")
    parser.add_argument("--cache", type=Path, default=None, help="Optional feature/teacher cache directory")
    args = parser.parse_args()
    work, ww = args.work.resolve(), args.ww.resolve()
    cache = prepare_cache(args.cache.resolve()) if (args.cache and not args.smoke) else None
    output = work / ("smoke" if args.smoke else "full")
    output.mkdir(parents=True, exist_ok=False)
    device = args.device
    if device == "auto":
        device = "cuda" if torch.cuda.is_available() else "cpu"
    if device == "cuda" and not torch.cuda.is_available():
        parser.error("CUDA requested but not available")
    seed = 29
    random.seed(seed)
    torch.manual_seed(seed)
    np.random.seed(seed)
    import onnxruntime

    onnxruntime.set_seed(seed)
    torch.backends.cudnn.deterministic = True
    print("1/4 Verifying licenses and hashes", flush=True)
    files = fetch(work, args.smoke)
    if not ((work / "libmuse_wakeword.so").is_file() and (work / f"executorch-{ET}").is_dir()):
        build(ww, work)
    native = Native(work)
    print("2/4 Synthesizing speech and extracting features", flush=True)
    step2_cache = (cache / "step2_v2.pkl") if (cache and not args.smoke) else None
    if step2_cache and step2_cache.is_file():
        print("Loading cached step2 features", step2_cache, flush=True)
        with step2_cache.open("rb") as f:
            training, calibration, evaluation = pickle.load(f)
    else:
        training, calibration, evaluation = prepare(
            files, native, device, np.random.default_rng(seed), args.smoke
        )
        if step2_cache:
            step2_cache.parent.mkdir(parents=True, exist_ok=True)
            with step2_cache.open("wb") as f:
                pickle.dump((training, calibration, evaluation), f, protocol=pickle.HIGHEST_PROTOCOL)
    info = {
        "seed": seed,
        "device": device,
        "smoke": args.smoke,
        "manifest_sha256": digest(MANIFEST),
        "train_clips": len(training),
        "calibration_clips": len(calibration),
        "eval_clips": len(evaluation),
    }
    write_json(output / "run.json", info)
    print("3/4 Training and exporting", flush=True)
    candidate = output / "hey_muse_ja_en.pte"
    probe = np.concatenate(
        [next(row[-1] for row in evaluation if row[0] == lang and row[1]) for lang in ("ja", "en")]
    )
    contract, calibration_stats, counts = train(
        training, calibration, device, args.smoke, native, probe, work, candidate, files, cache=cache
    )
    write_json(output / "run.json", info | counts)
    write_json(output / "calibration.json", calibration_stats)
    print("4/4 Measuring compiled runners and writing attribution", flush=True)
    report = evaluate(
        native, ww / "models/hey_muse.pte", candidate, evaluation, files, args.smoke, contract, output
    )
    for name in ("upstream", "candidate"):
        print(name, next(r for r in report[name]["curve"] if r["cutoff"] == 0.22))
    print(output, contract["parity_steps"], "matching ESP-NN steps")


if __name__ == "__main__":
    main()
