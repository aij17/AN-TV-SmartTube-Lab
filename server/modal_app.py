"""Remove-music server on Modal: POST compressed audio, get back the voice track (Demucs "vocals" stem) as Ogg/Opus.

POST /  headers: X-Key: <LAB_KEY>
  default:          body is any audio ffmpeg reads; returns audio/ogg (Opus 96 kbps) of the same length.
  ?fmt=adpcm&rate=R: body is mono IMA ADPCM (Python audioop layout) at R Hz; returns the voice in the same
                    format, same sample count. &out=opus returns it as 48 kHz mono Ogg Opus (48 kbps) instead.
  query model=htdemucs (default) | htdemucs_ft
        post=df (default for fmt=adpcm) | none: after Demucs keeps the "vocals" stem, DeepFilterNet3 keeps only speech,
        which removes what Demucs lets through as voice (flutes, whistles, pads).
"""
import audioop
import os
import subprocess
import tempfile
import time

import modal

MODELS = ("htdemucs", "htdemucs_ft")
VERSION = "2026-12-02.df1"


def df_shim():
    """DeepFilterNet 0.5.6 imports torchaudio.backend.common.AudioMetaData, which newer torchaudio moved. Provide it."""
    import sys
    import types
    try:
        import torchaudio.backend.common  # noqa: F401
    except Exception:
        import torchaudio
        common = types.ModuleType("torchaudio.backend.common")
        common.AudioMetaData = getattr(torchaudio, "AudioMetaData", object)
        backend = sys.modules.get("torchaudio.backend") or types.ModuleType("torchaudio.backend")
        backend.common = common
        sys.modules["torchaudio.backend"] = backend
        sys.modules["torchaudio.backend.common"] = common


def bake_df():
    df_shim()
    from df.enhance import init_df
    init_df()

image = (
    modal.Image.debian_slim(python_version="3.11")
    .apt_install("ffmpeg", "git")
    .pip_install("torch==2.3.1", "torchaudio==2.3.1", "numpy<2", "fastapi[standard]")
    .pip_install("demucs==4.0.1")
    .pip_install("deepfilternet==0.5.6")
    # Bake the weights into the image so a cold start does not download them.
    .run_commands("python -c \"from demucs.pretrained import get_model; [get_model(m) for m in ('htdemucs','htdemucs_ft')]\"")
    .run_function(bake_df)
)

app = modal.App("antv-remove-music", image=image)

with image.imports():
    from fastapi import Request, Response


@app.cls(gpu="L4", scaledown_window=300, timeout=300, secrets=[modal.Secret.from_name("antv-lab-key")])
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
        df_shim()  # torchaudio 2.x moved a class DeepFilterNet 0.5.6 imports
        from df.enhance import enhance, init_df
        self.df_model, self.df_state, _ = init_df()
        self.df_enhance = enhance

    def speech_only(self, voice48):
        """DeepFilterNet3 on a 48 kHz mono tensor: keeps speech, removes the rest (no attenuation limit)."""
        with self.torch.no_grad():
            return self.df_enhance(self.df_model, self.df_state, voice48[None].float().cpu(), pad=True)[0]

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

    def separate_adpcm(self, raw: bytes, rate: int, model: str, out: str = "adpcm", post: bool = True) -> tuple[bytes, dict]:
        import numpy as np
        import torchaudio.functional as AF
        from demucs.apply import apply_model
        torch = self.torch
        m = self.models[model]
        t0 = time.perf_counter()
        pcm = audioop.adpcm2lin(raw, 2, None)[0]
        n = len(pcm) // 2
        x = torch.from_numpy(np.frombuffer(pcm, dtype=np.int16).astype(np.float32) / 32768).to("cuda")
        x = AF.resample(x, rate, m.samplerate)
        x = torch.stack([x, x])
        t1 = time.perf_counter()
        ref = x.mean(0)
        mean, std = ref.mean(), ref.std() + 1e-8
        out_fmt = out
        with torch.no_grad():
            out = apply_model(m, ((x - mean) / std)[None], shifts=0, split=True, overlap=0.1, progress=False)[0]
        voice = (out[m.sources.index("vocals")] * std + mean).mean(0)
        t_sep = time.perf_counter()
        voice48 = AF.resample(voice, m.samplerate, 48000)
        if post:
            voice48 = self.speech_only(voice48.clamp(-1, 1)).to(voice48.device)
        t_post = time.perf_counter()
        if out_fmt == "opus":
            # 48 kHz mono Opus, 48 kbps: cleaner than ADPCM at half the size. The decoder drops the pre-skip, so
            # sample 0 still lines up with the window's first sample.
            v48 = voice48.clamp(-1, 1).cpu().numpy().astype(np.float32)
            t2 = time.perf_counter()
            enc = subprocess.run(
                ["ffmpeg", "-v", "error", "-f", "f32le", "-ac", "1", "-ar", "48000", "-i", "-",
                 "-c:a", "libopus", "-b:a", "48k", "-application", "audio", "-frame_duration", "20", "-f", "ogg", "-"],
                input=v48.tobytes(), check=True, capture_output=True).stdout
            t3 = time.perf_counter()
            return enc, {"seconds": round(n / rate, 2), "decode": round(t1 - t0, 2), "separate": round(t_sep - t1, 2),
                         "speech": round(t_post - t_sep, 2), "encode": round(t3 - t2, 2)}
        voice = AF.resample(voice48, 48000, rate)
        voice = torch.nn.functional.pad(voice, (0, max(0, n - voice.shape[0])))[:n]
        t2 = time.perf_counter()
        ints = (voice.clamp(-1, 32767 / 32768) * 32768).round().to(torch.int16).cpu().numpy()
        if len(ints) % 2:
            ints = np.append(ints, np.int16(0))
        enc = audioop.lin2adpcm(ints.tobytes(), 2, None)[0]
        t3 = time.perf_counter()
        return enc, {"seconds": round(n / rate, 2), "decode": round(t1 - t0, 2), "separate": round(t2 - t1, 2), "encode": round(t3 - t2, 2)}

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
        if request.query_params.get("fmt") == "adpcm":
            try:
                rate = int(request.query_params.get("rate", "24000"))
            except ValueError:
                return Response(status_code=400, content="bad rate")
            if not 8000 <= rate <= 48000:
                return Response(status_code=400, content="bad rate")
            out = "opus" if request.query_params.get("out") == "opus" else "adpcm"
            post = request.query_params.get("post", "df") != "none"
            audio, timing = self.separate_adpcm(raw, rate, model, out, post)
            return Response(content=audio, media_type="audio/ogg" if out == "opus" else "application/octet-stream",
                            headers={"X-Timing": ",".join(f"{k}={v}" for k, v in timing.items()), "X-Server": VERSION})
        try:
            audio, timing = self.separate(raw, model)
        except subprocess.CalledProcessError as e:
            return Response(status_code=415, content=e.stderr[-500:])
        return Response(content=audio, media_type="audio/ogg",
                        headers={"X-Timing": ",".join(f"{k}={v}" for k, v in timing.items()), "X-Server": VERSION})
