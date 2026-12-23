# AgriTrack — Phase 5.6-E3: Employee Android Staging Readiness Audit

**Target Workspace:** Employee Android ONLY (`employee-android/`)  
**Mode:** STRICT READ-ONLY AUDIT — NO MODIFICATIONS  
**Baseline Commit:** `e038714904b8368c462c312f43c05ec200147309`  
**Date:** 2026-12-22  

---

## 1. Final Verdict

**`BLOCKED — REQUIRED RUNTIME OR EXTERNAL STAGING DEPENDENCY UNAVAILABLE`**

### Summary Rationale
- **Android code readiness:** **Strong — no critical Android defects identified.** The app can accept a Render HTTPS staging URL **without any source-code changes** using existing Gradle/CI configuration (`AGRITRACK_DEBUG_API_URL` or `AGRITRACK_PROD_API_URL`), and all prior audits (`5.5-O3`, `5.6-A`, `5.6-C`) and CI checks (`165/165` unit tests, `0` Lint errors, Debug APK built) pass.
- **Why blocked for staging integration today:**
  1. **External Backend staging unavailable** *(supplied Phase 5.6-E1 context)*: no staging PostgreSQL database is configured/reachable (`/health/ready` returned `503`), required environment config is unprovisioned, and no Render staging URL exists yet.
  2. **External Dashboard staging unconfigured** *(supplied Phase 5.6-E2 context)*: `CENTRAL_API_BASE_URL` is unset; live cookie/CSRF/CSV parity unverified.
  3. **APK rebuild required:** the existing CI artifact (`agritrack-android-debug-apk`, ID `17511632759`) compiles `BuildConfig.API_BASE_URL` to the default `"http://10.0.2.2:3001/"` and cannot reach a Render host.
  4. **No Android runtime host locally:** no `adb`, `emulator`, Android SDK, JDK, Gradle, `/dev/kvm`, or physical device exists in this container.

*(No Render hostname is invented, no live backend requests were attempted, and Central Backend / Admin Dashboard were NOT inspected or modified.)*

---

## 2. Exact Files Inspected (Read-Only)

- `employee-android/app/build.gradle.kts` (`L8–28, L48–95, L129–146`)
- `employee-android/app/proguard-rules.pro`
- `employee-android/app/src/main/AndroidManifest.xml`
- `employee-android/app/src/main/res/xml/network_security_config.xml`
- `employee-android/app/src/main/java/com/agritrack/field/MainActivity.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/SecureAuthStore.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/AgriTrackDatabase.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/dao/TrackingDao.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/EmployeeAndSessionEntities.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/local/entity/SessionEventOutboxEntity.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncApiService.kt`
- `employee-android/app/src/main/java/com/agritrack/field/data/remote/SyncCapabilities.kt`
- `employee-android/app/src/main/java/com/agritrack/field/service/GpsTrackingForegroundService.kt`
- `employee-android/app/src/main/java/com/agritrack/field/sync/BatchAckValidator.kt`
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncCoordinator.kt`
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncScheduler.kt`
- `employee-android/app/src/main/java/com/agritrack/field/sync/SyncWorker.kt` (`L127–152, L306, L320–375, L689–692, L1100–1895, L1985–2107`)
- `.github/workflows/android.yml` (`L17–21, L235–265`)
- Prior reports referenced: `android-lint-warning-audit.md`, `phase-5.6-a-runtime-readiness-audit.md`, `phase-5.6-c-session-stop-consumer-audit.md`.

---

## 3. Audit Findings by Required Area

### 3.1 API Base URL Configuration & Render Compatibility

