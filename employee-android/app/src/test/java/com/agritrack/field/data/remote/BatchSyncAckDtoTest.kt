package com.agritrack.field.data.remote

import com.agritrack.field.BuildConfig
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchSyncAckDtoTest {

    private val gson = Gson()

    @Test
    fun `parses full partial ack v1 response`() {
        val json = """
            {
              "batchId": "batch-123",
              "serverReceivedAt": "2026-12-01T10:15:30Z",
              "acceptedIds": ["rec-1", "rec-2"],
              "duplicateIds": ["rec-3"],
              "rejectedRecords": [
                {
                  "recordId": "rec-4",
                  "code": "INVALID_COORDINATES",
                  "reason": "Latitude out of bounds"
                }
              ],
              "totalPersistedForEmployee": 42
            }
        """.trimIndent()

        val dto = gson.fromJson(json, BatchSyncAckDto::class.java)

        assertEquals("batch-123", dto.batchId)
        assertEquals("2026-12-01T10:15:30Z", dto.serverReceivedAt)
        assertEquals(listOf("rec-1", "rec-2"), dto.acceptedIds)
        assertEquals(listOf("rec-3"), dto.duplicateIds)
        assertEquals(1, dto.rejectedRecords?.size)
        assertEquals("rec-4", dto.rejectedRecords?.first()?.recordId)
        assertEquals("INVALID_COORDINATES", dto.rejectedRecords?.first()?.code)
        assertEquals("Latitude out of bounds", dto.rejectedRecords?.first()?.reason)
        assertEquals(42, dto.totalPersistedForEmployee)
    }

    @Test
    fun `parses empty rejectedRecords list`() {
        val json = """
            {
              "batchId": "b-1",
              "serverReceivedAt": "2026-12-01T10:00:00Z",
              "acceptedIds": ["rec-1"],
              "duplicateIds": [],
              "rejectedRecords": [],
              "totalPersistedForEmployee": 1
            }
        """.trimIndent()

        val dto = gson.fromJson(json, BatchSyncAckDto::class.java)
        assertNotNull(dto.rejectedRecords)
        assertTrue(dto.rejectedRecords!!.isEmpty())
    }

    @Test
    fun `parses empty acceptedIds list`() {
        val json = """
            {
              "batchId": "b-2",
              "serverReceivedAt": "2026-12-01T10:00:00Z",
              "acceptedIds": [],
              "duplicateIds": ["rec-1"],
              "rejectedRecords": [],
              "totalPersistedForEmployee": 1
            }
        """.trimIndent()

        val dto = gson.fromJson(json, BatchSyncAckDto::class.java)
        assertNotNull(dto.acceptedIds)
        assertTrue(dto.acceptedIds!!.isEmpty())
        assertEquals(listOf("rec-1"), dto.duplicateIds)
    }

    @Test
    fun `parses empty duplicateIds list`() {
        val json = """
            {
              "batchId": "b-3",
              "serverReceivedAt": "2026-12-01T10:00:00Z",
              "acceptedIds": ["rec-1"],
              "duplicateIds": [],
              "rejectedRecords": [],
              "totalPersistedForEmployee": 1
            }
        """.trimIndent()

        val dto = gson.fromJson(json, BatchSyncAckDto::class.java)
        assertNotNull(dto.duplicateIds)
        assertTrue(dto.duplicateIds!!.isEmpty())
        assertEquals(listOf("rec-1"), dto.acceptedIds)
    }

    @Test
    fun `parses rejected record with code and reason`() {
        val json = """
            {
              "batchId": "b-4",
              "serverReceivedAt": "2026-12-01T10:00:00Z",
              "acceptedIds": [],
              "duplicateIds": [],
              "rejectedRecords": [
                {
                  "recordId": "rec-bad-99",
                  "code": "INVALID_TIMESTAMP",
                  "reason": "Captured timestamp is malformed or outside allowed range"
                }
              ],
              "totalPersistedForEmployee": 0
            }
        """.trimIndent()

        val dto = gson.fromJson(json, BatchSyncAckDto::class.java)
        val rejected = dto.rejectedRecords?.single()
        assertNotNull(rejected)
        assertEquals("rec-bad-99", rejected?.recordId)
        assertEquals("INVALID_TIMESTAMP", rejected?.code)
        assertEquals("Captured timestamp is malformed or outside allowed range", rejected?.reason)
    }

    @Test
    fun `handles null and missing fields safely without throwing`() {
        val jsonMissingFields = """
            {
              "batchId": "b-5",
              "acceptedIds": ["rec-1"]
            }
        """.trimIndent()
        val dtoMissing = gson.fromJson(jsonMissingFields, BatchSyncAckDto::class.java)
        assertEquals("b-5", dtoMissing.batchId)
        assertNull(dtoMissing.serverReceivedAt)
        assertEquals(listOf("rec-1"), dtoMissing.acceptedIds)
        assertNull(dtoMissing.duplicateIds)
        assertNull(dtoMissing.rejectedRecords)
        assertNull(dtoMissing.totalPersistedForEmployee)

        val jsonExplicitNulls = """
            {
              "batchId": null,
              "serverReceivedAt": null,
              "acceptedIds": null,
              "duplicateIds": null,
              "rejectedRecords": [
                {
                  "recordId": "rec-2",
                  "code": null,
                  "reason": null
                }
              ],
              "totalPersistedForEmployee": null
            }
        """.trimIndent()
        val dtoNulls = gson.fromJson(jsonExplicitNulls, BatchSyncAckDto::class.java)
        assertNull(dtoNulls.batchId)
        assertNull(dtoNulls.acceptedIds)
        assertNull(dtoNulls.duplicateIds)
        assertEquals("rec-2", dtoNulls.rejectedRecords?.single()?.recordId)
        assertNull(dtoNulls.rejectedRecords?.single()?.code)
        assertNull(dtoNulls.rejectedRecords?.single()?.reason)
    }

    @Test
    fun `partial ack v1 feature flag defaults to false and production gate requires backend verification`() {
        assertFalse(BuildConfig.ENABLE_PARTIAL_ACK_V1)
        assertFalse(BuildConfig.BACKEND_PARTIAL_ACK_VERIFIED)
        assertFalse(SyncCapabilities.isPartialAckV1Enabled())
        assertNull(SyncCapabilities.batchCapabilityHeader())

        // Even if feature flag is turned on, release build stays blocked until backend verification is approved.
        assertFalse(
            SyncCapabilities.isPartialAckV1Enabled(
                featureFlag = true,
                isReleaseBuild = true,
                backendProtocolApprovedForProd = false
            )
        )
        assertTrue(
            SyncCapabilities.isPartialAckV1Enabled(
                featureFlag = true,
                isReleaseBuild = true,
                backendProtocolApprovedForProd = true
            )
        )
        assertEquals(
            SyncCapabilities.PARTIAL_ACK_V1,
            SyncCapabilities.batchCapabilityHeader(partialAckEnabled = true)
        )
        assertNull(SyncCapabilities.batchCapabilityHeader(partialAckEnabled = false))
    }
}
