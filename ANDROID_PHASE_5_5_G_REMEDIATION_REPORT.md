# AgriTrack — Phase 5.5-G Remediation Report
## Focused Remediation of Independent Audit Findings F-01 through F-04

**Target Workspace:** Employee Android App (`employee-android/`) ONLY  
**Execution Date:** 2026-12-21  
**Baseline Audit:** Phase 5.5-F Independent Verification Audit (`ANDROID_PHASE_5_5_F_INDEPENDENT_VERIFICATION_REPORT.md`)  
**Verdict:** **`BLOCKED`** *(all code and regression tests implemented and statically checked; runtime Gradle compilation, lint, and unit tests could NOT be executed in this container due to missing JDK/Gradle/Kotlin/Android SDK toolchain, and Central Backend D-2 `found:false` response contract verification remains open)*

---

## 1. Executive Summary

Phase 5.5-G implemented focused source remediations and regression unit tests inside `employee-android/` addressing every finding from Phase 5.5-F (F-01 through F-04), without altering backend API endpoints, request/response contracts, GPS payload field names (`latitude`/`longitude`), authentication token semantics, Room schema version (`5`), or Partial ACK flags.

| Finding | Remediation Summary | Status (Source / Static) | Runtime Verification |
| :--- | :--- | :--- | :--- |
| **F-01** | Reliable HTTP 429 self-rescheduling on `agritrack_rate_limit_retry_$employeeId` using `APPEND_OR_REPLACE` while `RUNNING`, tag `TAG_RATE_LIMIT_RETRY`, `Operation.result.get()` wait, and post-enqueue `WorkInfo` state check (`ENQUEUED`/`BLOCKED`). Falls back to `Result.retry()` if unconfirmed. | **FIXED** | `NOT EXECUTED` (no JDK/SDK) |
| **F-02** | Backward wall-clock jump protection in `SyncCoordinator.remainingRateLimitDelayMs` clamping **both** in-memory and persisted `SharedPreferencesSyncCooldownStore` deadlines downward to `nowEpochMs + MAX_DELAY_MS`, plus conditional expiry clearing (`clearCooldownIfAtMost`). | **FIXED** | `NOT EXECUTED` (no JDK/SDK) |
| **F-03** | Transient paths (network exceptions, HTTP `429`, refresh `RetryableError`) no longer increment `retry_count`; `retry_count` increments first before threshold checks (no off-by-one); mixed batches only pause when all slice records reach `maxAttempts`; operator recovery (`unblockConfigurationQueue`) resets `retry_count = 0` strictly for `BLOCKED_CONFIGURATION`; added finite caps `MAX_UNCLASSIFIED_HTTP_RETRIES = 5` and `MAX_REFRESH_5XX_RETRIES = 5`. | **FIXED** | `NOT EXECUTED` (no JDK/SDK) |
| **F-04** | Atomic auth state hardening across `SyncWorker` (initial snapshot, `PAUSE_AUTH` `forceUserRecovery`, and `403`/`DeniedPreserveTokens` via `pauseQueueForAuthIfCurrent`) and `MainActivity` (`onSignIn` `unblockAuthQueue` under `authStateLock`, `onSignOut` fallback locking with null-session recheck). Zero network calls under `authStateLock`. | **FIXED** | `NOT EXECUTED` (no JDK/SDK) |
| **Tests** | Fixed `FakeCooldownStore` contract, isolated WorkManager-dependent fallback tests (`delayedRetrySchedulerOverride = { _, _, _ -> false }`), corrected misleading test names/coverage, and added `Phase55GRemediationTest.kt` (20 new `@Test` cases; total **128** across **9** files). | **FIXED** | `NOT EXECUTED` (no JDK/SDK) |

---

## 2. Workspace Isolation & Unchanged Guarantees