| Check | Status | Source Evidence & Findings |
|---|---|---|
| `BuildConfig.API_BASE_URL` source | **SOURCE VERIFIED** | `app/build.gradle.kts:8–28, 62–74`. Reads Gradle property or environment variable (`AGRITRACK_DEBUG_API_URL` for debug, `AGRITRACK_PROD_API_URL` for release) and normalizes trailing `/`. |
| Debug default | **SOURCE VERIFIED** | `"http://10.0.2.2:3001/"` (`app/build.gradle.kts:14`) — emulator host loopback only. |
| Release guard against localhost/emulator/HTTP | **SOURCE VERIFIED** | `app/build.gradle.kts:129–146` throws `GradleException` for any `*Release*` task if `AGRITRACK_PROD_API_URL` is blank, non-`https://`, or contains `.example`, `localhost`, `127.0.0.1`, or `10.0.2.2`. **Release builds cannot accidentally retain localhost or emulator URLs.** |
| Cleartext exceptions | **SOURCE VERIFIED** | `res/xml/network_security_config.xml:3–8` sets `<base-config cleartextTrafficPermitted="false" />`, allowing cleartext **only** for `10.0.2.2`, `127.0.0.1`, and `localhost` (`includeSubdomains="false"`). Any HTTPS Render URL works out of the box; non-loopback `http://` URLs are rejected by Android OS. |
| Supply Render HTTPS URL without source changes? | **YES (SOURCE VERIFIED)** | Pass `-PAGRITRACK_DEBUG_API_URL=https://<render-host>/` via `workflow_dispatch` input `debug_api_url` (`.github/workflows/android.yml:17–21, 237–255`), or supply `AGRITRACK_PROD_API_URL` for a release build. |
| Release signing config | **OBSERVATION** | No `signingConfigs` block exists in `app/build.gradle.kts`; release APKs require external signing before installation. |
| Cleartext XML scope hygiene | **LOW NOTE** | `network_security_config.xml` resides in `src/main/res/xml/` (not `src/debug/res/xml/`), though `<base-config>` blocks non-loopback cleartext and release builds block loopback URLs. |

### 3.2 Authentication & Session Protection

- **Login & device identity (`SOURCE VERIFIED / UNIT TEST VERIFIED`):** `POST /api/auth/session-token` sends `employeeId`, `deviceId`, and `password`; validates non-blank response fields and parseable ISO `expiresAt` before persisting (`MainActivity.kt:280–315`, `SyncApiService.kt:15–22, 170–173`).
- **Encrypted storage (`SOURCE VERIFIED`):** `SecureAuthStore.kt:43–53` uses `EncryptedSharedPreferences` (`AES256_SIV` keys, `AES256_GCM` values) + Android Keystore `MasterKey` (`AES256_GCM`). Synchronous `.commit()` executes off the main thread (`L74, 107, 122`).
- **Token expiry & refresh (`SOURCE VERIFIED / UNIT TEST VERIFIED`):** `REFRESH_LEAD_TIME_MS = 60_000L` (`SyncWorker.kt:2102`); `401` triggers guarded refresh inside `withTokenRefreshLock` + `NonCancellable` + `withAuthStateLock` (`SyncWorker.kt:1119–1189, 1887–2026`).
- **Logout (`SOURCE VERIFIED`):** Clears `SecureAuthStore` synchronously under lock, bumps `sessionGeneration`, verifies `getSession() == null`, cancels WorkManager jobs (`SyncScheduler.cancelSync`), and calls `POST /api/auth/logout` best-effort (`MainActivity.kt:337–398`).
- **Stale worker protection (`SOURCE VERIFIED / UNIT TEST VERIFIED`):** `SyncCoordinator` mutex hierarchy + `sessionGeneration` + `refreshToken` match prevent stale workers from overwriting/clearing newer sessions (`SyncWorker.kt:329–367, 1989–2025`).
- **Known residual risk:** Refresh-token rotation atomicity across OS process death between the remote HTTP `/api/auth/refresh` response and local `.commit()` cannot be guaranteed by in-memory client locks alone (`SyncCoordinator.kt:21–24`).

### 3.3 Session Lifecycle & Outbox Contract

