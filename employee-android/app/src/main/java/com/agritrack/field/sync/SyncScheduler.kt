package com.agritrack.field.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

object SyncScheduler {

    const val TAG_RATE_LIMIT_RETRY = "agritrack_rate_limit_retry"

    private val connectedConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun schedulePeriodicSync(
        context: Context,
        employeeId: String,
        deviceId: String
    ) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(connectedConstraints)
            .setInputData(
                workDataOf(
                    SyncWorker.KEY_EMPLOYEE_ID to employeeId,
                    SyncWorker.KEY_DEVICE_ID to deviceId
                )
            )
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            periodicWorkName(employeeId),
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    fun triggerImmediateSyncOnConnect(
        context: Context,
        employeeId: String,
        deviceId: String,
        forceUserRecovery: Boolean = false
    ) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(connectedConstraints)
            .setInputData(
                workDataOf(
                    SyncWorker.KEY_EMPLOYEE_ID to employeeId,
                    SyncWorker.KEY_DEVICE_ID to deviceId,
                    SyncWorker.KEY_FORCE_USER_RECOVERY to forceUserRecovery
                )
            )
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()

        // Use APPEND_OR_REPLACE even for recovery so an actively executing refresh-token request
        // is never cancelled mid-flight; SyncCoordinator serializes execution per employee.
        WorkManager.getInstance(context).enqueueUniqueWork(
            immediateWorkName(employeeId),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    /**
     * Schedules a single deduplicated delayed retry on `agritrack_rate_limit_retry_$employeeId` and
     * verifies WorkManager actually persisted a future retry before returning `true`:
     *
     * - If a worker on this unique name is currently `RUNNING` (self-reschedule on consecutive
     *   HTTP 429 or early wakeup): uses [ExistingWorkPolicy.APPEND_OR_REPLACE] so WorkManager
     *   queues the successor strictly after the running worker finishes with `Result.success()`
     *   instead of silently no-oping (`KEEP`) or cancelling the running worker (`REPLACE`).
     *   If a `BLOCKED`/`ENQUEUED` successor is already chained after the running worker and
     *   `replaceIfEnqueued == false`, returns `true` without stacking duplicate chains.
     * - If an `ENQUEUED`/`BLOCKED` worker exists and no worker is `RUNNING`:
     *   - Uses [ExistingWorkPolicy.REPLACE] when `replaceIfEnqueued == true` (newly extended
     *     cooldown) so the pending delay reflects the longer wait.
     *   - Uses [ExistingWorkPolicy.KEEP] when `replaceIfEnqueued == false` (periodic/manual
     *     check during active cooldown) so an existing wait is preserved without duplicating work.
     * - If no active work exists (or only terminal states): uses [ExistingWorkPolicy.REPLACE].
     *
     * Returns `true` ONLY when the WorkManager `Operation` succeeded AND `getWorkInfosForUniqueWork`
     * confirms a future retry work item exists in `ENQUEUED` or `BLOCKED` state.
     */
    fun scheduleDelayedRetry(
        context: Context,
        employeeId: String,
        deviceId: String,
        delayMs: Long,
        isSelfReschedule: Boolean = false,
        replaceIfEnqueued: Boolean = false
    ): Boolean {
        val boundedDelay = delayMs.coerceIn(RetryAfterParser.MIN_DELAY_MS, RetryAfterParser.MAX_DELAY_MS)
        val workName = rateLimitRetryWorkName(employeeId)
        val wm = WorkManager.getInstance(context)

        val existingInfos = wm.getWorkInfosForUniqueWork(workName).get().orEmpty()
        val hasRunning = existingInfos.any { it.state == WorkInfo.State.RUNNING }
        val hasPendingFuture = existingInfos.any {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }

        // Preserve an already-queued future retry whenever we are not extending an idle ENQUEUED
        // wait, or whenever a worker is currently RUNNING with a successor already chained (the
        // successor always rechecks the durable cooldown before any network call).
        if (hasPendingFuture && (!replaceIfEnqueued || hasRunning)) {
            return true
        }

        val policy = when {
            isSelfReschedule || hasRunning -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }

        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .addTag(TAG_RATE_LIMIT_RETRY)
            .setConstraints(connectedConstraints)
            .setInitialDelay(boundedDelay, TimeUnit.MILLISECONDS)
            .setInputData(
                workDataOf(
                    SyncWorker.KEY_EMPLOYEE_ID to employeeId,
                    SyncWorker.KEY_DEVICE_ID to deviceId
                )
            )
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS
            )
            .build()

        // Wait for the WorkManager Operation to complete before trusting the enqueue.
        wm.enqueueUniqueWork(workName, policy, request).result.get()

        val updatedInfos = wm.getWorkInfosForUniqueWork(workName).get().orEmpty()
        val newWorkScheduled = updatedInfos.any { info ->
            info.id == request.id &&
                (info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.BLOCKED)
        }
        val anyPendingFuture = updatedInfos.any { info ->
            info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.BLOCKED
        }
        return newWorkScheduled || (!replaceIfEnqueued && anyPendingFuture)
    }

    fun cancelSync(context: Context, employeeId: String) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(periodicWorkName(employeeId))
        wm.cancelUniqueWork(immediateWorkName(employeeId))
        wm.cancelUniqueWork(rateLimitRetryWorkName(employeeId))
    }

    fun periodicWorkName(employeeId: String) = "agritrack_periodic_sync_$employeeId"
    fun immediateWorkName(employeeId: String) = "agritrack_immediate_sync_$employeeId"
    fun rateLimitRetryWorkName(employeeId: String) = "agritrack_rate_limit_retry_$employeeId"
}