- **Modified paths:** Exclusively inside `employee-android/` plus this report file (`ANDROID_PHASE_5_5_G_REMEDIATION_REPORT.md`).
- **Central Backend & Admin Dashboard:** Not accessed, inspected, or modified.
- **API & GPS contracts:** Unchanged (`latitude` and `longitude` field names preserved; endpoints untouched).
- **Room database schema:** Unchanged at `version = 5` (`AgriTrackDatabase.kt:38`). No migrations added, no `DELETE FROM` queries, no `fallbackToDestructiveMigration` (`0` hits across `app/src/main`).
- **Partial ACK status:** **Remains DISABLED by default** (`employee-android/app/build.gradle.kts:30-46`, `SyncCapabilities.kt:8-20`):
  - `ENABLE_PARTIAL_ACK_V1 = false` (default when `AGRITRACK_ENABLE_PARTIAL_ACK_V1` is unset/not `"true"`).
  - `BACKEND_PARTIAL_ACK_VERIFIED = false` (default when `AGRITRACK_BACKEND_PARTIAL_ACK_VERIFIED` is unset/not `"true"`).
- **Auth invalidation safety:** Single call site for `authStore.markReauthRequired(...)` remains at `SyncWorker.kt:272` inside `handleAuthInvalidationIfCurrent`.
- **Git / deployment actions:** None performed (no git repository in workspace; no commits, pushes, staging, or deploys).

---

## 3. Files Modified and Created

### Production Source (`employee-android/app/src/main/`)
1. `employee-android/app/src/main/java/com/agritrack/field/sync/SyncCooldownStore.kt` (119 lines)
2. `employee-android/app/src/main/java/com/agritrack/field/sync/SyncCoordinator.kt` (149 lines)
3. `employee-android/app/src/main/java/com/agritrack/field/sync/SyncScheduler.kt` (175 lines)
4. `employee-android/app/src/main/java/com/agritrack/field/data/local/dao/TrackingDao.kt` (549 lines)
5. `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt` (519 lines)
6. `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt` (1,671 lines)

### Unit Tests (`employee-android/app/src/test/`)
7. `employee-android/app/src/test/java/com/agritrack/field/sync/Phase55ERemediationTest.kt` (836 lines) — updated
8. `employee-android/app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` (1,089 lines) — updated
9. `employee-android/app/src/test/java/com/agritrack/field/sync/Phase55CIntegrationBlockersTest.kt` (864 lines) — updated
10. `employee-android/app/src/test/java/com/agritrack/field/sync/Phase55GRemediationTest.kt` (826 lines) — **created**

---

## 4. F-01 — Reliable HTTP 429 Self-Rescheduling

### Root Cause (Phase 5.5-F)
Previously, `SyncScheduler.scheduleDelayedRetry` used `ExistingWorkPolicy.KEEP` unconditionally. When the running rate-limit worker itself received another HTTP `429` or woke up early before the cooldown expired, `KEEP` silently kept the currently `RUNNING` work item without queuing a successor. Returning `Result.success()` then dropped the retry chain until a much later periodic/manual trigger.

### Remediation
- **`SyncScheduler.kt`:**
  - Added `const val TAG_RATE_LIMIT_RETRY = "agritrack_rate_limit_retry"` (`line 19`) and attached it to every delayed retry `OneTimeWorkRequest` (`line 134`).
  - Updated `scheduleDelayedRetry(context, employeeId, deviceId, delayMs, isSelfReschedule = false, replaceIfEnqueued = false): Boolean` (`lines 103-162`):
    - Queries existing unique work via `wm.getWorkInfosForUniqueWork(workName).get().orEmpty()`.
    - Computes `hasRunning` and `hasPendingFuture` (`ENQUEUED` or `BLOCKED`).
    - Returns `true` early without duplicating work when `hasPendingFuture && (!replaceIfEnqueued || hasRunning)`.
    - Selects `ExistingWorkPolicy.APPEND_OR_REPLACE` when `isSelfReschedule || hasRunning` (chains a successor after the running worker finishes without cancelling it or silently dropping the retry), otherwise `ExistingWorkPolicy.REPLACE` (allows extending an idle `ENQUEUED` cooldown).
    - Blocks on `wm.enqueueUniqueWork(workName, policy, request).result.get()` and verifies via `getWorkInfosForUniqueWork` that `request.id` (or an existing pending future work when `!replaceIfEnqueued`) is in `ENQUEUED` or `BLOCKED` state before returning `true`.
