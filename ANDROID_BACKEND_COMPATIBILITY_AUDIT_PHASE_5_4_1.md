# AgriTrack — Phase 5.4.1
# Android ↔ Central Backend Compatibility Audit Report

**Audit Type:** Strict Read-Only Compatibility Audit (No Code Changes)  
**Target Workspace:** `employee-android/` (Employee Android App only)  
**Report Path:** `ANDROID_BACKEND_COMPATIBILITY_AUDIT_PHASE_5_4_1.md`  
**Audit Date:** 2026-12-19  
**Feature Flag State (Unchanged):**
- `ENABLE_PARTIAL_ACK_V1 = false` (`employee-android/app/build.gradle.kts:30-46,58-59`)
- `BACKEND_PARTIAL_ACK_VERIFIED = false` (`employee-android/app/build.gradle.kts:30-46,58-59`)

---

## 0. Critical Reference-Contract Notice

> **AUTHORITATIVE CONTRACT MISSING FROM WORKSPACE:**  
> `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md` was **not found** anywhere in this workspace (verified via recursive search excluding `node_modules`).
>
> Consequently:
> - This audit **did NOT** compare Android against `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md`.
> - Direct code-to-code comparisons in this report are anchored against the **local workspace `central-backend/` snapshot** (an older Phase 3/3.6 legacy implementation) and cross-referenced against existing contract documents in the workspace (`ANDROID_API_ACTUAL_CONTRACT.md`, `ANDROID_BACKEND_INTEGRATION_CONTRACT.md`, `ANDROID_BACKEND_FINAL_READ_ONLY_RECONCILIATION.md`, `ANDROID_P0_P1_P2_COMPATIBILITY_FIX_REPORT.md`).
> - Wherever the local `central-backend/` snapshot diverges from Android's current contract-fix implementation, this report records **both**:
>   - `CONFIRMED_MISMATCH` **relative to the local `central-backend/` snapshot**, and
>   - `NEEDS_BACKEND_CLARIFICATION` **relative to the absent Phase 5.4.0 contract**.
> - No compatibility claim is made against the unseen Phase 5.4.0 contract document.

### Classification Legend

| Classification | Meaning |
| --- | --- |
| `COMPATIBLE` | Actual Android implementation matches the compared local backend snapshot. |
| `CONFIRMED_MISMATCH` | Direct, verified incompatibility between actual Android code and the local `central-backend/` snapshot. |
| `POTENTIAL_RISK` | Behavioral, edge-case, error-handling, or state-divergence risk that may cause failures, stuck queues, stale state, or security gaps. |
| `NOT_IMPLEMENTED` | Expected safeguard, response check, or endpoint handling is absent on Android or in the local backend snapshot. |
| `NEEDS_BACKEND_CLARIFICATION` | Cannot be conclusively verified without `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md` or live backend confirmation. |

---

## 1. Executive Summary

### Overall Verdict

**NOT CERTIFIED COMPATIBLE — BLOCKED ON MISSING PHASE 5.4.0 CONTRACT AND UNVERIFIED RUNTIME TESTS.**

