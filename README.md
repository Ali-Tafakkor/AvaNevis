<img src="static/avanevis-icon.png" alt="آیکون آوانویس" width="88" align="right">

# آوانویس | AvaNevis

آوانویس برنامهٔ متن‌باز تبدیل فایل صوتی و ویدیویی به متن است. پس از نصب مدل، تبدیل روی رایانه و به‌صورت آفلاین انجام می‌شود.

## دانلود و شروع

- [انتشارهای آوانویس](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases)
- [نصب‌کنندهٔ ۲٫۰٫۰ ویندوز ۶۴بیتی](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/v2.0.0/AvaNevis-2.0.0-Windows-x64-Setup.exe)
- [یادداشت‌های انتشار و چک‌سام SHA-256](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/v2.0.0)
- [آوانویس ۲٫۰٫۱ آزمایشی برای Ubuntu 24.04 ‏x86-64](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/linux-v2.0.1)
- [آوانویس ۲٫۰٫۱ آزمایشی برای macOS ۱۴ یا جدیدتر، Apple Silicon و Intel](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/macos-v2.0.1)

پس از نصب، از **تنظیمات** مدل پیشنهادی گویا را باز کنید و **دانلود از گیت‌هاب سازنده** را بزنید. گویا برای فارسی و انگلیسی از یک بسته و برای عربی از بستهٔ جداگانه استفاده می‌کند. بعد از آماده‌شدن مدل، فایل‌ها را انتخاب کنید و تبدیل را شروع کنید. [نصب در Ubuntu](packaging/linux/README.md) · [نصب در macOS](packaging/macos/README.md)

پنجرهٔ نسخهٔ ویندوز ۱۰ و ۱۱ ‏x64 از Microsoft Edge WebView2 استفاده می‌کند. در Ubuntu و macOS رابط در مرورگر پیش‌فرض باز می‌شود. برای شروع، ۸ گیگابایت رم و پردازندهٔ چهار هسته‌ای پیشنهاد می‌شود. [راهنمای کاربر و توسعه‌دهنده](README_FA.md) · [امکان‌سنجی قابلیت‌ها در لینوکس و مک](packaging/UNIX_FEASIBILITY_FA.md)

رسا گزینهٔ سبک تبدیل فارسی است و از داخل تنظیمات از هاگینگ‌فیس دریافت می‌شود. گویا و شنوا برای تبدیل در لحظه با میکروفون هم در دسترس‌اند. برای تفکیک فایل فارسی با گویا، بستهٔ «تفکیک گویندگان» را از تنظیمات دریافت کنید و کلید آن را در فرم تبدیل روشن کنید.

## بسته‌های مدل در گیت‌هاب

دکمه‌های **دانلود از گیت‌هاب** فایل‌های زیر را در [انتشار عمومی بسته‌های مدل](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/models) با تگ ثابت `models` جست‌وجو می‌کنند:

| مدل | نام فایل پیوست | وضعیت دانلود از گیت‌هاب |
| --- | --- | --- |
| نوا CT2 | `Nava-CT2-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Nava-CT2-Windows.zip) |
| جیوا v5 CT2 | بخش‌های `Givia-Persian-Turbo-v5-CT2-Windows.zip` | دریافت و نصب از تنظیمات آوانویس |
| جیوا v3 CT2 | `Givia-Persian-Turbo-CT2-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Givia-Persian-Turbo-CT2-Windows.zip) |
| شیوا (شنوا کوچیک ۱٫۰) | `Shenava-Koochik-v1.0-ONNX-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/Shenava-Koochik-v1.0-ONNX-Windows.zip) |
| تفکیک گویندگان | `AvaNevis-Diarization-Windows.zip` | [دانلود مستقیم](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/download/models/AvaNevis-Diarization-Windows.zip) |

آوانویس وضعیت انتشار را هنگام درخواست بررسی می‌کند و قبل از نصب سالم بودن فایل‌های داخل بسته را می‌سنجد. دریافت بسته‌های منتشرشده بدون ورود به گیت‌هاب انجام می‌شود. مدل نوا از هاگینگ‌فیس هم در دسترس است.

[منبع نوا در هاگینگ‌فیس](https://huggingface.co/Nimruz/Nava-ct2) · [منبع جیوا در هاگینگ‌فیس](https://huggingface.co/givia/whisper-large-v3-turbo-persian) · [منبع شیوا در هاگینگ‌فیس](https://huggingface.co/Reza2kn/Shenava-Koochik-v1.0-sherpa-onnx)

## کد منبع و مجوز

کد آوانویس با مجوز **GPL-3.0-or-later** منتشر می‌شود. برای ساخت، راهنمای توسعه را ببینید. نسخهٔ کد متناظر با هر نصب‌کننده از یادداشت‌های همان انتشار در دسترس است. مجوز و منبع اجزای همراه در سند زیر آمده است.

[مجوز آوانویس](LICENSE) · [مجوزها و منبع اجزای همراه](THIRD_PARTY_NOTICES.md) · [راهنمای ساخت](README_FA.md)
