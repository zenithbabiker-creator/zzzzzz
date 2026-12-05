# عقد API الفعلي المطبق في تطبيق Android (`employee-android/`)

> **نطاق المراجعة**: مراجعة `READ-ONLY` فقط دون تعديل أي ملف برمجي أو ملف إعدادات. تم استخراج جميع الحقائق الواردة أدناه مباشرةً من ملفات المصدر الفعلية في `employee-android/` (ومقارنتها في البند 9 مع ملفات `central-backend/` الفعلية في مساحة العمل مع الإشارة إلى عدم وجود ملف عقد مركزي مرفق منفصل في الرسالة).

---

## 1. كل Endpoint وطريقة HTTP

تُعرَّف جميع طلبات الشبكة في واجهة Retrofit داخل `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt` (الأسطر `100–132`)، وتُبنى نسبيةً لعنوان `BuildConfig.API_BASE_URL` (المضمون انتهاؤه بشرطة مائلة `/` في `employee-android/app/build.gradle.kts:15,24-28`، وبقيمة افتراضية في وضع `debug` هي `http://10.0.2.2:3001/`).

| # | طريقة HTTP | المسار النسبي (Endpoint) | الغرض | المصادقة المطلوبة (Header) | المصدر |
|---|---|---|---|---|---|
| 1 | `POST` | `api/auth/session-token` | تسجيل دخول الموظف وإصدار `token` و`refreshToken` | بدون `Authorization` | `SyncApiService.kt:101-104` (`requestSessionToken`)، يستدعى من `MainActivity.kt:246-252` |
| 2 | `POST` | `api/auth/refresh` | تجديد/تدوير رمز الوصول عبر `refreshToken` | بدون `Authorization` | `SyncApiService.kt:106-109` (`refreshSessionToken`)، يستدعى من `SyncWorker.kt:591-597` |
| 3 | `POST` | `api/auth/logout` | إبطال جلسة/رموز التحديث عند تسجيل الخروج (Best-effort) | `Authorization: Bearer <accessToken>` | `SyncApiService.kt:111-114` (`logoutSession`)، يستدعى من `MainActivity.kt:306-308` |
| 4 | `POST` | `api/sessions/start` | مزامنة حدث بدء جلسة التتبع (`START`) من الـ Outbox | `Authorization: Bearer <accessToken>` | `SyncApiService.kt:116-120` (`startSession`)، يستدعى من `SyncWorker.kt:451-458` |
| 5 | `POST` | `api/sessions/stop` | مزامنة حدث إنهاء/انقطاع الجلسة (`STOP` / `INTERRUPTED`) | `Authorization: Bearer <accessToken>` | `SyncApiService.kt:122-126` (`stopSession`)، يستدعى من `SyncWorker.kt:463-472` |
| 6 | `POST` | `api/sync/batch` | رفع دفعة نقاط GPS (حتى 100 نقطة/دفعة) | `Authorization: Bearer <accessToken>` | `SyncApiService.kt:128-132` (`uploadBatch`)، يستدعى من `SyncWorker.kt:268,290` |

> **ملاحظة**: لا يطبق تطبيق Android أي طلبات `GET` أو `PUT` أو `DELETE` (لا يستدعي `/api/health` ولا `/api/sessions/:employeeId` ولا `/api/sync/records/:employeeId`).

---

## 2. أسماء حقول JSON وأنواعها لكل طلب واستجابة

لا يستخدم التطبيق أي تعليقات `@SerializedName` في DTOs، لذا يرسل `GsonConverterFactory` ويستقبل أسماء خصائص Kotlin حرفيًا كما هي.

### 2.1 `POST api/auth/session-token`
- **الطلب (`SessionTokenRequestDto`)**:
  - `employeeId`: `String` (غير قابل للـ null؛ محوّل لأحرف كبيرة ومطابق للنمط `^(EMP|AG)-[A-Z0-9-]{1,32}$` في `MainActivity.kt:231-233`)
  - `deviceId`: `String` (غير قابل للـ null؛ محوّل لأحرف كبيرة في `MainActivity.kt:232`)
  - `passcode`: `String` (غير قابل للـ null؛ النص الأصلي عبر HTTPS بدون تجزئة SHA-256 في العميل، `MainActivity.kt:237,250`)
