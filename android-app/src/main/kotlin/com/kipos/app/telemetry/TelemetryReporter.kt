package com.kipos.app.telemetry

import com.kipos.app.data.dao.TelemetryDao
import com.kipos.app.data.entity.SyncTelemetryEntity
import com.kipos.app.network.BackendApiClient
import com.kipos.shared.model.TelemetrySeverity
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.TelemetryEventDto
import com.kipos.shared.time.KraDateFormatter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.UUID

/**
 * Privacy-safe crash, sync-failure, and dead-letter telemetry recorder & uploader.
 *
 * Strips or redacts PII (customer names, KRA PINs, phone numbers, user PINs, auth tokens)
 * before persisting to `sync_telemetry` or uploading to `/api/v1/telemetry`.
 */
class TelemetryReporter(
    private val telemetryDao: TelemetryDao,
    private val backendApiClient: BackendApiClient? = null,
    private val utcClock: () -> Instant = { Instant.now() },
    private val json: Json = Json { encodeDefaults = true },
) {
    suspend fun recordEvent(
        eventType: String,
        severity: TelemetrySeverity,
        attributes: Map<String, String?> = emptyMap(),
    ): SyncTelemetryEntity {
        val nowIso = KraDateFormatter.formatUtcIso(utcClock())
        val sanitizedJson = serializeSanitizedAttributes(attributes)
        val entity = SyncTelemetryEntity(
            eventId = UUID.randomUUID().toString(),
            eventType = eventType.trim().uppercase(),
            severity = severity.name,
            payloadJson = sanitizedJson,
            createdAt = nowIso,
            uploadedAt = null,
        )
        telemetryDao.insert(entity)
        return entity
    }

    suspend fun recordSyncFailure(
        stage: String,
        errorCode: String?,
        errorMessage: String?,
        retryable: Boolean,
        saleCount: Int = 0,
    ): SyncTelemetryEntity = recordEvent(
        eventType = "SYNC_FAILURE",
        severity = if (retryable) TelemetrySeverity.WARN else TelemetrySeverity.ERROR,
        attributes = mapOf(
            "stage" to stage,
            "errorCode" to (errorCode ?: "UNKNOWN"),
            "errorMessage" to (errorMessage ?: ""),
            "retryable" to retryable.toString(),
            "saleCount" to saleCount.toString(),
        ),
    )

    suspend fun recordDeadLetter(
        saleId: String,
        receiptSequence: Long,
        errorCode: String?,
        errorMessage: String?,
    ): SyncTelemetryEntity = recordEvent(
        eventType = "SALE_DEAD_LETTER",
        severity = TelemetrySeverity.ERROR,
        attributes = mapOf(
            "saleId" to saleId,
            "receiptSequence" to receiptSequence.toString(),
            "errorCode" to (errorCode ?: "KRA_REJECTED"),
            "errorMessage" to (errorMessage ?: ""),
        ),
    )

    suspend fun recordChainIntegrityFailure(
        reason: String,
        failedSaleId: String?,
    ): SyncTelemetryEntity = recordEvent(
        eventType = "CHAIN_INTEGRITY_FAILURE",
        severity = TelemetrySeverity.CRITICAL,
        attributes = mapOf(
            "reason" to reason,
            "failedSaleId" to (failedSaleId ?: ""),
        ),
    )

    suspend fun recordUncaughtException(
        component: String,
        throwable: Throwable,
    ): SyncTelemetryEntity = recordEvent(
        eventType = "APP_CRASH",
        severity = TelemetrySeverity.CRITICAL,
        attributes = mapOf(
            "component" to component,
            "exceptionClass" to throwable::class.java.simpleName,
            "message" to (throwable.message ?: ""),
        ),
    )

    suspend fun uploadPending(
        merchantId: String,
        branchId: String,
        deviceId: String,
        batchLimit: Int = 50,
    ): Int {
        val client = backendApiClient ?: return 0
        val pending = telemetryDao.getPendingUpload(limit = batchLimit)
        if (pending.isEmpty()) return 0

        val events = pending.map { entity ->
            TelemetryEventDto(
                eventId = entity.eventId,
                eventType = entity.eventType,
                severity = runCatching { TelemetrySeverity.valueOf(entity.severity) }
                    .getOrDefault(TelemetrySeverity.INFO),
                payloadJson = redactFreeText(entity.payloadJson),
                createdAt = entity.createdAt,
            )
        }

        val response = client.uploadTelemetry(
            TelemetryBatchRequest(
                merchantId = merchantId,
                branchId = branchId,
                deviceId = deviceId,
                events = events,
            ),
        )
        telemetryDao.markUploaded(
            eventIds = pending.map { it.eventId },
            uploadedAt = response.serverUtc,
        )
        return response.acceptedCount
    }

    suspend fun countPendingUpload(): Int = telemetryDao.countPendingUpload()

    internal fun serializeSanitizedAttributes(attributes: Map<String, String?>): String {
        val entries = linkedMapOf<String, JsonPrimitive>()
        for ((rawKey, rawValue) in attributes) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            val value = if (isSensitiveKey(key)) {
                REDACTED_MARKER
            } else {
                redactFreeText(rawValue.orEmpty()).take(MAX_VALUE_LENGTH)
            }
            entries[key] = JsonPrimitive(value)
        }
        return json.encodeToString(JsonObject(entries))
    }

    companion object {
        const val REDACTED_MARKER = "[REDACTED]"
        private const val MAX_VALUE_LENGTH = 512

        private val SENSITIVE_KEY_TOKENS = setOf(
            "customername",
            "customerpin",
            "krapin",
            "pin",
            "pinhash",
            "pinsalt",
            "password",
            "phone",
            "phonenumber",
            "mpesaphone",
            "fullname",
            "cashiername",
            "token",
            "devicetoken",
            "authorization",
            "secret",
        )

        private val KRA_PIN_REGEX = Regex("\\b[AP][0-9]{9}[A-Z]\\b", RegexOption.IGNORE_CASE)
        private val KE_PHONE_REGEX = Regex("(?:\\+?254|0)[17][0-9]{8}\\b")
        private val BEARER_REGEX = Regex("Bearer\\s+[A-Za-z0-9._-]+", RegexOption.IGNORE_CASE)

        fun isSensitiveKey(key: String): Boolean {
            val normalized = key.lowercase().replace("_", "").replace("-", "")
            return normalized in SENSITIVE_KEY_TOKENS ||
                normalized.contains("password") ||
                normalized.contains("secret") ||
                normalized.contains("token") ||
                normalized.contains("phone") ||
                normalized.contains("customer") ||
                normalized.endsWith("pin")
        }

        fun redactFreeText(raw: String): String {
            if (raw.isEmpty()) return raw
            return raw
                .replace(KRA_PIN_REGEX, REDACTED_MARKER)
                .replace(KE_PHONE_REGEX, REDACTED_MARKER)
                .replace(BEARER_REGEX, "Bearer $REDACTED_MARKER")
        }
    }
}
