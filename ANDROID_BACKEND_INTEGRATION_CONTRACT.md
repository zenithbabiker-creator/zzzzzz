# AgriTrack — Employee Android API & Backend Integration Contract

> **Scope & Verification Boundary**: This document was produced by inspecting **only** the `employee-android/` Android project in read-only mode. Central Backend and Admin Dashboard source files were **not** inspected, so every backend expectation documented here reflects the contract required and assumed by the Employee Android client. Backend compatibility is **not verified** against backend source code in this report.

---

## 1. Android Project Structure & Component Mapping

- **Project Root**: `employee-android/`
- **Gradle Project Name**: `AgriTrackEmployee` (`employee-android/settings.gradle.kts:23`)
- **Module**: `:app` (`employee-android/app/build.gradle.kts`)
- **Application ID & Namespace**: `com.agritrack.field` (`employee-android/app/build.gradle.kts:31,35`)
- **Toolchain & SDK Configuration** (`employee-android/app/build.gradle.kts`, `employee-android/gradle/libs.versions.toml`, `employee-android/gradle/wrapper/gradle-wrapper.properties`):
  - AGP `8.7.2`, Kotlin `2.0.21`, KSP `2.0.21-1.0.26`, Gradle `8.10.2`, JDK `17`
  - `minSdk = 26`, `targetSdk = 35`, `compileSdk = 35`, `versionCode = 1`, `versionName = "1.0.0"`

### Directory & Source File Inventory (`employee-android/`)

```text
employee-android/
├── build.gradle.kts
├── gradle.properties
├── settings.gradle.kts
├── gradle/
│   ├── libs.versions.toml
│   └── wrapper/
│       └── gradle-wrapper.properties
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/
        │   ├── values/strings.xml
        │   ├── values/themes.xml
        │   ├── values-ar/strings.xml
        │   └── xml/network_security_config.xml
        └── java/com/agritrack/field/
            ├── AgriTrackApplication.kt
            ├── MainActivity.kt
            ├── data/
            │   ├── local/
            │   │   ├── AgriTrackDatabase.kt
            │   │   ├── SecureAuthStore.kt
            │   │   ├── dao/TrackingDao.kt
            │   │   └── entity/
            │   │       ├── EmployeeAndSessionEntities.kt
            │   │       ├── LocationRecordEntity.kt
            │   │       ├── SessionEventOutboxEntity.kt
            │   │       └── SyncQueueStateEntity.kt
            │   └── remote/
            │       └── SyncApiService.kt
            ├── service/
            │   └── GpsTrackingForegroundService.kt
            ├── sync/
            │   ├── SyncScheduler.kt
            │   └── SyncWorker.kt
            └── ui/
                └── TrackerScreen.kt
```

### Responsibility Mapping

| Responsibility | Exact Files, Classes & Line References |
|---|---|
| **Authentication & Login** | `MainActivity.kt` (`MainActivity.onSignIn` lines `230–299`, `onSignOut` lines `300–319`, `reauthNotice` handling lines `61–62, 80–89, 153–159, 189–195`); `TrackerScreen.kt` (sign-in form lines `88–150`); `SecureAuthStore.kt` (`SecureAuthStore` lines `23–118` using Android Keystore `MasterKey` `AES256_GCM` + `EncryptedSharedPreferences` `"agritrack_secure_auth"`); `SyncWorker.kt` (`refreshAccessToken` lines `584–618`); `SyncApiService.kt` (`requestSessionToken`, `refreshSessionToken`, `logoutSession` lines `101–114`). |
| **Employee Identification** | `MainActivity.kt` (normalizes uppercase & validates against `^(EMP\|AG)-[A-Z0-9-]{1,32}$` at lines `231–236`; persists `EmployeeEntity` lines `266–275`); `EmployeeAndSessionEntities.kt` (`EmployeeEntity` lines `8–31`); `SecureAuthStore.kt` (`KEY_EMPLOYEE_ID`, `KEY_LAST_EMPLOYEE_ID` lines `109, 114`). |
| **Device Identification** | `MainActivity.kt` (initializes `deviceId` from `initialSession?.deviceId ?: initialReauth?.deviceId ?: "AND-DEV-${Build.MODEL.take(6).uppercase()}"` at lines `67–73`, normalizes uppercase at line `232`, adopts server-returned `body.deviceId` at line `281`); `SecureAuthStore.kt` (`KEY_DEVICE_ID`, `KEY_LAST_DEVICE_ID` lines `110, 115`). |
| **Session Start & Stop** | `MainActivity.kt` (`startEmployeeTrackingSession` lines `411–442`, `onStopSession` lines `348–379`, boot/crash recovery `recoverInterruptedSessionsOnBoot` lines `55–59`); `GpsTrackingForegroundService.kt` (`ACTION_START` lines `52–102`, `ACTION_STOP` lines `103–140`, permission-revocation `INTERRUPTED` lines `154–173`, `SecurityException` handling lines `85–98, 221–235`); `TrackingDao.kt` (`startSessionTransaction` lines `104–122`, `stopSessionTransaction` lines `124–151`, `recoverInterruptedSessionsOnBoot` lines `362–385`); `EmployeeAndSessionEntities.kt` (`TrackingSessionEntity` lines `33–53`). |
| **GPS Collection** | `GpsTrackingForegroundService.kt` (`GpsTrackingForegroundService.startPeriodicCapture` lines `145–241` using `LocationServices.getFusedLocationProviderClient` with `Priority.PRIORITY_HIGH_ACCURACY` every `TEN_MINUTES_MS = 10L * 60L * 1000L` at line `327`, checking `LocationManagerCompat.isLocationEnabled` lines `251–254`, reading battery via `BatteryManager` lines `256–260`); `LocationRecordEntity.kt` (`LocationRecordEntity` lines `26–84`). |
| **Room Database** | `AgriTrackDatabase.kt` (`AgriTrackDatabase` `version = 4`, `exportSchema = false`, DB `"agritrack_offline.db"`, `Converters`, `MIGRATION_1_2`, `MIGRATION_2_3`, `MIGRATION_3_4` lines `19–120`); `TrackingDao.kt` (`TrackingDao` lines `18–386`); entities in `data/local/entity/`. |
| **Outbox Events** | `SessionEventOutboxEntity.kt` (table `session_events_outbox`, `eventType`: `"START" \| "STOP" \| "INTERRUPTED"`, lines `9–53`); `TrackingDao.kt` (lines `45–151, 325–330, 340–347`); `SyncWorker.kt` (Phase 1 `START` lines `164–183`, Phase 3 `STOP`/`INTERRUPTED` lines `209–228`, `syncSessionOutboxEvent` lines `438–582`). |
| **WorkManager Synchronization** | `AgriTrackApplication.kt` (`Configuration.Provider` lines `6–11`); `SyncScheduler.kt` (`schedulePeriodicSync` 15-min periodic `ExistingPeriodicWorkPolicy.KEEP` lines `22–47`, `triggerImmediateSyncOnConnect` lines `49–76`, `cancelSync` lines `78–82`); `SyncWorker.kt` (`SyncWorker` lines `26–626`). |
| **Retrofit API Interfaces** | `SyncApiService.kt` (`SyncApiService` interface lines `100–132`, factory `SyncApiService.create(baseUrl)` lines `135–158` with `GsonConverterFactory`, OkHttp timeouts `15s` connect / `30s` read / `30s` write, `HttpLoggingInterceptor` `BASIC` in `DEBUG` / `NONE` in release + `redactHeader("Authorization")`). |
| **Network & Build Configuration** | `employee-android/app/build.gradle.kts` (`BuildConfig.API_BASE_URL` lines `8–28, 42–54, 94–111`: debug defaults to `"http://10.0.2.2:3001/"`; release requires HTTPS non-localhost/example URL via `AGRITRACK_PROD_API_URL`); `AndroidManifest.xml` (lines `4–18` declaring permissions and `android:networkSecurityConfig="@xml/network_security_config"`, `android:allowBackup="false"`); `res/xml/network_security_config.xml` (cleartext disabled except `10.0.2.2`, `127.0.0.1`, `localhost`); `app/proguard-rules.pro` (retains `com.agritrack.field.data.remote.**` and `@retrofit2.http.*` methods). |