- **الاستجابة المتوقعة عند `2xx` (`SessionTokenResponseDto`)**:
  - `token`: `String` (غير قابل للـ null)
  - `refreshToken`: `String` (غير قابل للـ null)
  - `employeeId`: `String` (غير قابل للـ null)
  - `deviceId`: `String` (غير قابل للـ null)
  - `fullNameEn`: `String?` (اختياري، قيمة افتراضية `null`)
  - `fullNameAr`: `String?` (اختياري، قيمة افتراضية `null`)
  - `expiresAt`: `String` (غير قابل للـ null؛ صيغة ISO-8601 Instant)
  - `refreshExpiresAt`: `String?` (اختياري، قيمة افتراضية `null`)

### 2.2 `POST api/auth/refresh`
- **الطلب (`RefreshTokenRequestDto`)**:
  - `employeeId`: `String`
  - `deviceId`: `String`
  - `refreshToken`: `String`
- **الاستجابة المتوقعة عند `2xx` (`SessionTokenResponseDto`)**: نفس الحقول المذكورة في `2.1`.

### 2.3 `POST api/auth/logout`
- **الطلب**: رأس `Authorization: Bearer <token>` فقط، بدون جسم JSON (`@Body` غير موجود).
- **الاستجابة (`LogoutResponseDto`)**:
  - `ok`: `Boolean`
  - `revoked`: `Int`
  - *(ملاحظة: `MainActivity.kt:306-308` لا يقرأ جسم الاستجابة عند تسجيل الخروج.)*

### 2.4 `POST api/sessions/start`
- **الطلب (`SessionStartRequestDto`)**:
  - `sessionId`: `String` (UUID مولّد محليًا في العميل)
  - `deviceId`: `String`
  - `startedAtIso`: `String` (صيغة ISO-8601 UTC `Z`)
- **الاستجابة (`SessionStartResponseDto`)**:
  - `sessionId`: `String`
  - `status`: `String`
  - `startedAt`: `String`
  - *(ملاحظة: `SyncWorker.kt:522` يفحص `res.isSuccessful` فقط ولا يستهلك خصائص `SessionStartResponseDto`.)*

### 2.5 `POST api/sessions/stop`
- **الطلب (`SessionStopRequestDto`)**:
  - `sessionId`: `String`
  - `endedAtIso`: `String` (صيغة ISO-8601 UTC `Z`)
  - `deviceId`: `String?` (قابل للـ null في الـ DTO لكن `SyncWorker.kt:468` يمرّر دائمًا `event.deviceId`)
  - `startedAtIso`: `String?` (قابل للـ null في الـ DTO لكن `SyncWorker.kt:469` يمرّر دائمًا `event.sessionStartedAtIso`)
  - `status`: `String` (القيمة الافتراضية `"completed"`؛ يرسل `"interrupted"` إذا كان `event.eventType == "INTERRUPTED"` وإلا `"completed"` في `SyncWorker.kt:462`)
- **الاستجابة (`SessionStopResponseDto`)**:
  - `found`: `Boolean`
  - `sessionId`: `String`
  - `status`: `String?`
  - `endedAt`: `String?`
  - *(ملاحظة: `SyncWorker.kt:522` يفحص `res.isSuccessful` فقط ولا يستهلك خصائص `SessionStopResponseDto`.)*

### 2.6 `POST api/sync/batch`
- **الطلب (`BatchSyncPayloadDto`)**:
  - `batchId`: `String` (UUID جديد يُنشأ عند كل محاولة إرسال في `SyncWorker.kt:245`)
  - `records`: `List<LocationUploadDto>` (حتى `BATCH_SIZE = 100` عنصر)
    - حقول كل عنصر `LocationUploadDto`:
      - `recordId`: `String`
      - `sessionId`: `String`
      - `employeeId`: `String`
      - `deviceId`: `String`
      - `latitude`: `Double`
      - `longitude`: `Double`
      - `capturedAtIso`: `String`
      - `capturedAtEpochMs`: `Long`
      - `dateStr`: `String`
      - `hour`: `Int`
      - `minute`: `Int`
      - `second`: `Int`
      - `accuracyMeters`: `Float`
      - `provider`: `String`
      - `batteryPercent`: `Int?` (قابل للـ null)
