"""Remove-music server on Modal: POST compressed audio, get back the voice track (Demucs "vocals" stem) as Ogg/Opus.

POST /  headers: X-Key: <LAB_KEY>   body: any audio ffmpeg reads (webm/opus, m4a/aac, mp3, wav)
        query:   model=htdemucs (default) | htdemucs_ft
returns audio/ogg (Opus 96 kbps, 48 kHz stereo) of the same length as the input.
"""
import os
import subprocess
import tempfile
import time

import modal

MODELS = ("htdemucs", "htdemucs_ft")

image = (
    modal.Image.debian_slim(python_version="3.11")
    .apt_install("ffmpeg")
    .pip_install("torch==2.3.1", "torchaudio==2.3.1", "numpy<2", "fastapi[standard]")
    .pip_install("demucs==4.0.1")
    # Bake the weights into the image so a cold start does not download them.
    .run_commands("python -c \"from demucs.pretrained import get_model; [get_model(m) for m in ('htdemucs','htdemucs_ft')]\"")
)

app = modal.App("antv-remove-music", image=image)

with image.imports():
    from fastapi import Request, Response


@app.cls(gpu="T4", scaledown_window=120, timeout=300, secrets=[modal.Secret.from_name("antv-lab-key")])
@modal.concurrent(max_inputs=4)
class Separator:
    @modal.enter()
    def load(self):
        import torch
        from demucs.pretrained import get_model
        self.torch = torch
        self.models = {}
        for name in MODELS:
            m = get_model(name)
            m.eval()
            m.to("cuda")
            self.models[name] = m

    def separate(self, raw: bytes, model: str) -> tuple[bytes, dict]:
        import numpy as np
        from demucs.apply import apply_model
        torch = self.torch
        m = self.models[model]
        sr = m.samplerate
        t0 = time.perf_counter()
        with tempfile.TemporaryDirectory() as d:
            src = os.path.join(d, "in")
            with open(src, "wb") as f:
                f.write(raw)
            pcm = subprocess.run(
                ["ffmpeg", "-v", "error", "-i", src, "-f", "f32le", "-ac", "2", "-ar", str(sr), "-"],
                check=True, capture_output=True).stdout
            x = torch.from_numpy(np.frombuffer(pcm, dtype=np.float32).copy()).view(-1, 2).T
            seconds = x.shape[1] / sr
            t1 = time.perf_counter()
            ref = x.mean(0)
            mean, std = ref.mean(), ref.std() + 1e-8
            with torch.no_grad():
                out = apply_model(m, ((x - mean) / std)[None].to("cuda"), shifts=0, split=True, overlap=0.1, progress=False)[0]
            voice = (out[m.sources.index("vocals")] * std + mean).clamp(-1, 1).cpu().numpy()
            t2 = time.perf_counter()
            enc = subprocess.run(
                ["ffmpeg", "-v", "error", "-f", "f32le", "-ac", "2", "-ar", str(sr), "-i", "-",
                 "-c:a", "libopus", "-b:a", "96k", "-ar", "48000", "-f", "ogg", "-"],
                input=voice.T.astype(np.float32).tobytes(), check=True, capture_output=True).stdout
        t3 = time.perf_counter()
        return enc, {"seconds": round(seconds, 2), "decode": round(t1 - t0, 2), "separate": round(t2 - t1, 2), "encode": round(t3 - t2, 2)}

    @modal.fastapi_endpoint(method="POST")
    async def remove_music(self, request: Request):
        if request.headers.get("x-key") != os.environ["LAB_KEY"]:
            return Response(status_code=403)
        model = request.query_params.get("model", "htdemucs")
        if model not in MODELS:
            return Response(status_code=400, content="unknown model")
        raw = await request.body()
        if not raw or len(raw) > 30 * 1024 * 1024:
            return Response(status_code=413)
        try:
            audio, timing = self.separate(raw, model)
        except subprocess.CalledProcessError as e:
            return Response(status_code=415, content=e.stderr[-500:])
        return Response(content=audio, media_type="audio/ogg",
                        headers={"X-Timing": ",".join(f"{k}={v}" for k, v in timing.items())})