---

## 2. Extracted API Requests (`SyncApiService.kt`)

All HTTP requests are issued via Retrofit relative to `BuildConfig.API_BASE_URL` (guaranteed to end with `/` by `app/build.gradle.kts:15,24-28`). All `@Body` payloads use `GsonConverterFactory` (`Content-Type: application/json; charset=UTF-8`). No `GET`, `PUT`, `PATCH`, or `DELETE` endpoints exist in `employee-android/`.

### 2.1 Login / Initial Session Token
- **Endpoint**: `POST api/auth/session-token` (`{API_BASE_URL}api/auth/session-token`)
- **HTTP Method**: `POST`
- **Request Headers**: `Content-Type: application/json; charset=UTF-8` (implicit via `@Body`; no `Authorization` header)
- **Authentication Required**: None (credential-based exchange)
- **Request Body (`SessionTokenRequestDto`)**:
  - `employeeId`: `String` (normalized uppercase, trimmed, matches `^(EMP|AG)-[A-Z0-9-]{1,32}$`)
  - `deviceId`: `String` (normalized uppercase, trimmed, non-empty)
  - `passcode`: `String` (plaintext over TLS in production, min length 4 enforced client-side; no client-side SHA-256 hashing)
- **Expected Response (`2xx` + non-null `SessionTokenResponseDto`)**:
  - `token`: `String` (non-null bearer access token)
  - `refreshToken`: `String` (non-null refresh token)
  - `employeeId`: `String` (non-null canonical employee ID)
  - `deviceId`: `String` (non-null canonical device ID)
  - `fullNameEn`: `String?` (nullable, optional)
  - `fullNameAr`: `String?` (nullable, optional)
  - `expiresAt`: `String` (non-null ISO-8601 instant string parsed via `Instant.parse`)
  - `refreshExpiresAt`: `String?` (nullable, optional)
- **Error Handling** (`MainActivity.kt:290-296`):
  - `401` → UI displays `"Invalid employee credentials"`
  - `403` → UI displays `"Account inactive or device conflict"`
  - `429` → UI displays `"Too many failed sign-in attempts; wait 15 minutes before retrying"`
  - Network/null response → UI displays `"Central backend unreachable; check connectivity to sign in"`
  - Other HTTP status → UI displays `"Authentication error (${response.code()})"`
- **Source**: `SyncApiService.kt:101-104` (`requestSessionToken`); called at `MainActivity.kt:246-252`.

### 2.2 Refresh Access Token
- **Endpoint**: `POST api/auth/refresh` (`{API_BASE_URL}api/auth/refresh`)
- **HTTP Method**: `POST`
- **Request Headers**: `Content-Type: application/json; charset=UTF-8` (no `Authorization` header)
- **Authentication Required**: Refresh token possession (`refreshToken`)
- **Request Body (`RefreshTokenRequestDto`)**:
  - `employeeId`: `String`
  - `deviceId`: `String`
  - `refreshToken`: `String`
