from __future__ import annotations

from pathlib import Path

from test_app import SAMPLE_JOB

import app as whisper_app


OUTPUT = Path(__file__).resolve().parents[1] / "tmp" / "pdfs" / "sample-transcript.pdf"
OUTPUT.parent.mkdir(parents=True, exist_ok=True)
OUTPUT.write_bytes(whisper_app.pdf_for(SAMPLE_JOB))
print(OUTPUT)

