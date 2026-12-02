"""DeepFilterNet 0.5.6 imports torchaudio.backend.common.AudioMetaData, which newer torchaudio moved. Provide it."""
import sys
import types

try:
    import torchaudio.backend.common  # noqa: F401
except Exception:  # torchaudio without the old backend package
    import torchaudio

    common = types.ModuleType("torchaudio.backend.common")
    common.AudioMetaData = getattr(torchaudio, "AudioMetaData", object)
    backend = sys.modules.get("torchaudio.backend") or types.ModuleType("torchaudio.backend")
    backend.common = common
    sys.modules["torchaudio.backend"] = backend
    sys.modules["torchaudio.backend.common"] = common
