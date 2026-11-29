"""Speed of Demucs on this Mac: seconds of audio processed per second, per model and device, on 10 s stereo 44.1 kHz chunks."""
import sys, time
import numpy as np
import torch
from demucs.pretrained import get_model
from demucs.apply import apply_model

SR = 44100
CHUNK = 10.0

def audio(seconds):
    t = np.arange(int(seconds * SR)) / SR
    rng = np.random.default_rng(1)
    music = 0.2 * np.sin(2 * np.pi * 220 * t) + 0.1 * np.sin(2 * np.pi * 330 * t)
    voice = 0.3 * np.sin(2 * np.pi * 150 * t * (1 + 0.1 * np.sin(2 * np.pi * 3 * t))) * (np.sin(2 * np.pi * 0.5 * t) > 0)
    x = music + voice + 0.02 * rng.standard_normal(t.shape)
    return torch.tensor(np.stack([x, x * 0.9]), dtype=torch.float32)

def run(name, device, rounds=4):
    model = get_model(name)
    model.eval()
    if hasattr(model, "models"):
        for m in model.models:
            m.to(device)
    model.to(device)
    x = audio(CHUNK)
    times = []
    for i in range(rounds):
        t0 = time.perf_counter()
        with torch.no_grad():
            out = apply_model(model, x[None], device=device, shifts=0, split=True, overlap=0.1, progress=False)
        if device == "mps":
            torch.mps.synchronize()
        times.append(time.perf_counter() - t0)
    warm = times[1:]
    best = min(warm)
    avg = sum(warm) / len(warm)
    print(f"{name:12s} {device:4s} first={times[0]:.2f}s avg={avg:.2f}s per {CHUNK:.0f}s chunk -> {CHUNK/avg:.1f}x real time (sources={model.sources})", flush=True)

if __name__ == "__main__":
    for name, device in [(n, d) for n in sys.argv[1].split(",") for d in sys.argv[2].split(",")]:
        try:
            run(name, device)
        except Exception as e:
            print(f"{name} {device} failed: {e}", flush=True)
