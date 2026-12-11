# همسفر (Hamsafar)

اپلیکیشن VPN اندرویدی که تنها اسلات `VpnService` را می‌گیرد و هر **flow** را از پروکسی
SOCKS5 / HTTP CONNECT انتخابی کاربر، مستقیم (`DIRECT`) یا مسدود (`BLOCK`) عبور می‌دهد —
با این تفاوت که **قواعد داخل هر پروکسی** زندگی می‌کنند.

همسفر کلاینت پروتکل پروکسی نیست. فقط **SOCKS5** (با یوزرنیم/پسورد اختیاری) و
**HTTP CONNECT** (با Basic auth اختیاری) را بلد است — حتی پروکسی‌هایی که اپ دیگری روی
`127.0.0.1:PORT` بالا آورده. بدون VLESS/VMess/Trojan/Shadowsocks، بدون NDK، بدون موتور GPL.

English: [`README.md`](README.md)

## امکانات

- یک `VpnService`، TUN کامل، پشتهٔ TCP/IP خالص کاتلین (بدون کد native).
- **هر پروکسی قواعد خودش را دارد:** تنظیمات اتصال + لیست **Include** («این ترافیک را از من
  بفرست») + لیست **Exclude** («هرگز از من نفرست»). شبه‌پروکسی‌های `DIRECT` و `BLOCK` هم با
  همان ویرایشگر؛ یک «اکشن پیش‌فرض» هم برای ترافیکی که به هیچ‌چیز نمی‌خورد.
- شرایط قاعده: پکیج اپ، دامنه / پسوند / کلیدواژه، IP یا CIDR (با پورت یا بازهٔ پورت اختیاری)،
  پورت، TCP/UDP. چسباندن چندخطی = یک entry برای هر خط.
- **اولویت = ترتیب لیست** (drag برای جابه‌جایی). پروکسی وقتی match است که حداقل یک Include
  بخورد و هیچ Exclude نخورد؛ Exclude همیشه بر Include مقدم است. Includeهای سایه‌افتاده
  (shadowed) در UI علامت می‌خورند.
- **Global exclusions** مستقل از هر پروکسی: اپ، IP/CIDR با پورت، دامنه. اپ‌های مستثنا اصلاً
  وارد TUN نمی‌شوند (`addDisallowedApplication`، همان لیست اپ‌های provider)؛ IP/دامنه‌ها در
  router به DIRECT می‌روند. سوئیچ **Bypass LAN / private ranges** (پیش‌فرض روشن) دقیقاً
  رنج‌های مستثنا را نشان می‌دهد.
- **Ping:** reachability (TCP connect، میانهٔ ۳) و تأخیر واقعی از داخل پروکسی (هندشیک + یک
  درخواست HTTP کوچک، میانهٔ ۳)، چیپ رنگی، «Ping all»، مرتب‌سازی بر اساس تأخیر و پینگ خودکار
  هنگام باز شدن لیست (پیش‌فرض خاموش).
- **App picker که همهٔ اپ‌های نصب‌شده را نشان می‌دهد:** `QUERY_ALL_PACKAGES`، سوئیچ نمایش
  اپ‌های سیستمی، جستجو، انتخاب چندگانه، ورود دستی پکیج، و **Permissions check** در اجرای اول
  (رویت پکیج‌ها، مجوز OEM مخصوص MIUI، رضایت VPN، اعلان‌ها، معافیت battery optimization).
- صفحهٔ **Rule overview** (همهٔ قواعد مؤثر به ترتیب ارزیابی) و لاگ تصمیم هر اتصال
  (`decide <ip:port> -> <decision> route=<id> rule=<entryId>`).
- بدون نشتی DNS: استخر fake-DNS (`198.18.0.0/15`) دامنه را نگه می‌دارد و به پروکسی می‌دهد
  (`ATYP_DOMAIN` / `CONNECT host:port`).
- اکشن پیش‌فرض، kill-switch، سوئیچ UDP-over-proxy، انتخاب حالت DNS.
- رابط فارسی و انگلیسی، راست‌به‌چپ.
- بدون تحلیل، بدون ردیابی.

## قواعد چطور ارزیابی می‌شوند

۱) **Global exclusions** (به‌همراه رنج‌های LAN وقتی سوئیچ روشن است) — تطبیق یعنی `DIRECT`،
هیچ پروکسی پرسیده نمی‌شود.
۲) پروکسی‌ها به **ترتیب لیست**: اولین پروکسی‌ای که Include بخورد و Exclude نخورد برنده است.
۳) هیچ‌چیز match نشد → **اکشن پیش‌فرض** (DIRECT یا BLOCK).

Excludeها این‌ها را می‌پذیرند: `1.2.3.4`، `1.2.3.4:443`، `[2001:db8::1]:443`، CIDR با پورت
یا بازهٔ پورت، و دامنه (`example.com` دقیق، `.example.com` پسوند، و کلیدواژه). ورودی با خطای
inline اعتبارسنجی و به‌صورت نرمال‌شده نمایش داده می‌شود.

## ساخت و CI

همه‌چیز (APK، lint، تست) در GitHub Actions ساخته می‌شود — `.github/workflows/ci.yml`.
محلی فقط تست‌های pure-JVM بدون Android SDK:

```
./gradlew :domain:test -Phamsafar.skipApp=true
```

CI روی هر push به `main`: تست دامنه → تست app → Lint → `assembleDebug` → آرتیفکت
`hamsafar-debug-apk`. ریلیز امضاشده روی تگ‌ها — [`docs/RELEASE.md`](docs/RELEASE.md).

## ارتقا از v0.2.x

پروفایل‌ها و قواعد قدیمی در اولین اجرا / ایمپورت JSON مهاجرت می‌شوند: قواعد «پروکسی X» به
Include همان پروکسی (با حفظ ترتیب)، قواعد DIRECT/BLOCK به شبه‌پروکسی‌ها، و اپ‌های provider به
global app exclusions. **قبل از ارتقا بکاپ بگیرید** (Settings → Export) — مهاجرت تست واحد دارد
ولی روی دستگاه قابل تست نبوده.

## محدودیت‌های شناخته‌شده

- قواعد per-app نیاز به اندروید ۱۰+ دارد (`getConnectionOwnerUid`).
- اپ‌های work profile / Secure Folder / Dual Messenger با user id دیگری اجرا می‌شوند؛ ممکن
  است در لیست دیده شوند ولی انتخاب per-app برایشان تضمینی نیست.
- پنجرهٔ دریافت TCP حدود ۶۴KB (بدون window scaling) — سرعت روی پروکسی‌های دور محدود است.
- بسته‌های IP تکه‌تکه drop می‌شوند؛ ICMP نداریم.
- IPv6 داخل TUN می‌رود و drop می‌شود مگر مسیر بتواند حملش کند؛ QUIC (UDP 443) فقط با
  UDP-over-proxy تونل می‌شود، وگرنه بلاک و کلاینت به TCP برمی‌گردد.
- همیشه فقط یک VPN — اندروید یک `VpnService` می‌دهد.

## مجوز

Apache License 2.0 — [`LICENSE`](LICENSE) و [`NOTICE`](NOTICE). پشتهٔ TCP/IP از
[xVanTuring/free-proxy](https://github.com/xVanTuring/free-proxy) (Apache-2.0) اقتباس شده.
