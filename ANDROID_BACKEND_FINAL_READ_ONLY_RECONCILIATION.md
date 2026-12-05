# AgriTrack Android — Final Read-Only Reconciliation Against Actual Central Backend Contract

- **Audit Date**: 2026-12-03
- **Audit Mode**: Strict Read-Only Reconciliation (`employee-android/` only)
- **Feature Flags**: `ENABLE_PARTIAL_ACK_V1 = false`, `BACKEND_PARTIAL_ACK_VERIFIED = false` (unchanged)
- **Overall Status**: **NOT READY FOR BUILD VERIFICATION**

---

## 1. Executive Summary

This read-only compatibility audit inspected the actual `employee-android/` source code, Gradle build configuration, Room entities/DAOs/migrations, WorkManager sync worker, Retrofit DTOs, and JVM unit tests against the authoritative Central Backend API contract.

While the **Partial ACK V1 scaffolding** (`SyncCapabilities`, `BatchAckValidator`, `BatchSyncAckDto`, `RejectedRecordDto`, `TrackingDao.applyPartialSyncAck`, `MIGRATION_4_5`, and `PERMANENT_FAILED` quarantine isolation) aligns closely with the Backend specification and keeps both feature flags safely disabled (`false`), the audit identified **two BLOCKER contract mismatches** in existing request DTOs plus **two HIGH/MEDIUM compatibility gaps** and **unverified Gradle build/test execution**:

1. **BLOCKER — Login credential field mismatch (`POST /api/auth/session-token`)**: Android `SessionTokenRequestDto` sends `"passcode"`, whereas the authoritative Backend contract requires `"password"`.
2. **BLOCKER — Session stop timestamp field mismatch (`POST /api/sessions/stop`)**: Android `SessionStopRequestDto` sends `"endedAtIso"`, whereas the authoritative Backend contract specifies `"endAtIso"`.
3. **HIGH — Client-side Employee ID format lock-out**: `MainActivity` enforces `Regex("^(EMP|AG)-[A-Z0-9-]{1,32}$")` and uppercasing before sign-in, blocking UUID-format `employeeId` logins even though the Backend contract accepts UUID or `employeeCode`.
4. **MEDIUM — `UNSUPPORTED_SYNC_CAPABILITY` & `batchId` echo checks**: `SyncWorker` classifies `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY` as a hard `BLOCKED_CONFIGURATION` queue pause rather than degrading to Legacy Mode, and `BatchAckValidator` does not validate `ack.batchId == payload.batchId`.
5. **BUILD/TEST NOT VERIFIED**: Previous Gradle execution timed out with `RPC::DEADLINE_EXCEEDED` at `:app:compileDebugKotlin`; `:app:testDebugUnitTest`, `:app:lintDebug`, and `:app:assembleDebug` have **not** completed successfully in the container, and the current container lacks JDK/Android SDK (`java: not found`, `/opt/android-sdk` absent).

---

## 2. Files and Components Inspected

### Android Application & Build Configuration (`employee-android/`)
- `employee-android/settings.gradle.kts`
- `employee-android/build.gradle.kts`
- `employee-android/app/build.gradle.kts`
- `employee-android/gradle/libs.versions.toml`
- `employee-android/gradle.properties`
- `employee-android/gradle/wrapper/gradle-wrapper.properties` (plus presence check for `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar`)
- `employee-android/app/proguard-rules.pro`
- `employee-android/app/src/main/AndroidManifest.xml`
- `employee-android/app/src/main/res/xml/network_security_config.xml`
- `employee-android/app/src/main/java/com/agritrack/field/AgriTrackApplication.kt`
- `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt`
- `employee-android/app/src/main/java/com/agritrack/field/service/GpsTrackingForegroundService.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/AgriTrackDatabase.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/dao/TrackingDao.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/LocationRecordEntity.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SyncQueueStateEntity.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/EmployeeAndSessionEntities.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SessionEventOutboxEntity.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncCapabilities.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt`
- `employee-android/app/src/main/java/com/agritrack/field/sync/BatchAckValidator.kt`
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncScheduler.kt`
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt`
- `employee-android/app/src/main/java/com/agritrack/field/ui/TrackerScreen.kt`

