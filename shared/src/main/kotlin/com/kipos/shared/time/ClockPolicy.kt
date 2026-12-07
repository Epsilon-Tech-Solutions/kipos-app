package com.kipos.shared.time

import com.kipos.shared.model.FiscalPattern
import java.time.Instant
import kotlin.math.abs

data class ClockPolicyState(
    val lastServerSyncedAtUtc: Instant? = null,
    val lastServerMonotonicMs: Long? = null,
    val lastDeviceTimestampUtc: Instant? = null,
    val existingClockTamperFlagged: Boolean = false,
)

data class ClockEvaluationResult(
    val backwardJumpDetected: Boolean,
    val driftExceeded: Boolean,
    val clockTamperFlagged: Boolean,
    val offlineWindowExceeded: Boolean,
    val offlineHoursElapsed: Long?,
    val driftMillis: Long?,
    val salesBlockedReason: String?,
) {
    val isSaleAllowed: Boolean
        get() = salesBlockedReason == null
}

/**
 * Enforces Kipos clock integrity & Pattern A offline window rules:
 * - Backward jump > 60s relative to `lastDeviceTimestampUtc` flags clock tamper.
 * - Wall-clock drift > 300s relative to monotonic-elapsed server time flags clock tamper.
 * - In [FiscalPattern.PATTERN_A_VSCU], exceeding `maxOfflineWindowHours` (default 24h)
 *   since `lastServerSyncedAtUtc` blocks new sales until a server time/sync anchor succeeds.
 */
object ClockPolicy {
    const val DEFAULT_MAX_BACKWARD_JUMP_MS: Long = 60_000L
    const val DEFAULT_MAX_DRIFT_MS: Long = 300_000L
    const val DEFAULT_MAX_OFFLINE_WINDOW_HOURS: Int = 24

    fun evaluate(
        nowUtc: Instant,
        nowMonotonicMs: Long,
        state: ClockPolicyState,
        fiscalPattern: FiscalPattern,
        maxOfflineWindowHours: Int = DEFAULT_MAX_OFFLINE_WINDOW_HOURS,
        maxBackwardJumpMs: Long = DEFAULT_MAX_BACKWARD_JUMP_MS,
        maxDriftMs: Long = DEFAULT_MAX_DRIFT_MS,
    ): ClockEvaluationResult {
        val nowMs = nowUtc.toEpochMilli()

        val backwardJump = state.lastDeviceTimestampUtc?.let { lastDev ->
            nowMs < lastDev.toEpochMilli() - maxBackwardJumpMs
        } ?: false

        var driftMs: Long? = null
        val driftExceeded = if (
            state.lastServerSyncedAtUtc != null &&
            state.lastServerMonotonicMs != null &&
            nowMonotonicMs >= state.lastServerMonotonicMs
        ) {
            val elapsedMonotonic = nowMonotonicMs - state.lastServerMonotonicMs
            val expectedServerNowMs = state.lastServerSyncedAtUtc.toEpochMilli() + elapsedMonotonic
            val absDrift = abs(nowMs - expectedServerNowMs)
            driftMs = absDrift
            absDrift > maxDriftMs
        } else {
            false
        }

        val tamperFlagged = state.existingClockTamperFlagged || backwardJump || driftExceeded

        val offlineElapsedMs = state.lastServerSyncedAtUtc?.let { lastSync ->
            (nowMs - lastSync.toEpochMilli()).coerceAtLeast(0L)
        }
        val offlineHoursElapsed = offlineElapsedMs?.let { it / 3_600_000L }
        val maxWindowMs = maxOfflineWindowHours.toLong() * 3_600_000L
        val offlineWindowExceeded = fiscalPattern == FiscalPattern.PATTERN_A_VSCU &&
            offlineElapsedMs != null &&
            offlineElapsedMs > maxWindowMs

        val blockedReason = when {
            backwardJump -> "Device clock jumped backward by more than ${maxBackwardJumpMs / 1000}s; sync required"
            driftExceeded -> "Device clock drift exceeds ${maxDriftMs / 1000}s compared to server anchor; sync required"
            state.existingClockTamperFlagged -> "Device clock tamper flag is active; sync with server time to clear"
            offlineWindowExceeded -> "Offline window exceeded ($offlineHoursElapsed h > $maxOfflineWindowHours h); sync required"
            else -> null
        }

        return ClockEvaluationResult(
            backwardJumpDetected = backwardJump,
            driftExceeded = driftExceeded,
            clockTamperFlagged = tamperFlagged,
            offlineWindowExceeded = offlineWindowExceeded,
            offlineHoursElapsed = offlineHoursElapsed,
            driftMillis = driftMs,
            salesBlockedReason = blockedReason,
        )
    }
}
