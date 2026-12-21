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
import com.agritrack.field.data.remote.SyncCapabilities
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncWorkerPartialAckTest {

    private class FakeAuthSessionStore(
        initialSession: StoredAuthSession?
    ) : AuthSessionStore {
        private var session: StoredAuthSession? = initialSession
        private var notice: ReauthNoticeState? = null
        var reauthMarkedCount: Int = 0
            private set

        override fun saveSession(
            employeeId: String,
            deviceId: String,
            accessToken: String,
            expiresAtIso: String,
            refreshToken: String
        ) {
            val exp = runCatching { Instant.parse(expiresAtIso).toEpochMilli() }
                .getOrElse { System.currentTimeMillis() + 3600_000L }
            session = StoredAuthSession(employeeId, deviceId, accessToken, exp, refreshToken)
            notice = null
        }

        override fun getSession(): StoredAuthSession? = session

        override fun markReauthRequired(employeeId: String, deviceId: String, reason: String) {
            reauthMarkedCount++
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
    private lateinit var authStore: FakeAuthSessionStore

    private val empId = "EMP-001"
    private val devId = "DEV-001"

    private val responseQueue = ArrayDeque<(RecordedRequest) -> MockResponse>()

    private fun enqueueResponse(response: MockResponse) {
        responseQueue.addLast { response }
    }

    private fun enqueueDynamicAck(builder: (batchId: String, request: RecordedRequest) -> MockResponse) {
        responseQueue.addLast { req ->
            val batchId = extractBatchId(req)
            builder(batchId, req)
        }
    }

    private fun extractBatchId(request: RecordedRequest): String {
        val bodyText = request.body.clone().readUtf8()
        return JsonParser.parseString(bodyText).asJsonObject.get("batchId").asString
    }

    @Before
    fun setup() {
        SyncCoordinator.clearAllForTest()
        context = ApplicationProvider.getApplicationContext()
        SharedPreferencesSyncCooldownStore(context).clearCooldown(empId)
        db = Room.inMemoryDatabaseBuilder(context, AgriTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        responseQueue.clear()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val handler = if (responseQueue.isNotEmpty()) responseQueue.removeFirst() else null
                return handler?.invoke(request) ?: MockResponse().setResponseCode(500)
            }
        }
        server.start()
        apiService = SyncApiService.create(server.url("/").toString())
        authStore = FakeAuthSessionStore(
            StoredAuthSession(
                employeeId = empId,
                deviceId = devId,
                accessToken = "valid-access-token",
                accessExpiresAtMs = System.currentTimeMillis() + 3_600_000L,
                refreshToken = "valid-refresh-token-123456"
            )
        )
    }

    @After
    fun tearDown() {
        SyncCoordinator.clearAllForTest()
        SharedPreferencesSyncCooldownStore(context).clearCooldown(empId)
        responseQueue.clear()
        server.shutdown()
        db.close()
    }

    private suspend fun insertRecords(vararg ids: String, status: SyncStatus = SyncStatus.PENDING) {
        val dao = db.trackingDao()
        ids.forEachIndexed { idx, id ->
            dao.insertLocationRecord(
                LocationRecordEntity(
                    recordId = id,
                    sessionId = "sess-1",
                    employeeId = empId,
                    deviceId = devId,
                    latitude = 15.5 + idx * 0.01,
                    longitude = 32.5 + idx * 0.01,
                    capturedAtIso = "2026-12-01T10:0$idx:00Z",
                    capturedAtEpochMs = 1_000_000L + idx * 1000L,
                    dateStr = "2026-12-01",
                    hour = 10,
                    minute = idx,
                    second = 0,
                    accuracyMeters = 5f,
                    provider = "fused",
                    batteryLevel = 90,
                    syncStatus = status
                )
            )
        }
    }

    private fun buildWorker(
        partialAckEnabled: Boolean,
        forceUserRecovery: Boolean = false,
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
                    delayedRetrySchedulerOverride = delayedRetrySchedulerOverride
                )
            }
        }

        return TestListenableWorkerBuilder<SyncWorker>(context)
            .setWorkerFactory(factory)
            .setInputData(
                workDataOf(
                    SyncWorker.KEY_EMPLOYEE_ID to empId,
                    SyncWorker.KEY_DEVICE_ID to devId,
                    SyncWorker.KEY_FORCE_USER_RECOVERY to forceUserRecovery
                )
            )
            .build()
    }

    private fun ackJson(
        batchId: String = "b-1",
        serverReceivedAt: String = "2026-12-01T12:00:00Z",
        acceptedIds: List<String> = emptyList(),
        duplicateIds: List<String> = emptyList(),
        rejectedRecords: List<Triple<String, String, String>> = emptyList(),
        totalPersisted: Int = acceptedIds.size + duplicateIds.size
    ): String {
        val acc = acceptedIds.joinToString(",") { "\"$it\"" }
        val dup = duplicateIds.joinToString(",") { "\"$it\"" }
        val rej = rejectedRecords.joinToString(",") { (id, code, reason) ->
            """{"recordId":"$id","code":"$code","reason":"$reason"}"""
        }
        return """
            {
              "batchId": "$batchId",
              "serverReceivedAt": "$serverReceivedAt",
              "acceptedIds": [$acc],
              "duplicateIds": [$dup],
              "rejectedRecords": [$rej],
              "totalPersistedForEmployee": $totalPersisted
            }
        """.trimIndent()
    }

    @Test
    fun `01 all records accepted in partial ack v1 sends capability header and marks all SYNCED`() = runBlocking {
        insertRecords("rec-0001", "rec-0002", "rec-0003")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(ackJson(batchId = batchId, acceptedIds = listOf("rec-0001", "rec-0002", "rec-0003")))
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val req = server.takeRequest()
        assertEquals(SyncCapabilities.PARTIAL_ACK_V1, req.getHeader(SyncCapabilities.HEADER_NAME))

        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertTrue(all.all { it.syncStatus == SyncStatus.SYNCED })
        assertTrue(db.trackingDao().getUnsyncedBatch(empId).isEmpty())
    }

    @Test
    fun `02 mixed accepted duplicate and rejected records updates each atomically`() = runBlocking {
        insertRecords("rec-acc-1", "rec-dup-2", "rec-rej-3")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        acceptedIds = listOf("rec-acc-1"),
                        duplicateIds = listOf("rec-dup-2"),
                        rejectedRecords = listOf(
                            Triple("rec-rej-3", "INVALID_COORDINATES", "Latitude 120 exceeds +-90")
                        )
                    )
                )
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(0, authStore.reauthMarkedCount)
        assertNotNull(authStore.getSession())

        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.SYNCED, byId["rec-acc-1"]?.syncStatus)
        assertEquals(SyncStatus.SYNCED, byId["rec-dup-2"]?.syncStatus)
        assertEquals(SyncStatus.PERMANENT_FAILED, byId["rec-rej-3"]?.syncStatus)
        assertEquals("INVALID_COORDINATES", byId["rec-rej-3"]?.rejectionCode)
        assertEquals("Latitude 120 exceeds +-90", byId["rec-rej-3"]?.rejectionReason)
        assertEquals("2026-12-01T12:00:00Z", byId["rec-rej-3"]?.rejectedAt)
        assertTrue(db.trackingDao().getUnsyncedBatch(empId).isEmpty())
    }

    @Test
    fun `03 all records rejected marks all PERMANENT_FAILED without deleting or looping`() = runBlocking {
        insertRecords("rec-bad-1", "rec-bad-2")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        rejectedRecords = listOf(
                            Triple("rec-bad-1", "INVALID_COORDINATES", "Out of bounds"),
                            Triple("rec-bad-2", "INVALID_TIMESTAMP", "Future year 2099")
                        )
                    )
                )
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertEquals(2, all.size)
        assertTrue(all.all { it.syncStatus == SyncStatus.PERMANENT_FAILED })
        assertTrue(db.trackingDao().getUnsyncedBatch(empId).isEmpty())

        // Second run must NOT make any HTTP call
        val countBefore = server.requestCount
        val second = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), second)
        assertEquals(countBefore, server.requestCount)
    }

    @Test
    fun `04 all duplicate records become SYNCED`() = runBlocking {
        insertRecords("rec-dup-1", "rec-dup-2")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(ackJson(batchId = batchId, duplicateIds = listOf("rec-dup-1", "rec-dup-2")))
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertTrue(all.all { it.syncStatus == SyncStatus.SYNCED })
    }

    @Test
    fun `05 missing ID in ACK is never marked SYNCED or rejected and stays retryable`() = runBlocking {
        insertRecords("rec-0001", "rec-0002", "rec-0003")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(ackJson(batchId = batchId, acceptedIds = listOf("rec-0001", "rec-0002")))
        }

        val first = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), first)

        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.SYNCED, byId["rec-0001"]?.syncStatus)
        assertEquals(SyncStatus.SYNCED, byId["rec-0002"]?.syncStatus)
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0003"]?.syncStatus)
        assertNull(byId["rec-0003"]?.rejectionCode)

        // Retry sends only the omitted record rec-0003
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(ackJson(batchId = batchId, acceptedIds = listOf("rec-0003")))
        }
        val second = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), second)
        server.takeRequest()
        val retryReq = server.takeRequest()
        val retryJson = JsonParser.parseString(retryReq.body.readUtf8()).asJsonObject
        val sentIds = retryJson.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
        assertEquals(listOf("rec-0003"), sentIds)
    }

    @Test
    fun `06 extra unknown ID in ACK rejects contract without altering unrelated local records`() = runBlocking {
        insertRecords("rec-0001", "rec-0002")
        // Unrelated record in a different status / outside batch (PENDING for another employee or already SYNCED)
        insertRecords("rec-unrelated", status = SyncStatus.SYNCED)

        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        acceptedIds = listOf("rec-0001", "rec-0002", "rec-foreign-999")
                    )
                )
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0001"]?.syncStatus)
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0002"]?.syncStatus)
        assertEquals(SyncStatus.SYNCED, byId["rec-unrelated"]?.syncStatus)
        assertNull(byId["rec-foreign-999"])
    }

    @Test
    fun `07 duplicate ID across accepted and rejected lists rejects entire ACK without partial write`() = runBlocking {
        insertRecords("rec-0001", "rec-0002")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        acceptedIds = listOf("rec-0001"),
                        rejectedRecords = listOf(
                            Triple("rec-0001", "INVALID_COORDINATES", "Conflict overlap")
                        )
                    )
                )
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0001"]?.syncStatus)
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0002"]?.syncStatus)
        assertNull(byId["rec-0001"]?.rejectionCode)
        assertTrue(byId["rec-0001"]?.lastError?.contains("Protocol Error") == true)
    }

    @Test
    fun `08 Room transaction failure rolls back both accepted and rejected writes atomically`() = runBlocking {
        insertRecords("rec-0001", "rec-0002")
        // Trigger a real SQLite abort right when the rejected update runs inside applyPartialSyncAck,
        // after rec-0001 was updated to SYNCED, verifying full Room @Transaction rollback.
        val sqliteDb = db.openHelper.writableDatabase
        sqliteDb.execSQL(
            """
            CREATE TRIGGER fail_on_reject
            BEFORE UPDATE ON location_records
            WHEN NEW.sync_status = 'PERMANENT_FAILED'
            BEGIN
                SELECT RAISE(ABORT, 'Simulated Room transaction failure');
            END;
            """.trimIndent()
        )

        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        acceptedIds = listOf("rec-0001"),
                        rejectedRecords = listOf(
                            Triple("rec-0002", "INVALID_COORDINATES", "Bad lat")
                        )
                    )
                )
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        sqliteDb.execSQL("DROP TRIGGER IF EXISTS fail_on_reject")

        // Neither record may have committed as SYNCED or PERMANENT_FAILED
        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0001"]?.syncStatus)
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0002"]?.syncStatus)
        assertNull(byId["rec-0002"]?.rejectionCode)
    }

    @Test
    fun `09 10 11 rejected accepted and duplicate records are never re-sent on next worker run`() = runBlocking {
        insertRecords("rec-acc-1", "rec-dup-2", "rec-rej-3")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        acceptedIds = listOf("rec-acc-1"),
                        duplicateIds = listOf("rec-dup-2"),
                        rejectedRecords = listOf(
                            Triple("rec-rej-3", "INVALID_COORDINATES", "Invalid coords")
                        )
                    )
                )
        }

        assertEquals(ListenableWorker.Result.success(), buildWorker(partialAckEnabled = true).doWork())
        assertEquals(1, server.requestCount)

        // Subsequent periodic/immediate sync runs must issue zero batch requests
        assertEquals(ListenableWorker.Result.success(), buildWorker(partialAckEnabled = true).doWork())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `12 legacy mode omits capability header and isolates single HTTP 400 INVALID_RECORD`() = runBlocking {
        insertRecords("rec-bad-single")
        enqueueResponse(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"Malformed coordinate","code":"INVALID_RECORD"}""")
        )

        val result = buildWorker(partialAckEnabled = false).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)

        val req = server.takeRequest()
        assertNull(req.getHeader(SyncCapabilities.HEADER_NAME))

        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.PERMANENT_FAILED, rec.syncStatus)
        assertEquals("INVALID_RECORD", rec.rejectionCode)
    }

    @Test
    fun `13 legacy mode binary split isolates invalid record and syncs valid siblings`() = runBlocking {
        insertRecords("rec-good-1", "rec-good-2", "rec-bad-3", "rec-good-4")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Legacy mode must NEVER send the Partial ACK V1 header
                if (request.getHeader(SyncCapabilities.HEADER_NAME) != null) {
                    return MockResponse().setResponseCode(500).setBody("""{"error":"Unexpected header in legacy mode"}""")
                }
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                return if ("rec-bad-3" in ids) {
                    MockResponse()
                        .setResponseCode(400)
                        .setBody("""{"error":"Malformed coordinate on rec-bad-3","code":"INVALID_RECORD"}""")
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(ackJson(batchId = batchId, acceptedIds = ids))
                }
            }
        }

        val result = buildWorker(partialAckEnabled = false).doWork()
        // Legacy INVALID_RECORD preserves legacy failure signal while valid records sync & bad one is isolated
        assertEquals(ListenableWorker.Result.failure(), result)

        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.SYNCED, byId["rec-good-1"]?.syncStatus)
        assertEquals(SyncStatus.SYNCED, byId["rec-good-2"]?.syncStatus)
        assertEquals(SyncStatus.PERMANENT_FAILED, byId["rec-bad-3"]?.syncStatus)
        assertEquals(SyncStatus.SYNCED, byId["rec-good-4"]?.syncStatus)
        assertTrue(db.trackingDao().getUnsyncedBatch(empId).isEmpty())
    }

    @Test
    fun `14 HTTP 401 refreshes once and when refresh fails marks reauth required preserving records`() = runBlocking {
        insertRecords("rec-0001")
        // Initial upload -> 401
        enqueueResponse(MockResponse().setResponseCode(401).setBody("""{"error":"Expired","code":"AUTH_REQUIRED"}"""))
        // Refresh -> 401
        enqueueResponse(MockResponse().setResponseCode(401).setBody("""{"error":"Refresh expired","code":"AUTH_REQUIRED"}"""))

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(1, authStore.reauthMarkedCount)

        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_AUTH, rec.syncStatus)
        val queueState = db.trackingDao().getSyncQueueState(empId)
        assertEquals(SyncQueueStateEntity.PAUSE_AUTH, queueState?.pauseType)
    }

    @Test
    fun `15 HTTP 403 pauses queue for auth without wiping tokens or deleting records`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(MockResponse().setResponseCode(403).setBody("""{"error":"Employee inactive","code":"EMPLOYEE_INACTIVE"}"""))

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(0, authStore.reauthMarkedCount)
        assertNotNull(authStore.getSession())

        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_AUTH, rec.syncStatus)
        assertEquals(SyncQueueStateEntity.PAUSE_AUTH, db.trackingDao().getSyncQueueState(empId)?.pauseType)
    }

    @Test
    fun `16 HTTP 404 UNKNOWN_ENDPOINT pauses configuration without marking GPS permanent failed`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(MockResponse().setResponseCode(404).setBody("""{"error":"Unknown endpoint","code":"UNKNOWN_ENDPOINT"}"""))

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)

        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, rec.syncStatus)
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, db.trackingDao().getSyncQueueState(empId)?.pauseType)

        // Periodic retry without config change short-circuits without hitting server
        val countAfterFirst = server.requestCount
        assertEquals(ListenableWorker.Result.failure(), buildWorker(partialAckEnabled = true).doWork())
        assertEquals(countAfterFirst, server.requestCount)
    }

    @Test
    fun `17 HTTP 429 marks RETRYABLE_FAILED and requests retry`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(MockResponse().setResponseCode(429).setBody("""{"error":"Rate limit"}"""))

        val result = buildWorker(
            partialAckEnabled = true,
            delayedRetrySchedulerOverride = { _, _, _ -> false }
        ).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(SyncStatus.RETRYABLE_FAILED, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().syncStatus)
    }

    @Test
    fun `18 HTTP 5xx marks RETRYABLE_FAILED and requests retry`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(MockResponse().setResponseCode(503).setBody("""{"error":"Service unavailable"}"""))

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(SyncStatus.RETRYABLE_FAILED, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().syncStatus)
    }

    @Test
    fun `19 network failure marks RETRYABLE_FAILED and preserves all GPS records`() = runBlocking {
        insertRecords("rec-0001", "rec-0002")
        enqueueResponse(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertEquals(2, all.size)
        assertTrue(all.all { it.syncStatus == SyncStatus.RETRYABLE_FAILED })
    }

    @Test
    fun `20 rejected GPS record does not delete or block valid session START and STOP events`() = runBlocking {
        val dao = db.trackingDao()
        dao.insertSessionEvent(
            SessionEventOutboxEntity(
                eventId = "evt-start-1",
                sessionId = "sess-1",
                employeeId = empId,
                deviceId = devId,
                eventType = "START",
                occurredAtIso = "2026-12-01T09:00:00Z",
                occurredAtEpochMs = 900_000L,
                sessionStartedAtIso = "2026-12-01T09:00:00Z"
            )
        )
        insertRecords("rec-ok-1", "rec-rej-2")
        dao.insertSessionEvent(
            SessionEventOutboxEntity(
                eventId = "evt-stop-1",
                sessionId = "sess-1",
                employeeId = empId,
                deviceId = devId,
                eventType = "STOP",
                occurredAtIso = "2026-12-01T11:00:00Z",
                occurredAtEpochMs = 1_100_000L,
                sessionStartedAtIso = "2026-12-01T09:00:00Z"
            )
        )

        val callOrder = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                callOrder.add(path)
                return when (path) {
                    "/api/sessions/start" -> MockResponse()
                        .setResponseCode(201)
                        .setBody("""{"sessionId":"sess-1","status":"active","startedAt":"2026-12-01T09:00:00Z"}""")
                    "/api/sync/batch" -> {
                        val batchId = extractBatchId(request)
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                ackJson(
                                    batchId = batchId,
                                    acceptedIds = listOf("rec-ok-1"),
                                    rejectedRecords = listOf(
                                        Triple("rec-rej-2", "INVALID_COORDINATES", "Bad coordinates")
                                    )
                                )
                            )
                    }
                    "/api/sessions/stop" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"found":true,"sessionId":"sess-1","status":"completed","endedAt":"2026-12-01T11:00:00Z"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf("/api/sessions/start", "/api/sync/batch", "/api/sessions/stop"), callOrder)

        // Both START and STOP outbox events synced; GPS records retained accurately
        assertTrue(dao.getUnsyncedSessionEvents(empId).isEmpty())
        val byId = dao.getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.SYNCED, byId["rec-ok-1"]?.syncStatus)
        assertEquals(SyncStatus.PERMANENT_FAILED, byId["rec-rej-2"]?.syncStatus)
    }

    @Test
    fun `21 HTTP 400 INVALID_BATCH pauses configuration without bisecting records`() = runBlocking {
        insertRecords("rec-0001", "rec-0002")
        enqueueResponse(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"Malformed batch payload","code":"INVALID_BATCH"}""")
        )

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(1, server.requestCount)

        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertTrue(all.all { it.syncStatus == SyncStatus.BLOCKED_CONFIGURATION })
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, db.trackingDao().getSyncQueueState(empId)?.pauseType)
    }

    @Test
    fun `22 SESSION_INVALID isolates only invalid session event while preserving valid GPS sync`() = runBlocking {
        val dao = db.trackingDao()
        dao.insertSessionEvent(
            SessionEventOutboxEntity(
                eventId = "evt-bad-stop",
                sessionId = "sess-missing",
                employeeId = empId,
                deviceId = devId,
                eventType = "STOP",
                occurredAtIso = "2026-12-01T11:00:00Z",
                occurredAtEpochMs = 1_100_000L,
                sessionStartedAtIso = "2026-12-01T09:00:00Z"
            )
        )
        insertRecords("rec-ok-1")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/sync/batch" -> {
                        val batchId = extractBatchId(request)
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(ackJson(batchId = batchId, acceptedIds = listOf("rec-ok-1")))
                    }
                    "/api/sessions/stop" -> MockResponse()
                        .setResponseCode(404)
                        .setBody("""{"error":"Tracking session not found","code":"SESSION_INVALID"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(SyncStatus.SYNCED, dao.getAllLocationRecordsForEmployee(empId).single().syncStatus)
        assertTrue(dao.getUnsyncedSessionEvents(empId).isEmpty())
    }

    @Test
    fun `23 HTTP 401 token refresh succeeds and retries batch with partial-ack-v1 header intact`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(MockResponse().setResponseCode(401).setBody("""{"error":"Expired","code":"AUTH_REQUIRED"}"""))
        enqueueResponse(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "token": "fresh-access-token",
                      "refreshToken": "fresh-refresh-token-123456",
                      "employeeId": "$empId",
                      "deviceId": "$devId",
                      "expiresAt": "2026-12-02T12:00:00Z"
                    }
                    """.trimIndent()
                )
        )
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(ackJson(batchId = batchId, acceptedIds = listOf("rec-0001")))
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("fresh-access-token", authStore.getSession()?.accessToken)

        val firstBatchReq = server.takeRequest()
        val refreshReq = server.takeRequest()
        val retriedBatchReq = server.takeRequest()
        assertEquals("/api/sync/batch", firstBatchReq.path)
        assertEquals("/api/auth/refresh", refreshReq.path)
        assertEquals("/api/sync/batch", retriedBatchReq.path)
        assertEquals(SyncCapabilities.PARTIAL_ACK_V1, retriedBatchReq.getHeader(SyncCapabilities.HEADER_NAME))
        assertEquals("Bearer fresh-access-token", retriedBatchReq.getHeader("Authorization"))
        assertEquals(SyncStatus.SYNCED, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().syncStatus)
    }

    @Test
    fun `24 legacy response without rejectedRecords field syncs accepted and duplicate records cleanly`() = runBlocking {
        insertRecords("rec-leg-1", "rec-leg-2")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "batchId": "$batchId",
                      "serverReceivedAt": "2026-12-02T11:00:00Z",
                      "acceptedIds": ["rec-leg-1"],
                      "duplicateIds": ["rec-leg-2"],
                      "totalPersistedForEmployee": 2
                    }
                    """.trimIndent()
                )
        }

        val result = buildWorker(partialAckEnabled = false).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val req = server.takeRequest()
        assertNull(req.getHeader(SyncCapabilities.HEADER_NAME))
        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertTrue(all.all { it.syncStatus == SyncStatus.SYNCED })
    }

    @Test
    fun `25 partial ack v1 response with empty rejectedRecords syncs accepted and duplicate records cleanly`() = runBlocking {
        insertRecords("rec-pa-1", "rec-pa-2")
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        acceptedIds = listOf("rec-pa-1"),
                        duplicateIds = listOf("rec-pa-2"),
                        rejectedRecords = emptyList()
                    )
                )
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertTrue(all.all { it.syncStatus == SyncStatus.SYNCED })
    }

    @Test
    fun `26 batchId mismatch in ACK rejects ACK before Room writes and retries`() = runBlocking {
        insertRecords("rec-0001", "rec-0002")
        enqueueResponse(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = "wrong-batch-id-999",
                        acceptedIds = listOf("rec-0001"),
                        rejectedRecords = listOf(Triple("rec-0002", "INVALID_COORDINATES", "Bad lat"))
                    )
                )
        )

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0001"]?.syncStatus)
        assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-0002"]?.syncStatus)
        assertNull(byId["rec-0002"]?.rejectionCode)
        assertTrue(byId["rec-0001"]?.lastError?.contains("batchId") == true)
    }

    @Test
    fun `27 missing or blank batchId in ACK rejects ACK before Room writes and retries`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "batchId": "   ",
                      "serverReceivedAt": "2026-12-01T12:00:00Z",
                      "acceptedIds": ["rec-0001"],
                      "duplicateIds": [],
                      "rejectedRecords": []
                    }
                    """.trimIndent()
                )
        )

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.RETRYABLE_FAILED, rec.syncStatus)
        assertTrue(rec.lastError?.contains("batchId") == true)
    }

    @Test
    fun `28 UNSUPPORTED_SYNC_CAPABILITY triggers single Legacy fallback omitting header with same batchId and recordIds`() = runBlocking {
        insertRecords("rec-0001", "rec-0002")
        enqueueResponse(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"Unsupported sync capability partial-ack-v1","code":"UNSUPPORTED_SYNC_CAPABILITY"}""")
        )
        enqueueDynamicAck { batchId, _ ->
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    ackJson(
                        batchId = batchId,
                        acceptedIds = listOf("rec-0001", "rec-0002")
                    )
                )
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(2, server.requestCount)

        val firstReq = server.takeRequest()
        val fallbackReq = server.takeRequest()
        assertEquals(SyncCapabilities.PARTIAL_ACK_V1, firstReq.getHeader(SyncCapabilities.HEADER_NAME))
        assertNull(fallbackReq.getHeader(SyncCapabilities.HEADER_NAME))

        val firstJson = JsonParser.parseString(firstReq.body.readUtf8()).asJsonObject
        val fallbackJson = JsonParser.parseString(fallbackReq.body.readUtf8()).asJsonObject
        assertEquals(firstJson.get("batchId").asString, fallbackJson.get("batchId").asString)
        val firstIds = firstJson.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
        val fallbackIds = fallbackJson.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
        assertEquals(firstIds, fallbackIds)

        val all = db.trackingDao().getAllLocationRecordsForEmployee(empId)
        assertTrue(all.all { it.syncStatus == SyncStatus.SYNCED })
    }

    @Test
    fun `29 UNSUPPORTED_SYNC_CAPABILITY fallback happens at most once and avoids infinite loop`() = runBlocking {
        insertRecords("rec-0001")
        // First response: 400 UNSUPPORTED_SYNC_CAPABILITY (with capability header)
        enqueueResponse(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"Unsupported sync capability","code":"UNSUPPORTED_SYNC_CAPABILITY"}""")
        )
        // Second response (fallback without capability header): still returns 400 UNSUPPORTED_SYNC_CAPABILITY
        enqueueResponse(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"Unsupported sync capability","code":"UNSUPPORTED_SYNC_CAPABILITY"}""")
        )

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(2, server.requestCount)

        val firstReq = server.takeRequest()
        val secondReq = server.takeRequest()
        assertEquals(SyncCapabilities.PARTIAL_ACK_V1, firstReq.getHeader(SyncCapabilities.HEADER_NAME))
        assertNull(secondReq.getHeader(SyncCapabilities.HEADER_NAME))

        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, rec.syncStatus)
        assertEquals(SyncQueueStateEntity.PAUSE_CONFIGURATION, db.trackingDao().getSyncQueueState(empId)?.pauseType)
    }

    @Test
    fun `30 other HTTP 400 errors do not trigger Legacy Mode fallback when capability header is sent`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"Invalid batch format","code":"INVALID_BATCH"}""")
        )

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(1, server.requestCount)

        val req = server.takeRequest()
        assertEquals(SyncCapabilities.PARTIAL_ACK_V1, req.getHeader(SyncCapabilities.HEADER_NAME))
        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, rec.syncStatus)
    }

    @Test
    fun `31 UNSUPPORTED_SYNC_CAPABILITY without capability header does not trigger fallback`() = runBlocking {
        insertRecords("rec-0001")
        enqueueResponse(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"Unsupported capability","code":"UNSUPPORTED_SYNC_CAPABILITY"}""")
        )

        val result = buildWorker(partialAckEnabled = false).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(1, server.requestCount)

        val req = server.takeRequest()
        assertNull(req.getHeader(SyncCapabilities.HEADER_NAME))
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().syncStatus)
    }

    @Test
    fun `32 UNSUPPORTED_SYNC_CAPABILITY fallback followed by INVALID_RECORD runs Legacy Binary Split without capability header`() = runBlocking {
        insertRecords("rec-good-1", "rec-bad-2")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val capHeader = request.getHeader(SyncCapabilities.HEADER_NAME)
                if (capHeader != null) {
                    return MockResponse()
                        .setResponseCode(400)
                        .setBody("""{"error":"Unsupported capability","code":"UNSUPPORTED_SYNC_CAPABILITY"}""")
                }
                val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                val batchId = body.get("batchId").asString
                val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                return if ("rec-bad-2" in ids) {
                    MockResponse()
                        .setResponseCode(400)
                        .setBody("""{"error":"Bad latitude","code":"INVALID_RECORD"}""")
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(ackJson(batchId = batchId, acceptedIds = ids))
                }
            }
        }

        val result = buildWorker(partialAckEnabled = true).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)

        // 1 initial w/ header -> 1 fallback w/o header (400 INVALID_RECORD) -> 2 bisection sub-slices w/o header = 4 requests
        assertEquals(4, server.requestCount)
        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        val req3 = server.takeRequest()
        val req4 = server.takeRequest()
        assertEquals(SyncCapabilities.PARTIAL_ACK_V1, req1.getHeader(SyncCapabilities.HEADER_NAME))
        assertNull(req2.getHeader(SyncCapabilities.HEADER_NAME))
        assertNull(req3.getHeader(SyncCapabilities.HEADER_NAME))
        assertNull(req4.getHeader(SyncCapabilities.HEADER_NAME))

        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncStatus.SYNCED, byId["rec-good-1"]?.syncStatus)
        assertEquals(SyncStatus.PERMANENT_FAILED, byId["rec-bad-2"]?.syncStatus)
        assertEquals("INVALID_RECORD", byId["rec-bad-2"]?.rejectionCode)
    }

    @Test
    fun `33 session stop outbox request serializes endAtIso and omits endedAtIso`() = runBlocking {
        val dao = db.trackingDao()
        dao.insertSessionEvent(
            SessionEventOutboxEntity(
                eventId = "evt-stop-contract",
                sessionId = "sess-stop-1",
                employeeId = empId,
                deviceId = devId,
                eventType = "STOP",
                occurredAtIso = "2026-12-03T11:30:00Z",
                occurredAtEpochMs = 1_764_761_400_000L,
                sessionStartedAtIso = "2026-12-03T09:00:00Z"
            )
        )
        enqueueResponse(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"found":true,"sessionId":"sess-stop-1","status":"completed","endedAt":"2026-12-03T11:30:00Z"}""")
        )

        val result = buildWorker(partialAckEnabled = false).doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val req = server.takeRequest()
        assertEquals("/api/sessions/stop", req.path)
        val obj = JsonParser.parseString(req.body.readUtf8()).asJsonObject
        assertTrue(obj.has("endAtIso"))
        assertEquals("2026-12-03T11:30:00Z", obj.get("endAtIso").asString)
        assertEquals(false, obj.has("endedAtIso"))
    }
}
