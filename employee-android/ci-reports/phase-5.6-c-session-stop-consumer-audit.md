# AgriTrack — Phase 5.6-C: Android Session-Stop Contract Consumer Verification

**Target Workspace:** Employee Android ONLY (`employee-android/`)  
**Mode:** STRICT READ-ONLY — NO MODIFICATIONS  
**Reference Baseline:** `e038714904b8368c462c312f43c05ec200147309`  
**Date:** 2026-12-22  

---

## 1. Final Verdict

**`PASS — ANDROID CONSUMER CONTRACT FULLY DOCUMENTED`**

### Executive Finding (Clarifies Backend Phase 5.6-B Report)

**Android does NOT require the Backend to return `startedAtIso` or `startedAt` in the `POST /api/sessions/stop` response JSON.**

- `SessionStopResponseDto` (`SyncApiService.kt:94–103`) defines **only** four fields: `found`, `sessionId`, `status`, and `endedAt`. It has **no** `startedAtIso` or `startedAt` field.
- When `handleSessionStopResponse` (`SyncWorker.kt:1850`) executes `hasValidIsoTimestamp(event.sessionStartedAtIso)`, it validates the **local Room outbox entity column** (`session_events_outbox.session_started_at_iso`), **not** the server response body.
- Therefore, a Backend `found:false` response containing `{ "found": false, "sessionId": "<match>", "status": "completed", "endedAt": "<non-blank>" }` (with **no** `startedAtIso` or `startedAt`) **is already accepted as `SYNCED` by Android** whenever the local outbox row holds a valid ISO-8601 `sessionStartedAtIso`.

*(All conclusions below are **SOURCE VERIFIED** and, where indicated, **UNIT TEST VERIFIED** from baseline `e038714904b8368c462c312f43c05ec200147309`. Zero runtime verification is claimed.)*

---

## 2. Exact Source Code Path Inspected

1. **Request / Response DTOs & Serialization:**
   - `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt:81–103, 191–195, 225` (`SessionStopRequestDto`, `SessionStopResponseDto`, `stopSession`, `GsonConverterFactory.create()`).
2. **Local Persistence & Outbox Construction:**
   - `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/EmployeeAndSessionEntities.kt:33–53` (`TrackingSessionEntity.startedAtEpochMs: Long`).
   - `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SessionEventOutboxEntity.kt:16–53` (`sessionStartedAtIso: String`, column `session_started_at_iso`).
   - `employee-android/app/src/main/java/com/agritrack/field/data/local/dao/TrackingDao.kt:170–197` (`stopSessionTransaction`), `564–587` (`recoverInterruptedSessionsOnBoot`).
   - `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt:67–71, 435–467` (boot recovery & UI stop).
   - `employee-android/app/src/main/java/com/agritrack/field/service/GpsTrackingForegroundService.kt:57–75, 91–109, 114–151, 165–184, 238–256` (service stop & permission-revocation interruption).
3. **Dispatch, Response Parsing, Validation & State Updates:**
   - `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt:689–692` (`hasValidIsoTimestamp`), `1517–1785` (`syncSessionOutboxEvent`), `1787–1885` (`handleSessionStopResponse`), `2097, 2103` (`MAX_PROTOCOL_RETRIES = 3`, `CLOSED_SESSION_STATUSES`).
4. **Tests Reviewed:**
   - `AuthAndSessionContractTest.kt:35–54`
   - `Phase55CIntegrationBlockersTest.kt:508–597`
   - `Phase55ERemediationTest.kt:361–523`
   - `Phase55GRemediationTest.kt:706–719`
   - `Phase55KRemediationTest.kt:786–820`
   - `SyncWorkerPartialAckTest.kt:644–686, 1069–1075`

*(Note: `BatchAckValidator.kt` handles `POST /api/sync/batch` only; session-stop validation lives entirely in `SyncWorker.handleSessionStopResponse`.)*

---

## 3. Answers to Questions Q1–Q6

### Q1 — Outgoing Request (`POST /api/sessions/stop`)

- **Exact DTO field name:** `@SerializedName("startedAtIso") val startedAtIso: String? = null` (`SyncApiService.kt:88–89`).
- **DTO nullability:** Nullable with default `null` in the Kotlin data class, alongside `deviceId: String? = null` and `status: String = "completed"`.
- **Where its value originates:**
  - `SyncWorker.kt:1550–1556` constructs `SessionStopRequestDto` with `startedAtIso = event.sessionStartedAtIso`.
  - `event.sessionStartedAtIso` is a **non-nullable `String` column** (`session_started_at_iso`, `SessionEventOutboxEntity.kt:39–40`).
  - Written by `TrackingDao.stopSessionTransaction` (`TrackingDao.kt:192`) and `TrackingDao.recoverInterruptedSessionsOnBoot` (`TrackingDao.kt:580`) as `Instant.ofEpochMilli(existing.startedAtEpochMs).toString()` (UTC ISO-8601).
  - *Note:* If `getSessionById(sessionId)` returns `null` inside `stopSessionTransaction` (`TrackingDao.kt:177, 181`), **no** outbox event is inserted.
