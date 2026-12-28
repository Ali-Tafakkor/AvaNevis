"""Stored conversation format and local review operations."""
from __future__ import annotations

from collections import Counter
import re


UNKNOWN = "نامشخص"
ACTIVE = {"queued", "running"}
PERSIAN_DIGITS = str.maketrans("0123456789", "۰۱۲۳۴۵۶۷۸۹")


def speaker_id(track):
    return f"s{track + 1}"


def build_conversation(analysis, groups, words, limit=0):
    tracks = sorted({track for _, _, track in analysis["turns"]})
    speakers = [{"id": f"s{track + 1}", "name": f"گویندهٔ {str(track + 1).translate(PERSIAN_DIGITS)}"}
                for track in tracks]
    result = {
        "schema": 1,
        "engine": "nemotron-3-int8+eres2net",
        "speakers": speakers,
        "merges": [],
        "speaker_limit": limit,
        "suggestions": [{"first": speaker_id(link["first"]), "second": speaker_id(link["second"])}
                        for link in analysis.get("review_pairs", [])
                        if link["first"] in tracks and link["second"] in tracks],
        "turns": [{"start": start, "end": end, "speaker": f"s{track + 1}"}
                  for start, end, track in analysis["turns"]],
        "rows": [{
            "id": f"w{group['indices'][0]}",
            "word_start": group["indices"][0], "word_count": len(group["indices"]),
            "start": group["start"], "end": group["end"], "text": group["text"],
            "join": bool(words[group["indices"][0]].get("join")),
            "speaker": f"s{group['speaker'] + 1}" if group["speaker"] is not None else None,
            "flags": group["flags"], "reviewed": False,
            **({"detected": speaker_id(group["detected"])} if "detected" in group else {}),
        } for group in groups],
    }
    if limit > 1:
        # The optional ceiling affects the editable transcript only. Every raw
        # voice remains available, including a completely overlapping one.
        counts = Counter()
        for row in result["rows"]:
            if row["speaker"]:
                counts[row["speaker"]] += row["word_count"]
        keep = {name for name, count in counts.most_common(limit)}
        for row in result["rows"]:
            if row["speaker"] and row["speaker"] not in keep:
                row.setdefault("detected", row["speaker"])
                row["speaker"] = None
                row["flags"] = sorted(set(row["flags"]) | {"limit", "unassigned"})
    return result


def single_speaker(words):
    """A user-specified lecture needs word timing, no speaker model or voiceprint."""
    from meeting_lab.fusion import group_words
    groups = group_words([{**word, "speaker": 0, "flags": []} for word in words])
    turns = [(g["start"], g["end"], 0) for g in groups]
    return {**build_conversation({"turns": turns}, groups, words, 1), "engine": "single"}


def conversation_plain(conversation):
    return "".join(("" if i == 0 or row.get("join") else " ") + row["text"]
                   for i, row in enumerate(conversation["rows"]) if row["text"]).strip()


def timestamp(seconds):
    hours, leftover = divmod(int(seconds * 10), 36000)
    minutes, leftover = divmod(leftover, 600)
    sec, fraction = divmod(leftover, 10)
    return f"{hours:02}:{minutes:02}:{sec:02}.{fraction}"


def conversation_lines(conversation):
    names = {speaker["id"]: speaker["name"] for speaker in conversation["speakers"]}
    redirects = dict(conversation["merges"])
    for row in conversation["rows"]:
        speaker = row["speaker"]
        while speaker in redirects:
            speaker = redirects[speaker]
        yield f"[{timestamp(row['start'])}] {names.get(speaker, UNKNOWN)} — {row['text']}"


def _name(value, invalid_text):
    if (not isinstance(value, str) or not 1 <= len(value.strip()) <= 100 or
            not value.strip().replace("\u200c", "").isprintable() or invalid_text.search(value)):
        raise ValueError("نام گوینده باید در یک خط و حداکثر ۱۰۰ نویسه باشد.")
    return value.strip()


def _difference(old, new):
    keys = ("speakers", "merges", "suggestions")
    delta = {k: new.get(k, []) for k in keys if old.get(k) != new.get(k)}
    if old["rows"] is not new["rows"]:
        before = {r["id"]: r for r in old["rows"]}
        after = {r["id"]: r for r in new["rows"]}
        changes = {i: after.get(i) for i in before.keys() | after.keys() if before.get(i) != after.get(i)}
        if changes:
            delta["rows"] = changes
    return delta


def _restore(conversation, delta):
    result = {**conversation, **delta}
    if "rows" in delta:
        rows = {row["id"]: row for row in conversation["rows"]}
        rows.update(delta["rows"])
        result["rows"] = sorted((r for r in rows.values() if r), key=lambda r: r.get("word_start", 0))
    return result


def apply_edits(conversation, operation, invalid_text: re.Pattern, words=None):
    """Keep a bounded, local history of changes, including one step per bulk edit."""
    if not isinstance(operation, dict):
        raise ValueError("ویرایش گفت‌وگو معتبر نیست.")
    kind = operation.get("kind")
    if kind in ("undo", "redo"):
        source, dest = ("undo_steps", "redo_steps") if kind == "undo" else ("redo_steps", "undo_steps")
        stack = conversation.get(source, [])
        if kind == "undo" and source not in conversation:
            stack = [{"merges": conversation["merges"][:i]} for i in range(len(conversation["merges"]))]
        if stack:
            changed = _restore(conversation, stack[-1])
        else:
            return conversation
        return {**changed, source: stack[:-1], dest: [*conversation.get(dest, [])[-19:], _difference(changed, conversation)]}
    result = _edit(conversation, operation, invalid_text, words)
    if result == conversation:
        return conversation
    previous = conversation.get("undo_steps")
    if previous is None:
        # Pre-2.0.4 merges each represented one reversible operation.
        previous = [{"merges": conversation["merges"][:i]} for i in range(len(conversation["merges"]))]
    return {**result, "undo_steps": [*previous[-19:], _difference(result, conversation)], "redo_steps": []}