- **`SyncWorker.kt`:**
  - `scheduleDelayedRetryOnce` (`lines 160-182`) passes `isSelfReschedule = tags.contains(SyncScheduler.TAG_RATE_LIMIT_RETRY)` and `replaceIfEnqueued` (`true` from `recordRateLimit` at `line 212`; `false` from cooldown gate at `line 474`).
  - Wraps scheduling in `runCatching { ... }.getOrDefault(false)` so exceptions or unconfirmed enqueues return `false`, causing `SyncWorker` to return `Result.retry()` instead of `Result.success()`.
  - `recordRateLimit` (`lines 192-220`) never lets a shorter/older worker shorten a longer cooldown because `SyncCoordinator.recordRateLimitCooldown` and `SharedPreferencesSyncCooldownStore.setCooldownUntilMs` only update monotonically (`untilEpochMs > existing`).

---

## 5. F-02 — Backward Wall-Clock Jump Protection

### Root Cause (Phase 5.5-F)
A backward NTP/user wall-clock jump could make `persistedUntilEpochMs - nowEpochMs` exceed `RetryAfterParser.MAX_DELAY_MS` (15 minutes). Clamping only the returned delay left the oversized deadline persisted on disk, stalling subsequent wakeups.

### Remediation
- **`SyncCooldownStore.kt`:**
  - Added `clearCooldownIfAtMost(employeeId, maxUntilEpochMs)` (default interface method + synchronized `.commit()` override at `lines 77-84`) so expiry checks never delete a newer cooldown written concurrently.
  - Added abstract `clampCooldownAtMost(employeeId, maxAllowedUntilEpochMs)` implemented synchronously in `SharedPreferencesSyncCooldownStore` (`lines 86-93`).
- **`SyncCoordinator.kt`:**
  - Updated `remainingRateLimitDelayMs` (`lines 89-134`):
    - Forward jump / expired deadline (`remaining <= 0L`): conditionally removes in-memory entry (`remove(employeeId, memUntil)`) and disk entry (`clearCooldownIfAtMost(employeeId, nowEpochMs)`).
    - Backward jump (`remaining > MAX_DELAY_MS`): clamps **both** `rateLimitUntilMs` and `cooldownStore.clampCooldownAtMost(employeeId, nowEpochMs + MAX_DELAY_MS)` downward to `maxAllowedUntil` and returns `MAX_DELAY_MS`.
    - Process-restart cache hydration uses `compute` monotonically (`diskUntil > existing`).
- **Explicit Wall-Clock Limitation (no overclaiming):**
  - Android `System.currentTimeMillis()` is wall-clock time persisted across process death and reboots (unlike `SystemClock.elapsedRealtime()`, which resets on reboot). It cannot guarantee monotonic elapsed-time accuracy across device reboots or manual clock changes. This remediation bounds the worst-case stall from any clock jump to `RetryAfterParser.MAX_DELAY_MS` (15 minutes) without claiming monotonic guarantees across reboots.

---

## 6. F-03 — Retry Counter Correctness & Recovery Resets

### Root Causes (Phase 5.5-F)
- Ordinary network failures, HTTP `429`, and refresh `RetryableError` could burn protocol/`5xx` retry budgets.
- Checking `retryCount >= maxAttempts` before incrementing created an off-by-one discrepancy on persisted counts.
- Mixed batches containing one older record could prematurely pause fresh records on attempt 1.
- Unclassified HTTP `else` statuses and `/api/auth/refresh` HTTP `5xx` lacked finite retry caps.
- `unblockConfigurationQueue` did not reset `retry_count = 0` for `BLOCKED_CONFIGURATION` rows.