- **Preserved offline & across process restart:** **YES** — persisted in Room SQLite (`session_events_outbox.session_started_at_iso`).
- **Can Gson omit it or send `null`?** `SyncApiService.kt:225` uses default `GsonConverterFactory.create()` (does **not** enable `serializeNulls()`). If a caller explicitly passed `null`, Gson would omit the key. However, in the **only** production dispatch site (`SyncWorker.kt:1554`), `event.sessionStartedAtIso` is non-nullable Kotlin `String`, so it is **always serialized** on the wire (even if a corrupted row contained `""` or `"not-a-timestamp"`).
- **Can any stop-recovery path omit `startedAtIso`?** **NO.** Both `STOP` and `INTERRUPTED` events use the same `else` branch in `syncSessionOutboxEvent` (`SyncWorker.kt:1546–1557`), passing `event.sessionStartedAtIso` (`status = "interrupted"` for `INTERRUPTED`, `"completed"` for `STOP`).
- **Evidence:** **SOURCE VERIFIED** (`SyncApiService.kt:81–92, 225`, `SyncWorker.kt:1546–1557`, `TrackingDao.kt:170–197, 564–587`, `SessionEventOutboxEntity.kt:39–40`) and **UNIT TEST VERIFIED** (`AuthAndSessionContractTest.kt:35–54`: `session stop request JSON serializes endAtIso and omits endedAtIso`, asserting `obj.get("startedAtIso").asString`).

### Q2 — `found:false` Response Validation (`SyncWorker.kt:1809–1884`)

For `stopBody.found == false`, Android requires **all** of the following:
1. Non-null body and non-null `found` (`SyncWorker.kt:1809`).
2. `stopBody.sessionId?.trim()` non-empty and equal to `event.sessionId` (`SyncWorker.kt:1824–1825`).
3. **Local** `event.sessionStartedAtIso` passes `hasValidIsoTimestamp(raw)` (`SyncWorker.kt:689–692, 1850`) — trims whitespace, rejects blank, and requires `Instant.parse(value)` to succeed. *(Again: checks the **local outbox field**, NOT the Backend response JSON.)*
4. Closure evidence (`SyncWorker.kt:1851–1853`):
   - `stopBody.status?.trim()?.lowercase()` is in `CLOSED_SESSION_STATUSES = setOf("completed", "interrupted", "closed")` (`SyncWorker.kt:2103`), **OR**
   - `!stopBody.endedAt.isNullOrBlank()`.
   - *Validation nuance:* Android checks only `!isNullOrBlank()` for `stopBody.endedAt` — it does **not** run `Instant.parse(...)` on `stopBody.endedAt`.
- **Evidence:** **SOURCE VERIFIED** and **UNIT TEST VERIFIED**:
  - `Phase55CIntegrationBlockersTest.kt:527–542` (`found:false`, `status:"completed"`, `endedAt:"..."`, valid local `startedAtIso` → `SYNCED`).
  - `Phase55ERemediationTest.kt:442–457` (`found:false`, `endedAt` only, no `status`, valid local `startedAtIso` → `SYNCED`).
  - `Phase55CIntegrationBlockersTest.kt:545–559` & `Phase55ERemediationTest.kt:362–398` (`found:false`, no `status`/no `endedAt` → `PAUSE_CONFIGURATION`, `SESSION_STOP_UNCONFIRMED`).
  - `Phase55CIntegrationBlockersTest.kt:562–578` & `Phase55ERemediationTest.kt:401–439` (`found:false`, invalid local `startedAtIso` → `PAUSE_CONFIGURATION`, `SESSION_STOP_MISSING_STARTED_AT`).

### Q3 — `found:true` Response Validation (`SyncWorker.kt:1840–1848`)

- **Does Android require `startedAtIso` (local or response) when `found == true`?** **NO.**
- `if (stopBody.found)` takes an **entirely separate early-return branch** (`SyncWorker.kt:1840–1848`):
  - Still requires non-null `stopBody`, non-null `found`, and `responseSessionId == event.sessionId` (`L1809–1838`).
  - Immediately marks the outbox event `SYNCED`, clears `SESSION_EVENT` retry counters, and returns `OutboxStepOutcome.Synced` **without** checking `event.sessionStartedAtIso`, `stopBody.status`, or `stopBody.endedAt`.
- **Evidence:** **SOURCE VERIFIED** (`SyncWorker.kt:1840–1848`) and **UNIT TEST VERIFIED** (`Phase55CIntegrationBlockersTest.kt:509–524`, `Phase55ERemediationTest.kt:434–438` — even an event with invalid local `"not-a-valid-iso"` recovers cleanly once Backend returns `found:true` with matching `sessionId`).

