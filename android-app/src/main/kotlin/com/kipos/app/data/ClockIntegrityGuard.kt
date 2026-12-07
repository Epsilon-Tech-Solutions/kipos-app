package com.kipos.app.data

import android.os.SystemClock
import com.kipos.app.data.dao.DeviceDao
import com.kipos.app.data.dao.MerchantConfigDao
import com.kipos.app.data.dao.TelemetryDao
import com.kipos.app.data.entity.SyncTelemetryEntity
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.TelemetrySeverity
import com.kipos.shared.time.ClockEvaluationResult
import com.kipos.shared.time.ClockPolicy
import com.kipos.shared.time.ClockPolicyState
import com.kipos.shared.time.KraDateFormatter
import java.time.Instant
import java.util.UUID

/**
 * Persists and evaluates device clock integrity and Pattern A offline-window compliance.
 */
class ClockIntegrityGuard(
    private val deviceDao: DeviceDao,
    private val merchantConfigDao: MerchantConfigDao,
    private val telemetryDao: TelemetryDao? = null,
    private val utcClock: () -> Instant = { Instant.now() },
    private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    suspend fun evaluateForSale(deviceId: String): ClockEvaluationResult {
        val device = requireNotNull(deviceDao.getById(deviceId)) {
            "Device not found: $deviceId"
        }
        val config = merchantConfigDao.getConfig()
        val fiscalPattern = config?.fiscalPattern?.let { FiscalPattern.valueOf(it) }
            ?: FiscalPattern.PATTERN_A_VSCU
        val maxOfflineWindowHours = config?.maxOfflineWindowHours
            ?: ClockPolicy.DEFAULT_MAX_OFFLINE_WINDOW_HOURS

        val nowUtc = utcClock()
        val nowMono = monotonicClockMs()

        val state = ClockPolicyState(
            lastServerSyncedAtUtc = device.lastServerSyncedAt?.let { KraDateFormatter.parseUtcIso(it) },
            lastServerMonotonicMs = device.lastServerMonotonicMs,
            lastDeviceTimestampUtc = device.lastDeviceTimestamp?.let { KraDateFormatter.parseUtcIso(it) },
            existingClockTamperFlagged = device.clockTamperFlagged,
        )

        val evaluation = ClockPolicy.evaluate(
            nowUtc = nowUtc,
            nowMonotonicMs = nowMono,
            state = state,
            fiscalPattern = fiscalPattern,
            maxOfflineWindowHours = maxOfflineWindowHours,
        )

        if ((evaluation.backwardJumpDetected || evaluation.driftExceeded) && !device.clockTamperFlagged) {
            val nowIso = KraDateFormatter.formatUtcIso(nowUtc)
            deviceDao.updateClockTamperState(
                deviceId = deviceId,
                lastDeviceTimestamp = device.lastDeviceTimestamp ?: nowIso,
                clockTamperFlagged = true,
            )
            telemetryDao?.insert(
                SyncTelemetryEntity(
                    eventId = UUID.randomUUID().toString(),
                    eventType = "CLOCK_TAMPER_DETECTED",
                    severity = TelemetrySeverity.CRITICAL.name,
                    payloadJson = """{"backwardJump":${evaluation.backwardJumpDetected},"driftExceeded":${evaluation.driftExceeded},"driftMs":${evaluation.driftMillis}}""",
                    createdAt = nowIso,
                ),
            )
        }

        return evaluation
    }

    suspend fun recordServerTimeAnchor(deviceId: String, serverUtc: Instant) {
        val serverIso = KraDateFormatter.formatUtcIso(serverUtc)
        val monoNow = monotonicClockMs()
        deviceDao.updateServerSyncAnchor(
            deviceId = deviceId,
            lastServerSyncedAt = serverIso,
            lastServerMonotonicMs = monoNow,
            clockTamperFlagged = false,
        )
        deviceDao.updateClockTamperState(
            deviceId = deviceId,
            lastDeviceTimestamp = serverIso,
            clockTamperFlagged = false,
        )
    }

    suspend fun recordDeviceSaleTimestamp(deviceId: String, saleTimestampUtc: Instant) {
        val device = deviceDao.getById(deviceId) ?: return
        deviceDao.updateClockTamperState(
            deviceId = deviceId,
            lastDeviceTimestamp = KraDateFormatter.formatUtcIso(saleTimestampUtc),
            clockTamperFlagged = device.clockTamperFlagged,
        )
    }
}