- **Expected Response (`2xx` + non-null `SessionTokenResponseDto`)**:
  - Same `SessionTokenResponseDto` shape (`token`, `refreshToken`, `employeeId`, `deviceId`, `expiresAt`, optional `fullNameEn`, `fullNameAr`, `refreshExpiresAt`). Overwrites stored session tokens in `SecureAuthStore.saveSession`.
- **Error Handling** (`SyncWorker.kt:608-617`, `140-160`, `287-312`, `494-519`):
  - `401` or `403` → `RefreshOutcome.AuthExpired` → pauses queue via `dao.pauseQueueForAuth(..., httpStatus = 401, errorCode = "AUTH_REQUIRED", ...)` (`BLOCKED_AUTH`), calls `authStore.markReauthRequired(...)` clearing tokens, and aborts worker with `Result.failure()`.
  - Any other non-2xx HTTP status or network exception → `RefreshOutcome.RetryableError` → records stay `RETRYABLE_FAILED` and worker returns `Result.retry()`.
- **Source**: `SyncApiService.kt:106-109` (`refreshSessionToken`); called at `SyncWorker.kt:591-597` (`refreshAccessToken`).

### 2.3 Logout / Token Revocation
- **Endpoint**: `POST api/auth/logout` (`{API_BASE_URL}api/auth/logout`)
- **HTTP Method**: `POST`
- **Request Headers**: `Authorization: Bearer <accessToken>` (`@Header("Authorization") bearerToken: String`)
- **Authentication Required**: Bearer access token
- **Request Body**: Empty (no `@Body` parameter)
- **Expected Response (`LogoutResponseDto`)**:
  - `ok`: `Boolean`
  - `revoked`: `Int`
- **Error Handling** (`MainActivity.kt:305-315`): Best-effort fire-and-forget wrapped in `runCatching`; local WorkManager jobs are cancelled and `authStore.clear()` executes regardless of network outcome.
- **Source**: `SyncApiService.kt:111-114` (`logoutSession`); called at `MainActivity.kt:306-308` (`onSignOut`).

### 2.4 Session Start (Outbox Sync)
- **Endpoint**: `POST api/sessions/start` (`{API_BASE_URL}api/sessions/start`)
- **HTTP Method**: `POST`
- **Request Headers**:
  - `Authorization: Bearer <accessToken>`
  - `Content-Type: application/json; charset=UTF-8`
- **Authentication Required**: Bearer access token (proactively refreshed if `< 60_000L` ms remaining before expiry; retried once after refresh if server returns `401`)
- **Request Body (`SessionStartRequestDto`)**:
  - `sessionId`: `String` (client-generated UUID from `TrackingSessionEntity.sessionId`)
  - `deviceId`: `String`
  - `startedAtIso`: `String` (`Instant.ofEpochMilli(session.startedAtEpochMs).toString()`, UTC ISO-8601)
- **Expected Response (`2xx` — `SessionStartResponseDto`)**:
  - `sessionId`: `String`
  - `status`: `String`
  - `startedAt`: `String`
  - *(Note: `SyncWorker.syncSessionOutboxEvent` only checks `if (isSuccessful)` at line `522` and does not deserialize or inspect `SessionStartResponseDto` body fields.)*
- **Error Handling** (`SyncWorker.kt:480-581`):
  - `401` → attempts single token refresh; if missing/expired → `BLOCKED_AUTH` (`httpStatus = 401`) + `markReauthRequired` + `Result.failure()`; if `401` recurs or `code == "AUTH_REQUIRED"` → `BLOCKED_AUTH` + `markReauthRequired` + `Result.failure()`.
  - `403` → `BLOCKED_AUTH` (`httpStatus = 403`) + `Result.failure()` (**tokens preserved**, not cleared).
  - `code == "SESSION_INVALID"` (any non-401/403 error status) → `markSessionEventPermanentFailed` (`PERMANENT_FAILED`), retained locally, continues remaining outbox/batches (`Result.failure()` at end of `doWork()`).
  - `400` / `404` / `code == "UNKNOWN_ENDPOINT"` / `code == "INVALID_BATCH"` → `pauseQueueForConfiguration` (`BLOCKED_CONFIGURATION`) + `Result.failure()`.
  - `5xx` / `429` / network exceptions → `markSessionEventRetryableFailed` (`RETRYABLE_FAILED`) + `Result.retry()`.
- **Source**: `SyncApiService.kt:116-120` (`startSession`); called at `SyncWorker.kt:450-460` (`syncSessionOutboxEvent`).

### 2.5 Session Stop / Interrupted (Outbox Sync)
- **Endpoint**: `POST api/sessions/stop` (`{API_BASE_URL}api/sessions/stop`)
- **HTTP Method**: `POST`
- **Request Headers**:
  - `Authorization: Bearer <accessToken>`
  - `Content-Type: application/json; charset=UTF-8`
- **Authentication Required**: Bearer access token (same proactive refresh & single `401` retry flow)
- **Request Body (`SessionStopRequestDto`)**:
  - `sessionId`: `String`
  - `endedAtIso`: `String` (`Instant.ofEpochMilli(endedAt).toString()`, UTC ISO-8601)
  - `deviceId`: `String?` (nullable in DTO; always populated from `SessionEventOutboxEntity.deviceId` at `SyncWorker.kt:468`)
  - `startedAtIso`: `String?` (nullable in DTO; always populated from `SessionEventOutboxEntity.sessionStartedAtIso` at `SyncWorker.kt:469`)
  - `status`: `String` (default `"completed"`; sends `"interrupted"` when `event.eventType == "INTERRUPTED"` else `"completed"` at `SyncWorker.kt:462`)