### Q4 — Behavior for Missing `startedAtIso`, Malformed Body, and `sessionId` Mismatch

| Condition | Exact Android Code Path | Worker Result | Room Outbox State & Queue State | Retry Behavior |
|---|---|---|---|---|
| `found:false`, response omits `startedAtIso`, local `event.sessionStartedAtIso` valid, `status` in `{"completed","interrupted","closed"}` OR `endedAt` non-blank | `SyncWorker.kt:1850–1863` | `Result.success()` | Event → `SYNCED`; retry counts cleared | Done (no retries) |
| `found:false`, **local** `event.sessionStartedAtIso` invalid/blank | `SyncWorker.kt:1865–1884` | `Result.failure()` | Event → `BLOCKED_CONFIGURATION`; `sync_queue_state` → `PAUSE_CONFIGURATION` (`SESSION_STOP_MISSING_STARTED_AT`) | No auto-retry; preserved locally; `forceUserRecovery` re-pauses unless Backend returns `found:true` |
| `found:false`, missing closure evidence (no accepted `status` and blank/null `endedAt`) | `SyncWorker.kt:1865–1884` | `Result.failure()` | Event → `BLOCKED_CONFIGURATION`; `sync_queue_state` → `PAUSE_CONFIGURATION` (`SESSION_STOP_UNCONFIRMED`) | No auto-retry; preserved locally; recoverable via `forceUserRecovery` |
| `found:true`, response omits `startedAtIso` (matching `sessionId`) | `SyncWorker.kt:1840–1848` | `Result.success()` | Event → `SYNCED`; retry counts cleared | Done (no retries) |
| Malformed body / `stopBody == null` / `found == null` | `SyncWorker.kt:1809–1822` | `Result.retry()` until cap, then `Result.failure()` | `RETRYABLE_FAILED` (attempts `1..2`), then `BLOCKED_CONFIGURATION` + `PAUSE_CONFIGURATION` (`SESSION_STOP_PROTOCOL_ERROR`) | Bounded to `MAX_PROTOCOL_RETRIES = 3` (`PROTOCOL` category) |
| `sessionId` missing / blank / mismatched | `SyncWorker.kt:1824–1838` | `Result.retry()` until cap, then `Result.failure()` | `RETRYABLE_FAILED` (attempts `1..2`), then `BLOCKED_CONFIGURATION` + `PAUSE_CONFIGURATION` (`SESSION_STOP_ID_MISMATCH`) | Bounded to `MAX_PROTOCOL_RETRIES = 3` (`PROTOCOL` category) |

### Q5 — Scenario E (Backend inserts closed row for missing session with `startedAtIso`, returns `found:false` without `startedAtIso`)

- **Android state transition:** `hasValidStartedAt` (`event.sessionStartedAtIso`, local) is `true` and `hasClosedRecoveryConfirmation` (`status` in `{"completed","interrupted","closed"}` or non-blank `endedAt`) is `true` → Android marks the event **`SYNCED`** immediately, clears `SESSION_EVENT` retry counters, and returns `Result.success()` (`SyncWorker.kt:1855–1863`).
- **Idempotency on retry:** On normal completion, `getUnsyncedSessionEvents` no longer returns the event, so **zero** duplicate requests occur (`Phase55CIntegrationBlockersTest.kt:581–597`). If a process crash occurred between the server insert and local `markSessionEventSynced`, the retry receives `found:true` (existing closed row) with matching `sessionId`, which also marks the event `SYNCED` idempotently (`SyncWorker.kt:1840–1848`).
- **Risk of indefinite retry or duplicate side effects:** **None** on Android (assuming Backend enforces idempotent session closure by `sessionId`).
- **Evidence:** **SOURCE VERIFIED** and **UNIT TEST VERIFIED** (`Phase55CIntegrationBlockersTest.kt:527–542, 581–597`; `Phase55ERemediationTest.kt:442–457`).

### Q6 — Scenario D (Backend receives missing session stop without valid `startedAtIso`, creates NO DB row)

