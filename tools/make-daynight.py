#!/usr/bin/env python3
"""Give each daytime wallpaper golden-hour, blue-hour and moonlit-night looks of the same place.

The launcher shows a place's look to match the sun over your home (config.xml's weather location),
crossfading from day to golden to blue hour to night, Apple dynamic-wallpaper style. Real photos of
one spot at every hour are rare, so the other looks are made from the daytime one, the way film
crews shoot "day for night": dimmer, cooler, a darker sky with stars in it.

    tools/venv/Scripts/python -I tools/make-daynight.py        (Windows; bin/python on macOS)

Needs numpy and Pillow in the tools venv:  uv pip install --python tools/venv/... numpy pillow
For every launcher/assets/wallpapers/day-NN.jpg it writes day-NN-golden.jpg, -blue.jpg, -night.jpg
next to it (existing ones are redone). Add a photo as day-NN.jpg (1920x1080) and run this again.
"""
import glob
import os
import re

import numpy as np
from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
WALLPAPERS = os.path.join(HERE, "..", "launcher", "assets", "wallpapers")


def lum(a):
    return a[..., 0] * 0.299 + a[..., 1] * 0.587 + a[..., 2] * 0.114


def smooth(x, lo, hi):
    t = np.clip((x - lo) / (hi - lo), 0, 1)
    return t * t * (3 - 2 * t)


def desat(a, amount):
    return a * (1 - amount) + lum(a)[..., None] * amount


def sky_likeness(a):
    """Soft 0..1 map of how sky-like each pixel is: bright, blue or white, near the top.
    Deliberately never a hard cut-out, so a misjudged mountain just tints a little instead of breaking."""
    H = a.shape[0]
    L = lum(a)
    sat = a.max(-1) - a.min(-1)
    blue = smooth(a[..., 2] - a[..., 0], 0.02, 0.18) * smooth(L, 0.35, 0.65)
    white = smooth(L, 0.62, 0.85) * (1 - smooth(sat, 0.12, 0.3))
    top = np.clip(1 - np.arange(H) / (0.6 * H), 0, 1)[:, None] ** 0.8
    p = np.maximum(blue, white) * top
    p = np.asarray(Image.fromarray((p * 255).astype(np.uint8)).filter(ImageFilter.GaussianBlur(18)), dtype=np.float32) / 255
    rows = np.where(p.mean(1) > 0.15)[0]
    horizon = rows.max() / H if len(rows) else 0.45
    return p[..., None], horizon


def gradient(shape, top, bottom, horizon):
    H, W, _ = shape
    t = np.clip(np.arange(H) / max(1, horizon * H), 0, 1)[:, None, None]
    return np.array(top)[None, None, :] * (1 - t) + np.array(bottom)[None, None, :] * t + np.zeros(shape)


def golden(a, sky, horizon):
    land = np.clip(a * np.array([1.10, 0.94, 0.74]) * 0.93, 0, 1)
    land = land * 0.9 + 0.1 * land.mean()
    glow = gradient(a.shape, (0.55, 0.47, 0.62), (1.0, 0.66, 0.38), horizon) * (0.55 + 0.65 * lum(a)[..., None])
    return land * (1 - sky * 0.55) + np.clip(glow, 0, 1) * sky * 0.55


def blue_hour(a, sky, horizon):
    land = desat(a, 0.35) * 0.55 * np.array([0.74, 0.80, 1.0])
    clouds = np.clip((lum(a) - 0.55) * 1.6, 0, 1)[..., None]
    glow = gradient(a.shape, (0.07, 0.09, 0.24), (0.52, 0.40, 0.60), horizon) * (0.85 + 0.3 * clouds)
    return land * (1 - sky * 0.7) + np.clip(glow, 0, 1) * sky * 0.7


def night(a, sky, horizon, seed):
    H, W, _ = a.shape
    land = np.power(np.clip(desat(a, 0.55) * 0.34 * np.array([0.60, 0.74, 1.0]), 0, 1), 1.08)
    clouds = np.clip((lum(a) - 0.6) * 2.0, 0, 1)[..., None]
    dark = gradient(a.shape, (0.015, 0.025, 0.07), (0.08, 0.11, 0.21), horizon) + clouds * np.array([0.05, 0.06, 0.08])
    # Stars: only where it's clear sky, fading out toward the horizon.
    rng = np.random.default_rng(seed)
    n = H * W // 1100
    ys, xs = rng.integers(0, H, n), rng.integers(0, W, n)
    stars = np.zeros((H, W))
    stars[ys, xs] = rng.exponential(0.32, n).clip(0, 1)
    bright = rng.random(n) < 0.05
    for dy, dx in ((0, 1), (1, 0), (1, 1)):
        stars[np.clip(ys[bright] + dy, 0, H - 1), np.clip(xs[bright] + dx, 0, W - 1)] = stars[ys[bright], xs[bright]] * 0.8
    fade = np.clip(1 - np.arange(H) / max(1, horizon * H) * 0.9, 0, 1)[:, None, None]
    stars = stars[..., None] * (1 - clouds) * np.clip((sky - 0.35) * 2.5, 0, 1) * fade
    dark = dark + stars * np.array([0.9, 0.93, 1.0])
    return land * (1 - sky * 0.85) + np.clip(dark, 0, 1) * sky * 0.85


def save(a, path):
    Image.fromarray((np.clip(a, 0, 1) * 255).astype(np.uint8)).save(path, quality=85, optimize=True)


def main():
    places = sorted(p for p in glob.glob(os.path.join(WALLPAPERS, "day-*.jpg"))
                    if re.fullmatch(r"day-[^-]+\.jpg", os.path.basename(p)))
    for i, path in enumerate(places):
        a = np.asarray(Image.open(path).convert("RGB"), dtype=np.float32) / 255
        sky, horizon = sky_likeness(a)
        base = path[:-4]
        save(golden(a, sky, horizon), base + "-golden.jpg")
        save(blue_hour(a, sky, horizon), base + "-blue.jpg")
        save(night(a, sky, horizon, seed=i + 1), base + "-night.jpg")
        print("made looks for", os.path.basename(path))


if __name__ == "__main__":
    main()