- **Expected Response (`2xx` — `SessionStopResponseDto`)**:
  - `found`: `Boolean`
  - `sessionId`: `String`
  - `status`: `String?`
  - `endedAt`: `String?`
  - *(Note: `SyncWorker.syncSessionOutboxEvent` checks `isSuccessful` at line `522` without reading `SessionStopResponseDto` fields.)*
- **Error Handling**: Identical to `POST api/sessions/start` (`SyncWorker.kt:480-581`). Note that if the backend returns `404` with `code == "SESSION_INVALID"`, `SyncWorker` classifies it under `parsedErr.code == "SESSION_INVALID"` (`PERMANENT_FAILED`); if `404` has no `SESSION_INVALID` code, it falls into `BLOCKED_CONFIGURATION`.
- **Source**: `SyncApiService.kt:122-126` (`stopSession`); called at `SyncWorker.kt:462-475` (`syncSessionOutboxEvent`).

### 2.6 Offline GPS Batch Upload
- **Endpoint**: `POST api/sync/batch` (`{API_BASE_URL}api/sync/batch`)
- **HTTP Method**: `POST`
- **Request Headers**:
  - `Authorization: Bearer <accessToken>`
  - `Content-Type: application/json; charset=UTF-8`
- **Authentication Required**: Bearer access token (proactive refresh `< 60_000L` ms + single `401` refresh retry)
- **Request Body (`BatchSyncPayloadDto`)**:
  - `batchId`: `String` (fresh `UUID.randomUUID().toString()` per HTTP upload attempt/slice)
  - `records`: `List<LocationUploadDto>` (up to `SyncWorker.BATCH_SIZE = 100` items per batch, ordered `captured_at_epoch_ms ASC`)
    - Each `LocationUploadDto` contains:
      - `recordId`: `String`
      - `sessionId`: `String`
      - `employeeId`: `String`
      - `deviceId`: `String`
      - `latitude`: `Double`
      - `longitude`: `Double`
      - `capturedAtIso`: `String` (UTC `DateTimeFormatter.ISO_INSTANT`)
      - `capturedAtEpochMs`: `Long`
      - `dateStr`: `String` (`LocalDate.toString()` in `ZoneId.systemDefault()`)
      - `hour`: `Int` (`0..23` in `ZoneId.systemDefault()`)
      - `minute`: `Int` (`0..59` in `ZoneId.systemDefault()`)
      - `second`: `Int` (`0..59` in `ZoneId.systemDefault()`)
      - `accuracyMeters`: `Float`
      - `provider`: `String`
      - `batteryPercent`: `Int?` (nullable `0..100`)
- **Expected Response (`2xx` + non-null `BatchSyncAckDto`)**:
  - `batchId`: `String`
  - `serverReceivedAt`: `String` (stored into `LocationRecordEntity.serverSyncedAt`)
  - `acceptedIds`: `List<String>`
  - `duplicateIds`: `List<String>`
  - `totalPersistedForEmployee`: `Int`
- **Error Handling** (`SyncWorker.kt:269-435`):
  - `2xx` with omitted IDs (`sliceIds - (acceptedIds + duplicateIds)`) → omitted IDs marked `RETRYABLE_FAILED` + `Result.retry()`.
  - `401` → single refresh attempt; on failure/missing refresh token or post-refresh `401`/`AUTH_REQUIRED` → `pauseQueueForAuth(..., httpStatus = 401)` + `markReauthRequired` + `Result.failure()`.
  - `403` → `pauseQueueForAuth(..., httpStatus = 403)` (**tokens preserved**) + `Result.failure()`.
  - `400` AND `code == "INVALID_RECORD"` → binary bisection (`slice.subList(0, mid)` and `slice.subList(mid, size)`) until `slice.size == 1`; single bad record marked `PERMANENT_FAILED` (retained locally), valid sibling records sync normally, worker finishes with `Result.failure()` if any `PERMANENT_FAILED` occurred.
  - `400` (without `INVALID_RECORD`) or `404` or `code == "INVALID_BATCH"` or `code == "UNKNOWN_ENDPOINT"` → **no bisection**; entire slice marked `BLOCKED_CONFIGURATION`, `sync_queue_state.pause_type = "CONFIGURATION"`, `Result.failure()`.
  - `5xx` / `429` / network exceptions → `markBatchRetryableFailed` (`RETRYABLE_FAILED`) + `Result.retry()`.
- **Source**: `SyncApiService.kt:128-132` (`uploadBatch`); called at `SyncWorker.kt:244-268, 290` (`uploadLocationSlice`).

### 2.7 Session Status / History Fetch Endpoints
- **Not implemented in Android**: `SyncApiService.kt` contains **no** `GET /api/sessions/...`, `GET /api/sync/records/...`, or status polling endpoints. Sync counts and active session state in `TrackerScreen` are observed solely from local Room tables (`TrackingDao.kt`).

---

## 3. Exact Kotlin Data Structures & DTOs

> **Gson Serialization Note**: None of the DTOs use `@SerializedName(...)` annotations; JSON property names equal the exact Kotlin property names listed below. Non-null Kotlin types without defaults in Retrofit response DTOs may cause runtime NPEs downstream if omitted by the server (except nullable fields marked `?`).

### 3.1 Authentication, Employee & Device DTOs (`SyncApiService.kt:14-40`)

```kotlin
data class SessionTokenRequestDto(
    val employeeId: String,
    val deviceId: String,
    val passcode: String
)

data class RefreshTokenRequestDto(
    val employeeId: String,
    val deviceId: String,
    val refreshToken: String
)

data class SessionTokenResponseDto(
    val token: String,
    val refreshToken: String,
    val employeeId: String,
    val deviceId: String,
    val fullNameEn: String? = null,
    val fullNameAr: String? = null,
    val expiresAt: String,
    val refreshExpiresAt: String? = null
)

data class LogoutResponseDto(
    val ok: Boolean,
    val revoked: Int
)
```