### Android Unit Tests Inspected (`employee-android/app/src/test/`)
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/BatchSyncAckDtoTest.kt` (7 `@Test` methods)
- `employee-android/app/src/test/java/com/agritrack/field/data/local/RoomMigrationAndDaoTest.kt` (3 `@Test` methods)
- `employee-android/app/src/test/java/com/agritrack/field/sync/BatchAckValidatorTest.kt` (10 `@Test` methods)
- `employee-android/app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` (25 `@Test` methods)

*(No source, Gradle, test, configuration, feature-flag, Backend, or Dashboard files were modified during this audit.)*

---

## 3. Endpoint-by-Endpoint Compatibility Table

| Endpoint | HTTP Method | Android Source | Android Behavior | Authoritative Backend Contract | Status | Severity |
|---|---|---|---|---|---|---|
| `/api/auth/session-token` | `POST` | `SyncApiService.kt:15-19, 118-121`; `MainActivity.kt:231-265` | Sends `{ employeeId, deviceId, passcode }`; UI restricts `employeeId` to `^(EMP\|AG)-[A-Z0-9-]{1,32}$` | Expects `{ employeeId (UUID or employeeCode), deviceId, password }` | **MISMATCH** | **BLOCKER** |
| `/api/auth/refresh` | `POST` | `SyncApiService.kt:21-25, 123-126`; `SyncWorker.kt:653-687` | Sends `{ employeeId, deviceId, refreshToken }`; saves rotated `token` & `refreshToken` | Expects `{ employeeId, deviceId, refreshToken }`; rotates refresh token | **MATCH** (Runtime `NOT VERIFIED`) | LOW |
| `/api/auth/logout` | `POST` | `SyncApiService.kt:38-41, 128-131`; `MainActivity.kt:305-318` | Sends `Authorization: Bearer <token>`, empty body; best-effort then clears local store | Requires employee Bearer JWT | **MATCH** (Runtime `NOT VERIFIED`) | LOW |
| `/api/sessions/start` | `POST` | `SyncApiService.kt:43-53, 133-137`; `SyncWorker.kt:520-529` | Sends Bearer header + `{ sessionId, deviceId, startedAtIso }` | Expects `{ sessionId, deviceId, startedAtIso }` | **MATCH** (Runtime `NOT VERIFIED`) | LOW |
| `/api/sessions/stop` | `POST` | `SyncApiService.kt:55-68, 139-143`; `SyncWorker.kt:531-544` | Sends Bearer header + `{ sessionId, endedAtIso, deviceId, startedAtIso, status }` | Expects `{ sessionId, endAtIso, optional deviceId, optional startedAtIso, optional status }` | **MISMATCH** | **BLOCKER** |
| `/api/sync/batch` (Legacy) | `POST` | `SyncApiService.kt:70-115, 145-150`; `SyncWorker.kt:263-294, 432-469` | Omits `X-AgriTrack-Sync-Capabilities` when disabled; sends `1..100` records; bisects on `400 INVALID_RECORD` | No header: HTTP 200 valid, HTTP 400 `INVALID_RECORD` atomic invalid mixed batch, max 500 | **MATCH** (Runtime `NOT VERIFIED`) | LOW |
| `/api/sync/batch` (`partial-ack-v1`) | `POST` | `SyncCapabilities.kt:13-36`; `BatchAckValidator.kt:22-115`; `SyncWorker.kt:263-396` | Sends `X-AgriTrack-Sync-Capabilities: partial-ack-v1` only when enabled & prod-verified; parses `rejectedRecords`; treats `400 UNSUPPORTED_SYNC_CAPABILITY` as `BLOCKED_CONFIGURATION` | Exact header enables `rejectedRecords`; unsupported capability returns `400 UNSUPPORTED_SYNC_CAPABILITY` | **MISMATCH** (on `UNSUPPORTED_SYNC_CAPABILITY` handling; core Partial ACK **MATCH**, Runtime `NOT VERIFIED`) | MEDIUM |

---

## 4. DTO and Field Mapping Audit

### 4.1 Authentication & Employee DTOs (`SyncApiService.kt:15-41`, `MainActivity.kt:230-289`)

| Area / Field | Android File & Symbol | Android Implementation | Backend Requirement | Status | Severity | Evidence |
|---|---|---|---|---|---|---|
| Login password field | `SyncApiService.kt:18` (`SessionTokenRequestDto.passcode`) | Serializes JSON key `"passcode"` | Request requires `"password"` | **MISMATCH** | **BLOCKER** | `val passcode: String` (no `@SerializedName`) passed at `MainActivity.kt:247-251` |
| Login `employeeId` format | `MainActivity.kt:231-236` (`onSignIn`) | Uppercases input and enforces `Regex("^(EMP\|AG)-[A-Z0-9-]{1,32}$")` | Accepts UUID or `employeeCode` | **MISMATCH** | **HIGH** | `if (!Regex("^(EMP\|AG)-[A-Z0-9-]{1,32}$").matches(normalizedEmp))` blocks UUIDs |
| Login response `employeeCode` / `fullName` | `SyncApiService.kt:27-36` (`SessionTokenResponseDto`); `MainActivity.kt:266-282` | Maps `token`, `refreshToken`, `employeeId`, `deviceId`, `fullNameEn?`, `fullNameAr?`, `expiresAt`, `refreshExpiresAt?`; sets `employeeNumber = body.employeeId` | Returns `token`, `refreshToken`, `employeeId`, `employeeCode`, `deviceId`, `expiresAt`, `refreshExpiresAt`, `fullName`, `fullNameEn` | **MISMATCH** (Non-breaking if `employeeId` is consistent, drops `employeeCode`/`fullName`) | **MEDIUM** | `SessionTokenResponseDto` omits `employeeCode` and `fullName`; `MainActivity.kt:271` uses `body.employeeId` for `employeeNumber` |
| Response null-safety & `@SerializedName` | `SyncApiService.kt:27-68` | `SessionTokenResponseDto` & `BatchSyncPayloadDto` / `LocationUploadDto` omit `@SerializedName` and `SessionTokenResponseDto` non-null `String` fields lack null guards | Required auth/session fields returned as strings | **NOT VERIFIED** (R8 safe via `proguard-rules.pro:3-4`) | **LOW** | `proguard-rules.pro:3-4` keeps `com.agritrack.field.data.remote.**`; only `RejectedRecordDto` & `BatchSyncAckDto` use `@SerializedName` |
| Refresh request/response | `SyncApiService.kt:21-36`; `SyncWorker.kt:659-676` | Sends `{ employeeId, deviceId, refreshToken }`; stores new `token` + rotated `refreshToken` | Accepts `{ employeeId, deviceId, refreshToken }`; rotates refresh token | **MATCH** | LOW | `authStore.saveSession(..., refreshToken = body.refreshToken)` at `SyncWorker.kt:669-675` |

### 4.2 Session Start & Stop DTOs (`SyncApiService.kt:43-68`, `SyncWorker.kt:518-545`)

| Field | Android File & Symbol | Android Implementation | Backend Requirement | Status | Severity | Evidence |
|---|---|---|---|---|---|---|
| `start`: `sessionId`, `deviceId`, `startedAtIso` | `SyncApiService.kt:43-47` (`SessionStartRequestDto`) | Exact field names, UTC `Instant.toString()` | `sessionId`, `deviceId`, `startedAtIso` | **MATCH** | LOW | `SyncWorker.kt:522-526`, `TrackingDao.kt:116-126` |
| `stop`: end timestamp key | `SyncApiService.kt:57` (`SessionStopRequestDto.endedAtIso`) | Serializes JSON key **`"endedAtIso"`** | Backend contract specifies **`"endAtIso"`** | **MISMATCH** | **BLOCKER** | `val endedAtIso: String` at `SyncApiService.kt:57`, constructed at `SyncWorker.kt:536` |
| `stop`: `sessionId`, `deviceId`, `startedAtIso`, `status` | `SyncApiService.kt:55-61`; `SyncWorker.kt:531-540` | Sends `"completed"` or `"interrupted"`, `deviceId`, `startedAtIso` | Optional `deviceId`, `startedAtIso`, `status`: `completed` or `interrupted` | **MATCH** | LOW | `val status = if (event.eventType == "INTERRUPTED") "interrupted" else "completed"` |

### 4.3 Batch Request & Record Field Mapping (`SyncApiService.kt:70-91`, `GpsTrackingForegroundService.kt:194-215`, `SyncWorker.kt:266-287`)

| Field | Android Entity / Service Source | DTO Field & Type | Backend Requirement | Status | Severity | Evidence |
|---|---|---|---|---|---|---|
| `batchId` | `UUID.randomUUID().toString()` | `batchId: String` | Required string | **MATCH** | LOW | `SyncWorker.kt:267` |
| `records` count | `BATCH_SIZE = 100`, non-empty check | `List<LocationUploadDto>` (`1..100`) | Array min `1`, max `500` | **MATCH** | LOW | `TrackingDao.kt:171`, `SyncWorker.kt:207, 694` |
| `recordId`, `sessionId`, `employeeId`, `deviceId` | `LocationRecordEntity` | `String` | Supported string IDs | **MATCH** | LOW | `SyncWorker.kt:270-273` |
| `latitude`, `longitude` | `Location.getLatitude/Longitude` | `Double` | Supported numeric coordinates | **MATCH** | LOW | `SyncWorker.kt:274-275` |
| `capturedAtIso` | `DateTimeFormatter.ISO_INSTANT.format(instant)` | `String` (UTC ISO-8601 `Z`) | Supported `capturedAtIso` | **MATCH** | LOW | `GpsTrackingForegroundService.kt:205` |
| `capturedAtEpochMs` | `instant.toEpochMilli()` | `Long` (epoch ms) | Supports `capturedAtEpochMs / capturedAtEpoch` | **MATCH** | LOW | `GpsTrackingForegroundService.kt:206`; Android sends only `capturedAtEpochMs` |
| `dateStr`, `hour`, `minute`, `second` | `instant.atZone(ZoneId.systemDefault())` | `String`, `Int`, `Int`, `Int` | Supports local `date`/`hour`/`minute`/`second` | **MATCH** | LOW | `GpsTrackingForegroundService.kt:195, 207-210` |
| `accuracyMeters` | `location.accuracy` | `Float` (non-null) | Alias policy (`accuracyMeters / accuracy`, rejects conflicting dual fields) | **MATCH** | LOW | `SyncApiService.kt:88`; Android sends only `accuracyMeters` (never `accuracy`), avoiding conflict |
| `provider` | `location.provider ?: "fused"` | `String` | Supported provider string | **MATCH** | LOW | `GpsTrackingForegroundService.kt:212` |
| `batteryPercent` | `BatteryManager` `0..100` (`LocationRecordEntity.batteryLevel`) | `Int?` (`batteryPercent`) | Supports `batteryPercent` | **MATCH** | LOW | Mapped at `SyncWorker.kt:284` from `rec.batteryLevel` |

### 4.4 Batch ACK DTO (`SyncApiService.kt:93-115`)

- `BatchSyncAckDto` defines `@SerializedName` fields `batchId: String? = null`, `serverReceivedAt: String? = null`, `acceptedIds: List<String?>? = null`, `duplicateIds: List<String?>? = null`, `rejectedRecords: List<RejectedRecordDto?>? = null`, `totalPersistedForEmployee: Int? = null`.
- `RejectedRecordDto` defines `@SerializedName` fields `recordId: String? = null`, `code: String? = null`, `reason: String? = null`.
- **Status**: **MATCH** with Backend Partial ACK V1 response contract (Runtime `NOT VERIFIED`).

---

## 5. Legacy Synchronization Compatibility

- **No Capability Header by Default**: `BuildConfig.ENABLE_PARTIAL_ACK_V1` (`false`) and `BuildConfig.BACKEND_PARTIAL_ACK_VERIFIED` (`false`) make `SyncCapabilities.batchCapabilityHeader()` return `null` (`SyncCapabilities.kt:17-35`), so Retrofit (`SyncApiService.kt:149`) omits `X-AgriTrack-Sync-Capabilities` completely.
- **HTTP 400 `INVALID_RECORD` Binary Split**: `SyncWorker.kt:432-469` checks `code == 400 && parsedErr.code == "INVALID_RECORD"`. Multi-record slices split recursively (`mid = slice.size / 2`) until `slice.size == 1`, marking the single offending record `PERMANENT_FAILED` (`markRecordPermanentRejected` with `rejectionCode = "INVALID_RECORD"`, preserved locally) while valid sibling sub-slices persist normally as `SYNCED`.
- **Worker Return Signal**: `onLegacyPermanentFailure()` sets `hasPermanentFailure = true` (`SyncWorker.kt:181, 220`), so Phase 3 session `STOP`/`INTERRUPTED` outbox events still execute before `doWork()` returns `Result.failure()` (`line 249`).
- **Status**: **MATCH** statically; **NOT VERIFIED** at runtime because Gradle unit tests did not finish.

---

## 6. Partial ACK V1 Compatibility

### 6.1 Capability Header & Production Safety Gate
- **Exact Name & Value**: `SyncCapabilities.HEADER_NAME = "X-AgriTrack-Sync-Capabilities"` and `SyncCapabilities.PARTIAL_ACK_V1 = "partial-ack-v1"` (`SyncCapabilities.kt:14-15`).
- **Flag Defaults**: `app/build.gradle.kts:30-46, 58-59` sets `ENABLE_PARTIAL_ACK_V1 = false` and `BACKEND_PARTIAL_ACK_VERIFIED = false` unless overridden via Gradle properties/env vars.
- **Release Gate**: `SyncCapabilities.isPartialAckV1Enabled()` (`lines 17-29`) blocks release activation (`isReleaseBuild && !backendProtocolApprovedForProd -> false`) even if `ENABLE_PARTIAL_ACK_V1` is flipped to `true`.
- **401 Refresh Consistency**: `SyncWorker.kt:293, 319` sends the identical `capabilityHeader` on both initial and post-refresh `uploadBatch` calls.
- **Status**: **MATCH**.

### 6.2 Validation & State Transition Rules (`BatchAckValidator.kt:22-115`, `SyncWorker.kt:346-490`)
- **Pre-write Validation**: `BatchAckValidator.validate(...)` runs before any Room write (`SyncWorker.kt:355-385`).
- **Invalid Protocol Cases** (return `BatchAckValidationResult.InvalidProtocol` -> zero `SYNCED` or `PERMANENT_FAILED` writes; slice marked `RETRYABLE_FAILED` + `Result.retry()`):
  - Null/empty HTTP 2xx body (`SyncWorker.kt:347-352`).
  - Null/blank ID inside `acceptedIds` or `duplicateIds` (`BatchAckValidator.kt:31-43`).
  - Null element or null/blank `recordId` in `rejectedRecords` when `partialAckEnabled = true` (`lines 48-52`).
  - Duplicate ID within `acceptedIds`, `duplicateIds`, or `rejectedRecords`, or overlapping across any pair of those lists (`lines 58-83`).
  - Any ID in ACK not present in `sentBatchIds` (`unexpectedIds`, `lines 85-90`).
- **Valid Cases** (`TrackingDao.applyPartialSyncAck`, `TrackingDao.kt:239-296`):
  - `confirmedIds` (`acceptedIds + duplicateIds`) -> `SYNCED` (`markBatchSynced`, clears `last_error` & rejection audit columns, guarded by `AND sync_status != 'PERMANENT_FAILED'`).
  - `rejectedRecords` -> `PERMANENT_FAILED` (`markRecordPermanentRejected`, retains row in Room with `rejection_code`, `rejection_reason`, `rejected_at`, `last_error`, `retry_count + 1`).
  - `omittedIds` (`sentBatchIds` missing from ACK) -> never marked `SYNCED` or `PERMANENT_FAILED` and never deleted; marked `RETRYABLE_FAILED`, and `SyncWorker.kt:387-393` returns `Result.retry()`.
  - Partial ACK with rejections (`omittedIds.isEmpty()`) returns `SliceOutcome.CompletedOrIsolated` without setting `hasPermanentFailure`, allowing `STOP`/`INTERRUPTED` Phase 3 events to sync and `doWork()` to finish with `Result.success()`.
- **Audit Findings / Gaps**:
  - **MISMATCH (MEDIUM) — `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY`**: Caught by generic `code == 400` at `SyncWorker.kt:470-484`, which pauses the entire sync queue in `BLOCKED_CONFIGURATION` (`Result.failure()`) instead of falling back to Legacy Mode without the capability header.
  - **MISMATCH / UNRESOLVED (LOW) — `batchId` Verification**: `BatchAckValidator.validate` ignores `ack.batchId` instead of verifying it matches `payload.batchId`.

---

## 7. Room Transaction and Migration Findings

- **Atomic Transaction**: `TrackingDao.applyPartialSyncAck` (`TrackingDao.kt:239-296`) is annotated with `@Transaction`, scopes updates to `sentBatchIds.toSet()` and existing rows in `location_records` for `employeeId`, and chunks SQL `IN` updates at 500 items (while `BATCH_SIZE = 100`).
- **Permanent Quarantine & No Deletion**:
  - No `DELETE FROM location_records` exists anywhere in `TrackingDao.kt` or `SyncWorker.kt`.
  - `getUnsyncedBatch` (`TrackingDao.kt:164-171`) queries strictly `sync_status IN ('PENDING', 'RETRYABLE_FAILED')`.
  - `countUnsyncedRecordsOnce` (`lines 459-464`) excludes `SYNCED` and `PERMANENT_FAILED`.
  - `unblockAuthQueue`, `unblockConfigurationQueue`, `markBatchSynced`, `markBatchRetryableFailed`, and `markBatchBlocked` all preserve `PERMANENT_FAILED` rows untouched.
- **Migration Safety (`AgriTrackDatabase.kt:30-42, 107-126`)**:
  - Database `version = 5`, `exportSchema = false`, no destructive fallback (`fallbackToDestructiveMigration` absent).
  - `MIGRATION_4_5` adds nullable columns `rejection_code TEXT`, `rejection_reason TEXT`, and `rejected_at TEXT` to `location_records`, registered alongside `MIGRATION_1_2`, `MIGRATION_2_3`, and `MIGRATION_3_4`.
- **Verification Status**: Code inspection **MATCH**; runtime Room migration tests (`RoomMigrationAndDaoTest.kt`) **NOT VERIFIED** (Gradle did not complete).

---

## 8. Authentication and Retry Findings

- **Pre-network Pause Gate (`SyncWorker.kt:116-142`)**: Short-circuits `PAUSE_CONFIGURATION` and `PAUSE_AUTH` before any token refresh or HTTP request (`Result.failure()`), resuming only on app/URL config update or `forceUserRecovery = true` (`MainActivity.kt:287, 386`, `SyncScheduler.kt:53`).
- **Token Expiration & Refresh (`SyncWorker.kt:157-179, 295-343, 549-589, 653-687`)**:
  - Proactive refresh when `< 60_000L` ms remain; single reactive refresh on `HTTP 401`.
  - Refresh `401`/`403` -> `pauseQueueForAuth(httpStatus = 401)` + `authStore.markReauthRequired` (clears tokens only, preserves Room records & identity) + `Result.failure()`.
  - Batch/Outbox `HTTP 403` -> `pauseQueueForAuth(httpStatus = 403)` **without** clearing `SecureAuthStore` tokens + `Result.failure()`.
- **Transient Error Retries (`SyncWorker.kt:485-504, 639-650`, `SyncScheduler.kt:27-75`)**:
  - `HTTP 429`, `HTTP 5xx`, and `IOException`/network errors mark rows `RETRYABLE_FAILED` (`retry_count + 1`) and return `Result.retry()` using `BackoffPolicy.EXPONENTIAL` (`WorkRequest.MIN_BACKOFF_MILLIS`) and `NetworkType.CONNECTED`.
- **API Base URL & Security (`app/build.gradle.kts:8-28, 63-73, 129-145`, `network_security_config.xml`)**:
  - Debug defaults to `http://10.0.2.2:3001/`; Release enforces `https://` and blocks `.example`, `localhost`, `127.0.0.1`, and `10.0.2.2`.
  - Cleartext traffic is blocked except for emulator/loopback dev hosts. `HttpLoggingInterceptor` logs `BASIC` in debug, `NONE` in release, and redacts `Authorization`.
