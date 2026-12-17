# دریافت خصوصی گزارش‌های آوانویس

کلاینت گزارش را پس از تأیید همان کاربر به مسیر HTTPS می‌فرستد. دریافت‌کننده فقط فیلدهای فنی تعریف‌شده را می‌پذیرد. گزارش‌ها در پایگاه خصوصی D1 ذخیره می‌شوند. کاربر برای ارسال به حساب گیت‌هاب نیاز ندارد. مسیر HTTP فقط دریافت دارد و خواندن گزارش‌ها از حساب مالک Cloudflare انجام می‌شود.

Worker با نام `avanevis-report-intake` و پایگاه `avanevis-reports` در طرح رایگان راه‌اندازی شده‌اند. پذیرش گزارش جدید به ۱۲۰ مورد در ۲۴ ساعت محدود است و ارسال دوبارهٔ یک شناسه، گزارش را دوباره ذخیره نمی‌کند.

گزارش دستی آوانویس از ۱٫۶٫۳ با کد `manual_report` ثبت می‌شود. نظرات و پیشنهادات از ۱٫۶٫۴ با کد `feedback` و فیلد `message` تا سقف ۵۰۰ نویسه ثبت می‌شوند. برای پذیرش هر دو، نسخهٔ فعلی `intake.mjs` را روی Worker مستقر کنید. هر دو نوع گزارش از همان مسیر به همان جدول خصوصی `reports` می‌رسند.

از ۱٫۹٫۱، قالب ۲ حداکثر سه تبدیل اخیر، تبدیل در حال اجرا در صورت وجود و حداکثر ۱۸ رویداد فنی بخش‌های برنامه را در `details` نگه می‌دارد. مسیر اجرایی، آزمون انتخاب موتور، زمان‌های مراحل، خطای بازگشت، مصرف حافظه و مشخصات سخت‌افزاری موجود در همان پیش‌نمایش دیده می‌شوند. نام فایل، مسیر، ضبط، متن، شناسهٔ میکروفون و پیام خام خطا جزو قالب نیستند. گزارش دست‌نخورده پس از تأیید ارسال می‌شود. در صورت رد درخواست، همان گزارش محلی برای ذخیره یا تلاش دوباره می‌ماند.

قالب ۲ با استقرار Worker و فایل `diagnostics-schema.json` فعال می‌شود. گزارش‌های قالب ۱ و نظرات همچنان پذیرفته می‌شوند و جدول D1 نیاز به مهاجرت ندارد. `GET /v1/capabilities` نسخه‌های قابل‌پذیرش را بدون ثبت گزارش برمی‌گرداند. برای استقرار از ویرایشگر وب، فایل سنجیده‌شدهٔ تک‌ماژولی را از دستور زیر بسازید.

```powershell
npx esbuild support/intake.mjs --bundle --platform=browser --target=es2022 --format=esm --outfile=tmp/worker.mjs
```

استقرار `025b1716` قالب‌های ۱ و ۲ را روی نشانی موجود فعال کرد. پس از استقرار، پاسخ ۲۰۱ و بازگشت شناسه برای یک گزارش ساختگی کامل در همان صندوق تأیید شد. گزارش آزمایش با نسخهٔ `0.0.0` قابل تشخیص است.

از ۱٫۹٫۷، قالب ۳ افزون بر `details`، آرایهٔ `errors` را با سوابق ثبت‌شدهٔ خطا روی همان دستگاه می‌فرستد. زمان، نسخه، مرحله، نوع خطا و زمینهٔ فنی موجود برای هر مورد در این آرایه می‌آید. پیش‌نمایش، ذخیره و ارسال به یک نسخه از گزارش اشاره می‌کنند. پس از ذخیره یا ارسال موفق، خطاهای داخل همان نسخه از فهرست در انتظار خارج می‌شوند و برای گزارش‌های بعدی در آرشیو محلی می‌مانند. استقرار `df48591f` پذیرش قالب ۳ را به همان صندوق اضافه کرد و با یک گزارش ساختگی `0.0.0` آزموده شد. قالب‌های قدیمی همچنان پذیرفته می‌شوند. سقف ارسال آنلاین قالب ۳ برابر ۵۱۲ کیبی‌بایت است و گزارش‌های بزرگ‌تر را می‌توان کامل در فایل ذخیره کرد.

برای خواندن خطاهای آرشیوشده در گزارش‌های دریافتی، از `json_each(reports.body, '$.errors')` در کنسول D1 استفاده کنید. شناسهٔ هر خطا در `$.id` در چند گزارش یک دستگاه ثابت می‌ماند و برای تشخیص موارد تکراری قابل استفاده است.

