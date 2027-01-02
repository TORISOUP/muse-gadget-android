"""Source-balanced training, VTLP regularization, and continuous hard-negative mining."""

import pickle
from pathlib import Path

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from additional_speech import (
    ambient_features,
    english_pairs,
    japanese_examples,
    matched,
    piper_calibration,
    piper_pairs,
    tiny_pairs,
    tohoku_pairs,
)
from mixednet import MixedNet
from step2_synthesize_and_features import STEPS, backgrounds_by_split
from step3_train_and_export import batch, wake_loss


def jitter(x, ends):
    """Apply time warp, piecewise-linear VTLP (alpha in [0.88, 1.12]), SpecAugment, and mild smoothing noise."""
    n, channels, frames, _ = x.shape

    def rand():
        return torch.rand(n, 1, device=x.device)

    strength = (rand() < 0.65).float()
    points = torch.linspace(-1, 1, frames, device=x.device)[None]
    anchor = torch.where(ends >= 0, ends, 58).float()[:, None] * (6 / (frames - 1)) - 1
    time = points + (points - anchor) * strength * ((rand() - 0.5) * 0.22)

    # Piecewise-linear VTLP across the 40 mel bands (alpha in [0.88, 1.12]).
    u = torch.linspace(0, 1, channels, device=x.device)[None]
    alpha = 1.0 + strength * (rand() - 0.5) * 0.24
    f_hi = torch.clamp(0.92 / alpha, max=0.85)
    warped = torch.where(
        u <= f_hi,
        alpha * u,
        alpha * f_hi + (1.0 - alpha * f_hi) / (1.0 - f_hi) * (u - f_hi),
    )
    freq = warped * 2.0 - 1.0

    grid = torch.stack(
        (time[:, None, :].expand(-1, channels, -1), freq[:, :, None].expand(-1, -1, frames)), dim=3
    )
    out = (
        F.grid_sample(x.transpose(1, 3).transpose(2, 3), grid, align_corners=True)
        .transpose(2, 3)
        .transpose(1, 3)
    )
    f_start = (rand() * channels).floor()
    f_width = 0.5 + rand() * 2.0
    f_mask = (torch.arange(channels, device=x.device)[None] - f_start).abs() < strength * f_width
    spread = 1.0 + strength * (rand() - 0.5) * 0.4
    out = out * (~f_mask * spread)[:, :, None, None]
    # Mild additive spectrogram noise prevents overfitting to TTS vocoder artifacts.
    noise_gate = (rand() < 0.30).float()[:, :, None, None]
    out = out + noise_gate * torch.randn_like(out) * 0.35
    return out.clamp_(0, 26)


