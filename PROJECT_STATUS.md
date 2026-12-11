# وضعیت آوانویس ۱٫۹٫۴ Pilot

این پیش‌انتشار ویندوز انتخاب شیوا یا گویا برای ضبط زنده، پیش‌نمایش گفتار و ذخیرهٔ متن و WAV در تاریخچه را ارائه می‌دهد. حالت خودکار ضبط گویا از CPU استفاده می‌کند. در حالت اولویت گرافیک، موتور بومی از Direct3D یا CUDA برای محاسبات پشتیبانی‌شده کمک می‌گیرد. [نصب‌کننده و چک‌سام](https://github.com/Ali-Tafakkor/AvaNevis-Downloads/releases/tag/v1.9.4)

<a id="build-and-verify"></a>

## ساخت و راستی‌آزمایی ویندوز x64

از PowerShell در ریشهٔ مخزن، وابستگی‌های پایتون را با `./install.ps1 -SkipModelCheck` آماده کنید. Inno Setup 7 و ترجمهٔ فارسی `Farsi.isl` را در دسترس قرار دهید.

موتور بومی را با `packaging/tinyasr_cuda/build.py` بسازید. گزینهٔ `--source` باید به بازبینی `9511b37225efa610c9b7c7740d735c81f3fd03aa` از TinyASR اشاره کند. مسیرهای کامپایلر Rust 1.100.1 برای Windows x64 GNU و NVRTC از CUDA 12.6 را با `--rustc` و `--nvrtc` بدهید. در صورت نیاز `--linker` را تعیین کنید. پوشهٔ تعیین‌شده با `--output` باید شامل `tinyasr.dll`، `projection.cso`، `projection.ptx` و `projection-sm75.cubin` باشد. [سورس TinyASR](https://github.com/dkaraush/tinyasr/tree/9511b37225efa610c9b7c7740d735c81f3fd03aa)

با جای‌گذاری مسیرهای نمونه، نصب‌کننده و فایل SHA-256 را بسازید. برای ساخت متصل به صندوق گزارش خودتان `--report-url` و نشانی HTTPS صندوق را اضافه کنید.

```powershell
.\.runtime\python.exe -B packaging/build_windows.py --pilot --version 1.9.4 --iscc PATH_TO_ISCC --farsi-messages PATH_TO_FARSI_ISL --tinyasr-native PATH_TO_NATIVE_BUILD --output dist/pilot-1.9.4
.\.runtime\python.exe -B -m unittest discover -s tests -p 'test_*.py'
node --test tests/test_text_scorer.cjs tests/test_support_intake.mjs
```

آزمون نصب و ضبط را با پروفایل ایزوله انجام دهید. [مجوزها و اعلان اجزای همراه](THIRD_PARTY_NOTICES.md) · [راهنمای فارسی](README_FA.md)