- **Auth Login Blocker Reminder**: Login (`MainActivity.onSignIn`) and `SessionStopRequestDto` fail against the authoritative Backend contract due to `passcode` vs `password`, UUID rejection by `employeeId` regex, and `endedAtIso` vs `endAtIso`.

---

## 9. Build/Test Verification Status

### 9.1 Gradle Wrapper & Toolchain Status
- Repository currently contains `employee-android/gradlew`, `employee-android/gradlew.bat`, `employee-android/gradle/wrapper/gradle-wrapper.jar`, and `employee-android/gradle/wrapper/gradle-wrapper.properties` (configured for Gradle `8.10.2` with `validateDistributionUrl=true` and `distributionSha256Sum=31c55713e40233a8303827ceb42ca48a47267a0ad4bab9177123121e71524c26`).
- Configured versions in `gradle/libs.versions.toml` & `app/build.gradle.kts`: AGP `8.7.2`, Kotlin `2.0.21`, KSP `2.0.21-1.0.26`, `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, Java `17`.

### 9.2 Actual Execution History & Current Container State
- **Current environment inspection**: `java: not found`, `/opt/android-sdk` absent, `4096 MB` RAM / `0 MB` swap. No Gradle commands were re-run in this read-only audit turn.
- **Last attempted Gradle run (prior turn)**:
  - Command: `./employee-android/gradlew -p employee-android :app:compileDebugKotlin --no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx640m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC" -Dkotlin.daemon.jvm.options="-Xmx384m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC" --console=plain`
  - Result: **FAILED / TIMED OUT** (`CORTEX_STEP_TYPE_RUN_COMMAND: RPC::DEADLINE_EXCEEDED`, followed by container filesystem timeout).