- **Start/stop & offline persistence (`SOURCE VERIFIED / UNIT TEST VERIFIED`):** `TrackingDao.startSessionTransaction` (`L145–168`) and `stopSessionTransaction` (`L170–197`) atomically update `tracking_sessions`, `employees.session_status`, and insert `START`/`STOP`/`INTERRUPTED` rows into `session_events_outbox` with non-null `session_started_at_iso`.
- **Recovery (`SOURCE VERIFIED / UNIT TEST VERIFIED`):** `MainActivity.onCreate` (`L67–71`) runs `recoverInterruptedSessionsOnBoot` when `!GpsTrackingForegroundService.isRunning` — closes orphaned `ACTIVE` sessions as `INTERRUPTED` and queues outbox events without restarting GPS.
- **`found:true` / `found:false` handling (confirmed in Phase 5.6-C, `SOURCE VERIFIED / UNIT TEST VERIFIED`):**
  - `SessionStopResponseDto` (`SyncApiService.kt:94–103`) contains only `found`, `sessionId`, `status`, `endedAt`.
  - `found:true` + matching `sessionId` marks `SYNCED` immediately (`SyncWorker.kt:1840–1848`).
  - `found:false` + matching `sessionId` + valid **local** `event.sessionStartedAtIso` + accepted `status` (`completed`/`interrupted`/`closed`) or non-blank `endedAt` marks `SYNCED` (`SyncWorker.kt:1850–1863`).
  - Missing/invalid local `sessionStartedAtIso` or missing closure evidence safely pauses with `PAUSE_CONFIGURATION` (`SESSION_STOP_MISSING_STARTED_AT` / `SESSION_STOP_UNCONFIRMED`).

### 3.4 GPS Synchronization & HTTP Status Matrix (`SyncWorker.kt:1114–1506`)

- **Batch size:** `BATCH_SIZE = 100` (`SyncWorker.kt:2094`, `TrackingDao.kt:209`).
- **Legacy ACK & Partial ACK:** `acceptedIds` and `duplicateIds` validated by `BatchAckValidator.kt:22–135`; unexpected/overlapping/blank IDs rejected as `InvalidProtocol`; Partial ACK disabled by default (`app/build.gradle.kts:30–46`, `SyncCapabilities.kt:17–29`).
- **Retry categories & limits:** Independent `PROTOCOL=3`, `TRANSIENT_5XX=5`, `UNCLASSIFIED_HTTP=5`, `REFRESH_5XX=5` (`SyncWorker.kt:2097–2100`), persisted with checked `.commit()` in `SyncCooldownStore.kt:443`.
- **Offline preservation:** Failed uploads never delete rows; Room v5 has zero `fallbackToDestructiveMigration` and zero `DELETE FROM` queries (`AgriTrackDatabase.kt:30–126`).

| HTTP Status | Android Batch Behavior (`SyncWorker.kt`) | Queue / Record Outcome |
|---|---|---|
| `400` (`INVALID_RECORD`) | Bisects batch down to single record (`L1389–1448`); isolates single invalid record only | Single row `PERMANENT_FAILED`; valid records unaffected |
| `400` (`INVALID_BATCH`/`UNSUPPORTED_SYNC_CAPABILITY`) / `404` | Legacy fallback once for `UNSUPPORTED_SYNC_CAPABILITY` (`L1364–1388`); otherwise pauses config (`L1449–1463`) | `BLOCKED_CONFIGURATION` + `PAUSE_CONFIGURATION` (preserved) |
| `401` (`AUTH_REQUIRED`) | Refreshes token once (`L1119–1189`); if expired/denied, pauses auth if session still current (`L1350–1363`) | `BLOCKED_AUTH` + `PAUSE_AUTH` (preserved) |
| `403` | Token-preserving auth pause if session still current (`L1337–1349`) | `BLOCKED_AUTH` + `PAUSE_AUTH` (preserved) |
| `409` | Pauses immediately without infinite retries (`L1314–1327`) | `BLOCKED_CONFIGURATION` + `PAUSE_CONFIGURATION` (preserved) |
| `413` (`PAYLOAD_TOO_LARGE`) | Deterministically bisects oversized slice (`L1298–1313`) | Preserved locally; isolates only unsendable single record |
| `429` (`RATE_LIMITED`) | Parses `Retry-After`, persists durable cooldown, schedules deduplicated delayed retry (`L1328–1336`) | `RETRYABLE_FAILED` (no retry-count inflation) |
| `500` / `503` (all `5xx`) | Bounded `SERVER_5XX` retry up to `MAX_TRANSIENT_5XX_RETRIES = 5` (`L1464–1476`) | `RETRYABLE_FAILED`, then `PAUSE_CONFIGURATION` (`SERVER_RETRY_EXHAUSTED`) |

