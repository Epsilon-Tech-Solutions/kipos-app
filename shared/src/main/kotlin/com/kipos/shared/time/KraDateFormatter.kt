package com.kipos.shared.time

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Converts UTC [Instant]s to East Africa Time (`Africa/Nairobi`, UTC+3)
 * exclusively when constructing KRA eTIMS payloads (`cfmDt` and `salesDt`).
 *
 * Internal persistence and API timestamps must remain UTC ISO-8601 (`Instant.toString()`).
 */
object KraDateFormatter {
    val NAIROBI_ZONE: ZoneId = ZoneId.of("Africa/Nairobi")

    private val KRA_DATETIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

    private val KRA_DATE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd")

    fun formatUtcIso(instant: Instant): String = instant.toString()

    fun parseUtcIso(utcIso: String): Instant = Instant.parse(utcIso.trim())

    fun formatKraTimestamp(instant: Instant): String =
        KRA_DATETIME_FORMATTER.format(instant.atZone(NAIROBI_ZONE))

    fun formatKraTimestamp(utcIso: String): String =
        formatKraTimestamp(parseUtcIso(utcIso))

    fun formatKraDate(instant: Instant): String =
        KRA_DATE_FORMATTER.format(instant.atZone(NAIROBI_ZONE))

    fun formatKraDate(utcIso: String): String =
        formatKraDate(parseUtcIso(utcIso))

    fun parseKraTimestampToUtc(eatTimestamp: String): Instant {
        val local = LocalDateTime.parse(eatTimestamp.trim(), KRA_DATETIME_FORMATTER)
        return local.atZone(NAIROBI_ZONE).toInstant()
    }

    fun parseKraDateToEatStartUtc(eatDate: String): Instant {
        val localDate = LocalDate.parse(eatDate.trim(), KRA_DATE_FORMATTER)
        return localDate.atStartOfDay(NAIROBI_ZONE).toInstant()
    }
}