- **الاستجابة المتوقعة عند `2xx` (`BatchSyncAckDto`)**:
  - `batchId`: `String`
  - `serverReceivedAt`: `String`
  - `acceptedIds`: `List<String>`
  - `duplicateIds`: `List<String>`
  - `totalPersistedForEmployee`: `Int`

### 2.7 استجابات الخطأ (JSON)
يفكك `SyncWorker.parseApiError` (`SyncWorker.kt:57-85`) جسم الخطأ يدويًا عبر `JsonParser` ويتوقع الحقول الاختيارية التالية:
- `code`: `String?` (يُقتطع ويُحوّل إلى `.uppercase()`)
- `error`: `String?` (رسالة الخطأ؛ إذا غابت يستخدم النص الخام حتى 200 حرف أو `"HTTP $httpCode"`)

---

## 3. أسماء DTOs الفعلية

الموجودة في `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt` (الأسطر `14–98`):
1. `SessionTokenRequestDto` (الأسطر `14–18`)
2. `RefreshTokenRequestDto` (الأسطر `20–24`)
3. `SessionTokenResponseDto` (الأسطر `26–35`)
4. `LogoutResponseDto` (الأسطر `37–40`)
5. `SessionStartRequestDto` (الأسطر `42–46`)
6. `SessionStartResponseDto` (الأسطر `48–52`)
7. `SessionStopRequestDto` (الأسطر `54–60`)
8. `SessionStopResponseDto` (الأسطر `62–67`)
9. `BatchSyncPayloadDto` (الأسطر `69–72`)
10. `LocationUploadDto` (الأسطر `74–90`)
11. `BatchSyncAckDto` (الأسطر `92–98`)

بالإضافة إلى بنية داخلية لتحليل الأخطاء في `SyncWorker.kt:52-55`:
- `SyncWorker.ParsedApiError(val code: String?, val message: String)`

*(تنبيه حول الأسماء الداخلية مقابل الشبكة: في كيان Room `LocationRecordEntity` يُسمى حقل البطارية `batteryLevel: Int?` بينما يُرسل على الشبكة في `LocationUploadDto` باسم `batteryPercent: Int?` — `SyncWorker.kt:262`.)*

---

## 4. حقول `capturedAtIso` و`capturedAtEpoch` و`dateStr` و`hour` و`minute` و`second` ووحدات التوقيت

المصدر الفعلي: `GpsTrackingForegroundService.kt:194-214` و`LocationRecordEntity.kt:46-63` و`SyncApiService.kt:81-86` و`SyncWorker.kt:254-259`.

| الحقل في كود Android الفعلي | الاسم المُرسل في JSON | النوع | وحدة / صيغة التوقيت والمنطقة الزمنية | السطر الفعلي |
|---|---|---|---|---|
| `capturedAtIso` | `capturedAtIso` | `String` | صيغة ISO-8601 **بتوقيت UTC** (`DateTimeFormatter.ISO_INSTANT.format(instant)` مثل `2026-11-25T08:15:30.123Z`) | `GpsTrackingForegroundService.kt:205` |
| `capturedAtEpochMs` **(وليس `capturedAtEpoch`)** | `capturedAtEpochMs` | `Long` | **ملّي ثانية منذ Epoch (`ms`)** عبر `instant.toEpochMilli()` (وليس ثوانٍ) | `GpsTrackingForegroundService.kt:206`، `SyncApiService.kt:82` |
| `dateStr` | `dateStr` | `String` | `YYYY-MM-DD` عبر `zoned.toLocalDate().toString()` مستخرجة من **`ZoneId.systemDefault()` (توقيت الجهاز المحلي وليس UTC)** | `GpsTrackingForegroundService.kt:195,207` |
| `hour` | `hour` | `Int` | الساعة `0–23` عبر `zoned.hour` في **`ZoneId.systemDefault()` (توقيت الجهاز المحلي)** | `GpsTrackingForegroundService.kt:208` |
| `minute` | `minute` | `Int` | الدقيقة `0–59` عبر `zoned.minute` في **`ZoneId.systemDefault()` (توقيت الجهاز المحلي)** | `GpsTrackingForegroundService.kt:209` |
| `second` | `second` | `Int` | الثانية `0–59` عبر `zoned.second` في **`ZoneId.systemDefault()` (توقيت الجهاز المحلي)** | `GpsTrackingForegroundService.kt:210` |