### 3.5 Runtime Readiness

- **Permissions (`AndroidManifest.xml:5–11`):** `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`, `ACCESS_NETWORK_STATE`, `INTERNET`. **No** `ACCESS_BACKGROUND_LOCATION` and **no** `BOOT_COMPLETED` receiver.
- **Foreground service & GPS interval (`GpsTrackingForegroundService.kt`):** Explicit start only, `START_NOT_STICKY` on every exit, `TEN_MINUTES_MS = 10L * 60L * 1000L` (`L351`), `ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION`, `FLAG_IMMUTABLE` `PendingIntent`s, ongoing notification with Stop action, permission-revocation auto-stop (`L165–184, 238–256`).
- **Android 13+ notification caveat:** If Location is granted while `POST_NOTIFICATIONS` is denied (`MainActivity.kt:179`), tracking starts without a visible notification — confirm UX during runtime testing.
- **Battery/Doze drift:** Coroutine `delay(TEN_MINUTES_MS)` without `AlarmManager`/WakeLock requires real-device verification under Doze and OEM restrictions.
- **Missing launcher icon (`LOW`):** No `drawable/` or `mipmap/` icons exist yet (`AndroidManifest.xml:13:6`).

### 3.6 Security Review

- **No embedded production secrets:** Confirmed zero hardcoded API keys, passwords, or Bearer tokens in `employee-android/app/src/main/`.
- **HTTPS enforced:** `<base-config cleartextTrafficPermitted="false" />` (`network_security_config.xml:3`) and release HTTPS validation (`app/build.gradle.kts:129–146`).
- **No unintended GPS collection:** Zero background tracking outside explicit active sessions.
- **Log & error sanitization:** `HttpLoggingInterceptor` uses `Level.BASIC` (debug) / `Level.NONE` (release) with `redactHeader("Authorization")` (`SyncApiService.kt:206–213`); `parseApiError` (`SyncWorker.kt:127–152`) discards raw server error bodies and logs only sanitized diagnostic codes/summaries.
- **Data transfer / backup exposure (`MEDIUM`, Lint `#50`):** `android:allowBackup="false"` (`AndroidManifest.xml:15:30`) does not block Android 12+ device-to-device transfer without `android:dataExtractionRules`. Prioritized for a future security/privacy phase before production rollout.
- **ProGuard/R8 (`proguard-rules.pro`):** Preserves `com.agritrack.field.data.remote.**` DTOs and `@retrofit2.http.*` methods for release builds (`isMinifyEnabled = true`). Release APK execution still requires runtime verification.

---

## 4. Render Staging Connection Readiness Breakdown

| Category | Exact Requirement |
|---|---|
| **Existing build config (no source changes)** | Supply Render HTTPS URL via `-PAGRITRACK_DEBUG_API_URL=https://<render-host>/` (or `workflow_dispatch` input `debug_api_url`) for Debug APK, or `-PAGRITRACK_PROD_API_URL=https://<render-host>/` for Release APK. Keep Partial ACK flags `false`. |
| **Requires source changes?** | **None required for staging connection.** Optional later hardening (non-blocking): `data_extraction_rules.xml` (`MEDIUM`), launcher icons (`LOW`), `signingConfigs` for Release builds, moving loopback cleartext rules to `src/debug/res/xml/`, and checking `POST_NOTIFICATIONS` UX / `SecureAuthStore.commit()` `Boolean`. |
| **Requires a new APK build** | **YES.** Artifact `17511632759` is compiled with `"http://10.0.2.2:3001/"`; trigger a fresh CI build once the Render staging URL exists. |
| **Requires real staging server** | **YES.** Provision Render Backend + staging PostgreSQL so `/health/ready` returns `200` (currently `503` per Phase 5.6-E1), configure staging test employee/device credentials, and set Dashboard `CENTRAL_API_BASE_URL` (per Phase 5.6-E2). |
| **Requires physical Android device / emulator** | **YES.** Provision API 26–35 emulator and/or physical device with `adb` and `logcat` to execute runtime tests. |

---

## 5. Staging Runtime Test Plan (Status Matrix)

