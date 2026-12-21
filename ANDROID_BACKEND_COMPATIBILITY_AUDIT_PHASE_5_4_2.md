# AgriTrack — Phase 5.4.2
# Android App ↔ Central Backend Compatibility Audit
## Strict Read-Only Engineering Audit

**Target Workspace:** `employee-android/` (Employee Android App ONLY)  
**Report Path:** `ANDROID_BACKEND_COMPATIBILITY_AUDIT_PHASE_5_4_2.md`  
**Audit Date:** 2026-12-19  
**Audit Mode:** Strict Read-Only — **ZERO code, config, Gradle, manifest, Room, DTO, auth, sync, or workflow files modified**  
**Backend Reference:** Supplied Central Backend actual API contract in the Phase 5.4.2 audit mandate (no access to Central Backend or Admin Dashboard workspaces)

---

## 1. Audit Scope and Read-Only Confirmation

- **Workspace Isolation:** This audit inspected **only** the `employee-android/` project in this workspace. Neither the Central Backend workspace nor the Admin Dashboard workspace was accessed, assumed, or modified.
- **Read-Only Confirmation:** Zero existing files were edited, created, deleted, renamed, formatted, committed, or deployed. The sole output of this phase is this report file (`ANDROID_BACKEND_COMPATIBILITY_AUDIT_PHASE_5_4_2.md`).
- **Feature Flags Left Untouched:**
  - `ENABLE_PARTIAL_ACK_V1 = false` (`employee-android/app/build.gradle.kts:30-37,58`)
  - `BACKEND_PARTIAL_ACK_VERIFIED = false` (`employee-android/app/build.gradle.kts:39-46,59`)
- **Batch Size Left Untouched:** `BATCH_SIZE = 100` (`SyncWorker.kt:723`, `TrackingDao.kt:171`).
- **Toolchain Availability:** `java`, `javac`, `kotlinc`, `gradle`, and `/opt/android-sdk` are absent in this container; therefore **no compilation, unit test, lint, or APK build was executed**.

### Files Inspected Directly (Full)

