# آوانویس آزمایشی برای Ubuntu 24.04

بستهٔ `amd64` برای پردازنده‌های Intel و AMD است. پس از نصب، «آوانویس آزمایشی» را از فهرست برنامه‌ها باز کنید یا `avanevis-pilot` را اجرا کنید. رابط فارسی در مرورگر پیش‌فرض باز می‌شود و برنامه روی همان رایانه کار می‌کند.

```bash
sudo apt install ./avanevis-pilot_1.9.4_amd64.deb
```

مدل‌ها از «تنظیمات» دریافت می‌شوند. پس از آماده‌شدن مدل، تبدیل آفلاین است. برای ضبط زندهٔ شیوا یا گویا، مدل را انتخاب کنید و اجازهٔ میکروفون را در مرورگر بدهید. گویا در این نسخه روی CPU کار می‌کند. صدا و نتیجهٔ نهایی در تاریخچه ذخیره می‌شوند.

تاریخچه، مدل‌ها، گزارش‌ها و تنظیمات در `$XDG_DATA_HOME/avanevis-pilot` یا `~/.local/share/avanevis-pilot` قرار دارند. گزارش فنی را می‌توان به‌صورت فایل ذخیره کرد. برای به‌روزرسانی، فایل `.deb` بعدی را از صفحهٔ انتشار دریافت و نصب کنید.

برای ساخت از سورس، روی Ubuntu 24.04 x86-64 با Python 3.12 از دستورهای زیر استفاده کنید. Git، Rust با پشتیبانی از ویرایش ۲۰۲۴، ابزار ساخت C و `dpkg-deb` لازم‌اند.

```bash
python3 -m venv .venv-linux
.venv-linux/bin/python -m pip install packaging Pillow
.venv-linux/bin/python packaging/linux/build.py --output dist/ubuntu-pilot
```

[سورس متناظر](https://github.com/Ali-Tafakkor/AvaNevis/tree/linux-v1.9.4) · [مجوزها](copyright)
