"""Local multi-label diarization plus conservative voice evidence and word alignment."""
import itertools
from pathlib import Path
import numpy as np
from .voices import runs


def turns_from_mask(tracks):
    return sorted((int(a)/100, int(b)/100, i)
                  for i, col in enumerate(tracks.T) for a,b in runs(col))


def decode(audio, logits):
    """10 ms frames. Extend only the winning speaker near their own confident frames."""
    if not len(logits):
        return logits.astype(bool), logits, False
    frames = audio[:len(logits)*160].reshape(-1, 160)
    power = np.empty(len(frames), dtype=frames[:1].mean(1).dtype)
    # The worker may pass a memory map for a multi-hour recording.
    for start in range(0, len(frames), 4096):
        power[start:start+4096] = np.square(frames[start:start+4096]).mean(1)
    lo, hi = np.percentile(power, [10,90])
    noisy = bool(lo > max(hi*.003, 1e-8))
    strong = logits > (-.50 if noisy else -.15)
    neighborhood = np.pad(strong, ((15,15),(0,0)))
    near = np.lib.stride_tricks.sliding_window_view(neighborhood,31,axis=0).any(2)
    best = logits.argmax(1)
    active = strong.copy()
    rows = np.arange(len(active))
    active[rows,best] |= (logits[rows,best] > -3.4) & near[rows,best]
    # Compensate a small timing lead observed on development audio. No wraparound.
    index = np.maximum(0,rows-3)
    return active[index], logits[index], noisy


def voice_evidence(tracks, profiles, known=None):
    """Never collapse concurrent tracks or perform transitive merges."""
    links, names = [], []
    similarities = {(i,j): float(profiles[i] @ profiles[j])
                    for i,j in itertools.combinations(sorted(profiles),2)}
    used = set()
    for (i,j), similarity in sorted(similarities.items(), key=lambda p:-p[1]):
        if similarity < .32 or (tracks[:,i] & tracks[:,j]).any():
            continue
        other = max([v for pair,v in similarities.items()
                     if pair != (i,j) and (i in pair or j in pair)], default=0.)
        apply = bool(similarity >= .55 and similarity-other >= .12 and
                     not used.intersection((i,j)) and min(tracks[:,i].sum(),tracks[:,j].sum()) >= 150)
        if apply:
            used.update((i,j))
        links.append(dict(first=i, second=j, similarity=round(similarity,3), merged=apply))
    removed = {link['second'] for link in links if link['merged']}
    if known:
        for i, profile in profiles.items():
            if i in removed:
                continue
            ranked = sorted(((float(profile @ v), label) for label,v in known.items()), reverse=True)
            top, label = ranked[0]
            if top >= .40 and (len(ranked)==1 or top-ranked[1][0] >= .08):
                names.append(dict(speaker=i, name=label, similarity=round(top,3)))
    return links, names


def analyze(audio, net, voices=None, known=None):
    logits = net(audio, 7200)
    active, logits, noisy = decode(audio, logits)
    profiles = voices.profiles(audio, active) if voices else {}
    links, names = voice_evidence(active, profiles, known)
    for link in links:
        if link['merged']:
            i, j = link['first'], link['second']
            active[:,i] |= active[:,j]
            active[:,j] = False
            logits[:,i] = np.maximum(logits[:,i],logits[:,j])
    return dict(turns=turns_from_mask(active), active=active, logits=logits,
                links=links, suggestions=names, noisy=noisy)


def read_rttm(path, frames):
    """Validate a single recording and keep all simultaneous tracks."""
    recordings = set()
    speakers = {}
    for line in Path(path).read_text('utf-8-sig').splitlines():
        if not line.strip() or line.lstrip().startswith(('#',';;')):
            continue
        parts = line.split()
        if len(parts)<8 or parts[0]!='SPEAKER':
            raise ValueError('Expected SPEAKER lines in RTTM')
        recordings.add(parts[1])
        start, duration = map(float,parts[3:5])
        if start < 0 or duration <= 0 or start+duration > frames/100+.2:
            raise ValueError('RTTM times outside recording')
        if parts[7] not in speakers:
            if len(speakers) >= 32:
                raise ValueError('Too many RTTM tracks')
            speakers[parts[7]] = np.zeros(frames,bool)
        speakers[parts[7]][round(start*100):round((start+duration)*100)] = True
    if len(recordings)!=1:
        raise ValueError('Provide exactly one recording in RTTM')
    return np.stack(list(speakers.values()),axis=1)


def match_tracks(primary, second):
    """Maximum-weight one-to-one assignment. Avoid attributing an unmapped guest."""
    if len(primary)!=len(second):
        raise ValueError('Tracks have unequal length')
    a = primary.astype(np.int32)
    b = second.astype(np.int32)
    joint = a.T @ b
    denom = np.maximum(1, a.sum(0)[:,None] + b.sum(0)[None,:])
    valid = (2*joint/denom >= .45) & (joint>=25)
    dp = {0:(0,())}
    for j in range(joint.shape[1]):
        updated = dp.copy()
        for mask,(total,pairs) in dp.items():
            for i in np.flatnonzero(valid[:,j]):
                key = mask | 1<<int(i)
                weight = total + int(joint[i,j])
                if key != mask and weight > updated.get(key,(0,))[0]:
                    updated[key] = (weight,pairs+((int(i),j),))
        dp = updated
    aligned = np.zeros_like(primary)
    pairs = max(dp.values())[1]
    for i,j in pairs:
        aligned[:,i] = second[:,j]
    return aligned, second.sum(1)>aligned.sum(1)


