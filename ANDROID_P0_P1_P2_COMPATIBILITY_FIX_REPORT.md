# AgriTrack Android — P0/P1/P2 Backend Contract Compatibility Fix Report

- **Date**: 2026-12-03
- **Scope**: `employee-android/` only (Central Backend and Admin Dashboard untouched)
- **Feature Flags**: `ENABLE_PARTIAL_ACK_V1 = false`, `BACKEND_PARTIAL_ACK_VERIFIED = false`
- **Final Status**: **FIXES IMPLEMENTED — BUILD VERIFICATION REQUIRED**

---

## 1. Exact Files Modified and Added

### Main Android Source Files
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt` *(modified)*
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/EmployeeAuthValidator.kt` *(added)*
- `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt` *(modified)*
- `employee-android/app/src/main/java/com/agritrack/field/ui/TrackerScreen.kt` *(modified)*
- `employee-android/app/src/main/java/com/agritrack/field/sync/BatchAckValidator.kt` *(modified)*
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt` *(modified)*

### Android Unit Test Files
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/AuthAndSessionContractTest.kt` *(added)*
- `employee-android/app/src/test/java/com/agritrack/field/sync/BatchAckValidatorTest.kt` *(modified)*
- `employee-android/app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` *(modified)*

### Compatibility Report
- `ANDROID_P0_P1_P2_COMPATIBILITY_FIX_REPORT.md` *(added)*

---

## 2. Before / After Behavior for Each Mismatch & Low-Severity Review

### P0 — Login Request Field (`POST /api/auth/session-token`)
- **Before**: `SessionTokenRequestDto` in `SyncApiService.kt` serialized the JSON key `"passcode"`, and `MainActivity.kt` passed `passcode = passcodeInput`.
- **After**: `SessionTokenRequestDto` uses `@SerializedName("password") val password: String`, and `MainActivity.kt` passes `password = passwordInput`. Serialized JSON contains `"password"` and never `"passcode"`.

### P0 — Session Stop Request Field (`POST /api/sessions/stop`)
- **Before**: `SessionStopRequestDto` in `SyncApiService.kt` serialized `"endedAtIso"`, and `SyncWorker.kt` passed `endedAtIso = event.occurredAtIso`.
- **After**: `SessionStopRequestDto` uses `@SerializedName("endAtIso") val endAtIso: String`, and `SyncWorker.kt` passes `endAtIso = event.occurredAtIso`. Serialized JSON contains `"endAtIso"` and never `"endedAtIso"`.

### P1 — UUID & `employeeCode` Login Validation + Response Identity Persistence
- **Before**:
  - `TrackerScreen.kt` forced `.uppercase()` on every keystroke in the employee ID input.
  - `MainActivity.kt` validated `empInput.trim().uppercase()` strictly against `^(EMP|AG)-[A-Z0-9-]{1,32}$`, rejecting valid UUID employee IDs.
  - `SessionTokenResponseDto` omitted `employeeCode` and `fullName`, and `MainActivity.kt` wrote `employeeNumber = body.employeeId`.
- **After**:
  - Added `EmployeeAuthValidator.normalizeAndValidateEmployeeIdentifier(rawInput)` (`EmployeeAuthValidator.kt`): trims input, accepts strict RFC-style UUIDs (`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`) normalized to lowercase, accepts `EMP-...` / `AG-...` codes normalized to uppercase, and rejects malformed/blank inputs.
  - `TrackerScreen.kt` preserves raw typed characters (`onValueChange = { employeeInput = it }`) so UUIDs remain readable before normalized submission.
  - `SessionTokenResponseDto` includes `@SerializedName("employeeCode") val employeeCode: String? = null` and `@SerializedName("fullName") val fullName: String? = null` alongside `fullNameEn`, `fullNameAr`, and `refreshExpiresAt`.
  - Added `SessionTokenResponseDto.toEmployeeEntity()` (`EmployeeAuthValidator.kt`) used by `MainActivity.kt`: stores canonical `body.employeeId` into `EmployeeEntity.employeeId` (never overwritten by `employeeCode`), stores `employeeCode` separately in `EmployeeEntity.employeeNumber` (`""` when omitted), and resolves display names via `fullNameEn -> fullName -> employeeCode -> employeeId`.

