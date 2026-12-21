package com.agritrack.field.sync

import android.content.Context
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
import com.agritrack.field.data.remote.BatchSyncPayloadDto
import com.agritrack.field.data.remote.LocationUploadDto
import com.agritrack.field.data.remote.SyncApiService
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase55ERemediationTest {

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

    private class FakeCooldownStore : SyncCooldownStore {
        private val map = ConcurrentHashMap<String, Long>()
        private val refreshFailures = ConcurrentHashMap<String, Int>()
        private val retryCounts = ConcurrentHashMap<String, Int>()

        override fun getCooldownUntilMs(employeeId: String): Long? = map[employeeId]

        override fun setCooldownUntilMs(employeeId: String, untilEpochMs: Long) {
            map.compute(employeeId) { _, existing ->
                if (existing == null || untilEpochMs > existing) untilEpochMs else existing
            }
        }

        override fun clearCooldown(employeeId: String) {
            map.remove(employeeId)
        }

        override fun clearCooldownIfAtMost(employeeId: String, maxUntilEpochMs: Long) {
            map.computeIfPresent(employeeId) { _, existing ->
                if (existing <= maxUntilEpochMs) null else existing
            }
        }

        override fun clampCooldownAtMost(employeeId: String, maxAllowedUntilEpochMs: Long) {
            if (maxAllowedUntilEpochMs <= 0L) return
            map.computeIfPresent(employeeId) { _, existing ->
                if (existing > maxAllowedUntilEpochMs) maxAllowedUntilEpochMs else existing
            }
        }

        override fun getRefreshFailureCount(employeeId: String): Int = refreshFailures[employeeId] ?: 0

        override fun incrementRefreshFailureCount(employeeId: String): Int =
            refreshFailures.compute(employeeId) { _, existing ->
                SharedPreferencesSyncCooldownStore.saturatingIncrement(existing ?: 0)
            } ?: 1

        override fun clearRefreshFailureCount(employeeId: String) {
            refreshFailures.remove(employeeId)
        }

        override fun getRetryCount(
            employeeId: String,
            deviceId: String,
            entityType: RetryEntityType,
            entityId: String,
            category: RetryFailureCategory
        ): Int = retryCounts[SharedPreferencesSyncCooldownStore.retryKeyFor(employeeId, deviceId, entityType, entityId, category)] ?: 0

        override fun setRetryCount(
            employeeId: String,
            deviceId: String,
            entityType: RetryEntityType,
            entityId: String,
            category: RetryFailureCategory,
            count: Int
        ) {
            val key = SharedPreferencesSyncCooldownStore.retryKeyFor(employeeId, deviceId, entityType, entityId, category)
            if (count <= 0) retryCounts.remove(key) else retryCounts[key] = count
        }

        override fun incrementRetryCount(
            employeeId: String,
            deviceId: String,
            entityType: RetryEntityType,
            entityId: String,
            category: RetryFailureCategory
        ): Int {
            val key = SharedPreferencesSyncCooldownStore.retryKeyFor(employeeId, deviceId, entityType, entityId, category)
            return retryCounts.compute(key) { _, existing ->
                SharedPreferencesSyncCooldownStore.saturatingIncrement(existing ?: 0)
            } ?: 1
        }

        override fun clearRetryCountsForEntities(
            employeeId: String,
            entityType: RetryEntityType,
            entityIds: Collection<String>,
            categories: Set<RetryFailureCategory>,
            deviceId: String?
        ) {
            if (entityIds.isEmpty() || categories.isEmpty()) return
            val empPrefix = SharedPreferencesSyncCooldownStore.employeeRetryPrefix(employeeId)
            val targetIds = entityIds.mapTo(HashSet()) { SharedPreferencesSyncCooldownStore.encodeSegment(it) }
            val targetCats = categories.mapTo(HashSet()) { it.storageKey }
            val encodedDev = deviceId?.let { SharedPreferencesSyncCooldownStore.encodeSegment(it) }
            retryCounts.keys.removeIf { key ->
                if (!key.startsWith(empPrefix)) return@removeIf false
                val parts = key.split('|')
                parts.size == 6 &&
                    (encodedDev == null || parts[2] == encodedDev) &&
                    parts[3] == entityType.storageKey &&
                    parts[4] in targetIds &&
                    parts[5] in targetCats
            }
        }

        override fun retryKeyCountForEmployee(employeeId: String): Int {
            val empPrefix = SharedPreferencesSyncCooldownStore.employeeRetryPrefix(employeeId)
            return retryCounts.keys.count { it.startsWith(empPrefix) }
        }

        override fun pruneObsoleteRetryCounts(
            employeeId: String,
            liveRecordIds: Set<String>,
            liveEventIds: Set<String>
        ): Int {
            val empPrefix = SharedPreferencesSyncCooldownStore.employeeRetryPrefix(employeeId)
            val encRec = liveRecordIds.mapTo(HashSet()) { SharedPreferencesSyncCooldownStore.encodeSegment(it) }
            val encEvt = liveEventIds.mapTo(HashSet()) { SharedPreferencesSyncCooldownStore.encodeSegment(it) }
            var removed = 0
            retryCounts.keys.removeIf { key ->
                if (!key.startsWith(empPrefix)) return@removeIf false
                val parts = key.split('|')
                val keep = parts.size == 6 && when (parts[3]) {
                    RetryEntityType.LOCATION_RECORD.storageKey -> parts[4] in encRec
                    RetryEntityType.SESSION_EVENT.storageKey -> parts[4] in encEvt
                    else -> false
                }
                if (!keep) removed++
                !keep
            }
            return removed
        }
    }

    private lateinit var context: Context
    private lateinit var db: AgriTrackDatabase
    private lateinit var server: MockWebServer
    private lateinit var apiService: SyncApiService
    private lateinit var cooldownStore: FakeCooldownStore
    private val nowClock = AtomicLong(Instant.parse("2026-12-21T10:00:00Z").toEpochMilli())

    @Before
    fun setup() {
        SyncCoordinator.clearAllForTest()
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AgriTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        apiService = SyncApiService.create(server.url("/").toString())
        cooldownStore = FakeCooldownStore()
    }

    @After
    fun tearDown() {
        SyncCoordinator.clearAllForTest()
        server.shutdown()
        db.close()
    }

    private fun buildWorker(
        employeeId: String = "EMP-001",
        inputDeviceId: String = "DEV-001",
        authStore: AuthSessionStore,
        forceUserRecovery: Boolean = false,
        onRateLimitDelayMs: ((Long) -> Unit)? = null,
        cooldownStoreOverride: SyncCooldownStore = cooldownStore,
        delayedRetrySchedulerOverride: ((String, String, Long) -> Boolean)? = null
    ): SyncWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker {
                return SyncWorker(
                    appContext = appContext,
                    params = workerParameters,
                    apiServiceOverride = apiService,
                    databaseOverride = db,
                    authStoreOverride = authStore,
                    partialAckEnabledOverride = false,
                    clockMs = { nowClock.get() },
                    onRateLimitDelayMs = onRateLimitDelayMs,
                    cooldownStoreOverride = cooldownStoreOverride,
                    delayedRetrySchedulerOverride = delayedRetrySchedulerOverride
                )
            }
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

    private suspend fun insertRecords(
        employeeId: String = "EMP-001",
        deviceId: String = "DEV-001",
        vararg ids: String,
        provider: String = "fused",
        retryCount: Int = 0
    ) {
        val dao = db.trackingDao()
        ids.forEachIndexed { idx, id ->
            dao.insertLocationRecord(
                LocationRecordEntity(
                    recordId = id,
                    sessionId = "sess-1",
                    employeeId = employeeId,
                    deviceId = deviceId,
                    latitude = 15.5 + idx * 0.001,
                    longitude = 32.5 + idx * 0.001,
                    capturedAtIso = "2026-12-21T09:0${idx}:00Z",
                    capturedAtEpochMs = nowClock.get() - (ids.size - idx) * 60_000L,
                    dateStr = "2026-12-21",
                    hour = 9,
                    minute = idx,
                    second = 0,
                    accuracyMeters = 5f,
                    provider = provider,
                    batteryLevel = 88,
                    syncStatus = SyncStatus.PENDING,
                    retryCount = retryCount
                )
            )
        }
    }

    private suspend fun insertStopEvent(
        eventId: String = "evt-stop-1",
        sessionId: String = "sess-1",
        employeeId: String = "EMP-001",
        deviceId: String = "DEV-001",
        startedAtIso: String = "2026-12-21T08:00:00Z",
        syncStatus: SyncStatus = SyncStatus.PENDING,
        retryCount: Int = 0
    ) {
        db.trackingDao().insertSessionEvent(
            SessionEventOutboxEntity(
                eventId = eventId,
                sessionId = sessionId,
                employeeId = employeeId,
                deviceId = deviceId,
                eventType = "STOP",
                occurredAtIso = "2026-12-21T09:30:00Z",
                occurredAtEpochMs = nowClock.get() - 30 * 60_000L,
                sessionStartedAtIso = startedAtIso,
                syncStatus = syncStatus,
                retryCount = retryCount
            )
        )
    }

    private fun legacyAck(batchId: String, acceptedIds: List<String>): String {
        val acc = acceptedIds.joinToString(",") { "\"$it\"" }
        return """
            {
              "batchId": "$batchId",
              "serverReceivedAt": "2026-12-21T10:00:00Z",
              "acceptedIds": [$acc],
              "duplicateIds": [],
              "totalPersistedForEmployee": ${acceptedIds.size}
            }
        """.trimIndent()
    }

    // --- D-1 & D-2: Session Stop Recovery ---

    @Test
    fun `D1 session stop found false without closure evidence sets PAUSE_CONFIGURATION and recovers on forceUserRecovery`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(startedAtIso = "2026-12-21T08:00:00Z")

        val attempt = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (attempt.incrementAndGet() == 1) {
                    MockResponse().setResponseCode(200).setBody("""{"found":false,"sessionId":"sess-1"}""")
                } else {
                    MockResponse().setResponseCode(200).setBody(
                        """{"found":true,"sessionId":"sess-1","status":"completed","endedAt":"2026-12-21T09:30:00Z"}"""
                    )
                }
            }
        }

        val first = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), first)
        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, state?.pauseType)
        assertEquals("SESSION_STOP_UNCONFIRMED", state?.errorCode)
        assertEquals(1, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())

        // Non-recovery worker short-circuits without hammering server
        val paused = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), paused)
        assertEquals(1, server.requestCount)

        // User recovery unblocks event and reconciles cleanly
        val recovered = buildWorker(authStore = store, forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.success(), recovered)
        assertEquals(2, server.requestCount)
        assertEquals(0, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())
    }

    @Test
    fun `D1 session stop found false without valid startedAtIso sets PAUSE_CONFIGURATION and recovers on forceUserRecovery`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(startedAtIso = "not-a-valid-iso")
        val attempt = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (attempt.incrementAndGet() <= 2) {
                    MockResponse().setResponseCode(200).setBody(
                        """{"found":false,"sessionId":"sess-1","status":"completed"}"""
                    )
                } else {
                    MockResponse().setResponseCode(200).setBody(
                        """{"found":true,"sessionId":"sess-1","status":"completed","endedAt":"2026-12-21T09:30:00Z"}"""
                    )
                }
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, state?.pauseType)
        assertEquals("SESSION_STOP_MISSING_STARTED_AT", state?.errorCode)
        assertEquals(1, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())

        // Re-running forceUserRecovery while backend still reports found=false re-pauses safely
        val stillPaused = buildWorker(authStore = store, forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), stillPaused)
        assertEquals("SESSION_STOP_MISSING_STARTED_AT", db.trackingDao().getSyncQueueState("EMP-001")?.errorCode)
        assertEquals(2, server.requestCount)

        // Once backend confirms found=true, forceUserRecovery unblocks and reconciles cleanly
        val recovered = buildWorker(authStore = store, forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.success(), recovered)
        assertEquals(3, server.requestCount)
        assertEquals(0, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())
    }

    @Test
    fun `D2 session stop found false with endedAt only reconciles as synced`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(startedAtIso = "2026-12-21T08:00:00Z")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":false,"sessionId":"sess-1","endedAt":"2026-12-21T09:30:00Z"}"""
                )
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(db.trackingDao().getUnsyncedSessionEvents("EMP-001").isEmpty())
    }

    @Test
    fun `D2 session stop sessionId mismatch retries up to cap then pauses as PAUSE_CONFIGURATION`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(retryCount = SyncWorker.MAX_PROTOCOL_RETRIES - 1)
        cooldownStore.setRetryCount(
            "EMP-001", "DEV-001", RetryEntityType.SESSION_EVENT, "evt-stop-1",
            RetryFailureCategory.PROTOCOL, SyncWorker.MAX_PROTOCOL_RETRIES - 1
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":true,"sessionId":"sess-different","status":"completed"}"""
                )
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, state?.pauseType)
        assertEquals("SESSION_STOP_ID_MISMATCH", state?.errorCode)
        assertEquals(1, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, db.trackingDao().getSessionEventById("evt-stop-1")?.retryCount)
    }

    @Test
    fun `D2 session stop missing found pauses as PAUSE_CONFIGURATION after MAX_PROTOCOL_RETRIES`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(retryCount = SyncWorker.MAX_PROTOCOL_RETRIES - 1)
        cooldownStore.setRetryCount(
            "EMP-001", "DEV-001", RetryEntityType.SESSION_EVENT, "evt-stop-1",
            RetryFailureCategory.PROTOCOL, SyncWorker.MAX_PROTOCOL_RETRIES - 1
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"sessionId":"sess-1"}""")
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals("SESSION_STOP_PROTOCOL_ERROR", db.trackingDao().getSyncQueueState("EMP-001")?.errorCode)
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, db.trackingDao().getSessionEventById("evt-stop-1")?.retryCount)
    }

    @Test
    fun `D1 orphaned BLOCKED_CONFIGURATION event without pause row recovers on forceUserRecovery`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(syncStatus = SyncStatus.BLOCKED_CONFIGURATION)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":true,"sessionId":"sess-1","status":"completed"}"""
                )
        }

        assertNull(db.trackingDao().getSyncQueueState("EMP-001"))
        val result = buildWorker(authStore = store, forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(0, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())
    }

    // --- D-4: Authentication Race Protection ---

    @Test
    fun `D4 old worker 401 arriving after new login does not clear newer session`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "old-tok", nowClock.get() + 3_600_000L, "old-rt")
        )
        insertRecords(ids = arrayOf("rec-1"))

        val attempt = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (attempt.incrementAndGet() == 1) {
                    // Simulate fresh user sign-in completing mid-flight while old batch request is in transit
                    store.saveSession("EMP-001", "DEV-001", "new-tok", "2026-12-21T14:00:00Z", "new-rt")
                    SyncCoordinator.bumpSessionGeneration("EMP-001")
                    MockResponse().setResponseCode(401).setBody("""{"code":"AUTH_REQUIRED"}""")
                } else {
                    assertEquals("Bearer new-tok", request.getHeader("Authorization"))
                    val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                    val batchId = body.get("batchId").asString
                    val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                    MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                }
            }
        }

        val result = buildWorker(authStore = store).doWork()
        // Worker detects newer session in refresh lock, reuses it, and never clears new-rt
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("new-rt", store.getSession()?.refreshToken)
        assertEquals("new-tok", store.getSession()?.accessToken)
        assertEquals(0, store.reauthCount.get())
        assertEquals(SyncStatus.SYNCED, db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single().syncStatus)
    }

    @Test
    fun `D4 old refresh 401 arriving after new login does not clear newer session`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-old-tok", nowClock.get() - 1_000L, "old-rt")
        )
        insertRecords(ids = arrayOf("rec-1"))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path == "/api/auth/refresh") {
                    store.saveSession("EMP-001", "DEV-001", "fresh-login-tok", "2026-12-21T15:00:00Z", "fresh-login-rt")
                    SyncCoordinator.bumpSessionGeneration("EMP-001")
                    MockResponse().setResponseCode(401).setBody("""{"code":"AUTH_REQUIRED"}""")
                } else {
                    MockResponse().setResponseCode(500)
                }
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(0, store.reauthCount.get())
        assertEquals("fresh-login-rt", store.getSession()?.refreshToken)
        assertNull(db.trackingDao().getSyncQueueState("EMP-001"))
    }

    @Test
    fun `D4 logout during refresh never resurrects cleared session`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-tok", nowClock.get() - 1_000L, "rt-v1")
        )
        insertRecords(ids = arrayOf("rec-1"))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                store.clear()
                SyncCoordinator.bumpSessionGeneration("EMP-001")
                return MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "token": "zombie-tok",
                      "refreshToken": "zombie-rt",
                      "employeeId": "EMP-001",
                      "deviceId": "DEV-001",
                      "expiresAt": "2026-12-21T14:00:00Z"
                    }
                    """.trimIndent()
                )
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertNull(store.getSession())
        assertEquals(0, store.saveCount.get())
    }

    @Test
    fun `D4 refresh 401 does not clear credentials belonging to a different employee`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-tok", nowClock.get() - 1_000L, "rt-emp1")
        )
        insertRecords(employeeId = "EMP-001", ids = arrayOf("rec-1"))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                store.saveSession("EMP-002", "DEV-002", "emp2-tok", "2026-12-21T15:00:00Z", "emp2-rt")
                SyncCoordinator.bumpSessionGeneration("EMP-002")
                return MockResponse().setResponseCode(401).setBody("""{"code":"AUTH_REQUIRED"}""")
            }
        }

        val result = buildWorker(employeeId = "EMP-001", authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(0, store.reauthCount.get())
        assertEquals("EMP-002", store.getSession()?.employeeId)
        assertEquals("emp2-rt", store.getSession()?.refreshToken)
    }

    // --- D-5: HTTP 429 Unified Retry & Durable Cooldown ---

    @Test
    fun `D5 HTTP 429 missing or malformed Retry-After uses bounded fallback cooldown`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-1"))

        var recordedDelay: Long? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).addHeader("Retry-After", "garbage-header")
        }

        val result = buildWorker(
            authStore = store,
            onRateLimitDelayMs = { recordedDelay = it },
            delayedRetrySchedulerOverride = { _, _, _ -> true }
        ).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(RetryAfterParser.DEFAULT_FALLBACK_DELAY_MS, recordedDelay)
        assertEquals(
            nowClock.get() + RetryAfterParser.DEFAULT_FALLBACK_DELAY_MS,
            cooldownStore.getCooldownUntilMs("EMP-001")
        )
    }

    @Test
    fun `D5 HTTP 429 HTTP-date header persists durable cooldown and returns success when delayed work scheduled`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-1"))

        val futureDate = ZonedDateTime.ofInstant(
            Instant.ofEpochMilli(nowClock.get() + 120_000L),
            ZoneOffset.UTC
        ).format(DateTimeFormatter.RFC_1123_DATE_TIME)

        val scheduledCount = AtomicInteger(0)
        var scheduledDelay: Long? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).addHeader("Retry-After", futureDate)
        }

        val result = buildWorker(
            authStore = store,
            delayedRetrySchedulerOverride = { _, _, delay ->
                scheduledCount.incrementAndGet()
                scheduledDelay = delay
                true
            }
        ).doWork()

        // Exactly one delayed retry scheduled; Result.success avoids a duplicate WorkManager retry
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, scheduledCount.get())
        assertEquals(120_000L, scheduledDelay)
        assertEquals(SyncStatus.RETRYABLE_FAILED, db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single().syncStatus)
    }

    @Test
    fun `D5 HTTP 429 falls back to Result retry when delayed work scheduling fails`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-1"))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).addHeader("Retry-After", "45")
        }

        val result = buildWorker(
            authStore = store,
            delayedRetrySchedulerOverride = { _, _, _ -> false }
        ).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(nowClock.get() + 45_000L, cooldownStore.getCooldownUntilMs("EMP-001"))
    }

    @Test
    fun `D5 in-memory cache wipe hydrates cooldown from SyncCooldownStore and blocks sync until expiry`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-1"))

        // Persist cooldown to injected SyncCooldownStore, then wipe in-memory cache
        cooldownStore.setCooldownUntilMs("EMP-001", nowClock.get() + 90_000L)
        SyncCoordinator.clearAllCooldownsForTest()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                return MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
            }
        }

        // Immediate sync (even with forceUserRecovery) and periodic sync must respect durable cooldown
        val r1 = buildWorker(
            authStore = store,
            forceUserRecovery = true,
            delayedRetrySchedulerOverride = { _, _, _ -> true }
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), r1)
        assertEquals(0, server.requestCount)

        nowClock.addAndGet(45_000L)
        val r2 = buildWorker(
            authStore = store,
            forceUserRecovery = false,
            delayedRetrySchedulerOverride = { _, _, _ -> true }
        ).doWork()
        assertEquals(ListenableWorker.Result.success(), r2)
        assertEquals(0, server.requestCount)

        nowClock.addAndGet(46_000L)
        val r3 = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.success(), r3)
        assertEquals(1, server.requestCount)
        assertEquals(SyncStatus.SYNCED, db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single().syncStatus)
    }

    @Test
    fun `D5 rate limit retry work name is isolated from immediate and periodic work names`() {
        val emp = "EMP-001"
        assertTrue(SyncScheduler.rateLimitRetryWorkName(emp) != SyncScheduler.immediateWorkName(emp))
        assertTrue(SyncScheduler.rateLimitRetryWorkName(emp) != SyncScheduler.periodicWorkName(emp))
    }

    // --- D-6: Bounded Retry Policies ---

    @Test
    fun `D6 repeated HTTP 5xx pauses recoverable queue after MAX_TRANSIENT_5XX_RETRIES`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-1"), retryCount = SyncWorker.MAX_TRANSIENT_5XX_RETRIES - 1)
        cooldownStore.setRetryCount(
            "EMP-001", "DEV-001", RetryEntityType.LOCATION_RECORD, "rec-1",
            RetryFailureCategory.SERVER_5XX, SyncWorker.MAX_TRANSIENT_5XX_RETRIES - 1
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, state?.pauseType)
        assertEquals("SERVER_RETRY_EXHAUSTED", state?.errorCode)
        val rec5xx = db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, rec5xx.syncStatus)
        assertEquals(SyncWorker.MAX_TRANSIENT_5XX_RETRIES, rec5xx.retryCount)
    }

    @Test
    fun `D6 repeated InvalidProtocol ACK pauses queue after MAX_PROTOCOL_RETRIES preserving records`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-1"), retryCount = SyncWorker.MAX_PROTOCOL_RETRIES - 1)
        cooldownStore.setRetryCount(
            "EMP-001", "DEV-001", RetryEntityType.LOCATION_RECORD, "rec-1",
            RetryFailureCategory.PROTOCOL, SyncWorker.MAX_PROTOCOL_RETRIES - 1
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(legacyAck("wrong-batch-id", listOf("rec-1")))
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, state?.pauseType)
        assertEquals("PROTOCOL_RETRY_EXHAUSTED", state?.errorCode)
        val recProto = db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, recProto.syncStatus)
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, recProto.retryCount)
    }

    @Test
    fun `D6 repeated omittedIds in ACK pauses omitted records after MAX_PROTOCOL_RETRIES without marking synced`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-ok", "rec-omitted"), retryCount = SyncWorker.MAX_PROTOCOL_RETRIES - 1)
        cooldownStore.setRetryCount(
            "EMP-001", "DEV-001", RetryEntityType.LOCATION_RECORD, "rec-omitted",
            RetryFailureCategory.PROTOCOL, SyncWorker.MAX_PROTOCOL_RETRIES - 1
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val batchId = JsonParser.parseString(request.body.readUtf8()).asJsonObject.get("batchId").asString
                return MockResponse().setResponseCode(200).setBody(legacyAck(batchId, listOf("rec-ok")))
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        val byId = db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").associateBy { it.recordId }
        assertEquals(SyncStatus.SYNCED, byId["rec-ok"]?.syncStatus)
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, byId["rec-omitted"]?.syncStatus)
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, byId["rec-omitted"]?.retryCount)
        assertEquals("ACK_INCOMPLETE_EXHAUSTED", db.trackingDao().getSyncQueueState("EMP-001")?.errorCode)
    }

    // --- D-12: Pre-flight 413, Malformed ACK After Split, and LocationUploadDto Serialization ---

    @Test
    fun `D12 pre-flight serialized payload byte guard splits oversized UTF8 batch before sending`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        // Two records whose combined UTF-8 JSON size exceeds MAX_BATCH_PAYLOAD_BYTES (1.5 MB)
        val hugeProvider = "p".repeat(900_000)
        insertRecords(ids = arrayOf("rec-1", "rec-2"), provider = hugeProvider)

        val seenSizes = mutableListOf<Int>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                seenSizes.add(ids.size)
                return MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(1, 1), seenSizes)
        assertTrue(db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").all { it.syncStatus == SyncStatus.SYNCED })
    }

    @Test
    fun `D12 malformed ACK after HTTP 413 split stays retryable without marking unacknowledged records synced`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords(ids = arrayOf("rec-1", "rec-2"))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val ids = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                    .getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                return if (ids.size > 1) {
                    MockResponse().setResponseCode(413).setBody("""{"code":"PAYLOAD_TOO_LARGE"}""")
                } else {
                    MockResponse().setResponseCode(200).setBody(legacyAck("mismatched-id", ids))
                }
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        val byId = db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").associateBy { it.recordId }
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-1"]?.syncStatus)
        assertEquals(SyncStatus.PENDING, byId["rec-2"]?.syncStatus)
    }

    @Test
    fun `D12 LocationUploadDto JSON serialization locks latitude and longitude keys`() {
        val payload = BatchSyncPayloadDto(
            batchId = "batch-123",
            records = listOf(
                LocationUploadDto(
                    recordId = "rec-1",
                    sessionId = "sess-1",
                    employeeId = "EMP-001",
                    deviceId = "DEV-001",
                    latitude = 15.5007,
                    longitude = 32.5599,
                    capturedAtIso = "2026-12-21T10:00:00Z",
                    capturedAtEpochMs = 1_766_311_200_000L,
                    dateStr = "2026-12-21",
                    hour = 10,
                    minute = 0,
                    second = 0,
                    accuracyMeters = 4.2f,
                    provider = "fused",
                    batteryPercent = 85
                )
            )
        )
        val json = JsonParser.parseString(Gson().toJson(payload)).asJsonObject
        val rec = json.getAsJsonArray("records").first().asJsonObject
        assertTrue(rec.has("latitude"))
        assertTrue(rec.has("longitude"))
        assertFalse(rec.has("lat"))
        assertFalse(rec.has("lon"))
        assertEquals(15.5007, rec.get("latitude").asDouble, 0.00001)
        assertEquals(32.5599, rec.get("longitude").asDouble, 0.00001)
    }
}
