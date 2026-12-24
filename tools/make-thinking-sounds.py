#!/usr/bin/env python3
"""Renders the built in thinking sounds into app/src/main/res/raw. Needs numpy and ffmpeg.

All sounds are synthesized here so there are no samples and no licenses to track.
"""
import os
import subprocess
import sys

import numpy as np

RATE = 44100
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res", "raw")
rng = np.random.default_rng(7)


def note(n):
    return 440.0 * 2 ** ((n - 69) / 12)


def t(seconds):
    return np.arange(int(RATE * seconds)) / RATE


def put(buf, at, snd, gain=1.0):
    # wraps around the end so tails run into the start of the next loop
    i = (int(at * RATE) + np.arange(len(snd))) % len(buf)
    np.add.at(buf, i, snd * gain)


def fade(snd, attack=0.004, release=0.01):
    a, r = int(RATE * attack), int(RATE * release)
    snd = snd.copy()
    snd[:a] *= np.linspace(0, 1, a)
    snd[-r:] *= np.linspace(1, 0, r)
    return snd


def noise(seconds, low, high):
    n = int(RATE * seconds)
    spec = np.fft.rfft(rng.standard_normal(n))
    f = np.fft.rfftfreq(n, 1 / RATE)
    spec *= np.exp(-((np.log(np.maximum(f, 1)) - np.log((low * high) ** 0.5)) / np.log(high / low)) ** 2 * 4)
    out = np.fft.irfft(spec, n)
    return out / np.abs(out).max()


def echo(buf, delay, amount, repeats=3):
    out = buf.copy()
    for k in range(1, repeats + 1):
        out += np.roll(buf, int(RATE * delay * k)) * amount ** k
    return out


def bubbles():
    buf = np.zeros(int(RATE * 4))
    for at in np.arange(0, 4, 0.17):
        if rng.random() < 0.25:
            continue
        length = rng.uniform(0.05, 0.12)
        x = t(length)
        start = rng.uniform(350, 900)
        phase = 2 * np.pi * np.cumsum(start * (1 + 1.1 * x / length)) / RATE
        put(buf, at + rng.uniform(0, 0.06), fade(np.sin(phase) * np.exp(-14 * x)), rng.uniform(0.35, 1))
    return echo(buf, 0.11, 0.25)


def marimba():
    buf = np.zeros(int(RATE * 4.8))
    for i, n in enumerate([60, 67, 72, 76, 74, 67, 69, 64, 60, 67, 74, 79, 76, 72, 69, 67]):
        x, f = t(0.9), note(n)
        snd = np.sin(2 * np.pi * f * x) * np.exp(-6 * x) + 0.25 * np.sin(2 * np.pi * f * 3.93 * x) * np.exp(-22 * x)
        put(buf, i * 0.3, fade(snd, 0.002), 0.9 if i % 4 == 0 else 0.6)
    return echo(buf, 0.45, 0.22)


def arcade():
    buf = np.zeros(int(RATE * 3.84))
    chords = [[57, 60, 64, 69], [53, 57, 60, 65], [55, 59, 62, 67], [52, 55, 59, 64]]
    for i in range(32):
        n = chords[i // 8][[0, 1, 2, 3, 2, 1, 2, 3][i % 8]] + 12
        x, f = t(0.11), note(n)
        # few harmonics of a pulse wave so it does not alias
        snd = sum(np.sin(np.pi * h * 0.25) / h * np.sin(2 * np.pi * f * h * x) for h in range(1, 12))
        put(buf, i * 0.12, fade(snd * np.exp(-9 * x)), 0.7)
    for i in range(4):
        x, f = t(0.8), note(chords[i][0] - 12)
        tri = sum((-1) ** k / (2 * k + 1) ** 2 * np.sin(2 * np.pi * f * (2 * k + 1) * x) for k in range(5))
        put(buf, i * 0.96, fade(tri * np.exp(-2.5 * x), 0.004, 0.05), 0.7)
    return buf


def quest():
    buf = np.zeros(int(RATE * 6))
    for i, n in enumerate([62, 69, 74, 78, 81, 78, 74, 69, 59, 66, 71, 74, 78, 74, 71, 66]):
        x, f = t(2.2), note(n)
        snd = sum(a * np.sin(2 * np.pi * f * h * x) * np.exp(-d * x)
                  for h, a, d in [(1, 1, 2.6), (2, 0.35, 4), (3, 0.18, 6), (5.4, 0.08, 14)])
        put(buf, i * 0.375, fade(snd, 0.003, 0.05), 0.6)
    return echo(buf, 0.28, 0.3)


def sonar():
    buf = np.zeros(int(RATE * 3))
    x = t(1.8)
    put(buf, 0, fade(np.sin(2 * np.pi * (880 * x - 12 * x ** 2)) * np.exp(-3.2 * x), 0.01, 0.1))
    return echo(buf, 0.6, 0.3)


def typing():
    buf = np.zeros(int(RATE * 4.5))
    at = 0.05
    while at < 4.2:
        x = t(0.05)
        click = noise(0.05, 1500, 5000) * np.exp(-130 * x)
        thock = np.sin(2 * np.pi * rng.uniform(170, 240) * x) * np.exp(-75 * x)
        put(buf, at, fade(click + 0.8 * thock, 0.001), rng.uniform(0.5, 1))
        put(buf, at + rng.uniform(0.05, 0.08), fade(click, 0.001), 0.2)
        at += rng.uniform(0.08, 0.17) if rng.random() < 0.85 else rng.uniform(0.3, 0.5)
    return buf


def computer():
    buf = np.zeros(int(RATE * 3.6))
    at = 0.0
    while at < 3.5:
        length = rng.choice([0.05, 0.05, 0.09, 0.14])
        x, f = t(length), note(rng.choice([72, 74, 77, 79, 84, 86, 89]))
        put(buf, at, fade(np.sin(2 * np.pi * f * x) + 0.2 * np.sin(4 * np.pi * f * x), 0.004, 0.012), 0.6)
        at += length + rng.choice([0.03, 0.03, 0.08, 0.2])
    return echo(buf, 0.19, 0.2, 2)


def clock():
    buf = np.zeros(int(RATE * 4))
    for i in range(8):
        x, f = t(0.09), (2100 if i % 2 == 0 else 1600)
        snd = noise(0.09, 1200, 4500) * np.exp(-150 * x) + 0.6 * np.sin(2 * np.pi * f * x) * np.exp(-60 * x)
        put(buf, i * 0.5, fade(snd, 0.001), 1 if i % 2 == 0 else 0.8)
    return buf


SOUNDS = [bubbles, marimba, arcade, quest, sonar, typing, computer, clock]


def main():
    os.makedirs(OUT, exist_ok=True)
    for make in SOUNDS:
        buf = make()
        # equal loudness with the peak kept below clipping
        buf = buf / np.sqrt(np.mean(buf ** 2)) * 0.09
        buf = np.tanh(buf / max(1.0, np.abs(buf).max() / 0.8))
        pcm = (buf * 32767).astype("<i2").tobytes()
        path = os.path.join(OUT, f"thinking_{make.__name__}.ogg")
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "s16le", "-ar", str(RATE), "-ac", "1", "-i", "-",
                        "-map_metadata", "-1", "-fflags", "+bitexact", "-flags:a", "+bitexact",
                        "-c:a", "libvorbis", "-q:a", "3", path], input=pcm, check=True)
        print(f"{os.path.basename(path)}  {len(buf) / RATE:.1f} s  {os.path.getsize(path) // 1024} KB  "
              f"peak {np.abs(buf).max():.2f}")


if __name__ == "__main__":
    sys.exit(main())
