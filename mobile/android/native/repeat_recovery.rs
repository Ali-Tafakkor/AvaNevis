// SPDX-License-Identifier: GPL-3.0-or-later
//! Final decoding can collapse repeated utterances into one even when the
//! voice detector finds each of them. Inspect only the uncommitted window.
//! Every new word must come from a separate decode of its own audio.

use crate::Models;
use crate::session::{FR, TAIL};
use crate::text::{W, norm, words};

const FRAME: usize = FR as usize; // 40 ms
const BREAK: usize = 8; // 320 ms of VAD silence
const MIN_VOICE: usize = 10;
const MAX_SPAN: usize = 150; // bound any individual fallback to 6 s

#[derive(Debug, Clone, Copy, PartialEq)]
struct Span {
    start: usize,
    end: usize,
}

impl Span {
    fn similar(self, other: Self) -> bool {
        let a = self.end - self.start;
        let b = other.end - other.start;
        a.min(b) >= MIN_VOICE && a.max(b) <= MAX_SPAN
            && a.max(b) * 2 <= a.min(b) * 3 && other.start - self.end <= 75
    }
}

fn spans(vad: &[bool]) -> Vec<Span> {
    let mut groups = Vec::new();
    let mut at = 0;
    while let Some(offset) = vad[at..].iter().position(|v| *v) {
        let start = at + offset;
        let mut end = start + 1;
        let mut voiced = 1;
        at = end;
        while at < vad.len() && at - end < BREAK {
            if vad[at] {
                end = at + 1;
                voiced += 1;
            }
            at += 1;
        }
        // Reject brief spikes in a pause. A short real turn must still
        // separate its neighbours even when too short to re-decode.
        if voiced >= 4 {
            groups.push(Span { start, end });
        }
    }
    groups
}

fn sequence(ws: &[W]) -> Vec<String> {
    ws.iter().map(|w| norm(&w.w)).filter(|s| !s.is_empty()).collect()
}

fn restore(ws: &mut Vec<W>, old: std::ops::Range<usize>, independent: Vec<Vec<W>>) {
    let one = sequence(&independent[0]);
    if one.is_empty() || independent[1..].iter().any(|w| sequence(w) != one) {
        return;
    }
    // Require at least one full, matching phrase in the first decode.
    // Every existing lexical word must survive in order, even when one
    // occurrence only emitted its first word in the original context.
    let before = sequence(&ws[old.clone()]);
    if before.len() >= one.len() * independent.len() || !before.windows(one.len()).any(|part| part == one) {
        return;
    }
    let mut expanded = one.iter().cycle().take(one.len() * independent.len());
    if !before.iter().all(|word| expanded.any(|value| value == word)) {
        return;
    }
    ws.splice(old, independent.into_iter().flatten());
}

pub(crate) fn recover(
    m: &Models, lang: usize, beam: usize, audio: &[f32], vad: &[bool],
    offset: usize, ws: &mut Vec<W>,
) {
    if ws.is_empty() { return; }
    // At finish, the last frame may be padded or lack a final VAD flag.
    // Never index PCM from a detector flag beyond complete audio frames.
    let frames = audio.len() / FRAME;
    let groups = spans(&vad[..vad.len().min(frames)]);
    let time = |i: usize| (offset + i) as f64 * 0.04;
    let mut first = 0;
    while first < groups.len() {
        let mut last = first;
        while last + 1 < groups.len() && groups[last].similar(groups[last + 1]) {
            last += 1;
        }
        let chain = &groups[first..=last];
        let previous = first.checked_sub(1).map_or(0, |i| groups[i].end);
        first = last + 1;
        if chain.len() < 2 { continue; }

        let left = ws.partition_point(|w| w.t < time(chain[0].start.saturating_sub(2)));
        let limit = groups.get(first).map_or(usize::MAX, |g| g.start.saturating_sub(2));
        let right = ws.partition_point(|w| w.t < time((groups[last].end + 12).min(limit)));
        if left >= right { continue; }
        // Inspect only unexplained speech or an adjacent repeated onset
        // reduced to one word. If all existing words are in one span, reuse
        // that decode as the reference.
        let mut anchor = None;
        let mut has_gap = false;
        let mut partial = false;
        let mut previous_word: Option<(String, bool)> = None;
        for g in chain {
            let from = time(g.start.saturating_sub(2));
            let to = time(g.end + 6);
            if ws[left].t >= from && ws[right - 1].t < to {
                anchor = Some(g);
            } else {
                let mut present = ws[left..right].iter().filter(|w| w.t >= from && w.t < to);
                let Some(head) = present.next() else {
                    has_gap = true;
                    continue;
                };
                let folded = norm(&head.w);
                let single = present.next().is_none();
                if let Some((word, was_single)) = previous_word {
                    partial |= !folded.is_empty() && word == folded && (single || was_single);
                }
                previous_word = Some((folded, single));
            }
        }
        if !has_gap && !partial { continue; }

        let mut isolated = Vec::new();
        let mut prev = previous;
        for g in chain {
            // Recover leading consonants that can precede VAD onset.
            // Use disjoint windows and the original absolute frame origin.
            let a = g.start.saturating_sub(12).max(prev);
            let b = (g.end + 2).min(frames);
            if a >= b { break; }
            prev = b;
            if anchor == Some(g) {
                isolated.push(ws[left..right].to_vec());
                continue;
            }
            let mut pcm = audio[a * FRAME..b * FRAME].to_vec();
            pcm.resize(pcm.len() + TAIL, 0.0);
            let mut tokens = m.asr.full(&pcm, lang, beam, true);
            // spans() subtracts eight frames of decoder delay. Keep that
            // delay, but do not attribute padding to a later utterance.
            let last = (g.end + 8).min(frames) - a - 1;
            for token in &mut tokens {
                token.frame = token.frame.min(last as u32);
            }
            let decoded = words(&m.asr.pieces, &tokens, time(a));
            if decoded.is_empty() { break; }
            isolated.push(decoded);
        }
        if isolated.len() == chain.len() {
            restore(ws, left..right, isolated);
        }
    }
}
