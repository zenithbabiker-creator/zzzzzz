package com.agritrack.field.data.remote

import com.agritrack.field.BuildConfig

/**
 * Centralized protocol capability negotiation for batch synchronization.
 *
 * Legacy Mode remains the default (`BuildConfig.ENABLE_PARTIAL_ACK_V1 == false`).
 * Even if the feature flag is enabled locally, release/production builds require explicit
 * backend protocol verification approval (`BuildConfig.BACKEND_PARTIAL_ACK_VERIFIED == true`)
 * before sending `X-AgriTrack-Sync-Capabilities: partial-ack-v1`.
 */
object SyncCapabilities {
    const val HEADER_NAME = "X-AgriTrack-Sync-Capabilities"
    const val PARTIAL_ACK_V1 = "partial-ack-v1"

    fun isPartialAckV1Enabled(
        featureFlag: Boolean = BuildConfig.ENABLE_PARTIAL_ACK_V1,
        isReleaseBuild: Boolean = !BuildConfig.DEBUG,
        backendProtocolApprovedForProd: Boolean = BuildConfig.BACKEND_PARTIAL_ACK_VERIFIED
    ): Boolean {
        if (!featureFlag) {
            return false
        }
        if (isReleaseBuild && !backendProtocolApprovedForProd) {
            return false
        }
        return true
    }

    fun batchCapabilityHeader(
        partialAckEnabled: Boolean = isPartialAckV1Enabled()
    ): String? {
        return if (partialAckEnabled) PARTIAL_ACK_V1 else null
    }
}