1. **Authoritative Contract Unavailable:** Because `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md` is absent from the workspace, Phase 5.4.1 cannot certify compatibility against Phase 5.4.0.
2. **Direct Mismatches Against the Local `central-backend/` Snapshot (3 confirmed):**
   - `POST /api/auth/session-token` sends `password` on Android, while local `central-backend/server.ts` expects `passcode`.
   - `POST /api/auth/session-token` accepts UUID or `EMP-/AG-` codes on Android, while local `central-backend/server.ts` accepts only `/^(EMP|AG)-[A-Z0-9-]{1,32}$/`.
   - `POST /api/sessions/stop` sends `endAtIso` on Android, while local `central-backend/server.ts` expects `endedAtIso`.
   *(All three reflect Android's earlier P0/P1/P2 alignment toward a newer backend contract not present in the local `central-backend/` snapshot, and therefore also carry `NEEDS_BACKEND_CLARIFICATION` against Phase 5.4.0.)*
3. **Partial ACK V1 Status:** Feature flags remain safely `false`. Android omits `X-AgriTrack-Sync-Capabilities` when disabled and enforces a release guard requiring `BACKEND_PARTIAL_ACK_VERIFIED = true`. Local `central-backend/server.ts` does **not** implement `X-AgriTrack-Sync-Capabilities`, `rejectedRecords`, or `UNSUPPORTED_SYNC_CAPABILITY`.
4. **High-Impact Risks Found Inside Android Itself:**
   - `SyncWorker.kt:620-622` ignores the `POST /api/sessions/stop` response body (`found: Boolean`), so a hypothetical `HTTP 200 { found: false }` would silently mark a `STOP`/`INTERRUPTED` event as `SYNCED`.
   - `SyncWorker.kt:407-519` has no explicit handling for `SESSION_INVALID` or `DEVICE_MISMATCH` on `POST /api/sync/batch`.
   - `SyncWorker.kt:706-710` treats `HTTP 403` during token refresh identically to `401` (clearing tokens), whereas batch/outbox `403` preserves tokens.
   - `SyncWorker.kt:159,315,592,692` passes `inputData` `deviceId` instead of `stored.deviceId` to `POST /api/auth/refresh`.
   - `SyncWorker.kt:364-371,390-395` has no client-side retry ceiling for `InvalidProtocol` or `omittedIds` responses (relies solely on WorkManager exponential backoff).
   - `GpsTrackingForegroundService.kt:85-98,221-235` closes local sessions as `INTERRUPTED` on `SecurityException` without triggering immediate sync.
   - `MainActivity.kt:404-435` can insert a new `ACTIVE` local session without checking for an existing `ACTIVE` local session.
5. **Local Build / Test Status:** **No tests or builds could be executed** in this container (`java`, `javac`, `kotlinc`, `gradle`, and `/opt/android-sdk` are absent).

---

## 2. Endpoint-by-Endpoint Comparison

| Area | Method & Endpoint | Android Implementation | Local `central-backend/` Snapshot | Status vs Local Snapshot | Status vs Phase 5.4.0 |
| --- | --- | --- | --- | --- | --- |
| Auth — Login | `POST /api/auth/session-token` | `SyncApiService.kt:15-22`, `MainActivity.kt:233-289` | `central-backend/server.ts:217-300` | `CONFIRMED_MISMATCH` (`password` vs `passcode`; UUID acceptance) | `NEEDS_BACKEND_CLARIFICATION` |
| Auth — Refresh | `POST /api/auth/refresh` | `SyncApiService.kt:24-31,175-178`, `SyncWorker.kt:157-179,297-345,578-618,690-715` | `central-backend/server.ts:309-362` | `COMPATIBLE` (request fields); `POTENTIAL_RISK` (`403` handling, `deviceId` source, identity check) | `NEEDS_BACKEND_CLARIFICATION` |
| Auth — Logout | `POST /api/auth/logout` | `SyncApiService.kt:180-183`, `MainActivity.kt:293-312` | `central-backend/server.ts:364-374` | `COMPATIBLE` (endpoint & empty body); `POTENTIAL_RISK` (fire-and-forget wipe) | `NEEDS_BACKEND_CLARIFICATION` |
| Sessions — Start | `POST /api/sessions/start` | `SyncApiService.kt:63-70,185-189`, `SyncWorker.kt:555-640` | `central-backend/server.ts:377-416` | `COMPATIBLE` (request fields); `POTENTIAL_RISK` (response body ignored) | `NEEDS_BACKEND_CLARIFICATION` |
| Sessions — Stop | `POST /api/sessions/stop` | `SyncApiService.kt:81-103,191-195`, `SyncWorker.kt:565-622` | `central-backend/server.ts:433-460`, `trackingRepository.ts:261-301` | `CONFIRMED_MISMATCH` (`endAtIso` vs `endedAtIso`); `POTENTIAL_RISK` (`found` ignored) | `NEEDS_BACKEND_CLARIFICATION` |
| GPS Sync — Batch | `POST /api/sync/batch` | `SyncApiService.kt:105-143`, `SyncCapabilities.kt:13-36`, `BatchAckValidator.kt:22-135`, `SyncWorker.kt:268-533` | `central-backend/server.ts:126-150,489-569`, `trackingRepository.ts:397-429` | `COMPATIBLE` (Legacy Mode core fields); `NOT_IMPLEMENTED` (Partial ACK headers/`rejectedRecords`/`UNSUPPORTED_SYNC_CAPABILITY` in local snapshot; `SESSION_INVALID`/`DEVICE_MISMATCH` batch handling in Android) | `NEEDS_BACKEND_CLARIFICATION` |
| Sessions — History | `GET /api/sessions/:employeeId` (not called by Android) | Not defined in `SyncApiService.kt` | Referenced in local backend contract context; unused by Android | `NOT_IMPLEMENTED` | `NEEDS_BACKEND_CLARIFICATION` |

---

## 3. Request & Response Field Comparison Tables

### 3.1 Authentication — Login (`POST /api/auth/session-token`)

#### Request Fields

| Field | Android (`SyncApiService.kt:15-22`, `EmployeeAuthValidator.kt:10-29`, `MainActivity.kt:233-238`) | Local `central-backend/server.ts:217-240` | Classification | Notes |
| --- | --- | --- | --- | --- |
| `employeeId` | String; accepts UUID (lowercased) or `^(EMP\|AG)-[A-Z0-9-]{1,32}$` (uppercased) | Accepts only `/^(EMP\|AG)-[A-Z0-9-]{1,32}$/` (`server.ts:217,234`) | `CONFIRMED_MISMATCH` (vs local snapshot) / `NEEDS_BACKEND_CLARIFICATION` (vs Phase 5.4.0) | UUID login fails against local snapshot. |
| `deviceId` | String; editable in UI, defaults to `AND-DEV-${Build.MODEL.take(6).uppercase()}` (`MainActivity.kt:234`, `TrackerScreen.kt:119`) | String required | `COMPATIBLE` | Ownership/binding concerns noted in §6. |
| `password` vs `passcode` | `@SerializedName("password")` (`SyncApiService.kt:15-22`) | Expects `passcode` (`server.ts:220,225-240`) | `CONFIRMED_MISMATCH` (vs local snapshot) / `NEEDS_BACKEND_CLARIFICATION` (vs Phase 5.4.0) | Login rejected with HTTP 400 on local snapshot. |

#### Response Fields

| Field | Android `SessionTokenResponseDto` (`SyncApiService.kt:33-54`) | Local `central-backend/server.ts:291-300` | Classification | Notes |
| --- | --- | --- | --- | --- |
| `token` | Non-null `String` | Returned | `COMPATIBLE` | No runtime null guard against malformed JSON via Gson (`POTENTIAL_RISK`). |
| `refreshToken` | Non-null `String` | Returned | `COMPATIBLE` | Stored in `EncryptedSharedPreferences`. |
| `employeeId` | Non-null `String` | Returned | `COMPATIBLE` | Stored as canonical `employeeId` in `EmployeeEntity` (`EmployeeAuthValidator.kt:35-56`). |
| `deviceId` | Non-null `String` | Returned | `COMPATIBLE` | Stored in `SecureAuthStore`. |
| `expiresAt` | Non-null `String` (ISO-8601) | Returned | `COMPATIBLE` | Fallback to `now + 3600_000L` ms if `Instant.parse` fails (`SecureAuthStore.kt:62-63`) — `POTENTIAL_RISK`. |
| `refreshExpiresAt` | Optional `String?` | Present/optional depending on snapshot | `COMPATIBLE` | Safe nullable mapping. |
| `employeeCode` | Optional `String?` | **Omitted** in `server.ts:291-300` | `COMPATIBLE` (nullable) / `NEEDS_BACKEND_CLARIFICATION` | `toEmployeeEntity()` maps `employeeNumber = employeeCode ?: ""` (`EmployeeAuthValidator.kt:35-56`). |
| `fullName` | Optional `String?` | **Omitted** in `server.ts:291-300` | `COMPATIBLE` (nullable) / `NEEDS_BACKEND_CLARIFICATION` | Safe nullable mapping. |
| `fullNameEn`, `fullNameAr` | Optional `String?` | Returned in login (`server.ts:291-300`); **omitted** in refresh (`server.ts:351-358`) | `COMPATIBLE` (nullable) | Safe nullable mapping. |

#### Login HTTP Error Handling (`MainActivity.kt:283-289`)

- Maps `401`, `403`, `429`, `null`, and fallback `"Authentication error (${code})"`.
- Does **not** differentiate `HTTP 400` (`server.ts:226,238`) — `POTENTIAL_RISK` (minor UX/diagnostic ambiguity; users see generic error code text).

---

### 3.2 Authentication — Refresh (`POST /api/auth/refresh`)

| Field / Behavior | Android (`SyncApiService.kt:24-31,175-178`, `SyncWorker.kt:157-179,297-345,578-618,690-715`) | Local `central-backend/server.ts:309-362` | Classification | Notes |
| --- | --- | --- | --- | --- |
| `employeeId` | Non-null `String` | Expected | `COMPATIBLE` (field name) / `NEEDS_BACKEND_CLARIFICATION` (UUID vs `employeeCode`) | Confirm whether Phase 5.4.0 expects canonical UUID or `employeeCode`. |
| `deviceId` | Passes `inputData` `deviceId` (`SyncWorker.kt:159,315,592,692`) instead of `stored.deviceId` | Expected | `POTENTIAL_RISK` | If `inputData` drifts from `SecureAuthStore`, refresh can fail or bind unexpectedly. |
| `refreshToken` | Non-null `String` | Expected (rotated) | `COMPATIBLE` | Proactive refresh when `< 60_000L` ms left (`SyncWorker.kt:157-179`); reactive single retry on `401` (`SyncWorker.kt:297-345,578-618`). |
| Response identity verification | Saves `body.employeeId`/`body.deviceId` without checking equality against requested values (`SyncWorker.kt:697-705`) | Returns rotated token pair | `POTENTIAL_RISK` | Also lacks null guards against Gson-injected nulls on non-null Kotlin `String` fields (`SyncApiService.kt:35-43,51`). |
| Refresh `HTTP 403` handling | `refreshAccessToken` (`SyncWorker.kt:706-710`) treats `403` identically to `401` (`AuthExpired` → clears tokens via `markReauthRequired` at `lines 171,337,614`) | Auth error | `POTENTIAL_RISK` | Inconsistent with batch/outbox `403` (`SyncWorker.kt:408-418,628-637`), which preserves tokens and pauses queue. |
| Response name fields | Optional `String?` | Omitted in `server.ts:351-358` | `COMPATIBLE` | Nullable DTO fields prevent crash. |

---

### 3.3 Authentication — Logout (`POST /api/auth/logout`)

| Aspect | Android (`SyncApiService.kt:180-183`, `MainActivity.kt:293-312`) | Local `central-backend/server.ts:364-374` | Classification | Notes |
| --- | --- | --- | --- | --- |
| Authorization header | `Authorization: Bearer <token>` | Required bearer token | `COMPATIBLE` | Empty request body on both sides. |
| Completion / failure handling | Fire-and-forget on `Dispatchers.IO`; `authStore.clear()` runs immediately without awaiting HTTP result | Invalidates session/refresh token on server | `POTENTIAL_RISK` | If offline or request fails, local state is wiped (including `last_employee_id`, `last_device_id`, `reauth_reason`) while the server refresh token stays active until expiry. |

---

### 3.4 Tracking Sessions — Start (`POST /api/sessions/start`)

| Field / Behavior | Android (`SyncApiService.kt:63-70,185-189`, `SyncWorker.kt:555-640`) | Local `central-backend/server.ts:377-416` | Classification | Notes |
| --- | --- | --- | --- | --- |
| `sessionId` | UUID string | Required | `COMPATIBLE` | Generated locally in Room outbox. |
| `deviceId` | String | Required | `COMPATIBLE` | See §6 for device ownership caveat. |
| `startedAtIso` | UTC ISO-8601 string | Required | `COMPATIBLE` | Sent from persisted session event. |
| Response body (`SessionStartResponseDto`) | **Ignored** (`SyncWorker.kt:620-622`) | Returns session record/status | `POTENTIAL_RISK` | Android cannot detect if backend returned an already-closed status on duplicate/late start. |

---

### 3.5 Tracking Sessions — Stop (`POST /api/sessions/stop`)

| Field / Behavior | Android (`SyncApiService.kt:81-103,191-195`, `SyncWorker.kt:565-622`) | Local `central-backend/server.ts:433-460`, `trackingRepository.ts:261-301` | Classification | Notes |
| --- | --- | --- | --- | --- |
| `sessionId` | UUID string | Required | `COMPATIBLE` | Matches outbox session. |
| `endAtIso` vs `endedAtIso` | `@SerializedName("endAtIso")` (`SyncApiService.kt:81-92`, `SyncWorker.kt:565`) | Expects `endedAtIso` (`server.ts:433,452`) | `CONFIRMED_MISMATCH` (vs local snapshot) / `NEEDS_BACKEND_CLARIFICATION` (vs Phase 5.4.0) | Stop fails validation against local snapshot. |
| `deviceId` | Always sent (`SyncWorker.kt:566-567`) | Used to upsert closed session if missing (`trackingRepository.ts:261-301`) | `COMPATIBLE` (vs local snapshot) | Enables closed-session recovery when `START` never landed. |
| `startedAtIso` | Always sent (`SyncWorker.kt:566-567`) | Used when inserting missing closed session (`trackingRepository.ts:261-301`) | `COMPATIBLE` (vs local snapshot) | Supports out-of-order / offline stop recovery. |
| `found: false` handling | `SessionStopResponseDto` defines `found: Boolean` (`SyncApiService.kt:94-103`), **never read** in `SyncWorker.kt:620-622` | Returns `HTTP 404` with `code: 'SESSION_INVALID'` when `!result.found` (`server.ts:457-460`) | `NOT_IMPLEMENTED` / `POTENTIAL_RISK` | Safe only if backend always returns HTTP `404` for `!found`. If Phase 5.4.0 returns `HTTP 200 { found: false }`, Android silently marks `STOP`/`INTERRUPTED` as `SYNCED`. |

---

### 3.6 GPS Batch Synchronization (`POST /api/sync/batch`)

#### Request Payload

| Field | Android Type & Source (`SyncApiService.kt:105-143`, `SyncWorker.kt:268-289`, `GpsTrackingForegroundService.kt:194-215`) | Local `central-backend/server.ts:126-150,489-569` | Classification | Notes |
| --- | --- | --- | --- | --- |
| `batchId` | `String` (UUID) | Required string | `COMPATIBLE` | Preserved on single Legacy fallback retry. |
| `records` | Array of `1..100` items | Accepts `1..500` (`server.ts:511`) | `COMPATIBLE` | Android max batch size (100) fits safely within local limit (500). |
| `records[].recordId` | `String` (UUID) | Required | `COMPATIBLE` | Idempotency key. |
| `records[].sessionId` | `String` (UUID) | Required | `COMPATIBLE` | Links point to session. |
| `records[].employeeId` | `String` (canonical ID) | Checked against `employee_code` (`server.ts:535`) | `NEEDS_BACKEND_CLARIFICATION` | Confirm whether Phase 5.4.0 compares UUID vs `employeeCode`. |
| `records[].deviceId` | `String` | Stored; ownership not enforced in `trackingRepository.ts:397-417` | `POTENTIAL_RISK` / `NEEDS_BACKEND_CLARIFICATION` | See §6. |
| `records[].latitude`, `longitude` | `Double` | Numeric coordinate validation | `COMPATIBLE` | No divergence observed in local snapshot. |
| `records[].capturedAtIso` | `String` (UTC `ISO_INSTANT`) | ISO timestamp validation | `COMPATIBLE` | Computed in UTC (`GpsTrackingForegroundService.kt:195`). |
| `records[].capturedAtEpochMs` | `Long` (epoch ms) | Epoch ms field | `COMPATIBLE` | Included on every GPS record. |
| `records[].dateStr`, `hour`, `minute`, `second` | Device-local `ZoneId.systemDefault()` (`GpsTrackingForegroundService.kt:195,205-210`) | Format/range check only (`server.ts:126-150`) | `COMPATIBLE` (vs local snapshot) / `NEEDS_BACKEND_CLARIFICATION` (vs Phase 5.4.0) | If Phase 5.4.0 cross-checks calendar fields against UTC `capturedAtIso`, non-UTC devices will fail validation. |
| `records[].accuracyMeters` | `Float` (`0.0f` if unavailable) | Numeric field | `COMPATIBLE` | Confirm `0.0` is accepted by Phase 5.4.0. |
| `records[].provider` | `String` (fallback `"fused"`) | String field | `COMPATIBLE` | Safe non-empty fallback. |
| `records[].batteryPercent` | `Int?` (mapped from Room `batteryLevel`) | Optional integer | `COMPATIBLE` | Nullable mapping. |

#### Capability Header & ACK Response

| Field / Header | Android (`SyncCapabilities.kt:13-36`, `BatchAckValidator.kt:22-135`, `app/build.gradle.kts:30-46,58-59`) | Local `central-backend/server.ts` | Classification | Notes |
| --- | --- | --- | --- | --- |
| `X-AgriTrack-Sync-Capabilities` | **Omitted** when `ENABLE_PARTIAL_ACK_V1 = false` (current state) | Not implemented | `COMPATIBLE` (Legacy Mode) / `NOT_IMPLEMENTED` (local backend) | Release activation blocked unless `BACKEND_PARTIAL_ACK_VERIFIED = true`. |
| `batchId` (response) | Required non-blank string matching request `batchId` (`BatchAckValidator.kt:29-45`) | Returned | `COMPATIBLE` | Mismatch triggers `InvalidProtocol` retry. |
| `acceptedIds`, `duplicateIds` | Rejects null/blank IDs, duplicates, overlaps, unexpected IDs; flags `omittedIds` (`BatchAckValidator.kt:49-111`) | Legacy ACK fields | `COMPATIBLE` | Strict defensive validation. |
| `rejectedRecords` | Ignored when `partialAckEnabled == false` (`BatchAckValidator.kt:73-75`) | Not implemented | `POTENTIAL_RISK` | If Phase 5.4.0 returns `HTTP 200` with `rejectedRecords` while Android is in Legacy Mode, Android treats them as `omittedIds` → endless `RETRYABLE_FAILED` loop. |
| `UNSUPPORTED_SYNC_CAPABILITY` (`HTTP 400`) | Single Legacy fallback only when `capabilityHeader != null && !forceLegacyFallback`, keeping exact `batchId` and `sliceIds` (`SyncWorker.kt:435-458`) | Not implemented | `NOT_IMPLEMENTED` (local backend) / `NEEDS_BACKEND_CLARIFICATION` (Phase 5.4.0) | Android fallback logic itself is properly bounded to one retry. |

---

## 4. GPS Synchronization Analysis

### 4.1 Legacy Mode vs Partial ACK V1
- `ENABLE_PARTIAL_ACK_V1 = false` and `BACKEND_PARTIAL_ACK_VERIFIED = false` remain unchanged (`app/build.gradle.kts:30-46,58-59`).
- `SyncCapabilities.kt:13-36` strictly suppresses `X-AgriTrack-Sync-Capabilities` when disabled and prevents accidental release enablement without `BACKEND_PARTIAL_ACK_VERIFIED = true`.
- When Partial ACK is eventually enabled, `BatchAckValidator.kt:22-135` validates `batchId` match, null/blank IDs, cross-list duplicates/overlaps across `acceptedIds`/`duplicateIds`/`rejectedRecords`, unexpected IDs, and `omittedIds`.

### 4.2 Binary Splitting on `HTTP 400 INVALID_RECORD`
- `SyncWorker.kt:459-498` performs recursive binary splitting down to batch size `1` on `HTTP 400 INVALID_RECORD`.
- Single offending records are quarantined as `PERMANENT_FAILED` (retained in Room; never deleted).
- Sub-slices generate fresh `batchId` values (`fixedBatchId` is omitted at `SyncWorker.kt:474-496`), which is appropriate because the sub-slice payload differs from the original batch.
- Classification: `COMPATIBLE` (resilient isolation).

### 4.3 `SESSION_INVALID` and `DEVICE_MISMATCH` on `POST /api/sync/batch`
- **Finding (`NOT_IMPLEMENTED` / `POTENTIAL_RISK`):** `uploadLocationSlice` (`SyncWorker.kt:407-519`) does **not** explicitly branch on `SESSION_INVALID` or `DEVICE_MISMATCH`:
  - `HTTP 400` / `HTTP 404` → pauses the entire employee queue as `BLOCKED_CONFIGURATION` (`SyncWorker.kt:499`).
  - `HTTP 403` → pauses the entire employee queue as `BLOCKED_AUTH` while preserving tokens (`SyncWorker.kt:408`).
  - `HTTP 409` / `HTTP 422` / other unexpected statuses → marks records `RETRYABLE_FAILED` and loops (`SyncWorker.kt:514`).
- In the local backend snapshot, `server.ts:489-569` and `trackingRepository.ts:397-429` never emit `SESSION_INVALID` or `DEVICE_MISMATCH` on `/api/sync/batch` and auto-create missing `devices` and `tracking_sessions` (`NEEDS_BACKEND_CLARIFICATION` for Phase 5.4.0).

### 4.4 Idempotency, Duplicates, and Room Atomicity
- `TrackingDao.applyPartialSyncAck` (`TrackingDao.kt:239-296`) runs inside `@Transaction`. Room exceptions roll back atomically and route to `markBatchRetryableFailed` + `Result.retry()` (`SyncWorker.kt:523-533`).
- Both `acceptedIds` and `duplicateIds` transition records to `SYNCED`.
- `getUnsyncedBatch` selects strictly `('PENDING', 'RETRYABLE_FAILED')` (`TrackingDao.kt:164-171`).
- If the backend commits `HTTP 200` but the network drops or Room fails before persisting the ACK, retries depend on backend idempotency (`duplicateIds`).
- Classification: `COMPATIBLE` (assuming idempotent Phase 5.4.0 backend — `NEEDS_BACKEND_CLARIFICATION` to confirm).

### 4.5 Local vs UTC Timestamp Fields
- `GpsTrackingForegroundService.kt:195,205-210` emits `capturedAtIso` in UTC, while `dateStr`, `hour`, `minute`, and `second` come from `ZoneId.systemDefault()`.
- Local `server.ts:126-150` checks format/range only (`COMPATIBLE` vs local snapshot), but this is `NEEDS_BACKEND_CLARIFICATION` against Phase 5.4.0 if backend validation compares calendar fields to UTC.

---

## 5. Offline & Retry Safety Analysis

### 5.1 Record Durability & No-Delete Invariant
- No `DELETE FROM location_records` exists in `TrackingDao.kt` or `SyncWorker.kt`.
- `PERMANENT_FAILED` records are retained and guarded across update queries.
- Classification: `COMPATIBLE`.

### 5.2 Room Schema & Migrations
- Database is at version 5 with `MIGRATION_1_2` through `MIGRATION_4_5` and no destructive fallback (`AgriTrackDatabase.kt:30-42,115-126`).
- `exportSchema = false` (`AgriTrackDatabase.kt:39`) prevents automated Room schema-diff regression checks (`POTENTIAL_RISK`, low-medium).

### 5.3 Outbox Ordering & Session Lifecycle Divergence
- **Phase coupling (`POTENTIAL_RISK`):** `SyncWorker.kt:184-247` executes Phase 2 (GPS batch upload) and Phase 3 (`STOP`/`INTERRUPTED`) even if Phase 1 (`START`) failed permanently (`SESSION_INVALID`). Conversely, any Phase 2 `WorkerAbort` delays Phase 3 (`STOP`/`INTERRUPTED`) until Phase 2 clears.
- **Permission-revocation sync delay (`POTENTIAL_RISK`):** `GpsTrackingForegroundService.kt:85-98,221-235` closes local sessions as `INTERRUPTED` on `SecurityException` without calling `SyncScheduler.triggerImmediateSyncOnConnect(...)` (unlike `line 161`).
- **Duplicate local active session (`POTENTIAL_RISK`):** `MainActivity.kt:404-435` (`startEmployeeTrackingSession`) inserts a new `ACTIVE` session without guarding against an already-`ACTIVE` local session.
- **Session status reset on login (`POTENTIAL_RISK`):** `MainActivity.kt:269` calls `dao.upsertEmployee(mappedEmployee)` with `OnConflictStrategy.REPLACE` and `sessionStatus = "IDLE"` (`EmployeeAuthValidator.kt:54`), resetting `employees.session_status`.
- **Notification stop intent (`POTENTIAL_RISK`, mitigated):** `GpsTrackingForegroundService.kt:287-291` omits `EXTRA_DEVICE_ID` on the notification stop `Intent`, mitigated by `sess?.deviceId` fallback at `line 120`.
- **Boot / restart recovery (`COMPATIBLE`):** `MainActivity.kt:57-61` marks orphaned `ACTIVE` sessions as `INTERRUPTED` locally on restart.
- **No server reconciliation (`NOT_IMPLEMENTED`):** No `GET /api/sessions/:employeeId` fetch exists; `MainActivity.kt:219` and `TrackingDao.kt:466-467` rely solely on local Room state.

### 5.4 Pause Gates, Backoff, and Unbounded Retries
- Persistent pause gate (`PAUSE_CONFIGURATION`, `PAUSE_AUTH`) runs before network calls (`SyncWorker.kt:116-142`).
- `forceUserRecovery = true` (`SyncWorker.kt:132`) unblocks `PAUSE_AUTH` when `httpStatus == 403` even if session state differs (`POTENTIAL_RISK`).
- `InvalidProtocol` and `omittedIds` (`SyncWorker.kt:364-371,390-395`) return `Result.retry()` with **no client-side max-retry cap** (`retry_count` increments indefinitely; mitigated only by WorkManager exponential backoff in `SyncScheduler.kt:35-39,64-68`) — `POTENTIAL_RISK`.
- `GpsTrackingForegroundService.kt:235-237` swallows capture exceptions and waits 10 minutes before the next capture attempt (`POTENTIAL_RISK`, low-medium).

---

## 6. Security & Device Binding Analysis

| Control / Area | Implementation Observed | Classification | Notes |
| --- | --- | --- | --- |
| Token storage | Keystore `AES256_GCM` + `EncryptedSharedPreferences` (`SecureAuthStore.kt:43-53`) | `COMPATIBLE` | Strong local at-rest protection. |
| Crypto library stability | `androidx.security:security-crypto:1.1.0-alpha06` (`gradle/libs.versions.toml:15`) | `POTENTIAL_RISK` | Alpha dependency in production auth store. |
| Backup disabled | `android:allowBackup="false"` (`AndroidManifest.xml:15`) | `COMPATIBLE` | Prevents backup extraction of app state. |
| Transport security | `network_security_config.xml` blocks cleartext except `10.0.2.2`, `127.0.0.1`, `localhost`; release enforces HTTPS (`app/build.gradle.kts:129-146`) | `COMPATIBLE` | Dev loopback exceptions scoped cleanly. |
| HTTP logging | `HttpLoggingInterceptor.Level.NONE` in release + `redactHeader("Authorization")` (`SyncApiService.kt:206-213`) | `COMPATIBLE` | Avoids leaking bearer tokens in release logs. |
| Obfuscation keep rules | ProGuard keep rules configured (`proguard-rules.pro:1-7`) | `COMPATIBLE` | Keeps serialized DTOs intact under shrinking. |
| Error body persistence | Raw error body truncated to 200 chars (`SyncWorker.kt:93,102`) saved to `last_error` and shown in UI | `POTENTIAL_RISK` | Low risk: could expose backend diagnostic fragments to end users. |
| Backend device ownership | Local `trackingRepository.ts:397-417` does **not** enforce `device_identifier` ownership on `/api/sync/batch` or `/api/sessions/start`; `server.ts:535` checks only `employee_code` | `POTENTIAL_RISK` / `NEEDS_BACKEND_CLARIFICATION` | Confirm whether Phase 5.4.0 enforces strict employee↔device binding and returns `DEVICE_MISMATCH`. |
| Editable `deviceId` | `MainActivity.kt:234` and `TrackerScreen.kt:119` allow user-editable `deviceId` (default `AND-DEV-${Build.MODEL.take(6).uppercase()}`) | `POTENTIAL_RISK` | User typo or reuse can cause device binding friction or `DEVICE_MISMATCH` errors once backend enforces binding. |
| Logout token revocation | `MainActivity.kt:293-312` clears local tokens immediately without awaiting `/api/auth/logout` HTTP result | `POTENTIAL_RISK` | Offline logout leaves server refresh token valid until expiry. |
| Refresh identity binding | `SyncWorker.kt:697-705` stores returned `employeeId`/`deviceId` without checking equality against requested values | `POTENTIAL_RISK` | Should verify returned identity matches the active session before persisting rotated tokens. |

---

## 7. All Confirmed Mismatches

*(All 3 confirmed mismatches are verified strictly against the **local workspace `central-backend/` snapshot** — NOT against the missing `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md`.)*

1. **`CONFIRMED_MISMATCH` — Login credential field name (`POST /api/auth/session-token`)**
   - **Android:** `SyncApiService.kt:15-22` serializes `@SerializedName("password")`.
   - **Local Backend:** `central-backend/server.ts:220,225-240` expects `passcode`.
   - **Practical Impact:** Login fails with HTTP `400` against the local backend snapshot.
   - **Phase 5.4.0 Status:** `NEEDS_BACKEND_CLARIFICATION`.

2. **`CONFIRMED_MISMATCH` — Login `employeeId` format (`POST /api/auth/session-token`)**
   - **Android:** `EmployeeAuthValidator.kt:10-29`, `MainActivity.kt:233-238` accept both UUID (lowercased) and `^(EMP|AG)-[A-Z0-9-]{1,32}$` (uppercased).
   - **Local Backend:** `central-backend/server.ts:217,234` accepts only `/^(EMP|AG)-[A-Z0-9-]{1,32}$/`.
   - **Practical Impact:** UUID login attempts fail validation against the local backend snapshot.
   - **Phase 5.4.0 Status:** `NEEDS_BACKEND_CLARIFICATION`.

3. **`CONFIRMED_MISMATCH` — Session stop timestamp field name (`POST /api/sessions/stop`)**
   - **Android:** `SyncApiService.kt:81-92`, `SyncWorker.kt:565` serialize `@SerializedName("endAtIso")`.
   - **Local Backend:** `central-backend/server.ts:433,452` expects `endedAtIso`.
   - **Practical Impact:** Session stop requests fail validation against the local backend snapshot.
   - **Phase 5.4.0 Status:** `NEEDS_BACKEND_CLARIFICATION`.

---

## 8. All Unresolved Questions (`NEEDS_BACKEND_CLARIFICATION`)

These items **require** `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md` or authoritative backend confirmation:

1. Does Phase 5.4.0 expect `password` (not `passcode`) on `POST /api/auth/session-token`?
2. Does Phase 5.4.0 accept UUID in addition to `EMP-/AG-` codes on `POST /api/auth/session-token`?
3. Does Phase 5.4.0 expect `endAtIso` (not `endedAtIso`) on `POST /api/sessions/stop`?
4. What exact identifier format (canonical UUID vs `employeeCode`) must Android send in `RefreshTokenRequestDto.employeeId` and `LocationUploadDto.employeeId`?
5. On `POST /api/sessions/stop`, does Phase 5.4.0 return `HTTP 404` or `HTTP 200 { found: false, ... }` when a session is not found?
6. On `POST /api/sessions/start`, what response status/payload is returned on duplicate or late start for an already-closed session?
7. On `POST /api/sync/batch`, does Phase 5.4.0 validate `dateStr`, `hour`, `minute`, and `second` against **UTC** `capturedAtIso` or accept device-local calendar fields?
8. Does Phase 5.4.0 accept `accuracyMeters: 0.0` when location accuracy is unavailable?
9. Does Phase 5.4.0 support `X-AgriTrack-Sync-Capabilities`, `rejectedRecords`, and `HTTP 400 UNSUPPORTED_SYNC_CAPABILITY`? And does it guarantee **never** returning `rejectedRecords` on `HTTP 200` when the capability header is omitted (Legacy Mode)?
10. Which exact HTTP status codes and JSON error `code` values does Phase 5.4.0 return on `POST /api/sync/batch` for `SESSION_INVALID`, `DEVICE_MISMATCH`, `INVALID_RECORD`, and transaction failures?
11. Does Phase 5.4.0 enforce strict employee↔device ownership on `/api/sessions/start`, `/api/sessions/stop`, and `/api/sync/batch`?
12. Does Phase 5.4.0 return `employeeCode`, `fullName`, `fullNameEn`, `fullNameAr`, and `refreshExpiresAt` on both login and refresh, or only login?

---

## 9. Prioritized Remediation Recommendations (Advisory Only — No Code Modified)

### P0 — Required Before Any Compatibility Sign-Off
1. **Provide `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md`** and re-run a targeted delta check resolving all 12 items in §8.
2. **Execute CI build and unit tests** (`:app:compileDebugKotlin`, `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug`) in a JDK 17 / Android SDK 35 environment to establish actual runtime test results.
3. **Keep Partial ACK flags `false`** (`ENABLE_PARTIAL_ACK_V1 = false`, `BACKEND_PARTIAL_ACK_VERIFIED = false`) until Phase 5.4.0 contract and live fallback testing are confirmed.

### P1 — High-Priority Hardening (After Contract Confirmation)
4. **Inspect `POST /api/sessions/stop` response body (`found: Boolean`)** in `SyncWorker.kt:620-622` so an `HTTP 200 { found: false }` can never silently mark a stop event `SYNCED`.
5. **Add explicit handling for `SESSION_INVALID` and `DEVICE_MISMATCH`** on `POST /api/sync/batch` (`SyncWorker.kt:407-519`) matched to Phase 5.4.0's exact HTTP status and error code contract.
6. **Use `stored.deviceId` instead of `inputData` `deviceId`** when calling `POST /api/auth/refresh` (`SyncWorker.kt:159,315,592,692`).
7. **Separate `HTTP 403` from `HTTP 401` in `refreshAccessToken`** (`SyncWorker.kt:706-710`) so transient/policy `403` matches batch/outbox token-preservation behavior rather than wiping tokens.
8. **Verify returned `employeeId` and `deviceId` (plus null-check Gson-parsed required fields)** in `refreshAccessToken` (`SyncWorker.kt:697-705`).

### P2 — Reliability & State Consistency
9. **Add a client-side max-retry cap** or circuit breaker for `InvalidProtocol` / `omittedIds` (`SyncWorker.kt:364-371,390-395`) to prevent indefinite retry loops.
10. **Trigger immediate sync on `SecurityException` session interruption** (`GpsTrackingForegroundService.kt:85-98,221-235`).
11. **Guard `startEmployeeTrackingSession` against an already-`ACTIVE` local session** (`MainActivity.kt:404-435`) and preserve `employees.session_status` on login upsert (`MainActivity.kt:269`, `EmployeeAuthValidator.kt:54`).
12. **Decide whether to call `GET /api/sessions/:employeeId`** after login/restart to reconcile local vs backend session state.
13. **Check `SessionStartResponseDto` status** (`SyncWorker.kt:620-622`) to detect already-closed sessions on late/duplicate start.
14. **Differentiate `HTTP 400` login errors** in `MainActivity.kt:283-289`.
15. **Consider awaiting/queuing logout revocation** (`MainActivity.kt:293-312`) if offline token revocation matters, and avoid wiping diagnostic fields if undesired.

### P3 — Maintainability & Hygiene
16. **Enable Room schema export (`exportSchema = true`)** (`AgriTrackDatabase.kt:39`) for migration verification tests.
17. **Sanitize/categorize persisted `last_error` text** instead of storing raw truncated response bodies (`SyncWorker.kt:93,102`).
18. **Plan upgrade off alpha `security-crypto:1.1.0-alpha06`** (`gradle/libs.versions.toml:15`) when stable replacement/migration is scheduled.
19. **Evaluate tightening editable `deviceId`** (`MainActivity.kt:234`, `TrackerScreen.kt:119`) once backend device binding rules are finalized.

---

## 10. Explicit Final Disclosures

### 10.1 Reference Contract Used
- **Did this audit use `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md`?**  
  **NO.** The file does not exist anywhere in the workspace.
- Comparisons were performed against the local workspace `central-backend/` snapshot (older Phase 3/3.6 legacy code) plus existing workspace audit/contract markdown docs listed below.

### 10.2 Files Inspected
**Prior contract/audit docs (full):**
- `ANDROID_API_ACTUAL_CONTRACT.md` (250 lines)
- `ANDROID_BACKEND_INTEGRATION_CONTRACT.md` (529 lines)
- `ANDROID_BACKEND_FINAL_READ_ONLY_RECONCILIATION.md` (247 lines)
- `ANDROID_P0_P1_P2_COMPATIBILITY_FIX_REPORT.md` (148 lines)

**Local backend snapshot (full):**
- `central-backend/server.ts` (862 lines)
- `central-backend/src/repositories/trackingRepository.ts` (1,227 lines)
- `central-backend/src/auth/cryptoAuth.ts` (119 lines)

**Employee Android main source (full):**
- `employee-android/app/src/main/java/com/agritrack/field/AgriTrackApplication.kt` (12 lines)
- `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt` (437 lines)
- `employee-android/app/src/main/java/com/agritrack/field/ui/TrackerScreen.kt` (259 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt` (231 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/EmployeeAuthValidator.kt` (57 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncCapabilities.kt` (37 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/BatchAckValidator.kt` (136 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt` (726 lines)
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncScheduler.kt` (87 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/AgriTrackDatabase.kt` (129 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt` (137 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/dao/TrackingDao.kt` (497 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/EmployeeAndSessionEntities.kt` (54 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/LocationRecordEntity.kt` (94 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SessionEventOutboxEntity.kt` (54 lines)
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SyncQueueStateEntity.kt` (40 lines)
- `employee-android/app/src/main/java/com/agritrack/field/service/GpsTrackingForegroundService.kt` (330 lines)

**Employee Android config & resources (full):**
- `employee-android/app/src/main/AndroidManifest.xml` (49 lines)
- `employee-android/app/src/main/res/xml/network_security_config.xml` (10 lines)
- `employee-android/app/build.gradle.kts` (147 lines)
- `employee-android/app/proguard-rules.pro` (8 lines)
- `employee-android/gradle/libs.versions.toml` (54 lines)

**Employee Android unit tests:**
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/AuthAndSessionContractTest.kt` (full, 164 lines)
- `employee-android/app/src/test/java/com/agritrack/field/data/remote/BatchSyncAckDtoTest.kt` (full, 201 lines)
- `employee-android/app/src/test/java/com/agritrack/field/sync/BatchAckValidatorTest.kt` (full, 317 lines)
- `employee-android/app/src/test/java/com/agritrack/field/data/local/RoomMigrationAndDaoTest.kt` (full, 372 lines)
- `employee-android/app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` (**partial:** all 33 `@Test` method names + lines `840–1060` read; lines `1–839` and `1061–1080` not read in full)

### 10.3 Files Not Inspected
- `CENTRAL_BACKEND_ACTUAL_API_CONTRACT_PHASE_5_4_0.md` (**missing from workspace**)
- `employee-android/app/src/test/java/com/agritrack/field/sync/SyncWorkerPartialAckTest.kt` (lines `1–839`, `1061–1080`)
- `employee-android/app/src/main/res/values/strings.xml`, `values-ar/strings.xml`, `values/themes.xml`
- `employee-android/build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradle/wrapper/gradle-wrapper.properties`, `README.md`
- `central-backend/src/auth/rateLimiter.ts`, `central-backend/src/db/*`, `central-backend/migrations/*`, `central-backend/tests/*`
- `exports/agritrack-android/**`

### 10.4 Tests Executed and Results
- **Tests executed:** **NONE.**
- **Reason:** `java`, `javac`, `kotlinc`, `gradle`, and `/opt/android-sdk` are not installed in this environment. No compilation, unit test, lint, or APK build result is claimed.

### 10.5 Files Modified
- **Source code, Gradle, dependencies, Room schema/migrations, feature flags, manifests, workflows, backend, dashboard:** **NONE.**
- **New report file created:** `ANDROID_BACKEND_COMPATIBILITY_AUDIT_PHASE_5_4_1.md` (this document only).