def align_words(words, result, second=None):
    """One speaker per word, all simultaneous candidates remain separately auditable."""
    tracks, z = result['active'], result['logits']
    aligned, unmatched = match_tracks(tracks, second) if second is not None else (None,None)
    out = []
    for word in words:
        begin, end = float(word['start']), float(word['end'])
        a = max(0, round(begin*100))
        b = max(a+1, round(end*100))
        segment = tracks[a:b]
        why = []
        speaker, candidates = None, []
        if segment.any():
            p = 1/(1+np.exp(-np.clip(z[a:b],-30,30)))
            total = (p*segment).sum(0)
            if (segment.sum(1)>1).any():
                why.append('overlap')
            if aligned is not None:
                corroboration = aligned[a:b].sum(0)
                if (unmatched[a:b].any() or not corroboration.any() or
                        corroboration.argmax()!=total.argmax()):
                    why.append('disagreement')
                # A second opinion can break ties only among active tracks.
                total += .30*(aligned[a:b]&segment).sum(0)
            candidates = [int(i) for i in np.argsort(-total) if total[i]>0]
            speaker = candidates[0]
            if len(candidates)>1 and total[candidates[1]] >= total[speaker]*.55:
                why.append('close')
            if segment[:,speaker].sum() < .5*(b-a) or p[segment[:,speaker],speaker].mean() < .5:
                why.append('weak')
        else:
            why.append('unassigned')
        out.append(dict(start=begin, end=end, text=word['text'], speaker=speaker,
                        candidates=candidates, flags=why))
        if word.get('join'):
            out[-1]['join'] = True
    return out


def review_pairs(audio, result, voices):
    """Bounded second opinion for the editor. Embeddings stay in the worker."""
    tracks = result["active"]
    totals = tracks.sum(axis=0)
    active = np.flatnonzero(totals)
    if len(active) < 2:
        return []
    solo = tracks.sum(axis=1) == 1
    profiles = {}
    # Use independent excerpts from opposite ends of the file, up to 16
    # short extractions for an eight-person meeting regardless of its length.
    for idx in active:
        spans = [(a, b) for a, b in runs(tracks[:, idx] & solo) if b - a >= 90]
        if not spans:
            continue
        mid = (len(spans)+1)//2
        vectors = []
        for pool in (spans[:mid], spans[mid:]):
            if not pool:
                continue
            a, b = max(pool, key=lambda ab: ab[1]-ab[0])
            start = max(a+5, (a+b)//2-150)
            vector = voices.encode(audio[start*160:min(start+300, b-5)*160])
            if vector is not None:
                vectors.append(vector)
        if vectors:
            profiles[int(idx)] = np.stack(vectors)
    possible = []
    for i, j in itertools.combinations(profiles, 2):
        # A short spill at a boundary may be a duplicate. Sustained
        # simultaneous speech is evidence for two distinct people.
        overlap = int((tracks[:, i] & tracks[:, j]).sum())
        if overlap > min(35, .12*min(totals[i], totals[j])):
            continue
        comparisons = profiles[i] @ profiles[j].T
        similarity = float(np.median(comparisons))
        if similarity >= (.45 if comparisons.size > 1 else .50):
            possible.append((similarity, i, j))
    return [dict(first=i, second=j) for _, i, j in sorted(possible, reverse=True)[:4]]


def review_attribution(aligned, result):
    """Review weak boundaries without deleting any tracks, times or words."""
    tracks = result["active"]
    totals = tracks.sum(axis=0)
    solo = tracks[tracks.sum(axis=1) == 1].sum(axis=0)
    revised = []
    for idx, word in enumerate(aligned):
        original = word["speaker"]
        replacement = None
        if (original is not None and totals[original] <= 400 and solo[original] <= 75
                and solo[original] <= .2 * totals[original]):
            begin = max(0, round(word["start"] * 100))
            end = max(begin + 1, round(word["end"] * 100))
            span = tracks[begin:end]
            covered = span[:, original]
            for other in word["candidates"][1:]:
                if (solo[other] >= 100 and totals[other] >= 2 * totals[original] and
                        (span[:, other] & covered).sum() >= .7 * covered.sum()):
                    replacement = other
                    break
        # A very brief blip inside one person's continuous utterance only.
        if original is not None and totals[original] < 12 and 0 < idx < len(aligned) - 1:
            left, right = aligned[idx-1], aligned[idx+1]
            if (left["speaker"] is not None and left["speaker"] != original and
                    left["speaker"] == right["speaker"] and right["start"] - left["end"] < .65):
                replacement = left["speaker"]
        if replacement is not None:
            word = dict(word, speaker=replacement, detected=original, flags=[*word["flags"], "reassigned"])
        revised.append(word)
    return revised


def group_words(words):
    groups = []
    for idx, word in enumerate(words):
        if (not groups or groups[-1]['speaker'] != word['speaker'] or
                groups[-1].get("detected") != word.get("detected") or
                word['start'] - groups[-1]['end'] > .85 or
                word['end'] - groups[-1]['start'] > 12 or
                bool(groups[-1]['flags']) != bool(word['flags'])):
            groups.append(dict(start=word['start'], speaker=word['speaker'], flags=[], indices=[]))
            if "detected" in word:
                groups[-1]["detected"] = word["detected"]
        g = groups[-1]
        g['end'] = word['end']
        g['indices'].append(idx)
        g['flags'] = sorted(set(g['flags'] + word['flags']))
    for g in groups:
        g['text'] = ''.join(('' if pos == 0 or words[i].get('join') else ' ') + words[i]['text']
                            for pos, i in enumerate(g['indices']))
    return groups