- **Tasks NOT verified by execution**:
  - `:app:compileDebugKotlin` — **FAILED (Timed out / RPC deadline)**
  - `:app:testDebugUnitTest` — **NOT RUN** (covers 45 static unit tests across `BatchSyncAckDtoTest` [7], `BatchAckValidatorTest` [10], `RoomMigrationAndDaoTest` [3], `SyncWorkerPartialAckTest` [25])
  - `:app:lintDebug` — **NOT RUN**
  - `:app:assembleDebug` — **NOT RUN**
  - Live Staging / Backend integration tests — **NOT RUN**

---

## 10. All Mismatches and Unresolved Questions

| # | Area | Android Evidence | Backend Contract | Status | Severity |
|---|---|---|---|---|---|
| 1 | Login password JSON key | `SyncApiService.kt:18` (`SessionTokenRequestDto.passcode`) | Requires `password` | **MISMATCH** | **BLOCKER** |
| 2 | Session stop end-time JSON key | `SyncApiService.kt:57` (`SessionStopRequestDto.endedAtIso`) | Requires `endAtIso` | **MISMATCH** | **BLOCKER** |
| 3 | Login `employeeId` UUID support | `MainActivity.kt:231-236` (`Regex("^(EMP\|AG)-[A-Z0-9-]{1,32}$")`) | Accepts UUID or `employeeCode` | **MISMATCH** | **HIGH** |
| 4 | `400 UNSUPPORTED_SYNC_CAPABILITY` handling | `SyncWorker.kt:470-484` pauses entire queue (`BLOCKED_CONFIGURATION`) | Returns `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY` | **MISMATCH** | **MEDIUM** |
| 5 | Login response `employeeCode` / `fullName` | `SyncApiService.kt:27-36`; `MainActivity.kt:269-271` ignores `employeeCode` & `fullName` | Returns `employeeCode`, `fullName`, `fullNameEn`, `employeeId` | **MISMATCH** | **MEDIUM** |
| 6 | `BatchSyncAckDto.batchId` correlation | `BatchAckValidator.kt:22-115` ignores `ack.batchId` | Response includes `batchId` | **UNRESOLVED / GAP** | **LOW** |
| 7 | `Location.hasAccuracy()` zero fallback | `GpsTrackingForegroundService.kt:211` sends `0.0f` when no accuracy | Nullable/numeric `accuracyMeters` supported | **UNRESOLVED / GAP** | **LOW** |
| 8 | DTO `@SerializedName` / null safety on non-batch DTOs | `SyncApiService.kt:15-91` lacks `@SerializedName` & defensive nulls on auth/session DTOs | JSON contract strings | **UNRESOLVED / GAP** | **LOW** |
| 9 | Real build, unit tests, lint, and Staging E2E | Container OOM / `RPC::DEADLINE_EXCEEDED` | Full E2E verification | **NOT VERIFIED** | **BLOCKER** |

