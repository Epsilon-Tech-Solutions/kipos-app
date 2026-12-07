package com.kipos.shared.time

import com.kipos.shared.model.FiscalPattern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class KraDateFormatterAndClockPolicyTest {

    @Test
    fun `converts UTC Instant to EAT UTC+3 including midnight date rollover`() {
        val utc = Instant.parse("2026-12-04T21:30:45Z")
        assertEquals("20261205003045", KraDateFormatter.formatKraTimestamp(utc))
        assertEquals("20261205", KraDateFormatter.formatKraDate(utc))
        assertEquals(utc, KraDateFormatter.parseKraTimestampToUtc("20261205003045"))
    }

    @Test
    fun `clock policy detects backward jump over 60 seconds`() {
        val lastDev = Instant.parse("2026-12-04T12:00:00Z")
        val state = ClockPolicyState(lastDeviceTimestampUtc = lastDev)

        // 30s backward jitter is tolerated
        val ok = ClockPolicy.evaluate(
            nowUtc = lastDev.minusSeconds(30),
            nowMonotonicMs = 10_000L,
            state = state,
            fiscalPattern = FiscalPattern.PATTERN_A_VSCU,
        )
        assertFalse(ok.backwardJumpDetected)
        assertTrue(ok.isSaleAllowed)

        // 61s backward jump triggers tamper flag and blocks sales
        val bad = ClockPolicy.evaluate(
            nowUtc = lastDev.minusSeconds(61),
            nowMonotonicMs = 10_000L,
            state = state,
            fiscalPattern = FiscalPattern.PATTERN_A_VSCU,
        )
        assertTrue(bad.backwardJumpDetected)
        assertTrue(bad.clockTamperFlagged)
        assertFalse(bad.isSaleAllowed)
    }

    @Test
    fun `clock policy detects drift over 300 seconds against monotonic server anchor`() {
        val syncedAt = Instant.parse("2026-12-04T10:00:00Z")
        val state = ClockPolicyState(
            lastServerSyncedAtUtc = syncedAt,
            lastServerMonotonicMs = 1_000_000L,
        )

        // 1 hour elapsed monotonically, wall clock off by 301s
        val elapsedMs = 3_600_000L
        val bad = ClockPolicy.evaluate(
            nowUtc = syncedAt.plusMillis(elapsedMs + 301_000L),
            nowMonotonicMs = 1_000_000L + elapsedMs,
            state = state,
            fiscalPattern = FiscalPattern.PATTERN_A_VSCU,
        )
        assertTrue(bad.driftExceeded)
        assertTrue(bad.clockTamperFlagged)
        assertFalse(bad.isSaleAllowed)

        // Within 300s is allowed
        val ok = ClockPolicy.evaluate(
            nowUtc = syncedAt.plusMillis(elapsedMs + 299_000L),
            nowMonotonicMs = 1_000_000L + elapsedMs,
            state = state,
            fiscalPattern = FiscalPattern.PATTERN_A_VSCU,
        )
        assertFalse(ok.driftExceeded)
        assertTrue(ok.isSaleAllowed)
    }

    @Test
    fun `clock policy blocks Pattern A sales after configurable offline window`() {
        val syncedAt = Instant.parse("2026-12-03T10:00:00Z")
        val elapsed25hMs = 25L * 3_600_000L
        val state = ClockPolicyState(
            lastServerSyncedAtUtc = syncedAt,
            lastServerMonotonicMs = 1_000_000L,
        )

        val blocked = ClockPolicy.evaluate(
            nowUtc = syncedAt.plusMillis(elapsed25hMs),
            nowMonotonicMs = 1_000_000L + elapsed25hMs,
            state = state,
            fiscalPattern = FiscalPattern.PATTERN_A_VSCU,
            maxOfflineWindowHours = 24,
        )
        assertTrue(blocked.offlineWindowExceeded)
        assertFalse(blocked.isSaleAllowed)

        val allowedWithLargerWindow = ClockPolicy.evaluate(
            nowUtc = syncedAt.plusMillis(elapsed25hMs),
            nowMonotonicMs = 1_000_000L + elapsed25hMs,
            state = state,
            fiscalPattern = FiscalPattern.PATTERN_A_VSCU,
            maxOfflineWindowHours = 48,
        )
        assertFalse(allowedWithLargerWindow.offlineWindowExceeded)
        assertTrue(allowedWithLargerWindow.isSaleAllowed)
    }
}
