<img src="static/avanevis-icon.png" alt="آیکون آوانویس" width="88" align="right">

# آوانویس | AvaNevis

آوانویس برنامهٔ متن‌باز تبدیل فایل صوتی و ویدیویی به متن است. پس از نصب مدل، تبدیل روی رایانه و به‌صورت آفلاین انجام می‌شود.

## دریافت آوانویس ۳٫۰٫۰

| سیستم‌عامل | دریافت مستقیم | راهنما و SHA-256 |
| --- | --- | --- |
| ویندوز ۱۰ و ۱۱، x64 | [نسخهٔ اصلی](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/v3.0.0/AvaNevis-3.0.0-Windows-x64-Setup.exe) · [نسخهٔ Pilot](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/v3.0.0/AvaNevis-3.0.0-Windows-x64-Pilot-Setup.exe) | [نصب و ارتقا](README_FA.md) · [انتشار ویندوز](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/v3.0.0) |
| اوبونتو ۲۴٫۰۴، Intel و AMD | [بستهٔ DEB برای amd64](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/linux-v3.0.0/avanevis-pilot_3.0.0_amd64.deb) | [نصب در اوبونتو](packaging/linux/README.md) · [انتشار اوبونتو](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/linux-v3.0.0) |
| macOS 14 و بالاتر | [Apple Silicon](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/macos-v3.0.0/AvaNevis-3.0.0-macOS-arm64-Pilot.dmg) · [Intel](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/macos-v3.0.0/AvaNevis-3.0.0-macOS-x86_64-Pilot.dmg) | [نصب در مک](packaging/macos/README.md) · [انتشار مک](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/macos-v3.0.0) |

**ارتقا** را از همان مسیر نسخهٔ فعلی انجام دهید. در ویندوز، نسخهٔ اصلی و Pilot تاریخچه و مدل‌های جدا دارند. برای نصب اول، نسخهٔ اصلی پیشنهاد می‌شود. در اوبونتو و مک نام Pilot برای حفظ سازگاری با نسخهٔ قبلی باقی مانده است. پیش از نصب دستی از برنامه کاملاً خارج شوید و پوشهٔ داده‌ها را نگه دارید.

نصب‌کننده‌های ویندوز امضای تجاری ندارند. برنامه‌های مک با امضای محلی ad hoc عرضه می‌شوند و تأیید Developer ID و notarization ندارند. ممکن است سیستم‌عامل اجرا را محدود کند. قبل از نصب، SHA-256 فایل را با مقدار صفحهٔ انتشار مقایسه کنید.

## از کجا شروع کنم؟

۱. در «تنظیمات ← مدل‌ها»، گویا را باز کنید. برای فارسی و انگلیسی، بستهٔ مشترک را بگیرید. می‌توانید پایهٔ فارسی اختصاصی را هم نصب کنید. برای عربی، بستهٔ جداگانهٔ عربی را انتخاب کنید.

۲. فایل‌های صوتی و ویدیویی را در صفحهٔ تبدیل بیندازید، ترتیبشان را مشخص کنید و مدل و زبان را انتخاب کنید. از «تبدیل در لحظه» برای ضبط میکروفون استفاده کنید. در اوبونتو و مک رابط در مرورگر پیش‌فرض باز می‌شود. ویندوز از WebView2 استفاده می‌کند.

۳. در «فایل‌های باز» بین صف‌ها و ضبط‌ها جابه‌جا شوید. متن ویرایش‌شده در تاریخچه می‌ماند. برای جلسه‌های فارسی با گویا، بستهٔ تفکیک گویندگان را نصب کنید تا بتوانید صدای گویندگان را بشنوید، نام‌ها را اصلاح کنید و متن ساده یا گفت‌وگو را در Word، PDF و Markdown بگیرید.

[راهنمای کاربر و ساخت از سورس](README_FA.md) · [انتشارهای قبلی](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases)

## بسته‌های مدل در گیت‌هاب

دکمه‌های **دانلود از گیت‌هاب** فایل‌های زیر را در [انتشار عمومی بسته‌های مدل](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/models) با تگ ثابت `models` جست‌وجو می‌کنند.

| مدل | نام فایل پیوست | وضعیت دانلود از گیت‌هاب |
| --- | --- | --- |
| نوا CT2 | `Nava-CT2-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Nava-CT2-Windows.zip) |
| جیوا v5 CT2 | بخش‌های `Givia-Persian-Turbo-v5-CT2-Windows.zip` | دریافت و نصب از تنظیمات آوانویس |
| جیوا v3 CT2 | `Givia-Persian-Turbo-CT2-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Givia-Persian-Turbo-CT2-Windows.zip) |
| شیوا (شنوا کوچیک ۱٫۰) | `Shenava-Koochik-v1.0-ONNX-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Shenava-Koochik-v1.0-ONNX-Windows.zip) |
| شنوا ریزه ۱٫۶، ویندوز و مک | `Shenava-Rizeh-v1.6-TinyASR.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Shenava-Rizeh-v1.6-TinyASR.zip) |
| تفکیک گویندگان | `AvaNevis-Diarization-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/AvaNevis-Diarization-Windows.zip) |

آوانویس وضعیت انتشار را هنگام درخواست بررسی می‌کند و قبل از نصب سالم بودن فایل‌های داخل بسته را می‌سنجد. دریافت بسته‌های منتشرشده بدون ورود به گیت‌هاب انجام می‌شود. بسته‌های داده با نام قدیمی Windows در سکوهای پشتیبانی‌شدهٔ دیگر هم استفاده می‌شوند. رسا از هاگینگ‌فیس و بسته‌های گویا از منابع تعیین‌شدهٔ سازنده دریافت می‌شوند.

[منبع نوا در هاگینگ‌فیس](https://huggingface.co/Nimruz/Nava-ct2) · [منبع جیوا در هاگینگ‌فیس](https://huggingface.co/givia/whisper-large-v3-turbo-persian) · [منبع شیوا در هاگینگ‌فیس](https://huggingface.co/Reza2kn/Shenava-Koochik-v1.0-sherpa-onnx)

## کد منبع و مجوز

کد آوانویس با مجوز **GPL-3.0-or-later** منتشر می‌شود. برای ساخت، راهنمای توسعه را ببینید. نسخهٔ کد متناظر با هر نصب‌کننده از یادداشت‌های همان انتشار در دسترس است. مجوز و منبع اجزای همراه در سند زیر آمده است.

[مجوز آوانویس](LICENSE) · [مجوزها و منبع اجزای همراه](THIRD_PARTY_NOTICES.md) · [راهنمای ساخت](README_FA.md)
