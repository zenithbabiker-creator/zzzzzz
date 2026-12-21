# AgriTrack — Phase 5.5-B
# Employee Android Integration Readiness Audit Report

**Target Workspace:** `employee-android/` (Employee Android App ONLY)  
**Audit Mode:** STRICT READ-ONLY (Zero code, test, Gradle, dependency, config, schema, or workflow changes)  
**Report Path:** `ANDROID_PHASE_5_5_B_INTEGRATION_READINESS_REPORT.md`  
**Audit Date:** 2026-12-20  
**Feature Flags Observed (Unchanged):**
- `ENABLE_PARTIAL_ACK_V1 = false` (`employee-android/app/build.gradle.kts:30-37,58`)
- `BACKEND_PARTIAL_ACK_VERIFIED = false` (`employee-android/app/build.gradle.kts:39-46,59`)
- `BATCH_SIZE = 100` (`SyncWorker.kt:723`, `TrackingDao.kt:171`)

---

## 1. Executive Decision

### Verdict: **NOT READY** (for Staging Integration)

While the Employee Android App has a strong offline-durability and ACK-validation core (Room v5 with explicit migrations and no record deletion, `@Transaction` atomic updates, strict `BatchAckValidator`, encrypted token storage, Legacy Mode default flags, and explicit session-gated GPS capture), it is **NOT READY** for staging integration due to:

1. **Confirmed high-severity concurrency & protocol defects** in actual source code (concurrent WorkManager refresh-token replay / overlapping batch processing, ignored `found: false` on `POST /api/sessions/stop`, unhandled `HTTP 413 PAYLOAD_TOO_LARGE`, unhandled `HTTP 409 SESSION_CONFLICT`, and refresh `HTTP 403` clearing tokens).
2. **Unverified build/test execution** (`java`, `javac`, `kotlinc`, `gradle`, and `/opt/android-sdk` are unavailable in this container; **0 of 64** unit tests were executed here).
3. **Unverified cross-contract coordinate key discrepancy** (`latitude`/`longitude` in Android & Phase 5.5-B contract vs `lat`/`lon` noted in the earlier Phase 5.4.2 backend contract) that must be confirmed against the live staging backend before any real batch sync test.

---

## 2. Actual Files and Source Sections Inspected

All files in `employee-android/` (excluding `.gradle/` cache) were verified intact and inspected statically. Zero files outside `employee-android/` were accessed.

