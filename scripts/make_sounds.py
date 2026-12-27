"""Makes the interface sounds in app/src/main/res/raw. Needs numpy. Every sound is synthesised here."""
import os, wave
import numpy as np

RATE = 48000
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'app', 'src', 'main', 'res', 'raw')
# How a small glass rings: the overtones are not whole multiples, and the high ones die first.
GLASS = [(1.0, 1.0, 1.0), (2.32, 0.42, 0.55), (4.25, 0.20, 0.30), (6.63, 0.09, 0.18)]


def ring(freq, length, decay, bend=0.0):
    t = np.arange(int(length * RATE)) / RATE
    out = np.zeros_like(t)
    for ratio, level, life in GLASS:
        f = freq * ratio
        if f > 15000: continue
        phase = 2 * np.pi * f * (t + bend * 0.02 * (1 - np.exp(-t / 0.02)))
        out += level * np.sin(phase) * np.exp(-t / (decay * life))
    return out * np.minimum(1, t / 0.0015)      # a soft start, so there is no click


def tap(level, seed):
    """The fingertip: a very short, soft breath of noise."""
    n = int(0.012 * RATE)
    noise = np.convolve(np.random.default_rng(seed).standard_normal(n), np.ones(9) / 9, 'same')
    return level * noise * np.exp(-np.arange(n) / (0.0025 * RATE)) * np.minimum(1, np.arange(n) / 24)


def mix(*parts):
    n = max(int(at * RATE) + len(s) for at, s in parts)
    out = np.zeros(n)
    for at, s in parts:
        i = int(at * RATE)
        out[i:i + len(s)] += s
    return out


def save(name, s, peak):
    s = s * (peak / np.abs(s).max())
    fade = int(0.01 * RATE)
    s[-fade:] *= np.linspace(1, 0, fade)
    with wave.open(os.path.join(OUT, f'ui_{name}.wav'), 'wb') as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE)
        w.writeframes((s * 32767).astype('<i2').tobytes())


# Notes of one pentatonic scale, so sounds that overlap still agree.
E6, G6, B6, D7, E7 = 1318.5, 1568.0, 1975.5, 2349.3, 2637.0
save('move', mix((0, ring(E7, 0.07, 0.014)), (0, tap(0.25, 1))), 0.16)
save('tap', mix((0, ring(B6, 0.16, 0.035)), (0, tap(0.5, 2))), 0.34)
save('tab', mix((0, ring(G6, 0.18, 0.035)), (0.035, 0.8 * ring(D7, 0.2, 0.04))), 0.28)
save('open', mix((0, 0.8 * ring(E6, 0.35, 0.07, 0.5)), (0.055, ring(B6, 0.4, 0.09))), 0.32)
save('back', mix((0, 0.8 * ring(B6, 0.25, 0.05)), (0.055, ring(E6, 0.35, 0.07, -0.5))), 0.30)
save('launch', mix((0, 0.7 * ring(E6, 0.6, 0.12)), (0.07, 0.8 * ring(G6, 0.6, 0.13)),
                   (0.14, 0.9 * ring(B6, 0.7, 0.16)), (0.21, ring(E7, 0.9, 0.22))), 0.42)
