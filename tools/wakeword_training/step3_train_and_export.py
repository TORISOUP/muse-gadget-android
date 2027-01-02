from pathlib import Path

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from export_model import export
from mixednet import SCALE, MixedNet
from step2_synthesize_and_features import STEPS


class Teacher(nn.Module):
    def __init__(self, width):
        super().__init__()
        self.encoder = nn.Sequential(nn.Conv1d(40, width, 5, stride=3), nn.BatchNorm1d(width), nn.SiLU())
        self.gru = nn.GRU(width, width, batch_first=True, num_layers=2)
        self.head = nn.Linear(width, 1)

    def logits(self, x):
        encoded = self.encoder(F.pad(x.squeeze(-1), (2, 0)))
        return self.head(self.gru(encoded.transpose(1, 2))[0]).squeeze(-1)


def batch(features, ids, device):
    return (features[ids].to(device).float() + 128) * SCALE


def wake_loss(logits, end, pair_count=0, soft=None):
    """Window-aligned loss with don't-care margins, 5-step suppression, and logit norm cap."""
    delta = torch.arange(STEPS, device=logits.device) - end[:, None]
    positive = end >= 0
    target = (positive[:, None] & (delta >= 0) & (delta <= 6)).float()
    dont_care = positive[:, None] & (((delta >= -2) & (delta <= -1)) | ((delta >= 7) & (delta <= 8)))
    mask = (~dont_care).float()
    weight = mask * (1.0 + target * 5.0 + (end[:, None] == -1).float() * 1.5)
    loss = F.binary_cross_entropy_with_logits(logits, target, weight)
    if soft is not None:
        n_soft = len(soft)
        distill = F.binary_cross_entropy_with_logits(logits[:n_soft] / 2, soft, weight[:n_soft])
        loss = 0.65 * loss + 0.35 * 4.0 * distill

    window = logits.unfold(1, 5, 1).mean(-1)
    offsets = torch.arange(-1, 4, device=logits.device)
    idx = end.clamp(1, window.shape[1] - 4)[:, None] + offsets[None, :]
    match = window.gather(1, idx).amax(dim=1)
    reject_win = window.amax(dim=1)
    reject_frame = logits.amax(dim=1)
    neg_focus = 0.65 * F.softplus(3.0 + reject_win) + 0.35 * F.softplus(2.5 + reject_frame)
    pos_focus = F.softplus(3.0 - match)
    loss = loss + 0.35 * torch.where(positive, pos_focus, neg_focus).mean()

    if pair_count > 0:
        n_pair = 2 * pair_count
        target_score = match[-n_pair::2]
        confuser_peak = window[-n_pair + 1 :: 2].amax(dim=1)
        loss = loss + 0.18 * F.softplus(6.0 + confuser_peak - target_score).mean()

    # Soft cap on extreme logits (> 6.0) prevents easy voices from inflating weight norms and bias.
    logit_reg = (logits.abs() - 6.0).clamp_min(0.0).pow(2).mean()
    return loss + 0.015 * logit_reg


def fit(model, features, ends, epochs, device, soft=None, background=None, batch_size=128):
    model.train().to(device)
    optimizer = torch.optim.AdamW(model.parameters(), lr=0.003, weight_decay=2e-4)
    schedule = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, epochs, eta_min=0.00005)
    samples = torch.from_numpy(background).transpose(1, 2).unsqueeze(-1) if background is not None else None
    for epoch in range(epochs):
        total = 0.0
        order = torch.randperm(len(ends))
        bg_ids = torch.randint(len(samples), (len(order),)) if samples is not None else None
        for idx, ids in enumerate(order.split(batch_size)):
            end = ends[ids].to(device)
            x = batch(features, ids, device)
            if samples is not None:
                neg_count = max(1, len(ids) // 2)
                neg_ids = bg_ids[idx * batch_size : idx * batch_size + neg_count]
                x = torch.cat([x, batch(samples, neg_ids, device)])
                end = torch.cat([end, torch.full((neg_count,), -2, dtype=end.dtype, device=device)])
            logits = model.logits(x)
            soft_batch = soft[ids].to(device).float() if soft is not None else None
            loss = wake_loss(logits, end, soft=soft_batch)
            optimizer.zero_grad()
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 5)
            optimizer.step()
            total += loss.detach().item() * len(ids)
        schedule.step()
        if not np.isfinite(total):
            raise ValueError("Non-finite training loss")
        if epoch == 0 or (epoch + 1) % 5 == 0 or epoch + 1 == epochs:
            print(type(model).__name__, epoch + 1, round(total / len(ends), 5), flush=True)
    model.eval()