### Remediation
- **`TrackingDao.kt`:**
  - Added `getSessionEventById(eventId)` (`lines 79-80`).
  - Added non-incrementing `markSessionEventTransientRetryable(eventId, errorMessage)` (`lines 82-88`) and `markBatchTransientRetryable(employeeId, failedIds, errorMessage)`.
  - Added `unblockAndResetSessionEvents(employeeId, blockedStatus)` and `unblockAndResetLocationRecords(employeeId, blockedStatus)` resetting `retry_count = 0` strictly when called by `unblockConfigurationQueue` (`lines 470-471`) for `SyncStatus.BLOCKED_CONFIGURATION` (never during ordinary sync; `unblockAuthQueue` does not reset `retry_count`).
- **`SyncCooldownStore.kt`:**
  - Added synchronized SharedPreferences-backed `getRefreshFailureCount`, `incrementRefreshFailureCount`, and `clearRefreshFailureCount` using key prefix `refresh_5xx_count_` (`lines 95-116`) — no Room schema change required.
- **`SyncWorker.kt`:**
  - Added `MAX_UNCLASSIFIED_HTTP_RETRIES = 5` (`line 1664`) and `MAX_REFRESH_5XX_RETRIES = 5` (`line 1665`).
  - Added `handleBoundedBatchFailure` (`lines 331-357`): calls `dao.markBatchRetryableFailed` first, reads back updated rows via `dao.getLocationRecordsByIds`, and pauses only when `updated.isNotEmpty() && updated.all { it.retryCount >= maxAttempts }` (eliminates off-by-one and prevents 1 old record from prematurely pausing fresh records).
  - Added `handleBoundedOutboxFailure` (`lines 363+`): increments first, reads back via `getSessionEventById`, pauses once `retryCount >= maxAttempts`.
  - Transient paths (network exceptions, HTTP `429`, refresh `RetryableError`) use non-incrementing `markBatchTransientRetryable` / `markSessionEventTransientRetryable`.
  - Refresh endpoint (`lines 1596, 1632-1651`): valid `200` rotation clears `refreshFailureCount`; `5xx`/unclassified HTTP `else` increments `refreshFailureCount` and returns `DeniedPreserveTokens(errorCode = "REFRESH_RETRY_EXHAUSTED", pauseConfiguration = true)` at `>= MAX_REFRESH_5XX_RETRIES` (preserving tokens and Room records); network exceptions do not increment `refreshFailureCount`.
  - Operator recovery (`forceUserRecovery` at `lines 425-461`) resets `refreshFailureCount` alongside `unblockConfigurationQueue`.

---

## 7. F-04 — Auth State Race Hardening

### Root Cause (Phase 5.5-F)
In-flight HTTP `403` / `DeniedPreserveTokens` responses and sign-in/sign-out transitions could race against concurrent credential changes, allowing stale workers to pause newly signed-in sessions or logout fallback code to clear a concurrently created session.

### Remediation
- **Lock ordering invariant preserved:** `employeeSyncLock -> tokenRefreshLock -> authStateLock` (`SyncCoordinator.kt:13-16`). Zero network calls occur inside `authStateLock`.
- **`SyncWorker.kt`:**
  - Added `pauseQueueForAuthIfCurrent(...)` (`lines 289-323`) wrapped in `withContext(NonCancellable)` + `SyncCoordinator.withAuthStateLock(guard.employeeId)`:
    - If `current == null` or identity/device mismatch: returns `Result.failure()` without writing `PAUSE_AUTH`.
    - If `current.refreshToken != guard.refreshToken` or `currentGen != guard.generation`: returns `Result.retry()` without pausing the newer session.
    - Otherwise executes `dao.pauseQueueForAuth(...)` and returns `Result.failure()`.
  - Used across all `403` and `DeniedPreserveTokens(pauseConfiguration = false)` paths (`lines 547, 824, 978, 1239, 1322`).
  - Initial session snapshot, `pauseQueueForAuth`, `PAUSE_AUTH` `forceUserRecovery` unblock, and refresh `accessExpiresAtMs` check run atomically under `withAuthStateLock`.