### Build, Manifest & Config
- `employee-android/build.gradle.kts` (7 lines)
- `employee-android/settings.gradle.kts` (25 lines)
- `employee-android/gradle.properties` (5 lines)
- `employee-android/gradle/wrapper/gradle-wrapper.properties` (9 lines — Gradle `8.10.2`)
- `employee-android/gradle/libs.versions.toml` (54 lines — AGP `8.7.2`, Kotlin `2.0.21`, KSP `2.0.21-1.0.26`, Room `2.6.1`, WorkManager `2.9.1`, Retrofit `2.11.0`, OkHttp `4.12.0`, `security-crypto:1.1.0-alpha06`)
- `employee-android/app/build.gradle.kts` (147 lines — API URLs, feature flags, `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, release HTTPS task-graph check)
- `employee-android/app/proguard-rules.pro` (8 lines — DTO and Retrofit keep rules)
- `employee-android/app/src/main/AndroidManifest.xml` (49 lines — permissions, `allowBackup="false"`, `WorkManagerInitializer` removal, foreground location service)
- `employee-android/app/src/main/res/xml/network_security_config.xml` (10 lines — cleartext blocked except `10.0.2.2`, `127.0.0.1`, `localhost`)
- `employee-android/app/src/main/res/values/strings.xml` (25 lines) & `values-ar/strings.xml` (25 lines)

### Production Kotlin Source
- `AgriTrackApplication.kt` (12 lines)
- `MainActivity.kt` (437 lines — boot recovery, auth, logout, permissions, session start/stop, UI state)
- `ui/TrackerScreen.kt` (259 lines — Compose UI, editable `deviceId`, error banners, RTL toggle)
- `service/GpsTrackingForegroundService.kt` (330 lines — explicit foreground GPS capture every `10` min, battery, local calendar fields, `INTERRUPTED` handling)
- `data/remote/SyncApiService.kt` (231 lines — all 6 `POST` endpoints, DTOs, Retrofit/OkHttp/Gson builder)
- `data/remote/EmployeeAuthValidator.kt` (57 lines — UUID/`EMP-`/`AG-` validation, separate `employeeId` vs `employeeCode` mapping)
- `data/remote/SyncCapabilities.kt` (37 lines — capability header gating)
- `data/local/SecureAuthStore.kt` (137 lines — Keystore `AES256_GCM` `EncryptedSharedPreferences`)
- `data/local/AgriTrackDatabase.kt` (129 lines — Room v5, `MIGRATION_1_2`..`MIGRATION_4_5`, `exportSchema = false`)
- `data/local/dao/TrackingDao.kt` (497 lines — queries, `@Transaction` boundaries, pause/unblock gates, zero `DELETE` statements)
- `data/local/entity/EmployeeAndSessionEntities.kt` (54 lines)
- `data/local/entity/LocationRecordEntity.kt` (94 lines)
- `data/local/entity/SessionEventOutboxEntity.kt` (54 lines)
- `data/local/entity/SyncQueueStateEntity.kt` (40 lines)
- `sync/BatchAckValidator.kt` (136 lines)
- `sync/SyncScheduler.kt` (87 lines)
- `sync/SyncWorker.kt` (726 lines)

### Unit Test Files (Static Inspection Only — Not Executed)
- `app/src/test/java/com/agritrack/field/data/remote/AuthAndSessionContractTest.kt` (164 lines, 8 `@Test` methods)
- `app/src/test/java/com/agritrack/field/data/remote/BatchSyncAckDtoTest.kt` (201 lines, 7 `@Test` methods)
- `app/src/test/java/com/agritrack/field/sync/BatchAckValidatorTest.kt` (317 lines, 13 `@Test` methods)
- `app/src/test/java/com/agritrack/field/data/local/RoomMigrationAndDaoTest.kt` (372 lines, 3 `@Test` methods)
- `app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` (1,080 lines, 33 `@Test` methods)

### Not Inspected
- `employee-android/README.md`, `values/themes.xml`, `gradlew`, `gradlew.bat`, `gradle-wrapper.jar`
- Central Backend and Admin Dashboard workspaces (strictly excluded)

---

## 3. Authentication Findings

### 3.1 Token Storage & Lifecycle
- **At-rest encryption:** `SecureAuthStore.kt:43-53` uses Android Keystore `MasterKey` (`AES256_GCM`) + `EncryptedSharedPreferences` (`AES256_SIV` keys, `AES256_GCM` values). `android:allowBackup="false"` (`AndroidManifest.xml:15`).
- **Release logging:** `HttpLoggingInterceptor.Level.NONE` in release (`BASIC` in debug) with `redactHeader("Authorization")` (`SyncApiService.kt:206-213`).
- **Dependency risk:** Uses `androidx.security:security-crypto:1.1.0-alpha06` (`gradle/libs.versions.toml:15`).
- **Expiry parse fallback:** `SecureAuthStore.kt:62-63` falls back to `System.currentTimeMillis() + 3600_000L` ms if `Instant.parse(expiresAtIso)` fails.
- **UI copy minor note:** `strings.xml:6` / `values-ar/strings.xml:6` still display `"Passcode"` / `"رمز الدخول"` (and `TrackerScreen.kt:55,91,126,128` uses `passcode`), though wire JSON properly serializes `"password"` (`SyncApiService.kt:20-21`).

### 3.2 Refresh Token Rotation & Concurrency
- **No OkHttp `Authenticator` or auth `Interceptor`:** `SyncApiService.create` (`SyncApiService.kt:205-228`) passes bearer tokens manually via `@Header("Authorization")`; refresh happens imperatively in `SyncWorker.kt:157-179,297-345,578-618,682-716`.
- **DEFECT — Concurrent refresh-token replay race (HIGH):** `SyncScheduler.kt:42-46,71-75,84-85` enqueues two **distinct** unique WorkManager names per employee (`agritrack_periodic_sync_$employeeId` and `agritrack_immediate_sync_$employeeId`). There is **no** mutex, lock, or shared coordinator around `refreshAccessToken()`. If both workers run concurrently while the access token is expired or within `< 60_000L` ms of expiry, both read the same `stored.refreshToken` and send parallel `POST /api/auth/refresh` requests, reusing a rotated token.
- **DEFECT — `inputData` `deviceId` used on refresh (MEDIUM):** `SyncWorker.kt:159,315,592,692` sends WorkManager `inputData`'s `deviceId` instead of `stored.deviceId`.
- **DEFECT — Unchecked identity & Gson nullability on refresh response (MEDIUM):** `SyncWorker.kt:697-705` persists `body.employeeId`, `body.deviceId`, `body.token`, `body.refreshToken`, and `body.expiresAt` without checking equality against active employee/device or guarding against Gson-injected nulls into non-null Kotlin `String` properties (`SyncApiService.kt:35-43,51`).

### 3.3 Logout & Token Invalidation
- `MainActivity.kt:293-312` calls `POST /api/auth/logout` with `Authorization: Bearer <token>` and empty body **fire-and-forget** on `Dispatchers.IO`, immediately cancels WorkManager sync, and calls `authStore.clear()` without awaiting the HTTP response.
- If the device is offline or the token is expired (`401`), the backend revocation result is silently ignored and local tokens plus `last_employee_id`, `last_device_id`, and `reauth_reason` are wiped (`SecureAuthStore.kt:121-123`).
- Sign-out button is hidden/guarded while `activeSession != null` (`MainActivity.kt:294`, `TrackerScreen.kt:69`).

### 3.4 `401` vs `403` Handling
- **Batch upload (`SyncWorker.kt:297-345,408-434`) & Session outbox (`SyncWorker.kt:578-618,628-649`):**
  - `401`: Attempts one token refresh; on `AuthExpired` or missing refresh token, pauses queue as `PAUSE_AUTH` (`BLOCKED_AUTH`) and calls `markReauthRequired` (clearing tokens while retaining non-secret `last_*` metadata and all Room records).
  - `403`: Pauses queue as `PAUSE_AUTH` (`BLOCKED_AUTH`) and **preserves tokens**.
- **DEFECT — Inconsistent `403` on token refresh (`SyncWorker.kt:706-707`):** `refreshAccessToken()` treats `403` identically to `401` (`RefreshOutcome.AuthExpired`), triggering `markReauthRequired` (clearing tokens at `lines 171,337,614`) even for policy/device/account `403` responses.
- **Note on `AUTH_REQUIRED` code:** `parsedErr.code == "AUTH_REQUIRED" || code == 401` (`SyncWorker.kt:419,638`) clears tokens even if paired with a non-401 HTTP code.

---

## 4. Room / Outbox Integrity Findings

- **Schema & Migrations (`AgriTrackDatabase.kt:30-127`):** Room v5 with 5 entities (`employees`, `tracking_sessions`, `location_records`, `session_events_outbox`, `sync_queue_state`), explicit `MIGRATION_1_2` through `MIGRATION_4_5`, and **no** `fallbackToDestructiveMigration()`. Minor gap: `exportSchema = false` (`:39`).
- **No-Delete Invariant:** Zero `DELETE FROM location_records` or `DELETE FROM session_events_outbox` queries exist anywhere in `TrackingDao.kt` or `SyncWorker.kt`.
- **Immutable `PERMANENT_FAILED` Protection:** All status-update queries guard `sync_status NOT IN ('SYNCED', 'PERMANENT_FAILED')` (or `!= 'PERMANENT_FAILED'` for `markBatchSynced`), preventing accidental overwrite of rejected records (`TrackingDao.kt:192,203,214,228,304`).
- **Immutable Payload on Retry:** `SyncWorker.kt:270-288` builds `LocationUploadDto` strictly from persisted Room columns (`LocationRecordEntity` is never mutated except sync/retry/rejection metadata).
- **Transaction Boundaries:** `@Transaction` wraps `startSessionTransaction` (`:112`), `stopSessionTransaction` (`:132`), `applyPartialSyncAck` (`:239`), `pauseQueueForAuth` (`:332`), `pauseQueueForConfiguration` (`:368`), `unblockAuthQueue` (`:400`), `unblockConfigurationQueue` (`:416`), and `recoverInterruptedSessionsOnBoot` (`:472`).
- **No Premature `SYNCED` Transition:** Records move to `SYNCED` **only** inside `TrackingDao.applyPartialSyncAck` (`:239-265`) after `BatchAckValidator.validate(...)` returns `Valid` (`SyncWorker.kt:356-388`). If Room throws during persistence, SQLite rolls back atomically and `SyncWorker.kt:523-533` marks records `RETRYABLE_FAILED` and returns `Result.retry()`.
- **Offline Recoverability:** Unsynced batch query selects strictly `sync_status IN ('PENDING', 'RETRYABLE_FAILED')` ordered by `captured_at_epoch_ms ASC LIMIT :batchSize` (`TrackingDao.kt:164-171`). Queue pause gates (`PAUSE_AUTH`, `PAUSE_CONFIGURATION`) persist in `sync_queue_state` across app restarts and block automatic background loops until recovery (`SyncWorker.kt:116-142`).
- **Diagnostic Visibility:** `TrackerScreen.kt:174-215` displays counts for `PENDING`, `SYNCED`, `RETRYABLE_FAILED`, `BLOCKED`, `PERMANENT_FAILED`, pause banner, and `latestSyncError`. However, `last_error` stores raw truncated error bodies up to 200 chars (`SyncWorker.kt:93,102`), which may expose raw backend messages to end users.

---

## 5. Batch Acknowledgement Compatibility

- **Legacy Mode Enforced:** `ENABLE_PARTIAL_ACK_V1 = false` and `BACKEND_PARTIAL_ACK_VERIFIED = false` (`app/build.gradle.kts:30-46,58-59`). `SyncCapabilities.batchCapabilityHeader()` returns `null` (`SyncCapabilities.kt:31-35`), so `X-AgriTrack-Sync-Capabilities` is **omitted**.
- **Release Gate:** Even if `ENABLE_PARTIAL_ACK_V1` were toggled `true`, `SyncCapabilities.isPartialAckV1Enabled()` blocks release builds unless `BACKEND_PARTIAL_ACK_VERIFIED = true` (`SyncCapabilities.kt:25-27`).
- **`batchId` Match Verification:** `BatchAckValidator.kt:29-45` rejects null, blank, or mismatched `batchId` as `InvalidProtocol` (zero Room writes).
- **Coverage, Disjointness & Unknown IDs:**
  - Null or blank items in `acceptedIds` or `duplicateIds` → `InvalidProtocol` (`BatchAckValidator.kt:49-63`).
  - Duplicates within any list or overlaps across `acceptedIds` / `duplicateIds` / `rejectedRecords` → `InvalidProtocol` (`BatchAckValidator.kt:77-102`).
  - Unknown IDs not present in `sentBatchIds` → `InvalidProtocol` (`BatchAckValidator.kt:104-109`).
  - Missing/omitted IDs → placed in `omittedIds`, never marked `SYNCED` or `PERMANENT_FAILED`, updated to `RETRYABLE_FAILED`, and worker returns `Result.retry()` (`BatchAckValidator.kt:111`, `SyncWorker.kt:374-396`).
- **Confirmed Edge-Case Risks:**
  - **Unexpected `rejectedRecords` in Legacy Mode:** Ignored at `BatchAckValidator.kt:73-75`, so those IDs become `omittedIds` and trigger unbounded `RETRYABLE_FAILED` retries (`SyncWorker.kt:390-396`).
  - **No client-side max-retry cap:** `InvalidProtocol` (`SyncWorker.kt:364-371`) and `omittedIds` (`SyncWorker.kt:390-396`) increment `retry_count` and return `Result.retry()` indefinitely (visible via `retryableFailedCount` and `lastSyncError`, mitigated only by WorkManager exponential backoff).
  - **Missing `batchId` in Legacy `200`:** Triggers `InvalidProtocol` retry loop (`BatchAckValidator.kt:35-40`).
  - **Single `UNSUPPORTED_SYNC_CAPABILITY` fallback:** Bounded to one retry preserving exact `batchId` and `sliceIds` (`SyncWorker.kt:435-458`), only active when a capability header was actually sent.

---

## 6. HTTP Error Handling Matrix

| Condition (Backend Contract) | Expected Code | Batch Upload (`SyncWorker.kt:407-519`) | Session Outbox (`SyncWorker.kt:624-672`) | Refresh (`SyncWorker.kt:682-716`) | Endless Retry Risk? | Diagnostic State Visible? |
| --- | --- | --- | --- | --- | --- | --- |
| `400 INVALID_RECORD` | `INVALID_RECORD` | Binary split down to size `1`; isolates single record as `PERMANENT_FAILED` (`:459-498`) | Hits generic `400` → `PAUSE_CONFIGURATION` (`:655-667`) | `RetryableError` (`:708-709`) | No (batch); Yes (refresh) | Yes (`permanentFailedCount` + error) |
| `400 INVALID_BATCH` | `INVALID_BATCH` | Pauses entire queue as `PAUSE_CONFIGURATION` (`:499-513`) | Pauses queue as `PAUSE_CONFIGURATION` (`:655-667`) | `RetryableError` | No (paused) | Yes (pause banner) |
| `400 SESSION_INVALID` | `SESSION_INVALID` | **Not matched** → pauses entire queue as `PAUSE_CONFIGURATION` (`:499-513`) | Isolated as `PERMANENT_FAILED` (`:650-654`) | `RetryableError` | No | Yes (banner / count) |
| `401 AUTH_REQUIRED` / `INVALID_CREDENTIALS` | `AUTH_REQUIRED` / `INVALID_CREDENTIALS` | Refresh once; if fail → `PAUSE_AUTH` + `markReauthRequired` (`:297-345,:419-434`) | Same (`:578-618,:638-649`) | `AuthExpired` → `markReauthRequired` (`:706-707`) | No (paused) | Yes (reauth banner) |
| `403 DEVICE_MISMATCH` / `EMPLOYEE_INACTIVE` / `DEVICE_REVOKED` / `FORBIDDEN` | Generic only | Generic `403` → `PAUSE_AUTH`, **preserves tokens** (`:408-418`); **no code-specific message** | Same (`:628-637`) | **DEFECT:** Clears tokens via `AuthExpired` (`:706-707`) | No (paused) | Partial (generic 403 banner) |
| `409 SESSION_CONFLICT` | **Not handled** | Falls into `else` → `RETRYABLE_FAILED` + `Result.retry()` (`:514-518`) | Falls into `else` → `RETRYABLE_FAILED` + `Result.retry()` (`:668-671`) | `RetryableError` | **YES — unbounded** | Partial (`retryableFailedCount`) |
| `413 PAYLOAD_TOO_LARGE` | **Not handled** | Falls into `else` → `RETRYABLE_FAILED` + `Result.retry()` without splitting (`:514-518`) | Falls into `else` (`:668-671`) | `RetryableError` | **YES — unbounded** | Partial (`retryableFailedCount`) |
| `429 RATE_LIMITED` + `Retry-After` | **Not parsed** | Falls into `else` → `RETRYABLE_FAILED` + WorkManager backoff (`:514-518`); **ignores `Retry-After`** | Same (`:668-671`) | `RetryableError` (ignores `Retry-After`) | Bounded only by backoff (no max cap) | Partial (`retryableFailedCount`) |
| `5xx` & network timeouts | Catch-all | `RETRYABLE_FAILED` + `Result.retry()` (`:514-518,:523-533`); OkHttp timeouts `15s/30s/30s` (`SyncApiService.kt:216-218`) | Same (`:668-671,:676-679`) | `RetryableError` (`:708-715`) | No cap (exponential backoff) | Yes (`retryableFailedCount`) |

*Additional parser note:* `parseApiError()` (`SyncWorker.kt:76-104`) reads JSON `"code"` and `"error"` only; it does not read `"message"`.

---

## 7. Session Lifecycle Findings

- **Explicit Employee-Initiated GPS Only:** `GpsTrackingForegroundService` runs only when started explicitly by employee tap via `MainActivity.kt:313-340,404-435`. Boot recovery (`MainActivity.kt:57-61`) calls `recoverInterruptedSessionsOnBoot` (`TrackingDao.kt:472-495`) to close orphaned `ACTIVE` sessions as `INTERRUPTED` without silently resuming GPS collection.
- **Start/Stop Idempotency & `startedAtIso` Preservation:**
  - `startSessionTransaction` (`TrackingDao.kt:112-130`) persists UUID `sessionId` and original `startedAtIso` in `session_events_outbox`. Both `201` and `200` (`res.isSuccessful`) mark `START` synced (`SyncWorker.kt:620-622`).
  - `stopSessionTransaction` (`TrackingDao.kt:132-159`) persists `sessionStartedAtIso` from the original `TrackingSessionEntity` and always sends `deviceId`, `startedAtIso`, `endAtIso`, and `status` (`completed`/`interrupted`) on `POST /api/sessions/stop` (`SyncWorker.kt:560-569`).
- **DEFECT — `found: false` Ignored (HIGH):** `SessionStopResponseDto` defines `val found: Boolean` (`SyncApiService.kt:94-103`), yet `SyncWorker.kt:561-572,620-622` discards the parsed body and calls `dao.markSessionEventSynced()` on any `2xx` response. An `HTTP 200 { "found": false }` response is silently treated as synced.
- **Ignored `SessionStartResponseDto` Body:** `SyncWorker.kt:548-558,620-622` discards `status`/`startedAt` on start, so late/duplicate starts cannot detect an already-closed server session.
- **DEFECT — No Local Duplicate Active Session Guard (MEDIUM):** `MainActivity.kt:404-435` (`startEmployeeTrackingSession`) inserts a new `ACTIVE` `TrackingSessionEntity` without verifying whether an `ACTIVE` session already exists locally.
- **Login Overwrites `employees.session_status` (LOW–MEDIUM):** `MainActivity.kt:269` uses `OnConflictStrategy.REPLACE` with hardcoded `sessionStatus = "IDLE"` (`EmployeeAuthValidator.kt:54`).
- **Foreground Service Termination Gaps (LOW–MEDIUM):**
  - Missing permission on `ACTION_START` (`GpsTrackingForegroundService.kt:57-70`), `SecurityException` in `startForeground` (`:85-98`), and `SecurityException` during capture (`:221-235`) close the session as `INTERRUPTED` **without** calling `SyncScheduler.triggerImmediateSyncOnConnect(...)` (unlike `:161`).
  - Notification `ACTION_STOP` intent (`GpsTrackingForegroundService.kt:287-291`) omits `EXTRA_DEVICE_ID` (mitigated by `sess?.deviceId` fallback at `:120`).
  - Capture exceptions (`:235-237`) are swallowed silently until the next 10-minute cycle.
- **Outbox Phase Coupling:** `SyncWorker.kt:184-247` executes Phase 2 & 3 even if Phase 1 `START` fails permanently (`SESSION_INVALID`), and any Phase 2 `WorkerAbort` delays Phase 3 (`STOP`/`INTERRUPTED`) until Phase 2 clears.

---

## 8. WorkManager Concurrency Findings

- **Constraints & Backoff (`SyncScheduler.kt:18-76`):** Both periodic (15 min) and immediate one-time workers require `NetworkType.CONNECTED` and use `BackoffPolicy.EXPONENTIAL` starting at `WorkRequest.MIN_BACKOFF_MILLIS`.
- **DEFECT — Two Independent Unique Work Names Per Employee (HIGH):**
  - Periodic queue: `agritrack_periodic_sync_$employeeId` (`ExistingPeriodicWorkPolicy.KEEP`, `SyncScheduler.kt:42-46,84`)
  - Immediate queue: `agritrack_immediate_sync_$employeeId` (`APPEND_OR_REPLACE` or `REPLACE` when `forceUserRecovery = true`, `SyncScheduler.kt:71-75,85`)
- **Consequences:**
  1. **Duplicate outbox processing:** Both workers can run simultaneously, read the exact same `PENDING` rows from `getUnsyncedBatch()` (`TrackingDao.kt:164-171`), and transmit duplicate batches (relies entirely on backend idempotency).
  2. **Refresh-token replay race:** Both workers can read the same `stored.refreshToken` and fire concurrent `POST /api/auth/refresh` requests, risking replay-detection revocation.
  3. **Forced replacement race:** `forceUserRecovery = true` uses `ExistingWorkPolicy.REPLACE` only on the immediate queue, leaving any running periodic worker active.

---

## 9. API Payload Compatibility Matrix

### 9.1 `POST /api/sync/batch` — `LocationUploadDto` (`SyncApiService.kt:112-143`)

| Field (Phase 5.5-B Prompt) | Android `@SerializedName` | Kotlin Type / Nullability | Source & Units | Status vs Phase 5.5-B | Cross-Audit Risk Note |
| --- | --- | --- | --- | --- | --- |
| `employeeId` | `employeeId` | `String` (non-null) | Canonical `employeeId` from login (`EmployeeAuthValidator.kt:36,48`) | `COMPATIBLE` | Verify backend expects canonical UUID vs `employeeCode` |
| `deviceId` | `deviceId` | `String` (non-null) | Session `deviceId` (editable/uppercased at login) | `COMPATIBLE` | — |
| `sessionId` | `sessionId` | `String` (non-null) | Session UUID | `COMPATIBLE` | — |
| `recordId` | `recordId` | `String` (non-null) | Record UUID (`UUID.randomUUID()`) | `COMPATIBLE` | — |
| `latitude` | `latitude` | `Double` (non-null) | `location.latitude` (`:121-122`) | `COMPATIBLE` (vs 5.5-B list) | **UNVERIFIED RISK:** Earlier Phase 5.4.2 backend contract listed `lat` without alias! Must verify on staging. |
| `longitude` | `longitude` | `Double` (non-null) | `location.longitude` (`:123-124`) | `COMPATIBLE` (vs 5.5-B list) | **UNVERIFIED RISK:** Earlier Phase 5.4.2 backend contract listed `lon` without alias! Must verify on staging. |
| `capturedAtIso` | `capturedAtIso` | `String` (non-null) | UTC `DateTimeFormatter.ISO_INSTANT` (`GpsTrackingForegroundService.kt:205`) | `COMPATIBLE` | — |
| `capturedAtEpochMs` | `capturedAtEpochMs` | `Long` (non-null) | `instant.toEpochMilli()` (milliseconds, `> 1e12`) | `COMPATIBLE` | — |
| `dateStr` | `dateStr` | `String` (non-null) | Device local `ZoneId.systemDefault().toLocalDate()` (`:195,207`) | `PARTIALLY COMPATIBLE` | Unverified if backend compares against UTC |
| `hour` | `hour` | `Int` (non-null) | Device local hour (`0..23`) (`:208`) | `PARTIALLY COMPATIBLE` | Unverified if backend compares against UTC |
| `minute` | `minute` | `Int` (non-null) | Device local minute (`0..59`) (`:209`) | `PARTIALLY COMPATIBLE` | Unverified if backend compares against UTC |
| `second` | `second` | `Int` (non-null) | Device local second (`0..59`) (`:210`) | `PARTIALLY COMPATIBLE` | Unverified if backend compares against UTC |
| `accuracyMeters` | `accuracyMeters` | `Float` (non-null) | `location.accuracy` (`0.0f` if unavailable) (`:211`) | `COMPATIBLE` | Confirm `0.0` accepted by backend |
| `provider` | `provider` | `String` (non-null) | `location.provider ?: "fused"` (`:212`) | `COMPATIBLE` | — |
| `batteryPercent` | `batteryPercent` | `Int?` (nullable) | `BatteryManager` capacity `0..100`, else `null` (`:256-260`) | `COMPATIBLE` | Default Gson omits `null` fields when serializing |

### 9.2 Other Request DTOs

- **Login (`SessionTokenRequestDto`, `SyncApiService.kt:15-22`):** `employeeId`, `deviceId`, `password` (matches contract; `EmployeeAuthValidator.kt:11-29` limits non-UUID input to `^(EMP|AG)-[A-Z0-9-]{1,32}$` uppercased).
- **Refresh (`RefreshTokenRequestDto`, `SyncApiService.kt:24-31`):** `employeeId`, `deviceId`, `refreshToken` (uses `inputData` `deviceId` instead of `stored.deviceId`).
- **Start (`SessionStartRequestDto`, `SyncApiService.kt:63-70`):** `sessionId`, `deviceId`, `startedAtIso`.
- **Stop (`SessionStopRequestDto`, `SyncApiService.kt:81-92`):** `sessionId`, `endAtIso`, `deviceId?`, `startedAtIso?`, `status` (defaults `"completed"`, sends `"interrupted"` for `INTERRUPTED` events).
- **Batch Wrapper (`BatchSyncPayloadDto`, `SyncApiService.kt:105-110`):** `batchId`, `records` (`1..100`).

---

## 10. Confirmed Defects vs Unverified Risks

### Confirmed Code Defects (Verified Directly in Android Source)
1. **HIGH — Concurrent WorkManager sync & refresh-token replay race** (`SyncScheduler.kt:42-46,71-75`, `SyncWorker.kt:157-179,689-705`).
2. **HIGH — `found: false` ignored on `POST /api/sessions/stop`** (`SyncApiService.kt:94-103`, `SyncWorker.kt:561-572,620-622`).
3. **HIGH — Missing `HTTP 413 PAYLOAD_TOO_LARGE` handling & payload byte-size guard** (`SyncWorker.kt:407-519` → infinite `RETRYABLE_FAILED` loop).
4. **HIGH — Missing `HTTP 409 SESSION_CONFLICT` handling** (`SyncWorker.kt:407-519,624-672` → infinite `RETRYABLE_FAILED` loop).
5. **MEDIUM — Refresh `HTTP 403` clears tokens** (`SyncWorker.kt:706-707`), contradicting batch/outbox `403`.
6. **MEDIUM — Refresh passes `inputData` `deviceId` instead of `stored.deviceId`** (`SyncWorker.kt:159,315,592,692`).
7. **MEDIUM — Refresh does not verify returned identity or Gson nullability** (`SyncWorker.kt:697-705`).
8. **MEDIUM — No `Retry-After` parsing for `HTTP 429` & no max-retry cap on `InvalidProtocol`/`omittedIds`/`409`/`413`/`429`/`5xx`** (`SyncWorker.kt:364-396,514-518`).
9. **MEDIUM — No code-specific handling/UX for `DEVICE_MISMATCH`, `DEVICE_REVOKED`, `EMPLOYEE_INACTIVE`, or batch `SESSION_INVALID`** (`SyncWorker.kt:407-519,624-672`).
10. **MEDIUM — No guard against duplicate local `ACTIVE` session** (`MainActivity.kt:404-435`).
11. **LOW–MEDIUM — Missing immediate sync trigger on permission/`SecurityException` stop paths** (`GpsTrackingForegroundService.kt:57-70,85-98,221-235`).
12. **LOW–MEDIUM — Fire-and-forget logout wipes `authStore` without awaiting server revocation** (`MainActivity.kt:293-312`).
13. **LOW — `strings.xml:6` label still says `"Passcode"`, login lacks `400` copy (`MainActivity.kt:283-289`), `exportSchema = false` (`AgriTrackDatabase.kt:39`), `security-crypto:1.1.0-alpha06` (`libs.versions.toml:15`), `upsertEmployee` resets `session_status` to `"IDLE"` (`MainActivity.kt:269`), raw truncated error body shown in UI (`SyncWorker.kt:93,102`).**

### Unverified Risks (Require Live Staging or CI Toolchain)
1. **CRITICAL — Coordinate key discrepancy across prior contracts:** Phase 5.5-B lists `latitude`/`longitude` (matching Android), whereas Phase 5.4.2 listed `lat`/`lon` without documenting aliases. **Must** confirm against staging backend before field upload tests.
2. **All 64 unit tests unexecuted** in this container (no JDK / Android SDK).
3. **Device-local vs UTC calendar validation** (`dateStr`/`hour`/`minute`/`second`).
4. **Legacy `HTTP 200` invariants** (always echoes `batchId`; never includes `rejectedRecords`).
5. **Exact `LocationUploadDto` JSON serialization** — zero existing unit tests assert its serialized keys.
6. **R8/ProGuard release behavior, HTTPS cert chain, and real-device foreground location service reliability** (untested here).
7. **Error body format** — whether backend always returns `"error"` (vs `"message"`) alongside `"code"`.

---

## 11. Build / Test Execution Evidence and Toolchain Limitations

- **Command executed:** `which java javac kotlinc gradle; ls -la /opt/android-sdk`
- **Actual output:** `NO_JAVA_GRADLE`; `ls: cannot access '/opt/android-sdk': No such file or directory`.
- **Result:**
  - `:app:compileDebugKotlin` — **NOT EXECUTED**
  - `:app:testDebugUnitTest` (64 `@Test` methods across 5 files) — **NOT EXECUTED**
  - `:app:lintDebug` — **NOT EXECUTED**
  - `:app:assembleDebug` — **NOT EXECUTED**
- **Static test gap highlights:** None of the 64 `@Test` methods cover `LocationUploadDto` JSON serialization, `HTTP 413`, `HTTP 409 SESSION_CONFLICT`, `HTTP 200 { found: false }`, refresh `HTTP 403`, concurrent WorkManager refresh replay, `Retry-After`, network read timeout (`SocketPolicy.NO_RESPONSE`), `recoverInterruptedSessionsOnBoot`, or Legacy `200` with unexpected `rejectedRecords`.

---

## 12. Exact Blockers Before Staging Integration

1. **Resolve coordinate key contract (`latitude`/`longitude` vs `lat`/`lon`)** against the actual Central Backend staging endpoint (with a unit test locking the serialized `LocationUploadDto` keys).
2. **Serialize WorkManager sync & guard `refreshAccessToken()`** with a single per-employee work chain + `Mutex` (eliminating concurrent refresh-token replay and duplicate batch uploads).
3. **Inspect `SessionStopResponseDto.found`** in `SyncWorker.kt:560-573,620-622` so `HTTP 200 { found: false }` is never silently marked `SYNCED`.
4. **Add explicit handling for `HTTP 413 PAYLOAD_TOO_LARGE` (bisect + byte check) and `HTTP 409 SESSION_CONFLICT`** so neither enters an infinite retry loop.
5. **Fix refresh `HTTP 403` (preserve tokens) and use `stored.deviceId`**, plus add identity-match check.
6. **Execute CI verification** (`:app:compileDebugKotlin`, `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug`) in a JDK 17 / Android SDK 35 environment and record actual pass results before staging rollout.
7. **Keep Partial ACK flags `false`** (`ENABLE_PARTIAL_ACK_V1 = false`, `BACKEND_PARTIAL_ACK_VERIFIED = false`) during initial Legacy Mode staging integration.

---

## 13. Confirmation of Zero Source / Configuration Changes

This audit was performed in strict **READ-ONLY** mode:
- **Source code, tests, Gradle files, dependencies, manifests, Room schema/migrations, feature flags, workflows, and deployment settings modified:** **NONE (0 files modified).**
- **Central Backend or Admin Dashboard accessed/modified:** **NONE.**
- **Sole file created:** `ANDROID_PHASE_5_5_B_INTEGRATION_READINESS_REPORT.md`.