Local employee & auth models:
- `SecureAuthStore.kt:9-21`:
  ```kotlin
  data class StoredAuthSession(
      val employeeId: String,
      val deviceId: String,
      val accessToken: String,
      val accessExpiresAtMs: Long,
      val refreshToken: String
  )

  data class ReauthNoticeState(
      val employeeId: String,
      val deviceId: String,
      val reason: String
  )
  ```
- `EmployeeAndSessionEntities.kt:8-31`:
  ```kotlin
  @Entity(tableName = "employees")
  data class EmployeeEntity(
      @PrimaryKey @ColumnInfo(name = "employee_id") val employeeId: String,
      @ColumnInfo(name = "full_name_en") val fullNameEn: String,
      @ColumnInfo(name = "full_name_ar") val fullNameAr: String,
      @ColumnInfo(name = "employee_number") val employeeNumber: String,
      @ColumnInfo(name = "assigned_device_id") val assignedDeviceId: String,
      @ColumnInfo(name = "account_status") val accountStatus: String,
      @ColumnInfo(name = "session_status") val sessionStatus: String
  )
  ```

### 3.2 Session & Outbox DTOs / Entities

`SyncApiService.kt:42-67`:
```kotlin
data class SessionStartRequestDto(
    val sessionId: String,
    val deviceId: String,
    val startedAtIso: String
)

data class SessionStartResponseDto(
    val sessionId: String,
    val status: String,
    val startedAt: String
)

data class SessionStopRequestDto(
    val sessionId: String,
    val endedAtIso: String,
    val deviceId: String? = null,
    val startedAtIso: String? = null,
    val status: String = "completed"
)

data class SessionStopResponseDto(
    val found: Boolean,
    val sessionId: String,
    val status: String?,
    val endedAt: String? = null
)
```

Local session & outbox entities:
- `EmployeeAndSessionEntities.kt:33-53`: `TrackingSessionEntity(sessionId: String, employeeId: String, deviceId: String, startedAtEpochMs: Long, endedAtEpochMs: Long? = null, status: String = "ACTIVE")`
- `SessionEventOutboxEntity.kt:9-53`: `SessionEventOutboxEntity(eventId: String, sessionId: String, employeeId: String, deviceId: String, eventType: String, occurredAtIso: String, occurredAtEpochMs: Long, sessionStartedAtIso: String, syncStatus: SyncStatus = SyncStatus.PENDING, serverSyncedAt: String? = null, retryCount: Int = 0, lastError: String? = null)`

### 3.3 GPS Location & Sync Batch DTOs (`SyncApiService.kt:69-98`)

```kotlin
data class BatchSyncPayloadDto(
    val batchId: String,
    val records: List<LocationUploadDto>
)

data class LocationUploadDto(
    val recordId: String,
    val sessionId: String,
    val employeeId: String,
    val deviceId: String,
    val latitude: Double,
    val longitude: Double,
    val capturedAtIso: String,
    val capturedAtEpochMs: Long,
    val dateStr: String,
    val hour: Int,
    val minute: Int,
    val second: Int,
    val accuracyMeters: Float,
    val provider: String,
    val batteryPercent: Int?
)

data class BatchSyncAckDto(
    val batchId: String,
    val serverReceivedAt: String,
    val acceptedIds: List<String>,
    val duplicateIds: List<String>,
    val totalPersistedForEmployee: Int
)
```

Local location & queue state entities:
- `LocationRecordEntity.kt:9-84`:
  ```kotlin
  enum class SyncStatus {
      PENDING,
      RETRYABLE_FAILED,
      BLOCKED_AUTH,
      BLOCKED_CONFIGURATION,
      SYNCED,
      PERMANENT_FAILED
  }

  @Entity(tableName = "location_records", ...)
  data class LocationRecordEntity(
      @PrimaryKey @ColumnInfo(name = "record_id") val recordId: String = UUID.randomUUID().toString(),
      @ColumnInfo(name = "session_id") val sessionId: String,
      @ColumnInfo(name = "employee_id") val employeeId: String,
      @ColumnInfo(name = "device_id") val deviceId: String,
      @ColumnInfo(name = "latitude") val latitude: Double,
      @ColumnInfo(name = "longitude") val longitude: Double,
      @ColumnInfo(name = "captured_at_iso") val capturedAtIso: String,
      @ColumnInfo(name = "captured_at_epoch_ms") val capturedAtEpochMs: Long,
      @ColumnInfo(name = "date_str") val dateStr: String,
      @ColumnInfo(name = "hour") val hour: Int,
      @ColumnInfo(name = "minute") val minute: Int,
      @ColumnInfo(name = "second") val second: Int,
      @ColumnInfo(name = "accuracy_meters") val accuracyMeters: Float,
      @ColumnInfo(name = "provider") val provider: String,
      @ColumnInfo(name = "battery_level") val batteryLevel: Int?,
      @ColumnInfo(name = "sync_status") val syncStatus: SyncStatus = SyncStatus.PENDING,
      @ColumnInfo(name = "server_synced_at") val serverSyncedAt: String? = null,
      @ColumnInfo(name = "retry_count") val retryCount: Int = 0,
      @ColumnInfo(name = "last_error") val lastError: String? = null
  )
  ```
  *(Note the DTO/Entity field name difference: Room field is `batteryLevel` / column `battery_level`, mapped to JSON DTO field `batteryPercent` in `SyncWorker.kt:262`.)*
