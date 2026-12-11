"use strict";

// Keep the Persian character folding used by the AvaNevis audio benchmark.
const SOURCE_CHARS = "يىكأإٱۀة٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹’−";
const TARGET_CHARS = "ییکاااهه01234567890123456789'-";
const CHARACTER_FOLD = new Map(Array.from(SOURCE_CHARS, (char, index) => [char, TARGET_CHARS[index]]));
const GROUPED_NUMBER = /(?<![\p{L}\p{N},٬])\d{1,3}(?:[,٬]\d{3})+(?![\p{L}\p{N}]|[,٬]\d)/gu;
const TOKENS = /(?<![\p{L}\p{N}])[+-]?\d+(?:[.:/]\d+)*(?![\p{L}\p{N}])|[\p{L}\p{N}]+(?:'[\p{L}\p{N}]+)*/gu;
const OUTSIDE_BMP = /[\u{10000}-\u{10ffff}]/u;
const COMMON_VERB_FORMS = [
  ["ذارم", "گذارم"], ["ذاری", "گذاری"], ["ذاره", "گذارد"], ["ذاریم", "گذاریم"],
  ["ذارید", "گذارید"], ["ذارن", "گذارند"], ["خوام", "خواهم"], ["خواد", "خواهد"],
  ["خوایم", "خواهیم"], ["ریم", "رویم"], ["گم", "گویم"],
];

function tokenize(text) {
  const folded = text.normalize("NFKC").toLowerCase()
    .replace(/[يىكأإٱۀة٠-٩۰-۹’−]/gu, (char) => CHARACTER_FOLD.get(char))
    .replace(/[\p{M}ـ\u061c\u200d-\u200f\u202a-\u202e\u2066-\u2069\ufeff]/gu, "")
    .replace(GROUPED_NUMBER, (number) => number.replace(/[,٬]/gu, ""))
    .replace(/(?<=\d)٫(?=\d)/gu, ".");
  return folded.match(TOKENS) ?? [];
}

class ScoringInputError extends Error {
  constructor(field, message, candidateIndex) {
    super(message);
    this.field = field;
    this.candidateIndex = candidateIndex;
  }
}

function readEquivalents(text) {
  const phrases = new Map();
  for (const [index, line] of text.split(/\r?\n/u).entries()) {
    if (!line.trim()) continue;
    const forms = line.split("=").map(tokenize);
    if (forms.length < 2 || forms.some((form) => form.length === 0)) {
      throw new ScoringInputError("equivalents", `سطر ${index + 1} را مثل «۲۵ = بیست و پنج» بنویسید.`);
    }

    const canonical = forms[0].join(" ");
    for (const form of forms) {
      const key = form.join(" ");
      if (phrases.has(key) && phrases.get(key).canonical !== canonical) {
        throw new ScoringInputError("equivalents", `سطر ${index + 1} عبارتی را به دو شکل متفاوت یکسان می‌کند.`);
      }
      phrases.set(key, { form, canonical });
    }
  }
  for (const prefix of ["می", "نمی"]) {
    for (const [spoken, formal] of COMMON_VERB_FORMS) {
      const forms = [[prefix + spoken], [prefix, spoken], [prefix + formal], [prefix, formal]];
      const customKeys = new Set(forms.map((form) => phrases.get(form.join(" "))?.canonical).filter(Boolean));
      if (customKeys.size > 1) continue;
      const canonical = customKeys.values().next().value ?? forms[0][0];
      for (const form of forms) phrases.set(form.join(" "), { form, canonical });
    }
  }
  const variants = new Map();
  for (const entry of phrases.values()) {
    const first = entry.form[0];
    if (!variants.has(first)) variants.set(first, []);
    variants.get(first).push(entry);
  }
  for (const entries of variants.values()) {
    entries.sort((left, right) => right.form.length - left.form.length);
  }
  return variants;
}

function normalizeText(text, variants) {
  const words = tokenize(text);
  const normalized = [];
  for (let index = 0; index < words.length;) {
    const entry = variants.get(words[index])?.find(({ form }) =>
      form.every((word, offset) => words[index + offset] === word)
    );
    if (entry) {
      normalized.push({
        key: entry.canonical, literal: entry.form.join(""), display: entry.form.join(" "),
      });
      index += entry.form.length;
    } else {
      const word = words[index];
      normalized.push({ key: word, literal: word, display: word });
      index++;
    }
  }
  return normalized;
}

function costRow(reference, candidate, aStart, aEnd, bStart, bEnd, gap, diagonalCost, reverse = false) {
  const width = bEnd - bStart + 1;
  const row = new Float64Array(width);
  for (let column = 1; column < width; column++) row[column] = column * gap;

  for (let line = 0; line < aEnd - aStart; line++) {
    const word = reference[reverse ? aEnd - line - 1 : aStart + line];
    let diagonal = row[0];
    row[0] = (line + 1) * gap;
    for (let column = 1; column < width; column++) {
      const above = row[column];
      const other = candidate[reverse ? bEnd - column : bStart + column - 1];
      row[column] = Math.min(row[column - 1] + gap, above + gap, diagonal + diagonalCost(word, other));
      diagonal = above;
    }
  }
  return row;
}

function traceBlock(reference, candidate, aStart, aEnd, bStart, bEnd, gap, diagonalCost, changes) {
  const height = aEnd - aStart + 1;
  const width = bEnd - bStart + 1;
  const table = new Float64Array(height * width);
  for (let column = 1; column < width; column++) table[column] = column * gap;

  for (let line = 1; line < height; line++) {
    const offset = line * width;
    table[offset] = line * gap;
    for (let column = 1; column < width; column++) {
      const position = offset + column;
      const cost = diagonalCost(reference[aStart + line - 1], candidate[bStart + column - 1]);
      table[position] = Math.min(
        table[position - 1] + gap, table[position - width] + gap, table[position - width - 1] + cost
      );
    }
  }

  const reversed = [];
  let line = height - 1;
  let column = width - 1;
  while (line || column) {
    const position = line * width + column;
    const before = reference[aStart + line - 1];
    const after = candidate[bStart + column - 1];
    if (line && column && table[position] === table[position - width - 1] + diagonalCost(before, after)) {
      if (before.key !== after.key || before.literal !== after.literal) {
        const kind = before.key !== after.key ? "substitution" : "equivalent";
        reversed.push({ kind, index: aStart + line - 1, before: before.display, after: after.display });
      }
      line--;
      column--;
    } else if (line && table[position] === table[position - width] + gap) {
      reversed.push({ kind: "deletion", index: aStart + line - 1, before: before.display, after: "" });
      line--;
    } else {
      reversed.push({ kind: "insertion", index: aStart + line, before: "", after: after.display });
      column--;
    }
  }
  for (let index = reversed.length - 1; index >= 0; index--) changes.push(reversed[index]);
}

function splitCandidate(reference, candidate, aStart, aMiddle, aEnd, bStart, bEnd, gap, diagonalCost) {
  const forward = costRow(reference, candidate, aStart, aMiddle, bStart, bEnd, gap, diagonalCost);
  const backward = costRow(reference, candidate, aMiddle, aEnd, bStart, bEnd, gap, diagonalCost, true);
  let minimum = Infinity;
  let split = 0;
  for (let column = 0; column < forward.length; column++) {
    const cost = forward[column] + backward[forward.length - column - 1];
    if (cost < minimum) {
      minimum = cost;
      split = column;
    }
  }
  return bStart + split;
}

function wordChanges(reference, candidate) {
  const changes = [];
  // One extra WER error costs more than every secondary alignment preference combined.
  const gap = 2 * Math.min(reference.length, candidate.length) + 1;
  const diagonalCost = (left, right) => left.key !== right.key ? gap + 2 : Number(left.literal !== right.literal);
  function trace(aStart, aEnd, bStart, bEnd) {
    while (aStart < aEnd && bStart < bEnd && diagonalCost(reference[aStart], candidate[bStart]) === 0) {
      aStart++;
      bStart++;
    }
    while (aStart < aEnd && bStart < bEnd && diagonalCost(reference[aEnd - 1], candidate[bEnd - 1]) === 0) {
      aEnd--;
      bEnd--;
    }
    const length = aEnd - aStart;
    const otherLength = bEnd - bStart;
    if (!length) {
      for (let index = bStart; index < bEnd; index++) {
        changes.push({ kind: "insertion", index: aStart, before: "", after: candidate[index].display });
      }
    } else if (!otherLength) {
      for (let index = aStart; index < aEnd; index++) {
        changes.push({ kind: "deletion", index, before: reference[index].display, after: "" });
      }
    } else if (length === 1 || otherLength === 1 || (length + 1) * (otherLength + 1) <= 1_000_000) {
      traceBlock(reference, candidate, aStart, aEnd, bStart, bEnd, gap, diagonalCost, changes);
    } else {
      // Hirschberg splitting keeps the exact alignment without a quadratic-size table.
      const aMiddle = aStart + Math.floor(length / 2);
      const bMiddle = splitCandidate(reference, candidate, aStart, aMiddle, aEnd, bStart, bEnd, gap, diagonalCost);
      trace(aStart, aMiddle, bStart, bMiddle);
      trace(aMiddle, aEnd, bMiddle, bEnd);
    }
  }
  trace(0, reference.length, 0, candidate.length);
  return changes;
}

function characterDistance(reference, candidate, distance) {
  let left = reference;
  let right = candidate;
  if (OUTSIDE_BMP.test(left) || OUTSIDE_BMP.test(right)) {
    // The bit-parallel library compares UTF-16 units. Encode each full code point as one unit.
    const alphabet = new Map();
    const encode = (text) => Array.from(text, (character) => {
      if (!alphabet.has(character)) alphabet.set(character, alphabet.size);
      return String.fromCharCode(alphabet.get(character));
    }).join("");
    left = encode(left);
    right = encode(right);
    if (alphabet.size > 0x10000) {
      const a = Array.from(reference);
      const b = Array.from(candidate);
      return costRow(a, b, 0, a.length, 0, b.length, 1, (left, right) => Number(left !== right))[b.length];
    }
  }

  let start = 0;
  let leftEnd = left.length;
  let rightEnd = right.length;
  while (start < leftEnd && start < rightEnd && left[start] === right[start]) start++;
  while (start < leftEnd && start < rightEnd && left[leftEnd - 1] === right[rightEnd - 1]) {
    leftEnd--;
    rightEnd--;
  }
  return distance(left.slice(start, leftEnd), right.slice(start, rightEnd));
}

function readDuration(text, field, candidateIndex) {
  const cleaned = text.normalize("NFKC").trim()
    .replace(/[٠-٩۰-۹]/gu, (char) => CHARACTER_FOLD.get(char))
    .replaceAll("٫", ".");
  if (!cleaned) return null;
  const parts = cleaned.split(/\s*:\s*/u);
  const seconds = parts.at(-1);
  const valid = parts.length <= 3 && /^\d+(?:\.\d+)?$/u.test(seconds)
    && parts.slice(0, -1).every((part) => /^\d+$/u.test(part))
    && parts.slice(1).every((part) => Number(part) < 60);
  const duration = parts.reduce((total, part) => total * 60 + Number(part), 0);
  if (!valid || !Number.isFinite(duration) || duration <= 0) {
    const label = field === "audio-duration" ? "مدت صوت" : "زمان تحویل مدل";
    throw new ScoringInputError(field, `${label} را مثل «۸۵٫۵» یا «۱:۲۵٫۵» وارد کنید.`, candidateIndex);
  }
  return duration;
}

function scoringCharacters(words) {
  return words.map(({ key }) => key).join("").replaceAll(" ", "");
}

function scoreTranscripts({ reference, candidates, equivalents, silence, audioTime = "" }, distance) {
  const audioDuration = readDuration(audioTime, "audio-duration");
  const deliveries = candidates.map(({ deliveryTime = "" }, index) =>
    readDuration(deliveryTime, "delivery-duration", index)
  );
  const includesSpeed = audioDuration !== null && deliveries.every((delivery) => delivery !== null);
  const variants = silence ? new Map() : readEquivalents(equivalents);
  const expected = normalizeText(silence ? "" : reference, variants);
  if (!silence && !expected.length) {
    throw new ScoringInputError("reference", "متن مبنا باید دست‌کم یک واژه داشته باشد.");
  }
  const expectedChars = scoringCharacters(expected);
  const referenceCharacters = OUTSIDE_BMP.test(expectedChars) ? Array.from(expectedChars).length : expectedChars.length;
  const results = candidates.map(({ name, text }, index) => {
    const actual = normalizeText(text, variants);
    const changes = wordChanges(expected, actual);
    const counts = { substitution: 0, deletion: 0, insertion: 0, equivalent: 0 };
    for (const change of changes) counts[change.kind]++;
    const wordErrors = changes.length - counts.equivalent;
    const exactCount = expected.length - counts.substitution - counts.deletion - counts.equivalent;
    const characterErrors = characterDistance(expectedChars, scoringCharacters(actual), distance);
    const wer = silence ? null : wordErrors / expected.length;
    const cer = silence ? null : characterErrors / referenceCharacters;
    const exactRate = silence ? null : exactCount / expected.length;
    const textScore = silence ? (actual.length ? 0 : 100) : Math.max(0, (1 - wer) * 90 + exactRate * 10);
    const delivery = deliveries[index];
    const realTimeFactor = audioDuration !== null && delivery !== null ? delivery / audioDuration : null;
    const score = includesSpeed ? textScore * 0.9 + 10 / (1 + realTimeFactor) : textScore;
    return {
      name, wer, cer, counts, changes, wordErrors, characterErrors, exactRate, exactCount,
      delivery, realTimeFactor, textScore, score,
    };
  });
  results.sort((left, right) =>
    right.score - left.score || left.wordErrors - right.wordErrors || left.characterErrors - right.characterErrors
  );
  return { referenceWords: expected.length, referenceCharacters, results, silence, audioDuration, includesSpeed };
}
