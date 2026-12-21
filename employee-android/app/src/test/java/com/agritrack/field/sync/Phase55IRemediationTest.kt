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
import com.agritrack.field.data.remote.SyncApiService
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase55IRemediationTest {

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

    private lateinit var context: Context
    private lateinit var db: AgriTrackDatabase
    private lateinit var server: MockWebServer
    private lateinit var apiService: SyncApiService
    private lateinit var cooldownStore: SharedPreferencesSyncCooldownStore
    private lateinit var authStore: ThreadSafeFakeAuthStore
    private val nowClock = AtomicLong(Instant.parse("2026-12-21T12:00:00Z").toEpochMilli())

    private val empId = "EMP-55I"
    private val devId = "DEV-55I"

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
        listOf(empId, "EMP-55I-OTHER").forEach { id ->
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

    private suspend fun insertRecords(
        vararg ids: String,
        employeeId: String = empId,
        deviceId: String = devId,
        status: SyncStatus = SyncStatus.PENDING
    ) {
        val dao = db.trackingDao()
        ids.forEachIndexed { idx, id ->
            dao.insertLocationRecord(
                LocationRecordEntity(
                    recordId = id,
                    sessionId = "sess-55i",
                    employeeId = employeeId,
                    deviceId = deviceId,
                    latitude = 15.5 + idx * 0.001,
                    longitude = 32.5 + idx * 0.001,
                    capturedAtIso = "2026-12-21T11:0${idx}:00Z",
                    capturedAtEpochMs = nowClock.get() - (ids.size - idx) * 60_000L,
                    dateStr = "2026-12-21",
                    hour = 11,
                    minute = idx,
                    second = 0,
                    accuracyMeters = 5f,
                    provider = "fused",
                    batteryLevel = 85,
                    syncStatus = status
                )
            )
        }
    }

    private suspend fun insertStopEvent(
        eventId: String = "evt-stop-55i",
        sessionId: String = "sess-55i",
        employeeId: String = empId,
        deviceId: String = devId
    ) {
        db.trackingDao().insertSessionEvent(
            SessionEventOutboxEntity(
                eventId = eventId,
                sessionId = sessionId,
                employeeId = employeeId,
                deviceId = deviceId,
                eventType = "STOP",
                occurredAtIso = "2026-12-21T11:30:00Z",
                occurredAtEpochMs = nowClock.get() - 30 * 60_000L,
                sessionStartedAtIso = "2026-12-21T10:00:00Z",
                syncStatus = SyncStatus.PENDING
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

    // --- DEF-1: Independent Per-Category Retry Budgets ---

    @Test
    fun `DEF1 two protocol failures do not reduce the full 5xx retry budget`() = runBlocking {
        insertRecords("rec-p2s5")

        // 2 InvalidProtocol ACK responses consume 2/3 of PROTOCOL budget only
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(legacyAck("wrong-batch", listOf("rec-p2s5")))
        }
        repeat(2) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-p2s5", RetryFailureCategory.PROTOCOL))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-p2s5", RetryFailureCategory.SERVER_5XX))

        // Must still allow all 5 HTTP 503 attempts before pausing
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }
        for (attempt in 1 until SyncWorker.MAX_TRANSIENT_5XX_RETRIES) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
            assertEquals(attempt, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-p2s5", RetryFailureCategory.SERVER_5XX))
            assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-p2s5", RetryFailureCategory.PROTOCOL))
            assertNull(db.trackingDao().getSyncQueueState(empId))
        }

        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        assertEquals(SyncWorker.MAX_TRANSIENT_5XX_RETRIES, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-p2s5", RetryFailureCategory.SERVER_5XX))
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-p2s5", RetryFailureCategory.PROTOCOL))
        assertEquals("SERVER_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().syncStatus)
    }

    @Test
    fun `DEF1 four 5xx failures do not reduce the full protocol retry budget`() = runBlocking {
        insertRecords("rec-s4p3")

        // 4 HTTP 503 responses consume 4/5 of SERVER_5XX budget only
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }
        repeat(4) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-s4p3", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-s4p3", RetryFailureCategory.PROTOCOL))

        // Must still allow all 3 protocol failures before pausing
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(legacyAck("wrong-batch", listOf("rec-s4p3")))
        }
        for (attempt in 1 until SyncWorker.MAX_PROTOCOL_RETRIES) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
            assertEquals(attempt, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-s4p3", RetryFailureCategory.PROTOCOL))
            assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-s4p3", RetryFailureCategory.SERVER_5XX))
            assertNull(db.trackingDao().getSyncQueueState(empId))
        }

        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-s4p3", RetryFailureCategory.PROTOCOL))
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-s4p3", RetryFailureCategory.SERVER_5XX))
        assertEquals("PROTOCOL_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    @Test
    fun `DEF1 unclassified HTTP failures have an independent budget from protocol and 5xx`() = runBlocking {
        insertRecords("rec-u418")

        // 4 unclassified HTTP 418 failures leave PROTOCOL and SERVER_5XX untouched at 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(418).setBody("""{"error":"Teapot"}""")
        }
        repeat(4) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u418", RetryFailureCategory.UNCLASSIFIED_HTTP))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u418", RetryFailureCategory.PROTOCOL))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u418", RetryFailureCategory.SERVER_5XX))

        // First 2 protocol errors still retry cleanly without pausing
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(legacyAck("wrong-batch", listOf("rec-u418")))
        }
        repeat(2) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        }
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u418", RetryFailureCategory.PROTOCOL))
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u418", RetryFailureCategory.UNCLASSIFIED_HTTP))

        // 5th unclassified 418 pauses specifically on UNEXPECTED_HTTP_RETRY_EXHAUSTED
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(418).setBody("""{"error":"Teapot"}""")
        }
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        assertEquals(SyncWorker.MAX_UNCLASSIFIED_HTTP_RETRIES, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-u418", RetryFailureCategory.UNCLASSIFIED_HTTP))
        assertEquals("UNEXPECTED_HTTP_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    @Test
    fun `DEF1 mixed batch preserves per-record category counters independently`() = runBlocking {
        insertRecords("rec-mix-a", "rec-mix-b")
        // Seed rec-mix-a near 5xx exhaustion and rec-mix-b at 0
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-mix-a", RetryFailureCategory.SERVER_5XX, 4)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-mix-b", RetryFailureCategory.PROTOCOL, 2)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Temp"}""")
        }
        assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals(5, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-mix-a", RetryFailureCategory.SERVER_5XX))
        assertEquals(1, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-mix-b", RetryFailureCategory.SERVER_5XX))
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-mix-b", RetryFailureCategory.PROTOCOL))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-mix-a", RetryFailureCategory.PROTOCOL))
    }

    @Test
    fun `DEF1 new batchIds and fresh store instances preserve persisted category counters`() = runBlocking {
        insertRecords("rec-persist")
        val seenBatchIds = mutableSetOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val batchId = JsonParser.parseString(request.body.readUtf8()).asJsonObject.get("batchId").asString
                seenBatchIds.add(batchId)
                return MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
            }
        }

        // Each worker uses a brand-new SharedPreferencesSyncCooldownStore instance (simulates restart/recreation)
        for (attempt in 1 until SyncWorker.MAX_TRANSIENT_5XX_RETRIES) {
            val freshStore = SharedPreferencesSyncCooldownStore(context)
            assertEquals(ListenableWorker.Result.retry(), buildWorker(cooldownStoreOverride = freshStore).doWork())
            assertEquals(attempt, SharedPreferencesSyncCooldownStore(context).getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-persist", RetryFailureCategory.SERVER_5XX))
        }
        val finalStore = SharedPreferencesSyncCooldownStore(context)
        assertEquals(ListenableWorker.Result.failure(), buildWorker(cooldownStoreOverride = finalStore).doWork())
        assertEquals(SyncWorker.MAX_TRANSIENT_5XX_RETRIES, seenBatchIds.size)
        assertEquals("SERVER_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    @Test
    fun `DEF1 SYNCED records and events clean obsolete counters safely`() = runBlocking {
        insertRecords("rec-clean")
        insertStopEvent(eventId = "evt-clean")
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-clean", RetryFailureCategory.PROTOCOL, 2)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-clean", RetryFailureCategory.SERVER_5XX, 3)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-clean", RetryFailureCategory.SERVER_5XX, 1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/sync/batch" -> {
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        val batchId = body.get("batchId").asString
                        val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                        MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                    }
                    "/api/sessions/stop" -> MockResponse().setResponseCode(200).setBody(
                        """{"found":true,"sessionId":"sess-55i","status":"completed","endedAt":"2026-12-21T11:30:00Z"}"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
        }

        assertEquals(ListenableWorker.Result.success(), buildWorker().doWork())
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-clean", RetryFailureCategory.PROTOCOL))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-clean", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.SESSION_EVENT, "evt-clean", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.retryKeyCountForEmployee(empId))
    }

    @Test
    fun `DEF1 configuration recovery resets only the paused category counter`() = runBlocking {
        insertRecords("rec-cfg")
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-cfg", RetryFailureCategory.PROTOCOL, 2)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-cfg", RetryFailureCategory.UNCLASSIFIED_HTTP, 3)

        // Pause specifically via SERVER_5XX exhaustion
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }
        repeat(SyncWorker.MAX_TRANSIENT_5XX_RETRIES) {
            buildWorker().doWork()
        }
        assertEquals("SERVER_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
        assertEquals(5, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-cfg", RetryFailureCategory.SERVER_5XX))

        // Operator recovery unblocks SERVER_RETRY_EXHAUSTED -> resets SERVER_5XX only; PROTOCOL (2) and UNCLASSIFIED (3) remain!
        assertEquals(ListenableWorker.Result.retry(), buildWorker(forceUserRecovery = true).doWork())
        assertEquals(1, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-cfg", RetryFailureCategory.SERVER_5XX))
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-cfg", RetryFailureCategory.PROTOCOL))
        assertEquals(3, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-cfg", RetryFailureCategory.UNCLASSIFIED_HTTP))
    }

    @Test
    fun `DEF1 auth recovery does not reset protocol 5xx or unclassified retry budgets`() = runBlocking {
        insertRecords("rec-auth")
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-auth", RetryFailureCategory.PROTOCOL, 2)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-auth", RetryFailureCategory.SERVER_5XX, 3)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-auth", RetryFailureCategory.UNCLASSIFIED_HTTP, 4)

        // Pause queue via HTTP 403 PAUSE_AUTH
        db.trackingDao().pauseQueueForAuth(
            employeeId = empId,
            httpStatus = 403,
            errorCode = "FORBIDDEN",
            reason = "Denied",
            recordIds = listOf("rec-auth")
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Temp"}""")
        }
        assertEquals(ListenableWorker.Result.retry(), buildWorker(forceUserRecovery = true).doWork())
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-auth", RetryFailureCategory.PROTOCOL))
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-auth", RetryFailureCategory.SERVER_5XX))
        assertEquals(4, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-auth", RetryFailureCategory.UNCLASSIFIED_HTTP))
    }

    @Test
    fun `DEF1 pruning obsolete keys never clears counters belonging to live records or other employees`() = runBlocking {
        insertRecords("rec-live")
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-live", RetryFailureCategory.SERVER_5XX, 3)
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-obsolete", RetryFailureCategory.PROTOCOL, 2)
        cooldownStore.setRetryCount("EMP-55I-OTHER", "DEV-OTHER", RetryEntityType.LOCATION_RECORD, "rec-other-live", RetryFailureCategory.PROTOCOL, 1)

        val liveRecords = db.trackingDao().getActiveRetryTrackedRecordIds(empId).toSet()
        val liveEvents = db.trackingDao().getActiveRetryTrackedEventIds(empId).toSet()
        val removed = cooldownStore.pruneObsoleteRetryCounts(empId, liveRecords, liveEvents)

        assertEquals(1, removed)
        assertEquals(3, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-live", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-obsolete", RetryFailureCategory.PROTOCOL))
        assertEquals(1, cooldownStore.getRetryCount("EMP-55I-OTHER", "DEV-OTHER", RetryEntityType.LOCATION_RECORD, "rec-other-live", RetryFailureCategory.PROTOCOL))
    }

    @Test
    fun `DEF1 stale refresh HTTP 503 after newer login never clears active record counters`() = runBlocking {
        insertRecords("rec-stale-keep")
        cooldownStore.setRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-stale-keep", RetryFailureCategory.SERVER_5XX, 2)

        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "old-rt")
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Concurrent sign-in arrives while old refresh fails with 503
                authStore.saveSession(empId, devId, "new-tok", "2026-12-21T16:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
            }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(2, cooldownStore.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-stale-keep", RetryFailureCategory.SERVER_5XX))
        assertEquals(0, cooldownStore.getRefreshFailureCount(empId))
        assertNull(db.trackingDao().getSyncQueueState(empId))
    }

    // --- DEF-2: Stale Refresh Failure Isolation ---

    @Test
    fun `DEF2 old refresh HTTP 503 arriving after new login does not increment counter or pause queue`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "old-rt")
        )
        insertRecords("rec-rf-stale-503")
        cooldownStore.incrementRefreshFailureCount(empId) // 1
        cooldownStore.incrementRefreshFailureCount(empId) // 2
        cooldownStore.incrementRefreshFailureCount(empId) // 3
        cooldownStore.incrementRefreshFailureCount(empId) // 4 (one away from threshold!)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.saveSession(empId, devId, "new-tok", "2026-12-21T16:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(503).setBody("""{"error":"Auth down"}""")
            }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(4, cooldownStore.getRefreshFailureCount(empId))
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals("new-rt", authStore.getSession()?.refreshToken)
    }

    @Test
    fun `DEF2 old refresh unclassified HTTP 418 arriving after new login does not increment or pause`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "old-rt")
        )
        insertRecords("rec-rf-stale-418")
        repeat(SyncWorker.MAX_REFRESH_5XX_RETRIES - 1) {
            cooldownStore.incrementRefreshFailureCount(empId)
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.saveSession(empId, devId, "new-tok", "2026-12-21T16:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(418).setBody("""{"error":"Weird"}""")
            }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(SyncWorker.MAX_REFRESH_5XX_RETRIES - 1, cooldownStore.getRefreshFailureCount(empId))
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals("new-tok", authStore.getSession()?.accessToken)
    }

    @Test
    fun `DEF2 old refresh HTTP 400 arriving after new login does not trigger PAUSE_CONFIGURATION`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "old-rt")
        )
        insertRecords("rec-rf-stale-400")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.saveSession(empId, devId, "new-tok", "2026-12-21T16:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(400).setBody("""{"code":"INVALID_BATCH"}""")
            }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals("new-rt", authStore.getSession()?.refreshToken)
    }

    @Test
    fun `DEF2 current session reaching refresh 503 threshold pauses as REFRESH_RETRY_EXHAUSTED`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-cur")
        )
        insertRecords("rec-rf-cur-503")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }

        for (attempt in 1 until SyncWorker.MAX_REFRESH_5XX_RETRIES) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
            assertEquals(attempt, cooldownStore.getRefreshFailureCount(empId))
        }
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        assertEquals(SyncWorker.MAX_REFRESH_5XX_RETRIES, cooldownStore.getRefreshFailureCount(empId))
        assertEquals("REFRESH_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
        assertEquals("rt-cur", authStore.getSession()?.refreshToken)
        assertEquals(0, authStore.reauthCount.get())
    }

    @Test
    fun `DEF2 successful refresh 200 clears only current employee refresh failure counter`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-old")
        )
        insertRecords("rec-rf-clear")
        repeat(3) { cooldownStore.incrementRefreshFailureCount(empId) }
        repeat(2) { cooldownStore.incrementRefreshFailureCount("EMP-55I-OTHER") }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/auth/refresh" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "token": "fresh-tok",
                          "refreshToken": "fresh-rt",
                          "employeeId": "$empId",
                          "deviceId": "$devId",
                          "expiresAt": "2026-12-21T16:00:00Z"
                        }
                        """.trimIndent()
                    )
                    "/api/sync/batch" -> {
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        val batchId = body.get("batchId").asString
                        val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                        MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
        }

        // Normal refresh 200 WITHOUT forceUserRecovery clears current employee only
        assertEquals(ListenableWorker.Result.success(), buildWorker(forceUserRecovery = false).doWork())
        assertEquals(0, cooldownStore.getRefreshFailureCount(empId))
        assertEquals(2, cooldownStore.getRefreshFailureCount("EMP-55I-OTHER"))
    }

    @Test
    fun `DEF2 logout during in-flight refresh 503 aborts without incrementing or pausing`() = runBlocking {
        authStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-logout")
        )
        insertRecords("rec-rf-logout-503")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                authStore.clear()
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
            }
        }

        val result = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(0, cooldownStore.getRefreshFailureCount(empId))
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertNull(authStore.getSession())
    }

    // --- DEF-3: Shared Process-Wide Lock Across Multiple Store Instances ---

    @Test
    fun `DEF3 concurrent operations across two independent store instances remain atomic`() {
        val storeA = SharedPreferencesSyncCooldownStore(context)
        val storeB = SharedPreferencesSyncCooldownStore(context)
        val threads = 8
        val incrementsPerThread = 25
        val expectedTotal = threads * incrementsPerThread

        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val executor = Executors.newFixedThreadPool(threads)

        try {
            repeat(threads) { idx ->
                val targetStore = if (idx % 2 == 0) storeA else storeB
                executor.submit {
                    startLatch.await()
                    repeat(incrementsPerThread) { iter ->
                        targetStore.incrementRetryCount(
                            empId, devId, RetryEntityType.LOCATION_RECORD, "rec-race", RetryFailureCategory.SERVER_5XX
                        )
                        targetStore.setCooldownUntilMs(empId, nowClock.get() + (idx * 1000L) + (iter * 100L))
                    }
                    doneLatch.countDown()
                }
            }
            startLatch.countDown()
            assertTrue("Concurrent store updates timed out", doneLatch.await(10, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        val expectedMaxDeadline = nowClock.get() + ((threads - 1) * 1000L) + ((incrementsPerThread - 1) * 100L)
        assertEquals(
            expectedTotal,
            storeA.getRetryCount(empId, devId, RetryEntityType.LOCATION_RECORD, "rec-race", RetryFailureCategory.SERVER_5XX)
        )
        assertEquals(expectedMaxDeadline, storeB.getCooldownUntilMs(empId))

        // Conditional clear with older timestamp must not delete newer cooldown written via storeA
        storeB.clearCooldownIfAtMost(empId, expectedMaxDeadline - 1L)
        assertNotNull(storeA.getCooldownUntilMs(empId))

        // Conditional clear with matching deadline succeeds
        storeA.clearCooldownIfAtMost(empId, expectedMaxDeadline)
        assertNull(storeB.getCooldownUntilMs(empId))
    }
}