- `SyncQueueStateEntity.kt:7-39`:
  ```kotlin
  @Entity(tableName = "sync_queue_state")
  data class SyncQueueStateEntity(
      @PrimaryKey @ColumnInfo(name = "employee_id") val employeeId: String,
      @ColumnInfo(name = "pause_type") val pauseType: String = PAUSE_NONE, // NONE | AUTH | CONFIGURATION
      @ColumnInfo(name = "http_status") val httpStatus: Int? = null,
      @ColumnInfo(name = "error_code") val errorCode: String? = null,
      @ColumnInfo(name = "reason") val reason: String? = null,
      @ColumnInfo(name = "paused_app_version_code") val pausedAppVersionCode: Int? = null,
      @ColumnInfo(name = "paused_api_base_url") val pausedApiBaseUrl: String? = null,
      @ColumnInfo(name = "updated_at_epoch_ms") val updatedAtEpochMs: Long = 0L
  )
  ```

### 3.4 Error Response Structure (`SyncWorker.kt:52-85`)

No standalone Retrofit error DTO class exists; `SyncWorker.parseApiError` manually parses `response.errorBody()?.string()` as JSON (`JsonParser.parseString`) looking for:
- `code`: `String?` (optional; trimmed and converted `.uppercase()`)
- `error`: `String?` (optional; falls back to raw body up to 200 chars, or `"HTTP $httpCode"`)

```kotlin
private data class ParsedApiError(
    val code: String?,
    val message: String
)
```

Expected machine-readable `code` strings checked by `SyncWorker.kt`:
- `"AUTH_REQUIRED"`
- `"INVALID_RECORD"`
- `"INVALID_BATCH"`
- `"UNKNOWN_ENDPOINT"`
- `"SESSION_INVALID"` (outbox `START`/`STOP` only)

---

## 4. Synchronization Behavior

1. **Offline Storage (`AgriTrackDatabase` v4 + `SecureAuthStore`)**:
   - Sessions (`tracking_sessions`), outbox events (`session_events_outbox`), GPS points (`location_records`), employee metadata (`employees`), and queue pause state (`sync_queue_state`) are persisted locally in Room SQLite (`agritrack_offline.db`).
   - Session start/stop/interruption updates `tracking_sessions`, `employees.session_status`, and inserts a `PENDING` event into `session_events_outbox` atomically inside `@Transaction` methods (`TrackingDao.startSessionTransaction`, `stopSessionTransaction`, `recoverInterruptedSessionsOnBoot`).
   - GPS capture (`GpsTrackingForegroundService.kt:189-216`) runs every `10L * 60L * 1000L` ms while an active session is running, saving `LocationRecordEntity` with `SyncStatus.PENDING` (`OnConflictStrategy.IGNORE`).
   - Access and refresh tokens are stored in Keystore-backed `EncryptedSharedPreferences`.

2. **Ordered 3-Phase Sync & Batch Generation (`SyncWorker.doWork`, lines `87-231`)**:
   - **Queue Pause Gate** (lines `97-123`): Runs before any token check or network call. Returns `Result.failure()` with **0 HTTP requests** if `pause_type` is `CONFIGURATION` (unless `BuildConfig.VERSION_CODE`, `BuildConfig.API_BASE_URL`, or `forceUserRecovery` changed) or `AUTH` (unless `forceUserRecovery` is true and session exists or `httpStatus == 403`).
   - **Proactive Token Refresh** (lines `138-160`): Refreshes access token if `< 60_000L` ms remain before `accessExpiresAtMs`.
   - **Phase 1 — `START` Events** (lines `165-183`): Queries `getUnsyncedSessionEvents(employeeId)` (`WHERE sync_status IN ('PENDING', 'RETRYABLE_FAILED') ORDER BY occurred_at_epoch_ms ASC`), sends all `START` events before GPS records.
   - **Phase 2 — GPS Batches** (lines `186-207`): Loops `getUnsyncedBatch(employeeId, BATCH_SIZE = 100)` (`WHERE sync_status IN ('PENDING', 'RETRYABLE_FAILED') ORDER BY captured_at_epoch_ms ASC LIMIT 100`), wrapping each slice in a `BatchSyncPayloadDto` with a newly generated UUID `batchId`.
   - **Phase 3 — `STOP` / `INTERRUPTED` Events** (lines `210-228`): Re-queries `getUnsyncedSessionEvents(employeeId)` and sends `STOP` / `INTERRUPTED` events only after Phase 2 completes.

3. **Retry Mechanics (`SyncScheduler.kt`)**:
   - Periodic sync (`schedulePeriodicSync`): every `15` minutes with `NetworkType.CONNECTED`, `ExistingPeriodicWorkPolicy.KEEP`, `BackoffPolicy.EXPONENTIAL` (`WorkRequest.MIN_BACKOFF_MILLIS`).
   - Immediate sync (`triggerImmediateSyncOnConnect`): triggered on sign-in (`forceUserRecovery = true`, `REPLACE`), session start, session stop, permission-revocation interruption, and user tap on **Sync Pending Now** (`forceUserRecovery = true`, `REPLACE`).
   - Transient failures (`5xx`, `429`, partial ACK omission, IO/network exceptions, retryable refresh failures) update rows to `RETRYABLE_FAILED` (`retry_count + 1`) and return `Result.retry()`.

4. **Duplicate Submission Handling**:
   - Client assigns immutable UUIDs (`recordId`, `sessionId`, `eventId`) once upon capture/session creation and keeps them unchanged across retries.
   - On `POST api/sync/batch`, `confirmedIds = (body.acceptedIds + body.duplicateIds).distinct()` (line `317`); previously uploaded IDs returned in `duplicateIds` are marked `SYNCED` identically to `acceptedIds`.
   - Outbox `START`/`STOP` assumes server idempotency by `sessionId` (retrying `START` or `STOP` after network drops must return 2xx without duplicating sessions).

