package com.agritrack.field.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.agritrack.field.BuildConfig
import com.agritrack.field.data.local.AgriTrackDatabase
import com.agritrack.field.data.local.AuthSessionStore
import com.agritrack.field.data.local.SecureAuthStore
import com.agritrack.field.data.local.dao.BlockedEntityRef
import com.agritrack.field.data.local.dao.TrackingDao
import com.agritrack.field.data.local.entity.LocationRecordEntity
import com.agritrack.field.data.local.entity.SessionEventOutboxEntity
import com.agritrack.field.data.local.entity.SyncQueueStateEntity
import com.agritrack.field.data.local.entity.SyncStatus
import com.agritrack.field.data.remote.BatchSyncAckDto
import com.agritrack.field.data.remote.BatchSyncPayloadDto
import com.agritrack.field.data.remote.LocationUploadDto
import com.agritrack.field.data.remote.RefreshTokenRequestDto
import com.agritrack.field.data.remote.SessionStartRequestDto
import com.agritrack.field.data.remote.SessionStartResponseDto
import com.agritrack.field.data.remote.SessionStopRequestDto
import com.agritrack.field.data.remote.SessionStopResponseDto
import com.agritrack.field.data.remote.SyncApiService
import com.agritrack.field.data.remote.SyncCapabilities
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import retrofit2.Response
import java.time.Instant
import java.util.UUID

