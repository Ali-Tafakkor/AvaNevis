"""Only compare isolated speech. No voice features are persisted."""
import numpy as np


def runs(col):
    return np.flatnonzero(np.diff(col, prepend=False, append=False)).reshape(-1, 2)


class Voices:
    def __init__(self, path, threads=4):
        import sherpa_onnx as sh
        self.model = sh.SpeakerEmbeddingExtractor(sh.SpeakerEmbeddingExtractorConfig(
            model=str(path), num_threads=threads, provider="cpu"))

    def encode(self, samples):
        if len(samples) < 12000:
            return None
        stream = self.model.create_stream()
        stream.accept_waveform(16000, samples)
        stream.input_finished()
        if self.model.is_ready(stream):
            vector = np.array(self.model.compute(stream), dtype=np.float32)
            norm = np.linalg.norm(vector)
            if np.isfinite(norm) and norm > 1e-6:
                return vector/norm
        return None

    def profiles(self, samples, activity):
        isolated = activity.sum(1) == 1
        profiles = {}
        for i, track in enumerate(activity.T):
            spans = sorted(runs(isolated & track), key=lambda ab: ab[0]-ab[1])
            remaining = 64000
            parts = []
            for a, b in spans[:4]:
                if b - a < 55:
                    break
                start = (a + 5) * 160
                end = min((b - 5) * 160, start + remaining)
                part = samples[start:end]
                parts.append(part)
                remaining -= len(part)
                if not remaining:
                    break
            if parts:
                vec = self.encode(np.concatenate(parts))
                if vec is not None:
                    profiles[i] = vec
        return profiles