*(Unresolved questions requiring Backend confirmation prior to remediation/Staging: Does `/api/auth/session-token` or `/api/sessions/stop` accept `passcode`/`endedAtIso` as temporary legacy aliases, or must Android switch strictly to `password`/`endAtIso`? When `employeeId` is a UUID on login, should Android store/send UUID or `employeeCode` in `LocationUploadDto.employeeId` and `RefreshTokenRequestDto.employeeId`?)*

---

## 11. Prioritized Remediation Plan (Recommended for Next Implementation Turn)

1. **P0 — Fix Blocker Request Field Names (`SyncApiService.kt`)**:
   - Change `SessionTokenRequestDto.passcode` JSON key (via `@SerializedName("password")` or property rename) to `password` after confirming Backend has no alias requirement.
   - Change `SessionStopRequestDto.endedAtIso` JSON key (via `@SerializedName("endAtIso")` or property rename) to `endAtIso`.
2. **P1 — Support UUID + `employeeCode` Login & Identity Consistency (`MainActivity.kt`, `SyncApiService.kt`)**:
   - Relax `MainActivity.onSignIn` validation regex to permit valid UUIDs as well as `^(EMP|AG)-[A-Z0-9-]{1,32}$` (preserving case sensitivity if UUIDs are case-sensitive or normalizing consistently).
   - Map `employeeCode` and `fullName` in `SessionTokenResponseDto` and persist `employeeNumber = body.employeeCode ?: body.employeeId`, `fullNameEn = body.fullNameEn ?: body.fullName ?: body.employeeId`.
