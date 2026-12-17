"""Stored conversation format and local review operations."""
from __future__ import annotations

import re


UNKNOWN = "نامشخص"
ACTIVE = {"queued", "running"}
PERSIAN_DIGITS = str.maketrans("0123456789", "۰۱۲۳۴۵۶۷۸۹")


def build_conversation(analysis, groups, words):
    tracks = sorted({track for _, _, track in analysis["turns"]})
    speakers = [{"id": f"s{track + 1}", "name": f"گویندهٔ {str(track + 1).translate(PERSIAN_DIGITS)}"}
                for track in tracks]
    return {
        "schema": 1,
        "engine": "nemotron-3-int8+eres2net",
        "speakers": speakers,
        "merges": [],
        "turns": [{"start": start, "end": end, "speaker": f"s{track + 1}"}
                  for start, end, track in analysis["turns"]],
        "rows": [{
            "id": f"w{group['indices'][0]}",
            "word_start": group["indices"][0], "word_count": len(group["indices"]),
            "start": group["start"], "end": group["end"], "text": group["text"],
            "join": bool(words[group["indices"][0]].get("join")),
            "speaker": f"s{group['speaker'] + 1}" if group["speaker"] is not None else None,
            "flags": group["flags"], "reviewed": False,
        } for group in groups],
    }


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


def apply_edits(conversation, operation, invalid_text: re.Pattern):
    """Validate all changes and return a new value suitable for atomic persistence."""
    if not isinstance(operation, dict):
        raise ValueError("ویرایش گفت‌وگو معتبر نیست.")
    speakers = {speaker["id"]: speaker for speaker in conversation["speakers"]}
    redirects = dict(conversation["merges"])
    visible = speakers.keys() - redirects.keys()
    kind = operation.get("kind")
    if kind == "rename":
        speaker, name = operation.get("speaker"), operation.get("name")
        if (not isinstance(speaker, str) or speaker not in visible or not isinstance(name, str)
                or not 1 <= len(name.strip()) <= 100 or not name.strip().isprintable()):
            raise ValueError("نام گوینده باید در یک خط و حداکثر ۱۰۰ نویسه باشد.")
        return {**conversation, "speakers": [
            {**item, "name": name.strip()} if item["id"] == speaker else item for item in speakers.values()
        ]}
    if kind == "merge":
        source, target = operation.get("speaker"), operation.get("target")
        if (not isinstance(source, str) or not isinstance(target, str)
                or source not in visible or target not in visible or source == target):
            raise ValueError("دو گویندهٔ متفاوت برای ادغام انتخاب کنید.")
        return {**conversation, "merges": [*conversation["merges"], [source, target]]}
    if kind == "undo":
        return {**conversation, "merges": conversation["merges"][:-1]}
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
