#!/usr/bin/env python3
"""Synthesize AR Battle Phase 1 sound effects (no external assets).

Writes 16-bit PCM mono WAVs at 22050 Hz into app/src/main/res/raw/.
Deterministic (fixed seed) so re-running produces identical files.
Usage: python3 tools/gen_sounds.py
"""
import math
import os
import random
import struct
import wave

SR = 22050
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res", "raw")
rng = random.Random(1337)


def write_wav(name, samples):
    os.makedirs(OUT, exist_ok=True)
    path = os.path.normpath(os.path.join(OUT, name))
    frames = b"".join(
        struct.pack("<h", int(max(-1.0, min(1.0, s)) * 32767)) for s in samples
    )
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(frames)
    print(f"{name}: {len(samples)/SR:.2f}s {os.path.getsize(path)} bytes")


def blank(seconds):
    return [0.0] * int(seconds * SR)


def add_noise(buf, start, dur, amp, decay, lp=0.0):
    """Noise burst with exponential decay; lp>0 one-pole lowpasses (0..1)."""
    i0 = int(start * SR)
    n = int(dur * SR)
    state = 0.0
    for i in range(n):
        if i0 + i >= len(buf):
            break
        t = i / SR
        white = rng.uniform(-1.0, 1.0)
        state = white if lp == 0.0 else state + (1.0 - lp) * (white - state)
        buf[i0 + i] += amp * state * math.exp(-t / decay)


def add_tone(buf, start, dur, f0, f1, amp, decay):
    """Sine sweep f0->f1 Hz with exponential decay."""
    i0 = int(start * SR)
    n = int(dur * SR)
    phase = 0.0
    for i in range(n):
        if i0 + i >= len(buf):
            break
        t = i / SR
        freq = f0 + (f1 - f0) * (i / max(1, n))
        phase += 2.0 * math.pi * freq / SR
        buf[i0 + i] += amp * math.sin(phase) * math.exp(-t / decay)


def soft_clip(buf, drive=1.6):
    return [math.tanh(s * drive) / math.tanh(drive) for s in buf]


def gunshot():
    buf = blank(0.38)
    add_noise(buf, 0.0, 0.30, 1.0, 0.045)            # crack
    add_noise(buf, 0.0, 0.36, 0.55, 0.11, lp=0.72)   # body / tail
    add_tone(buf, 0.0, 0.30, 110.0, 42.0, 0.85, 0.07)  # low thump
    add_tone(buf, 0.0, 0.03, 2600.0, 900.0, 0.35, 0.008)  # transient ping
    return soft_clip(buf, 1.9)


def reload():
    """Two-stage reload matching the 1600 ms server reload time."""
    buf = blank(1.6)
    # Stage 1: magazine out (~0.05s)
    add_noise(buf, 0.05, 0.07, 0.7, 0.018)
    add_tone(buf, 0.05, 0.09, 1750.0, 1200.0, 0.28, 0.03)
    add_noise(buf, 0.22, 0.10, 0.35, 0.04, lp=0.5)   # mag sliding out
    # Stage 2: magazine in (~0.60s)
    add_noise(buf, 0.60, 0.08, 0.8, 0.02)
    add_tone(buf, 0.60, 0.16, 180.0, 90.0, 0.55, 0.05)
    add_tone(buf, 0.68, 0.07, 2100.0, 1500.0, 0.22, 0.025)
    # Stage 3: slide rack (~1.10s) + settle click
    add_noise(buf, 1.10, 0.16, 0.5, 0.07, lp=0.35)
    add_noise(buf, 1.28, 0.06, 0.85, 0.016)
    add_tone(buf, 1.28, 0.08, 1500.0, 1000.0, 0.25, 0.028)
    return soft_clip(buf, 1.5)


def gunshot_smg():
    # Lighter, shorter crack for the 150 ms SMG cadence.
    buf = blank(0.20)
    add_noise(buf, 0.0, 0.16, 0.85, 0.028)
    add_noise(buf, 0.0, 0.18, 0.4, 0.06, lp=0.6)
    add_tone(buf, 0.0, 0.14, 160.0, 70.0, 0.6, 0.04)
    add_tone(buf, 0.0, 0.025, 3200.0, 1400.0, 0.3, 0.006)
    return soft_clip(buf, 1.7)


def gunshot_sniper():
    # Heavy boom with a long tail for the 1500 ms sniper cadence.
    buf = blank(0.85)
    add_noise(buf, 0.0, 0.55, 1.0, 0.09)
    add_noise(buf, 0.0, 0.82, 0.65, 0.28, lp=0.8)
    add_tone(buf, 0.0, 0.70, 85.0, 32.0, 1.0, 0.16)
    add_tone(buf, 0.0, 0.05, 1800.0, 500.0, 0.35, 0.012)
    return soft_clip(buf, 2.1)


def hitmarker():
    buf = blank(0.09)
    add_tone(buf, 0.0, 0.09, 2450.0, 2100.0, 0.55, 0.022)
    add_noise(buf, 0.0, 0.02, 0.25, 0.006)
    return buf


def empty_click():
    buf = blank(0.10)
    add_noise(buf, 0.0, 0.035, 0.8, 0.009)
    add_tone(buf, 0.0, 0.07, 1250.0, 800.0, 0.4, 0.02)
    add_noise(buf, 0.045, 0.03, 0.35, 0.008)  # trigger reset
    return soft_clip(buf, 1.4)


def damage_thud():
    buf = blank(0.32)
    add_tone(buf, 0.0, 0.32, 82.0, 44.0, 0.95, 0.085)
    add_noise(buf, 0.0, 0.22, 0.6, 0.06, lp=0.88)
    return soft_clip(buf, 1.6)


if __name__ == "__main__":
    write_wav("gunshot.wav", gunshot())
    write_wav("gunshot_smg.wav", gunshot_smg())
    write_wav("gunshot_sniper.wav", gunshot_sniper())
    write_wav("reload.wav", reload())
    write_wav("hitmarker.wav", hitmarker())
    write_wav("empty_click.wav", empty_click())
    write_wav("damage_thud.wav", damage_thud())
