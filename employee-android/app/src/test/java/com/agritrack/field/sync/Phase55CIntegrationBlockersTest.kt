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
import com.agritrack.field.data.local.dao.StartSessionResult
import com.agritrack.field.data.local.entity.LocationRecordEntity
import com.agritrack.field.data.local.entity.SessionEventOutboxEntity
import com.agritrack.field.data.local.entity.SyncQueueStateEntity
import com.agritrack.field.data.local.entity.SyncStatus
import com.agritrack.field.data.local.entity.TrackingSessionEntity
import com.agritrack.field.data.remote.SyncApiService
import com.agritrack.field.data.remote.SyncCapabilities
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase55CIntegrationBlockersTest {

    private class ThreadSafeFakeAuthStore(
        initialSession: StoredAuthSession?
    ) : AuthSessionStore {
        @Volatile
        private var session: StoredAuthSession? = initialSession

        @Volatile
        private var notice: ReauthNoticeState? = null

        val saveCount = AtomicInteger(0)
        val reauthCount = AtomicInteger(0)
        var onBeforeSaveHook: (() -> Unit)? = null

        override fun saveSession(
            employeeId: String,
            deviceId: String,
            accessToken: String,
            expiresAtIso: String,
            refreshToken: String
        ) {
            onBeforeSaveHook?.invoke()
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

    private val nowClock = AtomicLong(Instant.parse("2026-12-21T10:00:00Z").toEpochMilli())

    @Before
    fun setup() {
        SyncCoordinator.clearAllForTest()
        context = ApplicationProvider.getApplicationContext()
        SharedPreferencesSyncCooldownStore(context).clearCooldown("EMP-001")
        SharedPreferencesSyncCooldownStore(context).clearCooldown("EMP-A")
        SharedPreferencesSyncCooldownStore(context).clearCooldown("EMP-B")
        db = Room.inMemoryDatabaseBuilder(context, AgriTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        apiService = SyncApiService.create(server.url("/").toString())
    }

    @After
    fun tearDown() {
        SyncCoordinator.clearAllForTest()
        SharedPreferencesSyncCooldownStore(context).clearCooldown("EMP-001")
        SharedPreferencesSyncCooldownStore(context).clearCooldown("EMP-A")
        SharedPreferencesSyncCooldownStore(context).clearCooldown("EMP-B")
        server.shutdown()
        db.close()
    }

    private fun buildWorker(
        employeeId: String,
        inputDeviceId: String,
        authStore: AuthSessionStore,
        partialAckEnabled: Boolean = false,
        forceUserRecovery: Boolean = false,
        onRateLimitDelayMs: ((Long) -> Unit)? = null,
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
                    partialAckEnabledOverride = partialAckEnabled,
                    clockMs = { nowClock.get() },
                    onRateLimitDelayMs = onRateLimitDelayMs,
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
        employeeId: String,
        deviceId: String,
        vararg ids: String,
        sessionId: String = "sess-1"
    ) {
        val dao = db.trackingDao()
        ids.forEachIndexed { idx, id ->
            dao.insertLocationRecord(
                LocationRecordEntity(
                    recordId = id,
                    sessionId = sessionId,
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
                    provider = "fused",
                    batteryLevel = 88,
                    syncStatus = SyncStatus.PENDING
                )
            )
        }
    }

    private suspend fun insertStopEvent(
        eventId: String = "evt-stop-1",
        sessionId: String = "sess-1",
        employeeId: String = "EMP-001",
        deviceId: String = "DEV-001",
        startedAtIso: String = "2026-12-21T08:00:00Z"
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
                sessionStartedAtIso = startedAtIso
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

    // --- Priority A: Serialization & Refresh-Token Concurrency ---

    @Test
    fun `same employee workers serialize refresh and batch sync so rotated token is sent once`() = runBlocking {
        val empId = "EMP-001"
        val devId = "DEV-001"
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession(
                employeeId = empId,
                deviceId = devId,
                accessToken = "expired-access",
                accessExpiresAtMs = nowClock.get() - 1_000L,
                refreshToken = "refresh-v1"
            )
        )
        insertRecords(empId, devId, "rec-1", "rec-2")

        val refreshCalls = AtomicInteger(0)
        val activeBatchCalls = AtomicInteger(0)
        val maxConcurrentBatchCalls = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/auth/refresh" -> {
                        val count = refreshCalls.incrementAndGet()
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        assertEquals("refresh-v1", body.get("refreshToken").asString)
                        if (count == 1) {
                            MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "token": "fresh-access-v2",
                                  "refreshToken": "refresh-v2",
                                  "employeeId": "$empId",
                                  "deviceId": "$devId",
                                  "expiresAt": "2026-12-21T12:00:00Z"
                                }
                                """.trimIndent()
                            )
                        } else {
                            // Any second refresh with refresh-v1 would trigger replay revocation
                            MockResponse().setResponseCode(401).setBody("""{"code":"AUTH_REQUIRED"}""")
                        }
                    }
                    "/api/sync/batch" -> {
                        val active = activeBatchCalls.incrementAndGet()
                        maxConcurrentBatchCalls.updateAndGet { maxOf(it, active) }
                        Thread.sleep(60)
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        val batchId = body.get("batchId").asString
                        val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                        activeBatchCalls.decrementAndGet()
                        MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val w1 = buildWorker(empId, devId, store)
        val w2 = buildWorker(empId, devId, store)
        val results = listOf(async { w1.doWork() }, async { w2.doWork() }).awaitAll()

        assertTrue(results.all { it == ListenableWorker.Result.success() })
        assertEquals(1, refreshCalls.get())
        assertEquals(1, maxConcurrentBatchCalls.get())
        assertEquals("refresh-v2", store.getSession()?.refreshToken)
        assertTrue(db.trackingDao().getAllLocationRecordsForEmployee(empId).all { it.syncStatus == SyncStatus.SYNCED })
    }

    @Test
    fun `different employees synchronize independently without blocking each other`() = runBlocking {
        val store1 = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-A", "DEV-A", "tok-a", nowClock.get() + 3_600_000L, "rt-a")
        )
        val store2 = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-B", "DEV-B", "tok-b", nowClock.get() + 3_600_000L, "rt-b")
        )
        insertRecords("EMP-A", "DEV-A", "rec-a1")
        insertRecords("EMP-B", "DEV-B", "rec-b1")

        val arrived = ConcurrentHashMap.newKeySet<String>()
        val bothArrived = CompletableDeferred<Unit>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val rec = body.getAsJsonArray("records").first().asJsonObject
                val emp = rec.get("employeeId").asString
                val recId = rec.get("recordId").asString
                arrived.add(emp)
                if (arrived.containsAll(setOf("EMP-A", "EMP-B"))) {
                    bothArrived.complete(Unit)
                }
                val start = System.currentTimeMillis()
                while (!bothArrived.isCompleted && System.currentTimeMillis() - start < 2_000L) {
                    Thread.sleep(10)
                }
                return MockResponse().setResponseCode(200).setBody(legacyAck(batchId, listOf(recId)))
            }
        }

        val wA = buildWorker("EMP-A", "DEV-A", store1)
        val wB = buildWorker("EMP-B", "DEV-B", store2)
        val results = listOf(async { wA.doWork() }, async { wB.doWork() }).awaitAll()

        assertTrue(bothArrived.isCompleted)
        assertTrue(results.all { it == ListenableWorker.Result.success() })
    }

    // --- Priority E: Refresh HTTP 401/403, DeviceId, Identity, Nulls, Stale Overwrite ---

    @Test
    fun `refresh HTTP 403 preserves existing credentials and pauses queue as BLOCKED_AUTH`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-CANON", "expired-tok", nowClock.get() - 1_000L, "rt-keep")
        )
        insertRecords("EMP-001", "DEV-CANON", "rec-1")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                // Verify canonical stored.deviceId was sent instead of unchecked inputData deviceId
                assertEquals("DEV-CANON", body.get("deviceId").asString)
                return MockResponse().setResponseCode(403).setBody("""{"code":"DEVICE_REVOKED","error":"Internal detail secret"}""")
            }
        }

        val result = buildWorker("EMP-001", "DEV-STALE-INPUT", store).doWork()

        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(0, store.reauthCount.get())
        assertEquals("rt-keep", store.getSession()?.refreshToken)

        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(SyncQueueStateEntity.PAUSE_AUTH, state?.pauseType)
        assertEquals(403, state?.httpStatus)
        assertFalse(state?.reason?.contains("secret") == true)
        assertEquals(SyncStatus.BLOCKED_AUTH, db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single().syncStatus)
    }

    @Test
    fun `refresh HTTP 401 marks reauth required and preserves records`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-tok", nowClock.get() - 1_000L, "rt-expired")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(401).setBody("""{"code":"AUTH_REQUIRED"}""")
            }
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(1, store.reauthCount.get())
        assertNull(store.getSession())
        assertEquals(SyncStatus.BLOCKED_AUTH, db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single().syncStatus)
    }

    @Test
    fun `refresh response identity mismatch rejects update and preserves existing credentials`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-tok", nowClock.get() - 1_000L, "rt-orig")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "token": "evil-tok",
                      "refreshToken": "evil-rt",
                      "employeeId": "EMP-OTHER",
                      "deviceId": "DEV-001",
                      "expiresAt": "2026-12-21T12:00:00Z"
                    }
                    """.trimIndent()
                )
            }
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals("rt-orig", store.getSession()?.refreshToken)
        assertEquals(0, store.saveCount.get())
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, db.trackingDao().getSyncQueueState("EMP-001")?.pauseType)
    }

    @Test
    fun `refresh response null or blank fields do not crash or overwrite credentials`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-tok", nowClock.get() - 1_000L, "rt-orig")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "token": null,
                      "refreshToken": "   ",
                      "employeeId": "EMP-001",
                      "deviceId": "DEV-001",
                      "expiresAt": "invalid-date"
                    }
                    """.trimIndent()
                )
            }
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals("rt-orig", store.getSession()?.refreshToken)
        assertEquals(0, store.saveCount.get())
    }

    @Test
    fun `stale refresh response does not overwrite newer session saved mid-flight`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-tok", nowClock.get() - 1_000L, "rt-v1")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/auth/refresh" -> {
                        // Simulate a newer login/rotation committed while refresh HTTP was in flight
                        store.saveSession(
                            employeeId = "EMP-001",
                            deviceId = "DEV-001",
                            accessToken = "newer-access-v3",
                            expiresAtIso = "2026-12-21T14:00:00Z",
                            refreshToken = "newer-rt-v3"
                        )
                        SyncCoordinator.bumpSessionGeneration("EMP-001")
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "token": "stale-access-v2",
                              "refreshToken": "stale-rt-v2",
                              "employeeId": "EMP-001",
                              "deviceId": "DEV-001",
                              "expiresAt": "2026-12-21T12:00:00Z"
                            }
                            """.trimIndent()
                        )
                    }
                    "/api/sync/batch" -> {
                        assertEquals("Bearer newer-access-v3", request.getHeader("Authorization"))
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        val batchId = body.get("batchId").asString
                        val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                        MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("newer-rt-v3", store.getSession()?.refreshToken)
        assertEquals("newer-access-v3", store.getSession()?.accessToken)
    }

    // --- Priority B: Session Stop Reconciliation ---

    @Test
    fun `session stop found true marks event synced`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":true,"sessionId":"sess-1","status":"completed","endedAt":"2026-12-21T09:30:00Z"}"""
                )
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(db.trackingDao().getUnsyncedSessionEvents("EMP-001").isEmpty())
    }

    @Test
    fun `session stop found false with valid startedAtIso and closed status reconciles as synced`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(startedAtIso = "2026-12-21T08:00:00Z")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":false,"sessionId":"sess-1","status":"completed","endedAt":"2026-12-21T09:30:00Z"}"""
                )
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(db.trackingDao().getUnsyncedSessionEvents("EMP-001").isEmpty())
    }

    @Test
    fun `session stop found false without closed confirmation isolates event as BLOCKED_CONFIGURATION`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(startedAtIso = "2026-12-21T08:00:00Z")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"found":false,"sessionId":"sess-1"}""")
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertTrue(db.trackingDao().getUnsyncedSessionEvents("EMP-001").isEmpty())
        assertEquals(1, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())
    }

    @Test
    fun `session stop found false without valid startedAtIso isolates event as BLOCKED_CONFIGURATION`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent(startedAtIso = "not-a-timestamp")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":false,"sessionId":"sess-1","status":"completed"}"""
                )
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertTrue(db.trackingDao().getUnsyncedSessionEvents("EMP-001").isEmpty())
        assertEquals(1, db.trackingDao().observeOutboxBlockedCount("EMP-001").first())
    }

    @Test
    fun `idempotent repeated stop request marks event synced once without duplicating requests`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":true,"sessionId":"sess-1","status":"completed","endedAt":"2026-12-21T09:30:00Z"}"""
                )
        }

        assertEquals(ListenableWorker.Result.success(), buildWorker("EMP-001", "DEV-001", store).doWork())
        assertEquals(1, server.requestCount)
        assertEquals(ListenableWorker.Result.success(), buildWorker("EMP-001", "DEV-001", store).doWork())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `refresh response deviceId mismatch preserves existing credentials`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "expired-tok", nowClock.get() - 1_000L, "rt-orig")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "token": "bad-tok",
                      "refreshToken": "bad-rt",
                      "employeeId": "EMP-001",
                      "deviceId": "DEV-WRONG",
                      "expiresAt": "2026-12-21T12:00:00Z"
                    }
                    """.trimIndent()
                )
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals("rt-orig", store.getSession()?.refreshToken)
        assertEquals(0, store.saveCount.get())
    }

    @Test
    fun `session stop with invalid or empty response stays retryable and never marks synced`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("""{"sessionId":"sess-1","status":"completed"}""")
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        val pending = db.trackingDao().getUnsyncedSessionEvents("EMP-001")
        assertEquals(1, pending.size)
        assertEquals(SyncStatus.RETRYABLE_FAILED, pending.single().syncStatus)
    }

    @Test
    fun `session stop network failure preserves event as RETRYABLE_FAILED`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        val pending = db.trackingDao().getUnsyncedSessionEvents("EMP-001")
        assertEquals(1, pending.size)
        assertEquals(SyncStatus.RETRYABLE_FAILED, pending.single().syncStatus)
    }

    // --- Priority C: HTTP 413 Payload Too Large ---

    @Test
    fun `HTTP 413 splits multi-record batch preserving original recordIds and order`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1", "rec-2", "rec-3", "rec-4")

        val seenSizes = mutableListOf<Int>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                assertNull(request.getHeader(SyncCapabilities.HEADER_NAME))
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                seenSizes.add(ids.size)
                return if (ids.size > 2) {
                    MockResponse().setResponseCode(413).setBody("""{"code":"PAYLOAD_TOO_LARGE"}""")
                } else {
                    MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                }
            }
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(4, 2, 2), seenSizes)

        val all = db.trackingDao().getAllLocationRecordsForEmployee("EMP-001")
        assertEquals(listOf("rec-1", "rec-2", "rec-3", "rec-4"), all.map { it.recordId })
        assertTrue(all.all { it.syncStatus == SyncStatus.SYNCED })
    }

    @Test
    fun `HTTP 413 on single record pauses queue without deleting or marking permanently failed`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords("EMP-001", "DEV-001", "rec-only")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(413).setBody("""{"code":"PAYLOAD_TOO_LARGE"}""")
        }

        val result = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        val rec = db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, rec.syncStatus)
        assertNull(rec.rejectionCode)
        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(413, state?.httpStatus)
        assertEquals("PAYLOAD_TOO_LARGE", state?.errorCode)
    }

    // --- Priority D: HTTP 409 SESSION_CONFLICT & Unrelated 409 ---

    @Test
    fun `HTTP 409 SESSION_CONFLICT pauses batch queue and prevents infinite retries`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1", "rec-2")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(409).setBody("""{"code":"SESSION_CONFLICT"}""")
        }

        val first = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), first)
        assertEquals(1, server.requestCount)

        // Second non-recovery run short-circuits immediately
        val second = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), second)
        assertEquals(1, server.requestCount)

        val state = db.trackingDao().getSyncQueueState("EMP-001")
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, state?.pauseType)
        assertEquals(409, state?.httpStatus)
        assertEquals("SESSION_CONFLICT", state?.errorCode)
        assertTrue(db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").all { it.syncStatus == SyncStatus.BLOCKED_CONFIGURATION })
    }

    @Test
    fun `HTTP 409 unrelated conflict pauses queue and recovers on forceUserRecovery`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertStopEvent()

        val attempt = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (attempt.incrementAndGet() == 1) {
                    MockResponse().setResponseCode(409).setBody("""{"error":"conflict"}""")
                } else {
                    MockResponse().setResponseCode(200).setBody(
                        """{"found":true,"sessionId":"sess-1","status":"completed","endedAt":"2026-12-21T09:30:00Z"}"""
                    )
                }
            }
        }

        val first = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.failure(), first)
        assertEquals("HTTP_409_CONFLICT", db.trackingDao().getSyncQueueState("EMP-001")?.errorCode)

        val recovered = buildWorker("EMP-001", "DEV-001", store, forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.success(), recovered)
        assertTrue(db.trackingDao().getUnsyncedSessionEvents("EMP-001").isEmpty())
    }

    // --- Priority F: HTTP 429 Retry-After Cooldown ---

    @Test
    fun `HTTP 429 Retry-After schedules cooldown and blocks immediate retry loop`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession("EMP-001", "DEV-001", "tok", nowClock.get() + 3_600_000L, "rt")
        )
        insertRecords("EMP-001", "DEV-001", "rec-1")

        var recordedDelay: Long? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                return if (recordedDelay == null) {
                    MockResponse()
                        .setResponseCode(429)
                        .addHeader("Retry-After", "60")
                        .setBody("""{"code":"RATE_LIMITED"}""")
                } else {
                    val batchId = body.get("batchId").asString
                    val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                    MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                }
            }
        }

        val first = buildWorker(
            "EMP-001",
            "DEV-001",
            store,
            onRateLimitDelayMs = { recordedDelay = it },
            delayedRetrySchedulerOverride = { _, _, _ -> false }
        ).doWork()
        assertEquals(ListenableWorker.Result.retry(), first)
        assertEquals(60_000L, recordedDelay)
        assertEquals(1, server.requestCount)
        assertEquals(SyncStatus.RETRYABLE_FAILED, db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single().syncStatus)

        // Advance clock by only 30s — still inside Retry-After window, must NOT hit server
        nowClock.addAndGet(30_000L)
        val blocked = buildWorker(
            "EMP-001",
            "DEV-001",
            store,
            delayedRetrySchedulerOverride = { _, _, _ -> false }
        ).doWork()
        assertEquals(ListenableWorker.Result.retry(), blocked)
        assertEquals(1, server.requestCount)

        // Advance clock past 60s — sync proceeds and completes cleanly
        nowClock.addAndGet(31_000L)
        val resumed = buildWorker("EMP-001", "DEV-001", store).doWork()
        assertEquals(ListenableWorker.Result.success(), resumed)
        assertEquals(2, server.requestCount)
        assertEquals(SyncStatus.SYNCED, db.trackingDao().getAllLocationRecordsForEmployee("EMP-001").single().syncStatus)
    }

    // --- Priority G: Local Duplicate Active Session Guard ---

    @Test
    fun `startSessionTransaction blocks second active session atomically without overwriting existing`() = runBlocking {
        val dao = db.trackingDao()
        val firstSession = TrackingSessionEntity(
            sessionId = "sess-first",
            employeeId = "EMP-001",
            deviceId = "DEV-001",
            startedAtEpochMs = nowClock.get(),
            status = "ACTIVE"
        )
        val secondSession = TrackingSessionEntity(
            sessionId = "sess-second",
            employeeId = "EMP-001",
            deviceId = "DEV-001",
            startedAtEpochMs = nowClock.get() + 5_000L,
            status = "ACTIVE"
        )

        val r1 = dao.startSessionTransaction(firstSession)
        val r2 = dao.startSessionTransaction(secondSession)

        assertTrue(r1 is StartSessionResult.Started)
        assertTrue(r2 is StartSessionResult.AlreadyActive)
        assertEquals("sess-first", (r2 as StartSessionResult.AlreadyActive).existingSession.sessionId)
        assertEquals(1, dao.getAllActiveSessions().size)
        assertEquals(1, dao.getUnsyncedSessionEvents("EMP-001").size)
    }
}