class SyncWorker internal constructor(
    appContext: Context,
    params: WorkerParameters,
    private val apiServiceOverride: SyncApiService?,
    private val databaseOverride: AgriTrackDatabase?,
    private val authStoreOverride: AuthSessionStore?,
    private val partialAckEnabledOverride: Boolean?,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onRateLimitDelayMs: ((Long) -> Unit)? = null,
    private val cooldownStoreOverride: SyncCooldownStore? = null,
    private val delayedRetrySchedulerOverride: ((employeeId: String, deviceId: String, delayMs: Long) -> Boolean)? = null
) : CoroutineWorker(appContext, params) {

    constructor(appContext: Context, params: WorkerParameters) : this(
        appContext = appContext,
        params = params,
        apiServiceOverride = null,
        databaseOverride = null,
        authStoreOverride = null,
        partialAckEnabledOverride = null,
        clockMs = { System.currentTimeMillis() },
        onRateLimitDelayMs = null,
        cooldownStoreOverride = null,
        delayedRetrySchedulerOverride = null
    )

    private val apiService: SyncApiService by lazy {
        apiServiceOverride ?: SyncApiService.create(BuildConfig.API_BASE_URL)
    }

    private val cooldownStore: SyncCooldownStore by lazy {
        cooldownStoreOverride ?: SharedPreferencesSyncCooldownStore(applicationContext)
    }

    private val payloadGson = Gson()

    private fun resolvePartialAckEnabled(): Boolean =
        partialAckEnabledOverride ?: SyncCapabilities.isPartialAckV1Enabled()

    private data class AuthSessionGuard(
        val employeeId: String,
        val deviceId: String,
        val accessToken: String,
        val refreshToken: String,
        val generation: Long
    )

    private data class RateLimitAction(
        val workerResult: Result,
        val logSuffix: String
    )

    private sealed interface RefreshOutcome {
        data class Success(
            val token: String,
            val refreshToken: String,
            val generation: Long
        ) : RefreshOutcome
        data class RetryableError(val workerResult: Result = Result.retry()) : RefreshOutcome
        data object AuthExpired : RefreshOutcome
        data class StaleSession(val workerResult: Result) : RefreshOutcome
        data class DeniedPreserveTokens(
            val httpStatus: Int,
            val errorCode: String?,
            val reason: String,
            val pauseConfiguration: Boolean = false
        ) : RefreshOutcome
    }

    private sealed interface OutboxStepOutcome {
        data object Synced : OutboxStepOutcome
        data object PermanentFailureIsolated : OutboxStepOutcome
        data object ReconcileBlockedIsolated : OutboxStepOutcome
        data class WorkerAbort(val result: Result) : OutboxStepOutcome
    }

    private sealed interface SliceOutcome {
        data object CompletedOrIsolated : SliceOutcome
        data class WorkerAbort(val result: Result) : SliceOutcome
    }

    private data class ParsedApiError(
        val code: String?,
        val safeDiagnostic: String
    )

    private fun sanitizeErrorCode(raw: String?): String? {
        val candidate = raw?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
        return if (SAFE_ERROR_CODE_REGEX.matches(candidate)) candidate else null
    }

    private fun parseApiError(httpCode: Int, rawBody: String?): ParsedApiError {
        val trimmed = rawBody?.trim().orEmpty()
        var parsedCode: String? = null
        if (trimmed.startsWith("{")) {
            parsedCode = runCatching {
                val obj = JsonParser.parseString(trimmed).asJsonObject
                if (obj.has("code") && !obj.get("code").isJsonNull) {
                    sanitizeErrorCode(obj.get("code").asString)
                } else {
                    null
                }
            }.getOrNull()
        }
        val codeTag = parsedCode?.let { " [$it]" } ?: ""
        val summary = when {
            httpCode == 401 -> "Authentication required"
            httpCode == 403 -> "Authorization denied"
            httpCode == 404 -> "Endpoint not found"
            httpCode == 409 && parsedCode == "SESSION_CONFLICT" -> "Session conflict detected"
            httpCode == 409 -> "Server conflict detected"
            httpCode == 413 || parsedCode == "PAYLOAD_TOO_LARGE" -> "Upload payload too large"
            httpCode == 429 || parsedCode == "RATE_LIMITED" -> "Rate limit reached; retry scheduled"
            httpCode == 400 && parsedCode == "INVALID_RECORD" -> "Invalid record rejected"
            httpCode == 400 && parsedCode == "INVALID_BATCH" -> "Invalid batch request"
            httpCode == 400 && parsedCode == "SESSION_INVALID" -> "Session is invalid"
            httpCode == 400 && parsedCode == "UNSUPPORTED_SYNC_CAPABILITY" -> "Unsupported sync capability"
            httpCode in 500..599 -> "Server temporarily unavailable"
            else -> "Request failed"
        }
        return ParsedApiError(
            code = parsedCode,
            safeDiagnostic = "HTTP $httpCode$codeTag: $summary"
        )
    }

    private fun scheduleDelayedRetryOnce(
        employeeId: String,
        deviceId: String,
        delayMs: Long,
        replaceIfEnqueued: Boolean
    ): Boolean {
        val boundedDelay = delayMs.coerceIn(RetryAfterParser.MIN_DELAY_MS, RetryAfterParser.MAX_DELAY_MS)
        val schedulerOverride = delayedRetrySchedulerOverride
        if (schedulerOverride != null) {
            return runCatching {
                schedulerOverride(employeeId, deviceId, boundedDelay)
            }.getOrDefault(false)
        }
        val isSelfReschedule = tags.contains(SyncScheduler.TAG_RATE_LIMIT_RETRY)
        return runCatching {
            SyncScheduler.scheduleDelayedRetry(
                context = applicationContext,
                employeeId = employeeId,
                deviceId = deviceId,
                delayMs = boundedDelay,
                isSelfReschedule = isSelfReschedule,
                replaceIfEnqueued = replaceIfEnqueued
            )
        }.getOrDefault(false)
    }

    /**
     * Records a durable per-employee cooldown and schedules a deduplicated delayed retry on
     * `agritrack_rate_limit_retry_$employeeId`. When the current worker itself is the rate-limit
     * retry worker, [SyncScheduler.scheduleDelayedRetry] uses `APPEND_OR_REPLACE` so WorkManager
     * does not silently drop the follow-up retry while this worker is `RUNNING`. Returns
     * [Result.success] ONLY when WorkManager confirms a future retry is persisted; otherwise falls
     * back to [Result.retry] so no future retry is ever lost.
     */
    private fun recordRateLimit(
        employeeId: String,
        deviceId: String,
        retryAfterHeader: String?
    ): RateLimitAction {
        val now = clockMs()
        val parsedDelayMs = RetryAfterParser.parseDelayMs(retryAfterHeader, now)
        val effectiveDelayMs = parsedDelayMs ?: RetryAfterParser.DEFAULT_FALLBACK_DELAY_MS
        val isFallback = parsedDelayMs == null

        val cooldownPersisted = SyncCoordinator.recordRateLimitCooldown(
            employeeId = employeeId,
            untilEpochMs = now + effectiveDelayMs,
            cooldownStore = cooldownStore
        )
        onRateLimitDelayMs?.invoke(effectiveDelayMs)
        val scheduled = scheduleDelayedRetryOnce(
            employeeId = employeeId,
            deviceId = deviceId,
            delayMs = effectiveDelayMs,
            replaceIfEnqueued = true
        )
        val delaySeconds = effectiveDelayMs / 1000L
        val suffix = if (isFallback) {
            " (Retry-After fallback: ${delaySeconds}s)"
        } else {
            " (Retry-After: ${delaySeconds}s)"
        }
        return RateLimitAction(
            workerResult = if (scheduled && cooldownPersisted) Result.success() else Result.retry(),
            logSuffix = suffix
        )
    }

    /**
     * Handles HTTP 429 from token refresh strictly for the active session (K-03).
     * Lock ordering invariant: `authStateLock` is acquired only for microsecond local currency
     * checks and cooldown recording; WorkManager scheduling executes strictly outside it.
     */
    private suspend fun recordRefreshRateLimitIfCurrent(
        authStore: AuthSessionStore,
        expectedEmployeeId: String,
        expectedDeviceId: String,
        attemptedRefreshToken: String,
        expectedGeneration: Long,
        retryAfterHeader: String?
    ): RefreshOutcome {
        val now = clockMs()
        val parsedDelayMs = RetryAfterParser.parseDelayMs(retryAfterHeader, now)
        val effectiveDelayMs = parsedDelayMs ?: RetryAfterParser.DEFAULT_FALLBACK_DELAY_MS
        val isFallback = parsedDelayMs == null

        var cooldownPersisted = false
        val staleAfterCheck = withContext(NonCancellable) {
            SyncCoordinator.withAuthStateLock(expectedEmployeeId) {
                val currentAfter = authStore.getSession()
                val currentGen = SyncCoordinator.getSessionGeneration(expectedEmployeeId)
                when {
                    currentAfter == null -> RefreshOutcome.StaleSession(Result.failure())
                    currentAfter.employeeId != expectedEmployeeId ||
                        currentAfter.deviceId.trim() != expectedDeviceId -> RefreshOutcome.StaleSession(Result.failure())
                    currentAfter.refreshToken != attemptedRefreshToken ||
                        currentGen != expectedGeneration -> RefreshOutcome.StaleSession(Result.retry())
                    else -> {
                        cooldownPersisted = SyncCoordinator.recordRateLimitCooldown(
                            employeeId = expectedEmployeeId,
                            untilEpochMs = now + effectiveDelayMs,
                            cooldownStore = cooldownStore
                        )
                        null
                    }
                }
            }
        }
        if (staleAfterCheck != null) {
            return staleAfterCheck
        }

        onRateLimitDelayMs?.invoke(effectiveDelayMs)

        val staleBeforeSchedule = withContext(NonCancellable) {
            SyncCoordinator.withAuthStateLock(expectedEmployeeId) {
                val currentNow = authStore.getSession()
                val currentGen = SyncCoordinator.getSessionGeneration(expectedEmployeeId)
                when {
                    currentNow == null -> RefreshOutcome.StaleSession(Result.failure())
                    currentNow.employeeId != expectedEmployeeId ||
                        currentNow.deviceId.trim() != expectedDeviceId -> RefreshOutcome.StaleSession(Result.failure())
                    currentNow.refreshToken != attemptedRefreshToken ||
                        currentGen != expectedGeneration -> RefreshOutcome.StaleSession(Result.retry())
                    else -> null
                }
            }
        }
        if (staleBeforeSchedule != null) {
            return staleBeforeSchedule
        }

        val scheduled = scheduleDelayedRetryOnce(
            employeeId = expectedEmployeeId,
            deviceId = expectedDeviceId,
            delayMs = effectiveDelayMs,
            replaceIfEnqueued = true
        )
        val delaySeconds = effectiveDelayMs / 1000L
        val suffix = if (isFallback) {
            " (Retry-After fallback: ${delaySeconds}s)"
        } else {
            " (Retry-After: ${delaySeconds}s)"
        }
        Log.w(TAG, "Token refresh HTTP 429$suffix")
        return RefreshOutcome.RetryableError(
            if (scheduled && cooldownPersisted) Result.success() else Result.retry()
        )
    }

    /**
     * Clears stored credentials and pauses the queue ONLY if the currently persisted session still
     * matches the exact session/generation that received the 401/AuthExpired response. Prevents an
     * in-flight stale worker from wiping a newer login or touching a different employee/device.
     */
    private suspend fun handleAuthInvalidationIfCurrent(
        dao: TrackingDao,
        authStore: AuthSessionStore,
        guard: AuthSessionGuard,
        httpStatus: Int,
        errorCode: String,
        reason: String,
        recordIds: List<String> = emptyList(),
        eventIds: List<String> = emptyList(),
        markAllUnsynced: Boolean = false,
        checkAccessTokenMatch: Boolean = false
    ): Result = withContext(NonCancellable) {
        SyncCoordinator.withAuthStateLock(guard.employeeId) {
            val current = authStore.getSession()
            val currentGen = SyncCoordinator.getSessionGeneration(guard.employeeId)
            when {
                current == null -> {
                    // User already logged out or cleared session; do not overwrite reauth notice.
                    Result.failure()
                }
                current.employeeId != guard.employeeId ||
                    current.deviceId.trim() != guard.deviceId -> {
                    // Different employee or device signed in mid-flight; never touch their session.
                    Result.failure()
                }
                current.refreshToken != guard.refreshToken ||
                    currentGen != guard.generation ||
                    (checkAccessTokenMatch && current.accessToken != guard.accessToken) -> {
                    // A newer login or rotated token is already persisted; keep it and retry cleanly.
                    Result.retry()
                }
                else -> {
                    dao.pauseQueueForAuth(
                        employeeId = guard.employeeId,
                        httpStatus = httpStatus,
                        errorCode = errorCode,
                        reason = reason,
                        eventIds = eventIds,
                        recordIds = recordIds,
                        markAllUnsynced = markAllUnsynced
                    )
                    authStore.markReauthRequired(
                        employeeId = guard.employeeId,
                        deviceId = guard.deviceId,
                        reason = reason
                    )
                    SyncCoordinator.bumpSessionGeneration(guard.employeeId)
                    Result.failure()
                }
            }
        }
    }

    /**
     * Applies a token-preserving `PAUSE_AUTH` state (e.g., HTTP 403) ONLY if the persisted session
     * still matches the exact identity, refresh token, and generation that received the denial.
     * Prevents an old worker from pausing a newly signed-in session.
     */
    private suspend fun pauseQueueForAuthIfCurrent(
        dao: TrackingDao,
        authStore: AuthSessionStore,
        guard: AuthSessionGuard,
        httpStatus: Int,
        errorCode: String,
        reason: String,
        recordIds: List<String> = emptyList(),
        eventIds: List<String> = emptyList(),
        markAllUnsynced: Boolean = false
    ): Result = withContext(NonCancellable) {
        SyncCoordinator.withAuthStateLock(guard.employeeId) {
            val current = authStore.getSession()
            val currentGen = SyncCoordinator.getSessionGeneration(guard.employeeId)
            when {
                current == null -> Result.failure()
                current.employeeId != guard.employeeId ||
                    current.deviceId.trim() != guard.deviceId -> Result.failure()
                current.refreshToken != guard.refreshToken ||
                    currentGen != guard.generation -> Result.retry()
                else -> {
                    dao.pauseQueueForAuth(
                        employeeId = guard.employeeId,
                        httpStatus = httpStatus,
                        errorCode = errorCode,
                        reason = reason,
                        eventIds = eventIds,
                        recordIds = recordIds,
                        markAllUnsynced = markAllUnsynced
                    )
                    Result.failure()
                }
            }
        }
    }

    /**
     * Applies a token-preserving `PAUSE_CONFIGURATION` state triggered by a refresh response ONLY
     * if the persisted session still matches the exact identity, refresh token, and generation
     * that initiated the refresh. Prevents a stale refresh response from pausing a newer login.
     */
    private suspend fun pauseQueueForConfigurationIfCurrent(
        dao: TrackingDao,
        authStore: AuthSessionStore,
        guard: AuthSessionGuard,
        httpStatus: Int,
        errorCode: String,
        reason: String,
        recordIds: List<String> = emptyList(),
        eventIds: List<String> = emptyList()
    ): Result = withContext(NonCancellable) {
        SyncCoordinator.withAuthStateLock(guard.employeeId) {
            val current = authStore.getSession()
            val currentGen = SyncCoordinator.getSessionGeneration(guard.employeeId)
            when {
                current == null -> Result.failure()
                current.employeeId != guard.employeeId ||
                    current.deviceId.trim() != guard.deviceId -> Result.failure()
                current.refreshToken != guard.refreshToken ||
                    currentGen != guard.generation -> Result.retry()
                else -> {
                    dao.pauseQueueForConfiguration(
                        employeeId = guard.employeeId,
                        httpStatus = httpStatus,
                        errorCode = errorCode,
                        reason = reason,
                        appVersionCode = BuildConfig.VERSION_CODE,
                        apiBaseUrl = BuildConfig.API_BASE_URL,
                        eventIds = eventIds,
                        recordIds = recordIds
                    )
                    Result.failure()
                }
            }
        }
    }

    /**
     * Verifies under `authStateLock` that an in-flight refresh failure still belongs to the exact
     * active session before incrementing any failure counter or emitting a queue-pause outcome.
     */
    private suspend fun guardRefreshFailureIfCurrent(
        authStore: AuthSessionStore,
        expectedEmployeeId: String,
        expectedDeviceId: String,
        attemptedRefreshToken: String,
        expectedGeneration: Long,
        onCurrent: () -> RefreshOutcome
    ): RefreshOutcome = withContext(NonCancellable) {
        SyncCoordinator.withAuthStateLock(expectedEmployeeId) {
            val currentAfter = authStore.getSession()
            val currentGen = SyncCoordinator.getSessionGeneration(expectedEmployeeId)
            when {
                currentAfter == null -> RefreshOutcome.StaleSession(Result.failure())
                currentAfter.employeeId != expectedEmployeeId ||
                    currentAfter.deviceId.trim() != expectedDeviceId -> RefreshOutcome.StaleSession(Result.failure())
                currentAfter.refreshToken != attemptedRefreshToken ||
                    currentGen != expectedGeneration -> RefreshOutcome.StaleSession(Result.retry())
                else -> onCurrent()
            }
        }
    }

    private fun categoriesForConfigurationError(errorCode: String?): Set<RetryFailureCategory> =
        when (errorCode) {
            "SERVER_RETRY_EXHAUSTED" -> setOf(RetryFailureCategory.SERVER_5XX)
            "PROTOCOL_RETRY_EXHAUSTED",
            "ACK_INCOMPLETE_EXHAUSTED",
            "SESSION_STOP_PROTOCOL_ERROR",
            "SESSION_STOP_ID_MISMATCH",
            "SESSION_START_ID_MISMATCH" -> setOf(RetryFailureCategory.PROTOCOL)
            "UNEXPECTED_HTTP_RETRY_EXHAUSTED" -> setOf(RetryFailureCategory.UNCLASSIFIED_HTTP)
            else -> emptySet()
        }

    private fun clearRetryCountsForBlockedRefs(
        employeeId: String,
        entityType: RetryEntityType,
        refs: List<BlockedEntityRef>,
        categories: Set<RetryFailureCategory>,
        activeDeviceId: String?
    ): Boolean {
        if (refs.isEmpty() || categories.isEmpty()) return true
        val idsByDevice = linkedMapOf<String, MutableList<String>>()
        for (ref in refs) {
            val refDevice = ref.deviceId.trim()
            if (refDevice.isNotEmpty()) {
                idsByDevice.getOrPut(refDevice) { mutableListOf() }.add(ref.entityId)
            }
            if (activeDeviceId != null && activeDeviceId != refDevice) {
                idsByDevice.getOrPut(activeDeviceId) { mutableListOf() }.add(ref.entityId)
            }
        }
        for ((deviceId, entityIds) in idsByDevice) {
            val cleared = cooldownStore.tryClearRetryCountsForEntities(
                employeeId = employeeId,
                entityType = entityType,
                entityIds = entityIds.distinct(),
                categories = categories,
                deviceId = deviceId
            )
            if (!cleared) {
                return false
            }
        }
        return true
    }

    /**
     * Unblocks `BLOCKED_CONFIGURATION` rows and resets retry counters strictly for the affected
     * `(employeeId, deviceId, entityType, entityId)` entries:
     * - Known exhaustion error codes clear ONLY that failure category (preserving unrelated budgets).
     * - Orphaned `BLOCKED_CONFIGURATION` rows with a null/blank `errorCode` clear all 3 categories
     *   strictly for those blocked rows so stale counters cannot immediately re-pause recovery (K-02).
     *
     * SharedPreferences clears commit BEFORE Room unblocks so a failed commit leaves Room rows
     * paused in a consistent state (K-04). Returns `false` when durable clearing failed.
     */
    private suspend fun recoverConfigurationQueueAndResetCategory(
        dao: TrackingDao,
        employeeId: String,
        errorCode: String?,
        activeDeviceId: String? = null
    ): Boolean {
        val blockedRecordRefs = dao.getRecordRefsByStatus(employeeId, SyncStatus.BLOCKED_CONFIGURATION)
        val blockedEventRefs = dao.getSessionEventRefsByStatus(employeeId, SyncStatus.BLOCKED_CONFIGURATION)

        val normalizedCode = errorCode?.trim()?.takeIf { it.isNotEmpty() }
        val categories = if (normalizedCode == null) {
            RetryFailureCategory.entries.toSet()
        } else {
            categoriesForConfigurationError(normalizedCode)
        }

        if (categories.isNotEmpty()) {
            val normalizedActiveDev = activeDeviceId?.trim()?.takeIf { it.isNotEmpty() }
            if (!clearRetryCountsForBlockedRefs(
                    employeeId = employeeId,
                    entityType = RetryEntityType.LOCATION_RECORD,
                    refs = blockedRecordRefs,
                    categories = categories,
                    activeDeviceId = normalizedActiveDev
                )
            ) {
                return false
            }
            if (!clearRetryCountsForBlockedRefs(
                    employeeId = employeeId,
                    entityType = RetryEntityType.SESSION_EVENT,
                    refs = blockedEventRefs,
                    categories = categories,
                    activeDeviceId = normalizedActiveDev
                )
            ) {
                return false
            }
        }

        if (normalizedCode == "REFRESH_RETRY_EXHAUSTED") {
            if (!cooldownStore.tryClearRefreshFailureCount(employeeId)) {
                return false
            }
        }

        dao.unblockConfigurationQueue(employeeId)
        return true
    }

    /**
     * Bounds SharedPreferences retry-counter growth without ever removing counters for live
     * (`PENDING`, `RETRYABLE_FAILED`, `BLOCKED_AUTH`, `BLOCKED_CONFIGURATION`) records/events.
     * Must only be called while holding `employeeSyncLock(employeeId)`.
     */
    private suspend fun pruneObsoleteRetryCountsIfNeeded(
        dao: TrackingDao,
        employeeId: String,
        force: Boolean = false
    ) {
        val trackedCount = cooldownStore.retryKeyCountForEmployee(employeeId)
        if (trackedCount == 0) return
        if (!force && trackedCount < MAX_RETRY_KEYS_BEFORE_PRUNE) return
        val liveRecords = dao.getActiveRetryTrackedRecordIds(employeeId).toSet()
        val liveEvents = dao.getActiveRetryTrackedEventIds(employeeId).toSet()
        cooldownStore.pruneObsoleteRetryCounts(
            employeeId = employeeId,
            liveRecordIds = liveRecords,
            liveEventIds = liveEvents
        )
    }

    /**
     * Increments the isolated durable counter for [category] (alongside Room's aggregate diagnostic
     * `retry_count`) and pauses the queue ONLY when all records in [sliceIds] have reached
     * [maxAttempts] in that specific category. Prior failures in other categories never consume
     * this budget (DEF-1).
     */
    private suspend fun handleBoundedBatchFailure(
        dao: TrackingDao,
        employeeId: String,
        deviceId: String,
        sliceIds: List<String>,
        httpStatus: Int,
        errorCode: String,
        reason: String,
        category: RetryFailureCategory,
        maxAttempts: Int
    ): SliceOutcome {
        dao.markBatchRetryableFailed(employeeId, sliceIds, reason)
        val counts = sliceIds.map { recordId ->
            cooldownStore.incrementRetryCount(
                employeeId = employeeId,
                deviceId = deviceId,
                entityType = RetryEntityType.LOCATION_RECORD,
                entityId = recordId,
                category = category
            )
        }
        val allExhausted = counts.isNotEmpty() && counts.all { it >= maxAttempts }
        return if (allExhausted) {
            dao.pauseQueueForConfiguration(
                employeeId = employeeId,
                httpStatus = httpStatus,
                errorCode = errorCode,
                reason = "$reason (paused after $maxAttempts ${category.storageKey} attempts; records preserved locally).",
                appVersionCode = BuildConfig.VERSION_CODE,
                apiBaseUrl = BuildConfig.API_BASE_URL,
                recordIds = sliceIds
            )
            SliceOutcome.WorkerAbort(Result.failure())
        } else {
            SliceOutcome.WorkerAbort(Result.retry())
        }
    }

    /**
     * Increments the isolated durable counter for [category] (alongside Room's aggregate diagnostic
     * `retry_count`) for a session outbox event and pauses the queue once that category's count
     * reaches [maxAttempts] (DEF-1).
     */
    private suspend fun handleBoundedOutboxFailure(
        dao: TrackingDao,
        employeeId: String,
        deviceId: String,
        eventId: String,
        httpStatus: Int,
        errorCode: String,
        reason: String,
        category: RetryFailureCategory,
        maxAttempts: Int
    ): OutboxStepOutcome {
        dao.markSessionEventRetryableFailed(eventId, reason)
        val categoryCount = cooldownStore.incrementRetryCount(
            employeeId = employeeId,
            deviceId = deviceId,
            entityType = RetryEntityType.SESSION_EVENT,
            entityId = eventId,
            category = category
        )
        return if (categoryCount >= maxAttempts) {
            dao.pauseQueueForConfiguration(
                employeeId = employeeId,
                httpStatus = httpStatus,
                errorCode = errorCode,
                reason = "$reason (paused after $maxAttempts ${category.storageKey} attempts; event preserved locally).",
                appVersionCode = BuildConfig.VERSION_CODE,
                apiBaseUrl = BuildConfig.API_BASE_URL,
                eventIds = listOf(eventId)
            )
            OutboxStepOutcome.WorkerAbort(Result.failure())
        } else {
            OutboxStepOutcome.WorkerAbort(Result.retry())
        }
    }

    private fun hasValidIsoTimestamp(raw: String?): Boolean {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return runCatching { Instant.parse(value) }.isSuccess
    }

    override suspend fun doWork(): Result {
        val employeeId = inputData.getString(KEY_EMPLOYEE_ID)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure()
        val forceUserRecovery = inputData.getBoolean(KEY_FORCE_USER_RECOVERY, false)

        return SyncCoordinator.withEmployeeSyncLock(employeeId) {
            runSynchronizedWork(
                employeeId = employeeId,
                forceUserRecovery = forceUserRecovery
            )
        }
    }

    private suspend fun runSynchronizedWork(
        employeeId: String,
        forceUserRecovery: Boolean
    ): Result {
        val authStore = authStoreOverride ?: SecureAuthStore(applicationContext)
        val dao = (databaseOverride ?: AgriTrackDatabase.getInstance(applicationContext)).trackingDao()

        // Enforce persistent pause gate BEFORE any network call or token refresh so periodic 15-min
        // and automatic connectivity workers never loop on non-transient configuration/auth errors.
        val queueState = dao.getSyncQueueState(employeeId)
        val activeDeviceForRecovery = if (forceUserRecovery || queueState?.pauseType == SyncQueueStateEntity.PAUSE_CONFIGURATION) {
            SyncCoordinator.withAuthStateLock(employeeId) {
                authStore.getSession()?.takeIf { it.employeeId == employeeId }?.deviceId?.trim()
            }
        } else {
            null
        }
        if (queueState != null) {
            when (queueState.pauseType) {
                SyncQueueStateEntity.PAUSE_CONFIGURATION -> {
                    val configChanged =
                        queueState.pausedAppVersionCode != BuildConfig.VERSION_CODE ||
                            queueState.pausedApiBaseUrl != BuildConfig.API_BASE_URL
                    if (configChanged || forceUserRecovery) {
                        val recovered = recoverConfigurationQueueAndResetCategory(
                            dao = dao,
                            employeeId = employeeId,
                            errorCode = queueState.errorCode,
                            activeDeviceId = activeDeviceForRecovery
                        )
                        if (!recovered) {
                            return Result.retry()
                        }
                    } else {
                        return Result.failure()
                    }
                }
                SyncQueueStateEntity.PAUSE_AUTH -> {
                    if (forceUserRecovery) {
                        val outcome = SyncCoordinator.withAuthStateLock(employeeId) {
                            val hasSession = authStore.getSession()?.employeeId == employeeId
                            if (hasSession || queueState.httpStatus == 403) {
                                if (!cooldownStore.tryClearRefreshFailureCount(employeeId)) {
                                    null
                                } else {
                                    dao.unblockAuthQueue(employeeId)
                                    true
                                }
                            } else {
                                false
                            }
                        }
                        when (outcome) {
                            true -> Unit
                            null -> return Result.retry()
                            false -> return Result.failure()
                        }
                    } else {
                        return Result.failure()
                    }
                }
                else -> {
                    if (forceUserRecovery) {
                        val recovered = recoverConfigurationQueueAndResetCategory(
                            dao = dao,
                            employeeId = employeeId,
                            errorCode = null,
                            activeDeviceId = activeDeviceForRecovery
                        )
                        if (!recovered) {
                            return Result.retry()
                        }
                    }
                }
            }
        } else if (forceUserRecovery) {
            // Defensively recover any orphaned BLOCKED_CONFIGURATION rows left without a pause row.
            val recovered = recoverConfigurationQueueAndResetCategory(
                dao = dao,
                employeeId = employeeId,
                errorCode = null,
                activeDeviceId = activeDeviceForRecovery
            )
            if (!recovered) {
                return Result.retry()
            }
        }

        // Respect durable HTTP 429 Retry-After cooldown (survives process death) before any network call.
        val remainingCooldownMs = SyncCoordinator.remainingRateLimitDelayMs(
            employeeId = employeeId,
            nowEpochMs = clockMs(),
            cooldownStore = cooldownStore
        )
        if (remainingCooldownMs > 0L) {
            val fallbackDeviceId = authStore.getSession()?.deviceId?.trim().orEmpty()
                .ifEmpty { inputData.getString(KEY_DEVICE_ID)?.trim().orEmpty() }
            val scheduled = if (fallbackDeviceId.isNotEmpty()) {
                scheduleDelayedRetryOnce(
                    employeeId = employeeId,
                    deviceId = fallbackDeviceId,
                    delayMs = remainingCooldownMs,
                    replaceIfEnqueued = false
                )
            } else {
                false
            }
            return if (scheduled) Result.success() else Result.retry()
        }

        // Recheck auth state AND pause under authStateLock atomically so a concurrent sign-in can
        // never have PAUSE_AUTH applied over a freshly authenticated session (F-04).
        val initialGuard = SyncCoordinator.withAuthStateLock(employeeId) {
            val storedNow = authStore.getSession()
            val genNow = SyncCoordinator.getSessionGeneration(employeeId)
            val devNow = storedNow?.deviceId?.trim().orEmpty()
            if (storedNow == null || storedNow.employeeId != employeeId || devNow.isEmpty()) {
                dao.pauseQueueForAuth(
                    employeeId = employeeId,
                    httpStatus = 401,
                    errorCode = "AUTH_REQUIRED",
                    reason = "Sign in required to resume uploading queued records.",
                    markAllUnsynced = true
                )
                null
            } else {
                AuthSessionGuard(
                    employeeId = employeeId,
                    deviceId = devNow,
                    accessToken = storedNow.accessToken,
                    refreshToken = storedNow.refreshToken,
                    generation = genNow
                )
            }
        } ?: return Result.failure()

        var authGuard = initialGuard
        val initialExpiresAtMs = SyncCoordinator.withAuthStateLock(employeeId) {
            authStore.getSession()?.accessExpiresAtMs ?: 0L
        }
        val needsRefresh = initialExpiresAtMs - clockMs() < REFRESH_LEAD_TIME_MS
        if (needsRefresh) {
            when (
                val refreshed = refreshAccessToken(
                    authStore = authStore,
                    expectedEmployeeId = employeeId,
                    expectedDeviceId = authGuard.deviceId,
                    rejectedAccessToken = null,
                    capturedGeneration = authGuard.generation
                )
            ) {
                is RefreshOutcome.Success -> {
                    authGuard = authGuard.copy(
                        accessToken = refreshed.token,
                        refreshToken = refreshed.refreshToken,
                        generation = refreshed.generation
                    )
                }
                is RefreshOutcome.RetryableError -> return refreshed.workerResult
                is RefreshOutcome.StaleSession -> return refreshed.workerResult
                is RefreshOutcome.DeniedPreserveTokens -> {
                    if (refreshed.pauseConfiguration) {
                        return pauseQueueForConfigurationIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = authGuard,
                            httpStatus = refreshed.httpStatus,
                            errorCode = refreshed.errorCode ?: "HTTP_${refreshed.httpStatus}",
                            reason = refreshed.reason
                        )
                    } else {
                        return pauseQueueForAuthIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = authGuard,
                            httpStatus = refreshed.httpStatus,
                            errorCode = refreshed.errorCode ?: "FORBIDDEN",
                            reason = refreshed.reason,
                            markAllUnsynced = true
                        )
                    }
                }
                RefreshOutcome.AuthExpired -> {
                    val reason = "Offline session token expired. Sign in again to upload queued records."
                    return handleAuthInvalidationIfCurrent(
                        dao = dao,
                        authStore = authStore,
                        guard = authGuard,
                        httpStatus = 401,
                        errorCode = "AUTH_REQUIRED",
                        reason = reason,
                        markAllUnsynced = true
                    )
                }
            }
        }

        val canonicalDeviceId = authGuard.deviceId

        var hasPermanentFailure = false

        // Phase 1: Sync START session events first so backend sessions receive true initial timestamps
        val outboxEvents = dao.getUnsyncedSessionEvents(employeeId)
        val startEvents = outboxEvents.filter { it.eventType == "START" }
        for (event in startEvents) {
            when (
                val outcome = syncSessionOutboxEvent(
                    dao = dao,
                    authStore = authStore,
                    employeeId = employeeId,
                    deviceId = canonicalDeviceId,
                    event = event,
                    getAuthGuard = { authGuard },
                    onAuthUpdated = { authGuard = it }
                )
            ) {
                OutboxStepOutcome.Synced -> Unit
                OutboxStepOutcome.PermanentFailureIsolated -> hasPermanentFailure = true
                OutboxStepOutcome.ReconcileBlockedIsolated -> hasPermanentFailure = true
                is OutboxStepOutcome.WorkerAbort -> return outcome.result
            }
        }

        // Phase 2: Upload pending/retryable GPS location batches in chronological order
        while (true) {
            val batch = dao.getUnsyncedBatch(employeeId = employeeId, batchSize = BATCH_SIZE)
            if (batch.isEmpty()) {
                break
            }

            when (
                val sliceResult = uploadLocationSlice(
                    dao = dao,
                    authStore = authStore,
                    employeeId = employeeId,
                    deviceId = canonicalDeviceId,
                    slice = batch,
                    getAuthGuard = { authGuard },
                    onAuthUpdated = { authGuard = it },
                    onLegacyPermanentFailure = { hasPermanentFailure = true }
                )
            ) {
                SliceOutcome.CompletedOrIsolated -> Unit
                is SliceOutcome.WorkerAbort -> return sliceResult.result
            }
        }

        // Phase 3: Sync STOP and INTERRUPTED outbox events after all GPS batches are uploaded
        val closeEvents = dao.getUnsyncedSessionEvents(employeeId)
            .filter { it.eventType == "STOP" || it.eventType == "INTERRUPTED" }
        for (event in closeEvents) {
            when (
                val outcome = syncSessionOutboxEvent(
                    dao = dao,
                    authStore = authStore,
                    employeeId = employeeId,
                    deviceId = canonicalDeviceId,
                    event = event,
                    getAuthGuard = { authGuard },
                    onAuthUpdated = { authGuard = it }
                )
            ) {
                OutboxStepOutcome.Synced -> Unit
                OutboxStepOutcome.PermanentFailureIsolated -> hasPermanentFailure = true
                OutboxStepOutcome.ReconcileBlockedIsolated -> hasPermanentFailure = true
                is OutboxStepOutcome.WorkerAbort -> return outcome.result
            }
        }

        pruneObsoleteRetryCountsIfNeeded(
            dao = dao,
            employeeId = employeeId,
            force = !hasPermanentFailure
        )
        return if (hasPermanentFailure) Result.failure() else Result.success()
    }

    private suspend fun splitOversizedSlice(
        dao: TrackingDao,
        authStore: AuthSessionStore,
        employeeId: String,
        deviceId: String,
        slice: List<LocationRecordEntity>,
        getAuthGuard: () -> AuthSessionGuard,
        onAuthUpdated: (AuthSessionGuard) -> Unit,
        onLegacyPermanentFailure: () -> Unit,
        forceLegacyFallback: Boolean,
        bisectDepth: Int,
        reasonLabel: String
    ): SliceOutcome {
        val sliceIds = slice.map { it.recordId }
        if (slice.size <= 1 || bisectDepth >= MAX_BISECT_DEPTH) {
            dao.pauseQueueForConfiguration(
                employeeId = employeeId,
                httpStatus = 413,
                errorCode = "PAYLOAD_TOO_LARGE",
                reason = reasonLabel,
                appVersionCode = BuildConfig.VERSION_CODE,
                apiBaseUrl = BuildConfig.API_BASE_URL,
                recordIds = sliceIds
            )
            return SliceOutcome.WorkerAbort(Result.failure())
        }

        val mid = slice.size / 2
        val left = uploadLocationSlice(
            dao = dao,
            authStore = authStore,
            employeeId = employeeId,
            deviceId = deviceId,
            slice = slice.subList(0, mid),
            getAuthGuard = getAuthGuard,
            onAuthUpdated = onAuthUpdated,
            onLegacyPermanentFailure = onLegacyPermanentFailure,
            forceLegacyFallback = forceLegacyFallback,
            bisectDepth = bisectDepth + 1
        )
        if (left is SliceOutcome.WorkerAbort) return left
        return uploadLocationSlice(
            dao = dao,
            authStore = authStore,
            employeeId = employeeId,
            deviceId = deviceId,
            slice = slice.subList(mid, slice.size),
            getAuthGuard = getAuthGuard,
            onAuthUpdated = onAuthUpdated,
            onLegacyPermanentFailure = onLegacyPermanentFailure,
            forceLegacyFallback = forceLegacyFallback,
            bisectDepth = bisectDepth + 1
        )
    }

    private suspend fun uploadLocationSlice(
        dao: TrackingDao,
        authStore: AuthSessionStore,
        employeeId: String,
        deviceId: String,
        slice: List<LocationRecordEntity>,
        getAuthGuard: () -> AuthSessionGuard,
        onAuthUpdated: (AuthSessionGuard) -> Unit,
        onLegacyPermanentFailure: () -> Unit,
        forceLegacyFallback: Boolean = false,
        fixedBatchId: String? = null,
        bisectDepth: Int = 0
    ): SliceOutcome {
        val sliceIds = slice.map { it.recordId }
        val partialAckEnabled = resolvePartialAckEnabled() && !forceLegacyFallback
        val capabilityHeader = SyncCapabilities.batchCapabilityHeader(partialAckEnabled)

        val payload = BatchSyncPayloadDto(
            batchId = fixedBatchId ?: UUID.randomUUID().toString(),
            records = slice.map { rec ->
                LocationUploadDto(
                    recordId = rec.recordId,
                    sessionId = rec.sessionId,
                    employeeId = rec.employeeId,
                    deviceId = rec.deviceId,
                    latitude = rec.latitude,
                    longitude = rec.longitude,
                    capturedAtIso = rec.capturedAtIso,
                    capturedAtEpochMs = rec.capturedAtEpochMs,
                    dateStr = rec.dateStr,
                    hour = rec.hour,
                    minute = rec.minute,
                    second = rec.second,
                    accuracyMeters = rec.accuracyMeters,
                    provider = rec.provider,
                    batteryPercent = rec.batteryLevel
                )
            }
        )

        // Pre-flight serialized JSON size guard keeping requests comfortably under backend's 2 MB cap.
        // Fail explicitly if serialization throws instead of silently treating payload size as zero.
        val payloadByteSize = try {
            payloadGson.toJson(payload).toByteArray(Charsets.UTF_8).size
        } catch (ex: Exception) {
            val reason = "Failed to serialize batch payload (${ex::class.java.simpleName}); records preserved locally."
            Log.e(TAG, reason, ex)
            dao.pauseQueueForConfiguration(
                employeeId = employeeId,
                httpStatus = 0,
                errorCode = "SERIALIZATION_ERROR",
                reason = reason,
                appVersionCode = BuildConfig.VERSION_CODE,
                apiBaseUrl = BuildConfig.API_BASE_URL,
                recordIds = sliceIds
            )
            return SliceOutcome.WorkerAbort(Result.failure())
        }
        if (payloadByteSize > MAX_BATCH_PAYLOAD_BYTES) {
            return splitOversizedSlice(
                dao = dao,
                authStore = authStore,
                employeeId = employeeId,
                deviceId = deviceId,
                slice = slice,
                getAuthGuard = getAuthGuard,
                onAuthUpdated = onAuthUpdated,
                onLegacyPermanentFailure = onLegacyPermanentFailure,
                forceLegacyFallback = forceLegacyFallback,
                bisectDepth = bisectDepth,
                reasonLabel = "HTTP 413 [PAYLOAD_TOO_LARGE]: Single GPS record exceeds maximum upload payload limit."
            )
        }

        return try {
            var response: Response<BatchSyncAckDto> = apiService.uploadBatch(
                bearerToken = "Bearer ${getAuthGuard().accessToken}",
                payload = payload,
                syncCapabilities = capabilityHeader
            )
            if (response.code() == 401) {
                val guardBeforeRefresh = getAuthGuard()
                when (
                    val refreshed = refreshAccessToken(
                        authStore = authStore,
                        expectedEmployeeId = employeeId,
                        expectedDeviceId = deviceId,
                        rejectedAccessToken = guardBeforeRefresh.accessToken,
                        capturedGeneration = guardBeforeRefresh.generation
                    )
                ) {
                    is RefreshOutcome.Success -> {
                        val updatedGuard = guardBeforeRefresh.copy(
                            accessToken = refreshed.token,
                            refreshToken = refreshed.refreshToken,
                            generation = refreshed.generation
                        )
                        onAuthUpdated(updatedGuard)
                        response = apiService.uploadBatch(
                            bearerToken = "Bearer ${refreshed.token}",
                            payload = payload,
                            syncCapabilities = capabilityHeader
                        )
                    }
                    is RefreshOutcome.RetryableError -> {
                        dao.markBatchTransientRetryable(employeeId, sliceIds, "Token refresh temporarily unavailable")
                        return SliceOutcome.WorkerAbort(refreshed.workerResult)
                    }
                    is RefreshOutcome.StaleSession -> {
                        return SliceOutcome.WorkerAbort(refreshed.workerResult)
                    }
                    is RefreshOutcome.DeniedPreserveTokens -> {
                        if (refreshed.pauseConfiguration) {
                            val result = pauseQueueForConfigurationIfCurrent(
                                dao = dao,
                                authStore = authStore,
                                guard = guardBeforeRefresh,
                                httpStatus = refreshed.httpStatus,
                                errorCode = refreshed.errorCode ?: "HTTP_${refreshed.httpStatus}",
                                reason = refreshed.reason,
                                recordIds = sliceIds
                            )
                            return SliceOutcome.WorkerAbort(result)
                        } else {
                            val result = pauseQueueForAuthIfCurrent(
                                dao = dao,
                                authStore = authStore,
                                guard = guardBeforeRefresh,
                                httpStatus = refreshed.httpStatus,
                                errorCode = refreshed.errorCode ?: "FORBIDDEN",
                                reason = refreshed.reason,
                                recordIds = sliceIds
                            )
                            return SliceOutcome.WorkerAbort(result)
                        }
                    }
                    RefreshOutcome.AuthExpired -> {
                        val reason = "Offline session token expired (401). Sign in again to upload queued records."
                        val result = handleAuthInvalidationIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = guardBeforeRefresh,
                            httpStatus = 401,
                            errorCode = "AUTH_REQUIRED",
                            reason = reason,
                            recordIds = sliceIds
                        )
                        return SliceOutcome.WorkerAbort(result)
                    }
                }
            }

            val body = response.body()
            if (response.isSuccessful) {
                if (body == null) {
                    val err = "Protocol Error: Empty HTTP ${response.code()} batch ACK body"
                    Log.e(TAG, err)
                    return handleBoundedBatchFailure(
                        dao = dao,
                        employeeId = employeeId,
                        deviceId = deviceId,
                        sliceIds = sliceIds,
                        httpStatus = response.code(),
                        errorCode = "PROTOCOL_RETRY_EXHAUSTED",
                        reason = err,
                        category = RetryFailureCategory.PROTOCOL,
                        maxAttempts = MAX_PROTOCOL_RETRIES
                    )
                }

                when (
                    val validation = BatchAckValidator.validate(
                        expectedBatchId = payload.batchId,
                        sentBatchIds = sliceIds,
                        ack = body,
                        partialAckEnabled = partialAckEnabled
                    )
                ) {
                    is BatchAckValidationResult.InvalidProtocol -> {
                        Log.e(TAG, validation.reason)
                        return handleBoundedBatchFailure(
                            dao = dao,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            sliceIds = sliceIds,
                            httpStatus = response.code(),
                            errorCode = "PROTOCOL_RETRY_EXHAUSTED",
                            reason = validation.reason,
                            category = RetryFailureCategory.PROTOCOL,
                            maxAttempts = MAX_PROTOCOL_RETRIES
                        )
                    }
                    is BatchAckValidationResult.Valid -> {
                        val omittedMsg = if (validation.omittedIds.isNotEmpty()) {
                            "Incomplete ACK: ${validation.omittedIds.size}/${slice.size} records omitted by server"
                        } else {
                            null
                        }

                        dao.applyPartialSyncAck(
                            employeeId = employeeId,
                            sentBatchIds = sliceIds,
                            confirmedIds = validation.confirmedIds,
                            serverReceivedAt = validation.serverReceivedAt,
                            rejectedRecords = validation.rejectedRecords,
                            omittedIds = validation.omittedIds,
                            omittedErrorMessage = omittedMsg
                        )

                        // Clean obsolete retry counters immediately for SYNCED and permanently rejected records.
                        val terminalIds = validation.confirmedIds + validation.rejectedRecords.map { it.recordId }
                        if (terminalIds.isNotEmpty()) {
                            cooldownStore.clearRetryCountsForEntities(
                                employeeId = employeeId,
                                entityType = RetryEntityType.LOCATION_RECORD,
                                entityIds = terminalIds
                            )
                        }

                        if (validation.omittedIds.isNotEmpty()) {
                            Log.e(
                                TAG,
                                "$omittedMsg (omittedIds=${validation.omittedIds.joinToString(",")})"
                            )
                            val omittedCounts = validation.omittedIds.map { omittedId ->
                                cooldownStore.incrementRetryCount(
                                    employeeId = employeeId,
                                    deviceId = deviceId,
                                    entityType = RetryEntityType.LOCATION_RECORD,
                                    entityId = omittedId,
                                    category = RetryFailureCategory.PROTOCOL
                                )
                            }
                            val allOmittedExhausted = omittedCounts.isNotEmpty() &&
                                omittedCounts.all { it >= MAX_PROTOCOL_RETRIES }
                            if (allOmittedExhausted) {
                                dao.pauseQueueForConfiguration(
                                    employeeId = employeeId,
                                    httpStatus = response.code(),
                                    errorCode = "ACK_INCOMPLETE_EXHAUSTED",
                                    reason = "$omittedMsg (paused after $MAX_PROTOCOL_RETRIES protocol attempts; omitted records preserved locally).",
                                    appVersionCode = BuildConfig.VERSION_CODE,
                                    apiBaseUrl = BuildConfig.API_BASE_URL,
                                    recordIds = validation.omittedIds
                                )
                                return SliceOutcome.WorkerAbort(Result.failure())
                            }
                            return SliceOutcome.WorkerAbort(Result.retry())
                        }
                        SliceOutcome.CompletedOrIsolated
                    }
                }
            } else {
                val code = response.code()
                val rawErrBody = runCatching { response.errorBody()?.string() }.getOrNull()
                val parsedErr = parseApiError(code, rawErrBody)
                val errLabel = parsedErr.safeDiagnostic

                when {
                    code == 413 || parsedErr.code == "PAYLOAD_TOO_LARGE" -> {
                        // Deterministically split oversized multi-record batches; never confuse 413 with 400 INVALID_RECORD.
                        splitOversizedSlice(
                            dao = dao,
                            authStore = authStore,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            slice = slice,
                            getAuthGuard = getAuthGuard,
                            onAuthUpdated = onAuthUpdated,
                            onLegacyPermanentFailure = onLegacyPermanentFailure,
                            forceLegacyFallback = forceLegacyFallback,
                            bisectDepth = bisectDepth,
                            reasonLabel = "HTTP 413 [PAYLOAD_TOO_LARGE]: Single GPS record exceeds backend body size limit; preserved locally."
                        )
                    }
                    code == 409 -> {
                        // Preserve all records without infinite automatic retries on session/server conflicts.
                        val resolvedCode = parsedErr.code ?: "HTTP_409_CONFLICT"
                        dao.pauseQueueForConfiguration(
                            employeeId = employeeId,
                            httpStatus = 409,
                            errorCode = resolvedCode,
                            reason = errLabel,
                            appVersionCode = BuildConfig.VERSION_CODE,
                            apiBaseUrl = BuildConfig.API_BASE_URL,
                            recordIds = sliceIds
                        )
                        SliceOutcome.WorkerAbort(Result.failure())
                    }
                    code == 429 || parsedErr.code == "RATE_LIMITED" -> {
                        val rateLimit = recordRateLimit(
                            employeeId = employeeId,
                            deviceId = deviceId,
                            retryAfterHeader = response.headers()["Retry-After"]
                        )
                        dao.markBatchTransientRetryable(employeeId, sliceIds, "$errLabel${rateLimit.logSuffix}")
                        SliceOutcome.WorkerAbort(rateLimit.workerResult)
                    }
                    code == 403 -> {
                        // Authorization denial (403): preserve tokens, pause queue ONLY if session is still current.
                        val result = pauseQueueForAuthIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = getAuthGuard(),
                            httpStatus = 403,
                            errorCode = parsedErr.code ?: "AUTH_REQUIRED",
                            reason = errLabel,
                            recordIds = sliceIds
                        )
                        SliceOutcome.WorkerAbort(result)
                    }
                    parsedErr.code == "AUTH_REQUIRED" || code == 401 -> {
                        val reason = "$errLabel. Sign in again to resume sync."
                        val result = handleAuthInvalidationIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = getAuthGuard(),
                            httpStatus = code,
                            errorCode = parsedErr.code ?: "AUTH_REQUIRED",
                            reason = reason,
                            recordIds = sliceIds,
                            checkAccessTokenMatch = true
                        )
                        SliceOutcome.WorkerAbort(result)
                    }
                    capabilityHeader != null &&
                        !forceLegacyFallback &&
                        code == 400 &&
                        parsedErr.code == "UNSUPPORTED_SYNC_CAPABILITY" -> {
                        // Server rejected capability header before batch ingestion; retry once in Legacy Mode
                        // preserving the exact same batchId and record IDs without writing SYNCED or PERMANENT_FAILED.
                        Log.w(
                            TAG,
                            "Server rejected capability '$capabilityHeader' with UNSUPPORTED_SYNC_CAPABILITY; " +
                                "falling back once to Legacy Mode for batchId=${payload.batchId}"
                        )
                        uploadLocationSlice(
                            dao = dao,
                            authStore = authStore,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            slice = slice,
                            getAuthGuard = getAuthGuard,
                            onAuthUpdated = onAuthUpdated,
                            onLegacyPermanentFailure = onLegacyPermanentFailure,
                            forceLegacyFallback = true,
                            fixedBatchId = payload.batchId,
                            bisectDepth = bisectDepth
                        )
                    }
                    code == 400 && parsedErr.code == "INVALID_RECORD" -> {
                        // Legacy Mode & defensive fallback: bisect ONLY when backend explicitly reports INVALID_RECORD.
                        if (slice.size == 1 || bisectDepth >= MAX_BISECT_DEPTH) {
                            if (slice.size == 1) {
                                dao.markRecordPermanentRejected(
                                    employeeId = employeeId,
                                    recordId = sliceIds.first(),
                                    rejectionCode = "INVALID_RECORD",
                                    rejectionReason = "Record rejected by server",
                                    rejectedAt = Instant.ofEpochMilli(clockMs()).toString(),
                                    errorSummary = errLabel
                                )
                                cooldownStore.clearRetryCountsForEntities(
                                    employeeId = employeeId,
                                    entityType = RetryEntityType.LOCATION_RECORD,
                                    entityIds = listOf(sliceIds.first())
                                )
                                onLegacyPermanentFailure()
                                SliceOutcome.CompletedOrIsolated
                            } else {
                                dao.pauseQueueForConfiguration(
                                    employeeId = employeeId,
                                    httpStatus = code,
                                    errorCode = "INVALID_RECORD",
                                    reason = errLabel,
                                    appVersionCode = BuildConfig.VERSION_CODE,
                                    apiBaseUrl = BuildConfig.API_BASE_URL,
                                    recordIds = sliceIds
                                )
                                SliceOutcome.WorkerAbort(Result.failure())
                            }
                        } else {
                            val mid = slice.size / 2
                            val left = uploadLocationSlice(
                                dao = dao,
                                authStore = authStore,
                                employeeId = employeeId,
                                deviceId = deviceId,
                                slice = slice.subList(0, mid),
                                getAuthGuard = getAuthGuard,
                                onAuthUpdated = onAuthUpdated,
                                onLegacyPermanentFailure = onLegacyPermanentFailure,
                                forceLegacyFallback = forceLegacyFallback,
                                bisectDepth = bisectDepth + 1
                            )
                            if (left is SliceOutcome.WorkerAbort) return left
                            uploadLocationSlice(
                                dao = dao,
                                authStore = authStore,
                                employeeId = employeeId,
                                deviceId = deviceId,
                                slice = slice.subList(mid, slice.size),
                                getAuthGuard = getAuthGuard,
                                onAuthUpdated = onAuthUpdated,
                                onLegacyPermanentFailure = onLegacyPermanentFailure,
                                forceLegacyFallback = forceLegacyFallback,
                                bisectDepth = bisectDepth + 1
                            )
                        }
                    }
                    code == 400 || code == 404 || parsedErr.code == "UNKNOWN_ENDPOINT" || parsedErr.code == "INVALID_BATCH" -> {
                        // Batch contract or endpoint mismatch: preserve all records as BLOCKED_CONFIGURATION
                        // and pause periodic/immediate retries until app/endpoint configuration recovers.
                        val resolvedCode = parsedErr.code ?: if (code == 404) "UNKNOWN_ENDPOINT" else "INVALID_BATCH"
                        dao.pauseQueueForConfiguration(
                            employeeId = employeeId,
                            httpStatus = code,
                            errorCode = resolvedCode,
                            reason = errLabel,
                            appVersionCode = BuildConfig.VERSION_CODE,
                            apiBaseUrl = BuildConfig.API_BASE_URL,
                            recordIds = sliceIds
                        )
                        SliceOutcome.WorkerAbort(Result.failure())
                    }
                    code in 500..599 -> {
                        handleBoundedBatchFailure(
                            dao = dao,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            sliceIds = sliceIds,
                            httpStatus = code,
                            errorCode = "SERVER_RETRY_EXHAUSTED",
                            reason = errLabel,
                            category = RetryFailureCategory.SERVER_5XX,
                            maxAttempts = MAX_TRANSIENT_5XX_RETRIES
                        )
                    }
                    else -> {
                        // Unclassified HTTP statuses use their own independent bounded counter (DEF-1).
                        handleBoundedBatchFailure(
                            dao = dao,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            sliceIds = sliceIds,
                            httpStatus = code,
                            errorCode = "UNEXPECTED_HTTP_RETRY_EXHAUSTED",
                            reason = errLabel,
                            category = RetryFailureCategory.UNCLASSIFIED_HTTP,
                            maxAttempts = MAX_UNCLASSIFIED_HTTP_RETRIES
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Log.e(TAG, "Batch upload or Room persistence failed: ${ex::class.java.simpleName}", ex)
            runCatching {
                dao.markBatchTransientRetryable(
                    employeeId = employeeId,
                    failedIds = sliceIds,
                    errorMessage = "Sync error (${ex::class.java.simpleName})"
                )
            }
            SliceOutcome.WorkerAbort(Result.retry())
        }
    }

    private data class OutboxDispatchResult(
        val isSuccessful: Boolean,
        val httpCode: Int,
        val errorBody: String?,
        val retryAfterHeader: String?,
        val startBody: SessionStartResponseDto? = null,
        val stopBody: SessionStopResponseDto? = null
    )

    private suspend fun syncSessionOutboxEvent(
        dao: TrackingDao,
        authStore: AuthSessionStore,
        employeeId: String,
        deviceId: String,
        event: SessionEventOutboxEntity,
        getAuthGuard: () -> AuthSessionGuard,
        onAuthUpdated: (AuthSessionGuard) -> Unit
    ): OutboxStepOutcome {
        return try {
            suspend fun dispatch(): OutboxDispatchResult {
                val bearer = getAuthGuard().accessToken
                return if (event.eventType == "START") {
                    val res = apiService.startSession(
                        "Bearer $bearer",
                        SessionStartRequestDto(
                            sessionId = event.sessionId,
                            deviceId = event.deviceId,
                            startedAtIso = event.occurredAtIso
                        )
                    )
                    val err = if (res.isSuccessful) null else runCatching { res.errorBody()?.string() }.getOrNull()
                    OutboxDispatchResult(
                        isSuccessful = res.isSuccessful,
                        httpCode = res.code(),
                        errorBody = err,
                        retryAfterHeader = res.headers()["Retry-After"],
                        startBody = if (res.isSuccessful) res.body() else null
                    )
                } else {
                    val status = if (event.eventType == "INTERRUPTED") "interrupted" else "completed"
                    val res = apiService.stopSession(
                        "Bearer $bearer",
                        SessionStopRequestDto(
                            sessionId = event.sessionId,
                            endAtIso = event.occurredAtIso,
                            deviceId = event.deviceId,
                            startedAtIso = event.sessionStartedAtIso,
                            status = status
                        )
                    )
                    val err = if (res.isSuccessful) null else runCatching { res.errorBody()?.string() }.getOrNull()
                    OutboxDispatchResult(
                        isSuccessful = res.isSuccessful,
                        httpCode = res.code(),
                        errorBody = err,
                        retryAfterHeader = res.headers()["Retry-After"],
                        stopBody = if (res.isSuccessful) res.body() else null
                    )
                }
            }

            var dispatched = dispatch()

            if (dispatched.httpCode == 401) {
                val guardBeforeRefresh = getAuthGuard()
                when (
                    val refreshed = refreshAccessToken(
                        authStore = authStore,
                        expectedEmployeeId = employeeId,
                        expectedDeviceId = deviceId,
                        rejectedAccessToken = guardBeforeRefresh.accessToken,
                        capturedGeneration = guardBeforeRefresh.generation
                    )
                ) {
                    is RefreshOutcome.Success -> {
                        onAuthUpdated(
                            guardBeforeRefresh.copy(
                                accessToken = refreshed.token,
                                refreshToken = refreshed.refreshToken,
                                generation = refreshed.generation
                            )
                        )
                        dispatched = dispatch()
                    }
                    is RefreshOutcome.RetryableError -> {
                        dao.markSessionEventTransientRetryable(event.eventId, "Token refresh temporarily unavailable")
                        return OutboxStepOutcome.WorkerAbort(refreshed.workerResult)
                    }
                    is RefreshOutcome.StaleSession -> {
                        return OutboxStepOutcome.WorkerAbort(refreshed.workerResult)
                    }
                    is RefreshOutcome.DeniedPreserveTokens -> {
                        if (refreshed.pauseConfiguration) {
                            val result = pauseQueueForConfigurationIfCurrent(
                                dao = dao,
                                authStore = authStore,
                                guard = guardBeforeRefresh,
                                httpStatus = refreshed.httpStatus,
                                errorCode = refreshed.errorCode ?: "HTTP_${refreshed.httpStatus}",
                                reason = refreshed.reason,
                                eventIds = listOf(event.eventId)
                            )
                            return OutboxStepOutcome.WorkerAbort(result)
                        } else {
                            val result = pauseQueueForAuthIfCurrent(
                                dao = dao,
                                authStore = authStore,
                                guard = guardBeforeRefresh,
                                httpStatus = refreshed.httpStatus,
                                errorCode = refreshed.errorCode ?: "FORBIDDEN",
                                reason = refreshed.reason,
                                eventIds = listOf(event.eventId)
                            )
                            return OutboxStepOutcome.WorkerAbort(result)
                        }
                    }
                    RefreshOutcome.AuthExpired -> {
                        val reason = "Offline session token expired (401). Sign in again to upload queued records."
                        val result = handleAuthInvalidationIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = guardBeforeRefresh,
                            httpStatus = 401,
                            errorCode = "AUTH_REQUIRED",
                            reason = reason,
                            eventIds = listOf(event.eventId)
                        )
                        return OutboxStepOutcome.WorkerAbort(result)
                    }
                }
            }

            if (dispatched.isSuccessful) {
                if (event.eventType == "START") {
                    val startBody = dispatched.startBody
                    val returnedSessionId = startBody?.sessionId?.trim()
                    if (returnedSessionId != null && returnedSessionId.isNotEmpty() && returnedSessionId != event.sessionId) {
                        val reason = "Protocol Error: Session start response sessionId mismatch"
                        return handleBoundedOutboxFailure(
                            dao = dao,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            eventId = event.eventId,
                            httpStatus = dispatched.httpCode,
                            errorCode = "SESSION_START_ID_MISMATCH",
                            reason = reason,
                            category = RetryFailureCategory.PROTOCOL,
                            maxAttempts = MAX_PROTOCOL_RETRIES
                        )
                    }
                    dao.markSessionEventSynced(event.eventId, Instant.ofEpochMilli(clockMs()).toString())
                    cooldownStore.clearRetryCountsForEntities(
                        employeeId = employeeId,
                        entityType = RetryEntityType.SESSION_EVENT,
                        entityIds = listOf(event.eventId)
                    )
                    OutboxStepOutcome.Synced
                } else {
                    handleSessionStopResponse(
                        dao = dao,
                        employeeId = employeeId,
                        deviceId = deviceId,
                        event = event,
                        httpStatus = dispatched.httpCode,
                        stopBody = dispatched.stopBody
                    )
                }
            } else {
                val code = dispatched.httpCode
                val parsedErr = parseApiError(code, dispatched.errorBody)
                val errLabel = parsedErr.safeDiagnostic
                when {
                    code == 409 -> {
                        val resolvedCode = parsedErr.code ?: "HTTP_409_CONFLICT"
                        dao.pauseQueueForConfiguration(
                            employeeId = employeeId,
                            httpStatus = 409,
                            errorCode = resolvedCode,
                            reason = errLabel,
                            appVersionCode = BuildConfig.VERSION_CODE,
                            apiBaseUrl = BuildConfig.API_BASE_URL,
                            eventIds = listOf(event.eventId)
                        )
                        OutboxStepOutcome.WorkerAbort(Result.failure())
                    }
                    code == 429 || parsedErr.code == "RATE_LIMITED" -> {
                        val rateLimit = recordRateLimit(
                            employeeId = employeeId,
                            deviceId = deviceId,
                            retryAfterHeader = dispatched.retryAfterHeader
                        )
                        dao.markSessionEventTransientRetryable(event.eventId, "$errLabel${rateLimit.logSuffix}")
                        OutboxStepOutcome.WorkerAbort(rateLimit.workerResult)
                    }
                    code == 403 -> {
                        val result = pauseQueueForAuthIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = getAuthGuard(),
                            httpStatus = 403,
                            errorCode = parsedErr.code ?: "AUTH_REQUIRED",
                            reason = errLabel,
                            eventIds = listOf(event.eventId)
                        )
                        OutboxStepOutcome.WorkerAbort(result)
                    }
                    parsedErr.code == "AUTH_REQUIRED" || code == 401 -> {
                        val reason = "$errLabel. Sign in again to resume sync."
                        val result = handleAuthInvalidationIfCurrent(
                            dao = dao,
                            authStore = authStore,
                            guard = getAuthGuard(),
                            httpStatus = code,
                            errorCode = parsedErr.code ?: "AUTH_REQUIRED",
                            reason = reason,
                            eventIds = listOf(event.eventId),
                            checkAccessTokenMatch = true
                        )
                        OutboxStepOutcome.WorkerAbort(result)
                    }
                    parsedErr.code == "SESSION_INVALID" -> {
                        // Explicit backend SESSION_INVALID error isolates only this session event (preserved locally).
                        dao.markSessionEventPermanentFailed(event.eventId, errLabel)
                        cooldownStore.clearRetryCountsForEntities(
                            employeeId = employeeId,
                            entityType = RetryEntityType.SESSION_EVENT,
                            entityIds = listOf(event.eventId)
                        )
                        OutboxStepOutcome.PermanentFailureIsolated
                    }
                    code == 400 || code == 404 || parsedErr.code == "UNKNOWN_ENDPOINT" || parsedErr.code == "INVALID_BATCH" -> {
                        val resolvedCode = parsedErr.code ?: if (code == 404) "UNKNOWN_ENDPOINT" else "INVALID_BATCH"
                        dao.pauseQueueForConfiguration(
                            employeeId = employeeId,
                            httpStatus = code,
                            errorCode = resolvedCode,
                            reason = errLabel,
                            appVersionCode = BuildConfig.VERSION_CODE,
                            apiBaseUrl = BuildConfig.API_BASE_URL,
                            eventIds = listOf(event.eventId)
                        )
                        OutboxStepOutcome.WorkerAbort(Result.failure())
                    }
                    code in 500..599 -> {
                        handleBoundedOutboxFailure(
                            dao = dao,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            eventId = event.eventId,
                            httpStatus = code,
                            errorCode = "SERVER_RETRY_EXHAUSTED",
                            reason = errLabel,
                            category = RetryFailureCategory.SERVER_5XX,
                            maxAttempts = MAX_TRANSIENT_5XX_RETRIES
                        )
                    }
                    else -> {
                        handleBoundedOutboxFailure(
                            dao = dao,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            eventId = event.eventId,
                            httpStatus = code,
                            errorCode = "UNEXPECTED_HTTP_RETRY_EXHAUSTED",
                            reason = errLabel,
                            category = RetryFailureCategory.UNCLASSIFIED_HTTP,
                            maxAttempts = MAX_UNCLASSIFIED_HTTP_RETRIES
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            dao.markSessionEventTransientRetryable(event.eventId, "Session sync error (${ex::class.java.simpleName})")
            OutboxStepOutcome.WorkerAbort(Result.retry())
        }
    }

    /**
     * Reconciles `POST /api/sessions/stop` response semantics without fabricating missing fields:
     * 1. `found == true` with matching non-blank `sessionId` -> SYNCED.
     * 2. `found == false` with matching non-blank `sessionId`, valid original `startedAtIso`, AND
     *    confirmed closed-session evidence (`status` in completed/interrupted/closed OR non-blank
     *    `endedAt`) -> SYNCED.
     * 3. `found == false` without confirmed closure evidence (or invalid `startedAtIso`) ->
     *    `pauseQueueForConfiguration` so both event status and queue state are consistent and
     *    recoverable via `forceUserRecovery = true` ("Sync Now").
     * 4. Missing, blank, or mismatched `sessionId` -> bounded retries up to [MAX_PROTOCOL_RETRIES],
     *    then recoverable `pauseQueueForConfiguration`.
     * 5. Null/malformed body or null `found` -> bounded retries up to [MAX_PROTOCOL_RETRIES], then
     *    recoverable `pauseQueueForConfiguration`.
     */
    private suspend fun handleSessionStopResponse(
        dao: TrackingDao,
        employeeId: String,
        deviceId: String,
        event: SessionEventOutboxEntity,
        httpStatus: Int,
        stopBody: SessionStopResponseDto?
    ): OutboxStepOutcome {
        if (stopBody == null || stopBody.found == null) {
            val reason = "Protocol Error: Session stop response missing required fields"
            return handleBoundedOutboxFailure(
                dao = dao,
                employeeId = employeeId,
                deviceId = deviceId,
                eventId = event.eventId,
                httpStatus = httpStatus,
                errorCode = "SESSION_STOP_PROTOCOL_ERROR",
                reason = reason,
                category = RetryFailureCategory.PROTOCOL,
                maxAttempts = MAX_PROTOCOL_RETRIES
            )
        }

        val responseSessionId = stopBody.sessionId?.trim().orEmpty()
        if (responseSessionId.isEmpty() || responseSessionId != event.sessionId) {
            val reason = "Protocol Error: Session stop response sessionId mismatch"
            return handleBoundedOutboxFailure(
                dao = dao,
                employeeId = employeeId,
                deviceId = deviceId,
                eventId = event.eventId,
                httpStatus = httpStatus,
                errorCode = "SESSION_STOP_ID_MISMATCH",
                reason = reason,
                category = RetryFailureCategory.PROTOCOL,
                maxAttempts = MAX_PROTOCOL_RETRIES
            )
        }

        if (stopBody.found) {
            dao.markSessionEventSynced(event.eventId, Instant.ofEpochMilli(clockMs()).toString())
            cooldownStore.clearRetryCountsForEntities(
                employeeId = employeeId,
                entityType = RetryEntityType.SESSION_EVENT,
                entityIds = listOf(event.eventId)
            )
            return OutboxStepOutcome.Synced
        }

        val hasValidStartedAt = hasValidIsoTimestamp(event.sessionStartedAtIso)
        val normalizedStatus = stopBody.status?.trim()?.lowercase()
        val hasClosedRecoveryConfirmation =
            normalizedStatus in CLOSED_SESSION_STATUSES || !stopBody.endedAt.isNullOrBlank()

        if (hasValidStartedAt && hasClosedRecoveryConfirmation) {
            dao.markSessionEventSynced(event.eventId, Instant.ofEpochMilli(clockMs()).toString())
            cooldownStore.clearRetryCountsForEntities(
                employeeId = employeeId,
                entityType = RetryEntityType.SESSION_EVENT,
                entityIds = listOf(event.eventId)
            )
            return OutboxStepOutcome.Synced
        }

        val errorCode = if (!hasValidStartedAt) {
            "SESSION_STOP_MISSING_STARTED_AT"
        } else {
            "SESSION_STOP_UNCONFIRMED"
        }
        val reason = if (!hasValidStartedAt) {
            "Session stop returned found=false without valid original startedAtIso; preserved and paused for recovery."
        } else {
            "Session stop returned found=false without closed-session confirmation; preserved and paused for recovery."
        }
        dao.pauseQueueForConfiguration(
            employeeId = employeeId,
            httpStatus = httpStatus,
            errorCode = errorCode,
            reason = reason,
            appVersionCode = BuildConfig.VERSION_CODE,
            apiBaseUrl = BuildConfig.API_BASE_URL,
            eventIds = listOf(event.eventId)
        )
        return OutboxStepOutcome.WorkerAbort(Result.failure())
    }

    private suspend fun refreshAccessToken(
        authStore: AuthSessionStore,
        expectedEmployeeId: String,
        expectedDeviceId: String,
        rejectedAccessToken: String?,
        capturedGeneration: Long
    ): RefreshOutcome = SyncCoordinator.withTokenRefreshLock(expectedEmployeeId, expectedDeviceId) {
        val snapshotBefore = SyncCoordinator.withAuthStateLock(expectedEmployeeId) {
            Pair(authStore.getSession(), SyncCoordinator.getSessionGeneration(expectedEmployeeId))
        }
        val currentBefore = snapshotBefore.first
            ?: return@withTokenRefreshLock RefreshOutcome.AuthExpired

        if (currentBefore.employeeId != expectedEmployeeId || currentBefore.deviceId.trim() != expectedDeviceId) {
            return@withTokenRefreshLock RefreshOutcome.AuthExpired
        }

        // If another coroutine or new login already rotated credentials before we acquired the lock, reuse them.
        val now = clockMs()
        if (currentBefore.accessToken.isNotBlank()) {
            val alreadyRotatedAfter401 =
                rejectedAccessToken != null && currentBefore.accessToken != rejectedAccessToken
            val proactivelyFresh =
                rejectedAccessToken == null && currentBefore.accessExpiresAtMs - now >= REFRESH_LEAD_TIME_MS
            val generationChanged = snapshotBefore.second != capturedGeneration
            if (alreadyRotatedAfter401 || proactivelyFresh || generationChanged) {
                return@withTokenRefreshLock RefreshOutcome.Success(
                    token = currentBefore.accessToken,
                    refreshToken = currentBefore.refreshToken,
                    generation = snapshotBefore.second
                )
            }
        }

        val attemptedRefreshToken = currentBefore.refreshToken
        if (attemptedRefreshToken.isBlank()) {
            return@withTokenRefreshLock RefreshOutcome.AuthExpired
        }

        return@withTokenRefreshLock try {
            val res = apiService.refreshSessionToken(
                RefreshTokenRequestDto(
                    employeeId = expectedEmployeeId,
                    deviceId = expectedDeviceId,
                    refreshToken = attemptedRefreshToken
                )
            )
            if (res.isSuccessful) {
                val body = res.body()
                    ?: return@withTokenRefreshLock guardRefreshFailureIfCurrent(
                        authStore = authStore,
                        expectedEmployeeId = expectedEmployeeId,
                        expectedDeviceId = expectedDeviceId,
                        attemptedRefreshToken = attemptedRefreshToken,
                        expectedGeneration = snapshotBefore.second
                    ) {
                        RefreshOutcome.DeniedPreserveTokens(
                            httpStatus = res.code(),
                            errorCode = null,
                            reason = "Token refresh returned an empty response; existing credentials preserved.",
                            pauseConfiguration = true
                        )
                    }

                val newAccess = body.token?.trim().orEmpty()
                val newRefresh = body.refreshToken?.trim().orEmpty()
                val respEmployeeId = body.employeeId?.trim().orEmpty()
                val respDeviceId = body.deviceId?.trim().orEmpty()
                val respExpiresAt = body.expiresAt?.trim().orEmpty()

                val validationFailure = when {
                    newAccess.isEmpty() || newRefresh.isEmpty() ->
                        "Token refresh response missing token or refresh token; existing credentials preserved."
                    respEmployeeId.isEmpty() || respEmployeeId != expectedEmployeeId ->
                        "Token refresh employee identity mismatch; existing credentials preserved."
                    respDeviceId.isEmpty() || respDeviceId != expectedDeviceId ->
                        "Token refresh device identity mismatch; existing credentials preserved."
                    !hasValidIsoTimestamp(respExpiresAt) ->
                        "Token refresh returned an invalid expiration timestamp; existing credentials preserved."
                    else -> null
                }

                if (validationFailure != null) {
                    return@withTokenRefreshLock guardRefreshFailureIfCurrent(
                        authStore = authStore,
                        expectedEmployeeId = expectedEmployeeId,
                        expectedDeviceId = expectedDeviceId,
                        attemptedRefreshToken = attemptedRefreshToken,
                        expectedGeneration = snapshotBefore.second
                    ) {
                        RefreshOutcome.DeniedPreserveTokens(
                            httpStatus = res.code(),
                            errorCode = null,
                            reason = validationFailure,
                            pauseConfiguration = true
                        )
                    }
                }

                // Commit rotated credentials non-cancellably under the leaf auth lock; never resurrect
                // a logged-out session or overwrite a newer login/rotation saved mid-flight.
                withContext(NonCancellable) {
                    SyncCoordinator.withAuthStateLock(expectedEmployeeId) {
                        val currentAfter = authStore.getSession()
                        val currentGen = SyncCoordinator.getSessionGeneration(expectedEmployeeId)
                        when {
                            currentAfter == null -> {
                                RefreshOutcome.AuthExpired
                            }
                            currentAfter.employeeId != expectedEmployeeId ||
                                currentAfter.deviceId.trim() != expectedDeviceId -> {
                                RefreshOutcome.AuthExpired
                            }
                            currentAfter.refreshToken != attemptedRefreshToken ||
                                currentGen != snapshotBefore.second -> {
                                RefreshOutcome.Success(
                                    token = currentAfter.accessToken,
                                    refreshToken = currentAfter.refreshToken,
                                    generation = currentGen
                                )
                            }
                            else -> {
                                authStore.saveSession(
                                    employeeId = respEmployeeId,
                                    deviceId = respDeviceId,
                                    accessToken = newAccess,
                                    expiresAtIso = respExpiresAt,
                                    refreshToken = newRefresh
                                )
                                val newGen = SyncCoordinator.bumpSessionGeneration(expectedEmployeeId)
                                cooldownStore.clearRefreshFailureCount(expectedEmployeeId)
                                RefreshOutcome.Success(
                                    token = newAccess,
                                    refreshToken = newRefresh,
                                    generation = newGen
                                )
                            }
                        }
                    }
                }
            } else {
                val code = res.code()
                val rawErrBody = runCatching { res.errorBody()?.string() }.getOrNull()
                val parsedErr = parseApiError(code, rawErrBody)
                when {
                    code == 401 -> RefreshOutcome.AuthExpired
                    code == 403 -> RefreshOutcome.DeniedPreserveTokens(
                        httpStatus = 403,
                        errorCode = parsedErr.code,
                        reason = parsedErr.safeDiagnostic,
                        pauseConfiguration = false
                    )
                    code == 400 -> guardRefreshFailureIfCurrent(
                        authStore = authStore,
                        expectedEmployeeId = expectedEmployeeId,
                        expectedDeviceId = expectedDeviceId,
                        attemptedRefreshToken = attemptedRefreshToken,
                        expectedGeneration = snapshotBefore.second
                    ) {
                        RefreshOutcome.DeniedPreserveTokens(
                            httpStatus = 400,
                            errorCode = parsedErr.code,
                            reason = parsedErr.safeDiagnostic,
                            pauseConfiguration = true
                        )
                    }
                    code == 429 || parsedErr.code == "RATE_LIMITED" -> recordRefreshRateLimitIfCurrent(
                        authStore = authStore,
                        expectedEmployeeId = expectedEmployeeId,
                        expectedDeviceId = expectedDeviceId,
                        attemptedRefreshToken = attemptedRefreshToken,
                        expectedGeneration = snapshotBefore.second,
                        retryAfterHeader = res.headers()["Retry-After"]
                    )
                    else -> guardRefreshFailureIfCurrent(
                        authStore = authStore,
                        expectedEmployeeId = expectedEmployeeId,
                        expectedDeviceId = expectedDeviceId,
                        attemptedRefreshToken = attemptedRefreshToken,
                        expectedGeneration = snapshotBefore.second
                    ) {
                        val refreshFailures = cooldownStore.incrementRefreshFailureCount(expectedEmployeeId)
                        if (refreshFailures >= MAX_REFRESH_5XX_RETRIES) {
                            RefreshOutcome.DeniedPreserveTokens(
                                httpStatus = code,
                                errorCode = "REFRESH_RETRY_EXHAUSTED",
                                reason = "${parsedErr.safeDiagnostic} (paused after $MAX_REFRESH_5XX_RETRIES refresh attempts; credentials and records preserved locally).",
                                pauseConfiguration = true
                            )
                        } else {
                            RefreshOutcome.RetryableError(Result.retry())
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            RefreshOutcome.RetryableError(Result.retry())
        }
    }

    companion object {
        private const val TAG = "AgriTrackSyncWorker"
        const val KEY_EMPLOYEE_ID = "employee_id"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_FORCE_USER_RECOVERY = "force_user_recovery"
        const val BATCH_SIZE = 100
        const val MAX_BATCH_PAYLOAD_BYTES = 1_500_000
        const val MAX_BISECT_DEPTH = 10
        const val MAX_PROTOCOL_RETRIES = 3
        const val MAX_TRANSIENT_5XX_RETRIES = 5
        const val MAX_UNCLASSIFIED_HTTP_RETRIES = 5
        const val MAX_REFRESH_5XX_RETRIES = 5
        const val MAX_RETRY_KEYS_BEFORE_PRUNE = 200
        const val REFRESH_LEAD_TIME_MS = 60_000L
        private val CLOSED_SESSION_STATUSES = setOf("completed", "interrupted", "closed")
        private val SAFE_ERROR_CODE_REGEX = Regex("^[A-Z0-9_]{1,64}$")
    }
}