- **`MainActivity.kt`:**
  - In `onSignIn` (`lines 287-301`): `authStore.saveSession`, `SyncCoordinator.bumpSessionGeneration`, and `dao.unblockAuthQueue` execute atomically inside `SyncCoordinator.withAuthStateLock(mappedEmployee.employeeId)` (zero network calls), followed by `SharedPreferencesSyncCooldownStore(applicationContext).clearRefreshFailureCount(mappedEmployee.employeeId)`.
  - In `onSignOut` (`lines 335-363`): resolves `resolvedEmpId = empId ?: authStore.getSession()?.employeeId?.trim()?.takeIf { it.isNotEmpty() }`. When non-null, clears and bumps generation inside `withAuthStateLock(resolvedEmpId)` only if current session still belongs to `resolvedEmpId`, and cancels sync on `resolvedEmpId`. When `null`, locks fallback key (`authStore.getReauthNotice()?.employeeId?.trim()?.takeIf { it.isNotEmpty() } ?: "__signed_out__"`) and calls `authStore.clear()` only if `authStore.getSession() == null`.

---

## 8. Test Suite Remediation & Regression Coverage

### Existing Test Fixes
1. **`Phase55ERemediationTest.kt`:**
   - Implemented `clearCooldownIfAtMost`, `clampCooldownAtMost`, `getRefreshFailureCount`, `incrementRefreshFailureCount`, and `clearRefreshFailureCount` in `FakeCooldownStore` (`lines 94-129`) to match the updated `SyncCooldownStore` interface.
   - Fixed `D1 session stop found false without valid startedAtIso sets PAUSE_CONFIGURATION and recovers on forceUserRecovery` (`lines 291-320`) so it actually executes `forceUserRecovery = true` (verifying safe re-pause while backend returns `found:false`, then clean recovery once backend returns `found:true`).
   - Renamed `D5 process restart preserves cooldown...` to `D5 in-memory cache wipe hydrates cooldown from SyncCooldownStore and blocks sync until expiry` (`line 586` -> shifted with additions to `line 631`) so the test name accurately reflects what it exercises.
   - Added exact persisted `retryCount` assertions on D-6 exhaustion tests (`MAX_PROTOCOL_RETRIES` / `MAX_TRANSIENT_5XX_RETRIES`).
2. **`SyncWorkerPartialAckTest.kt`:**
   - Added optional `delayedRetrySchedulerOverride` parameter to `buildWorker(...)` (`lines 172-191`) and passed `{ _, _, _ -> false }` in Test 17 (`HTTP 429 marks RETRYABLE_FAILED and requests retry`, `lines 595-603`) to prevent JVM execution-order flakiness after `WorkManagerTestInitHelper` initializes WorkManager in another test class.
3. **`Phase55CIntegrationBlockersTest.kt`:**
   - Added optional `delayedRetrySchedulerOverride` parameter to `buildWorker(...)` (`lines 129-155`) and passed `{ _, _, _ -> false }` in `HTTP 429 Retry-After schedules cooldown and blocks immediate retry loop` (`lines 796-815`) for execution-order independence.

### New Test File: `Phase55GRemediationTest.kt` (20 `@Test` methods)
- **F-01 (4 tests, including real `WorkManagerTestInitHelper` + `SynchronousExecutor` + `TestDriver`):**
  - Consecutive HTTP `429` from a running worker tagged `TAG_RATE_LIMIT_RETRY` reliably queues a single follow-up retry without duplicate chains (`retryCount` stays `0`).
  - Early wakeup before cooldown expiry self-reschedules without hitting the server.
  - Extending an idle `ENQUEUED` cooldown replaces it (`replaceIfEnqueued = true`), while a non-replacing check keeps the existing pending retry (`replaceIfEnqueued = false`).
  - Scheduling failure (`delayedRetrySchedulerOverride = { _, _, _ -> false }`) returns `Result.retry()` (never `Result.success()`).
