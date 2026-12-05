package com.agritrack.field.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.agritrack.field.data.local.dao.RejectedRecordPersistence
import com.agritrack.field.data.local.entity.LocationRecordEntity
import com.agritrack.field.data.local.entity.SyncStatus
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomMigrationAndDaoTest {

    private lateinit var context: Context
    private val dbName = "agritrack_migration_test.db"

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    private fun createV4DatabaseWithExistingRows(): SupportSQLiteOpenHelper {
        val callback = object : SupportSQLiteOpenHelper.Callback(4) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `employees` (
                        `employee_id` TEXT NOT NULL PRIMARY KEY,
                        `full_name_en` TEXT NOT NULL,
                        `full_name_ar` TEXT NOT NULL,
                        `employee_number` TEXT NOT NULL,
                        `assigned_device_id` TEXT NOT NULL,
                        `account_status` TEXT NOT NULL,
                        `session_status` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tracking_sessions` (
                        `session_id` TEXT NOT NULL PRIMARY KEY,
                        `employee_id` TEXT NOT NULL,
                        `device_id` TEXT NOT NULL,
                        `started_at_epoch_ms` INTEGER NOT NULL,
                        `ended_at_epoch_ms` INTEGER,
                        `status` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `location_records` (
                        `record_id` TEXT NOT NULL PRIMARY KEY,
                        `session_id` TEXT NOT NULL,
                        `employee_id` TEXT NOT NULL,
                        `device_id` TEXT NOT NULL,
                        `latitude` REAL NOT NULL,
                        `longitude` REAL NOT NULL,
                        `captured_at_iso` TEXT NOT NULL,
                        `captured_at_epoch_ms` INTEGER NOT NULL,
                        `date_str` TEXT NOT NULL,
                        `hour` INTEGER NOT NULL,
                        `minute` INTEGER NOT NULL,
                        `second` INTEGER NOT NULL,
                        `accuracy_meters` REAL NOT NULL,
                        `provider` TEXT NOT NULL,
                        `battery_level` INTEGER,
                        `sync_status` TEXT NOT NULL,
                        `server_synced_at` TEXT,
                        `retry_count` INTEGER NOT NULL DEFAULT 0,
                        `last_error` TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_location_records_employee_id` ON `location_records` (`employee_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_location_records_session_id` ON `location_records` (`session_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_location_records_sync_status` ON `location_records` (`sync_status`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `session_events_outbox` (
                        `event_id` TEXT NOT NULL PRIMARY KEY,
                        `session_id` TEXT NOT NULL,
                        `employee_id` TEXT NOT NULL,
                        `device_id` TEXT NOT NULL,
                        `event_type` TEXT NOT NULL,
                        `occurred_at_iso` TEXT NOT NULL,
                        `occurred_at_epoch_ms` INTEGER NOT NULL,
                        `session_started_at_iso` TEXT NOT NULL,
                        `sync_status` TEXT NOT NULL,
                        `server_synced_at` TEXT,
                        `retry_count` INTEGER NOT NULL DEFAULT 0,
                        `last_error` TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_session_events_outbox_employee_id_sync_status_occurred_at_epoch_ms` ON `session_events_outbox` (`employee_id`, `sync_status`, `occurred_at_epoch_ms`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_session_events_outbox_session_id` ON `session_events_outbox` (`session_id`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_queue_state` (
                        `employee_id` TEXT NOT NULL PRIMARY KEY,
                        `pause_type` TEXT NOT NULL,
                        `http_status` INTEGER,
                        `error_code` TEXT,
                        `reason` TEXT,
                        `paused_app_version_code` INTEGER,
                        `paused_api_base_url` TEXT,
                        `updated_at_epoch_ms` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )

                // Insert pre-existing v4 records across all prior states
                db.execSQL(
                    """
                    INSERT INTO `location_records` VALUES
                    ('rec-v4-pending', 'sess-1', 'EMP-001', 'DEV-1', 15.5, 32.5, '2026-12-01T08:00:00Z', 1000, '2026-12-01', 8, 0, 0, 5.0, 'fused', 88, 'PENDING', NULL, 0, NULL),
                    ('rec-v4-retryable', 'sess-1', 'EMP-001', 'DEV-1', 15.6, 32.6, '2026-12-01T08:10:00Z', 2000, '2026-12-01', 8, 10, 0, 6.0, 'fused', 85, 'RETRYABLE_FAILED', NULL, 2, 'HTTP 503'),
                    ('rec-v4-synced', 'sess-1', 'EMP-001', 'DEV-1', 15.7, 32.7, '2026-12-01T08:20:00Z', 3000, '2026-12-01', 8, 20, 0, 4.0, 'gps', 84, 'SYNCED', '2026-12-01T08:21:00Z', 0, NULL),
                    ('rec-v4-perm', 'sess-1', 'EMP-001', 'DEV-1', 99.0, 32.8, '2026-12-01T08:30:00Z', 4000, '2026-12-01', 8, 30, 0, 10.0, 'gps', 80, 'PERMANENT_FAILED', NULL, 1, 'HTTP 400 [INVALID_RECORD]')
                    """.trimIndent()
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }

        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(callback)
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config)
    }

    @Test
    fun `migration 4 to 5 preserves existing records and syncability`() = runBlocking {
        val helper = createV4DatabaseWithExistingRows()
        helper.writableDatabase.close()
        helper.close()

        val migratedDb = Room.databaseBuilder(context, AgriTrackDatabase::class.java, dbName)
            .addMigrations(
                AgriTrackDatabase.MIGRATION_1_2,
                AgriTrackDatabase.MIGRATION_2_3,
                AgriTrackDatabase.MIGRATION_3_4,
                AgriTrackDatabase.MIGRATION_4_5
            )
            .allowMainThreadQueries()
            .build()

        try {
            val dao = migratedDb.trackingDao()
            val all = dao.getAllLocationRecordsForEmployee("EMP-001")
            assertEquals(4, all.size)

            val byId = all.associateBy { it.recordId }
            assertEquals(SyncStatus.PENDING, byId["rec-v4-pending"]?.syncStatus)
            assertEquals(15.5, byId["rec-v4-pending"]!!.latitude, 0.0001)
            assertNull(byId["rec-v4-pending"]?.rejectionCode)

            assertEquals(SyncStatus.RETRYABLE_FAILED, byId["rec-v4-retryable"]?.syncStatus)
            assertEquals(2, byId["rec-v4-retryable"]?.retryCount)
            assertEquals("HTTP 503", byId["rec-v4-retryable"]?.lastError)

            assertEquals(SyncStatus.SYNCED, byId["rec-v4-synced"]?.syncStatus)
            assertEquals("2026-12-01T08:21:00Z", byId["rec-v4-synced"]?.serverSyncedAt)

            assertEquals(SyncStatus.PERMANENT_FAILED, byId["rec-v4-perm"]?.syncStatus)
            assertEquals("HTTP 400 [INVALID_RECORD]", byId["rec-v4-perm"]?.lastError)

            // Only PENDING and RETRYABLE_FAILED remain selectable for synchronization
            val unsynced = dao.getUnsyncedBatch("EMP-001", 100)
            assertEquals(listOf("rec-v4-pending", "rec-v4-retryable"), unsynced.map { it.recordId })
            assertEquals(2, dao.countUnsyncedRecordsOnce("EMP-001"))
        } finally {
            migratedDb.close()
        }
    }

    @Test
    fun `rejected record persists audit metadata and stays excluded from unsynced queries`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AgriTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val dao = db.trackingDao()
            val pending = LocationRecordEntity(
                recordId = "rec-keep-1",
                sessionId = "sess-1",
                employeeId = "EMP-001",
                deviceId = "DEV-1",
                latitude = 15.1,
                longitude = 32.1,
                capturedAtIso = "2026-12-01T09:00:00Z",
                capturedAtEpochMs = 1000L,
                dateStr = "2026-12-01",
                hour = 9,
                minute = 0,
                second = 0,
                accuracyMeters = 5f,
                provider = "fused",
                batteryLevel = 90
            )
            val bad = pending.copy(
                recordId = "rec-bad-1",
                latitude = 120.0,
                capturedAtEpochMs = 2000L
            )
            dao.insertLocationRecord(pending)
            dao.insertLocationRecord(bad)

            dao.applyPartialSyncAck(
                employeeId = "EMP-001",
                sentBatchIds = listOf("rec-keep-1", "rec-bad-1"),
                confirmedIds = listOf("rec-keep-1"),
                serverReceivedAt = "2026-12-01T09:05:00Z",
                rejectedRecords = listOf(
                    RejectedRecordPersistence(
                        recordId = "rec-bad-1",
                        code = "INVALID_COORDINATES",
                        reason = "Latitude must be between -90 and 90",
                        rejectedAt = "2026-12-01T09:05:00Z",
                        errorSummary = "[INVALID_COORDINATES] Latitude must be between -90 and 90"
                    )
                )
            )

            // Rejected record must remain retained locally with full audit metadata
            val all = dao.getAllLocationRecordsForEmployee("EMP-001")
            assertEquals(2, all.size)

            val persistedBad = all.first { it.recordId == "rec-bad-1" }
            assertEquals(SyncStatus.PERMANENT_FAILED, persistedBad.syncStatus)
            assertEquals("INVALID_COORDINATES", persistedBad.rejectionCode)
            assertEquals("Latitude must be between -90 and 90", persistedBad.rejectionReason)
            assertEquals("2026-12-01T09:05:00Z", persistedBad.rejectedAt)
            assertNotNull(persistedBad.lastError)

            // Excluded from batch/retry/unsynced selection forever
            assertTrue(dao.getUnsyncedBatch("EMP-001", 100).isEmpty())
            assertEquals(0, dao.countUnsyncedRecordsOnce("EMP-001"))

            // Even if markBatchRetryableFailed or markBatchSynced is called erroneously, PERMANENT_FAILED is immutable
            dao.markBatchRetryableFailed("EMP-001", listOf("rec-bad-1"), "Should not downgrade")
            dao.markBatchSynced("EMP-001", listOf("rec-bad-1"), "2026-12-01T10:00:00Z")
            val rechecked = dao.getLocationRecordsByIds("EMP-001", listOf("rec-bad-1")).single()
            assertEquals(SyncStatus.PERMANENT_FAILED, rechecked.syncStatus)
            assertEquals("INVALID_COORDINATES", rechecked.rejectionCode)
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration 1 through 5 preserves legacy location records`() = runBlocking {
        val v1DbName = "agritrack_v1_migration_test.db"
        context.deleteDatabase(v1DbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(v1DbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS `employees` (
                                `employee_id` TEXT NOT NULL PRIMARY KEY,
                                `full_name_en` TEXT NOT NULL,
                                `full_name_ar` TEXT NOT NULL,
                                `employee_number` TEXT NOT NULL,
                                `assigned_device_id` TEXT NOT NULL,
                                `account_status` TEXT NOT NULL,
                                `session_status` TEXT NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS `tracking_sessions` (
                                `session_id` TEXT NOT NULL PRIMARY KEY,
                                `employee_id` TEXT NOT NULL,
                                `device_id` TEXT NOT NULL,
                                `started_at_epoch_ms` INTEGER NOT NULL,
                                `ended_at_epoch_ms` INTEGER,
                                `status` TEXT NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS `location_records` (
                                `record_id` TEXT NOT NULL PRIMARY KEY,
                                `session_id` TEXT NOT NULL,
                                `employee_id` TEXT NOT NULL,
                                `device_id` TEXT NOT NULL,
                                `latitude` REAL NOT NULL,
                                `longitude` REAL NOT NULL,
                                `captured_at_iso` TEXT NOT NULL,
                                `captured_at_epoch_ms` INTEGER NOT NULL,
                                `date_str` TEXT NOT NULL,
                                `hour` INTEGER NOT NULL,
                                `minute` INTEGER NOT NULL,
                                `second` INTEGER NOT NULL,
                                `accuracy_meters` REAL NOT NULL,
                                `provider` TEXT NOT NULL,
                                `battery_level` INTEGER,
                                `sync_status` TEXT NOT NULL,
                                `server_synced_at` TEXT
                            )
                            """.trimIndent()
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_location_records_employee_id` ON `location_records` (`employee_id`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_location_records_session_id` ON `location_records` (`session_id`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_location_records_sync_status` ON `location_records` (`sync_status`)")
                        db.execSQL(
                            """
                            INSERT INTO `location_records` VALUES
                            ('rec-v1-legacy-fail', 'sess-1', 'EMP-001', 'DEV-1', 15.2, 32.2, '2026-12-01T07:00:00Z', 500, '2026-12-01', 7, 0, 0, 5.0, 'fused', 95, 'FAILED', NULL)
                            """.trimIndent()
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        val migrated = Room.databaseBuilder(context, AgriTrackDatabase::class.java, v1DbName)
            .addMigrations(
                AgriTrackDatabase.MIGRATION_1_2,
                AgriTrackDatabase.MIGRATION_2_3,
                AgriTrackDatabase.MIGRATION_3_4,
                AgriTrackDatabase.MIGRATION_4_5
            )
            .allowMainThreadQueries()
            .build()
        try {
            val batch = migrated.trackingDao().getUnsyncedBatch("EMP-001", 100)
            assertEquals(1, batch.size)
            assertEquals("rec-v1-legacy-fail", batch.single().recordId)
            assertEquals(SyncStatus.RETRYABLE_FAILED, batch.single().syncStatus)
        } finally {
            migrated.close()
            context.deleteDatabase(v1DbName)
        }
    }
}