def refine(
    base_model,
    features,
    ends,
    background,
    device,
    epochs,
    pairs=None,
    mined=None,
    soft=None,
    lr=None,
    seed=292,
    batch_size=256,
    mined_per_batch=16,
):
    """Single-table refinement helper kept for unit tests and lightweight experiments."""
    torch.manual_seed(seed)
    model = MixedNet()
    model.load_state_dict(base_model.state_dict())

    samples = torch.from_numpy(background).transpose(1, 2).unsqueeze(-1)
    model.to(device)
    if lr is None:
        lr = 0.0025 if soft is not None else (0.00035 if mined is not None else 0.0008)
    peaks = torch.from_numpy(mined).transpose(1, 2).unsqueeze(-1) if mined is not None else None
    optimizer = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=2e-4)
    if pairs is not None:
        paired = torch.from_numpy(np.stack([x for x, _ in pairs])).transpose(1, 2).unsqueeze(-1)
        targets = torch.tensor([e for _, e in pairs])
        pair_table = torch.arange(len(targets)).reshape(-1, 2, 6).transpose(1, 2).reshape(-1, 2)
        assert (targets[pair_table[:, 0]] >= 0).all() and (targets[pair_table[:, 1]] == -1).all()
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, epochs, eta_min=min(lr * 0.05, 0.00004))

    for epoch in range(epochs):
        if epoch % 5 == 0:
            if pairs is not None and background.shape[0] >= 4:
                width = background.shape[1]
                offset = (epoch // 5 % 4) * (width // 4)
                flat = background.reshape(-1, 40)
                span = ((len(flat) - offset) // width) * width
                shifted = flat[offset : offset + span].reshape(-1, width, 40)
                samples = torch.from_numpy(shifted).transpose(1, 2).unsqueeze(-1)
            model.eval()
            with torch.no_grad():
                peak = torch.cat(
                    [
                        model.logits(batch(samples, ids, device)).amax(1).cpu()
                        for ids in torch.arange(len(samples)).split(256)
                    ]
                )
                hardest = peak.topk(max(1, len(samples) // 8)).indices
        model.train()
        total = 0.0
        order = torch.randperm(len(features))
        general = torch.randint(len(samples), (len(order),))
        hard = hardest[torch.randint(len(hardest), (len(order),))]
        bg_ids = torch.where(torch.rand(len(order)) < 0.45, hard, general)
        pair_batch = 24 if batch_size >= 200 else 12
        for idx, ids in enumerate(order.split(batch_size)):
            n_cur = len(ids)
            negative = bg_ids[idx * batch_size : idx * batch_size + n_cur]
            end = torch.cat([ends[ids], torch.full_like(ids, -2)]).to(device)
            base = batch(features, ids, device)
            noise = batch(samples, negative, device)
            if peaks is not None:
                count = min(mined_per_batch, len(noise))
                noise[:count] = batch(peaks, torch.randint(len(peaks), (count,)), device)
            x = torch.cat([jitter(base, end[:n_cur]), noise])
            cur_pairs = 0
            if pairs is not None:
                cur_pairs = min(pair_batch, len(pair_table))
                ids_pair = pair_table[torch.randint(len(pair_table), (cur_pairs,))].flatten()
                pair_end = targets[ids_pair].to(device)
                end = torch.cat([end, pair_end])
                x = torch.cat([x, batch(paired, ids_pair, device)])
            z = model.logits(x)
            soft_batch = soft[ids].to(device).float() if soft is not None else None
            loss = wake_loss(z, end, pair_count=cur_pairs, soft=soft_batch)
            optimizer.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 5)
            optimizer.step()
            total += loss.detach().item() * n_cur
        scheduler.step()
        if not np.isfinite(total):
            raise ValueError("Non-finite adaptation loss")
        if epoch == 0 or (epoch + 1) % 5 == 0 or epoch + 1 == epochs:
            print("Refine", epoch + 1, round(total / len(ends), 5), flush=True)
    return model.eval()


def continuous_logits(model, frames, device):
    # Start each block with a full clip of history. It exceeds the 201-frame
    # receptive field and is a multiple of the three-frame inference stride.
    history = STEPS * 3
    span = history * 160
    chunks = []
    for start in range(0, len(frames), span):
        window = frames[max(0, start - history) : start + span]
        features = torch.from_numpy(window).transpose(0, 1)[None, :, :, None]
        scores = model.logits(batch(features, slice(None), device))
        chunks.append(scores[0, STEPS if start else 0 :].cpu())
    return torch.cat(chunks)


@torch.no_grad()
def hard_negatives(model, background, device, count=1024):
    """Keep the full 225-frame history before high-scoring 5-step windows in continuous training speech."""
    frames = background.reshape(-1, 40)
    peaks = []
    positions = []
    for phase in range(3):
        logit = continuous_logits(model, frames[phase:], device)
        scores = logit.unfold(0, 5, 1).mean(-1)
        scores = scores[STEPS : (len(background) - 1) * STEPS].reshape(-1, STEPS)
        values, index = scores.max(1)
        peaks.append(values)
        positions.append(index * 3 + phase)
    strength, phase = torch.stack(peaks).max(0)
    blocks = strength.topk(min(len(strength), count)).indices
    offsets = torch.stack(positions)[phase[blocks], blocks] + 15
    starts = blocks * STEPS * 3 + offsets
    return frames[starts.numpy()[:, None] + np.arange(STEPS * 3)]


def operating_point(logits, calibration, noise, streams, native):
    """Choose the largest bias inside the validation budgets at the SDK's default cutoff."""
    masks = {
        f"{lang}_{key}": torch.tensor(
            [code == lang and positive == label for code, positive, _ in calibration]
        )
        for lang in ("ja", "en")
        for key, label in (("recall", True), ("near", False))
    }
    other = torch.tensor([lang == "background" for lang, _, _ in calibration])
    hours = (int(other.sum()) + len(noise)) * STEPS * 0.03 / 3600

    phase_hours = [len(stream) * 0.03 / 3600 for stream in streams]

    def hits(x, bias):
        return (x + bias).sigmoid().unfold(1, 5, 1).mean(-1).amax(1) > 0.22

    def rates(bias):
        fired = hits(logits, bias)
        background = int(fired[other].sum() + hits(noise, bias).sum())
        return {
            "bias": bias,
            **{key: fired[mask].float().mean().item() for key, mask in masks.items()},
            "background_accepts": background,
            "window_hours": hours,
            "phase_hours": phase_hours,
            "phase_wakes": [native.wakes((s + bias).sigmoid().numpy(), 0.22) for s in streams],
        }

    # Threshold crossings are monotone in the final affine layer's bias.
    bg_limit = int(hours * 0.4) if streams else int(hours * 0.1)
    low, high = -24 * 8, 4 * 8
    while low < high:
        mid = (low + high + 1) // 2
        result = rates(mid / 8)
        if (
            result["background_accepts"] <= bg_limit
            and all(count <= 0.46 * h for count, h in zip(result["phase_wakes"], phase_hours, strict=True))
            and sum(result["phase_wakes"]) <= 0.36 * sum(phase_hours)
            and result["ja_near"] <= 0.05
            and result["en_near"] <= 0.055
        ):
            low = mid
        else:
            high = mid - 1
    return rates(low / 8)


@torch.no_grad()
def adjust(model, calibration, extra, device, native):
    def logits(data):
        x = torch.from_numpy(data).transpose(1, 2).unsqueeze(-1)
        return torch.cat(
            [model.logits(batch(x, ids, device)).cpu() for ids in torch.arange(len(x)).split(256)]
        )

    frames = extra.reshape(-1, 40)
    streams = [continuous_logits(model, frames[phase:], device) for phase in range(3)]
    result = operating_point(
        logits(np.stack([x for _, _, x in calibration])), calibration, logits(extra), streams, native
    )
    model.head.bias.add_(result["bias"])
    return result


def _to_tensors(rows):
    x = torch.from_numpy(np.stack([feat for feat, _ in rows])).transpose(1, 2).unsqueeze(-1)
    e = torch.tensor([end for _, end in rows])
    return x, e


def quantization_clips(dataset, mined=None):
    rng = torch.Generator().manual_seed(294)
    base_X, base_E = dataset["base_X"], dataset["base_E"]
    add_X, add_E = dataset["add_X"], dataset["add_E"]
    b_perm = torch.randperm(len(base_E), generator=rng)
    a_perm = torch.randperm(len(add_E), generator=rng)
    parts = [
        batch(base_X, b_perm[(base_E >= 0)[b_perm]][:32], "cpu"),
        batch(base_X, b_perm[(base_E == -1)[b_perm]][:32], "cpu"),
        batch(base_X, b_perm[(base_E == -2)[b_perm]][:32], "cpu"),
        batch(add_X, a_perm[(add_E >= 0)[a_perm]][:32], "cpu"),
        batch(add_X, a_perm[(add_E == -1)[a_perm]][:16], "cpu"),
    ]
    amb_t = torch.from_numpy(dataset["ambient"]).transpose(1, 2).unsqueeze(-1)
    parts.append(batch(amb_t, torch.randperm(len(amb_t), generator=rng)[:24], "cpu"))
    if mined is not None:
        m_t = torch.from_numpy(mined).transpose(1, 2).unsqueeze(-1)
        parts.append(batch(m_t, torch.randperm(len(m_t), generator=rng)[:24], "cpu"))
    return torch.cat(parts)


def build_dataset(training, calibration, files, native, cache=None):
    """Build or load the source-balanced training, pair, calibration, and continuous datasets."""
    from step1_fetch_and_audit import prepare_cache

    cache_path = prepare_cache(cache)
    extra_cache = cache_path / "extra_v2.pkl" if cache_path else None
    bg_train_cache = cache_path / "ambient_train.npy" if cache_path else None
    bg_cal_cache = cache_path / "ambient_cal.npy" if cache_path else None

    if bg_train_cache and bg_train_cache.is_file() and bg_cal_cache.is_file():
        print("Loading cached continuous background features", flush=True)
        ambient = np.load(bg_train_cache)
        other = np.load(bg_cal_cache)
    else:
        ambient, other = ambient_features(files, native)
        if cache_path:
            cache_path.mkdir(parents=True, exist_ok=True)
            np.save(bg_train_cache, ambient)
            np.save(bg_cal_cache, other)

    if extra_cache and extra_cache.is_file():
        print("Loading cached additional speech features", flush=True)
        with extra_cache.open("rb") as f:
            cached = pickle.load(f)
        cal_all = calibration + cached["piper_cal"]
        accents = cached["accents"]
        pairs = cached["pairs"]
        additional = cached["additional"]
        counts = cached["counts"]
    else:
        dev = {p: role for p, role in files["fleurs"].items() if p.name == "dev.tar.gz"}
        bg = backgrounds_by_split({"fleurs": dev})
        piper_cal = piper_calibration(files, native, bg["calibration"])
        cal_all = calibration + piper_cal
        accents = list(japanese_examples(files, native, bg["train"]))
        pairs = list(matched(files, native, bg["train"]))
        more = list(piper_pairs(files, native, bg["train"]))
        varied = list(tiny_pairs(files, native, bg["train"]))
        spoken = list(tohoku_pairs(files, native, bg["train"]))
        english = list(english_pairs(files, native, bg["train"]))
        additional = more + varied + spoken + english
        pairs.extend(additional)
        counts = {
            "initial_train_clips": len(training),
            "additional_japanese_clips": len(accents),
            "piper_pairs": len(more),
            "piper_english_clips": len(english),
            "tiny_voca_clips": len(varied),
            "tohoku_clips": len(spoken),
            "paired_clips": len(pairs),
            "continuous_training_windows": len(ambient),
            "continuous_calibration_windows": len(other),
        }
        if cache_path:
            cache_path.mkdir(parents=True, exist_ok=True)
            with extra_cache.open("wb") as f:
                pickle.dump(
                    {
                        "piper_cal": piper_cal,
                        "accents": accents,
                        "pairs": pairs,
                        "additional": additional,
                        "counts": counts,
                    },
                    f,
                    protocol=pickle.HIGHEST_PROTOCOL,
                )

    base_X, base_E = _to_tensors(training)
    acc_X, acc_E = _to_tensors(accents)
    add_X, add_E = _to_tensors(additional)
    a1 = counts["piper_pairs"]
    a2 = a1 + counts["tiny_voca_clips"]
    a3 = a2 + counts["tohoku_clips"]
    add_slices = [(0, a1), (a1, a2), (a2, a3), (a3, len(add_E))]

    pairs_X, pairs_E = _to_tensors(pairs)
    pair_table = torch.arange(len(pairs_E)).reshape(-1, 2, 6).transpose(1, 2).reshape(-1, 2)
    assert (pairs_E[pair_table[:, 0]] >= 0).all() and (pairs_E[pair_table[:, 1]] == -1).all()

    n_matched = len(pairs) - len(additional)
    p_end1 = n_matched // 2
    p_end2 = (n_matched + counts["piper_pairs"]) // 2
    p_end3 = (n_matched + counts["piper_pairs"] + counts["tiny_voca_clips"]) // 2
    p_end4 = (n_matched + counts["piper_pairs"] + counts["tiny_voca_clips"] + counts["tohoku_clips"]) // 2
    pair_groups = [
        pair_table[0:p_end1],
        pair_table[p_end1:p_end2],
        pair_table[p_end2:p_end3],
        pair_table[p_end3:p_end4],
        pair_table[p_end4:],
    ]

    full_counts = {
        **counts,
        "train_clips": len(training) + len(accents) + len(additional) + len(ambient),
        "calibration_clips": len(cal_all) + len(other),
        "refinement_epochs": [45, 10, 10],
    }
    print("Balanced dataset", full_counts, flush=True)
    return {
        "base_X": base_X,
        "base_E": base_E,
        "acc_X": acc_X,
        "acc_E": acc_E,
        "add_X": add_X,
        "add_E": add_E,
        "add_slices": add_slices,
        "pairs_X": pairs_X,
        "pairs_E": pairs_E,
        "pair_groups": pair_groups,
        "cal_all": cal_all,
        "ambient": ambient,
        "other": other,
        "counts": full_counts,
    }


@torch.no_grad()
def _recompute_bn(model, batch_fn, steps=200):
    """Recompute exact BatchNorm2d running statistics after SWA parameter averaging."""
    for module in model.modules():
        if isinstance(module, nn.BatchNorm2d):
            module.reset_running_stats()
            module.momentum = None
    model.train()
    for _ in range(steps):
        x, _ = batch_fn()
        model.logits(x)
    for module in model.modules():
        if isinstance(module, nn.BatchNorm2d):
            module.momentum = 0.1
    model.eval()


def _train_balanced_stage(
    model,
    dataset,
    device,
    epochs,
    lr,
    stage_seed,
    steps_per_epoch=450,
    mined=None,
    mined_per_batch=18,
    swa_tail=0,
    tag="Train",
):
    torch.manual_seed(stage_seed)
    model = model.to(device)
    base_X, base_E = dataset["base_X"], dataset["base_E"]
    acc_X, acc_E = dataset["acc_X"], dataset["acc_E"]
    add_X, add_E = dataset["add_X"], dataset["add_E"]
    add_slices = dataset["add_slices"]
    pairs_X, pairs_E = dataset["pairs_X"], dataset["pairs_E"]
    pair_groups = dataset["pair_groups"]
    ambient = dataset["ambient"]

    # Balanced Japanese-boosted additional speech quotas (Piper JA 14, Tiny Voca 18, Tohoku 20, Piper EN 12).
    add_quota = (14, 18, 20, 12)
    # Source-balanced minimal pairs: 3 pairs from each of the 5 groups (15 pairs = 30 clips).
    pair_quota = (3, 3, 3, 3, 3)

    samples = torch.from_numpy(ambient).transpose(1, 2).unsqueeze(-1)
    peaks = torch.from_numpy(mined).transpose(1, 2).unsqueeze(-1) if mined is not None else None
    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=2e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, epochs, eta_min=min(lr * 0.05, 0.00003))
    swa_states = []
    hardest = torch.arange(len(samples))

    def sample_batch():
        b_ids = torch.randint(len(base_E), (76,))
        ac_ids = torch.randint(len(acc_E), (20,))
        a_ids = torch.cat(
            [torch.randint(lo, hi, (q,)) for (lo, hi), q in zip(add_slices, add_quota, strict=True)]
        )
        x_speech = torch.cat(
            [batch(base_X, b_ids, device), batch(acc_X, ac_ids, device), batch(add_X, a_ids, device)]
        )
        e_speech = torch.cat([base_E[b_ids], acc_E[ac_ids], add_E[a_ids]]).to(device)
        x_speech = jitter(x_speech, e_speech)

        # Global ambient negatives (96 clips: 45% online hard + 55% random)
        bg_ids = torch.cat(
            [hardest[torch.randint(len(hardest), (43,))], torch.randint(len(samples), (53,))]
        )
        noise = batch(samples, bg_ids, device)
        if peaks is not None:
            c_m = min(mined_per_batch, len(noise))
            noise[:c_m] = batch(peaks, torch.randint(len(peaks), (c_m,)), device)

        p_ids = torch.cat(
            [
                grp[torch.randint(len(grp), (q,))].flatten()
                for grp, q in zip(pair_groups, pair_quota, strict=True)
            ]
        )
        x = torch.cat([x_speech, noise, batch(pairs_X, p_ids, device)])
        end = torch.cat(
            [e_speech, torch.full((96,), -2, dtype=torch.long, device=device), pairs_E[p_ids].to(device)]
        )
        return x, end

    for epoch in range(epochs):
        if epoch % 5 == 0:
            width = ambient.shape[1]
            offset = (epoch // 5 % 4) * (width // 4)
            flat = ambient.reshape(-1, 40)
            span = ((len(flat) - offset) // width) * width
            shifted = flat[offset : offset + span].reshape(-1, width, 40)
            samples = torch.from_numpy(shifted).transpose(1, 2).unsqueeze(-1)
            model.eval()
            with torch.no_grad():
                pk = torch.cat(
                    [
                        model.logits(batch(samples, ids, device)).amax(1).cpu()
                        for ids in torch.arange(len(samples)).split(256)
                    ]
                )
                hardest = pk.topk(max(1, len(samples) // 8)).indices
        model.train()
        total = 0.0
        for _ in range(steps_per_epoch):
            x, end = sample_batch()
            z = model.logits(x)
            loss = wake_loss(z, end, pair_count=sum(pair_quota))
            opt.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 5)
            opt.step()
            total += loss.detach().item()
        sched.step()
        if not np.isfinite(total):
            raise ValueError("Non-finite training loss")
        if swa_tail > 0 and epoch >= epochs - swa_tail:
            swa_states.append({k: v.detach().clone() for k, v in model.state_dict().items()})
        if epoch == 0 or (epoch + 1) % 5 == 0 or epoch + 1 == epochs:
            print(tag, f"{epoch + 1}/{epochs}", round(total / steps_per_epoch, 5), flush=True)

    if swa_states:
        avg = {
            k: torch.stack([s[k] for s in swa_states]).mean(0)
            if swa_states[0][k].is_floating_point()
            else swa_states[-1][k]
            for k in swa_states[0]
        }
        model.load_state_dict(avg)
        _recompute_bn(model, sample_batch, steps=200)
    return model.eval()


def train_and_mine(dataset, native, device, work=None):
    """Train MixedNet directly with Japanese-boosted balanced batches, SWA, and 2-round continuous mining."""
    ambient = dataset["ambient"]
    torch.manual_seed(101)
    model = _train_balanced_stage(
        MixedNet(),
        dataset,
        device,
        epochs=45,
        lr=0.003,
        stage_seed=364,
        steps_per_epoch=450,
        swa_tail=6,
        tag="Base",
    )
    if work is not None:
        torch.save(model.state_dict(), Path(work) / "ckpt_base.pt")

    mined_r1 = hard_negatives(model, ambient, device, count=1024)
    print("Mined round 1", mined_r1.shape, flush=True)
    model = _train_balanced_stage(
        model,
        dataset,
        device,
        epochs=10,
        lr=0.0005,
        stage_seed=368,
        steps_per_epoch=450,
        mined=mined_r1,
        mined_per_batch=18,
        swa_tail=4,
        tag="Mine1",
    )
    if work is not None:
        torch.save(model.state_dict(), Path(work) / "ckpt_mined_r1.pt")

    mined_r2 = hard_negatives(model, ambient, device, count=1536)
    print("Mined round 2", mined_r2.shape, flush=True)
    model = _train_balanced_stage(
        model,
        dataset,
        device,
        epochs=10,
        lr=0.00025,
        stage_seed=377,
        steps_per_epoch=450,
        mined=mined_r2,
        mined_per_batch=24,
        swa_tail=4,
        tag="Mine2",
    )
    if work is not None:
        torch.save(model.state_dict(), Path(work) / "ckpt_mined_r2.pt")

    stats = adjust(model, dataset["cal_all"], dataset["other"], device, native)
    print("Calibration", stats, flush=True)
    return model, quantization_clips(dataset, mined_r2), stats
