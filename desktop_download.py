"""Bounded, resumable downloads shared by desktop models and installers.

The caller supplies the trusted size and verifies the digest before installation.
Only local staging paths are writable here. A pause never publishes a file.
"""
from __future__ import annotations

import os
import re
import time
from contextlib import contextmanager
from email.utils import parsedate_to_datetime
from urllib.parse import urljoin, urlsplit

import httpx


DELAYS = (1, 3)
TRANSIENT = {408, 425, 429, 500, 502, 503, 504}


class InvalidDownload(Exception):
    """Unsafe redirects, representations or response boundaries."""


class ShortRead(httpx.ReadError):
    pass


def github_limit_message(response):
    limited = response.status_code == 429 or (
        response.status_code == 403 and response.headers.get("X-RateLimit-Remaining") == "0"
    )
    if not limited:
        return None
    message = "گیت‌هاب موقتاً تعداد درخواست‌ها را محدود کرده است."
    try:
        retry_after = response.headers.get("Retry-After")
        seconds = int(retry_after) if retry_after else int(response.headers.get("X-RateLimit-Reset", "0")) - int(time.time())
    except (TypeError, ValueError):
        seconds = 0
    if 0 < seconds <= 86400:
        minutes = str((seconds + 59) // 60).translate(str.maketrans("0123456789", "۰۱۲۳۴۵۶۷۸۹"))
        return f"{message} حدود {minutes} دقیقهٔ دیگر دوباره تلاش کنید."
    return f"{message} کمی بعد دوباره تلاش کنید."


def retry_delay(error, attempt):
    if attempt >= len(DELAYS):
        return None
    delay = DELAYS[attempt]
    if isinstance(error, httpx.HTTPStatusError):
        response = error.response
        if response.status_code not in TRANSIENT:
            return None
        after = response.headers.get("Retry-After")
        if after:
            try:
                wait = int(after) if after.isdecimal() else parsedate_to_datetime(after).timestamp() - time.time()
            except (TypeError, ValueError, OverflowError, OSError):
                return None
            if wait > 10:
                return None  # Respect long server cooldowns without blocking the app.
            delay = max(delay, wait)
    elif not isinstance(error, (httpx.NetworkError, httpx.TimeoutException, httpx.RemoteProtocolError,
                                httpx.ProxyError)):
        return None
    return delay


def retry(operation, check=lambda: None, on_retry=None):
    for attempt in range(len(DELAYS) + 1):
        check()
        try:
            return operation()
        except httpx.HTTPError as error:
            check()
            delay = retry_delay(error, attempt)
            if delay is None:
                raise
            if on_retry:
                on_retry(attempt + 1, len(DELAYS))
            deadline = time.monotonic() + delay
            while (remaining := deadline - time.monotonic()) > 0:
                check()
                time.sleep(min(0.1, remaining))


@contextmanager
def response_stream(client, url, headers, check, hosts=None):
    origin = urlsplit(url).hostname
    for _ in range(6):
        check()
        try:
            parsed = urlsplit(url)
            host = parsed.hostname or ""
            allowed = host in hosts if hosts is not None else (
                host == origin or host in {"github.com", "release-assets.githubusercontent.com",
                                          "objects.githubusercontent.com", "raw.githubusercontent.com",
                                          "huggingface.co", "hf.co"}
                or host.endswith((".huggingface.co", ".hf.co")))
            if (not allowed or parsed.scheme != "https" or parsed.port not in (None, 443)
                    or parsed.username is not None or parsed.password is not None):
                raise InvalidDownload("نشانی دریافت فایل معتبر نیست.")
        except ValueError as exc:
            raise InvalidDownload("نشانی دریافت فایل معتبر نیست.") from exc
        with client.stream("GET", url, headers=headers, follow_redirects=False) as response:
            if response.status_code in {301, 302, 303, 307, 308}:
                if not response.headers.get("Location"):
                    raise InvalidDownload("نشانی بعدی دانلود مشخص نیست.")
                try:
                    url = urljoin(url, response.headers["Location"])
                except ValueError as exc:
                    raise InvalidDownload("نشانی بعدی دانلود معتبر نیست.") from exc
                continue
            yield response
            return
    raise InvalidDownload("تعداد تغییر مسیرهای دانلود بیش از حد مجاز است.")


def transfer(client, url, path, size, progress, check=lambda: None, *, hosts=None,
             check_response=None, on_retry=None):
    """Resume an exact byte prefix. Never append a full response or a wrong range."""
    restart = False

    def attempt():
        nonlocal restart
        existing = path.stat().st_size if path.is_file() else 0
        offset = existing if not restart and 0 < existing < size else 0
        progress(offset)
        headers = {"Accept-Encoding": "identity"}
        if offset:
            headers["Range"] = f"bytes={offset}-"
        with response_stream(client, url, headers, check, hosts) as response:
            check()
            status = response.status_code
            if status == 416 and offset:
                restart = True
                raise ShortRead("Cannot resume this representation")
            if status in TRANSIENT:
                response.raise_for_status()
            if check_response:
                check_response(response)
            else:
                response.raise_for_status()
            if status == 206:
                value = response.headers.get("Content-Range", "")
                if not re.fullmatch(rf"bytes {offset}-{size - 1}/{size}", value, re.IGNORECASE):
                    if offset:
                        restart = True
                        raise ShortRead("Invalid range")
                    raise InvalidDownload("بازهٔ دریافتی با فایل مطابقت ندارد.")
            elif status == 200:
                offset = 0
            else:
                raise InvalidDownload("پاسخ دریافت فایل معتبر نیست.")
            length = response.headers.get("Content-Length")
            if (response.headers.get("Content-Encoding", "identity").lower() != "identity"
                    or (length is not None and length != str(size - offset))):
                raise InvalidDownload("حجم یا قالب فایل دریافتی با نسخهٔ مورد انتظار مطابقت ندارد.")
            progress(offset)
            received = offset
            # A server ignoring Range may send a full response. Keep an existing
            # prefix until the corresponding bytes have been received again.
            with path.open("r+b" if existing else "wb") as output:
                output.seek(offset)
                if offset or existing >= size:
                    output.truncate()
                for block in response.iter_bytes():
                    check()
                    if received + len(block) > size:
                        raise InvalidDownload("حجم فایل دریافتی بیش از حد مجاز است.")
                    if received < existing and not offset:
                        old = output.read(len(block))
                        if old != block:
                            output.seek(received)
                            output.truncate()
                            output.write(block)
                    else:
                        output.write(block)
                    received += len(block)
                    progress(received)
                if received != size:
                    raise ShortRead("Incomplete body")
                output.truncate()
                output.flush()
                os.fsync(output.fileno())
            check()

    try:
        retry(attempt, check, on_retry)
    except httpx.InvalidURL as exc:
        raise InvalidDownload("نشانی دریافت فایل معتبر نیست.") from exc
