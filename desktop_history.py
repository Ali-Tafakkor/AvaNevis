"""Read existing desktop jobs and partial speech without mutating their files."""
from __future__ import annotations

import json
import math
from pathlib import Path


def _seconds(value) -> bool:
    return type(value) in (int, float) and 0 <= value < math.inf


def _text(value) -> bool:
    # Escaped, unpaired UTF-16 code units can appear even in valid UTF-8 JSON.
    if not isinstance(value, str):
        return False
    try:
        value.encode("utf-8")
    except UnicodeEncodeError:
        return False
    return True


def read_checkpoint(path: Path) -> list[dict]:
    """Recover the ordered prefix, including lines preceding a torn UTF-8 write."""
    result = []
    try:
        with path.open("rb") as stream:
            for line in stream:
                try:
                    item = json.loads(line.decode("utf-8"))
                except (ValueError, RecursionError):
                    break
                if (not isinstance(item, dict) or not _text(item.get("text"))
                        or not _seconds(item.get("start")) or not _seconds(item.get("end"))
                        or item["end"] < item["start"]):
                    break
                result.append(item)
    except OSError:
        pass
    return result


def read_job(path: Path, transient: set[str]) -> dict | None:
    """Keep useful older results even if optional fields cannot be sorted or displayed.

    Required identity must match the directory. All repairs here are in memory.
    Never restore process objects from disk, including live recording state.
    """
    job = json.loads(path.read_text(encoding="utf-8-sig"))
    if (not isinstance(job, dict) or job.get("id") != path.parent.name
            or not isinstance(job.get("status"), str)):
        return None
    for field in transient:
        job.pop(field, None)
    for field in ("upload_path", "batch_id", "created_at", "started_at", "finished_at", "updated_at",
                  "history_saved_at", "history_title", "requested_language", "requested_model",
                  "model_label", "edited_text", "conversation_plain", "goya_package"):
        if job.get(field) is not None and not _text(job[field]):
            job.pop(field)
    if not _text(job.get("original_name")) or not job["original_name"]:
        job["original_name"] = "فایل بدون نام"
    if not _text(job.get("transcript")):
        job["transcript"] = ""
    if not isinstance(job.get("segments"), list):
        job["segments"] = []
    elif not job["transcript"]:
        job["segments"] = [segment for segment in job["segments"]
                           if isinstance(segment, dict) and _text(segment.get("text"))]
    if job.get("batch_id") and (type(job.get("batch_index")) is not int or job["batch_index"] < 0):
        job["batch_index"] = 0
    if type(job.get("edit_revision", 0)) is not int or job.get("edit_revision", 0) < 0:
        job["edit_revision"] = 0
    for field in ("stage", "preview", "error"):
        if not _text(job.get(field)):
            job[field] = None if field == "error" else ""
    for field in ("progress", "processed_seconds", "duration_seconds", "eta_seconds", "transcription_seconds"):
        if not _seconds(job.get(field)):
            job[field] = 0 if field in {"progress", "processed_seconds"} else None
    if "diarization" in job and (not isinstance(job["diarization"], dict)
                                 or not isinstance(job["diarization"].get("status"), str)):
        job.pop("diarization")
    return job