3. **P2 — Handle `UNSUPPORTED_SYNC_CAPABILITY` & `batchId` Correlation (`SyncWorker.kt`, `BatchAckValidator.kt`)**:
   - Explicitly inspect `parsedErr.code == "UNSUPPORTED_SYNC_CAPABILITY"` on `HTTP 400` to fall back gracefully to Legacy Mode (or log clear diagnostic) without locking the queue indefinitely.
   - Validate `ack.batchId` against the transmitted `batchId` inside `BatchAckValidator` (when non-null).
   - Add `@SerializedName` and safe nullable defaults on remaining request/response DTOs.
4. **P3 — Execute Full Android CI / Build Verification (`.github/workflows/android.yml` or ≥8 GB Runner)**:
   - Run `:app:compileDebugKotlin`, `:app:testDebugUnitTest` (all 45 tests), `:app:lintDebug`, and `:app:assembleDebug` cleanly after P0–P2 fixes.
5. **P4 — Controlled Staging Verification (Keep Feature Flags `false` Until P0–P3 Pass)**:
   - First verify Legacy Mode (`ENABLE_PARTIAL_ACK_V1 = false`) end-to-end against Staging.
   - Only after Backend contract verification report and P0–P3 green builds, test `ENABLE_PARTIAL_ACK_V1 = true` in a Staging debug build before ever considering production flags.

---

**Conclusion**: **NOT READY FOR BUILD VERIFICATION**
