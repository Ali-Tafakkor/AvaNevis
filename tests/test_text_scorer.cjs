"use strict";

const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const path = require("node:path");
const { test } = require("node:test");
const vm = require("node:vm");

const source = path.join(__dirname, "..", "benchmarks", "asr", "text_scorer");
const { distance } = require(path.join(source, "vendor", "fastest-levenshtein", "mod.js"));
const compare = vm.runInNewContext(`${readFileSync(path.join(source, "score.js"), "utf8")}\nscoreTranscripts;`);
const options = { equivalents: "", silence: false };

function score(reference, text, settings = {}) {
  const report = compare({
    reference,
    candidates: [{ name: "مدل", text }],
    ...options,
    ...settings,
  }, distance);
  return JSON.parse(JSON.stringify(report.results[0]));
}

test("folds Persian letters, numbers, half-spaces, and punctuation", () => {
  const result = score(
    "علي كِتاب را ساعت ۵:۱۵ با ۱۲٬۰۰۰ تومان می‌خَرَد.",
    "علی کتاب را ساعت 5:15 با 12,000 تومان می خرد"
  );
  assert.equal(result.wer, 0);
  assert.equal(result.cer, 0);
  assert.equal(result.score, 100);
  assert.equal(score("۲۵٫۵", "25.5").wer, 0);
  assert.equal(score("۵:۱۵", "۵٫۱۵").wer, 1);
  assert.equal(score("−۲", "۲").wer, 1);
});

test("counts substitutions, insertions, and omissions in an optimal alignment", () => {
  const result = score("الف ب پ ت ت ث", "الف ع پ ث ژ");
  assert.deepEqual(result.counts, { substitution: 1, deletion: 2, insertion: 1, equivalent: 0 });
  assert.equal(result.wer, 4 / 6);
  assert.deepEqual(result.changes.map((edit) => [edit.before, edit.after]), [
    ["ب", "ع"], ["ت", ""], ["ت", ""], ["", "ژ"],
  ]);
  assert.equal(score("الف", "الف ب پ").wer, 2);
  assert.equal(score("الف", "الف ب پ").score, 0);
  assert.equal(score("الف ب", "").counts.deletion, 2);
});

test("matches the longest complete equivalent phrase on both sides", () => {
  const equivalents = "۵ = پنج\n۲۵ = بیست و پنج\n۵:۱۵ = پنج و ربع";
  assert.equal(score("بیست و پنج نفر تا پنج و ربع", "۲۵ نفر تا 5:15", { equivalents }).wer, 0);
  assert.equal(score("پنجاه نفر", "۵ نفر", { equivalents }).wer, 1 / 2);
  assert.throws(() => score("پنج", "۵", { equivalents: "۵ = پنج\n۶ = پنج" }),
    (error) => error.field === "equivalents");
  assert.throws(() => score("پنج", "۵", { equivalents: "==" }),
    (error) => error.field === "equivalents");
});

test("accepts formal and colloquial forms while rewarding the form in the reference", () => {
  const spoken = "فردا میذاریم";
  const exact = score(spoken, "فردا می‌ذاریم");
  const formal = score(spoken, "فردا می گذاریم");
  assert.equal(exact.score, 100);
  assert.equal(exact.exactRate, 1);
  assert.equal(formal.wer, 0);
  assert.equal(formal.cer, 0);
  assert.equal(formal.exactRate, 0.5);
  assert.equal(formal.score, 95);
  assert.equal(formal.changes[0].kind, "equivalent");
  assert.equal(score("میگذاریم", "می‌گذاریم").score, 100);
  assert.equal(score("میذاریم", "می گزاریم").wordErrors > 0, true);
  assert.equal(score("میذاریم", "می ذاریم", { equivalents: "میذاریم = میگذاریم" }).score, 100);
  assert.equal(score("میذاریم میگذاریم", "می‌گذاریم").exactCount, 1);
  assert.equal(score("۲۵ نفر", "بیست و پنج نفر", { equivalents: "بیست و پنج = ۲۵" }).score, 95);
});

test("includes duration and delivery time only when all timings are present", () => {
  const reference = "فردا میذاریم";
  const candidates = [
    { name: "کند", text: reference, deliveryTime: "۱:۰۰٫۵" },
    { name: "تند", text: reference, deliveryTime: "۱۵" },
  ];
  const timed = compare({ ...options, reference, candidates, audioTime: "۱:۰۰" }, distance);
  assert.equal(timed.audioDuration, 60);
  assert.equal(timed.includesSpeed, true);
  assert.equal(timed.results[0].name, "تند");
  assert.equal(timed.results[0].realTimeFactor, 0.25);
  assert.equal(timed.results[0].score, 98);
  assert.equal(timed.results[1].delivery, 60.5);

  const missing = compare({
    ...options,
    reference,
    candidates: [candidates[0], { ...candidates[1], deliveryTime: "" }],
    audioTime: "۰۰:۰۱:۰۰",
  }, distance);
  assert.equal(missing.includesSpeed, false);
  assert.equal(missing.results[0].score, 100);
  assert.equal(missing.results[1].delivery, null);
  assert.equal(score(reference, reference, { audioTime: "٣٠" }).score, 100);
  assert.throws(() => score(reference, reference, { audioTime: "۱:۶۰" }),
    (error) => error.field === "audio-duration");
  assert.throws(() => compare({
    ...options, reference, candidates: [{ ...candidates[0], deliveryTime: "۰" }], audioTime: "۶۰",
  }, distance), (error) => error.field === "delivery-duration" && error.candidateIndex === 0);
});

test("requires an explicit silence check when the reference has no words", () => {
  assert.throws(() => score("،", "خروجی"), (error) => error.field === "reference");
  assert.equal(score("", "", { silence: true }).score, 100);
  const result = score("", "متن اضافه", { silence: true });
  assert.equal(result.wer, null);
  assert.equal(result.cer, null);
  assert.equal(result.score, 0);
  assert.equal(result.counts.insertion, 2);
});

test("uses Unicode code points and excludes spaces from CER", () => {
  assert.equal(score("آبمیوه", "آب میوه").cer, 0);
  assert.equal(score("الف 𐐨۵", "الف 𐐩۵").cer, 1 / 5);
  assert.equal(score("word", "WORD").wer, 0);
});

test("finds the exact word alignment for text larger than a single trace block", () => {
  const reference = Array.from({ length: 1_250 }, (_, index) => `واژه${index}`);
  const candidate = reference.slice();
  for (let index = 0; index < reference.length; index += 30) candidate[index] = `دیگر${index}`;
  candidate.push("آخر");
  const result = score(reference.join(" "), candidate.join(" "));
  assert.deepEqual(result.counts, { substitution: 42, deletion: 0, insertion: 1, equivalent: 0 });
  assert.equal(result.wer, 43 / 1_250);
});
