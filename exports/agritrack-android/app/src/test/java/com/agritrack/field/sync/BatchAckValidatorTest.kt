package com.agritrack.field.sync

import com.agritrack.field.data.remote.BatchSyncAckDto
import com.agritrack.field.data.remote.RejectedRecordDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchAckValidatorTest {

    @Test
    fun `valid complete ack with accepted duplicate rejected`() {
        val ack = BatchSyncAckDto(
            batchId = "b-1",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = listOf("rec-2"),
            rejectedRecords = listOf(
                RejectedRecordDto(
                    recordId = "rec-3",
                    code = "INVALID_COORDINATES",
                    reason = "Latitude exceeds +-90"
                )
            ),
            totalPersistedForEmployee = 2
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-1",
            sentBatchIds = listOf("rec-1", "rec-2", "rec-3"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.Valid)
        val valid = result as BatchAckValidationResult.Valid
        assertEquals(listOf("rec-1", "rec-2"), valid.confirmedIds)
        assertEquals(1, valid.rejectedRecords.size)
        assertEquals("rec-3", valid.rejectedRecords.single().recordId)
        assertEquals("INVALID_COORDINATES", valid.rejectedRecords.single().code)
        assertEquals("Latitude exceeds +-90", valid.rejectedRecords.single().reason)
        assertTrue(valid.omittedIds.isEmpty())
    }

    @Test
    fun `valid ack with empty rejectedRecords`() {
        val ack = BatchSyncAckDto(
            batchId = "b-empty-rej",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = listOf("rec-2"),
            rejectedRecords = emptyList(),
            totalPersistedForEmployee = 2
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-empty-rej",
            sentBatchIds = listOf("rec-1", "rec-2"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.Valid)
        val valid = result as BatchAckValidationResult.Valid
        assertEquals(listOf("rec-1", "rec-2"), valid.confirmedIds)
        assertTrue(valid.rejectedRecords.isEmpty())
        assertTrue(valid.omittedIds.isEmpty())
    }

    @Test
    fun `legacy mode ack without rejectedRecords succeeds`() {
        val ack = BatchSyncAckDto(
            batchId = "b-legacy",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = listOf("rec-2"),
            rejectedRecords = null,
            totalPersistedForEmployee = 2
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-legacy",
            sentBatchIds = listOf("rec-1", "rec-2"),
            ack = ack,
            partialAckEnabled = false
        )

        assertTrue(result is BatchAckValidationResult.Valid)
        val valid = result as BatchAckValidationResult.Valid
        assertEquals(listOf("rec-1", "rec-2"), valid.confirmedIds)
        assertTrue(valid.rejectedRecords.isEmpty())
        assertTrue(valid.omittedIds.isEmpty())
    }

    @Test
    fun `rejects duplicate recordId within acceptedIds`() {
        val ack = BatchSyncAckDto(
            batchId = "b-dup-in-acc",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1", "rec-1"),
            duplicateIds = emptyList(),
            rejectedRecords = emptyList()
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-dup-in-acc",
            sentBatchIds = listOf("rec-1", "rec-2"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.InvalidProtocol)
        assertTrue((result as BatchAckValidationResult.InvalidProtocol).reason.contains("duplicate/overlapping"))
    }

    @Test
    fun `rejects duplicate recordId within rejectedRecords`() {
        val ack = BatchSyncAckDto(
            batchId = "b-dup-in-rej",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = emptyList(),
            duplicateIds = emptyList(),
            rejectedRecords = listOf(
                RejectedRecordDto("rec-1", "INVALID_COORDINATES", "Bad lat"),
                RejectedRecordDto("rec-1", "INVALID_COORDINATES", "Duplicate entry")
            )
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-dup-in-rej",
            sentBatchIds = listOf("rec-1"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.InvalidProtocol)
    }

    @Test
    fun `rejects overlap across acceptedIds and duplicateIds`() {
        val ack = BatchSyncAckDto(
            batchId = "b-overlap-acc-dup",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = listOf("rec-1"),
            rejectedRecords = emptyList()
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-overlap-acc-dup",
            sentBatchIds = listOf("rec-1"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.InvalidProtocol)
    }

    @Test
    fun `rejects overlap across duplicateIds and rejectedRecords`() {
        val ack = BatchSyncAckDto(
            batchId = "b-overlap-dup-rej",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = emptyList(),
            duplicateIds = listOf("rec-1"),
            rejectedRecords = listOf(
                RejectedRecordDto("rec-1", "INVALID_RECORD", "Overlap")
            )
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-overlap-dup-rej",
            sentBatchIds = listOf("rec-1"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.InvalidProtocol)
    }

    @Test
    fun `rejects unknown recordId not in sent batch`() {
        val ack = BatchSyncAckDto(
            batchId = "b-unknown",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1", "rec-stranger"),
            duplicateIds = emptyList(),
            rejectedRecords = emptyList()
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-unknown",
            sentBatchIds = listOf("rec-1"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.InvalidProtocol)
        assertTrue((result as BatchAckValidationResult.InvalidProtocol).reason.contains("unexpected"))
    }

    @Test
    fun `flags omitted recordIds without confirming or rejecting them`() {
        val ack = BatchSyncAckDto(
            batchId = "b-incomplete",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = emptyList(),
            rejectedRecords = emptyList()
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-incomplete",
            sentBatchIds = listOf("rec-1", "rec-2"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.Valid)
        val valid = result as BatchAckValidationResult.Valid
        assertEquals(listOf("rec-1"), valid.confirmedIds)
        assertTrue(valid.rejectedRecords.isEmpty())
        assertEquals(listOf("rec-2"), valid.omittedIds)
    }

    @Test
    fun `rejects malformed rejectedRecords entry with blank recordId`() {
        val ack = BatchSyncAckDto(
            batchId = "b-bad-entry",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = emptyList(),
            duplicateIds = emptyList(),
            rejectedRecords = listOf(
                RejectedRecordDto(recordId = "   ", code = "INVALID_RECORD", reason = "Missing id")
            )
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "b-bad-entry",
            sentBatchIds = listOf("rec-1"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.InvalidProtocol)
    }

    @Test
    fun `accepts ack when batchId matches sent batchId`() {
        val ack = BatchSyncAckDto(
            batchId = "batch-match-123",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = emptyList(),
            rejectedRecords = emptyList()
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "batch-match-123",
            sentBatchIds = listOf("rec-1"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.Valid)
    }

    @Test
    fun `rejects ack as InvalidProtocol when batchId differs from sent batchId`() {
        val ack = BatchSyncAckDto(
            batchId = "batch-other-999",
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = emptyList(),
            rejectedRecords = emptyList()
        )

        val result = BatchAckValidator.validate(
            expectedBatchId = "batch-sent-123",
            sentBatchIds = listOf("rec-1"),
            ack = ack,
            partialAckEnabled = true
        )

        assertTrue(result is BatchAckValidationResult.InvalidProtocol)
        assertTrue((result as BatchAckValidationResult.InvalidProtocol).reason.contains("batchId"))
    }

    @Test
    fun `rejects ack as InvalidProtocol when batchId is null or blank`() {
        val nullBatchAck = BatchSyncAckDto(
            batchId = null,
            serverReceivedAt = "2026-12-02T10:00:00Z",
            acceptedIds = listOf("rec-1"),
            duplicateIds = emptyList(),
            rejectedRecords = emptyList()
        )
        val blankBatchAck = nullBatchAck.copy(batchId = "   ")

        val nullResult = BatchAckValidator.validate(
            expectedBatchId = "batch-sent-123",
            sentBatchIds = listOf("rec-1"),
            ack = nullBatchAck,
            partialAckEnabled = false
        )
        val blankResult = BatchAckValidator.validate(
            expectedBatchId = "batch-sent-123",
            sentBatchIds = listOf("rec-1"),
            ack = blankBatchAck,
            partialAckEnabled = true
        )

        assertTrue(nullResult is BatchAckValidationResult.InvalidProtocol)
        assertTrue(blankResult is BatchAckValidationResult.InvalidProtocol)
    }
}