5. **Server Confirmation Criteria**:
   - GPS batch: HTTP `2xx` + non-null `BatchSyncAckDto`; only `recordId`s present in `acceptedIds` or `duplicateIds` are transitioned to `SYNCED` with `serverReceivedAt`. Any slice IDs omitted from both lists are marked `RETRYABLE_FAILED` and trigger `Result.retry()` (`SyncWorker.kt:327-336`).
   - Session outbox: HTTP `2xx` transitions event to `SYNCED` with `Instant.now().toString()`.

6. **Blocked & Failed Records Handling (`TrackingDao.kt` & `SyncWorker.kt`)**:
   - **No record is ever silently deleted locally.**
   - `PERMANENT_FAILED`: Single malformed GPS row isolated via binary bisection on `HTTP 400` + `code == "INVALID_RECORD"`, or an outbox event receiving `code == "SESSION_INVALID"`. Excluded from all future sync queries.
   - `BLOCKED_CONFIGURATION`: Triggered by `HTTP 400` (without `INVALID_RECORD`), `HTTP 404`, `INVALID_BATCH`, or `UNKNOWN_ENDPOINT`. Records and outbox events stay preserved and excluded from WorkManager selection until `BuildConfig.VERSION_CODE` or `BuildConfig.API_BASE_URL` changes or user manually triggers **Sync Pending Now** (`unblockConfigurationQueue` resets them to `PENDING`).
   - `BLOCKED_AUTH`:
     - `HTTP 401` / expired refresh / `AUTH_REQUIRED` → pauses queue (`pauseType = "AUTH"`, `httpStatus = 401`), calls `authStore.markReauthRequired(...)` clearing tokens while retaining identity metadata, and resumes cleanly on next successful sign-in (`MainActivity.onSignIn` calls `dao.unblockAuthQueue(body.employeeId)`).
     - `HTTP 403` → pauses queue (`pauseType = "AUTH"`, `httpStatus = 403`) **without clearing** `SecureAuthStore` tokens; excluded from periodic/background retries until manual user recovery or re-sign-in.

---

## 5. Integration Assumptions (Verified Implementation vs. Backend Assumptions)

| Area | Verified Android Implementation | Backend Assumptions (Unverified Without Backend Code) |
|---|---|---|
| **Base URL & Endpoint Paths** | `BuildConfig.API_BASE_URL` always ends with `/`; debug defaults to `http://10.0.2.2:3001/`; release blocks non-HTTPS/localhost URLs (`app/build.gradle.kts:8-28,94-111`). | Backend exposes exact relative routes: `api/auth/session-token`, `api/auth/refresh`, `api/auth/logout`, `api/sessions/start`, `api/sessions/stop`, `api/sync/batch`. |
| **Authentication Format** | Sends raw `passcode` in JSON on login; uses `Authorization: Bearer <token>` header on `logout`, `sessions/start`, `sessions/stop`, `sync/batch`. | Backend accepts `Authorization: Bearer <jwt-or-opaque-token>`, verifies `passcode` securely server-side, and enforces employee/device isolation. |
| **Token Expiration & Refresh** | Refreshes proactively when `< 60_000L` ms remain (`SyncWorker.kt:138`); retries once on `401`; falls back to `+3600_000L` ms if `expiresAt` cannot be parsed by `Instant.parse` (`SecureAuthStore.kt:44-45`). | Backend returns valid ISO-8601 `expiresAt`, accepts `(employeeId, deviceId, refreshToken)` at `api/auth/refresh`, rotates both `token` & `refreshToken`, and returns `401`/`403` when refresh token is expired/revoked. |
| **Required vs Optional Fields** | `SessionTokenResponseDto` requires non-null `token`, `refreshToken`, `employeeId`, `deviceId`, `expiresAt`. `BatchSyncAckDto` requires non-null `batchId`, `serverReceivedAt`, `acceptedIds`, `duplicateIds`, `totalPersistedForEmployee`. | Backend always includes all non-null DTO fields in `2xx` responses (including empty `[]` arrays for `acceptedIds`/`duplicateIds` rather than omitting them or returning `null`, which would throw Gson/Kotlin NPE downstream). |
| **HTTP Status & Error Codes** | `401` vs `403` separated (`403` preserves tokens); `400` + `code == "INVALID_RECORD"` triggers bisection; other `400` or `404` pauses queue as `BLOCKED_CONFIGURATION`; `code == "SESSION_INVALID"` isolates outbox row; `5xx`/`429` triggers `RETRYABLE_FAILED`. | Backend returns JSON `{ "error": "...", "code": "..." }` using exact codes (`INVALID_RECORD`, `INVALID_BATCH`, `AUTH_REQUIRED`, `SESSION_INVALID`, `UNKNOWN_ENDPOINT`) and returns `400 + INVALID_RECORD` consistently when bisecting a sub-slice containing a bad row. |
| **Timestamp & Timezone Formats** | `capturedAtIso`, `startedAtIso`, `endedAtIso`, `occurredAtIso` use UTC `Instant` (`Z` suffix). **However**, `LocationUploadDto.dateStr`, `hour`, `minute`, and `second` are computed in `ZoneId.systemDefault()` (device local timezone) at `GpsTrackingForegroundService.kt:195,207-210`. | Backend accepts UTC ISO-8601 `Z` timestamps and treats `dateStr`/`hour`/`minute`/`second` either as device-local metadata or validates them compatibly without assuming UTC equality with `capturedAtIso`. |
| **Batch Limits & Ordering** | Client sends at most `BATCH_SIZE = 100` records per `POST api/sync/batch`, sorted chronologically, after `START` events and before `STOP`/`INTERRUPTED` events. | Backend accepts batches up to at least 100 records, accepts out-of-order `START`/`STOP` if an earlier phase failed/blocked or on offline sessions, and supports `status: "completed" \| "interrupted"` on `api/sessions/stop`. |
| **Idempotency & 0-GPS Sessions** | Client retries `START`, `STOP`, and `sync/batch` with identical `sessionId` / `recordId` UUIDs; 0-GPS sessions still emit `START` and `STOP`/`INTERRUPTED` outbox events. | Backend handles duplicate `sessionId` start/stop calls idempotently (`2xx`), deduplicates `recordId` into `duplicateIds`, and supports sessions with 0 GPS records. |

