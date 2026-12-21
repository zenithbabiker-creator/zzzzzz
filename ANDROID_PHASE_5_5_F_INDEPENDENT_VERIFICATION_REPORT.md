# AgriTrack — Phase 5.5-F
## Independent Post-Remediation Verification Audit

**Target Workspace:** `employee-android/` ONLY  
**Audit Mode:** STRICT READ-ONLY (no source, test, Gradle, manifest, dependency, schema, migration, or workflow files modified)  
**Date:** 2026-12-21  
**Baseline Reports Reviewed:**
- `ANDROID_PHASE_5_5_B_INTEGRATION_READINESS_REPORT.md`
- `ANDROID_PHASE_5_5_C_REMEDIATION_REPORT.md`
- `ANDROID_PHASE_5_5_D_POST_REMEDIATION_VERIFICATION_REPORT.md`
- `ANDROID_PHASE_5_5_E_REMEDIATION_REPORT.md`

---

## 1. Executive Verdict

### Verdict: **BLOCKED**

While Phase 5.5-E correctly fixed several Phase 5.5-D issues (**D-1**, **D-2** unconfirmed-stop pause handling, **D-4** core auth-generation guard and lock ordering, **D-8**, **D-9**, and **D-10**), independent source-level inspection **cannot approve** Phase 5.5-E as complete because:

1. **Runtime verification was impossible** in this container (no JDK 17, `javac`, `kotlinc`, `gradle`, or Android SDK 35 installed). **0 of 4** required Gradle tasks and **0 of 108** `@Test` methods were executed.
2. **Confirmed HIGH source defect (`F-01`) in D-5 (HTTP 429 retry scheduling):** `SyncScheduler.scheduleDelayedRetry` enqueues on `agritrack_rate_limit_retry_$employeeId` with `ExistingWorkPolicy.KEEP`. When the rate-limit retry worker itself is `RUNNING` and hits a consecutive HTTP `429` (or wakes up before a longer durable cooldown expires), `enqueueUniqueWork(..., KEEP, ...)` is a silent no-op in AndroidX WorkManager, yet `scheduleDelayedRetryOnce` ignores the `Operation` result and returns `true`, causing `SyncWorker` to return `Result.success()` with **no follow-up delayed retry scheduled**.
3. **Confirmed MEDIUM-HIGH source defect (`F-02`) in D-5 (backward wall-clock jump):** `SyncCoordinator.remainingRateLimitDelayMs` only caps the *single returned value* via `coerceAtMost(RetryAfterParser.MAX_DELAY_MS)` without clamping or clearing the persisted `untilEpochMs` deadline. A backward wall-clock jump of N hours/days repeatedly pauses sync in 15-minute increments for the full N hours/days until wall clock catches up.
4. **Confirmed MEDIUM source defects (`F-03`) in D-6 (retry counter conflation, missing reset, and remaining unbounded paths):** A single `retry_count` column conflates offline exceptions, HTTP `429`, and token-refresh retries with the `3`/`5` protocol/`5xx` caps; `unblockConfigurationQueue` never resets `retry_count`; HTTP `5xx` on `/api/auth/refresh` and unclassified HTTP status codes (`else`) remain unbounded; and the final pausing attempt omits incrementing `retry_count`.
5. **External backend contract dependency remains open (D-2):** Exact response fields guaranteed by `POST /api/sessions/stop` when `found: false` remain unverified.
6. **Client-only refresh-token process-death atomicity remains impossible (D-3):** Documented accurately in Phase 5.5-E; interactive reauth remains possible after a kill during the remote rotation window, with Room records preserved.

---

## 2. Exact Files Independently Inspected

All files inspected are strictly inside `employee-android/` (plus baseline report `ANDROID_PHASE_5_5_E_REMEDIATION_REPORT.md` at workspace root).