- **Reachability note:** Under normal production writes, `event.sessionStartedAtIso` is always populated as UTC ISO-8601 (`TrackingDao.kt:192, 580`), so Scenario D occurs only if a local row contains corrupt/blank/non-ISO `session_started_at_iso` (or an external client omits `startedAtIso`).
- **If local `event.sessionStartedAtIso` is invalid/blank:** Android hits `SyncWorker.kt:1865–1884` → marks event `BLOCKED_CONFIGURATION`, sets `sync_queue_state` to `PAUSE_CONFIGURATION` with `SESSION_STOP_MISSING_STARTED_AT`, preserves the event locally, and returns `Result.failure()`. It does **not** loop indefinitely.
- **Can Android safely recover?** **Not automatically** while Backend continues returning `found:false` (`Phase55ERemediationTest.kt:429–432` confirms `forceUserRecovery` safely re-pauses). Recovery completes automatically only if Backend subsequently finds/closes the session and returns `found:true` with matching `sessionId` (`L435–438`).
- **Sufficient proof the stop event was handled?** **NO** — Android deliberately refuses to mark it `SYNCED`.
- **Important cross-component edge case identified:** If a Backend ever received a missing session **without** creating a DB row **but still** returned HTTP `200` with `{"found":false,"sessionId":"sess-1","status":"completed"}` (or non-blank `endedAt`), an Android client holding a valid **local** `event.sessionStartedAtIso` **would** treat that response as `SYNCED` (because it cannot distinguish "closed row inserted" from "no row created" unless Backend signals the difference). To keep Scenario D safe, Backend must return an error status (e.g., `400`/`409`) or omit closure confirmation (`status`/`endedAt`) when no row is persisted.

---

## 4. Required Compatibility Matrix

| Case | Android Request (`SessionStopRequestDto`) | Backend Response (`SessionStopResponseDto`) | Android Decision (`handleSessionStopResponse`) | Room Outbox & Queue State |
|---|---|---|---|---|
| Existing active session | `sessionId`, `endAtIso`, `deviceId`, `startedAtIso` (from local `event.sessionStartedAtIso`), `status` (`completed`/`interrupted`) | `200` `{"found":true,"sessionId":"<match>",...}` (no `startedAtIso` needed) | `OutboxStepOutcome.Synced` (`Result.success()`) — `SyncWorker.kt:1840–1848` | Event → `SYNCED`; retry counts cleared |
| Missing session, `startedAtIso` supplied (Scenario E) | Same request (valid ISO `startedAtIso`) | `200` `{"found":false,"sessionId":"<match>","status":"completed","endedAt":"<non-blank>"}` (no `startedAtIso` in response) | `OutboxStepOutcome.Synced` (`Result.success()`) — `SyncWorker.kt:1855–1863` | Event → `SYNCED`; retry counts cleared |
| Missing session, `startedAtIso` absent/invalid (Scenario D) | Same request (blank/invalid `startedAtIso` only if local row corrupted) | `200` `{"found":false,"sessionId":"<match>",...}` (no DB row created) | If local `event.sessionStartedAtIso` invalid: `WorkerAbort(Result.failure())` (`SESSION_STOP_MISSING_STARTED_AT`). If local valid & Backend returned `status`/`endedAt`: **marks `SYNCED` (see Q6 edge case)** | Invalid local: `BLOCKED_CONFIGURATION` + `PAUSE_CONFIGURATION` (preserved); Valid local + unconfirmed response: `BLOCKED_CONFIGURATION` (`SESSION_STOP_UNCONFIRMED`) |
| Malformed response | Same request | `200` null body / missing `found` / blank or mismatched `sessionId` | Bounded retry (`MAX_PROTOCOL_RETRIES = 3`), then `Result.failure()` — `SyncWorker.kt:1809–1838` | `RETRYABLE_FAILED` (attempts 1–2), then `BLOCKED_CONFIGURATION` + `PAUSE_CONFIGURATION` (`SESSION_STOP_PROTOCOL_ERROR` / `SESSION_STOP_ID_MISMATCH`) |
| Repeated stop | Same retry (only if prior sync did not mark `SYNCED`) | `200` `{"found":true,"sessionId":"<match>",...}` (existing closed row) | `OutboxStepOutcome.Synced` (`Result.success()`) — idempotent; already-`SYNCED` events are not re-sent (`Phase55C:581–597`) | Remains `SYNCED` (no duplicate request) |

---

## 5. Additional Minor Observations (Non-Blocking)

- `stopBody.endedAt` is validated via `!isNullOrBlank()` rather than `Instant.parse(...)` (`SyncWorker.kt:1853`).
- `TrackingDao.stopSessionTransaction` (`TrackingDao.kt:177–196`) creates no outbox row if `getSessionById(sessionId)` returns `null`.
- None of the above alter the documented `POST /api/sessions/stop` consumer contract; **no Android defect requiring a code change exists for Backend's omission of `startedAtIso`/`startedAt` in the response body.**

---

## 6. Read-Only Compliance Confirmation

- **Only file created:** `employee-android/ci-reports/phase-5.6-c-session-stop-consumer-audit.md`.
- **Unchanged:** All Kotlin production source, unit tests, Room schema/migrations, API DTOs/serializers, Gradle files/dependencies, `AndroidManifest.xml`, CI workflows, Central Backend, and Admin Dashboard.
- No fixes implemented; no commits, pushes, or deployments performed; zero runtime execution claimed.