> **ملاحظة مهمة**: لا يوجد حقل باسم `capturedAtEpoch` في أي مكان في `employee-android/`؛ الاسم الفعلي في كل من Room وRetrofit DTO هو **`capturedAtEpochMs`** بوحدة **milliseconds**.

---

## 5. حقل بدء الجلسة في طلب `stop` (`startedAtIso` أم `startAtIso`)

- الاسم الفعلي في `SessionStopRequestDto` (`SyncApiService.kt:58`) هو **`startedAtIso`** (`val startedAtIso: String? = null`)، **وليس `startAtIso`**.
- يمرّر `SyncWorker.kt:469` القيمة `startedAtIso = event.sessionStartedAtIso`.
- تُنشأ قيمة `sessionStartedAtIso` داخل `TrackingDao.kt:146,378` عبر `Instant.ofEpochMilli(existing.startedAtEpochMs).toString()` بصيغة ISO-8601 UTC (`Z`).

---

## 6. سلوك `SyncWorker` لكل HTTP status و`error code`

### 6.1 بوابة إيقاف الصف قبل أي اتصال شبكي (`SyncWorker.kt:97-135`)
1. إذا كانت حالة `sync_queue_state.pause_type == "CONFIGURATION"`:
   - يفك الحظر تلقائيًا فقط إذا تغيّر `BuildConfig.VERSION_CODE` أو `BuildConfig.API_BASE_URL` أو كان `forceUserRecovery == true`.
   - وإلا يُرجع `Result.failure()` فورًا دون إرسال **أي** طلب HTTP.
2. إذا كانت حالة `sync_queue_state.pause_type == "AUTH"`:
   - يظل متوقفًا (`Result.failure()` مع **0 طلبات HTTP**) إلا إذا كان `forceUserRecovery == true` مع وجود جلسة صالحة أو كون `httpStatus == 403`.
3. إذا غابت الجلسة المخزنة في `SecureAuthStore` أو اختلفت `employeeId`:
   - يستدعي `dao.pauseQueueForAuth(..., httpStatus = 401, errorCode = "AUTH_REQUIRED", markAllUnsynced = true)` ويُرجع `Result.failure()`.

### 6.2 معالجة الاستجابات والرموز داخل `uploadLocationSlice` (`SyncWorker.kt:268-435`) و`syncSessionOutboxEvent` (`449-581`)