| # | Test Case | Current Evidence Status | Notes |
|---|---|---|---|
| 1 | Install and launch APK (built with Render URL) | **BLOCKED BY EXTERNAL DEPENDENCY** | New staging-configured APK & device/emulator required |
| 2 | Login with staging employee | **SOURCE VERIFIED / UNIT TEST VERIFIED / BLOCKED BY EXTERNAL DEPENDENCY** | Requires live staging Backend + DB + test account |
| 3 | Start a tracking session | **SOURCE VERIFIED / UNIT TEST VERIFIED / BLOCKED BY EXTERNAL DEPENDENCY** | Verify `POST /api/sessions/start` on staging |
| 4 | Confirm GPS collection only during active session | **SOURCE VERIFIED / NOT VERIFIED (RUNTIME)** | Requires real device/emulator `dumpsys` + Room check |
| 5 | Stop the session | **SOURCE VERIFIED / UNIT TEST VERIFIED / BLOCKED BY EXTERNAL DEPENDENCY** | Confirm `POST /api/sessions/stop` (`found:true` & `found:false`) |
| 6 | Disable network and generate queued records | **SOURCE VERIFIED / UNIT TEST VERIFIED / NOT VERIFIED (RUNTIME)** | Airplane mode test on device |
| 7 | Restore network and verify synchronization | **SOURCE VERIFIED / UNIT TEST VERIFIED / BLOCKED BY EXTERNAL DEPENDENCY** | Requires reachable staging Backend |
| 8 | Verify `acceptedIds` and `duplicateIds` ACK handling | **SOURCE VERIFIED / UNIT TEST VERIFIED / CI VERIFIED / NOT VERIFIED (RUNTIME)** | Confirm live staging payload & duplicate replay |
| 9 | Verify retry behavior after temporary server errors (`429`/`500`/`503`) | **SOURCE VERIFIED / UNIT TEST VERIFIED / CI VERIFIED / NOT VERIFIED (RUNTIME)** | Staging proxy or fault-injection check |
| 10 | Verify session and token behavior after process restart | **SOURCE VERIFIED / UNIT TEST VERIFIED / NOT VERIFIED (RUNTIME)** | Include refresh-token rotation + cooldown survival |
| 11 | Verify records appear in Backend and Dashboard | **BLOCKED BY EXTERNAL DEPENDENCY** | Requires Phase 5.6-E1 (DB `/health/ready` 200) and Phase 5.6-E2 (`CENTRAL_API_BASE_URL`) |

---

## 6. Verified vs. Unverified Claims & Residual Risks

- **Verified (Source / Unit Test / Prior CI):** Baseline `e038714904b8368c462c312f43c05ec200147309`, Gradle URL override & release HTTPS guard, cleartext restriction, auth/session locks, Room v5 invariants, batch size `100`, Partial ACK disabled, `acceptedIds`/`duplicateIds` validator, HTTP status handling (`400`/`401`/`403`/`409`/`413`/`429`/`500`/`503`), session-stop consumer contract, foreground service 10-min design, log sanitization, and zero embedded secrets.
- **Unverified / Blocked:** Live Render Backend connectivity (DB disconnected / `/health/ready` `503`), live Dashboard upstream parity (`CENTRAL_API_BASE_URL` unset), all real-device runtime tests, Keystore behavior across OS upgrades, Doze GPS interval drift, Android 13+ denied-notification UX, and R8-minified release APK runtime execution.
- **Residual risks (non-blocking for staging, address before production):** Refresh-token process-death rotation window, `DataExtractionRules` (`MEDIUM`, D2D transfer/Keystore mismatch), `MissingApplicationIcon` (`LOW`), `security-crypto` `1.1.0-alpha06` → `1.1.0` (`LOW`), and unchecked `.commit()` `Boolean` in `SecureAuthStore.kt`.

---

## 7. Read-Only Compliance Confirmation

- **Only file created:** `employee-android/ci-reports/phase-5.6-e3-staging-readiness-audit.md`.
- **Unchanged:** All Kotlin source, tests, Gradle files/dependencies, `AndroidManifest.xml`, Room schema/migrations, API contracts, CI workflows, build configuration/API URLs, Backend, and Admin Dashboard.
- No APKs created/modified, no commits/pushes/deploys, no production connections or credentials used.
