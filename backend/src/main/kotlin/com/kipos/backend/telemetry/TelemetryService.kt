package com.kipos.backend.telemetry

import com.kipos.backend.db.BackendDatabase
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryBatchResponse
import com.kipos.shared.protocol.TelemetryEventDto
import java.time.Clock
import java.time.Instant

class TelemetryService(
    private val db: BackendDatabase,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun recordBatch(request: TelemetryBatchRequest): TelemetryBatchResponse {
        val count = db.insertTelemetryEvents(
            merchantId = request.merchantId,
            branchId = request.branchId,
            deviceId = request.deviceId,
            events = request.events,
        )
        return TelemetryBatchResponse(
            acceptedCount = count,
            serverUtc = Instant.now(clock).toString(),
        )
    }

    suspend fun getEventsForMerchant(merchantId: String): List<TelemetryEventDto> =
        db.getTelemetryEventsForMerchant(merchantId)
}