- **F-02 (4 tests, using real `SharedPreferencesSyncCooldownStore`):**
  - Persistence across `SyncCoordinator` cache wipe and brand-new `SharedPreferencesSyncCooldownStore(context)` instance.
  - 20-minute backward clock jump clamps both in-memory and persisted deadlines to `now + MAX_DELAY_MS` and clears right after expiry.
  - 24-hour backward clock jump after cache wipe never stalls beyond `MAX_DELAY_MS`.
  - Forward jump clears expired cooldown without wiping a concurrent newer cooldown (`clearCooldownIfAtMost`).
- **F-03 (8 tests, full retry loops from `retryCount = 0`):**
  - Ordinary network failures (`DISCONNECT_AT_START` × 6) and HTTP `429` do not increment `retry_count`.
  - Full HTTP `503` batch sequence (`1..4 -> retry()`, `5 -> failure()`, exact `retryCount == 5`, `SERVER_RETRY_EXHAUSTED`), plus `forceUserRecovery` reset allowing full 5 retries again.
  - Full `InvalidProtocol` ACK sequence across worker restarts and new `batchId`s (`1..2 -> retry()`, `3 -> failure()`, exact `retryCount == 3`).
  - Mixed batch (1 record at `retryCount = 4` + 2 fresh records at `0`) hitting `503` stays `RETRYABLE_FAILED` without pausing on attempt 1.
  - Unclassified HTTP `418` batch pauses at `MAX_UNCLASSIFIED_HTTP_RETRIES = 5` (`UNEXPECTED_HTTP_RETRY_EXHAUSTED`).
  - Unclassified HTTP `418` outbox pauses at `MAX_UNCLASSIFIED_HTTP_RETRIES = 5` (`UNEXPECTED_HTTP_RETRY_EXHAUSTED`).
  - `/api/auth/refresh` HTTP `503` pauses at `MAX_REFRESH_5XX_RETRIES = 5` (`REFRESH_RETRY_EXHAUSTED`, tokens and records preserved) and resets on `forceUserRecovery` + `200` rotation.
  - Outbox `STOP` `sessionId` mismatch full sequence (`1..2 -> retry()`, `3 -> failure()`, exact `retryCount == 3`).
- **F-04 (4 tests):**
  - Stale batch `403` after concurrent sign-in/generation bump returns `Result.retry()` without pausing new session.
  - Stale batch `403` after logout returns `Result.failure()` without writing `PAUSE_AUTH` over logged-out state.
  - Stale refresh `403` after generation bump returns `Result.retry()` without pausing newly signed-in session.
  - Refresh `200` after generation-only bump does not call `saveSession`, preserves `old-rt`, and completes batch without overwriting credentials.

### Exact Test Count Inventory (128 `@Test` methods across 9 files)

| File | `@Test` Count |
| :--- | ---: |
| `data/local/RoomMigrationAndDaoTest.kt` | 3 |
| `data/remote/AuthAndSessionContractTest.kt` | 8 |
| `data/remote/BatchSyncAckDtoTest.kt` | 7 |
| `sync/BatchAckValidatorTest.kt` | 13 |
| `sync/Phase55CIntegrationBlockersTest.kt` | 21 |
| `sync/Phase55ERemediationTest.kt` | 21 |
| `sync/Phase55GRemediationTest.kt` | 20 |
| `sync/RetryAfterParserTest.kt` | 4 |
| `sync/SyncWorkerPartialAckTest.kt` | 31 |
| **TOTAL** | **128** |

*(Baseline prior to Phase 5.5-G: 108 `@Test` methods across 8 files; delta: +20 `@Test` methods, +1 test file.)*

---

## 9. Executed Static Checks vs Unexecuted Gradle Tasks

### Executed Checks (PASSED)
1. **Toolchain check:** `which java javac kotlinc gradle` → none present; `/opt/android-sdk` absent.
2. **Kotlin delimiter balance check** (Python lexer handling `//`, `/* */`, `"""..."""`, `"..."`, `'...'`, and backtick identifiers across all 10 modified/created files): **10/10 OK**.
3. **Leftover identifier check in `SyncWorker.kt`:**
   - `\bsliceMaxRetries\b`: `0` hits.
   - `\binitialSnapshot\b`: `0` hits.
   - `\bstored\b`: `1` hit (KDoc comment at line 227 only).