@torch.no_grad()
def calibrate(model, calibration, device):
    # Use reserved voices and disjoint dev speech, never the evaluation audio.
    data = np.stack([x for _, _, x in calibration])
    features = torch.from_numpy(data).transpose(1, 2).unsqueeze(-1)
    logits = torch.cat(
        [model.logits(batch(features, ids, device)).cpu() for ids in torch.arange(len(data)).split(128)]
    )
    masks = {
        f"{lang}_{kind}": torch.tensor([code == lang and pos == label for code, pos, _ in calibration])
        for lang in ("ja", "en")
        for kind, label in (("recall", True), ("near", False))
    }
    background = torch.tensor([code == "background" for code, _, _ in calibration])
    best = None
    for adjustment in np.arange(-12.0, 0.01, 0.125):
        fired = ((logits + float(adjustment)).sigmoid().unfold(1, 5, 1).mean(-1).amax(1) > 0.22).float()
        rates = {key: fired[mask].mean().item() for key, mask in masks.items()}
        recalls = (rates["ja_recall"], rates["en_recall"])
        cost = sum(max(0, rates[lang + "_near"] - 0.05) for lang in ("ja", "en"))
        rates["background_accepts"] = int(fired[background].sum())
        score = min(recalls) + sum(recalls) / 2 - 3 * (cost + rates["background_accepts"])
        if best is None or score >= best[0]:
            best = score, float(adjustment), rates
    _, bias, rates = best
    model.head.bias.add_(bias)
    print("Calibration", bias, rates, flush=True)
    return {"bias": bias, **rates}


def teacher_ensemble(features, ends, epochs, device, background=None, batch_size=128, cache=None):
    from step1_fetch_and_audit import prepare_cache

    cache_dir = prepare_cache(cache)
    cache_file = cache_dir / "teacher_soft_v3.pt" if cache_dir is not None else None
    if cache_file and cache_file.is_file():
        cached = torch.load(cache_file, map_location="cpu", weights_only=True)
        if cached.shape == (len(ends), STEPS):
            print("Loaded cached teacher ensemble soft targets", cached.shape, flush=True)
            return cached
    targets = []
    for width in (64, 96, 128):
        teacher = Teacher(width)
        fit(teacher, features, ends, epochs, device, background=background, batch_size=batch_size)
        with torch.no_grad():
            targets.append(
                torch.cat(
                    [
                        (teacher.logits(batch(features, ids, device)) / 2).sigmoid().cpu()
                        for ids in torch.arange(len(ends)).split(256)
                    ]
                )
            )
        del teacher
    soft = torch.stack(targets).mean(0).to(torch.float16)
    if cache_file:
        cache_file.parent.mkdir(parents=True, exist_ok=True)
        torch.save(soft, cache_file)
    return soft


def train(training, calibration, device, smoke, native, probe, work, path, files, cache=None):
    if smoke:
        features = torch.from_numpy(np.stack([x for x, _ in training])).transpose(1, 2).unsqueeze(-1)
        ends = torch.tensor([end for _, end in training])
        soft = teacher_ensemble(features, ends, 24, device, batch_size=128)
        model = MixedNet()
        fit(model, features, ends, 100, device, soft=soft, batch_size=128)
        calibration_stats = calibrate(model, calibration, device)
        order = torch.randperm(len(ends))
        selection = torch.cat([order[mask[order]][:3] for mask in (ends >= 0, ends == -1, ends == -2)])
        ranges = batch(features, selection, "cpu")
        counts = {}
    else:
        from refinement import build_dataset, train_and_mine

        dataset = build_dataset(training, calibration, files, native, cache=cache)
        model, ranges, calibration_stats = train_and_mine(dataset, native, device, work=work)
        counts = dataset["counts"]
    contract = export(model, ranges, native, probe, work, path)
    return contract, calibration_stats, counts