---

## 6. Direct Contract Questions

### 1. Which backend endpoints must exist for Android to work?
1. `POST /api/auth/session-token`
2. `POST /api/auth/refresh`
3. `POST /api/auth/logout` *(called best-effort on Sign Out)*
4. `POST /api/sessions/start`
5. `POST /api/sessions/stop`
6. `POST /api/sync/batch`

### 2. Which fields must the backend accept?
- **`POST /api/auth/session-token`**: `employeeId: String`, `deviceId: String`, `passcode: String`
- **`POST /api/auth/refresh`**: `employeeId: String`, `deviceId: String`, `refreshToken: String`
- **`POST /api/auth/logout`**: `Authorization: Bearer <token>` header (empty body)
- **`POST /api/sessions/start`**: `Authorization` header + `sessionId: String`, `deviceId: String`, `startedAtIso: String`
- **`POST /api/sessions/stop`**: `Authorization` header + `sessionId: String`, `endedAtIso: String`, `deviceId: String?`, `startedAtIso: String?`, `status: String` (`"completed"` or `"interrupted"`)
- **`POST /api/sync/batch`**: `Authorization` header + `batchId: String`, `records: Array<{ recordId, sessionId, employeeId, deviceId, latitude, longitude, capturedAtIso, capturedAtEpochMs, dateStr, hour, minute, second, accuracyMeters, provider, batteryPercent }>` (where `batteryPercent` is `Int?`)

### 3. Which responses must the backend return?
- **`POST /api/auth/session-token` & `POST /api/auth/refresh`** (`2xx`):
  `{ token, refreshToken, employeeId, deviceId, expiresAt }` (plus optional `fullNameEn`, `fullNameAr`, `refreshExpiresAt`).
- **`POST /api/auth/logout`** (`2xx`): `{ ok, revoked }` *(optional for client control flow, since client ignores logout HTTP response body)*.
- **`POST /api/sessions/start`** (`2xx`): `{ sessionId, status, startedAt }`.
- **`POST /api/sessions/stop`** (`2xx`): `{ found, sessionId, status, endedAt }` (with `status` and `endedAt` nullable).
- **`POST /api/sync/batch`** (`2xx`): `{ batchId, serverReceivedAt, acceptedIds: string[], duplicateIds: string[], totalPersistedForEmployee: number }` — **must** include every accepted/duplicate `recordId` or the client marks omitted IDs `RETRYABLE_FAILED` and retries.
- **Error Responses** (`4xx`/`5xx`): JSON `{ "error": "<message>", "code": "<ERROR_CODE>" }` where `code` uses `AUTH_REQUIRED`, `INVALID_RECORD`, `INVALID_BATCH`, `UNKNOWN_ENDPOINT`, or `SESSION_INVALID` as applicable, paired with accurate HTTP statuses (`401` invalid/expired auth vs `403` authorization denial, `400` validation/batch, `404` unknown endpoint/missing session, `429`/`5xx` transient errors).

### 4. Are there any unresolved API contract assumptions?
Yes — the following contract items cannot be confirmed from `employee-android/` alone and require verification against the Central Backend implementation:
1. **Local vs UTC Calendar Fields (`dateStr`, `hour`, `minute`, `second`)**: `GpsTrackingForegroundService.kt:195,207-210` computes these in `ZoneId.systemDefault()` while `capturedAtIso` is UTC (`ISO_INSTANT`). If the backend asserts that `dateStr`/`hour`/`minute`/`second` match UTC `capturedAtIso`, non-UTC Android devices will fail validation (`INVALID_RECORD`).
2. **Non-Null Array Guarantees in `BatchSyncAckDto`**: `SyncWorker.kt:317` evaluates `body.acceptedIds + body.duplicateIds` directly; if the backend ever omits `duplicateIds` or returns `null`, Gson deserialization can leave a Kotlin non-null `List<String>` field `null` and throw a `NullPointerException`.
3. **Non-Null `refreshToken` on Refresh/Login**: `SessionTokenResponseDto.refreshToken` is non-null `String`; the backend must always issue/rotate `refreshToken` on both `/api/auth/session-token` and `/api/auth/refresh`.
4. **Error Code Coverage on `400`/`404`**: Because `SyncWorker.kt` only triggers record bisection when `code == "INVALID_RECORD"` and only isolates an outbox row when `code == "SESSION_INVALID"`, any backend `400`/`404` omitting those exact `code` strings will pause the entire employee sync queue as `BLOCKED_CONFIGURATION`.
5. **Out-of-Order Session Reconciliation & `404` on `api/sessions/stop`**: If `stop` arrives before `start` or `SESSION_INVALID` is returned, backend behavior must match the outbox ordering (`START` -> `sync/batch` -> `STOP`/`INTERRUPTED`) and idempotent replay rules assumed by `SyncWorker.kt`.
6. **Backend Compatibility Status**: Central Backend source code was not inspected during this Android-only extraction, so live endpoint compatibility remains **unverified** in this document.