- `employee-android/build.gradle.kts` (7 lines)
- `employee-android/settings.gradle.kts` (25 lines)
- `employee-android/gradle.properties` (5 lines)
- `employee-android/gradle/wrapper/gradle-wrapper.properties` (9 lines)
- `employee-android/gradle/libs.versions.toml` (54 lines)
- `employee-android/app/build.gradle.kts` (147 lines)
- `employee-android/app/proguard-rules.pro` (8 lines)
- `employee-android/app/src/main/AndroidManifest.xml` (49 lines)
- `employee-android/app/src/main/res/xml/network_security_config.xml` (10 lines)
- `employee-android/app/src/main/java/com/agritrack/field/AgriTrackApplication.kt` (12 lines)
- `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt` (437 lines)
- `employee-android/app/src/main/java/com/agritrack/field/ui/TrackerScreen.kt` (259 lines)
- `employee-android/app/src/main/java/com/agritrack/field/service/GpsTrackingForegroundService.kt` (330 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt` (231 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/EmployeeAuthValidator.kt` (57 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncCapabilities.kt` (37 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/AgriTrackDatabase.kt` (129 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt` (137 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/dao/TrackingDao.kt` (497 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/EmployeeAndSessionEntities.kt` (54 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/LocationRecordEntity.kt` (94 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SessionEventOutboxEntity.kt` (54 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SyncQueueStateEntity.kt` (40 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/BatchAckValidator.kt` (136 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncScheduler.kt` (87 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt` (726 lines)
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/AuthAndSessionContractTest.kt` (164 lines)
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/BatchSyncAckDtoTest.kt` (201 lines)
- `employee-android/app/src/test/java/com/agritrack/field/sync/BatchAckValidatorTest.kt` (317 lines)
- `employee-android/app/src/test/java/com/agritrack/field/data/local/RoomMigrationAndDaoTest.kt` (372 lines)
- `employee-android/app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` (1,080 lines)

### Files Not Inspected

- `employee-android/app/src/main/res/values/strings.xml`, `values-ar/strings.xml`, `values/themes.xml`
- `employee-android/README.md`
- `employee-android/gradlew`, `gradlew.bat`, `gradle-wrapper.jar`
- Any files outside `employee-android/`

---

## 2. Actual Android Architecture Discovered

| Layer | Component | Path | Actual Role |
| --- | --- | --- | --- |
| Build & Config | Gradle 8.10.2 / AGP 8.7.2 / Kotlin 2.0.21 / KSP 2.0.21-1.0.26 | `employee-android/gradle/libs.versions.toml:1-20`, `gradle/wrapper/gradle-wrapper.properties:4` | `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, JVM 17 |
| Application | `AgriTrackApplication` | `AgriTrackApplication.kt:6-11` | Implements `Configuration.Provider` for on-demand WorkManager initialization (`AndroidManifest.xml:21-30` removes default `WorkManagerInitializer`) |
| UI / Entry | `MainActivity` + `TrackerScreen` | `MainActivity.kt:43-436`, `TrackerScreen.kt:38-258` | Jetpack Compose single-activity UI; directly handles login, logout, permission checks, session start/stop, and manual sync trigger; runs boot recovery (`recoverInterruptedSessionsOnBoot`) on `onCreate` when service is not running |
| Foreground Service | `GpsTrackingForegroundService` | `GpsTrackingForegroundService.kt:43-329` | `FOREGROUND_SERVICE_LOCATION` service; captures GPS only during explicit `ACTION_START` using `FusedLocationProviderClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)` every `TEN_MINUTES_MS` (`600_000L` ms); inserts directly into Room |
| Local DB | `AgriTrackDatabase` (Room 2.6.1, v5) | `AgriTrackDatabase.kt:30-128` | 5 entities: `employees`, `tracking_sessions`, `location_records`, `session_events_outbox`, `sync_queue_state`; `MIGRATION_1_2`..`MIGRATION_4_5`; no destructive fallback; `exportSchema = false` |
| Secure Auth Store | `SecureAuthStore` | `SecureAuthStore.kt:41-136` | Keystore `AES256_GCM` `MasterKey` + `EncryptedSharedPreferences` (`AES256_SIV` keys / `AES256_GCM` values); uses `androidx.security:security-crypto:1.1.0-alpha06` |
| Remote API | `SyncApiService` (Retrofit 2.11.0 + Gson + OkHttp 4.12.0) | `SyncApiService.kt:169-230` | 6 `POST` endpoints; `connectTimeout(15s)`, `readTimeout(30s)`, `writeTimeout(30s)`; `HttpLoggingInterceptor` (`BASIC` in debug, `NONE` in release, `Authorization` redacted); **no** OkHttp `Authenticator` or auth `Interceptor` |
| Capability Gate | `SyncCapabilities` | `SyncCapabilities.kt:13-36` | Controls `X-AgriTrack-Sync-Capabilities: partial-ack-v1`; defaults `false` and requires `BACKEND_PARTIAL_ACK_VERIFIED = true` for release builds |
| ACK Validator | `BatchAckValidator` | `BatchAckValidator.kt:20-135` | Strict validation of `batchId`, null/blank IDs, cross-list duplicates/overlaps, unexpected IDs, and `omittedIds` |
| Background Sync | `SyncWorker` (`CoroutineWorker`) | `SyncWorker.kt:29-725` | 3-phase sync: (1) `START` outbox events → (2) GPS batches (`BATCH_SIZE = 100`) → (3) `STOP`/`INTERRUPTED` outbox events; enforces `sync_queue_state` pause gate before network calls |
| Sync Scheduler | `SyncScheduler` | `SyncScheduler.kt:16-86` | Schedules two **separate** unique WorkManager queues per employee (`agritrack_periodic_sync_<id>` every 15m and `agritrack_immediate_sync_<id>`), both requiring `NetworkType.CONNECTED` with exponential backoff |

**Key architectural confirmation:** No Firebase, Firestore, or secondary cloud database exists anywhere in `employee-android/`. GPS capture occurs only inside `GpsTrackingForegroundService`, started strictly by explicit employee action (`MainActivity.kt:313-340,404-435`).

---

## 3. Actual Android API Implementation

### 3.1 Base URL & Transport Security

- **Debug `API_BASE_URL`:** Gradle property/env `AGRITRACK_DEBUG_API_URL`, defaulting to `http://10.0.2.2:3001/` (`app/build.gradle.kts:8-15,63-65`).
- **Release `API_BASE_URL`:** Gradle property/env `AGRITRACK_PROD_API_URL` (`app/build.gradle.kts:17-28,66-68`); release task graph fails build if blank, non-`https://`, `.example`, `localhost`, `127.0.0.1`, or `10.0.2.2` (`app/build.gradle.kts:129-146`).
- **Network Security Config:** `cleartextTrafficPermitted="false"` globally; cleartext allowed only for `10.0.2.2`, `127.0.0.1`, and `localhost` (`network_security_config.xml:2-9`).
- **Serialization:** Default `GsonConverterFactory.create()` (`SyncApiService.kt:225`) — no `serializeNulls()`, no custom adapters, no Kotlin nullability enforcement on deserialization.
- **ProGuard/R8:** Full keep rules for `com.agritrack.field.data.remote.**` and `@retrofit2.http.*` methods (`app/proguard-rules.pro:1-7`).

### 3.2 Retrofit Endpoints Defined (`SyncApiService.kt:169-203`)

| HTTP Method & Path | Retrofit Function | Headers | Request DTO | Response DTO |
| --- | --- | --- | --- | --- |
| `POST api/auth/session-token` | `requestSessionToken` (`:170-173`) | None | `SessionTokenRequestDto` (`employeeId`, `deviceId`, `password`) | `SessionTokenResponseDto` |
| `POST api/auth/refresh` | `refreshSessionToken` (`:175-178`) | None | `RefreshTokenRequestDto` (`employeeId`, `deviceId`, `refreshToken`) | `SessionTokenResponseDto` |
| `POST api/auth/logout` | `logoutSession` (`:180-183`) | `Authorization` | None (empty body) | `LogoutResponseDto` (`ok`, `revoked`) |
| `POST api/sessions/start` | `startSession` (`:185-189`) | `Authorization` | `SessionStartRequestDto` (`sessionId`, `deviceId`, `startedAtIso`) | `SessionStartResponseDto` (`sessionId`, `status`, `startedAt`) |
| `POST api/sessions/stop` | `stopSession` (`:191-195`) | `Authorization` | `SessionStopRequestDto` (`sessionId`, `endAtIso`, `deviceId?`, `startedAtIso?`, `status`) | `SessionStopResponseDto` (`found`, `sessionId`, `status?`, `endedAt?`) |
| `POST api/sync/batch` | `uploadBatch` (`:197-202`) | `Authorization`, optional `X-AgriTrack-Sync-Capabilities` | `BatchSyncPayloadDto` (`batchId`, `records: List<LocationUploadDto>`) | `BatchSyncAckDto` |

### 3.3 Exact `LocationUploadDto` JSON Fields (`SyncApiService.kt:112-143`)

| Kotlin Property | `@SerializedName` JSON Key | Kotlin Type | Source Value (`GpsTrackingForegroundService.kt:198-214`, `SyncWorker.kt:271-287`) |
| --- | --- | --- | --- |
| `recordId` | `recordId` | `String` | `UUID.randomUUID().toString()` |
| `sessionId` | `sessionId` | `String` | Active session UUID |
| `employeeId` | `employeeId` | `String` | Canonical signed-in `employeeId` |
| `deviceId` | `deviceId` | `String` | Session `deviceId` |
| **`latitude`** | **`latitude`** | `Double` | `location.latitude` (**MISMATCH vs contract `lat`!**) |
| **`longitude`** | **`longitude`** | `Double` | `location.longitude` (**MISMATCH vs contract `lon`!**) |
| `capturedAtIso` | `capturedAtIso` | `String` | `DateTimeFormatter.ISO_INSTANT.format(instant)` (UTC) |
| `capturedAtEpochMs` | `capturedAtEpochMs` | `Long` | `instant.toEpochMilli()` |
| `dateStr` | `dateStr` | `String` | `instant.atZone(ZoneId.systemDefault()).toLocalDate().toString()` |
| `hour` | `hour` | `Int` | `zoned.hour` (device local timezone) |
| `minute` | `minute` | `Int` | `zoned.minute` (device local timezone) |
| `second` | `second` | `Int` | `zoned.second` (device local timezone) |
| `accuracyMeters` | `accuracyMeters` | `Float` | `location.accuracy` (`0.0f` if unavailable per Android `Location`) |
| `provider` | `provider` | `String` | `location.provider ?: "fused"` |
| `batteryPercent` | `batteryPercent` | `Int?` | `readBatteryPercent()` (`0..100` or `null`, stored in Room `battery_level`) |

### 3.4 Actual Error Parser & Classifier (`SyncWorker.kt:76-104,407-519,624-672,682-716`)

`parseApiError` reads JSON keys `"code"` (trimmed, uppercased) and `"error"` (truncated to 200 chars), defaulting to raw body truncated to 200 chars or `"HTTP $httpCode"`. It does **not** inspect a `"message"` field.

| Context | HTTP / `code` Condition | Actual Android Action | Risk |
| --- | --- | --- | --- |
| `uploadLocationSlice` | `401` (first attempt) | Calls `refreshAccessToken` once; if success, retries batch; if `RetryableError` → `RETRYABLE_FAILED` + `Result.retry()`; if `AuthExpired`/missing RT → `pauseQueueForAuth` + `markReauthRequired` + `Result.failure()` | Refresh uses `inputData` `deviceId` |
| `uploadLocationSlice` | `403` (`:408-418`) | `pauseQueueForAuth` (`PAUSE_AUTH`, `BLOCKED_AUTH`), **preserves tokens**, returns `Result.failure()` | No specific message/flow for `DEVICE_REVOKED`, `DEVICE_MISMATCH`, `EMPLOYEE_INACTIVE` |
| `uploadLocationSlice` | `code == "AUTH_REQUIRED"` or `401` after refresh (`:419-434`) | `pauseQueueForAuth` + `markReauthRequired` (clears tokens), returns `Result.failure()` | `AUTH_REQUIRED` on non-401 status would still clear tokens |
| `uploadLocationSlice` | `400` + `UNSUPPORTED_SYNC_CAPABILITY` with header sent (`:435-458`) | Single fallback retry omitting header, preserving exact `batchId` and `sliceIds` | Safe (only triggers if Partial ACK enabled) |
| `uploadLocationSlice` | `400` + `INVALID_RECORD` (`:459-498`) | Binary split down to size 1; isolates single record as `PERMANENT_FAILED`, retains in Room, calls `onLegacyPermanentFailure()` → final `Result.failure()` | **Catastrophic if triggered by `latitude`/`longitude` vs `lat`/`lon` mismatch!** |
| `uploadLocationSlice` | `400` or `404` or `UNKNOWN_ENDPOINT` or `INVALID_BATCH` (`:499-513`) | `pauseQueueForConfiguration` (`PAUSE_CONFIGURATION`, `BLOCKED_CONFIGURATION`), returns `Result.failure()` | Catches `RECORD_ID_CONFLICT`/`INVALID_COORDINATES`/`INVALID_TIMESTAMP`/`SESSION_INVALID` if HTTP 400 and pauses entire queue |
| `uploadLocationSlice` | `else` (`:514-518`) | `markBatchRetryableFailed` + `Result.retry()` | **Catches `413 PAYLOAD_TOO_LARGE`, `409` (`RECORD_ID_CONFLICT`/`SESSION_CONFLICT`), `422`, `429`, `5xx` with NO max-retry cap!** |
| `syncSessionOutboxEvent` | `403` (`:628-637`) | `pauseQueueForAuth`, preserves tokens, `Result.failure()` | Same generic handling |
| `syncSessionOutboxEvent` | `AUTH_REQUIRED` or `401` after refresh (`:638-649`) | `pauseQueueForAuth` + `markReauthRequired`, `Result.failure()` | Same |
| `syncSessionOutboxEvent` | `SESSION_INVALID` (`:650-654`) | `markSessionEventPermanentFailed`, isolates event, continues worker | Phase 1 failure does not block Phase 2/3 |
| `syncSessionOutboxEvent` | `400`/`404`/`UNKNOWN_ENDPOINT`/`INVALID_BATCH` (`:655-667`) | `pauseQueueForConfiguration`, `Result.failure()` | Blocks entire queue |
| `syncSessionOutboxEvent` | `else` (`:668-671`) | `markSessionEventRetryableFailed`, `Result.retry()` | Unbounded retries |
| `refreshAccessToken` | `401` or `403` (`:706-707`) | Returns `AuthExpired` → `markReauthRequired` (clears tokens!) | **Inconsistent with batch/outbox `403` token preservation!** |
| `refreshAccessToken` | Any other HTTP code / exception (`:708-715`) | Returns `RetryableError` → `Result.retry()` | Includes `400`, `429`, `5xx` |

---

## 4. Backend Contract Reference Used

This audit compared Android strictly against the Central Backend implementation contract supplied in the Phase 5.4.2 mandate:

- **Auth:** `POST /api/auth/session-token` (`employeeId` UUID or exact employee code, `deviceId`, `password`; errors `400`, `401`, `403`, `429`, `500`), `POST /api/auth/refresh` (opaque rotated refresh token; replay detection revokes active sessions for employee/device), `POST /api/auth/logout` (requires valid bearer token; expired returns `401`).
- **Sessions:** `POST /api/sessions/start` (`sessionId`, `deviceId`, `startedAtIso`; `201` new / `200` idempotent existing; single active session not guaranteed), `POST /api/sessions/stop` (`endAtIso`, optional `deviceId`, `startedAtIso`, `status`; missing session can return `HTTP 200` with `found:false`; closed session recovery if `startedAtIso` supplied).
- **GPS Batch:** `POST /api/sync/batch` — fields `recordId`, `sessionId`, `employeeId`, `deviceId`, **`lat`**, **`lon`**, `capturedAtIso`, `capturedAtEpochMs` (legacy alias `capturedAtEpoch`; values `< 1e11` treated as seconds × 1000), `dateStr`, `hour`, `minute`, `second`, `accuracyMeters` (legacy alias `accuracy`), `provider`, `batteryPercent`. Limits: max 500 records, 2 MB JSON body limit.
- **Sync Modes:** Legacy Mode when `X-AgriTrack-Sync-Capabilities` absent (`400 INVALID_RECORD`, transactional rollback, no `rejectedRecords` on success). Partial ACK mode only with exact case-sensitive `X-AgriTrack-Sync-Capabilities: partial-ack-v1`.
- **ACK & Idempotency:** `acceptedIds`, `duplicateIds`, `totalPersistedForEmployee` (lifetime count). Reusing `recordId` with changed normalized payload (including battery/accuracy) causes `RECORD_ID_CONFLICT`.
- **Error Codes:** `AUTH_REQUIRED`, `INVALID_CREDENTIALS`, `FORBIDDEN`, `EMPLOYEE_INACTIVE`, `DEVICE_REVOKED`, `DEVICE_MISMATCH`, `UNSUPPORTED_SYNC_CAPABILITY`, `INVALID_RECORD`, `INVALID_COORDINATES`, `INVALID_TIMESTAMP`, `RECORD_ID_CONFLICT`, `INVALID_BATCH`, `PAYLOAD_TOO_LARGE`, `INVALID_REQUEST`, `SESSION_INVALID`, `SESSION_NOT_OWNED`, `SESSION_CONFLICT`, `EMPLOYEE_CODE_EXISTS`, `NOT_FOUND`, `RATE_LIMITED`, `UNKNOWN_ENDPOINT`, `INTERNAL_ERROR`.

---

## 5. Full Compatibility Matrix

*(Only the 5 mandated statuses are used: `COMPATIBLE`, `INCOMPATIBLE`, `PARTIALLY COMPATIBLE`, `UNVERIFIED`, `NOT IMPLEMENTED`.)*

| # | Area | Backend actual contract | Android actual implementation | Status | Evidence |
| --- | --- | --- | --- | --- | --- |
| 1 | Login request | `POST /api/auth/session-token` with `employeeId` (UUID or exact code, case-sensitive), `deviceId`, `password`; errors `400/401/403/429/500` | Sends `employeeId`, `deviceId`, `password` (`SessionTokenRequestDto`), but regex allows only UUID (lowercased) or `^(EMP\|AG)-[A-Z0-9-]{1,32}$` (uppercased); UI omits dedicated `400` mapping | `PARTIALLY COMPATIBLE` | `SyncApiService.kt:15-22,170-173`, `EmployeeAuthValidator.kt:11-29`, `MainActivity.kt:233-256,283-289` |
| 2 | Login response parsing | Returns access token, refresh token, employee/device identity, expiry | Maps required/optional fields, separates canonical `employeeId` from `employeeCode`; however Gson lacks runtime null checks for non-null Kotlin `String` fields and invalid `expiresAt` silently defaults to `now + 1h` | `PARTIALLY COMPATIBLE` | `SyncApiService.kt:33-54`, `EmployeeAuthValidator.kt:35-56`, `SecureAuthStore.kt:62-63` |
| 3 | Device identity | Tracks/claims unassigned device; enforces status/binding | Editable UI field uppercased (default `AND-DEV-${Build.MODEL.take(6).uppercase()}`); `SyncWorker` passes `inputData` `deviceId` instead of `stored.deviceId` to `/api/auth/refresh` | `PARTIALLY COMPATIBLE` | `MainActivity.kt:69-75,234,274`, `TrackerScreen.kt:117-123`, `SyncWorker.kt:159,315,592,692` |
| 4 | Access token handling | Bearer access token; expired returns `401` | Keystore `AES256_GCM` `EncryptedSharedPreferences`, redacted in release logs, proactive refresh `<60s`, single reactive `401` retry; no OkHttp `Authenticator`; refresh `403` wipes tokens | `PARTIALLY COMPATIBLE` | `SecureAuthStore.kt:43-53`, `SyncApiService.kt:206-213`, `SyncWorker.kt:156-179,297-345,578-618,706-707` |
| 5 | Refresh token rotation | Opaque rotated refresh token; returns new token pair | Replaces stored access & refresh tokens via `authStore.saveSession`; does not verify returned `employeeId`/`deviceId` match requested session or null-guard Gson output | `PARTIALLY COMPATIBLE` | `SyncApiService.kt:24-31,175-178`, `SyncWorker.kt:682-716` |
| 6 | Refresh replay behavior | Reusing a previously rotated refresh token triggers replay protection and can revoke active sessions | No mutex/lock between two separate unique WorkManager queues (`agritrack_periodic_sync_*` and `agritrack_immediate_sync_*`); concurrent workers can send the same rotated refresh token simultaneously | `INCOMPATIBLE` | `SyncScheduler.kt:42-46,71-75,84-85`, `SyncWorker.kt:157-179,297-345,578-618,689-705` |
| 7 | Logout | `POST /api/auth/logout` with valid bearer token; expired returns `401` | Calls endpoint with `Bearer` token and empty body, fire-and-forget on `Dispatchers.IO`; ignores response/`401`/failure and immediately calls `authStore.clear()` (wiping `last_*` & `reauth_reason`) | `PARTIALLY COMPATIBLE` | `SyncApiService.kt:180-183`, `MainActivity.kt:293-312`, `SecureAuthStore.kt:121-123` |
| 8 | Session start | `POST /api/sessions/start` with `sessionId`, `deviceId`, `startedAtIso`; `201` new / `200` existing | Sends matching payload; ignores `SessionStartResponseDto` body (`status`, `startedAt`); `startEmployeeTrackingSession` does not guard against an already-`ACTIVE` local session | `PARTIALLY COMPATIBLE` | `SyncApiService.kt:63-79,185-189`, `SyncWorker.kt:548-558,620-622`, `MainActivity.kt:404-435` |
| 9 | Session start idempotency | Duplicate `sessionId` returns `HTTP 200` idempotently | Generates UUID once inside Room `@Transaction` (`startSessionTransaction`); treats both `201` and `200` (`res.isSuccessful`) as `SYNCED` | `COMPATIBLE` | `TrackingDao.kt:112-130`, `EmployeeAndSessionEntities.kt:37`, `SyncWorker.kt:549-558,620-622` |
| 10 | Session stop | `POST /api/sessions/stop` with `endAtIso`, optional `deviceId`, `startedAtIso`, `status` | Sends all matching fields including `status` (`completed`/`interrupted`); ignores `found:false` body; `SecurityException`/missing-permission stop paths omit immediate sync trigger | `PARTIALLY COMPATIBLE` | `SyncApiService.kt:81-103,191-195`, `SyncWorker.kt:560-573,620-622`, `GpsTrackingForegroundService.kt:57-70,85-98,221-235` |
| 11 | `found:false` handling | Missing session can return `HTTP 200` with `found:false` (may recover if `startedAtIso` sent) | `SessionStopResponseDto` declares `found: Boolean`, but `dispatch()` discards the response body and marks event `SYNCED` solely on `res.isSuccessful` | `INCOMPATIBLE` | `SyncApiService.kt:94-103`, `SyncWorker.kt:561-572,620-622` |
| 12 | GPS record serialization | Expects `lat`, `lon` (no `latitude`/`longitude` alias documented) alongside `recordId`, `sessionId`, `employeeId`, `deviceId`, timestamps, `accuracyMeters`, `provider`, `batteryPercent` | Serializes `@SerializedName("latitude")` and `@SerializedName("longitude")` instead of `lat` and `lon` | `INCOMPATIBLE` | `SyncApiService.kt:112-143` (specifically lines `121-124`) |
| 13 | Epoch milliseconds | `capturedAtEpochMs` (`< 1e11` auto-multiplied as seconds) | Serializes `capturedAtEpochMs: Long` from `instant.toEpochMilli()` (current epoch `> 1e12`), unchanged on retry | `COMPATIBLE` | `SyncApiService.kt:127-128`, `GpsTrackingForegroundService.kt:206`, `SyncWorker.kt:279` |
| 14 | ISO timestamp | `capturedAtIso` | Serializes UTC `DateTimeFormatter.ISO_INSTANT.format(instant)`, unchanged on retry | `COMPATIBLE` | `SyncApiService.kt:125-126`, `GpsTrackingForegroundService.kt:205`, `SyncWorker.kt:278` |
| 15 | Local date/time fields | `dateStr`, `hour`, `minute`, `second` | Derived from `instant.atZone(ZoneId.systemDefault())` (device-local timezone), whereas `capturedAtIso` is UTC; contract does not specify whether server expects local or UTC calendar fields | `PARTIALLY COMPATIBLE` | `SyncApiService.kt:129-136`, `GpsTrackingForegroundService.kt:195,207-210` |
| 16 | GPS accuracy field | `accuracyMeters` (legacy alias `accuracy`) | Serializes `@SerializedName("accuracyMeters") val accuracyMeters: Float` from `location.accuracy`, unchanged on retry | `COMPATIBLE` | `SyncApiService.kt:137-138`, `GpsTrackingForegroundService.kt:211`, `SyncWorker.kt:284` |
| 17 | Battery percentage | `batteryPercent` | Serializes `@SerializedName("batteryPercent") val batteryPercent: Int?` mapped from Room `batteryLevel` (`0..100` or `null`), unchanged on retry | `COMPATIBLE` | `SyncApiService.kt:141-142`, `GpsTrackingForegroundService.kt:213,256-260`, `SyncWorker.kt:286` |
| 18 | Batch size | Max `500` records per batch | `BATCH_SIZE = 100` records per batch (`LIMIT :batchSize`) | `COMPATIBLE` | `SyncWorker.kt:206,723`, `TrackingDao.kt:171` |
| 19 | Request payload size | 2 MB JSON request-body limit (`PAYLOAD_TOO_LARGE` / `HTTP 413`) even if count < 500 | No client-side serialized byte-size check; `HTTP 413` falls into `else` branch → infinite `RETRYABLE_FAILED` loop without splitting | `INCOMPATIBLE` | `SyncWorker.kt:268-296,407-519` (specifically `:514-518`) |
| 20 | Legacy synchronization mode | No capability header; transactional rollback; `400 INVALID_RECORD`; no `rejectedRecords` on `200` | Omits header when disabled (`ENABLE_PARTIAL_ACK_V1 = false`), bisects on `400 INVALID_RECORD`, does not mark rejected records `SYNCED`; lacks guard against unexpected `rejectedRecords` or omitted `batchId` in `200`, and against non-`INVALID_RECORD` record errors | `PARTIALLY COMPATIBLE` | `SyncCapabilities.kt:13-36`, `BatchAckValidator.kt:35-45,73-75`, `SyncWorker.kt:265-266,459-498` |
| 21 | Capability header behavior | Optional `X-AgriTrack-Sync-Capabilities: partial-ack-v1` (case-sensitive) | Exact header & token strings; omitted by default; release build requires `BACKEND_PARTIAL_ACK_VERIFIED = true`; single Legacy fallback on `400 UNSUPPORTED_SYNC_CAPABILITY` preserving `batchId` & `recordIds` | `COMPATIBLE` | `app/build.gradle.kts:30-46,58-59`, `SyncCapabilities.kt:14-35`, `SyncWorker.kt:435-458` |
| 22 | Accepted ID handling | `acceptedIds` confirms persistence | Strict validation (non-blank, no duplicate/overlap, no unexpected ID, matching `batchId`); atomically marks `SYNCED` scoped to `sentBatchIds` | `COMPATIBLE` | `BatchAckValidator.kt:29-55,77-111,129`, `TrackingDao.kt:239-265` |
| 23 | Duplicate ID handling | `duplicateIds` confirms idempotent duplicate; `totalPersistedForEmployee` is lifetime count | Merges validated `duplicateIds` into `confirmedIds` → `SYNCED`; does not treat `totalPersistedForEmployee` as batch count | `COMPATIBLE` | `BatchAckValidator.kt:57-63,86-93,129`, `SyncApiService.kt:165-166` |
| 24 | Rejected or unacknowledged records | `rejectedRecords` only in Partial ACK mode; unacknowledged records must remain unsynced | Never marks omitted/unacknowledged IDs as `SYNCED` (keeps `RETRYABLE_FAILED`); however has no max-retry cap on `omittedIds` or `InvalidProtocol`, and ignores `rejectedRecords` in Legacy Mode (endless retry if backend ever sends it) | `PARTIALLY COMPATIBLE` | `BatchAckValidator.kt:65-75,111`, `SyncWorker.kt:364-396` |
| 25 | Record ID conflict | Reusing `recordId` with changed normalized payload returns `RECORD_ID_CONFLICT` | Android never mutates persisted payload fields on retry, **but** has no explicit handler for `RECORD_ID_CONFLICT`: `400` pauses entire queue as `BLOCKED_CONFIGURATION`; `409` loops forever as `RETRYABLE_FAILED` | `INCOMPATIBLE` | `SyncWorker.kt:270-288,499-519` |
| 26 | Invalid record handling | `INVALID_RECORD`, `INVALID_COORDINATES`, `INVALID_TIMESTAMP` | Legacy binary split triggers **only** on `code == 400 && parsedErr.code == "INVALID_RECORD"`; top-level `400 INVALID_COORDINATES` or `INVALID_TIMESTAMP` pauses entire queue as `BLOCKED_CONFIGURATION` | `PARTIALLY COMPATIBLE` | `SyncWorker.kt:459-513` |
| 27 | Authentication errors | `401` / `403`, `AUTH_REQUIRED`, `INVALID_CREDENTIALS`, `FORBIDDEN` | Batch/outbox `401` refreshes once then clears tokens; batch/outbox `403` preserves tokens and pauses `PAUSE_AUTH`; **however**, refresh `403` wipes tokens via `AuthExpired`, and `AUTH_REQUIRED` on non-401 clears tokens | `PARTIALLY COMPATIBLE` | `SyncWorker.kt:297-345,408-434,578-618,628-649,706-707`, `MainActivity.kt:283-289` |
| 28 | Device revocation errors | `DEVICE_REVOKED`, `DEVICE_MISMATCH` | No dedicated error-code branch, recovery action, or specific UI banner/copy anywhere in Android; falls through to generic HTTP status handling (`403`/`401`/`400`/`else`) | `NOT IMPLEMENTED` | `SyncWorker.kt:407-519,624-672`, `MainActivity.kt:200-213,283-289` |
| 29 | Employee inactive errors | `EMPLOYEE_INACTIVE` | No dedicated error-code branch or specific UI message in Android; falls through to generic HTTP status handling (`403` generic message / `PAUSE_AUTH`) | `NOT IMPLEMENTED` | `SyncWorker.kt:407-519,624-672`, `MainActivity.kt:200-213,283-289` |
| 30 | Rate-limit handling | `RATE_LIMITED` (`429`); login & refresh limits are per-IP (shared NAT impact) | Login UI maps `429` to 15-min wait message; `SyncWorker` maps `429` to `RETRYABLE_FAILED` + exponential backoff; ignores `Retry-After` header and has no jitter or max-retry cap | `PARTIALLY COMPATIBLE` | `MainActivity.kt:286`, `SyncWorker.kt:514-518,668-671,708-709`, `SyncScheduler.kt:35-39,64-68` |
| 31 | Offline queue persistence | Client retains unsynced records until acknowledged | Room v5 SQLite with `MIGRATION_1_2`..`MIGRATION_4_5`, no destructive fallback, zero `DELETE` statements on `location_records`/`session_events_outbox`; `exportSchema = false` is a minor maintenance gap | `COMPATIBLE` | `AgriTrackDatabase.kt:30-127`, `TrackingDao.kt:29-496` |
| 32 | Retry safety | Retries preserve payload/identity and avoid corrupting server state | Persisted records stay immutable on retry; `PERMANENT_FAILED` is guarded from downgrade; pause gates stop loops on `401`/`403`/`400`/`404`; **however**, `InvalidProtocol`, `omittedIds`, `413`, `409`, `429`, `5xx` have no client-side max-retry cap | `PARTIALLY COMPATIBLE` | `TrackingDao.kt:192,203,214,228,304`, `SyncWorker.kt:116-142,364-396,514-518` |
| 33 | Duplicate prevention | Idempotent `recordId` and `sessionId` | `OnConflictStrategy.IGNORE` on inserts; UUID primary keys; `getUnsyncedBatch` selects only `PENDING`/`RETRYABLE_FAILED`; `acceptedIds`+`duplicateIds` mark `SYNCED`; intra-ACK duplicate check | `COMPATIBLE` | `TrackingDao.kt:29-30,53-54,164-171`, `BatchAckValidator.kt:77-102` |
| 34 | Room transaction safety | Local DB commits ACK atomically | `@Transaction` on `applyPartialSyncAck`, `startSessionTransaction`, `stopSessionTransaction`, `pauseQueueFor*`, `unblock*`, `recoverInterruptedSessionsOnBoot`; exceptions roll back and trigger `Result.retry()` | `COMPATIBLE` | `TrackingDao.kt:112,132,239,332,368,400,416,472`, `SyncWorker.kt:523-533` |
| 35 | Session recovery after app restart | Client reports `INTERRUPTED` without silent GPS restart | `MainActivity.onCreate` calls `recoverInterruptedSessionsOnBoot` if `!GpsTrackingForegroundService.isRunning` (no silent GPS resume); no backend session reconciliation; login `upsertEmployee` resets `employees.session_status` to `IDLE` | `PARTIALLY COMPATIBLE` | `MainActivity.kt:57-61,269`, `TrackingDao.kt:472-495`, `EmployeeAuthValidator.kt:54` |
| 36 | WorkManager scheduling and constraints | Upload only when connected with safe retry | `NetworkType.CONNECTED`, 15-min periodic + immediate one-time work, exponential backoff; **however**, two separate unique work names allow concurrent `SyncWorker` runs for the same employee (refresh replay + duplicate batch risk) | `PARTIALLY COMPATIBLE` | `SyncScheduler.kt:18-85` |

---

## 6. Detailed Incompatibility Findings

### 6.1 `INCOMPATIBLE` — CRITICAL: GPS Coordinate Field Names (`latitude`/`longitude` vs `lat`/`lon`)

- **Severity:** **CRITICAL**
- **Exact Android Location:** `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt:121-124` (used in `SyncWorker.kt:276-277`)
- **Backend Behavior Involved:** Supplied contract §5.1 specifies `lat` and `lon` for GPS records (listing legacy aliases only for `capturedAtEpoch` and `accuracy`, with no `latitude`/`longitude` alias documented).
- **Actual Failure Scenario:** Android sends `{"latitude": 15.5, "longitude": 32.5, ...}` in every `POST /api/sync/batch` request. If the backend strictly reads `lat` and `lon`, every record fails coordinate validation and the batch returns `HTTP 400` (`INVALID_RECORD`, `INVALID_COORDINATES`, or `INVALID_BATCH`).
- **Potential Consequence:**
  - If backend returns `HTTP 400 INVALID_RECORD`, `SyncWorker.kt:459-498` recursively bisects every batch down to size 1 and marks **every valid GPS record** as `PERMANENT_FAILED` (retained locally in Room, but permanently excluded from sync forever).
  - If backend returns `HTTP 400 INVALID_COORDINATES` or `INVALID_BATCH`, `SyncWorker.kt:499-513` pauses the entire employee queue as `BLOCKED_CONFIGURATION`.
- **Recommended Correction:** Confirm whether the Central Backend actually accepts `latitude`/`longitude` as undocumented aliases. If not, update `@SerializedName("lat")` and `@SerializedName("lon")` in `LocationUploadDto` (and add a unit test asserting exact serialized JSON keys!).
- **Ownership:** **Coordination required with Backend Agent** (to confirm exact accepted keys/aliases); **Android-only code change** if backend expects strictly `lat`/`lon`.

---

### 6.2 `INCOMPATIBLE` — HIGH: Concurrent WorkManager Refresh-Token Replay

- **Severity:** **HIGH**
- **Exact Android Location:** `employee-android/app/src/main/java/com/agritrack/field/sync/SyncScheduler.kt:42-46,71-75,84-85`; `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt:157-179,297-345,578-618,689-705`
- **Backend Behavior Involved:** Supplied contract §4.1 states refresh tokens are opaque and rotated, and **reuse of a previously rotated token triggers replay protection and can revoke active sessions for the same employee/device**.
- **Actual Failure Scenario:** Periodic sync (`agritrack_periodic_sync_<employeeId>`) and immediate sync (`agritrack_immediate_sync_<employeeId>`) are distinct unique WorkManager chains and can execute concurrently. When an access token is expired (or `< 60s` remaining), both `SyncWorker` instances can read the same `stored.refreshToken` from `SecureAuthStore` and issue parallel `POST /api/auth/refresh` requests. The first rotates the token; the second sends the now-rotated token, triggering backend replay protection.
- **Potential Consequence:** Sudden forced sign-out / revocation of active auth sessions for the field employee and stalled offline synchronization until manual re-login. Concurrent workers can also transmit overlapping GPS batches simultaneously.
- **Recommended Correction:** Serialize all sync execution per employee (single unique work name or explicit cross-worker lock) AND protect `refreshAccessToken()` with an in-process `Mutex` that re-checks `authStore.getSession()` after acquiring the lock (skipping refresh if another coroutine already rotated the token).
- **Ownership:** **Android-only change.**

---

### 6.3 `INCOMPATIBLE` — HIGH: `POST /api/sessions/stop` Ignores `found: false`

- **Severity:** **HIGH**
- **Exact Android Location:** `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt:94-103`; `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt:560-573,620-622`
- **Backend Behavior Involved:** Supplied contract §4.2 and §7.2 state stopping a missing session can return `HTTP 200` with `found: false` (and may create a closed session if `startedAtIso` is supplied).
- **Actual Failure Scenario:** `dispatch()` in `SyncWorker.kt:561-572` discards `res.body()` and returns only `Triple(res.isSuccessful, res.code(), err)`. On `HTTP 200 { "found": false, ... }`, line `621` silently executes `dao.markSessionEventSynced(...)`.
- **Potential Consequence:** Silent divergence if a backend stop returned `found: false` without persisting a closed session — Android treats the `STOP`/`INTERRUPTED` event as synced permanently and never flags or retries it.
- **Recommended Correction:** Inspect `SessionStopResponseDto.found` (and `status`) in `SyncWorker.kt:560-573,620-622`, and align behavior with whether `found: false` with `startedAtIso` indicates successful closed-session recovery or an unpersisted missing session.
- **Ownership:** **Coordination required with Backend Agent** (confirm exact meaning of `found: false` when recovery succeeded vs failed); **Android change** to read `res.body()`.

---

### 6.4 `INCOMPATIBLE` — HIGH: No `HTTP 413 PAYLOAD_TOO_LARGE` Handling or Payload Byte-Size Guard

- **Severity:** **HIGH**
- **Exact Android Location:** `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt:268-296,407-519` (falls into `else` at `:514-518`)
- **Backend Behavior Involved:** Supplied contract §5.3, §6, and §7.5 specify a 2 MB JSON request-body limit returning `PAYLOAD_TOO_LARGE` even when batch count is `< 500`.
- **Actual Failure Scenario:** Typical 100-record batches are far under 2 MB (~35–45 KB), but abnormally large string fields (`deviceId`, `provider`) or future config changes could exceed 2 MB. When the server returns `HTTP 413` (`PAYLOAD_TOO_LARGE`), `SyncWorker` neither bisects the slice nor pauses; it marks the records `RETRYABLE_FAILED` and returns `Result.retry()` forever.
- **Potential Consequence:** Permanent stuck queue / infinite retry loop draining battery and mobile data until manually intervened.
- **Recommended Correction:** Handle `code == 413 || parsedErr.code == "PAYLOAD_TOO_LARGE"` by recursively splitting the slice in half (down to size 1, where a single oversized record is paused as `BLOCKED_CONFIGURATION` or isolated as `PERMANENT_FAILED`), and optionally pre-check serialized UTF-8 byte length against a safe threshold (e.g., 1.5 MB).
- **Ownership:** **Android-only change.**

---

### 6.5 `INCOMPATIBLE` — HIGH: Missing `RECORD_ID_CONFLICT` Handling

- **Severity:** **HIGH**
- **Exact Android Location:** `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt:407-519`
- **Backend Behavior Involved:** Supplied contract §5.6 and §6 state reusing a `recordId` with changed normalized payload values produces `RECORD_ID_CONFLICT`.
- **Actual Failure Scenario:** While Android never mutates persisted Room fields on retry, a server-side conflict (e.g., after DB restore, clock/rounding normalization difference, or duplicate UUID collision) yields `RECORD_ID_CONFLICT`. Android has no branch for this code:
  - If returned with `HTTP 400`, `SyncWorker.kt:499-513` pauses the **entire employee queue** as `BLOCKED_CONFIGURATION`.
  - If returned with `HTTP 409`, `SyncWorker.kt:514-518` enters an **infinite `RETRYABLE_FAILED` loop**.
- **Potential Consequence:** Either full employee sync blockage or endless retry loop on an unrecoverable conflict.
- **Recommended Correction:** Add an explicit `RECORD_ID_CONFLICT` branch matching the backend's exact HTTP status code (bisecting in Legacy Mode if multi-record batch, isolating the single conflicting record with `rejection_code = "RECORD_ID_CONFLICT"` without deleting it).
- **Ownership:** **Coordination required with Backend Agent** (confirm HTTP status for `RECORD_ID_CONFLICT` and whether it is batch-level in Legacy Mode); **Android change** to handle it.

---

### 6.6 `NOT IMPLEMENTED` — MEDIUM: Dedicated Handling for `DEVICE_REVOKED`, `DEVICE_MISMATCH`, and `EMPLOYEE_INACTIVE`

- **Severity:** **MEDIUM**
- **Exact Android Location:** `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt:407-519,624-672`; `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt:200-213,283-289`
- **Backend Behavior Involved:** Supplied contract §6 defines `DEVICE_REVOKED`, `DEVICE_MISMATCH`, `EMPLOYEE_INACTIVE`, `SESSION_NOT_OWNED`, `SESSION_CONFLICT`.
- **Actual Failure Scenario:** Android handles these only by HTTP status (`403` → generic `PAUSE_AUTH` keeping tokens; `401` → refresh + wipe tokens; `409` → infinite `RETRYABLE_FAILED`). Employees receive no clear actionable message (e.g., revoked device vs wrong device vs deactivated account).
- **Potential Consequence:** Support confusion, possible infinite loops if any of these uses `HTTP 409`, and risk of wiping valid tokens if `401` is returned instead of `403`.
- **Recommended Correction:** Map each backend error code to explicit UI guidance and deterministic queue pause/recovery semantics once exact HTTP statuses per code are confirmed.
- **Ownership:** **Coordination required with Backend Agent** (confirm exact HTTP status per error code); **Android change**.

---

## 7. Additional Key Code-Level Evidence (Non-Incompatibility Risks)

| Issue | Exact Location | Behavior Observed |
| --- | --- | --- |
| Refresh `403` clears tokens | `SyncWorker.kt:706-707` | `else if (res.code() in listOf(401, 403)) RefreshOutcome.AuthExpired` → calls `markReauthRequired` at `:171,:337,:614`, unlike batch/outbox `403` (`:408-418,:628-637`) which preserves tokens |
| Refresh uses `inputData` `deviceId` | `SyncWorker.kt:159,315,592,692` | Passes WorkManager `inputData` `deviceId` instead of `stored.deviceId` |
| Refresh ignores identity mismatch & nulls | `SyncWorker.kt:697-705` | Saves `body.employeeId`, `body.deviceId`, `body.token`, `body.refreshToken`, `body.expiresAt` without verifying equality against active employee/device or non-null Gson fields |
| Unbounded retry on `InvalidProtocol` & `omittedIds` | `SyncWorker.kt:364-371,390-396` | Returns `Result.retry()` forever with incrementing `retry_count` and no client-side cap (relies only on WorkManager exponential backoff) |
| Legacy Mode ignores `rejectedRecords` | `BatchAckValidator.kt:73-75` | If backend ever returns `rejectedRecords` on Legacy `200`, IDs become `omittedIds` → unbounded retry loop |
| `SessionStartResponseDto` body ignored | `SyncWorker.kt:548-558,620-622` | Cannot detect if server returned already-closed status on late/duplicate `START` |
| Duplicate local `ACTIVE` session possible | `MainActivity.kt:404-435` | `startEmployeeTrackingSession` inserts new `ACTIVE` row without checking if one is already `ACTIVE` |
| Login overwrites `employees.session_status` | `MainActivity.kt:269`, `EmployeeAuthValidator.kt:54` | `OnConflictStrategy.REPLACE` with hardcoded `sessionStatus = "IDLE"` |
| Missing sync trigger on permission/`SecurityException` stop | `GpsTrackingForegroundService.kt:57-70,85-98,221-235` | Closes session as `INTERRUPTED` without calling `SyncScheduler.triggerImmediateSyncOnConnect(...)` (unlike `:161`) |
| Notification stop intent omits `EXTRA_DEVICE_ID` | `GpsTrackingForegroundService.kt:287-291` | Mitigated by `sess?.deviceId` fallback at `:120` |
| Phase coupling on outbox sync | `SyncWorker.kt:184-247` | Phase 1 `SESSION_INVALID` still runs Phase 2 & 3; any Phase 2 `WorkerAbort` delays Phase 3 `STOP`/`INTERRUPTED` |
| `forceUserRecovery` check | `SyncWorker.kt:132` | Unblocks `PAUSE_AUTH` when `queueState.httpStatus == 403` even if `hasSession == false` (immediately re-paused at `:145`) |
| Silent GPS capture exception swallow | `GpsTrackingForegroundService.kt:235-237` | Waits full 10 minutes before retrying on capture failure |
| Alpha crypto dependency | `gradle/libs.versions.toml:15` | `androidx.security:security-crypto:1.1.0-alpha06` |
| Room `exportSchema = false` | `AgriTrackDatabase.kt:39` | No exported schema JSON for automated Room migration regression verification |
| Raw truncated error body persisted | `SyncWorker.kt:93,102` | Stores up to 200 chars of raw HTTP error body into `last_error` and displays it in `TrackerScreen.kt:208-215` |
| `parseApiError` only checks `"error"` | `SyncWorker.kt:86-90` | Ignores `"message"` key if backend ever emits error text under `"message"` |
| Editable `deviceId` | `MainActivity.kt:234`, `TrackerScreen.kt:117-123` | Typos or swapping device IDs can trigger unexpected device binding or `DEVICE_MISMATCH` |

---

## 8. Test Coverage Assessment

### 8.1 Existing Test Inventory (`64` `@Test` methods total)

| Test File | `@Test` Count | Lines | What It Actually Verifies |
| --- | --- | --- | --- |
| `AuthAndSessionContractTest.kt` | 8 | 164 | `SessionTokenRequestDto` (`password` not `passcode`), `SessionStopRequestDto` (`endAtIso` not `endedAtIso`), UUID/`EMP-`/`AG-` validator, `toEmployeeEntity()` separating `employeeId` and `employeeCode` |
| `BatchSyncAckDtoTest.kt` | 7 | 201 | Gson parsing of `BatchSyncAckDto` (full, empty lists, nulls, rejected items), `SyncCapabilities` default `false` & release gate |
| `BatchAckValidatorTest.kt` | 13 | 317 | `batchId` match/mismatch/null/blank, intra-list duplicates, cross-list overlaps, unknown IDs, `omittedIds`, blank `recordId`, Legacy ACK without `rejectedRecords` |
| `RoomMigrationAndDaoTest.kt` | 3 | 372 | `MIGRATION_4_5`, `MIGRATION_1`→`5`, `applyPartialSyncAck` audit metadata & `PERMANENT_FAILED` immutability |
| `SyncWorkerPartialAckTest.kt` | 33 (`01`–`33`) | 1,080 | MockWebServer tests for Partial ACK (`01`–`11`, `20`, `25`–`27`), Legacy binary split (`12`–`13`, `24`), `UNSUPPORTED_SYNC_CAPABILITY` fallback (`28`–`32`), `401` refresh (`14`, `23`), `403` (`15`), `404` (`16`), `429` (`17`), `503` (`18`), network disconnect (`19`), `INVALID_BATCH` (`21`), `SESSION_INVALID` outbox (`22`), `stop` `endAtIso` (`33`), Room `@Transaction` rollback trigger (`08`) |

### 8.2 Scenario-by-Scenario Coverage Checklist

| Scenario | Exists? | Executed? | Genuinely Verifies? | Notes / Gap |
| --- | --- | --- | --- | --- |
| Authentication success & failure | Partial | **No** | DTO/validator only | No test calls `MainActivity` login flow or HTTP `400/401/403/429` on `/api/auth/session-token` |
| Refresh token rotation | Yes (`23`) | **No** | Partial | Does not verify rotated `refreshToken` is sent on a subsequent refresh, nor identity mismatch, nor concurrent replay |
| Refresh failure & reauthentication | Yes (`14`) | **No** | Yes (401) | Missing `403` on refresh, missing `RetryableError` (`429`/`5xx`/network) on refresh |
| Session start and stop | Partial (`20`, `33`) | **No** | Partial | No `SessionStartRequestDto` serialization test; no `HTTP 200 { found: false }` stop test; no `200` idempotent start test |
| Offline operation | Partial | **No** | Room only | No end-to-end offline capture + reconnect sync test |
| GPS persistence | Yes (`RoomMigrationAndDaoTest`) | **No** | Room DAO only | No test for `GpsTrackingForegroundService` capture, `location.accuracy`, battery, or local timezone fields |
| Batch serialization | **No** | **No** | **No** | **No test asserts JSON field names of `LocationUploadDto` — which is why `latitude`/`longitude` vs `lat`/`lon` went undetected!** |
| Accepted IDs | Yes (`01`, `02`, `24`, `25`) | **No** | Yes | Verified against `MockWebServer` |
| Duplicate IDs | Yes (`02`, `04`, `09–11`, `24`, `25`) | **No** | Yes | Verified against `MockWebServer` |
| Invalid records | Yes (`12`, `13`, `32`) | **No** | Partial | Only tests `400 INVALID_RECORD`; misses top-level `INVALID_COORDINATES` / `INVALID_TIMESTAMP` |
| Record conflicts (`RECORD_ID_CONFLICT`) | **No** | **No** | **No** | Missing |
| HTTP 400 | Yes (`12`, `13`, `21`, `28`–`32`) | **No** | Yes | Covers `INVALID_RECORD`, `INVALID_BATCH`, `UNSUPPORTED_SYNC_CAPABILITY`; misses `INVALID_REQUEST`, `RECORD_ID_CONFLICT` |
| HTTP 401 | Yes (`14`, `23`) | **No** | Yes | Batch `401` covered; outbox `401` & logout `401` missing |
| HTTP 403 | Yes (`15`) | **No** | Partial | Batch `403` covered; refresh `403` and outbox `403` missing |
| HTTP 413 | **No** | **No** | **No** | Missing |
| HTTP 429 | Yes (`17`) | **No** | Partial | Batch `429` covered; login/refresh/outbox `429` and `Retry-After` missing |
| Network timeout | **No** | **No** | **No** | `SocketPolicy.DISCONNECT_AT_START` (`19`) is tested, not `NO_RESPONSE`/read timeout |
| Server unavailable (5xx) | Yes (`18`) | **No** | Yes (`503`) | Covers `503` on batch; misses `500` on outbox/refresh |
| Process restart during active session | **No** | **No** | **No** | `recoverInterruptedSessionsOnBoot` has zero unit tests |
| Retry after interrupted sync | Yes (`05`, `08`) | **No** | Yes | Tests omitted ID retry and Room `@Transaction` rollback |
| Prevention of duplicate local sync | Yes (`03`, `09–11`) | **No** | Yes | Verifies no re-send after `SYNCED`/`PERMANENT_FAILED` |
| Legacy `200` with unexpected `rejectedRecords` | **No** | **No** | **No** | Missing |
| Concurrent WorkManager refresh replay | **No** | **No** | **No** | Missing |
| Individual `MIGRATION_1_2`, `2_3`, `3_4` | Partial | **No** | Chain only | Only v4→v5 and v1→v5 tested |

---

## 9. Tests Actually Executed and Results

- **Tests Executed:** **0**
- **Reason:** This container has no JDK (`java`/`javac`), no Kotlin compiler (`kotlinc`), no `gradle`, and no Android SDK (`/opt/android-sdk`).
- **Status:** **NO test, lint, compile, or APK build is claimed to have passed.**

---

## 10. Potential Data-Loss Risks

1. **Mass Permanent Quarantine (CRITICAL):** If the backend strictly rejects `latitude`/`longitude` (`SyncApiService.kt:121-124`) with `HTTP 400 INVALID_RECORD`, binary splitting marks **every valid GPS record** as `PERMANENT_FAILED`. Records remain in SQLite (no `DELETE`), so data is not physically destroyed, but it is permanently stuck and never uploaded unless remediated.
2. **Silent Dropped Stop Event (HIGH):** `HTTP 200 { found: false }` on `POST /api/sessions/stop` marks the outbox event `SYNCED` without checking `found` (`SyncWorker.kt:620-622`).
3. **Silent Missed GPS Cycle (LOW–MEDIUM):** `GpsTrackingForegroundService.kt:235-237` swallows capture exceptions and waits 10 minutes before retrying.
4. **No Physical Deletion:** Zero `DELETE FROM location_records` or `session_events_outbox` queries exist in `TrackingDao.kt` or `SyncWorker.kt`, and `AgriTrackDatabase.kt` has no destructive migration fallback.

---

## 11. Potential Duplicate-Record Risks

1. **Concurrent Sync Workers:** Separate unique WorkManager names (`agritrack_periodic_sync_*` vs `agritrack_immediate_sync_*`, `SyncScheduler.kt:84-85`) allow two workers to upload the same `PENDING` batch concurrently; relies strictly on backend idempotency (`duplicateIds`).
2. **Network Drop / Room Failure After Server `200 OK`:** Properly retried; relies on backend idempotency (`duplicateIds`) to avoid duplicate server rows.
3. **Duplicate Local Active Session:** `MainActivity.kt:404-435` can create overlapping `ACTIVE` sessions if triggered twice quickly.
4. **Local Duplicate Prevention:** Strong (`OnConflictStrategy.IGNORE`, UUID primary keys, `SYNCED` exclusion).

---

## 12. Authentication and Token Risks

1. **Concurrent Refresh Replay Revocation (HIGH):** Unsynchronized parallel `SyncWorker` runs can replay the same rotated refresh token, triggering backend replay protection and revoking active sessions.
2. **Refresh `403` Wipes Tokens (MEDIUM):** `SyncWorker.kt:706-707` treats `403` as `AuthExpired` (clearing tokens), contradicting batch/outbox `403` handling.
3. **Refresh `deviceId` Drift (MEDIUM):** Passes `inputData` `deviceId` instead of `stored.deviceId` (`SyncWorker.kt:159,315,592,692`).
4. **Logout Token Exposure Offline (MEDIUM):** Fire-and-forget logout clears local tokens immediately without confirming server revocation (`MainActivity.kt:293-312`).
5. **Unchecked Refresh Response Identity / Nulls (MEDIUM):** `SyncWorker.kt:697-705` persists returned `employeeId`/`deviceId` without checking equality against active session.
6. **Shared-NAT Rate Limits (LOW–MEDIUM):** Per-IP rate limiting can throttle multiple devices behind one carrier NAT; Android does not parse `Retry-After`.
7. **Alpha Security Dependency (LOW):** `security-crypto:1.1.0-alpha06` (`gradle/libs.versions.toml:15`).
8. **Fallback Expiry Guess (LOW):** Unparseable `expiresAt` silently assumes `now + 1h` (`SecureAuthStore.kt:62-63`).

---

## 13. Offline Synchronization Risks

1. **Infinite Retry Loops:** `HTTP 413`, `HTTP 409`, `HTTP 429`, `5xx`, `InvalidProtocol`, `omittedIds`, and unexpected Legacy `rejectedRecords` return `Result.retry()` with no client-side max-retry cap.
2. **Delayed `INTERRUPTED` Sync:** `GpsTrackingForegroundService.kt:57-70,85-98,221-235` skip `SyncScheduler.triggerImmediateSyncOnConnect(...)`.
3. **Outbox Blocking by Phase 2:** Any Phase 2 `WorkerAbort` delays Phase 3 `STOP`/`INTERRUPTED` events until Phase 2 clears (`SyncWorker.kt:205-247`).
4. **Queue-Wide Freeze on Record-Level Codes:** Top-level `INVALID_COORDINATES`, `INVALID_TIMESTAMP`, `RECORD_ID_CONFLICT`, or `SESSION_INVALID` on `HTTP 400` in `/api/sync/batch` freeze the entire employee queue as `BLOCKED_CONFIGURATION`.

---

## 14. Proposed Corrections (Advisory Only — NONE Implemented)

1. **P0 — Coordinate Field Names:** Confirm backend alias support for `latitude`/`longitude`. If `lat`/`lon` are required, update `@SerializedName("lat")` / `@SerializedName("lon")` in `SyncApiService.kt:121-124` and add a `LocationUploadDto` JSON serialization test.
2. **P0 — Serialize Sync & Refresh Token Calls:** Use a single per-employee WorkManager unique name or worker-level lock, plus an in-process `Mutex` around `refreshAccessToken()` with re-check of `authStore.getSession()`.
3. **P1 — Inspect `SessionStopResponseDto.found`:** Read `res.body()` in `SyncWorker.kt:560-573,620-622` and handle `found: false` per confirmed backend semantics.
4. **P1 — Handle `HTTP 413 PAYLOAD_TOO_LARGE`:** Bisect batches on `413`/`PAYLOAD_TOO_LARGE` and add a pre-flight serialized JSON byte-size guard (< 2 MB).
5. **P1 — Handle `RECORD_ID_CONFLICT`, `INVALID_COORDINATES`, `INVALID_TIMESTAMP`, `SESSION_INVALID`, `DEVICE_REVOKED`, `DEVICE_MISMATCH`, `EMPLOYEE_INACTIVE`:** Add explicit error-code branches and actionable UI messages once exact HTTP statuses are confirmed.
6. **P1 — Fix Refresh Edge Cases:** Use `stored.deviceId`, preserve tokens on refresh `403`, verify returned `employeeId`/`deviceId` match active session, and null-check Gson-parsed non-null fields.
7. **P2 — Bound Retries & Trigger Immediate Sync:** Add max-retry cap/circuit breaker for `InvalidProtocol`/`omittedIds`/`409`/`413`, parse `Retry-After` for `429`, and trigger immediate sync on all `INTERRUPTED` stop paths in `GpsTrackingForegroundService.kt`.
8. **P2 — Guard Session & Employee State:** Prevent duplicate local `ACTIVE` sessions in `MainActivity.kt:404-435`; preserve `employees.session_status` during login upsert (`MainActivity.kt:269`).
9. **P2 — Support Exact Case-Sensitive Employee Codes & `400` Login Copy:** Align `EmployeeAuthValidator.kt:11-29` if backend permits codes beyond `EMP-`/`AG-` or lowercase codes; add explicit `HTTP 400` login message.
10. **P2 — Close Test Gaps & Run CI:** Add tests for `LocationUploadDto` JSON keys, `413`, `RECORD_ID_CONFLICT`, `found: false`, refresh `403`, concurrent refresh replay, `recoverInterruptedSessionsOnBoot`, and Legacy `rejectedRecords`; execute full Gradle build/test/lint in JDK 17 + Android SDK 35 CI.
11. **P3 — Hygiene:** Enable `exportSchema = true` in `AgriTrackDatabase.kt:39`, sanitize raw error text persisted in `last_error`, and evaluate replacing `security-crypto:1.1.0-alpha06`.

---

## 15. Cross-Project Dependencies Requiring Coordination

1. **GPS coordinate keys:** Confirm whether Central Backend accepts `latitude`/`longitude` as aliases or requires strictly `lat`/`lon`.
2. **Exact HTTP status codes per error code:** Especially for `RECORD_ID_CONFLICT`, `DEVICE_REVOKED`, `DEVICE_MISMATCH`, `EMPLOYEE_INACTIVE`, `SESSION_INVALID`, `SESSION_NOT_OWNED`, `SESSION_CONFLICT`, `INVALID_COORDINATES`, `INVALID_TIMESTAMP`, and `PAYLOAD_TOO_LARGE`.
3. **`POST /api/sessions/stop` `found: false` contract:** Confirm whether `HTTP 200 { found: false }` with `startedAtIso` guarantees closed-session recovery or indicates the stop was not persisted.
4. **Local vs UTC calendar fields:** Confirm whether `dateStr`, `hour`, `minute`, `second` are expected in device-local timezone or UTC.
5. **Employee code format & casing:** Confirm allowed prefixes and whether codes can contain lowercase characters.
6. **Legacy Mode guarantee:** Confirm `rejectedRecords` is **never** included on `HTTP 200` when `X-AgriTrack-Sync-Capabilities` is absent, and confirm `batchId` is always echoed on `HTTP 200`.
7. **Error body schema:** Confirm error responses consistently include `"code"` and `"error"` (not `"message"`).
8. **Partial ACK V1 rollout:** Keep `ENABLE_PARTIAL_ACK_V1 = false` and `BACKEND_PARTIAL_ACK_VERIFIED = false` until explicit cross-team sign-off.

---

## 16. Final Integration Readiness Assessment

### Readiness Verdict: **NOT READY FOR INTEGRATION TESTING (BLOCKED)**

Android has a solid local durability foundation (Room v5 migrations, `@Transaction` atomic ACK updates, strict `BatchAckValidator`, encrypted token storage, Legacy Mode default flags), **but** it must **not** enter live integration testing until the **CRITICAL** `latitude`/`longitude` vs `lat`/`lon` question is resolved and the **HIGH** risks (concurrent refresh-token replay, ignored `found: false`, missing `413` and `RECORD_ID_CONFLICT` handling) are addressed and verified with executed Gradle/CI tests.

### Final Summary Counts (36 Matrix Items)

- **COMPATIBLE:** `12`
- **INCOMPATIBLE:** `5`
- **PARTIALLY COMPATIBLE:** `17`
- **UNVERIFIED:** `0` *(note: runtime execution of all 64 unit tests is unverified because JDK/Android SDK are absent)*
- **NOT IMPLEMENTED:** `2`
- **Total Matrix Items:** `36` (`12 + 5 + 17 + 0 + 2 = 36`)
- **Ready for integration testing?** **NO** (blocked on coordinate field mismatch resolution, refresh replay concurrency fix, and CI test execution).

### Five Most Important Findings

1. **CRITICAL — `latitude`/`longitude` vs `lat`/`lon` (`SyncApiService.kt:121-124`):** Android serializes `latitude` and `longitude`, while the supplied backend contract specifies `lat` and `lon` with no alias documented; if not aliased server-side, every batch fails and `INVALID_RECORD` binary splitting permanently quarantines every valid GPS record.
2. **HIGH — Concurrent Refresh-Token Replay (`SyncScheduler.kt:42-46,71-75`, `SyncWorker.kt:157-179,689-705`):** Two separate unique WorkManager queues with no lock/mutex can fire parallel `/api/auth/refresh` calls with the same rotated refresh token, triggering backend replay protection and revoking active sessions.
3. **HIGH — Ignored `found: false` on `POST /api/sessions/stop` (`SyncWorker.kt:560-573,620-622`):** `SessionStopResponseDto.found` is never read; `HTTP 200 { found: false }` silently marks `STOP`/`INTERRUPTED` events as `SYNCED`.
4. **HIGH — Missing `HTTP 413 PAYLOAD_TOO_LARGE` and `RECORD_ID_CONFLICT` Handling (`SyncWorker.kt:407-519`):** `413` and `409` fall into `else` (infinite retry loop without splitting or pausing); `400 RECORD_ID_CONFLICT` pauses the entire employee queue as `BLOCKED_CONFIGURATION`.
5. **HIGH — Critical Test Blind Spot & Zero Executed Tests:** None of the 64 `@Test` methods verify `LocationUploadDto` JSON field names (letting `latitude`/`longitude` slip past), `413`, `RECORD_ID_CONFLICT`, `found: false`, or concurrent refresh replay — and zero tests could be executed in this container due to missing JDK/Android SDK.