def _edit(conversation, operation, invalid_text, words):
    """Validate all changes and return a new value suitable for atomic persistence."""
    if not isinstance(operation, dict):
        raise ValueError("ویرایش گفت‌وگو معتبر نیست.")
    speakers = {speaker["id"]: speaker for speaker in conversation["speakers"]}
    redirects = dict(conversation["merges"])
    visible = speakers.keys() - redirects.keys()
    kind = operation.get("kind")
    if kind == "rename":
        speaker, name = operation.get("speaker"), operation.get("name")
        if not isinstance(speaker, str) or speaker not in visible:
            raise ValueError("گویندهٔ انتخاب‌شده معتبر نیست.")
        name = _name(name, invalid_text)
        return {**conversation, "speakers": [
            {**item, "name": name.strip()} if item["id"] == speaker else item for item in speakers.values()
        ]}
    if kind == "merge":
        sources = operation.get("speakers", [operation.get("speaker")])
        target = operation.get("target")
        if (not isinstance(target, str) or target not in visible or not isinstance(sources, list) or
                not 1 <= len(sources) < len(visible) or
                any(not isinstance(i, str) or i not in visible or i == target for i in sources) or
                len(set(sources)) != len(sources)):
            raise ValueError("حداقل دو گویندهٔ متفاوت برای ادغام انتخاب کنید.")
        return {**conversation, "merges": [*conversation["merges"], *[[i, target] for i in sources]]}
    if kind == "dismiss":
        pair = operation.get("pair")
        if pair not in conversation.get("suggestions", []):
            raise ValueError("پیشنهاد در دسترس نیست.")
        return {**conversation, "suggestions": [p for p in conversation["suggestions"] if p != pair]}
    if kind == "add":
        name = _name(operation.get("name"), invalid_text)
        if len(speakers) >= 64:
            raise ValueError("حداکثر ۶۴ نام در هر گفت‌وگو قابل تعریف است.")
        new_id = next(f"s{i}" for i in range(1, len(speakers)+2) if f"s{i}" not in speakers)
        return {**conversation, "speakers": [*speakers.values(), {"id": new_id, "name": name, "manual": True}]}
    if kind == "split":
        row = next((r for r in conversation["rows"] if r["id"] == operation.get("row")), None)
        offset = operation.get("offset")
        if (not row or not words or type(offset) is not int or not 0 < offset < row.get("word_count", 0)):
            raise ValueError("مرز کلمه برای جداسازی معتبر نیست.")
        first = row["word_start"]
        cut = first + offset
        span = words[first:first + row["word_count"]]
        def joined(items):
            return "".join(("" if i == 0 or w.get("join") else " ") + w["text"] for i, w in enumerate(items))
        if len(span) != row["word_count"] or row["text"] != joined(span):
            raise ValueError("زمان کلمات با متن ویرایش‌شده تطابق ندارد. جداسازی روی متن اصلی ممکن است.")
        left = dict(row, word_count=offset, end=words[cut-1]["end"], text=joined(span[:offset]))
        right = dict(row, id=f"w{cut}", word_start=cut, word_count=len(span)-offset, start=words[cut]["start"],
                     text=joined(span[offset:]), join=bool(words[cut].get("join")), speaker=None, reviewed=False,
                     flags=sorted(set(row["flags"]) | {"unassigned"}))
        pos = conversation["rows"].index(row)
        return {**conversation, "rows": [*conversation["rows"][:pos], left, right, *conversation["rows"][pos+1:]]}
    if kind != "rows" or not isinstance(operation.get("rows"), dict):
        raise ValueError("ویرایش گفت‌وگو معتبر نیست.")

    edits = operation["rows"]
    if edits.keys() - {row["id"] for row in conversation["rows"]}:
        raise ValueError("ردیف ویرایش‌شده در این گفت‌وگو وجود ندارد.")
    rows = []
    for row in conversation["rows"]:
        if row["id"] not in edits:
            rows.append(row)
            continue
        edit = edits[row["id"]]
        if not isinstance(edit, dict) or edit.keys() - {"speaker", "text", "reviewed"}:
            raise ValueError("ویرایش ردیف معتبر نیست.")
        if "speaker" in edit:
            speaker = edit["speaker"]
            if speaker is not None and (not isinstance(speaker, str) or speaker not in visible):
                raise ValueError("گویندهٔ انتخاب‌شده معتبر نیست.")
        if "reviewed" in edit and type(edit["reviewed"]) is not bool:
            raise ValueError("وضعیت بازبینی معتبر نیست.")
        if "text" in edit:
            value = edit["text"]
            if not isinstance(value, str):
                raise ValueError("متن ردیف معتبر نیست.")
            value = value.replace("\r\n", "\n").replace("\r", "\n")
            if invalid_text.search(value):
                raise ValueError("متن ردیف حاوی نویسه‌ای است که در فایل قابل ذخیره نیست.")
            edit = {**edit, "text": value}
        rows.append({**row, **edit})
    return {**conversation, "rows": rows}