### P2 — Safe `UNSUPPORTED_SYNC_CAPABILITY` Legacy Mode Fallback (`SyncWorker.kt`)
- **Before**: Any non-`INVALID_RECORD` `HTTP 400` on `POST /api/sync/batch` — including `HTTP 400` with `code = "UNSUPPORTED_SYNC_CAPABILITY"` when `X-AgriTrack-Sync-Capabilities: partial-ack-v1` was sent — immediately paused the queue in `BLOCKED_CONFIGURATION` (`Result.failure()`).
- **After**:
  - In `SyncWorker.uploadLocationSlice(...)`, **when and only when** `capabilityHeader != null`, `!forceLegacyFallback`, `code == 400`, and `parsedErr.code == "UNSUPPORTED_SYNC_CAPABILITY"`:
    - No records are marked `SYNCED`, `PERMANENT_FAILED`, or `BLOCKED_CONFIGURATION` from that `400` response.
    - Retries the exact same logical batch **at most once** (`forceLegacyFallback = true`, `fixedBatchId = payload.batchId`) with `partialAckEnabled = false` (`X-AgriTrack-Sync-Capabilities` omitted) and identical `batchId` and `recordId` list.
    - Note on safety contract check: By the authoritative Backend contract, `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY` is a capability-header rejection response rather than an ingested ACK, and retaining identical `batchId` + immutable `recordId`s preserves server idempotency if deduplicated. (Note: the local workspace `central-backend/server.ts` is the older legacy-only snapshot and ignores `X-AgriTrack-Sync-Capabilities`.)
    - If the single fallback returns `HTTP 200`, Legacy ACK processing runs; if it returns `HTTP 400 INVALID_RECORD`, Legacy Binary Split runs with `forceLegacyFallback = true` (omitting the capability header on all split sub-slices); if the fallback still returns `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY` or another `400`, `capabilityHeader == null && forceLegacyFallback == true` prevents any second fallback or loop and routes to `BLOCKED_CONFIGURATION` (`Result.failure()`); transient `5xx`/`429`/network errors route to `RETRYABLE_FAILED` + `Result.retry()`.

### P2 — `batchId` Correlation Validation (`BatchAckValidator.kt`, `SyncWorker.kt`)
- **Before**: `BatchAckValidator.validate` ignored `ack.batchId`, allowing an ACK with missing, blank, or mismatched `batchId` to mutate Room state.
- **After**: `BatchAckValidator.validate(expectedBatchId, ...)` requires a non-blank `ack.batchId` matching `payload.batchId` (after trim). Missing, blank, or mismatched `batchId` values return `BatchAckValidationResult.InvalidProtocol` before any Room `applyPartialSyncAck` write occurs, causing `SyncWorker` to mark the batch `RETRYABLE_FAILED` and return `Result.retry()`.

### Low-Severity Findings Review (Section 7)
1. **`Location.hasAccuracy()` and `0.0` fallback (`GpsTrackingForegroundService.kt:211`)**: Kept `location.accuracy` (`0.0f` when unavailable) without speculative changes, because `LocationUploadDto.accuracyMeters` is non-null `Float` and backend validation expects a finite non-negative number (`>= 0`).
2. **`@SerializedName` consistency (`SyncApiService.kt`)**: Added explicit `@SerializedName` annotations across all auth, session, and batch upload DTOs so every network DTO matches `BatchSyncAckDto` and `RejectedRecordDto` under R8/ProGuard.
3. **Null-safety of response DTOs (`SyncApiService.kt`)**: Added `= null` defaults on nullable/optional fields (`employeeCode`, `fullName`, `fullNameEn`, `fullNameAr`, `refreshExpiresAt`, `SessionStopResponseDto.status`, `SessionStopResponseDto.endedAt`) while preserving required non-null contract fields (`token`, `refreshToken`, `employeeId`, `deviceId`, `expiresAt`). Note: Gson reflection can still populate Kotlin non-null `String` fields with `null` if a malformed server violates the response contract; keeping contract-required fields non-null avoids speculative boilerplate while remaining explicitly documented.

