package com.agritrack.field.sync

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * Independent failure categories with isolated retry budgets stored without changing Room schema v5.
 */
enum class RetryFailureCategory(val storageKey: String) {
    PROTOCOL("protocol"),
    SERVER_5XX("server_5xx"),
    UNCLASSIFIED_HTTP("unclassified_http")
}

/**
 * Entity type segment used to build collision-resistant retry-counter keys.
 */
enum class RetryEntityType(val storageKey: String) {
    LOCATION_RECORD("rec"),
    SESSION_EVENT("evt")
}

/**
 * Durable per-employee HTTP 429 cooldown, refresh-endpoint server-failure storage, and isolated
 * per-record/per-event retry-budget counters surviving OS process death and WorkManager restarts
 * without requiring any Room schema change.
 *
 * Atomicity scope: [SharedPreferencesSyncCooldownStore] serializes check-then-act sequences across
 * ALL instances inside the same Android process via a shared `companion object` lock and commits
 * synchronously with `.commit()`. It does NOT claim cross-process atomicity (the app runs in a
 * single Android process with no `android:process` override).
 */
interface SyncCooldownStore {
    fun getCooldownUntilMs(employeeId: String): Long?
    fun setCooldownUntilMs(employeeId: String, untilEpochMs: Long)
    fun clearCooldown(employeeId: String)

    /**
     * Persists a cooldown deadline only when strictly later than the stored value and returns
     * `true` if the durable state is guaranteed up to date, or `false` if persistence failed.
     */
    fun trySetCooldownUntilMs(employeeId: String, untilEpochMs: Long): Boolean {
        setCooldownUntilMs(employeeId, untilEpochMs)
        return true
    }

    /**
     * Clears the persisted cooldown and returns `true` if durable removal succeeded (or was
     * unnecessary), or `false` if persistence failed.
     */
    fun tryClearCooldown(employeeId: String): Boolean {
        clearCooldown(employeeId)
        return true
    }

    /**
     * Clears the persisted cooldown ONLY if its stored deadline is `<= maxUntilEpochMs` so an
     * expiring check never wipes a legitimate newer cooldown written concurrently.
     */
    fun clearCooldownIfAtMost(employeeId: String, maxUntilEpochMs: Long) {
        val current = getCooldownUntilMs(employeeId)
        if (current != null && current <= maxUntilEpochMs) {
            clearCooldown(employeeId)
        }
    }

    /**
     * Same semantics as [clearCooldownIfAtMost], returning `false` when durable removal failed.
     */
    fun tryClearCooldownIfAtMost(employeeId: String, maxUntilEpochMs: Long): Boolean {
        clearCooldownIfAtMost(employeeId, maxUntilEpochMs)
        return true
    }

    /**
     * Clamps any persisted cooldown deadline that exceeds `maxAllowedUntilEpochMs` downward to
     * `maxAllowedUntilEpochMs`, protecting against backward wall-clock jumps while preserving
     * deadlines that are already within the allowed bound.
     */
    fun clampCooldownAtMost(employeeId: String, maxAllowedUntilEpochMs: Long)

    /**
     * Same semantics as [clampCooldownAtMost], returning `false` when durable clamping failed.
     */
    fun tryClampCooldownAtMost(employeeId: String, maxAllowedUntilEpochMs: Long): Boolean {
        clampCooldownAtMost(employeeId, maxAllowedUntilEpochMs)
        return true
    }

    fun getRefreshFailureCount(employeeId: String): Int = 0
    fun incrementRefreshFailureCount(employeeId: String): Int = 1
    fun clearRefreshFailureCount(employeeId: String) = Unit

    /**
     * Same semantics as [clearRefreshFailureCount], returning `false` when durable removal failed.
     */
    fun tryClearRefreshFailureCount(employeeId: String): Boolean {
        clearRefreshFailureCount(employeeId)
        return true
    }

    // --- Independent per-category retry-budget counters (DEF-1) ---