### Production Source & Configuration (16 files)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncCooldownStore.kt` (52 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncCoordinator.kt` (118 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncScheduler.kt` (126 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/RetryAfterParser.kt` (37 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt` (1,540 lines — read completely)
- `employee-android/app/src/main/java/com/agritrack/field/sync/BatchAckValidator.kt` (136 lines)
- `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt` (506 lines)
- `employee-android/app/src/main/java/com/agritrack/field/service/GpsTrackingForegroundService.kt` (354 lines)
- `employee-android/app/src/main/java/com/agritrack/field/AgriTrackApplication.kt` (12 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/dao/TrackingDao.kt` (510 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/AgriTrackDatabase.kt` (129 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt` (137 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SyncQueueStateEntity.kt` (40 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/LocationRecordEntity.kt` (94 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SessionEventOutboxEntity.kt` (54 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt` (231 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncCapabilities.kt` (37 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/EmployeeAuthValidator.kt` (57 lines)
- `employee-android/app/src/main/AndroidManifest.xml` (49 lines)
- `employee-android/app/src/main/res/values/strings.xml` (25 lines)
- `employee-android/app/src/main/res/xml/network_security_config.xml` (10 lines)
- `employee-android/app/build.gradle.kts` (147 lines)
- `employee-android/gradle/libs.versions.toml` (54 lines)
- `employee-android/gradle/wrapper/gradle-wrapper.properties` (9 lines)

### Unit Test Files (All 8 files — 108 `@Test` methods read completely)
- `employee-android/app/src/test/java/com/agritrack/field/data/local/RoomMigrationAndDaoTest.kt` (372 lines, 3 `@Test`)
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/AuthAndSessionContractTest.kt` (164 lines, 8 `@Test`)
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/BatchSyncAckDtoTest.kt` (201 lines, 7 `@Test`)
- `employee-android/app/src/test/java/com/agritrack/field/sync/BatchAckValidatorTest.kt` (317 lines, 13 `@Test`)
- `employee-android/app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` (1,084 lines, 31 `@Test`)
- `employee-android/app/src/test/java/com/agritrack/field/sync/RetryAfterParserTest.kt` (62 lines, 4 `@Test`)
- `employee-android/app/src/test/java/com/agritrack/field/sync/Phase55CIntegrationBlockersTest.kt` (851 lines, 21 `@Test`)
- `employee-android/app/src/test/java/com/agritrack/field/sync/Phase55ERemediationTest.kt` (786 lines, 21 `@Test`)

---

## 3. Confirmed Findings vs. Contradicted / Unconfirmed Phase 5.5-E Claims

### Independently Confirmed Fixes
| Item | Status | Evidence |
|---|---|---|
| D-1 stranded `BLOCKED_CONFIGURATION` | **CONFIRMED (static)** | Zero bare calls to `markSessionEventsBlocked` outside `TrackingDao.kt:361,394`; `handleSessionStopResponse` uses `dao.pauseQueueForConfiguration` (`SyncWorker.kt:1354`); `forceUserRecovery` defensively calls `dao.unblockConfigurationQueue` even when `queueState == null` or `PAUSE_NONE` (`SyncWorker.kt:331-340`). |
| D-2 unconfirmed stop does not falsely mark `SYNCED` or delete | **CONFIRMED (static)** | Unconfirmed `found: false` pauses into `PAUSE_CONFIGURATION` (`SESSION_STOP_UNCONFIRMED` / `SESSION_STOP_MISSING_STARTED_AT`). Backend contract dependency remains open. |
| D-3 process-death analysis | **CONFIRMED (accurate)** | `SyncCoordinator.kt:18-24` and Phase 5.5-E Section 6 accurately explain client-only impossibility and Room preservation. |
| D-4 core lock order & guarded invalidation | **CONFIRMED (static)** | Sole `authStore.markReauthRequired` call site is `SyncWorker.kt:267` inside `handleAuthInvalidationIfCurrent` (`NonCancellable` + `withAuthStateLock`). Lock order `employeeSyncLock` → `tokenRefreshLock` → `authStateLock` respected everywhere; zero network calls inside `authStateLock`. Minor residual edge case noted in `F-04`. |
| D-8 permission-grant device ID & `onAlreadyActive` | **CONFIRMED (static)** | `MainActivity.kt:177-186` resolves canonical `authStore.getSession()?.deviceId` and passes `onAlreadyActive`. |
| D-9 serialization failure guard | **CONFIRMED (static)** | `SyncWorker.kt:611-626` explicitly catches serialization exceptions and calls `pauseQueueForConfiguration(httpStatus=0, errorCode="SERIALIZATION_ERROR")`. No `getOrDefault(0)` fallback. |
| D-10 notification stop `EXTRA_DEVICE_ID` | **CONFIRMED (static)** | `GpsTrackingForegroundService.kt:310-321` attaches `EXTRA_DEVICE_ID`; `ACTION_STOP` keeps DB fallback (`line 131`). |
| Room integrity & Partial ACK disabled | **CONFIRMED (static)** | `AgriTrackDatabase.kt` version `5`, migrations 1→5 intact, zero `DELETE FROM`, zero `fallbackToDestructiveMigration`; `ENABLE_PARTIAL_ACK_V1 = false`, `BACKEND_PARTIAL_ACK_VERIFIED = false` (`app/build.gradle.kts:30-59`, `SyncCapabilities.kt:17-29`). |

### Contradicted or Incomplete Phase 5.5-E Claims
1. **D-5 "repeated 429s never duplicate or lose delayed retry" — CONTRADICTED (`F-01`, HIGH):**  
   `SyncScheduler.scheduleDelayedRetry` (`SyncScheduler.kt:108-112`) calls `enqueueUniqueWork(rateLimitRetryWorkName(employeeId), ExistingWorkPolicy.KEEP, request)`. When the `agritrack_rate_limit_retry_$employeeId` worker itself is `RUNNING` and hits a consecutive `429` (or wakes before a longer cooldown expires), `KEEP` is a silent no-op and `SyncWorker` returns `Result.success()` (`SyncWorker.kt:170-178, 216, 360`), dropping the follow-up delayed retry until the 15-minute periodic worker or a manual tap.
2. **D-5 "caps against backward wall-clock jumps so syncing can never be paused longer than `MAX_DELAY_MS`" — CONTRADICTED (`F-02`, MEDIUM-HIGH):**  
   `SyncCoordinator.kt:101-102` returns `remaining.coerceAtMost(RetryAfterParser.MAX_DELAY_MS)` without clamping or clearing the persisted `untilEpochMs` deadline in `SharedPreferences` or memory. If the wall clock jumps backward by 1 day, sync stays paused for the entire day in repeated 15-minute increments.
3. **D-6 "bounded retries for repeated protocol and 5xx failures" — PARTIALLY INCOMPLETE (`F-03`, MEDIUM):**  
   Batch and outbox `5xx`/`protocol` branches are capped, but: (a) a single shared `retry_count` conflates offline errors, `429`, refresh errors, and protocol/`5xx` errors; (b) `unblockConfigurationQueue` never resets `retry_count`; (c) HTTP `5xx` on `/api/auth/refresh` and unclassified HTTP statuses (`else`) have no cap; (d) final pausing attempts leave `retry_count` at `MAX - 1` instead of `MAX`.
4. **D-12 "`D5 process restart preserves cooldown`" — OVERSTATED:**  
   `Phase55ERemediationTest.kt:586-628` only clears `SyncCoordinator`'s in-memory map while keeping an in-memory `FakeCooldownStore`. It tests *cache hydration*, **not** `SharedPreferencesSyncCooldownStore` `.commit()` persistence or OS process death. No test in the suite directly exercises `SharedPreferencesSyncCooldownStore`.
5. **Minor Phase 5.5-E line-count/metadata accuracy:** File sizes match within 1 trailing newline (e.g., `SyncWorker.kt` 1,540 lines, `SyncCooldownStore.kt` 52 lines, `Phase55ERemediationTest.kt` 786 lines).

---

## 4. D-1 / D-2 Trace Table — All 10 Session Stop Scenarios

| # | Scenario | Code Path | Event / Queue Result | Data Preserved? | False `SYNCED`? |
|---|---|---|---|---|---|
| 1 | `found == true`, matching non-blank `sessionId` | `SyncWorker.kt:1329-1332` | `markSessionEventSynced` → `Synced` | Yes | No |
| 2 | `found == false`, matching `sessionId`, valid ISO `sessionStartedAtIso`, `status` in `{completed, interrupted, closed}` (case-insensitive) | `SyncWorker.kt:1334-1342` | `markSessionEventSynced` → `Synced` | Yes | Depends on backend contract* |
| 3 | `found == false`, matching `sessionId`, valid ISO `sessionStartedAtIso`, non-blank `endedAt` (even if `status` missing/other) | `SyncWorker.kt:1336-1342` | `markSessionEventSynced` → `Synced` *(note: `endedAt` is only checked for `!isNullOrBlank()`, not parsed as ISO)* | Yes | Depends on backend contract* |
| 4 | `found == false`, matching `sessionId`, valid ISO `sessionStartedAtIso`, no closed `status` and blank/null `endedAt` | `SyncWorker.kt:1344-1363` | `pauseQueueForConfiguration` (`SESSION_STOP_UNCONFIRMED`) + event `BLOCKED_CONFIGURATION` + `Result.failure()` | Yes | No |
| 5 | `found == false`, blank/invalid `sessionStartedAtIso` (even if `status`/`endedAt` present) | `SyncWorker.kt:1344-1363` | `pauseQueueForConfiguration` (`SESSION_STOP_MISSING_STARTED_AT`) + event `BLOCKED_CONFIGURATION` + `Result.failure()` | Yes | No |
| 6 | Non-null `found`, missing/blank/mismatched `sessionId` | `SyncWorker.kt:1310-1327` | `retryCount + 1 < 3` → `RETRYABLE_FAILED` + `Result.retry()`; else `pauseQueueForConfiguration` (`SESSION_STOP_ID_MISMATCH`) | Yes | No |
| 7 | Null `stopBody` or null `stopBody.found` | `SyncWorker.kt:1292-1308` | `retryCount + 1 < 3` → `RETRYABLE_FAILED` + `Result.retry()`; else `pauseQueueForConfiguration` (`SESSION_STOP_PROTOCOL_ERROR`) | Yes | No |
| 8 | HTTP `400` / `404` / `UNKNOWN_ENDPOINT` / `INVALID_BATCH` / `SESSION_INVALID` | `SyncWorker.kt:1222-1239` | `SESSION_INVALID` → event `PERMANENT_FAILED` (isolated); others → `pauseQueueForConfiguration` | Yes | No |
| 9 | Orphaned `BLOCKED_CONFIGURATION` row with `sync_queue_state == null` or `PAUSE_NONE` | `SyncWorker.kt:331-340` | `forceUserRecovery = true` calls `dao.unblockConfigurationQueue(employeeId)`, resets to `PENDING` | Yes | No |
| 10 | Recovery after new unrelated config failure (e.g., `409` or `404`) via `forceUserRecovery = true` | `SyncWorker.kt:309-317`, `TrackingDao.kt:430-443` | Unblocks **all** `BLOCKED_CONFIGURATION` rows for that `employeeId` (both stop event and unrelated rows) to `PENDING` and sets `PAUSE_NONE`. Note: `retry_count` is **not** reset (`F-03`). | Yes | No |

*\*Backend confirmation boundary:* Confirmed facts are that `latitude`/`longitude` are accepted and `POST /api/sessions/stop` may return `found: false` when recovering a missing session via valid `startedAtIso`. Whether the backend actually guarantees `sessionId`, `status` (`completed`/`interrupted`/`closed`), and/or `endedAt` on `found: false` responses remains **unverified** (Android assumption).

---

## 5. D-4 Auth Isolation & Lock-Order Audit

### Complete Call-Site Inventory (Verified via `grep` + Full File Reads)
| Operation | Call Site(s) | Locks Held | Network Inside Lock? |
|---|---|---|---|
| `authStore.saveSession` | `MainActivity.kt:287` | `withAuthStateLock(mappedEmployee.employeeId)` | No (HTTP login finishes at line 267) |
| `authStore.saveSession` | `SyncWorker.kt:1472` | `withTokenRefreshLock` → `NonCancellable` → `withAuthStateLock(expectedEmployeeId)` | No (HTTP refresh finishes at line 1412) |
| `authStore.markReauthRequired` | `SyncWorker.kt:267` *(sole call site)* | `NonCancellable` → `withAuthStateLock(guard.employeeId)` (called inside `withEmployeeSyncLock`) | No |
| `authStore.clear` | `MainActivity.kt:337` | `withAuthStateLock(empId)` (checks `current == null \|\| current.employeeId == empId`) | No (best-effort HTTP logout runs at line 357 after lock release) |
| `authStore.clear` | `MainActivity.kt:344` | None *(fallback branch only when `signedInEmployeeId == null`)* | No |
| `bumpSessionGeneration` | `MainActivity.kt:294, 338`; `SyncWorker.kt:272, 1479` | Always inside `withAuthStateLock(employeeId)` | No |
| `withEmployeeSyncLock` | `SyncWorker.kt:289` | Outer lock (level 1) | Wraps full sync pipeline |
| `withTokenRefreshLock` | `SyncWorker.kt:1372` | Middle lock (level 2, key `empId::devId`) | Wraps refresh HTTP call |
| `withAuthStateLock` | `SyncWorker.kt:238, 363, 1373, 1452`; `MainActivity.kt:286, 333` | Leaf lock (level 3, key `empId`) | **Never** |

### Lock-Order & Race Analysis
- **Deadlock freedom:** Strict ordering `employeeSyncLock` → `tokenRefreshLock` → `authStateLock` is enforced across all call sites with zero inversions.
- **Stale 401 / refresh / logout isolation:** `handleAuthInvalidationIfCurrent` (`SyncWorker.kt:226-277`) checks `current != null`, matching `employeeId` & `deviceId.trim()`, matching `refreshToken`, matching `sessionGeneration`, and (for non-refresh `401`) matching `accessToken`. `refreshAccessToken` (`SyncWorker.kt:1451-1488`) checks the same invariants under `NonCancellable` before committing rotated tokens, preventing zombie session resurrection after logout or overwriting a newer login.
- **Residual low-severity race edge cases (`F-04`):**
  1. `SyncWorker.kt:368-377`: `dao.pauseQueueForAuth` runs **outside** `withAuthStateLock` after reading `initialSnapshot`; if `MainActivity.onSignIn` completes between lines 365 and 369, the worker can write `PAUSE_AUTH` over a freshly signed-in session until the next `forceUserRecovery` trigger.
  2. `MainActivity.kt:304`: `dao.unblockAuthQueue` runs after releasing `withAuthStateLock`, before updating UI state.
  3. `MainActivity.kt:344`: `authStore.clear()` fallback when `signedInEmployeeId == null` is outside `withAuthStateLock`.
  4. `withAuthStateLock` is keyed per `employeeId` rather than globally across the single shared `EncryptedSharedPreferences` store; cross-employee `saveSession` calls rely on `SharedPreferencesImpl` internal synchronization (safe for storage consistency, and `handleAuthInvalidationIfCurrent`/`onSignOut` check `current.employeeId`).

---

## 6. D-5 HTTP 429 Durable Cooldown Trace (Scenarios A–J)

| Scenario | Behavior in Actual Source | Verdict |
|---|---|---|
| **A. Valid delta-seconds `Retry-After` on batch/outbox/refresh** | Parsed in `[10s, 15m]`; persisted via `SharedPreferences.commit()`; `scheduleDelayedRetryOnce` schedules `agritrack_rate_limit_retry_$empId`; returns `Result.success()` if scheduled, `Result.retry()` fallback. | **PASS** (first 429) |
| **B. Valid RFC-1123 HTTP-date `Retry-After`** | Parsed relative to `clockMs()` in `[10s, 15m]` (`RetryAfterParser.kt:27-34`). | **PASS** |
| **C. `ExistingWorkPolicy.KEEP` + consecutive 429 or longer cooldown while delayed worker #1 is `RUNNING`** | **DEFECT (`F-01`, HIGH):** When worker #1 on `agritrack_rate_limit_retry_$empId` fires and either (i) gets another `429` (e.g., 120s) or (ii) hits `remainingCooldownMs > 0L` at `SyncWorker.kt:348`, it calls `enqueueUniqueWork(rateLimitRetryWorkName(empId), ExistingWorkPolicy.KEEP, request)`. Because worker #1 itself is `RUNNING` on that unique name, WorkManager **silently no-ops**. `scheduleDelayedRetryOnce` ignores the `Operation` result and returns `true`, so worker #1 returns `Result.success()` and **no follow-up delayed retry is scheduled**. | **FAIL (`F-01`)** |
| **D. Duplicate WorkManager retries on 429** | On first 429 from immediate/periodic worker, returning `Result.success()` when scheduled prevents a second exponential-backoff retry. | **PASS** (first 429) |
| **E. Immediate (`forceUserRecovery = true`) or periodic worker during active cooldown** | Checked before network call at `SyncWorker.kt:343-361`; returns `Result.success()` (if scheduled) or `Result.retry()` without calling the server. *(Caveat: hits `F-01` if invoked from `rateLimitRetryWorkName`.)* | **PASS** |
| **F. Process restart during active cooldown** | `SharedPreferencesSyncCooldownStore` commits `cooldown_until_$empId` synchronously via `.commit()`. `SyncCoordinator.remainingRateLimitDelayMs` hydrates from disk on first check. *(Not tested against real `SharedPreferences` or OS kill.)* | **PASS (static)** |
| **G. Device wall clock moves backward** | **DEFECT (`F-02`, MEDIUM-HIGH):** `remainingRateLimitDelayMs` computes `until - nowEpochMs` and caps only the returned delay via `coerceAtMost(MAX_DELAY_MS)` (`SyncCoordinator.kt:102`). It does **not** clamp or expire `diskUntil`/`memUntil`. A backward jump of 24h pauses sync in 15-minute increments for the full 24h until wall clock catches up. | **FAIL (`F-02`)** |
| **H. Device wall clock moves forward past deadline** | `remaining <= 0L` removes in-memory entry and calls `cooldownStore.clearCooldown(employeeId)` (`SyncCoordinator.kt:94-99`). Sync resumes immediately. | **PASS** |
| **I. Missing or malformed `Retry-After` header** | `RetryAfterParser.parseDelayMs` returns `null`; `recordRateLimit` applies `DEFAULT_FALLBACK_DELAY_MS = 60_000L` (`SyncWorker.kt:195`). | **PASS** |
| **J. Logout while delayed retry exists** | `MainActivity.onSignOut` calls `SyncScheduler.cancelSync(context, empId)` which cancels `periodic`, `immediate`, and `rateLimitRetryWorkName` (`SyncScheduler.kt:115-120`). `cooldownStore` is **not** cleared: different employees are isolated by key (`cooldown_until_$employeeId`); same employee re-login stays rate-limited (note: cannot escape a stuck `F-02` backward-clock cooldown by signing out). | **PASS (with F-02 caveat)** |

---

## 7. D-6 Bounded Retry Safety & Unbounded Path Audit

### Retry Counter Persistence & Boundaries
- **Storage:** Existing Room integer columns `location_records.retry_count` and `session_events_outbox.retry_count` (zero schema change).
- **Constants:** `MAX_PROTOCOL_RETRIES = 3`, `MAX_TRANSIENT_5XX_RETRIES = 5`, `MAX_BISECT_DEPTH = 10` (`SyncWorker.kt:1532-1534`).
- **Off-by-one persistence detail:** For `Empty 200 ACK` (`722`), `InvalidProtocol` (`748`), `5xx` (`975`, `1241`), `START mismatch` (`1145`), and `STOP null/mismatch` (`1294`, `1313`), the check `retryCount + 1 >= MAX_*` runs *before* calling `mark*RetryableFailed`, so the pausing row stays at `retry_count = MAX - 1` (`2` or `4`) rather than `MAX` (`3` or `5`). For `omittedIds` (`774-791`), `applyPartialSyncAck` increments first and then checks `>= MAX_PROTOCOL_RETRIES`, leaving `retry_count = 3`.
- **Shared counter conflation (`F-03a`):** Every `markBatchRetryableFailed` / `markSessionEventRetryableFailed` call increments the single `retry_count` column — including network exceptions (`1003`, `1266`), HTTP `429` (`851`, `1195`), token-refresh `RetryableError` (`676`, `1098`), and unexpected HTTP codes (`993`, `1258`). Offline failures or `429`s prematurely consume the `3`/`5` protocol/`5xx` budget. Also `sliceMaxRetries` (`SyncWorker.kt:643`) uses the max across the entire slice, so one older record can pause 99 fresh records on the first `503`.
- **Missing reset on operator recovery (`F-03b`):** `TrackingDao.unblockConfigurationQueue` (`TrackingDao.kt:430-443`) only sets `sync_status = 'PENDING'` without resetting `retry_count = 0`. After `Sync Now`, a previously exhausted record gets only **1** retry before immediately re-pausing on the next `5xx`/protocol error.
- **Worker restart / new `batchId`:** `retry_count` persists in Room across worker restarts and new random `batchId` values, so counter progression survives restarts and bisection re-batching.
- **Partial ACK & omitted IDs:** Valid `confirmedIds`/`rejectedRecords` commit atomically while `omittedIds` increment `retry_count` and pause with `ACK_INCOMPLETE_EXHAUSTED` at `>= 3` (`SyncWorker.kt:774-804`).

### Remaining Unbounded Retry Paths
1. **`/api/auth/refresh` HTTP `5xx` or network exception (`SyncWorker.kt:1515, 1521` → `404, 676, 1098`):** No `MAX_TRANSIENT_5XX_RETRIES` cap exists on refresh failures; repeated `500`/`502`/`503` on `/api/auth/refresh` retries forever via WorkManager backoff.
2. **Unclassified HTTP status codes (`else` branches at `SyncWorker.kt:991-995` and `1257-1260`):** Any status outside `{2xx, 400, 401, 403, 404, 409, 413, 429, 5xx}` (e.g., `408`, `422`, `451`) loops `Result.retry()` forever with no upper bound.
3. **Pure network / Room persistence exceptions (`SyncWorker.kt:1000-1009, 1265-1267`):** Intentionally unbounded with WorkManager exponential backoff.
4. **Repeated HTTP `429` (`SyncWorker.kt:845-853, 1189-1197, 1507-1514`):** Bounded in *rate* (`Retry-After` / 60s fallback), unbounded in total attempt count (and impacted by `F-01` drop bug).

---

## 8. D-3 Process-Death Refresh-Token Verification

Verified accurately documented in `SyncCoordinator.kt:18-24` and `ANDROID_PHASE_5_5_E_REMEDIATION_REPORT.md` Section 6:
- Neither `Mutex`, `NonCancellable`, nor `SharedPreferences.commit()` provides atomicity between the remote HTTP refresh-token rotation and local storage across `SIGKILL`/LMK/power loss.
- On restart with a stale `refresh-v1`, if the backend rejects it with HTTP `401`, `handleAuthInvalidationIfCurrent` clears tokens, sets `PAUSE_AUTH`, and preserves all queued Room GPS records and session outbox events intact.
- Operational consequence: interactive employee sign-in may be required after a kill inside the exact rotation network window; zero field records are lost.
- No undocumented backend grace period or recovery endpoint is assumed.

---

## 9. Unit Test Quality, Isolation & Coverage Audit (All 108 `@Test` Methods)

### Exact Count (`grep -rcE '^\s*@Test\b' employee-android/app/src/test`)
| Test File | `@Test` Count | Executed | Isolation | Key Assessment |
|---|---:|---:|---|---|
| `RoomMigrationAndDaoTest.kt` | 3 | 0 | Clean (deletes test DBs) | Tests synthetic raw-SQL v1/v4→v5 migrations (`exportSchema = false` prevents Room schema-JSON diff checks). |
| `AuthAndSessionContractTest.kt` | 8 | 0 | Stateless | Good DTO fidelity (`password` vs `passcode`, `endAtIso` vs `endedAtIso`, `employeeId` vs `employeeCode`). No standalone `SessionStopResponseDto` test. |
| `BatchSyncAckDtoTest.kt` | 7 | 0 | Stateless | Good null/missing-field and default-disabled `ENABLE_PARTIAL_ACK_V1`/`BACKEND_PARTIAL_ACK_VERIFIED` checks. |
| `BatchAckValidatorTest.kt` | 13 | 0 | Stateless | Thorough overlap/duplicate/unknown/omitted/`batchId` validation coverage. |
| `RetryAfterParserTest.kt` | 4 | 0 | Stateless | Covers delta-seconds bounds, RFC-1123 HTTP-date, blank/malformed returning `null`. |
| `SyncWorkerPartialAckTest.kt` | 31 | 0 | Clean (clears `SyncCoordinator` & `EMP-001` prefs) | Strong partial-ACK/legacy/rollback/401/403/404/400 checks. Test 17 (`HTTP 429`) omits `Retry-After` and relies on uninitialized WorkManager returning `Result.retry()` fallback; never checks 60s cooldown persistence. |
| `Phase55CIntegrationBlockersTest.kt` | 21 | 0 | Clean (clears `SyncCoordinator` & `EMP-001`/`EMP-A`/`EMP-B` prefs) | Good concurrency, 403/401/409/413/429 tests. **Weak spot:** line 466 (`stale refresh response`) omits `SyncCoordinator.bumpSessionGeneration`, so it tests only `refreshToken` mismatch, not the `generation` guard. Lines 542/559 do not assert `sync_queue_state.pause_type`. `HTTP 429` test (line 778) relies on uninitialized WorkManager fallback. |
| `Phase55ERemediationTest.kt` | 21 | 0 | Clean (uses per-test `FakeCooldownStore`, clears `SyncCoordinator`) | Covers D-1, D-2, D-4, D-5, D-6, pre-flight 413, `LocationUploadDto` `latitude`/`longitude`. **Gaps flagged below.** |
| **Total** | **108** | **0** | **Execution-order independent (static)** | |

### Specific Test Gaps & Misleading Assertions
1. **Zero direct tests of `SharedPreferencesSyncCooldownStore`:** Only `.clearCooldown` is ever called on it in tests; `Phase55ERemediationTest.kt` uses in-memory `FakeCooldownStore`.
2. **Misleading process-death test label:** `Phase55ERemediationTest.kt:586` (`D5 process restart preserves cooldown...`) only clears `SyncCoordinator`'s in-memory map — it does **not** test `SharedPreferences` persistence or real OS process death.
3. **No WorkManager scheduling test for `F-01`:** `Phase55ERemediationTest.kt:631` only asserts work-name string inequality; no test uses `WorkManagerTestInitHelper` to verify `KEEP` vs consecutive 429 rescheduling from a `RUNNING` worker.
4. **No backward wall-clock jump test (`F-02`):** `remainingRateLimitDelayMs` is never tested with a backward jump > `MAX_DELAY_MS`.
5. **D-6 tests skip full multi-attempt loops & post-recovery:** `Phase55ERemediationTest.kt:330, 351, 640, 659, 678` pre-seed `retryCount = MAX - 1` directly, missing the off-by-one persistence and missing `retry_count` reset check after `forceUserRecovery`.
6. **Misleading test name:** `Phase55ERemediationTest.kt:291` (`D1 session stop found false without valid startedAtIso ... and recovers on forceUserRecovery`) never actually executes a `forceUserRecovery = true` run.
7. **Missing `null` header test in `Phase55ERemediationTest.kt:503`:** Only tests `"garbage-header"`, not an absent `Retry-After` header.
8. **SDK target mismatch:** Robolectric tests pin `@Config(sdk = [34])` while `compileSdk = 35` / `targetSdk = 35`.

---

## 10. Build, Runtime & Static Check Results

### Toolchain Availability Check (Executed)
- `which java javac kotlinc gradle` → **none found**
- Android/Java/Gradle/Kotlin environment variables → **none set**
- `/opt/android-sdk` → **No such file or directory**
- `git status -s` → `fatal: not a git repository (or any of the parent directories): .git`

### Required Gradle Tasks (ALL NOT EXECUTED)
| Command | Status |
|---|---|
| `./gradlew :app:compileDebugKotlin` | **NOT EXECUTED** (no JDK/Gradle/SDK) |
| `./gradlew :app:testDebugUnitTest` | **NOT EXECUTED** (0/108 tests run) |
| `./gradlew :app:lintDebug` | **NOT EXECUTED** |
| `./gradlew :app:assembleDebug` | **NOT EXECUTED** |

### Read-Only Static Checks Executed
- Exact `@Test` count (`grep -rcE '^\s*@Test\b' employee-android/app/src/test`): **108** across 8 files.
- Auth / lock / generation / invalidation call-site `grep` across `employee-android/app/src/main/`: verified complete inventory above.
- Cooldown / WorkManager `ExistingWorkPolicy` / `enqueueUnique` `grep` across `employee-android/app/src/main/`: verified exact sites above.
- `DELETE FROM` / `fallbackToDestructiveMigration` `grep`: **0** matches in `employee-android/app/src/main/`.
- Bare `markSessionEventsBlocked` `grep`: **0** calls outside `TrackingDao.kt:361,394`.
- `ENABLE_PARTIAL_ACK_V1` / `BACKEND_PARTIAL_ACK_VERIFIED`: both default to `false`.
- `android:process` / `usesCleartextTraffic`: no multi-process override; `android:allowBackup="false"`; `network_security_config.xml` restricts cleartext to `10.0.2.2`, `127.0.0.1`, `localhost`.

*Note:* Static inspection is **not** a substitute for Gradle compilation, Lint, or executing the 108 unit tests under JDK 17 + Android SDK 35.

---

## 11. Prioritized Remaining Defects & External Dependencies

1. **`F-01` (HIGH — Android source):** Fix `SyncScheduler.scheduleDelayedRetry` / `SyncWorker.recordRateLimit` so a `RUNNING` rate-limit retry worker hitting a consecutive `429` (or early wakeup) reliably schedules a follow-up delayed retry (e.g., use `ExistingWorkPolicy.REPLACE` or `APPEND_OR_REPLACE` only when self-rescheduling from the active rate-limit worker, and inspect the WorkManager enqueue result instead of blindly returning `true`).
2. **`F-02` (MEDIUM-HIGH — Android source):** In `SyncCoordinator.remainingRateLimitDelayMs`, clamp/persist any backward-clock-inflated deadline downward to `nowEpochMs + MAX_DELAY_MS` (or track monotonic deadline metadata alongside wall clock) so a backward wall-clock jump cannot stall sync for longer than `MAX_DELAY_MS` total.
3. **`F-03` (MEDIUM — Android source):** Separate or reset retry counters cleanly so offline errors / HTTP `429` / operator `forceUserRecovery` do not prematurely exhaust protocol/`5xx` caps; decide explicit upper bounds for `/api/auth/refresh` HTTP `5xx` and unclassified HTTP statuses (`else`); align `retry_count` increment on the final pausing attempt.
4. **`F-04` (LOW — Android source):** Tighten `SyncWorker.kt:368-377` (`pauseQueueForAuth` under `withAuthStateLock` re-check) and `MainActivity.kt:344` (`authStore.clear()` under lock or guarded read).
5. **External CI Verification (BLOCKER):** Run `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` with JDK 17 + Android SDK 35 (`gradle-8.10.2-bin.zip`), plus add unit tests for `SharedPreferencesSyncCooldownStore`, `WorkManagerTestInitHelper` `F-01` self-rescheduling, `F-02` backward clock jump, and full `F-03` retry loops.
6. **External Backend Contract Dependency (`D-2`):** Confirm exact JSON fields guaranteed by `POST /api/sessions/stop` when `found: false`.
7. **Inherent Architecture Note (`D-3`):** Confirm acceptable UX/ops expectation for interactive reauth after OS kill during rotating refresh-token call.

---

## 12. Strict Read-Only & Isolation Confirmations

- **Zero source, test, Gradle, manifest, dependency, schema, migration, or workflow files modified, created, deleted, renamed, or formatted** inside `employee-android/`.
- **Only file created in this audit:** `/ANDROID_PHASE_5_5_F_INDEPENDENT_VERIFICATION_REPORT.md`.
- **Central Backend & Admin Dashboard:** Neither accessed, read, nor modified.
- **Partial ACK:** Confirmed **disabled** (`ENABLE_PARTIAL_ACK_V1 = false`, `BACKEND_PARTIAL_ACK_VERIFIED = false`).
- **Git / Deployment:** Zero commits, pushes, tags, releases, or deployments executed (workspace is not a git repository).