---

## 3. Unit Tests Added/Updated and Actual Execution Status

### New & Updated Tests
1. **`AuthAndSessionContractTest.kt` (8 new unit tests)**:
   - Login JSON contains `"password"` and omits `"passcode"`.
   - Session stop JSON contains `"endAtIso"` and omits `"endedAtIso"`.
   - Valid UUID input accepted and normalized consistently (lowercase).
   - Valid `EMP-*` `employeeCode` accepted and normalized to uppercase.
   - Valid `AG-*` `employeeCode` accepted and normalized to uppercase.
   - Invalid employee ID inputs rejected (`""`, whitespace, `"EMP-"`, `"AG-"`, `"USER-001"`, spaces, invalid hex/length/format).
   - `SessionTokenResponseDto` and `toEmployeeEntity()` map `employeeId`, `employeeCode`, `fullName`, `fullNameEn` separately without overwriting canonical `employeeId`.
   - Fallback to `fullName` when `fullNameEn` is absent and safe handling when `employeeCode` is omitted.
2. **`BatchAckValidatorTest.kt` (10 existing tests updated with `expectedBatchId` + 3 new tests)**:
   - Accepts ACK when `batchId` matches `expectedBatchId`.
   - Rejects ACK as `InvalidProtocol` when `batchId` differs from `expectedBatchId`.
   - Rejects ACK as `InvalidProtocol` when `batchId` is `null` or blank.
3. **`SyncWorkerPartialAckTest.kt` (25 existing tests preserved & updated to echo sent `batchId` + 8 new tests `26`–`33`)**:
   - `26`: Mismatched `batchId` in ACK rejects before Room writes and retries.
   - `27`: Missing/blank `batchId` in ACK rejects before Room writes and retries.
   - `28`: `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY` triggers single Legacy fallback omitting `X-AgriTrack-Sync-Capabilities` with identical `batchId` and `recordId`s.
   - `29`: Fallback occurs at most once per batch attempt and prevents infinite loops (second `400` enters `BLOCKED_CONFIGURATION`).
   - `30`: Other `HTTP 400` errors (`INVALID_BATCH`) do not trigger Legacy fallback.
   - `31`: `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY` when capability header was not sent does not trigger fallback.
   - `32`: `UNSUPPORTED_SYNC_CAPABILITY` fallback followed by `400 INVALID_RECORD` runs Legacy Binary Split without re-sending capability header.
   - `33`: Session `STOP` outbox request serializes `endAtIso` and omits `endedAtIso`.

### Actual Execution Results in This Environment
- **Not Executed / Unverified**:
  - `which java javac kotlinc gradle` returned empty; `/usr/lib/jvm` and `/opt/android-sdk` do not exist in this container.
  - Because JDK 17 and Android SDK 35 are absent in this environment, **none** of the following tasks could be run here:
    - `:app:compileDebugKotlin` — **NOT RUN (JDK / Android SDK unavailable)**
    - `:app:testDebugUnitTest` — **NOT RUN (JDK / Android SDK unavailable)**
    - `:app:lintDebug` — **NOT RUN (JDK / Android SDK unavailable)**
    - `:app:assembleDebug` — **NOT RUN (JDK / Android SDK unavailable)**

---

## 4. Feature Flag Confirmation