4. **DAO method reference check:** `31` `dao.*` method calls across `SyncWorker.kt`, `MainActivity.kt`, and `Phase55GRemediationTest.kt`; **`0` missing** from `TrackingDao.kt`.
5. **Security & schema invariants:**
   - `markReauthRequired(` call sites in `app/src/main`: **1** (`SyncWorker.kt:272`).
   - `DELETE FROM` in `app/src/main`: **0**.
   - `fallbackToDestructiveMigration` in `app/src/main`: **0**.
   - Room `@Database` version: **5** (`AgriTrackDatabase.kt:38`).
   - `ENABLE_PARTIAL_ACK_V1` default: **`false`** (`app/build.gradle.kts:30-37, 58`).
   - `BACKEND_PARTIAL_ACK_VERIFIED` default: **`false`** (`app/build.gradle.kts:39-46, 59`).

### Unexecuted Gradle Tasks (`NOT EXECUTED`)
Because JDK 17, Gradle 8.10.2, Kotlin compiler, and Android SDK 35 are not installed in this container:

| Command / Task | Result |
| :--- | :--- |
| `./gradlew :app:compileDebugKotlin` | **`NOT EXECUTED`** (toolchain missing) |
| `./gradlew :app:testDebugUnitTest` | **`NOT EXECUTED`** (toolchain missing) |
| `./gradlew :app:lintDebug` | **`NOT EXECUTED`** (toolchain missing) |
| `./gradlew :app:assembleDebug` | **`NOT EXECUTED`** (toolchain missing) |

---

## 10. Static Limitations & Remaining Risks

1. **No Kotlin/Gradle compilation proof:** Python static checks catch delimiter mismatches, missing DAO method names, and leftover symbols, but cannot replace `kotlinc`/KSP/Robolectric/WorkManager runtime verification. Specifically, run `Phase55GRemediationTest` first in CI to verify `WorkManagerTestInitHelper` + `SynchronousExecutor` + `TestDriver` interaction under Robolectric 4.14.1 / WorkManager 2.9.1.
2. **Wall-clock reboot behavior (F-02):** `System.currentTimeMillis()` does not provide monotonic elapsed-time guarantees across device reboots; backward jumps are bounded to `MAX_DELAY_MS` (15 minutes).
3. **Refresh-token rotation atomicity:** As noted in `SyncCoordinator.kt:22-24`, in-process locks cannot guarantee atomic remote-rotation + local-persistence across sudden OS process kill mid-HTTP-response without backend grace/idempotency support.
4. **Refresh failure counter reset timing in `MainActivity.onSignIn`:** `clearRefreshFailureCount` runs immediately after releasing `withAuthStateLock` on `Dispatchers.IO` (`MainActivity.kt:300-301`), which is non-blocking for network calls and safe in single-process Android operation, though not strictly inside the mutex.

---

## 11. Open External Dependencies

- **Backend D-2 contract verification:** Exact guaranteed response fields when Central Backend `/api/sessions/stop` returns `found:false` after recovering a missing session using `startedAtIso` remain unverified externally.
- **CI / Staging verification:** Run the four Gradle tasks above in a JDK 17 + Android SDK 35 environment (e.g., GitHub Actions) before staging integration.

---

## 12. Final Verdict

**Verdict: `BLOCKED`**

All Phase 5.5-G source remediations (F-01 through F-04) and regression unit tests (20 new cases in `Phase55GRemediationTest.kt`, 128 total) are implemented in `employee-android/` and pass all available static checks, while keeping Partial ACK disabled and Room schema unchanged at version 5. The overall readiness verdict remains **`BLOCKED`** solely because:
1. Runtime Gradle verification (`compileDebugKotlin`, `testDebugUnitTest`, `lintDebug`, `assembleDebug`) could not execute in this container due to missing JDK 17, Gradle, Kotlin, and Android SDK 35.
2. External Central Backend D-2 response contract verification for `/api/sessions/stop` (`found:false`) remains open.
