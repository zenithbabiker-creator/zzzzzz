package com.agritrack.field.sync

import com.agritrack.field.data.local.dao.RejectedRecordPersistence
import com.agritrack.field.data.remote.BatchSyncAckDto
import java.time.Instant

sealed interface BatchAckValidationResult {
    data class Valid(
        val confirmedIds: List<String>,
        val rejectedRecords: List<RejectedRecordPersistence>,
        val omittedIds: List<String>,
        val serverReceivedAt: String
    ) : BatchAckValidationResult

    data class InvalidProtocol(
        val reason: String
    ) : BatchAckValidationResult
}

object BatchAckValidator {

    fun validate(
        expectedBatchId: String,
        sentBatchIds: List<String>,
        ack: BatchSyncAckDto,
        partialAckEnabled: Boolean,
        fallbackTimestampIso: String = Instant.now().toString()
    ): BatchAckValidationResult {
        val normalizedExpectedBatchId = expectedBatchId.trim()
        if (normalizedExpectedBatchId.isEmpty()) {
            return BatchAckValidationResult.InvalidProtocol(
                "Protocol Error: expected sent batchId is blank"
            )
        }
        val responseBatchId = ack.batchId?.trim()
        if (responseBatchId.isNullOrEmpty()) {
            return BatchAckValidationResult.InvalidProtocol(
                "Protocol Error: ACK response missing or blank batchId"
            )
        }
        if (responseBatchId != normalizedExpectedBatchId) {
            return BatchAckValidationResult.InvalidProtocol(
                "Protocol Error: ACK batchId '$responseBatchId' does not match expected '$normalizedExpectedBatchId'"
            )
        }

        val sentSet = sentBatchIds.toSet()

        val rawAccepted = ack.acceptedIds
        if (rawAccepted != null && rawAccepted.any { it.isNullOrBlank() }) {
            return BatchAckValidationResult.InvalidProtocol(
                "Protocol Error: acceptedIds contains null or blank recordId"
            )
        }
        val accepted = rawAccepted?.map { it!!.trim() }.orEmpty()

        val rawDuplicate = ack.duplicateIds
        if (rawDuplicate != null && rawDuplicate.any { it.isNullOrBlank() }) {
            return BatchAckValidationResult.InvalidProtocol(
                "Protocol Error: duplicateIds contains null or blank recordId"
            )
        }
        val duplicate = rawDuplicate?.map { it!!.trim() }.orEmpty()

        val rejectedDtos = if (partialAckEnabled) {
            val rawRejected = ack.rejectedRecords
            if (rawRejected != null && rawRejected.any { it == null || it.recordId.isNullOrBlank() }) {
                return BatchAckValidationResult.InvalidProtocol(
                    "Protocol Error: rejectedRecords contains entry with missing or blank recordId"
                )
            }
            rawRejected?.map { it!! }.orEmpty()
        } else {
            emptyList()
        }

        val seenInAck = HashMap<String, String>(sentBatchIds.size)
        for (id in accepted) {
            val prev = seenInAck.put(id, "acceptedIds")
            if (prev != null) {
                return BatchAckValidationResult.InvalidProtocol(
                    "Protocol Error: duplicate/overlapping recordId '$id' across $prev and acceptedIds"
                )
            }
        }
        for (id in duplicate) {
            val prev = seenInAck.put(id, "duplicateIds")
            if (prev != null) {
                return BatchAckValidationResult.InvalidProtocol(
                    "Protocol Error: duplicate/overlapping recordId '$id' across $prev and duplicateIds"
                )
            }
        }
        for (item in rejectedDtos) {
            val id = item.recordId!!.trim()
            val prev = seenInAck.put(id, "rejectedRecords")
            if (prev != null) {
                return BatchAckValidationResult.InvalidProtocol(
                    "Protocol Error: duplicate/overlapping recordId '$id' across $prev and rejectedRecords"
                )
            }
        }

        val unexpectedIds = seenInAck.keys.filter { it !in sentSet }
        if (unexpectedIds.isNotEmpty()) {
            return BatchAckValidationResult.InvalidProtocol(
                "Protocol Error: ACK contains unexpected recordId(s) not in sent batch: ${unexpectedIds.joinToString(",")}"
            )
        }

        val omittedIds = sentBatchIds.filter { it !in seenInAck.keys }
        val serverReceivedAt = ack.serverReceivedAt?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackTimestampIso

        val rejectedPersist = rejectedDtos.map { item ->
            val code = item.code?.trim()?.takeIf { it.isNotEmpty() } ?: "REJECTED_BY_SERVER"
            val reason = item.reason?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Record permanently rejected by server"
            RejectedRecordPersistence(
                recordId = item.recordId!!.trim(),
                code = code,
                reason = reason,
                rejectedAt = serverReceivedAt,
                errorSummary = "[$code] $reason".take(250)
            )
        }

        return BatchAckValidationResult.Valid(
            confirmedIds = accepted + duplicate,
            rejectedRecords = rejectedPersist,
            omittedIds = omittedIds,
            serverReceivedAt = serverReceivedAt
        )
    }
}