Verified directly in `employee-android/app/build.gradle.kts` (`lines 30–46, 58–59`) and `SyncCapabilities.kt`:
- `ENABLE_PARTIAL_ACK_V1` default remains **`false`**.
- `BACKEND_PARTIAL_ACK_VERIFIED` default remains **`false`**.
- Release builds remain guarded against enabling Partial ACK V1 until `BACKEND_PARTIAL_ACK_VERIFIED` is explicitly `true`.

---

## 5. Legacy Mode and Binary Split Confirmation

- When `ENABLE_PARTIAL_ACK_V1 = false` and `BACKEND_PARTIAL_ACK_VERIFIED = false`, `SyncCapabilities.batchCapabilityHeader()` returns `null` and Retrofit omits `X-AgriTrack-Sync-Capabilities`.
- Legacy `HTTP 400 INVALID_RECORD` recursive Binary Split in `SyncWorker.kt` (`slice.subList(0, mid)` and `slice.subList(mid, slice.size)`) is preserved intact, isolates single malformed records as `PERMANENT_FAILED` with local audit retention, syncs valid siblings as `SYNCED`, and also remains active when `UNSUPPORTED_SYNC_CAPABILITY` falls back to Legacy Mode.
- Pre-write `BatchAckValidator` validation, Room `@Transaction` boundaries (`applyPartialSyncAck`), `PERMANENT_FAILED` quarantine, `401`/`403`/`429`/`5xx`/network pause and retry behavior, Phase 3 `STOP`/`INTERRUPTED` outbox ordering, and `MIGRATION_4_5` are all preserved.

---

## 6. Unresolved Employee Identity Questions

1. **`LocationUploadDto.employeeId` and `RefreshTokenRequestDto.employeeId` canonical value**:
   - The authoritative Backend contract names `employeeId` in `/api/auth/refresh` and states `/api/auth/session-token` accepts `employeeId` (`UUID or employeeCode`) and returns both `employeeId` and `employeeCode`.
   - The supplied project docs (`ANDROID_BACKEND_INTEGRATION_CONTRACT.md`, `ANDROID_API_ACTUAL_CONTRACT.md`) and the older legacy-only workspace backend (`central-backend/server.ts`, which predates separate UUID vs `employeeCode` fields) do not establish conclusively whether `LocationUploadDto.employeeId` and `RefreshTokenRequestDto.employeeId` require the UUID (`body.employeeId`) or `body.employeeCode` when the two differ.
   - **Action taken**: Preserved current behavior—Android keeps `body.employeeId` as the canonical identity in `SecureAuthStore`, `RefreshTokenRequestDto.employeeId`, `LocationRecordEntity.employeeId`, and `LocationUploadDto.employeeId`, while storing `body.employeeCode` separately in `EmployeeEntity.employeeNumber`. Confirm with the authoritative Central Backend before enabling UUID logins in Staging if the backend expects `employeeCode` on refresh or record upload.
2. **Legacy workspace backend mismatch**:
   - `central-backend/server.ts` in the local workspace still expects `"passcode"`, `"endedAtIso"`, `^(EMP|AG)-...`, and does not emit `employeeCode`, `fullName`, or `UNSUPPORTED_SYNC_CAPABILITY` (untouched per project scope).

---

## 7. Remaining Build / Environment Blockers

- **JDK 17 & Android SDK 35 missing in container**: Must run the configured Android CI workflow (`.github/workflows/android.yml`) or an Android build environment with JDK 17 + Android SDK 35 to execute:
  1. `./gradlew :app:compileDebugKotlin --no-daemon`
  2. `./gradlew :app:testDebugUnitTest --no-daemon`
  3. `./gradlew :app:lintDebug --no-daemon`
  4. `./gradlew :app:assembleDebug --no-daemon`
- **No Staging/Production readiness claim**: Build verification, unit test execution, and live Staging integration against the authoritative Central Backend remain required before any Staging or Production rollout.

---

**Conclusion**: **FIXES IMPLEMENTED — BUILD VERIFICATION REQUIRED**