| HTTP Status | `code` في JSON | السلوك على دفعة GPS (`uploadLocationSlice`) | السلوك على أحداث Outbox (`syncSessionOutboxEvent`) | النتيجة المُرجعة من Worker |
|---|---|---|---|---|
| `2xx` (مع جسم غير null للدفعة) | — | يحدّث `acceptedIds + duplicateIds` إلى `SYNCED`. إذا وُجدت معرفات منقوصة (`omittedIds`) تتحوّل إلى `RETRYABLE_FAILED` | يحدّث الحدث إلى `SYNCED` | `CompletedOrIsolated` / `Synced` (أو `Result.retry()` عند نقص الإقرار الجزئي) |
| `401` (ابتدائي) | أي قيمة | إذا غاب `refreshToken`: `pauseQueueForAuth(401)` + `markReauthRequired` + فشل. وإلا يحاول `refreshAccessToken` مرة واحدة ويعيد الطلب | نفس السلوك بالضبط | `Result.failure()` إذا انتهت صلاحية التحديث، أو `Result.retry()` إذا تعثر التحديث مؤقتًا |
| `401` (بعد فشل/تكرار التحديث) أو أي حالة غير `403` مع `code == "AUTH_REQUIRED"` | `AUTH_REQUIRED` أو أي قيمة مع `401` | `pauseQueueForAuth(..., httpStatus = code)` (`BLOCKED_AUTH`) + `authStore.markReauthRequired` (مسح التوكنات مع حفظ الهوية) | نفس السلوك بالضبط | `Result.failure()` |
| `403` | أي قيمة (مثل `AUTH_REQUIRED`) | `pauseQueueForAuth(..., httpStatus = 403)` (`BLOCKED_AUTH`) **مع الإبقاء على التوكنات في `SecureAuthStore` دون مسحها** | نفس السلوك بالضبط | `Result.failure()` |
| `400` | `INVALID_RECORD` | **تقسيم ثنائي (Binary bisection)** للدفعة حتى `slice.size == 1`؛ السجل الفاسد وحده يصبح `PERMANENT_FAILED` وتستمر السجلات الصالحة بالمزامنة | — *(غير مستخدم للـ Outbox؛ يقع في فرع `code == 400` أدناه -> `BLOCKED_CONFIGURATION`)* | يكتمل بـ `Result.failure()` إذا عُزل سجل فاسد واحد على الأقل |
| أي حالة (غير 401/403) | `SESSION_INVALID` | يقع في فرع `400`/`404` إن كانت حالته 400/404، أو `RETRYABLE_FAILED` إن كان غير ذلك | يعزل **حدث الجلسة هذا فقط** كـ `PERMANENT_FAILED` وتستمر بقية الأحداث | `Result.failure()` في نهاية `doWork()` |
| `400` (بدون `INVALID_RECORD`) أو `404` أو `INVALID_BATCH` أو `UNKNOWN_ENDPOINT` | `INVALID_BATCH` / `UNKNOWN_ENDPOINT` / فارغ | **بدون تقسيم ثنائي**؛ `pauseQueueForConfiguration` -> `BLOCKED_CONFIGURATION` + إيقاف الصف مع حفظ `VERSION_CODE` و`API_BASE_URL` | `pauseQueueForConfiguration` -> `BLOCKED_CONFIGURATION` + إيقاف الصف | `Result.failure()` |
| `5xx` / `429` / استثناء شبكة (`IOException` وغيرها) | أي قيمة | يحدّث الدفعة إلى `RETRYABLE_FAILED` مع زيادة `retry_count` | يحدّث الحدث إلى `RETRYABLE_FAILED` مع زيادة `retry_count` | `Result.retry()` (مع Backoff أسي من `WorkManager`) |

*(ملاحظة `MainActivity.onSignIn` عند تسجيل الدخول `290–296`: يعالج `401`, `403`, `429`, انقطاع الشبكة `null`, ويعرض `"Authentication error (${response.code()})"` لأي حالة أخرى مثل `400` أو `500`.)*

---

## 7. كيفية التعامل مع `acceptedIds` و`duplicateIds` و`rejectedRecords`

- **`acceptedIds` و`duplicateIds`** (`SyncWorker.kt:317-324`):
  - يدمجهما العميل دون تفرقة: `val confirmedIds = (body.acceptedIds + body.duplicateIds).distinct()`
  - يستدعي `dao.markBatchSynced(employeeId, confirmedIds, body.serverReceivedAt)` ليصبح كلاهما `SyncStatus.SYNCED`.
- **السجلات غير المذكورة في أي من القائمتين (`omittedIds`)** (`SyncWorker.kt:327-336`):
  - تحوّل فورًا إلى `RETRYABLE_FAILED` عبر `dao.markBatchRetryableFailed` برسالة `"Partial ACK: ..."` ويعيد العامل `Result.retry()`.
- **`rejectedRecords`**:
  - **غير موجود إطلاقًا** في `BatchSyncAckDto` (`SyncApiService.kt:92-98`) ولا في `SyncWorker.kt`.
  - لا يدعم تطبيق Android حاليًا استلام قائمة `rejectedRecords` داخل استجابة `2xx`؛ بل يعتمد حصريًا على استجابة `HTTP 400` مع `code == "INVALID_RECORD"` لتشغيل التقسيم الثنائي وعزل السجل المرفوض كـ `PERMANENT_FAILED`.
  - **تحذير مهم**: إذا أرجع خادم ما استجابة `200 OK` ووضع السجلات الفاشلة داخل `rejectedRecords` دون تضمينها في `acceptedIds`/`duplicateIds`، فسيعتبرها تطبيق Android سجلاتٍ منقوصة (`omittedIds`) ويضعها في `RETRYABLE_FAILED` مع `Result.retry()` مما يسبب إعادة محاولات متكررة!