از ۱٫۷٫۱، گزارش‌های گرافیک می‌توانند فیلد اختیاری `graphics` داشته باشند. این فیلد شامل وضعیت و مرحلهٔ آزمون، علت دسته‌بندی‌شده، نام کارت NVIDIA، نسخهٔ درایور، حافظهٔ گرافیکی، نوع پردازش و زمان‌های موجود CPU و CUDA است. گزارش خروج غیرمنتظره می‌تواند مرحلهٔ آخر و کد خروج را هم داشته باشد. در گزارش دستی، آخرین سنجش ثبت‌شده یا نتیجهٔ تشخیص اولیه درج می‌شود. گزارش گرافیک فقط داده‌های فنی پیش‌نمایش‌شده را ارسال می‌کند. اگر Worker قدیمی قالب جدید را با پاسخ ۴۰۰ رد کند، کلاینت همان اطلاعات و همان شناسه را در پیام ماشین‌خوان با پیشوند `gpu-diagnostic:` می‌فرستد. در صورت نیاز به رعایت سقف پیام، شمارهٔ خط و نام فایل کد از نسخهٔ فشرده کنار گذاشته می‌شوند. Worker تازه قالب‌های قدیمی را هم می‌پذیرد و جدول D1 به مهاجرت نیاز ندارد.

حذف زمان‌بندی‌شده در استقرار فعلی فعال نیست. فعال‌سازی پاک‌سازی روزانهٔ گزارش‌های قدیمی‌تر از ۳۰ روز به تأیید مالک نیاز دارد.

از پوشهٔ `support` و با حساب مالک، پایگاه را ایجاد کنید. فایل `wrangler.example.toml` را به `wrangler.toml` کپی کنید و شناسهٔ پایگاه را جایگزین کنید.

```powershell
npx wrangler d1 create avanevis-reports
npx wrangler d1 execute avanevis-reports --remote --file schema.sql
npx wrangler deploy
```

نشانی `https://<worker-host>/v1/reports` را برای ساخت بسته به `packaging/build_windows.py --report-url` بدهید. برای آزمون ایزوله می‌توان همان نشانی را با `WHISPER_REPORT_URL` تنظیم کرد. برنامه در نبود نشانی، ذخیرهٔ دستی گزارش را ارائه می‌کند.

مالک می‌تواند آخرین گزارش‌ها را از D1 Dashboard یا با این پرس‌وجو بخواند.

```powershell
npx wrangler d1 execute avanevis-reports --remote --command "SELECT received_at, body FROM reports ORDER BY received_at DESC LIMIT 20;"
```

برای دیدن تبدیل‌ها به‌صورت ردیف‌های جدا، این پرس‌وجو را در کنسول D1 اجرا کنید.

```sql
SELECT reports.received_at,
       json_extract(reports.body, '$.version') AS version,
       json_extract(run.value, '$.at') AS started_at,
       json_extract(run.value, '$.model') AS model,
       json_extract(run.value, '$.input') AS input,
       json_extract(run.value, '$.device') AS device,
       json_extract(run.value, '$.status') AS status,
       json_extract(run.value, '$.elapsed_ms') AS elapsed_ms,
       json_extract(run.value, '$.audio_ms') AS audio_ms,
       json_extract(run.value, '$.attempts') AS attempts
FROM reports, json_each(reports.body, '$.details.conversions') AS run
ORDER BY reports.received_at DESC, run.key
LIMIT 30;
```

برای مرور خطاهای گرافیکی می‌توانید این پرس‌وجو را در کنسول D1 اجرا کنید.

```sql
WITH diagnostics AS (
  SELECT received_at, body,
    CASE
      WHEN json_type(body, '$.graphics') = 'object' THEN body
      WHEN substr(json_extract(body, '$.message'), 1, 15) = 'gpu-diagnostic:'
        THEN substr(json_extract(body, '$.message'), 16)
    END AS details
  FROM reports
)
SELECT received_at,
       json_extract(body, '$.version') AS version,
       json_extract(CASE WHEN json_valid(details) THEN details END, '$.model') AS model,
       json_extract(CASE WHEN json_valid(details) THEN details END, '$.device') AS device,
       json_extract(CASE WHEN json_valid(details) THEN details END, '$.graphics.stage') AS stage,
       json_extract(CASE WHEN json_valid(details) THEN details END, '$.graphics.reason') AS reason,
       json_extract(CASE WHEN json_valid(details) THEN details END, '$.exit_code') AS exit_code
FROM diagnostics
WHERE json_valid(details)
ORDER BY received_at DESC
LIMIT 20;
```