    fun getRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory
    ): Int = 0

    fun setRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory,
        count: Int
    ) = Unit

    /**
     * Same semantics as [setRetryCount], returning `false` when durable persistence failed.
     */
    fun trySetRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory,
        count: Int
    ): Boolean {
        setRetryCount(employeeId, deviceId, entityType, entityId, category, count)
        return true
    }

    fun incrementRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory
    ): Int = 1

    /**
     * Removes retry counters for the given [entityIds] across [categories] (all categories by
     * default when cleaning up SYNCED or permanently terminal records/events).
     */
    fun clearRetryCountsForEntities(
        employeeId: String,
        entityType: RetryEntityType,
        entityIds: Collection<String>,
        categories: Set<RetryFailureCategory> = RetryFailureCategory.entries.toSet(),
        deviceId: String? = null
    ) = Unit

    /**
     * Same semantics as [clearRetryCountsForEntities], returning `false` when durable removal failed.
     */
    fun tryClearRetryCountsForEntities(
        employeeId: String,
        entityType: RetryEntityType,
        entityIds: Collection<String>,
        categories: Set<RetryFailureCategory> = RetryFailureCategory.entries.toSet(),
        deviceId: String? = null
    ): Boolean {
        clearRetryCountsForEntities(employeeId, entityType, entityIds, categories, deviceId)
        return true
    }

    /**
     * Returns the number of persisted retry-counter keys currently tracked for [employeeId].
     */
    fun retryKeyCountForEmployee(employeeId: String): Int = 0

    /**
     * Removes retry-counter keys for [employeeId] whose entity ID is NOT present in the live
     * active sets (`PENDING`, `RETRYABLE_FAILED`, `BLOCKED_AUTH`, `BLOCKED_CONFIGURATION`).
     * Callers must hold `SyncCoordinator.withEmployeeSyncLock(employeeId)` so in-flight work
     * cannot have active counters pruned. Returns `0` when no keys were removed or when durable
     * persistence failed.
     */
    fun pruneObsoleteRetryCounts(
        employeeId: String,
        liveRecordIds: Set<String>,
        liveEventIds: Set<String>
    ): Int = 0
}

/**
 * Synchronous SharedPreferences-backed [SyncCooldownStore] using a shared process-wide
 * [SHARED_LOCK] and `.commit()` so cooldown deadlines, clock-jump clamps, refresh failure counts,
 * and isolated per-category retry counters stay consistent across multiple store instances inside
 * the same process (DEF-1, DEF-3).
 *
 * Wall-clock limitation: Android `System.currentTimeMillis()` is persisted across process death
 * and reboots (unlike `SystemClock.elapsedRealtime()`, which resets on reboot). Because a pure
 * wall clock cannot distinguish a backward NTP/user clock change from a future timestamp, callers
 * clamp persisted deadlines to `nowEpochMs + RetryAfterParser.MAX_DELAY_MS` on read so a single
 * cooldown can never stall syncing longer than `MAX_DELAY_MS` after a backward clock jump.
 */
