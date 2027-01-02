"""One set of filters for parallel training and 30 ms streaming inference."""

import torch
from torch import nn
from torch.nn import functional as F

STATES = ((40, 2), (24, 4), (32, 10), (32, 14), (32, 22), (32, 16))
SCALE = 26.0 / 255


def zeros(dtype=torch.float32):
    return tuple(torch.full((1, c, t, 1), -128 if dtype == torch.int8 else 0, dtype=dtype) for c, t in STATES)


class Mix(nn.Module):
    def __init__(self, channels, kernels):
        super().__init__()
        width = channels // len(kernels)
        self.depth = nn.ModuleList(
            nn.Conv2d(width, width, (k, 1), groups=width, bias=channels == 32) for k in kernels
        )
        self.project = nn.Sequential(nn.Conv2d(channels, 32, 1, bias=False), nn.BatchNorm2d(32), nn.ReLU())
        self.skip = max(kernels) - kernels[0]

    def forward(self, x):
        if len(self.depth) == 1:
            y = self.depth[0](x)
        else:
            a = self.depth[0](x[:, :16, self.skip :, :])
            b = self.depth[1](x[:, 16:, :, :])
            y = torch.cat((a, b), 1)
        return self.project(y)


class MixedNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.layers = nn.ModuleList(
            [
                nn.Sequential(nn.Conv2d(40, 24, (5, 1), (3, 1)), nn.ReLU()),
                Mix(24, (5,)),
                Mix(32, (7, 11)),
                Mix(32, (9, 15)),
                Mix(32, (23,)),
            ]
        )
        self.head = nn.Linear(544, 1)

    def logits(self, x):
        for layer, (_, history) in zip(self.layers, STATES):
            x = layer(F.pad(x, (0, 0, history, 0)))
        windows = F.pad(x.squeeze(-1), (16, 0)).unfold(2, 17, 1)
        return self.head(windows.transpose(1, 2).flatten(2)).squeeze(-1)

    def forward(self, x, *states):
        updated = []
        for i, state in enumerate(states):
            x = torch.cat((state, x), 2)
            updated.append(x[:, :, -STATES[i][1] :, :])
            if i < len(self.layers):
                x = self.layers[i](x)
        return (self.head(x.flatten(1)).sigmoid(), *updated)

    def fold(self):
        self.eval()
        for block in self.layers[1:]:
            conv, norm, relu = block.project
            block.project = nn.Sequential(nn.utils.fuse_conv_bn_eval(conv, norm), relu)