---

## 8. آلية `refresh token` وإعادة المحاولة

1. **التخزين الآمن** (`SecureAuthStore.kt:25-35,37-72`):
   - تُحفظ `accessToken` و`refreshToken` و`accessExpiresAtMs` (المحسوبة عبر `Instant.parse(expiresAtIso)` مع احتياط `+3600_000L` ms عند فشل التحليل) داخل `EncryptedSharedPreferences` (`agritrack_secure_auth`) بمفتاح Android Keystore (`AES256_GCM`).
2. **التجديد الاستباقي (Proactive Refresh)** (`SyncWorker.kt:138-160`):
   - في بداية `doWork()`، إذا كان المتبقي لصلاحية `accessToken` أقل من دقيقة (`stored.accessExpiresAtMs - System.currentTimeMillis() < 60_000L`)، يستدعي `refreshAccessToken(...)`.
3. **التجديد التفاعلي عند `401` (Reactive Refresh)** (`SyncWorker.kt:269-313, 480-520`):
   - عند أول `HTTP 401` أثناء مزامنة Outbox أو دفعة GPS، يقرأ `refreshToken` من `SecureAuthStore`:
     - إن لم يوجد `refreshToken` -> `pauseQueueForAuth(401)` + `markReauthRequired` + `Result.failure()`.
     - إن وُجد -> يستدعي `POST api/auth/refresh` مرة واحدة؛ عند النجاح يحفظ الرمزين الجديدين عبر `authStore.saveSession(...)` ويعيد تنفيذ نفس الطلب فورًا بالـ `Bearer` الجديد.
4. **معالجة نتائج `refreshAccessToken`** (`SyncWorker.kt:584-618`):
   - **`2xx` + body غير null**: تحديث `SecureAuthStore` بكلا الرمزين الجديدين (`RefreshOutcome.Success`).
   - **`401` أو `403`**: يرجع `RefreshOutcome.AuthExpired` -> يوقف الصف (`BLOCKED_AUTH`, `httpStatus = 401`), يستدعي `authStore.markReauthRequired(...)` لمسح الرموز مع إبقاء `last_employee_id` و`last_device_id` وبيانات Room، ويعيد `Result.failure()`.
   - **أي خطأ آخر (`5xx`/`429`/استثناء شبكة)**: يرجع `RefreshOutcome.RetryableError` -> يُبقي الصفوف كـ `RETRYABLE_FAILED` ويعيد `Result.retry()`.
5. **سياسة إعادة المحاولة (`SyncScheduler.kt:27-75`)**:
   - المزامنة الدورية كل `15` دقيقة (`PeriodicWorkRequestBuilder`) والمزامنة الفورية (`OneTimeWorkRequestBuilder`) تشترطان `NetworkType.CONNECTED` وتستخدمان `BackoffPolicy.EXPONENTIAL` بدءًا من `WorkRequest.MIN_BACKOFF_MILLIS`.

---

## 9. الاختلافات المحتملة عن العقد المركزي المرفق ومقارنة المصدر الفعلي

> **تنبيه**: لم يُرفق ملف عقد مركزي منفصل في نص الطلب الحالي؛ لذلك قورِن العقد الفعلي المستخرج من `employee-android/` مع:
> (أ) النقاط المحتملة للانحراف عن أي عقد مركزي مفترض، و
> (ب) التنفيذ الفعلي في `central-backend/server.ts` و`central-backend/src/repositories/trackingRepository.ts` (دون افتراض صواب أي طرف مسبقًا).

1. **اسم حقل التوقيت بالملّي ثانية (`capturedAtEpochMs` مقابل `capturedAtEpoch`)**:
   - يرسل Android الحقل **`capturedAtEpochMs`** (`Long` بالملّي ثانية)، وهو يطابق `central-backend/server.ts:128`. لكن أي عقد مركزي يطلب `capturedAtEpoch` أو وحدة ثوانٍ سيفشل التحقق (`INVALID_RECORD`).