class SharedPreferencesSyncCooldownStore internal constructor(
    private val prefs: SharedPreferences
) : SyncCooldownStore {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    override fun getCooldownUntilMs(employeeId: String): Long? = synchronized(SHARED_LOCK) {
        val key = keyFor(employeeId)
        if (!prefs.contains(key)) return null
        return prefs.getLong(key, 0L).takeIf { it > 0L }
    }

    override fun setCooldownUntilMs(employeeId: String, untilEpochMs: Long): Unit {
        trySetCooldownUntilMs(employeeId, untilEpochMs)
    }

    override fun trySetCooldownUntilMs(employeeId: String, untilEpochMs: Long): Boolean = synchronized(SHARED_LOCK) {
        if (untilEpochMs <= 0L) return true
        val key = keyFor(employeeId)
        val existing = prefs.getLong(key, 0L)
        if (untilEpochMs > existing) {
            return commitOrWarn(prefs.edit().putLong(key, untilEpochMs), "set_cooldown")
        }
        return true
    }

    override fun clearCooldown(employeeId: String): Unit {
        tryClearCooldown(employeeId)
    }

    override fun tryClearCooldown(employeeId: String): Boolean = synchronized(SHARED_LOCK) {
        return commitOrWarn(prefs.edit().remove(keyFor(employeeId)), "clear_cooldown")
    }

    override fun clearCooldownIfAtMost(employeeId: String, maxUntilEpochMs: Long): Unit {
        tryClearCooldownIfAtMost(employeeId, maxUntilEpochMs)
    }

    override fun tryClearCooldownIfAtMost(employeeId: String, maxUntilEpochMs: Long): Boolean = synchronized(SHARED_LOCK) {
        val key = keyFor(employeeId)
        if (!prefs.contains(key)) return true
        val existing = prefs.getLong(key, 0L)
        if (existing <= maxUntilEpochMs) {
            return commitOrWarn(prefs.edit().remove(key), "clear_cooldown_if_at_most")
        }
        return true
    }

    override fun clampCooldownAtMost(employeeId: String, maxAllowedUntilEpochMs: Long): Unit {
        tryClampCooldownAtMost(employeeId, maxAllowedUntilEpochMs)
    }

    override fun tryClampCooldownAtMost(employeeId: String, maxAllowedUntilEpochMs: Long): Boolean = synchronized(SHARED_LOCK) {
        val key = keyFor(employeeId)
        if (!prefs.contains(key)) return true
        val existing = prefs.getLong(key, 0L)
        if (existing > maxAllowedUntilEpochMs && maxAllowedUntilEpochMs > 0L) {
            return commitOrWarn(prefs.edit().putLong(key, maxAllowedUntilEpochMs), "clamp_cooldown")
        }
        return true
    }

    override fun getRefreshFailureCount(employeeId: String): Int = synchronized(SHARED_LOCK) {
        return prefs.getInt(refreshKeyFor(employeeId), 0).coerceAtLeast(0)
    }

    override fun incrementRefreshFailureCount(employeeId: String): Int = synchronized(SHARED_LOCK) {
        val key = refreshKeyFor(employeeId)
        val current = prefs.getInt(key, 0).coerceAtLeast(0)
        val next = saturatingIncrement(current)
        if (next == current) {
            return current
        }
        return if (commitOrWarn(prefs.edit().putInt(key, next), "increment_refresh_failure_count")) {
            next
        } else {
            current
        }
    }

    override fun clearRefreshFailureCount(employeeId: String): Unit {
        tryClearRefreshFailureCount(employeeId)
    }

    override fun tryClearRefreshFailureCount(employeeId: String): Boolean = synchronized(SHARED_LOCK) {
        return commitOrWarn(prefs.edit().remove(refreshKeyFor(employeeId)), "clear_refresh_failure_count")
    }

    override fun getRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory
    ): Int = synchronized(SHARED_LOCK) {
        return prefs.getInt(retryKeyFor(employeeId, deviceId, entityType, entityId, category), 0).coerceAtLeast(0)
    }

    override fun setRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory,
        count: Int
    ): Unit {
        trySetRetryCount(employeeId, deviceId, entityType, entityId, category, count)
    }

    override fun trySetRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory,
        count: Int
    ): Boolean = synchronized(SHARED_LOCK) {
        val key = retryKeyFor(employeeId, deviceId, entityType, entityId, category)
        return if (count <= 0) {
            commitOrWarn(prefs.edit().remove(key), "clear_retry_count")
        } else {
            commitOrWarn(prefs.edit().putInt(key, count), "set_retry_count")
        }
    }

    override fun incrementRetryCount(
        employeeId: String,
        deviceId: String,
        entityType: RetryEntityType,
        entityId: String,
        category: RetryFailureCategory
    ): Int = synchronized(SHARED_LOCK) {
        val key = retryKeyFor(employeeId, deviceId, entityType, entityId, category)
        val current = prefs.getInt(key, 0).coerceAtLeast(0)
        val next = saturatingIncrement(current)
        if (next == current) {
            return current
        }
        return if (commitOrWarn(prefs.edit().putInt(key, next), "increment_retry_count")) {
            next
        } else {
            current
        }
    }

    override fun clearRetryCountsForEntities(
        employeeId: String,
        entityType: RetryEntityType,
        entityIds: Collection<String>,
        categories: Set<RetryFailureCategory>,
        deviceId: String?
    ): Unit {
        tryClearRetryCountsForEntities(employeeId, entityType, entityIds, categories, deviceId)
    }

    override fun tryClearRetryCountsForEntities(
        employeeId: String,
        entityType: RetryEntityType,
        entityIds: Collection<String>,
        categories: Set<RetryFailureCategory>,
        deviceId: String?
    ): Boolean = synchronized(SHARED_LOCK) {
        if (entityIds.isEmpty() || categories.isEmpty()) return true
        val editor = prefs.edit()
        var changed = false
        if (deviceId != null) {
            for (entityId in entityIds) {
                for (category in categories) {
                    val key = retryKeyFor(employeeId, deviceId, entityType, entityId, category)
                    if (prefs.contains(key)) {
                        editor.remove(key)
                        changed = true
                    }
                }
            }
        } else {
            val empPrefix = employeeRetryPrefix(employeeId)
            val targetType = entityType.storageKey
            val targetIds = entityIds.mapTo(HashSet(entityIds.size)) { encodeSegment(it) }
            val targetCategories = categories.mapTo(HashSet(categories.size)) { it.storageKey }
            for (key in prefs.all.keys) {
                if (!key.startsWith(empPrefix)) continue
                val parts = key.split(KEY_DELIM)
                if (parts.size != 6) continue
                if (parts[3] == targetType && parts[4] in targetIds && parts[5] in targetCategories) {
                    editor.remove(key)
                    changed = true
                }
            }
        }
        return if (changed) {
            commitOrWarn(editor, "clear_retry_counts_for_entities")
        } else {
            true
        }
    }

    override fun retryKeyCountForEmployee(employeeId: String): Int = synchronized(SHARED_LOCK) {
        val empPrefix = employeeRetryPrefix(employeeId)
        return prefs.all.keys.count { it.startsWith(empPrefix) }
    }

    override fun pruneObsoleteRetryCounts(
        employeeId: String,
        liveRecordIds: Set<String>,
        liveEventIds: Set<String>
    ): Int = synchronized(SHARED_LOCK) {
        val empPrefix = employeeRetryPrefix(employeeId)
        val encodedLiveRecords = liveRecordIds.mapTo(HashSet(liveRecordIds.size)) { encodeSegment(it) }
        val encodedLiveEvents = liveEventIds.mapTo(HashSet(liveEventIds.size)) { encodeSegment(it) }
        val editor = prefs.edit()
        var removed = 0
        for (key in prefs.all.keys) {
            if (!key.startsWith(empPrefix)) continue
            val parts = key.split(KEY_DELIM)
            if (parts.size != 6) {
                editor.remove(key)
                removed++
                continue
            }
            val type = parts[3]
            val encodedId = parts[4]
            val keep = when (type) {
                RetryEntityType.LOCATION_RECORD.storageKey -> encodedId in encodedLiveRecords
                RetryEntityType.SESSION_EVENT.storageKey -> encodedId in encodedLiveEvents
                else -> false
            }
            if (!keep) {
                editor.remove(key)
                removed++
            }
        }
        if (removed > 0) {
            return if (commitOrWarn(editor, "prune_obsolete_retry_counts")) removed else 0
        }
        return 0
    }

    private fun commitOrWarn(editor: SharedPreferences.Editor, operation: String): Boolean {
        val committed = editor.commit()
        if (!committed) {
            Log.w(TAG, "SharedPreferences commit failed for operation=$operation")
        }
        return committed
    }

    private fun keyFor(employeeId: String): String = "$KEY_PREFIX$employeeId"
    private fun refreshKeyFor(employeeId: String): String = "$REFRESH_FAIL_PREFIX$employeeId"

    companion object {
        private const val TAG = "SyncCooldownStore"
        private const val PREFS_NAME = "agritrack_sync_cooldowns"
        private const val KEY_PREFIX = "cooldown_until_"
        private const val REFRESH_FAIL_PREFIX = "refresh_5xx_count_"
        private const val RETRY_KEY_PREFIX = "rc"
        private const val KEY_DELIM = '|'

        /**
         * Shared process-wide monitor ensuring check-then-act operations are atomic across
         * multiple [SharedPreferencesSyncCooldownStore] instances inside the same Android process.
         */
        private val SHARED_LOCK = Any()

        /**
         * Increments a non-negative counter while saturating at [Int.MAX_VALUE] so exhaustion
         * checks can never be bypassed by signed 32-bit overflow.
         */
        internal fun saturatingIncrement(current: Int): Int {
            val safe = current.coerceAtLeast(0)
            return if (safe == Int.MAX_VALUE) Int.MAX_VALUE else safe + 1
        }

        internal fun employeeRetryPrefix(employeeId: String): String =
            "$RETRY_KEY_PREFIX$KEY_DELIM${encodeSegment(employeeId)}$KEY_DELIM"

        internal fun retryKeyFor(
            employeeId: String,
            deviceId: String,
            entityType: RetryEntityType,
            entityId: String,
            category: RetryFailureCategory
        ): String = buildString {
            append(RETRY_KEY_PREFIX)
            append(KEY_DELIM)
            append(encodeSegment(employeeId))
            append(KEY_DELIM)
            append(encodeSegment(deviceId))
            append(KEY_DELIM)
            append(entityType.storageKey)
            append(KEY_DELIM)
            append(encodeSegment(entityId))
            append(KEY_DELIM)
            append(category.storageKey)
        }

        /**
         * Injective encoding preserving ASCII alphanumerics and escaping every other UTF-8 byte
         * as `_XX` so [KEY_DELIM] can never collide with user/device/record/event identifiers.
         */
        internal fun encodeSegment(raw: String): String {
            val bytes = raw.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val u = b.toInt() and 0xFF
                val isAlphaNum = (u in '0'.code..'9'.code) ||
                    (u in 'A'.code..'Z'.code) ||
                    (u in 'a'.code..'z'.code)
                if (isAlphaNum) {
                    sb.append(u.toChar())
                } else {
                    sb.append('_')
                    sb.append(HEX_CHARS[u ushr 4])
                    sb.append(HEX_CHARS[u and 0x0F])
                }
            }
            return sb.toString()
        }

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9',
            'A', 'B', 'C', 'D', 'E', 'F'
        )
    }
}
