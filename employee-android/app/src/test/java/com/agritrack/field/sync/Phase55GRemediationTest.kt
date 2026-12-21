package com.agritrack.field.sync

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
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
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase55GRemediationTest {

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
    private lateinit var prefsCooldownStore: SharedPreferencesSyncCooldownStore
    private lateinit var activeAuthStore: ThreadSafeFakeAuthStore
    private val nowClock = AtomicLong(Instant.parse("2026-12-21T10:00:00Z").toEpochMilli())

    private val empId = "EMP-55G"
    private val devId = "DEV-55G"
    private val wmEmpId = "EMP-55G-WM"
    private val wmDevId = "DEV-55G-WM"

    @Before
    fun setup() {
        SyncCoordinator.clearAllForTest()
        context = ApplicationProvider.getApplicationContext()
        prefsCooldownStore = SharedPreferencesSyncCooldownStore(context)
        clearPrefsForTestEmployees()

        db = Room.inMemoryDatabaseBuilder(context, AgriTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
        apiService = SyncApiService.create(server.url("/").toString())
        activeAuthStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "tok-1", nowClock.get() + 3_600_000L, "rt-1")
        )
    }

    @After
    fun tearDown() {
        runCatching {
            SyncScheduler.cancelSync(context, wmEmpId)
            SyncScheduler.cancelSync(context, empId)
        }
        clearPrefsForTestEmployees()
        SyncCoordinator.clearAllForTest()
        server.shutdown()
        db.close()
    }

    private fun clearPrefsForTestEmployees() {
        listOf(empId, wmEmpId, "EMP-55G-B").forEach { id ->
            prefsCooldownStore.clearCooldown(id)
            prefsCooldownStore.clearRefreshFailureCount(id)
            prefsCooldownStore.pruneObsoleteRetryCounts(id, emptySet(), emptySet())
        }
    }

    private fun initTestWorkManager(workerFactory: WorkerFactory? = null): WorkManager {
        val builder = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
        if (workerFactory != null) {
            builder.setWorkerFactory(workerFactory)
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(context, builder.build())
        return WorkManager.getInstance(context)
    }

    private fun createTestWorkerFactory(
        authStoreProvider: () -> AuthSessionStore = { activeAuthStore },
        cooldownStore: SyncCooldownStore = prefsCooldownStore,
        delayedRetrySchedulerOverride: ((String, String, Long) -> Boolean)? = null
    ): WorkerFactory = object : WorkerFactory() {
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
                authStoreOverride = authStoreProvider(),
                partialAckEnabledOverride = false,
                clockMs = { nowClock.get() },
                cooldownStoreOverride = cooldownStore,
                delayedRetrySchedulerOverride = delayedRetrySchedulerOverride
            )
        }
    }

    private fun buildWorker(
        employeeId: String = empId,
        inputDeviceId: String = devId,
        authStore: AuthSessionStore = activeAuthStore,
        forceUserRecovery: Boolean = false,
        tags: List<String> = emptyList(),
        cooldownStoreOverride: SyncCooldownStore = prefsCooldownStore,
        delayedRetrySchedulerOverride: ((String, String, Long) -> Boolean)? = null
    ): SyncWorker {
        val builder = TestListenableWorkerBuilder<SyncWorker>(context)
            .setWorkerFactory(
                createTestWorkerFactory(
                    authStoreProvider = { authStore },
                    cooldownStore = cooldownStoreOverride,
                    delayedRetrySchedulerOverride = delayedRetrySchedulerOverride
                )
            )
            .setInputData(
                workDataOf(
                    SyncWorker.KEY_EMPLOYEE_ID to employeeId,
                    SyncWorker.KEY_DEVICE_ID to inputDeviceId,
                    SyncWorker.KEY_FORCE_USER_RECOVERY to forceUserRecovery
                )
            )
        if (tags.isNotEmpty()) {
            builder.setTags(tags)
        }
        return builder.build()
    }

    private fun awaitWorkState(
        wm: WorkManager,
        workName: String,
        workId: UUID,
        expected: WorkInfo.State,
        timeoutMs: Long = 5_000L
    ): WorkInfo {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val info = wm.getWorkInfosForUniqueWork(workName).get().orEmpty()
                .firstOrNull { it.id == workId }
            if (info?.state == expected) return info
            Thread.sleep(25L)
        }
        val snapshot = wm.getWorkInfosForUniqueWork(workName).get().orEmpty()
            .joinToString { "${it.id}:${it.state}" }
        throw AssertionError("Timed out waiting for $workId to reach $expected. Current: [$snapshot]")
    }

    private suspend fun insertRecords(
        employeeId: String = empId,
        deviceId: String = devId,
        vararg ids: String,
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
                    provider = "fused",
                    batteryLevel = 88,
                    syncStatus = SyncStatus.PENDING,
                    retryCount = retryCount
                )
            )
        }
    }

    private suspend fun insertStopEvent(
        eventId: String = "evt-stop-55g",
        sessionId: String = "sess-1",
        employeeId: String = empId,
        deviceId: String = devId,
        startedAtIso: String = "2026-12-21T08:00:00Z",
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
                syncStatus = SyncStatus.PENDING,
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

    // --- F-01: Reliable HTTP 429 Self-Rescheduling on WorkManager ---

    @Test
    fun `F01 consecutive HTTP 429 from running rate-limit worker reliably queues follow-up without duplicates`() = runBlocking {
        activeAuthStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(wmEmpId, wmDevId, "tok-wm", nowClock.get() + 3_600_000L, "rt-wm")
        )
        insertRecords(employeeId = wmEmpId, deviceId = wmDevId, ids = arrayOf("rec-wm-1"))

        val wm = initTestWorkManager(createTestWorkerFactory())
        val testDriver = WorkManagerTestInitHelper.getTestDriver(context)!!
        val workName = SyncScheduler.rateLimitRetryWorkName(wmEmpId)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(429)
                    .addHeader("Retry-After", "60")
                    .setBody("""{"code":"RATE_LIMITED"}""")
        }

        val initialScheduled = SyncScheduler.scheduleDelayedRetry(
            context = context,
            employeeId = wmEmpId,
            deviceId = wmDevId,
            delayMs = 60_000L,
            isSelfReschedule = false,
            replaceIfEnqueued = true
        )
        assertTrue(initialScheduled)
        val firstWork = wm.getWorkInfosForUniqueWork(workName).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, firstWork.state)
        assertTrue(firstWork.tags.contains(SyncScheduler.TAG_RATE_LIMIT_RETRY))

        // Trigger W1 while its unique work is RUNNING; W1 hits HTTP 429 and self-reschedules W2
        testDriver.setInitialDelayMet(firstWork.id)
        testDriver.setAllConstraintsMet(firstWork.id)
        awaitWorkState(wm, workName, firstWork.id, WorkInfo.State.SUCCEEDED)

        val infosAfterFirst = wm.getWorkInfosForUniqueWork(workName).get().orEmpty()
        val pendingAfterFirst = infosAfterFirst.filter {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }
        assertEquals(1, pendingAfterFirst.size)
        val secondWork = pendingAfterFirst.single()
        assertNotEquals(firstWork.id, secondWork.id)
        assertEquals(WorkInfo.State.ENQUEUED, secondWork.state)
        assertTrue(secondWork.tags.contains(SyncScheduler.TAG_RATE_LIMIT_RETRY))
        assertEquals(1, server.requestCount)
        assertEquals(0, db.trackingDao().getAllLocationRecordsForEmployee(wmEmpId).single().retryCount)

        // Advance past cooldown and trigger W2; another 429 must reliably queue W3
        nowClock.addAndGet(61_000L)
        testDriver.setInitialDelayMet(secondWork.id)
        testDriver.setAllConstraintsMet(secondWork.id)
        awaitWorkState(wm, workName, secondWork.id, WorkInfo.State.SUCCEEDED)

        val pendingAfterSecond = wm.getWorkInfosForUniqueWork(workName).get().orEmpty().filter {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }
        assertEquals(1, pendingAfterSecond.size)
        assertNotEquals(secondWork.id, pendingAfterSecond.single().id)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `F01 early wakeup before cooldown expires self-reschedules without hitting server`() = runBlocking {
        activeAuthStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(wmEmpId, wmDevId, "tok-wm", nowClock.get() + 3_600_000L, "rt-wm")
        )
        insertRecords(employeeId = wmEmpId, deviceId = wmDevId, ids = arrayOf("rec-wm-early"))

        val wm = initTestWorkManager(createTestWorkerFactory())
        val testDriver = WorkManagerTestInitHelper.getTestDriver(context)!!
        val workName = SyncScheduler.rateLimitRetryWorkName(wmEmpId)

        // Active cooldown 120s in the future
        SyncCoordinator.recordRateLimitCooldown(wmEmpId, nowClock.get() + 120_000L, prefsCooldownStore)
        assertTrue(SyncScheduler.scheduleDelayedRetry(context, wmEmpId, wmDevId, 120_000L, replaceIfEnqueued = true))
        val w1 = wm.getWorkInfosForUniqueWork(workName).get().single()

        // Wake up early (only 30s elapsed) -> must NOT call server and must queue follow-up retry
        nowClock.addAndGet(30_000L)
        testDriver.setInitialDelayMet(w1.id)
        testDriver.setAllConstraintsMet(w1.id)
        awaitWorkState(wm, workName, w1.id, WorkInfo.State.SUCCEEDED)

        val pending = wm.getWorkInfosForUniqueWork(workName).get().orEmpty().filter {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }
        assertEquals(1, pending.size)
        assertNotEquals(w1.id, pending.single().id)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `F01 extending idle cooldown replaces ENQUEUED retry while manual check keeps existing retry`() {
        val wm = initTestWorkManager()
        val workName = SyncScheduler.rateLimitRetryWorkName(wmEmpId)

        assertTrue(SyncScheduler.scheduleDelayedRetry(context, wmEmpId, wmDevId, 30_000L, replaceIfEnqueued = true))
        val w1 = wm.getWorkInfosForUniqueWork(workName).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, w1.state)

        // Non-replacing check during active cooldown must preserve W1 without creating duplicates
        assertTrue(SyncScheduler.scheduleDelayedRetry(context, wmEmpId, wmDevId, 45_000L, replaceIfEnqueued = false))
        val afterKeep = wm.getWorkInfosForUniqueWork(workName).get().orEmpty().filter {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }
        assertEquals(1, afterKeep.size)
        assertEquals(w1.id, afterKeep.single().id)

        // Extended 429 cooldown with replaceIfEnqueued=true replaces W1 with W2
        assertTrue(SyncScheduler.scheduleDelayedRetry(context, wmEmpId, wmDevId, 300_000L, replaceIfEnqueued = true))
        val afterReplace = wm.getWorkInfosForUniqueWork(workName).get().orEmpty().filter {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }
        assertEquals(1, afterReplace.size)
        assertNotEquals(w1.id, afterReplace.single().id)
    }

    @Test
    fun `F01 worker returns Result retry when delayed retry scheduling fails`() = runBlocking {
        insertRecords(ids = arrayOf("rec-sched-fail"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).addHeader("Retry-After", "60")
        }

        val result = buildWorker(
            delayedRetrySchedulerOverride = { _, _, _ -> false }
        ).doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(0, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().retryCount)
    }

    // --- F-02: Real SharedPreferencesSyncCooldownStore & Backward Clock Jumps ---

    @Test
    fun `F02 SharedPreferencesSyncCooldownStore persists across cache wipe and fresh store instance`() {
        val until = nowClock.get() + 180_000L
        SyncCoordinator.recordRateLimitCooldown(empId, until, prefsCooldownStore)
        SyncCoordinator.clearAllCooldownsForTest()

        val freshStore = SharedPreferencesSyncCooldownStore(context)
        assertEquals(until, freshStore.getCooldownUntilMs(empId))
        val remaining = SyncCoordinator.remainingRateLimitDelayMs(empId, nowClock.get(), freshStore)
        assertEquals(180_000L, remaining)
    }

    @Test
    fun `F02 backward clock jump of 20 minutes clamps both memory and persisted deadline to MAX_DELAY_MS`() {
        val base = nowClock.get()
        SyncCoordinator.recordRateLimitCooldown(empId, base + 120_000L, prefsCooldownStore)

        // Simulate 20-minute backward wall-clock jump (exceeds 15m MAX_DELAY_MS)
        val jumpedBackNow = base - TimeUnit.MINUTES.toMillis(20)
        val remaining = SyncCoordinator.remainingRateLimitDelayMs(empId, jumpedBackNow, prefsCooldownStore)
        assertEquals(RetryAfterParser.MAX_DELAY_MS, remaining)

        val expectedClamped = jumpedBackNow + RetryAfterParser.MAX_DELAY_MS
        assertEquals(expectedClamped, prefsCooldownStore.getCooldownUntilMs(empId))

        // Wipe cache and reload from disk — clamped deadline survives and clears right after MAX_DELAY_MS
        SyncCoordinator.clearAllCooldownsForTest()
        val reloaded = SharedPreferencesSyncCooldownStore(context)
        assertEquals(0L, SyncCoordinator.remainingRateLimitDelayMs(empId, expectedClamped + 1L, reloaded))
        assertNull(reloaded.getCooldownUntilMs(empId))
    }

    @Test
    fun `F02 backward clock jump of 24 hours after cache wipe never stalls beyond MAX_DELAY_MS`() {
        val base = nowClock.get()
        prefsCooldownStore.setCooldownUntilMs(empId, base + 60_000L)
        SyncCoordinator.clearAllCooldownsForTest()

        val dayEarlier = base - TimeUnit.HOURS.toMillis(24)
        val freshStore = SharedPreferencesSyncCooldownStore(context)
        val remaining = SyncCoordinator.remainingRateLimitDelayMs(empId, dayEarlier, freshStore)
        assertEquals(RetryAfterParser.MAX_DELAY_MS, remaining)
        assertEquals(dayEarlier + RetryAfterParser.MAX_DELAY_MS, freshStore.getCooldownUntilMs(empId))
        assertEquals(0L, SyncCoordinator.remainingRateLimitDelayMs(empId, dayEarlier + RetryAfterParser.MAX_DELAY_MS + 1L, freshStore))
    }

    @Test
    fun `F02 forward jump clears expired cooldown without wiping a concurrent newer cooldown`() {
        val base = nowClock.get()
        prefsCooldownStore.setCooldownUntilMs(empId, base + 60_000L)

        // Older expiry threshold must NOT clear a newer cooldown
        prefsCooldownStore.clearCooldownIfAtMost(empId, base + 30_000L)
        assertEquals(base + 60_000L, prefsCooldownStore.getCooldownUntilMs(empId))

        // Forward jump past deadline clears cleanly
        assertEquals(0L, SyncCoordinator.remainingRateLimitDelayMs(empId, base + 120_000L, prefsCooldownStore))
        assertNull(prefsCooldownStore.getCooldownUntilMs(empId))
    }

    // --- F-03: Retry Counter Correctness & Recovery Resets ---

    @Test
    fun `F03 ordinary network failure and HTTP 429 do not burn retry_count budget`() = runBlocking {
        insertRecords(ids = arrayOf("rec-net"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        }

        repeat(6) {
            val r = buildWorker().doWork()
            assertEquals(ListenableWorker.Result.retry(), r)
        }
        val afterNet = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.RETRYABLE_FAILED, afterNet.syncStatus)
        assertEquals(0, afterNet.retryCount)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(429).addHeader("Retry-After", "60")
        }
        val r429 = buildWorker(delayedRetrySchedulerOverride = { _, _, _ -> true }).doWork()
        assertEquals(ListenableWorker.Result.success(), r429)
        assertEquals(0, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().retryCount)
    }

    @Test
    fun `F03 full HTTP 503 batch sequence pauses on attempt 5 with exact count and resets on forceUserRecovery`() = runBlocking {
        insertRecords(ids = arrayOf("rec-503"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Down"}""")
        }

        // Attempts 1..4 retry and persist exact incremented retry_count
        for (attempt in 1 until SyncWorker.MAX_TRANSIENT_5XX_RETRIES) {
            val result = buildWorker().doWork()
            assertEquals(ListenableWorker.Result.retry(), result)
            val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
            assertEquals(SyncStatus.RETRYABLE_FAILED, rec.syncStatus)
            assertEquals(attempt, rec.retryCount)
        }

        // Attempt 5 pauses queue with exact retryCount == 5
        val pauseResult = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.failure(), pauseResult)
        val pausedRec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, pausedRec.syncStatus)
        assertEquals(SyncWorker.MAX_TRANSIENT_5XX_RETRIES, pausedRec.retryCount)
        assertEquals("SERVER_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)

        // Operator recovery resets retry_count strictly for BLOCKED_CONFIGURATION rows -> gets full 5 retries again
        val afterRecovery = buildWorker(forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.retry(), afterRecovery)
        val resetRec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.RETRYABLE_FAILED, resetRec.syncStatus)
        assertEquals(1, resetRec.retryCount)
    }

    @Test
    fun `F03 full InvalidProtocol ACK sequence survives worker restarts and new batchIds`() = runBlocking {
        insertRecords(ids = arrayOf("rec-proto"))
        val seenBatchIds = mutableSetOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val batchId = JsonParser.parseString(request.body.readUtf8()).asJsonObject.get("batchId").asString
                seenBatchIds.add(batchId)
                return MockResponse().setResponseCode(200).setBody(legacyAck("mismatched-$batchId", listOf("rec-proto")))
            }
        }

        for (attempt in 1 until SyncWorker.MAX_PROTOCOL_RETRIES) {
            val res = buildWorker().doWork()
            assertEquals(ListenableWorker.Result.retry(), res)
            assertEquals(attempt, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().retryCount)
        }

        val finalRes = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.failure(), finalRes)
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, seenBatchIds.size)
        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, rec.syncStatus)
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, rec.retryCount)
        assertEquals("PROTOCOL_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    @Test
    fun `F03 mixed batch with one older record and fresh records does not pause on attempt 1`() = runBlocking {
        insertRecords(ids = arrayOf("rec-old"), retryCount = SyncWorker.MAX_TRANSIENT_5XX_RETRIES - 1)
        insertRecords(ids = arrayOf("rec-fresh-1", "rec-fresh-2"), retryCount = 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(503).setBody("""{"error":"Temp"}""")
        }

        val first = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.retry(), first)
        assertNull(db.trackingDao().getSyncQueueState(empId))
        val byId = db.trackingDao().getAllLocationRecordsForEmployee(empId).associateBy { it.recordId }
        assertEquals(SyncWorker.MAX_TRANSIENT_5XX_RETRIES, byId["rec-old"]?.retryCount)
        assertEquals(1, byId["rec-fresh-1"]?.retryCount)
        assertEquals(1, byId["rec-fresh-2"]?.retryCount)
        assertTrue(byId.values.all { it.syncStatus == SyncStatus.RETRYABLE_FAILED })
    }

    @Test
    fun `F03 unclassified HTTP 418 pauses batch at MAX_UNCLASSIFIED_HTTP_RETRIES`() = runBlocking {
        insertRecords(ids = arrayOf("rec-418"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(418).setBody("""{"error":"Teapot"}""")
        }

        for (attempt in 1 until SyncWorker.MAX_UNCLASSIFIED_HTTP_RETRIES) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
            assertEquals(attempt, db.trackingDao().getAllLocationRecordsForEmployee(empId).single().retryCount)
        }
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        val rec = db.trackingDao().getAllLocationRecordsForEmployee(empId).single()
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, rec.syncStatus)
        assertEquals(SyncWorker.MAX_UNCLASSIFIED_HTTP_RETRIES, rec.retryCount)
        assertEquals("UNEXPECTED_HTTP_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    @Test
    fun `F03 unclassified HTTP 418 pauses outbox at MAX_UNCLASSIFIED_HTTP_RETRIES`() = runBlocking {
        insertStopEvent(eventId = "evt-418", retryCount = 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(418).setBody("""{"error":"Teapot"}""")
        }

        for (attempt in 1 until SyncWorker.MAX_UNCLASSIFIED_HTTP_RETRIES) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
            assertEquals(attempt, db.trackingDao().getSessionEventById("evt-418")?.retryCount)
        }
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        val evt = db.trackingDao().getSessionEventById("evt-418")
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, evt?.syncStatus)
        assertEquals(SyncWorker.MAX_UNCLASSIFIED_HTTP_RETRIES, evt?.retryCount)
        assertEquals("UNEXPECTED_HTTP_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    @Test
    fun `F03 refresh HTTP 503 pauses at MAX_REFRESH_5XX_RETRIES preserving tokens and clears on forceUserRecovery`() = runBlocking {
        activeAuthStore = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "rt-keep")
        )
        insertRecords(ids = arrayOf("rec-rf-503"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/api/auth/refresh") {
                    MockResponse().setResponseCode(503).setBody("""{"error":"Auth down"}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
        }

        for (attempt in 1 until SyncWorker.MAX_REFRESH_5XX_RETRIES) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
            assertEquals(attempt, prefsCooldownStore.getRefreshFailureCount(empId))
        }

        val paused = buildWorker().doWork()
        assertEquals(ListenableWorker.Result.failure(), paused)
        assertEquals("REFRESH_RETRY_EXHAUSTED", db.trackingDao().getSyncQueueState(empId)?.errorCode)
        assertEquals("rt-keep", activeAuthStore.getSession()?.refreshToken)
        assertEquals(0, activeAuthStore.reauthCount.get())

        // Operator recovery resets refresh failure count and retries cleanly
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
                          "expiresAt": "2026-12-21T14:00:00Z"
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

        val recovered = buildWorker(forceUserRecovery = true).doWork()
        assertEquals(ListenableWorker.Result.success(), recovered)
        assertEquals(0, prefsCooldownStore.getRefreshFailureCount(empId))
        assertEquals("fresh-rt", activeAuthStore.getSession()?.refreshToken)
    }

    @Test
    fun `F03 outbox STOP sessionId mismatch retries from 0 to exact MAX_PROTOCOL_RETRIES`() = runBlocking {
        insertStopEvent(eventId = "evt-stop-seq", retryCount = 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(
                    """{"found":true,"sessionId":"sess-other","status":"completed"}"""
                )
        }

        for (attempt in 1 until SyncWorker.MAX_PROTOCOL_RETRIES) {
            assertEquals(ListenableWorker.Result.retry(), buildWorker().doWork())
            assertEquals(attempt, db.trackingDao().getSessionEventById("evt-stop-seq")?.retryCount)
        }
        assertEquals(ListenableWorker.Result.failure(), buildWorker().doWork())
        val evt = db.trackingDao().getSessionEventById("evt-stop-seq")
        assertNotNull(evt)
        assertEquals(SyncStatus.BLOCKED_CONFIGURATION, evt?.syncStatus)
        assertEquals(SyncWorker.MAX_PROTOCOL_RETRIES, evt?.retryCount)
        assertEquals("SESSION_STOP_ID_MISMATCH", db.trackingDao().getSyncQueueState(empId)?.errorCode)
    }

    // --- F-04: Auth State Race Hardening ---

    @Test
    fun `F04 stale batch 403 arriving after concurrent sign-in does not set PAUSE_AUTH on new session`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "old-tok", nowClock.get() + 3_600_000L, "old-rt")
        )
        insertRecords(ids = arrayOf("rec-403-race"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Simulate concurrent sign-in bumping session generation while 403 was in flight
                store.saveSession(empId, devId, "new-tok", "2026-12-21T15:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(403).setBody("""{"code":"FORBIDDEN","error":"Stale"}""")
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals("new-rt", store.getSession()?.refreshToken)
        assertEquals(0, store.reauthCount.get())
    }

    @Test
    fun `F04 stale batch 403 arriving after logout does not write PAUSE_AUTH over logged-out state`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "old-tok", nowClock.get() + 3_600_000L, "old-rt")
        )
        insertRecords(ids = arrayOf("rec-403-logout"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                store.clear()
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(403).setBody("""{"code":"FORBIDDEN"}""")
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.failure(), result)
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertNull(store.getSession())
    }

    @Test
    fun `F04 stale refresh 403 arriving after generation bump does not pause newly signed-in session`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "old-rt")
        )
        insertRecords(ids = arrayOf("rec-rf-403-race"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                store.saveSession(empId, devId, "new-tok", "2026-12-21T15:00:00Z", "new-rt")
                SyncCoordinator.bumpSessionGeneration(empId)
                return MockResponse().setResponseCode(403).setBody("""{"code":"DEVICE_DISABLED"}""")
            }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.retry(), result)
        assertNull(db.trackingDao().getSyncQueueState(empId))
        assertEquals("new-rt", store.getSession()?.refreshToken)
        assertEquals(0, store.reauthCount.get())
    }

    @Test
    fun `F04 refresh 200 after generation-only bump never overwrites stored credentials`() = runBlocking {
        val store = ThreadSafeFakeAuthStore(
            StoredAuthSession(empId, devId, "expired-tok", nowClock.get() - 5_000L, "old-rt")
        )
        insertRecords(ids = arrayOf("rec-gen-bump"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/auth/refresh" -> {
                        SyncCoordinator.bumpSessionGeneration(empId)
                        MockResponse().setResponseCode(200).setBody(
                            """
                            {
                              "token": "stale-tok",
                              "refreshToken": "stale-rt",
                              "employeeId": "$empId",
                              "deviceId": "$devId",
                              "expiresAt": "2026-12-21T14:00:00Z"
                            }
                            """.trimIndent()
                        )
                    }
                    "/api/sync/batch" -> {
                        assertEquals("Bearer expired-tok", request.getHeader("Authorization"))
                        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                        val batchId = body.get("batchId").asString
                        val ids = body.getAsJsonArray("records").map { it.asJsonObject.get("recordId").asString }
                        MockResponse().setResponseCode(200).setBody(legacyAck(batchId, ids))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
        }

        val result = buildWorker(authStore = store).doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("old-rt", store.getSession()?.refreshToken)
        assertEquals(0, store.saveCount.get())
    }
}
