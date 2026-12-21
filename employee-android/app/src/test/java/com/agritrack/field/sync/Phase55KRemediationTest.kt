package com.agritrack.field.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.agritrack.field.data.local.AgriTrackDatabase
import com.agritrack.field.data.local.AuthSessionStore
import com.agritrack.field.data.local.ReauthNoticeState
import com.agritrack.field.data.local.StoredAuthSession
import com.agritrack.field.data.local.entity.LocationRecordEntity
import com.agritrack.field.data.local.entity.SessionEventOutboxEntity
import com.agritrack.field.data.local.entity.SyncQueueStateEntity
import com.agritrack.field.data.local.entity.SyncStatus
import com.agritrack.field.data.remote.SyncApiService
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase55KRemediationTest {

    private class ThreadSafeFakeAuthStore(
        initialSession: StoredAuthSession?
    ) : AuthSessionStore {
        @Volatile
        private var session: StoredAuthSession? = initialSession

        @Volatile
        private var notice: ReauthNoticeState? = null

        val saveCount = AtomicInteger(0)
        val reauthCount = AtomicInteger(0)

        override fun saveSession(
            employeeId: String,
            deviceId: String,
            accessToken: String,
            expiresAtIso: String,
            refreshToken: String
        ) {
            saveCount.incrementAndGet()
            val exp = runCatching { Instant.parse(expiresAtIso).toEpochMilli() }.getOrElse { 0L }
            session = StoredAuthSession(employeeId, deviceId, accessToken, exp, refreshToken)
            notice = null
        }

        override fun getSession(): StoredAuthSession? = session

        override fun markReauthRequired(employeeId: String, deviceId: String, reason: String) {
            reauthCount.incrementAndGet()
            session = null
            notice = ReauthNoticeState(employeeId, deviceId, reason)
        }

        override fun getReauthNotice(): ReauthNoticeState? = notice

        override fun clear() {
            session = null
            notice = null
        }
    }

    /**
     * Controlled in-memory SharedPreferences whose `.commit()` result can be flipped to `false`
     * to verify K-04 persistence-failure handling without altering persisted state.
     */
    private class ControllableSharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        val failCommits = AtomicBoolean(false)

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.let { LinkedHashSet(it) } ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) pending[key] = values?.let { LinkedHashSet(it) }
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) removals.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                if (failCommits.get()) {
                    return false
                }
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }

    private lateinit var context: Context
    private lateinit var db: AgriTrackDatabase
    private lateinit var server: MockWebServer
    private lateinit var apiService: SyncApiService
    private lateinit var cooldownStore: SharedPreferencesSyncCooldownStore
    private lateinit var authStore: ThreadSafeFakeAuthStore
    private val nowClock = AtomicLong(Instant.parse("2026-12-21T12:00:00Z").toEpochMilli())

    private val empId = "EMP-55K"
    private val otherEmpId = "EMP-55K-OTHER"
    private val devId = "DEV-55K-1"
    private val devId2 = "DEV-55K-2"
    private val devId3 = "DEV-55K-3"

    @Before
    fun setup() {
        SyncCoordinator.clearAllForTest()
        context = ApplicationProvider.getApplicationContext()
        cooldownStore = SharedPreferencesSyncCooldownStore(context)
        clearPrefs()
        db = Room.inMemoryDatabaseBuilder(context, AgriTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        apiService = SyncApiService.create(server.url("/").toString())
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "tok-valid", nowClock.get() + 3_600_000L, "rt-initial")
        )
    }

    @After
    fun tearDown() {
        clearPrefs()
        SyncCoordinator.clearAllForTest()
        server.shutdown()
        db.close()
    }

    private fun clearPrefs() {
        listOf(empId, otherEmpId).forEach { id ->
            cooldownStore.clearCooldown(id)
            cooldownStore.clearRefreshFailureCount(id)
            cooldownStore.pruneObsoleteRetryCounts(id, emptySet(), emptySet())
        }
    }

    private fun buildWorker(
        employeeId: String = empId,
        inputDeviceId: String = devId,
        store: AuthSessionStore = authStore,
        forceUserRecovery: Boolean = false,
        cooldownStoreOverride: SyncCooldownStore = cooldownStore,
        delayedRetrySchedulerOverride: ((String, String, Long) -> Boolean)? = null
    ): SyncWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker = SyncWorker(
                appContext = appContext,
                params = workerParameters,
                apiServiceOverride = apiService,
                databaseOverride = db,
                authStoreOverride = store,
                partialAckEnabledOverride = false,
                clockMs = { nowClock.get() },
                cooldownStoreOverride = cooldownStoreOverride,
                delayedRetrySchedulerOverride = delayedRetrySchedulerOverride
            )
        }
        return TestListenableWorkerBuilder<SyncWorker>(context)
            .setWorkerFactory(factory)
            .setInputData(
                workDataOf(
                    SyncWorker.KEY_EMPLOYEE_ID to employeeId,
                    SyncWorker.KEY_DEVICE_ID to inputDeviceId,
                    SyncWorker.KEY_FORCE_USER_RECOVERY to forceUserRecovery
                )
            )
            .build()
    }

    private suspend fun insertRecord(
        id: String,
        employeeId: String = empId,
        deviceId: String = devId,
        status: SyncStatus = SyncStatus.PENDING,
        offsetIdx: Int = 0
    ) {
        db.trackingDao().insertLocationRecord(
            LocationRecordEntity(
                recordId = id,
                sessionId = "sess-55k",
                employeeId = employeeId,
                deviceId = deviceId,
                latitude = 15.5 + offsetIdx * 0.001,
                longitude = 32.5 + offsetIdx * 0.001,
                capturedAtIso = "2026-12-21T11:0${offsetIdx % 10}:00Z",
                capturedAtEpochMs = nowClock.get() - (10 - offsetIdx) * 60_000L,
                dateStr = "2026-12-21",
                hour = 11,
                minute = offsetIdx % 60,
                second = 0,
                accuracyMeters = 5f,
                provider = "fused",
                batteryLevel = 80,
                syncStatus = status
            )
        )
    }

    private suspend fun insertSessionEvent(
        eventId: String,
        eventType: String,
        sessionId: String = "sess-55k",
        employeeId: String = empId,
        deviceId: String = devId,
        status: SyncStatus = SyncStatus.PENDING
    ) {
        db.trackingDao().insertSessionEvent(
            SessionEventOutboxEntity(
                eventId = eventId,
                sessionId = sessionId,
                employeeId = employeeId,
                deviceId = deviceId,
                eventType = eventType,
                occurredAtIso = "2026-12-21T11:30:00Z",
                occurredAtEpochMs = nowClock.get() - 30 * 60_000L,
                sessionStartedAtIso = "2026-12-21T10:00:00Z",
                syncStatus = status
            )
        )
    }

    private fun legacyAck(batchId: String, acceptedIds: List<String>): String {
        val acc = acceptedIds.joinToString(",") { "\"$it\"" }
        return """
            {
              "batchId": "$batchId",
              "serverReceivedAt": "2026-12-21T12:00:00Z",
              "acceptedIds": [$acc],
              "duplicateIds": [],
              "totalPersistedForEmployee": ${acceptedIds.size}
            }
        """.trimIndent()
    }

    // --- K-01: Unit Override Signatures & Contract ---

    @Test
    fun `K01 all Unit overrides persist and clear state cleanly`() {
        val until = nowClock.get() + 60_000L
        cooldownStore.setCooldownUntilMs(empId, until)
        assertEquals(until, cooldownStore.getCooldownUntilMs(empId))

        cooldownStore.clearCooldownIfAtMost(empId, until - 1L)
        assertEquals(until, cooldownStore.getCooldownUntilMs(empId))

        cooldownStore.clampCooldownAtMost(empId, until - 10_000L)
        assertEquals(until - 10_000L, cooldownStore.getCooldownUntilMs(empId))

        cooldownStore.clearCooldown(empId)
        assertNull(cooldownStore.getCooldownUntilMs(empId))

        cooldownStore.incrementRefreshFailureCount(empId)
        assertEquals(1, cooldownStore.getRefreshFailureCount(empId))
        cooldownStore.clearRefreshFailureCount(empId)
        assertEquals(0, cooldownStore.getRefreshFailureCount(empId))

        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u1", RetryFailureCategory.PROTOCOL, 2)
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u1", RetryFailureCategory.PROTOCOL))

        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u1", RetryFailureCategory.PROTOCOL, 0)
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u1", RetryFailureCategory.PROTOCOL))
    }

    // --- K-02: Orphaned Configuration Recovery ---

    @Test
    fun `K02 orphaned BLOCKED_CONFIGURATION without queueState clears only affected entity counters`() = runBlocking {
        insertRecord("rec-orphan", deviceId = devId, status = SyncStatus.BLOCKED_CONFIGURATION, offsetIdx = 0)
        insertRecord("rec-unrelated", deviceId = devId, status = SyncStatus.RETRYABLE_FAILED, offsetIdx = 1)
        insertRecord("rec-other-emp", employeeId = otherEmpId, deviceId = devId, status = SyncStatus.BLOCKED_CONFIGURATION, offsetIdx = 2)

        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-orphan", RetryFailureCategory.PROTOCOL, 3)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-orphan", RetryFailureCategory.SERVER_5XX, 5)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-orphan", RetryFailureCategory.UNCLASSIFIED_HTTP, 5)

        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-unrelated", RetryFailureCategory.PROTOCOL, 2)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-unrelated", RetryFailureCategory.SERVER_5XX, 4)
        cooldownStore.setRetryCount(otherEmpId, devId, RetryEntityType.LOCATION_RECORD, "rec-other-emp", RetryFailureCategory.SERVER_5XX, 5)

        assertNull(db.trackingDao().getSyncQueueState(empId))

        // First server attempt returns 503: recovered orphan must retry (count=1), NOT immediately re-pause at 6
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Temp"}""")
        }

        val result = buildWorker(forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertNull(db.trackingDao().getSyncQueueState(empId))

        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-orphan", RetryFailureCategory.PROTOCOL))
        assertEquals(1, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-orphan", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-orphan", RetryFailureCategory.UNCLASSIFIED_HTTP))

        // Unrelated record keeps PROTOCOL untouched (5xx incremented from 4 -> 5 by the 503 batch response)
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-unrelated", RetryFailureCategory.PROTOCOL))
        assertEquals(5, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-unrelated", RetryFailureCategory.SERVER_5XX))

        // Other employee completely untouched
        assertEquals(5, cooldownStore.getRetryCount(otherEmpId, devId, RetryEntityType.LOCATION_RECORD, "rec-other-emp", RetryFailureCategory.SERVER_5XX))
    }

    @Test
    fun `K02 orphaned BLOCKED_CONFIGURATION under PAUSE_NONE clears affected event and record only`() = runBlocking {
        insertRecord("rec-pnone-orphan", deviceId = devId, status = SyncStatus.BLOCKED_CONFIGURATION)
        insertSessionEvent("evt-pnone-orphan", "STOP", deviceId = devId, status = SyncStatus.BLOCKED_CONFIGURATION)
        insertSessionEvent("evt-pnone-live", "STOP", sessionId = "sess-other", deviceId = devId, status = SyncStatus.RETRYABLE_FAILED)

        db.trackingDao().upsertSyncQueueState(
            SyncQueueStateEntity(employeeId = empId, pauseType = SyncQueueStateEntity.PAUSE_NONE, errorCode = null)
        )
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-pnone-orphan", RetryFailureCategory.PROTOCOL, 3)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-pnone-orphan", RetryFailureCategory.UNCLASSIFIED_HTTP, 5)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-pnone-live", RetryFailureCategory.PROTOCOL, 2)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/sync/batch" -> {
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        val batchId = body.get("batchId").asString
                        val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                        MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                    }
                    "/api/sessions/stop" -> MockResponse().setResponseCode(503).setBody("""{"error":"Temp"}""")
                    else -> MockResponse().setResponseCode(404)
                }
        }

        val result = buildWorker(forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-pnone-orphan", RetryFailureCategory.PROTOCOL))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-pnone-orphan", RetryFailureCategory.UNCLASSIFIED_HTTP))
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-pnone-live", RetryFailureCategory.PROTOCOL))
    }

    @Test
    fun `K02 orphaned recovery after device reassignment clears capture and active devices without touching third device`() = runBlocking {
        insertRecord("rec-reassign", deviceId = devId, status = SyncStatus.BLOCKED_CONFIGURATION)
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId2, "tok-d2", nowClock.get() + 3_600_000L, "rt-d2")
        )
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-reassign", RetryFailureCategory.PROTOCOL, 3)
        cooldownStore.setRetryCount(empId, devId2, RetryEntityType.LOCATION_RECORD, "rec-reassign", RetryFailureCategory.SERVER_5XX, 5)
        cooldownStore.setRetryCount(empId, devId3, RetryEntityType.LOCATION_RECORD, "rec-reassign", RetryFailureCategory.UNCLASSIFIED_HTTP, 4)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Temp"}""")
        }

        val result = buildWorker(inputDeviceId = devId2, forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-reassign", RetryFailureCategory.PROTOCOL))
        assertEquals(1, cooldownStore.getRetryCount(empId, devId2, RetryEntityType.LOCATION_RECORD, "rec-reassign", RetryFailureCategory.SERVER_5XX))
        // Third unrelated device untouched
        assertEquals(4, cooldownStore.getRetryCount(empId, devId3, RetryEntityType.LOCATION_RECORD, "rec-reassign", RetryFailureCategory.UNCLASSIFIED_HTTP))
    }

    // --- K-03: Stale Refresh HTTP 429 ---

    @Test
    fun `K03 stale refresh HTTP 429 after logout writes no cooldown and schedules no retry`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-old")
        )
        insertRecord("rec-rf429-logout")
        val scheduledCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.clear()
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse()
                    .setResponseCode(429)
                    .setHeader("Retry-After", "120")
                    .setBody("""{"code":"RATE_LIMITED"}""")
            }
        }

        val result = buildWorker(
            delayedRetrySchedulerOverride = { _, _, _ ->
                scheduledCount.incrementAndGet()
                true
            }
        ).doWork()

        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(0, scheduledCount.get())
        assertNull(cooldownStore.getCooldownUntilMs(empId))
        assertEquals(0L, SyncCoordinator.remainingRateLimitDelayMs(empId, nowClock.get(), cooldownStore))
        assertNull(db.trackingDao().getSyncQueueState(empId))
    }

    @Test
    fun `K03 stale refresh HTTP 429 after newer login writes no cooldown and schedules no retry`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-old")
        )
        insertRecord("rec-rf429-relogin")
        val scheduledCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.saveSession(empId, devId2, "new-tok", "2026-12-21T16:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse()
                    .setResponseCode(429)
                    .setHeader("Retry-After", "120")
                    .setBody("""{"code":"RATE_LIMITED"}""")
            }
        }

        val result = buildWorker(
            delayedRetrySchedulerOverride = { _, _, _ ->
                scheduledCount.incrementAndGet()
                true
            }
        ).doWork()

        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(0, scheduledCount.get())
        assertNull(cooldownStore.getCooldownUntilMs(empId))
        assertEquals("new-rt", authStore.getSession()?.refreshToken)
        assertEquals(devId2, authStore.getSession()?.deviceId)
        assertNull(db.trackingDao().getSyncQueueState(empId))
    }

    @Test
    fun `K03 current session refresh HTTP 429 records cooldown and schedules retry`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-cur")
        )
        insertRecord("rec-rf429-cur")
        val scheduledCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(429)
                    .setHeader("Retry-After", "90")
                    .setBody("""{"code":"RATE_LIMITED"}""")
        }

        val result = buildWorker(
            delayedRetrySchedulerOverride = { emp, dev, delay ->
                assertEquals(empId, emp)
                assertEquals(devId, dev)
                assertEquals(90_000L, delay)
                scheduledCount.incrementAndGet()
                true
            }
        ).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, scheduledCount.get())
        assertEquals(nowClock.get() + 90_000L, cooldownStore.getCooldownUntilMs(empId))
    }

    // --- K-04: SharedPreferences Commit Failure Handling ---

    @Test
    fun `K04 commit failure never reports unpersisted increment prune or clear as durable success`() {
        val prefs = ControllableSharedPreferences()
        val store = SharedPreferencesSyncCooldownStore(prefs)

        assertTrue(store.trySetCooldownUntilMs(empId, nowClock.get() + 60_000L))
        assertTrue(store.trySetRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-f1", RetryFailureCategory.SERVER_5XX, 2))
        assertEquals(1, store.incrementRefreshFailureCount(empId))

        // Flip disk writes to fail
        prefs.failCommits.set(true)

        assertFalse(store.trySetCooldownUntilMs(empId, nowClock.get() + 180_000L))
        assertEquals(nowClock.get() + 60_000L, store.getCooldownUntilMs(empId))

        assertFalse(store.tryClearCooldown(empId))
        assertEquals(nowClock.get() + 60_000L, store.getCooldownUntilMs(empId))

        assertEquals(2, store.incrementRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-f1", RetryFailureCategory.SERVER_5XX))
        assertEquals(2, store.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-f1", RetryFailureCategory.SERVER_5XX))

        assertEquals(1, store.incrementRefreshFailureCount(empId))
        assertEquals(1, store.getRefreshFailureCount(empId))

        assertEquals(0, store.pruneObsoleteRetryCounts(empId, emptySet(), emptySet()))
        assertEquals(1, store.retryKeyCountForEmployee(empId))

        assertFalse(store.tryClearRetryCountsForEntities(empId, RetryEntityType.LOCATION_RECORD, listOf("rec-f1")))
        assertEquals(2, store.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-f1", RetryFailureCategory.SERVER_5XX))
    }

    @Test
    fun `K04 failed recovery clear keeps Room rows BLOCKED_CONFIGURATION and returns retry`() = runBlocking {
        val prefs = ControllableSharedPreferences()
        val store = SharedPreferencesSyncCooldownStore(prefs)
        insertRecord("rec-k04-rec", status = SyncStatus.BLOCKED_CONFIGURATION)
        store.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-k04-rec", RetryFailureCategory.SERVER_5XX, 5)

        prefs.failCommits.set(true)
        val result = buildWorker(forceUserRecovery = true, cooldownStoreOverride = store).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(
            SyncStatus.BLOCKED_CONFIGURATION,
            db.trackingDao().getAllLocationRecordsForEmployee(empId).single().syncStatus
        )
        assertEquals(5, store.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-k04-rec", RetryFailureCategory.SERVER_5XX))
    }

    @Test
    fun `K04 failed cooldown clamp keeps bounded delay without contradicting disk state`() {
        val prefs = ControllableSharedPreferences()
        val store = SharedPreferencesSyncCooldownStore(prefs)
        val hugeFuture = nowClock.get() + RetryAfterParser.MAX_DELAY_MS + 600_000L

        assertTrue(SyncCoordinator.recordRateLimitCooldown(empId, hugeFuture, store))
        prefs.failCommits.set(true)

        val remaining = SyncCoordinator.remainingRateLimitDelayMs(empId, nowClock.get(), store)
        assertEquals(RetryAfterParser.MAX_DELAY_MS, remaining)
        // Disk still holds hugeFuture because commit failed
        assertEquals(hugeFuture, store.getCooldownUntilMs(empId))
    }

    @Test
    fun `K04 failed cooldown clear on expiry retains consistency until disk recovers`() {
        val prefs = ControllableSharedPreferences()
        val store = SharedPreferencesSyncCooldownStore(prefs)
        val expiry = nowClock.get() - 1_000L

        assertTrue(SyncCoordinator.recordRateLimitCooldown(empId, expiry, store))
        prefs.failCommits.set(true)

        assertEquals(0L, SyncCoordinator.remainingRateLimitDelayMs(empId, nowClock.get(), store))
        assertEquals(expiry, store.getCooldownUntilMs(empId))

        prefs.failCommits.set(false)
        assertEquals(0L, SyncCoordinator.remainingRateLimitDelayMs(empId, nowClock.get(), store))
        assertNull(store.getCooldownUntilMs(empId))
    }

    @Test
    fun `K04 failed rate-limit cooldown commit falls back to Result retry even when scheduler succeeds`() = runBlocking {
        val prefs = ControllableSharedPreferences()
        val store = SharedPreferencesSyncCooldownStore(prefs)
        insertRecord("rec-k04-429")
        prefs.failCommits.set(true)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
        }

        val result = buildWorker(
            cooldownStoreOverride = store,
            delayedRetrySchedulerOverride = { _, _, _ -> true }
        ).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertNull(store.getCooldownUntilMs(empId))
    }

    // --- K-05: Integer Overflow Saturation ---

    @Test
    fun `K05 retry and refresh counters saturate at Int MAX_VALUE`() {
        cooldownStore.setRetryCount(
            empId, devId, RetryEntityType.LOCATION_RECORD, "rec-sat", RetryFailureCategory.SERVER_5XX, Int.MAX_VALUE - 1
        )
        assertEquals(
            Int.MAX_VALUE,
            cooldownStore.incrementRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-sat", RetryFailureCategory.SERVER_5XX)
        )
        assertEquals(
            Int.MAX_VALUE,
            cooldownStore.incrementRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-sat", RetryFailureCategory.SERVER_5XX)
        )
        assertEquals(
            Int.MAX_VALUE,
            cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-sat", RetryFailureCategory.SERVER_5XX)
        )

        val prefs = ControllableSharedPreferences()
        val store = SharedPreferencesSyncCooldownStore(prefs)
        prefs.edit().putInt("refresh_5xx_count_$empId", Int.MAX_VALUE - 1).commit()
        assertEquals(Int.MAX_VALUE, store.incrementRefreshFailureCount(empId))
        assertEquals(Int.MAX_VALUE, store.incrementRefreshFailureCount(empId))
        assertEquals(Int.MAX_VALUE, store.getRefreshFailureCount(empId))
    }

    // --- J-07: Additional Regression Tests ---

    @Test
    fun `J07 stale refresh empty HTTP 200 after newer login does not pause queue`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-old")
        )
        insertRecord("rec-rf-empty-200")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.saveSession(empId, devId, "new-tok", "2026-12-21T16:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(200).setBody("")
            }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals("new-rt", authStore.getSession()?.refreshToken)
    }

    @Test
    fun `J07 stale refresh malformed HTTP 200 after newer login does not pause queue`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-old")
        )
        insertRecord("rec-rf-malformed-200")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.saveSession(empId, devId, "new-tok", "2026-12-21T16:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(200).setBody("""{"token":"  ","refreshToken":null,"expiresAt":"bad"}""")
            }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals("new-rt", authStore.getSession()?.refreshToken)
    }

    @Test
    fun `J07 session event outbox START and STOP mismatch keep independent category budgets`() = runBlocking {
        insertSessionEvent("evt-start-iso", "START", sessionId = "sess-start")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"sessionId":"wrong-start"}""")
        }
        repeat(2) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-start-iso", RetryFailureCategory.PROTOCOL))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }
        repeat(4) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-start-iso", RetryFailureCategory.SERVER_5XX))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(418).setBody("""{"error":"Odd"}""")
        }
        repeat(4) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-start-iso", RetryFailureCategory.UNCLASSIFIED_HTTP))
        assertNull(db.trackingDao().getSyncQueueState(empId))

        // 3rd protocol failure pauses specifically on SESSION_START_ID_MISMATCH
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"sessionId":"wrong-start"}""")
        }
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        assertEquals("SESSION_START_ID_MISMATCH", db.trackingDao().getSyncQueueState(empId)?.errorCode)

        // Reset queue and mark START synced so STOP event can be tested independently
        db.trackingDao().markSessionEventSynced("evt-start-iso", "2026-12-21T12:00:00Z")
        db.trackingDao().unblockConfigurationQueue(empId)
        insertSessionEvent("evt-stop-iso", "STOP", sessionId = "sess-stop")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"found":true,"sessionId":"wrong-stop","status":"completed"}""")
        }
        repeat(2) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-stop-iso", RetryFailureCategory.PROTOCOL))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }
        repeat(4) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-stop-iso", RetryFailureCategory.SERVER_5XX))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(418).setBody("""{"error":"Odd"}""")
        }
        repeat(4) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-stop-iso", RetryFailureCategory.UNCLASSIFIED_HTTP))
        val stopQueueState = db.trackingDao().getSyncQueueState(empId)
        assertNotNull(stopQueueState)
        assertEquals(SyncQueueStateEntity.PAUSE_NONE, stopQueueState?.pauseType)
        assertNull(stopQueueState?.errorCode)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"found":true,"sessionId":"wrong-stop","status":"completed"}""")
        }
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        assertEquals("SESSION_STOP_ID_MISMATCH", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    @Test
    fun `J07 omitted ACK IDs use independent PROTOCOL counter from 5xx and 418`() = runBlocking {
        insertRecord("rec-ack-ok", offsetIdx = 0)
        insertRecord("rec-ack-omit", offsetIdx = 1)

        // Seed 5xx=4 and unclassified=4 on the record that will be omitted
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-ack-omit", RetryFailureCategory.SERVER_5XX, 4)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-ack-omit", RetryFailureCategory.UNCLASSIFIED_HTTP, 4)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val sentIds = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                val ackIds = if ("rec-ack-ok" in sentIds) listOf("rec-ack-ok") else emptyList()
                return MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ackIds))
            }
        }

        // First two omissions retry without pausing (PROTOCOL=1, 2)
        repeat(2) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-ack-omit", RetryFailureCategory.PROTOCOL))
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-ack-omit", RetryFailureCategory.SERVER_5XX))
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-ack-omit", RetryFailureCategory.UNCLASSIFIED_HTTP))
        assertNull(db.trackingDao().getSyncQueueState(empId))

        // Third omission pauses specifically on ACK_INCOMPLETE_EXHAUSTED
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        assertEquals("ACK_INCOMPLETE_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
        assertEquals(3, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-ack-omit", RetryFailureCategory.PROTOCOL))
    }

    @Test
    fun `J07 INVALID_RECORD and SESSION_INVALID permanent failures clear isolated retry counters`() = runBlocking {
        insertRecord("rec-invalid-single")
        insertSessionEvent("evt-session-invalid", "STOP")
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-invalid-single", RetryFailureCategory.SERVER_5XX, 3)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-session-invalid", RetryFailureCategory.PROTOCOL, 2)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/sync/batch" -> MockResponse().setResponseCode(400).setBody("""{"code":"INVALID_RECORD"}""")
                    "/api/sessions/stop" -> MockResponse().setResponseCode(400).setBody("""{"code":"SESSION_INVALID"}""")
                    else -> MockResponse().setResponseCode(404)
                }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(SyncStatus.PERMANENT_FAILED, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().syncStatus)
        assertEquals(SyncStatus.PERMANENT_FAILED, db.trackingDao().getSessionEventById("evt-session-invalid")?.syncStatus)
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-invalid-single", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-session-invalid", RetryFailureCategory.PROTOCOL))
    }

    @Test
    fun `J07 device reassignment keeps separate counters per deviceId and SYNCED clears across devices`() = runBlocking {
        insertRecord("rec-dev-swap", deviceId = devId)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-dev-swap", RetryFailureCategory.SERVER_5XX, 4)

        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId2, "tok-d2", nowClock.get() + 3_600_000L, "rt-d2")
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Temp"}""")
        }

        // First retry on DEV-55K-2 starts independently at 1 without touching DEV-55K-1's count of 4
        assertEquals(ListenableWorker.Result.retry(), buildWorker(inputDeviceId = devId2).doWork())
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-dev-swap", RetryFailureCategory.SERVER_5XX))
        assertEquals(1, cooldownStore.getRetryCount(empId, devId2, RetryEntityType.LOCATION_RECORD, "rec-dev-swap", RetryFailureCategory.SERVER_5XX))

        // Once synced, counters for BOTH devices are cleared
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                return MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
            }
        }
        assertEquals(ListenableWorker.Result.success(), buildWorker(inputDeviceId = devId2).doWork())
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-dev-swap", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId2, RetryEntityType.LOCATION_RECORD, "rec-dev-swap", RetryFailureCategory.SERVER_5XX))
    }

    @Test
    fun `J07 encodeSegment is collision resistant across delimiters underscores unicode emojis and empty strings`() {
        val keyA = SharedPreferencesSyncCooldownStore.retryKeyFor(
            "emp|1", "dev", RetryEntityType.LOCATION_RECORD, "rec", RetryFailureCategory.PROTOCOL
        )
        val keyB = SharedPreferencesSyncCooldownStore.retryKeyFor(
            "emp", "1|dev", RetryEntityType.LOCATION_RECORD, "rec", RetryFailureCategory.PROTOCOL
        )
        assertNotEquals(keyA, keyB)
        assertEquals(6, keyA.split('|').size)
        assertEquals(6, keyB.split('|').size)

        val rawSamples = listOf("", "|", "_", "_7C", "a_b", "a|b", "مزرعة", "🌾", "EMP\u00001")
        val encoded = rawSamples.map { SharedPreferencesSyncCooldownStore.encodeSegment(it) }
        assertEquals(rawSamples.size, encoded.toSet().size)
        encoded.forEach { assertFalse("Encoded segment must never contain delimiter", it.contains('|')) }
    }
}
