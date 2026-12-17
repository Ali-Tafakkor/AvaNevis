# آوانویس آزمایشی برای macOS

بستهٔ `arm64` برای Apple Silicon و بستهٔ `x86_64` برای Intel است. حداقل نسخهٔ هدف macOS ۱۴ (Sonoma) است. فایل DMG را باز کنید و **AvaNevis Pilot.app** را به Applications بکشید. رابط فارسی در مرورگر پیش‌فرض باز می‌شود. از دکمهٔ «خروج» در رابط برای بستن پردازشگر استفاده کنید.

مدل‌ها از «تنظیمات» دریافت می‌شوند. پس از آماده‌شدن مدل، تبدیل روی همان مک اجرا می‌شود. برای ضبط زنده با گویا یا شنوا، دسترسی میکروفون را در مرورگر تأیید کنید. داده‌ها، مدل‌ها، گزارش‌ها و تنظیمات در `~/Library/Application Support/AvaNevis Pilot` ذخیره می‌شوند.

مدل‌ها از گیت‌هاب یا هاگینگ‌فیس، بسته به مدل، دریافت و پیش از نصب بررسی می‌شوند. بستهٔ تفکیک گویندگان را از تنظیمات بگیرید و برای فایل فارسی با گویا فعال کنید. در «پشتیبانی» می‌توانید گزارش فنی را پیش‌نمایش، ذخیره یا با تأیید خودتان ارسال کنید و نظر بفرستید.

در «به‌روزرسانی برنامه»، نسخهٔ جدید مخصوص معماری مک از گیت‌هاب بررسی می‌شود. پس از دریافت و تطبیق SHA-256، «ذخیرهٔ فایل DMG» را بزنید. از آوانویس خارج شوید و برنامهٔ تازه را از داخل DMG در Applications جایگزین کنید. داده‌ها در پوشهٔ جداگانهٔ کاربر می‌مانند. به‌روزرسان آزمایشی انتشارهای `macos-v<version>` را برای دارایی `AvaNevis-<version>-macOS-<arch>-Pilot.dmg` بررسی می‌کند.

## ساخت

روی macOS ۱۴ یا جدیدتر، ابزارهای خط فرمان Xcode، Python 3.13، Git و Rust با پشتیبانی از ویرایش ۲۰۲۴ به کار می‌روند. Python اجرای برنامه داخل `.app` بسته‌بندی می‌شود.

```bash
python3.13 -m venv .venv-macos
.venv-macos/bin/python -m pip install packaging Pillow
.venv-macos/bin/python packaging/macos/build.py --output dist/macos-pilot
```

اسکریپت برنامهٔ آزمایشی را با امضای محلی ad hoc می‌سازد و از ابزارهای `codesign` و `hdiutil` برای سنجش امضا و یکپارچگی DMG استفاده می‌کند. فایل `.sha256` همراه برای تطبیق نسخهٔ منتقل‌شده است. ممکن است Gatekeeper نسخهٔ تأییدنشده را هنگام بازکردن محدود کند. [راهنمای Gatekeeper اپل](https://support.apple.com/en-us/102445)

برای توزیع عمومی با تأیید Gatekeeper، نسخهٔ انتشار به گواهی Developer ID، امضای متناسب و notarization نیاز دارد. [راهنمای بسته‌بندی](https://developer.apple.com/documentation/xcode/packaging-mac-software-for-distribution) · [راهنمای notarization](https://developer.apple.com/documentation/security/notarizing-macos-software-before-distribution)

[انتشار macOS](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/macos-v2.0.1) · [سورس متناظر](https://github.com/Ali-Tafakkor/AvaNevis/tree/macos-v2.0.1)
