package com.agritrack.field.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * In-process synchronization coordinator preventing concurrent sync pipelines, concurrent
 * rotating refresh-token requests, and stale auth-state overwrites for the same employee/device
 * while allowing distinct employees to synchronize independently.
 *
 * Strict deadlock-free lock ordering invariant:
 *   1. employeeSyncLock(employeeId)
 *   2. tokenRefreshLock(employeeId, deviceId)
 *   3. authStateLock(employeeId)  [leaf lock: microsecond local auth/generation ops ONLY; never network/UI]
 *
 * Process-death note:
 * All app components run in a single Android process (no `android:process` override in the
 * manifest). In-memory coroutine Mutexes and session generation counters vanish on OS process
 * death, leaving no stale lock files on disk. HTTP 429 cooldowns are mirrored to
 * [SyncCooldownStore] so active deadlines survive process restarts. Refresh-token rotation
 * atomicity across the remote HTTP call and local storage cannot be solved by client locks alone
 * (see Phase 5.5-E architecture analysis).
 */
object SyncCoordinator {
    private val employeeSyncLocks = ConcurrentHashMap<String, Mutex>()
    private val tokenRefreshLocks = ConcurrentHashMap<String, Mutex>()
    private val authStateLocks = ConcurrentHashMap<String, Mutex>()
    private val sessionGenerations = ConcurrentHashMap<String, AtomicLong>()
    private val rateLimitUntilMs = ConcurrentHashMap<String, Long>()

    suspend fun <T> withEmployeeSyncLock(
        employeeId: String,
        block: suspend () -> T
    ): T {
        val lock = employeeSyncLocks.computeIfAbsent(employeeId) { Mutex() }
        return lock.withLock { block() }
    }

    suspend fun <T> withTokenRefreshLock(
        employeeId: String,
        deviceId: String,
        block: suspend () -> T
    ): T {
        val key = "$employeeId::$deviceId"
        val lock = tokenRefreshLocks.computeIfAbsent(key) { Mutex() }
        return lock.withLock { block() }
    }

    suspend fun <T> withAuthStateLock(
        employeeId: String,
        block: suspend () -> T
    ): T {
        val lock = authStateLocks.computeIfAbsent(employeeId) { Mutex() }
        return lock.withLock { block() }
    }

    fun getSessionGeneration(employeeId: String): Long =
        sessionGenerations[employeeId]?.get() ?: 0L

    fun bumpSessionGeneration(employeeId: String): Long =
        sessionGenerations.computeIfAbsent(employeeId) { AtomicLong(0L) }.incrementAndGet()

    fun recordRateLimitCooldown(
        employeeId: String,
        untilEpochMs: Long,
        cooldownStore: SyncCooldownStore? = null
    ): Boolean {
        rateLimitUntilMs.compute(employeeId) { _, existing ->
            if (existing == null || untilEpochMs > existing) untilEpochMs else existing
        }
        return cooldownStore?.trySetCooldownUntilMs(employeeId, untilEpochMs) ?: true
    }

    /**
     * Returns remaining HTTP 429 cooldown wait in `[0, RetryAfterParser.MAX_DELAY_MS]`.
     *
     * Wall-clock jump handling (F-02):
     * - Forward jump / normal expiry (`until <= nowEpochMs`): conditionally clears expired entries
     *   in memory and on disk without touching any legitimate newer cooldown written concurrently.
     *   In-memory state is only cleared when durable clearing also succeeded (or no store is used)
     *   so memory never contradicts persisted state (K-04).
     * - Backward wall-clock jump (`until - nowEpochMs > MAX_DELAY_MS`): clamps the persisted
     *   [SyncCooldownStore] deadline downward to `nowEpochMs + MAX_DELAY_MS` and clamps in-memory
     *   state only when durable clamping succeeded (still bounding the returned delay to
     *   `MAX_DELAY_MS`). Because `System.currentTimeMillis()` is wall-clock time (and monotonic
     *   `elapsedRealtime` resets on device reboot), this does not claim monotonic guarantees across
     *   reboots; it bounds worst-case delay from any clock jump to `MAX_DELAY_MS`.
     */
    fun remainingRateLimitDelayMs(
        employeeId: String,
        nowEpochMs: Long,
        cooldownStore: SyncCooldownStore? = null
    ): Long {
        val memUntil = rateLimitUntilMs[employeeId]
        val diskUntil = cooldownStore?.getCooldownUntilMs(employeeId)
        val rawUntil = when {
            memUntil == null && diskUntil == null -> return 0L
            memUntil == null -> diskUntil!!
            diskUntil == null -> memUntil
            else -> maxOf(memUntil, diskUntil)
        }

        val remaining = rawUntil - nowEpochMs
        if (remaining <= 0L) {
            val diskCleared = if (cooldownStore != null && diskUntil != null && diskUntil <= nowEpochMs) {
                cooldownStore.tryClearCooldownIfAtMost(employeeId, nowEpochMs)
            } else {
                true
            }
            if (diskCleared && memUntil != null && memUntil <= nowEpochMs) {
                rateLimitUntilMs.remove(employeeId, memUntil)
            }
            return 0L
        }

        val maxAllowedUntil = nowEpochMs + RetryAfterParser.MAX_DELAY_MS
        if (remaining > RetryAfterParser.MAX_DELAY_MS) {
            val diskClamped = cooldownStore?.tryClampCooldownAtMost(employeeId, maxAllowedUntil) ?: true
            if (diskClamped) {
                rateLimitUntilMs.compute(employeeId) { _, existing ->
                    when {
                        existing == null -> maxAllowedUntil
                        existing > maxAllowedUntil -> maxAllowedUntil
                        else -> existing
                    }
                }
            }
            return RetryAfterParser.MAX_DELAY_MS
        }

        // Keep in-memory cache hydrated after process restart when disk deadline is still active.
        if (diskUntil != null && (memUntil == null || diskUntil > memUntil)) {
            rateLimitUntilMs.compute(employeeId) { _, existing ->
                if (existing == null || diskUntil > existing) diskUntil else existing
            }
        }
        return remaining
    }

    internal fun clearCooldownForTest(employeeId: String) {
        rateLimitUntilMs.remove(employeeId)
    }

    internal fun clearAllCooldownsForTest() {
        rateLimitUntilMs.clear()
    }

    internal fun clearAllForTest() {
        rateLimitUntilMs.clear()
        sessionGenerations.clear()
    }
}
