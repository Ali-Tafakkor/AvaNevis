"""Offline NumPy test driver based on the published Hugging Face Nemotron3Diarization configuration."""
import numpy as np
import onnxruntime as rt


def mel_bank():
    # Slaney scale and area normalization, 128 filters spanning 0-8000 Hz.
    step = np.log(6.4)/27
    mel = np.linspace(0, 15+np.log(8)/step, 130)
    edges = np.where(mel < 15, mel*200/3, 1000*np.exp((mel-15)*step))
    freq = np.linspace(0, 8000, 257)[:,None]
    ramps = (freq-edges[:-1])/np.diff(edges)
    filters = np.maximum(0, np.minimum(ramps[:,:-1], 1-ramps[:,1:]))
    return (filters*2/(edges[2:]-edges[:-2])).astype('float32')


def features(audio, filters):
    pre = audio.copy()
    pre[1:] -= 0.97*audio[:-1]
    padded = np.pad(pre, 256)
    frames = np.lib.stride_tricks.sliding_window_view(padded, 512)[::160]
    window = np.pad(np.hanning(400).astype('float32'), 56)
    power = np.abs(np.fft.rfft(frames*window))**2
    mel = np.einsum('tf,fm->tm',power.astype('float32'), filters)
    result = np.log(mel + 2.0**-24)
    return result[:len(audio)//160]


def compress(x, p, silence):
    # Retain clean, high-confidence speech per speaker in arrival order.
    others = np.log(np.maximum(1-p, .25))
    scores = np.log(np.maximum(p, .25)) - others + others.sum(1,keepdims=True) + np.log(2)
    scores[p<=.5] = -np.inf
    scores[(scores<=0) & ((scores>0).sum(0)>=16)] = -np.inf
    scores[264:] += .05
    for k, weight in [(24,2), (48,1)]:
        rows = np.argpartition(-scores, k-1, axis=0)[:k]
        scores[rows,np.arange(8)] += weight*np.log(2)
    ranking = np.pad(scores,((0,1),(0,0)),constant_values=np.inf).T.ravel()
    chosen = np.sort(np.argpartition(-ranking,263)[:264])
    ids = list(chosen[ranking[chosen]>-np.inf] % (len(p)+1))
    ids.extend([len(p)]*(264-len(ids)))
    return np.vstack([x,silence])[ids],np.vstack([p,np.zeros((1,8),dtype=p.dtype)])[ids]


def create_engine(weights, threads=4):
    cfg = rt.SessionOptions()
    cfg.intra_op_num_threads = threads
    cfg.inter_op_num_threads = 1
    cfg.add_session_config_entry('session.intra_op.allow_spinning', '0')
    engine = rt.InferenceSession(str(weights / 'nemo/onnx/model_quantized.onnx'), cfg, providers=['CPUExecutionProvider'])
    filters = mel_bank()

    def run(audio, step=2720, *, progress=None):
        # Slice the waveform with enough context for the window and pre-emphasis.
        # Limit the size of the FFT and attention matrices independent of file length.
        frames = len(audio)//160
        if frames == 0:
            return np.zeros((0,8), np.float32)
        if step % 8 or not 2720 <= step <= 9600:
            raise ValueError("Invalid chunk size")
        cache = np.zeros((0,512),dtype='float32')
        history = np.zeros((0,8),dtype='float32')
        speech = np.empty((frames, 8), dtype=np.float32)
        for start in range(0,frames,step):
            end = min(frames, start+step+320)
            lo = max(0, start-2)
            data = features(audio[lo*160:(end+2)*160], filters)[start-lo:end-lo]
            part = np.pad(data,((0,(-len(data))%8),(0,0)))
            size = len(cache) + len(part)//8
            logits, embeds, silence = engine.run(None, {
                'input_features':part[None,:,:], 'cached_embeds':cache[None,:,:],
                'attention_mask':np.ones((1,size),dtype='int64')})
            assert logits.shape[1] == size*8, (logits.shape,embeds.shape,size)
            stop = min(start + step, frames)
            offset = len(cache) * 8
            speech[start:stop] = logits[0, offset:offset+stop-start]
            if progress is not None:
                progress(stop, frames)
            if stop == frames:
                break
            recent = embeds[0,-len(part)//8:][:step//8]
            previous = np.concatenate([cache,recent])
            # Extreme negative scores on long meetings overflow exp in float32.
            # Bound only the cache probabilities and retain the original logits.
            bounded = np.clip(logits[0], -80, 80)
            probs = (1/(1+np.exp(-bounded))).reshape(-1,8,8).mean(1)
            probs[:len(history)] = history
            cutoff = len(previous)-40
            compressed, history = compress(previous[:cutoff],probs[:cutoff],silence)
            cache = np.concatenate([compressed,previous[cutoff:]])
        return speech
    return run