2. **الحقول الزمنية المحلية (`dateStr`، `hour`، `minute`، `second`) مقابل UTC**:
   - يرسل Android `capturedAtIso` بتوقيت **UTC** (`Z`)، بينما يحسب `dateStr` و`hour` و`minute` و`second` بتوقيت **`ZoneId.systemDefault()` المحلي للجهاز** (`GpsTrackingForegroundService.kt:195,207-210`).
   - `central-backend/server.ts:126-150` يتحقق حاليًا من صحة الصيغة والمدى فقط (`YYYY-MM-DD`, `0..23`, `0..59`) ولا يفرض تطابقها مع UTC، لكن أي عقد مركزي يطابق تلك الحقول مع UTC `capturedAtIso` سيفشل على الأجهزة خارج `UTC+0`.
3. **حقل بدء الجلسة في طلب Stop (`startedAtIso` مقابل `startAtIso`)**:
   - يرسل Android **`startedAtIso`** (`SyncApiService.kt:58`)، وهو يطابق `central-backend/server.ts:437,446`. أي عقد يتوقع `startAtIso` لن يقرأ وقت البداية من Android.
4. **الاعتماد على `HTTP 400 INVALID_RECORD` بدل `rejectedRecords` في `200 OK`**:
   - Android لا يقرأ `rejectedRecords` على الإطلاق (`BatchSyncAckDto` يحتوي `acceptedIds` و`duplicateIds` فقط).
   - يتطابق هذا مع `central-backend/server.ts:527-533` الذي يرد بـ `HTTP 400` + `code: 'INVALID_RECORD'`. لكن أي عقد يعيد `200 OK` مع `rejectedRecords` سيؤدي في Android إلى معاملة السجلات المرفوضة كـ `omittedIds` وإدخالها في حلقة `RETRYABLE_FAILED`.
5. **أكواد الأخطاء الدقيقة (`code`) وسلوك `BLOCKED_CONFIGURATION`**:
   - لا يُشغّل Android التقسيم الثنائي إلا إذا كان `status == 400` **و**`code == "INVALID_RECORD"` تحديدًا؛ ولا يعزل حدث الجلسة كـ `PERMANENT_FAILED` إلا إذا كان `code == "SESSION_INVALID"`. أي `400` أو `404` آخر يوقف صف المزامنة كاملًا كـ `BLOCKED_CONFIGURATION`.
6. **عناصر DTO غير قابلة للـ null في Kotlin**:
   - تتوقع `BatchSyncAckDto` وجود `acceptedIds` و`duplicateIds` و`serverReceivedAt` و`batchId` بقيم غير null، وتتوقع `SessionTokenResponseDto` وجود `token` و`refreshToken` و`employeeId` و`deviceId` و`expiresAt` بقيم غير null (يطابق `central-backend/server.ts:291-300,351-358` و`trackingRepository.ts:369-375`).
7. **إعادة `404` عند `/api/sessions/stop` عندما لا تُمرّر `deviceId` (مقابل إرسال Android الدائم لـ `deviceId`)**:
   - في `SyncWorker.kt:468` يرسل Android `deviceId` و`startedAtIso` دائمًا، لذا يُنشئ الخادم الجلسة أو يحدثها (`trackingRepository.ts:261-300`)؛ كما أن جسم استجابة `SessionStartResponseDto` و`SessionStopResponseDto` معرفان في `SyncApiService.kt` لكن `SyncWorker.kt:522` يتجاهل قراءتهما ويكتفي بـ `isSuccessful`.
8. **عدم استخدام نقاط النهاية الإضافية في الخادم**:
   - الخادم يوفّر `GET /api/health` و`GET /api/sessions/:employeeId` و`GET /api/sync/records/:employeeId` (`central-backend/server.ts:184,467,572`)، وهي غير مستخدمة في `employee-android/`.
9. **اختلاف اسم حقل البطارية الداخلي عن حقل الشبكة**:
   - داخل قاعدة البيانات المحلية في Android يُسمى `batteryLevel` / `battery_level` (`LocationRecordEntity.kt:70-71`)، وعند التحويل لـ JSON في `SyncWorker.kt:262` يُرسل باسم `batteryPercent` (يطابق الخادم في `central-backend/server.ts:161`).
