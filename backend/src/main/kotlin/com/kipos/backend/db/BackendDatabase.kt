package com.kipos.backend.db

import com.kipos.backend.config.BootstrapMerchantDeviceConfig
import com.kipos.shared.kra.KraDefaultCodeLists
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.PaymentVerificationStatus
import com.kipos.shared.model.TelemetrySeverity
import com.kipos.shared.protocol.FiscalResultDto
import com.kipos.shared.protocol.OnboardingStepDto
import com.kipos.shared.protocol.RegisterItemRequest
import com.kipos.shared.protocol.SaleSyncDisposition
import com.kipos.shared.protocol.StockMovementSyncDto
import com.kipos.shared.protocol.SyncSaleDto
import com.kipos.shared.protocol.TelemetryEventDto
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Clock
import java.time.Instant
import java.util.concurrent.Executors

data class BackendMerchantRow(
    val merchantId: String,
    val branchId: String,
    val kraPin: String,
    val businessName: String,
    val branchName: String,
    val vscuBaseUrl: String?,
    val integratorName: String,
)

data class BackendDeviceRow(
    val deviceId: String,
    val merchantId: String,
    val branchId: String,
    val deviceToken: String,
    val deviceSerial: String,
    val hmacSecret: String?,
    val active: Boolean,
)

enum class BackendInvoiceStatus {
    PENDING_KRA,
    SYNCED,
    REJECTED_DEAD_LETTER,
}

data class BackendFiscalInvoiceRow(
    val saleId: String,
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val receiptSequence: Long,
    val saleTypeCode: String,
    val receiptTypeCode: String,
    val originalSaleId: String?,
    val totalGrossCents: Long,
    val kraInvcNo: Long?,
    val status: BackendInvoiceStatus,
    val etimsRcptNo: Long?,
    val etimsInvcNo: Long?,
    val etimsCuSerial: String?,
    val etimsIntrlData: String?,
    val etimsReceiptSign: String?,
    val etimsQrCodeUrl: String?,
    val fiscalMode: FiscalMode?,
    val errorCode: String?,
    val errorMessage: String?,
    val createdAt: String,
    val updatedAt: String,
) {
    fun toFiscalResultDto(): FiscalResultDto? {
        if (status != BackendInvoiceStatus.SYNCED || fiscalMode == null) return null
        return FiscalResultDto(
            etimsRcptNo = etimsRcptNo,
            etimsInvcNo = etimsInvcNo,
            etimsCuSerial = etimsCuSerial,
            etimsIntrlData = etimsIntrlData,
            etimsReceiptSign = etimsReceiptSign,
            etimsQrCodeUrl = etimsQrCodeUrl,
            fiscalMode = fiscalMode,
            receivedAt = updatedAt,
        )
    }

    fun toDisposition(): SaleSyncDisposition = when (status) {
        BackendInvoiceStatus.SYNCED -> SaleSyncDisposition.SYNCED
        BackendInvoiceStatus.PENDING_KRA -> SaleSyncDisposition.FAILED_RETRYABLE
        BackendInvoiceStatus.REJECTED_DEAD_LETTER -> SaleSyncDisposition.REJECTED_DEAD_LETTER
    }
}

data class DeviceChainLogRow(
    val deviceId: String,
    val receiptSequence: Long,
    val saleId: String,
    val prevHash: String,
    val entryHash: String,
    val recordedAt: String,
)

data class DeviceChainHeadRow(
    val deviceId: String,
    val lastVerifiedSequence: Long,
    val lastVerifiedHeadHash: String,
    val updatedAt: String,
)

enum class BackendStockReportStatus {
    PENDING_KRA,
    SYNCED,
}

data class BackendStockReportRow(
    val movementId: String,
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val itemId: String,
    val movementType: String,
    val quantityMilli: Long,
    val sarNo: Long,
    val status: BackendStockReportStatus,
    val kraReportedAt: String?,
)

data class BackendMpesaTxRow(
    val paymentId: String,
    val merchantId: String,
    val branchId: String,
    val deviceId: String,
    val saleId: String,
    val checkoutRequestId: String?,
    val merchantRequestId: String?,
    val mpesaReference: String?,
    val phoneNumber: String?,
    val amountCents: Long,
    val verificationStatus: PaymentVerificationStatus,
    val resultDesc: String?,
    val createdAt: String,
    val updatedAt: String,
)

class BackendDatabase(
    private val databasePath: String,
    private val clock: Clock = Clock.systemUTC(),
) : Closeable {

    private val isMemoryDb: Boolean =
        databasePath == ":memory:" || databasePath.startsWith("file::memory:")

    private val writerDispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "kipos-sqlite-writer").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    private val readerDispatcher: ExecutorCoroutineDispatcher? = if (isMemoryDb) {
        null
    } else {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "kipos-sqlite-reader").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }

    private val writeConnection: Connection
    private val readConnection: Connection

    init {
        val jdbcUrl = "jdbc:sqlite:$databasePath"
        writeConnection = DriverManager.getConnection(jdbcUrl).apply {
            configureConnection(this, readOnly = false)
            createSchema(this)
        }
        readConnection = if (isMemoryDb) {
            writeConnection
        } else {
            DriverManager.getConnection(jdbcUrl).apply {
                configureConnection(this, readOnly = true)
            }
        }
    }

    private fun configureConnection(conn: Connection, readOnly: Boolean) {
        conn.createStatement().use { stmt ->
            stmt.execute("PRAGMA busy_timeout = 5000;")
            stmt.execute("PRAGMA foreign_keys = ON;")
            if (!isMemoryDb) {
                stmt.execute("PRAGMA journal_mode = WAL;")
                stmt.execute("PRAGMA synchronous = NORMAL;")
                if (readOnly) {
                    stmt.execute("PRAGMA query_only = ON;")
                }
            }
        }
    }

    private fun createSchema(conn: Connection) {
        val statements = listOf(
            """
            CREATE TABLE IF NOT EXISTS backend_merchants (
                merchant_id     TEXT NOT NULL,
                branch_id       TEXT NOT NULL,
                kra_pin         TEXT NOT NULL,
                business_name   TEXT NOT NULL,
                branch_name     TEXT NOT NULL,
                vscu_base_url   TEXT,
                integrator_name TEXT NOT NULL,
                created_at      TEXT NOT NULL,
                PRIMARY KEY (merchant_id, branch_id)
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_devices (
                device_id     TEXT PRIMARY KEY,
                merchant_id   TEXT NOT NULL,
                branch_id     TEXT NOT NULL,
                device_token  TEXT NOT NULL UNIQUE,
                device_serial TEXT NOT NULL,
                hmac_secret   TEXT,
                active        INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1)),
                created_at    TEXT NOT NULL,
                FOREIGN KEY (merchant_id, branch_id) REFERENCES backend_merchants(merchant_id, branch_id) ON DELETE RESTRICT
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS branch_invoice_counters (
                merchant_id  TEXT NOT NULL,
                branch_id    TEXT NOT NULL,
                next_invc_no INTEGER NOT NULL DEFAULT 1 CHECK (next_invc_no >= 1),
                next_sar_no  INTEGER NOT NULL DEFAULT 1 CHECK (next_sar_no >= 1),
                PRIMARY KEY (merchant_id, branch_id)
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_fiscal_invoices (
                sale_id            TEXT PRIMARY KEY,
                merchant_id        TEXT NOT NULL,
                branch_id          TEXT NOT NULL,
                device_id          TEXT NOT NULL,
                receipt_sequence   INTEGER NOT NULL,
                sale_type_code     TEXT NOT NULL,
                receipt_type_code  TEXT NOT NULL,
                original_sale_id   TEXT,
                total_gross_cents  INTEGER NOT NULL,
                kra_invc_no        INTEGER,
                status             TEXT NOT NULL CHECK (status IN ('PENDING_KRA', 'SYNCED', 'REJECTED_DEAD_LETTER')),
                etims_rcpt_no      INTEGER,
                etims_invc_no      INTEGER,
                etims_cu_serial    TEXT,
                etims_intrl_data   TEXT,
                etims_receipt_sign TEXT,
                etims_qr_code_url  TEXT,
                fiscal_mode        TEXT,
                error_code         TEXT,
                error_message      TEXT,
                created_at         TEXT NOT NULL,
                updated_at         TEXT NOT NULL,
                UNIQUE (merchant_id, branch_id, kra_invc_no)
            );
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_bfi_original_sale ON backend_fiscal_invoices(original_sale_id);",
            "CREATE INDEX IF NOT EXISTS idx_bfi_branch_status ON backend_fiscal_invoices(merchant_id, branch_id, status);",
            """
            CREATE TABLE IF NOT EXISTS backend_fiscal_invoice_items (
                sale_id            TEXT NOT NULL REFERENCES backend_fiscal_invoices(sale_id) ON DELETE CASCADE,
                line_number        INTEGER NOT NULL,
                item_id            TEXT NOT NULL,
                quantity_milli     INTEGER NOT NULL,
                gross_amount_cents INTEGER NOT NULL,
                PRIMARY KEY (sale_id, line_number)
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_device_chain_log (
                device_id        TEXT NOT NULL,
                receipt_sequence INTEGER NOT NULL,
                sale_id          TEXT NOT NULL,
                prev_hash        TEXT NOT NULL,
                entry_hash       TEXT NOT NULL,
                recorded_at      TEXT NOT NULL,
                PRIMARY KEY (device_id, receipt_sequence)
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS device_chain_heads (
                device_id                TEXT PRIMARY KEY,
                last_verified_sequence   INTEGER NOT NULL,
                last_verified_head_hash  TEXT NOT NULL,
                updated_at               TEXT NOT NULL
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_stock_reports (
                movement_id     TEXT PRIMARY KEY,
                merchant_id     TEXT NOT NULL,
                branch_id       TEXT NOT NULL,
                device_id       TEXT NOT NULL,
                item_id         TEXT NOT NULL,
                movement_type   TEXT NOT NULL,
                quantity_milli  INTEGER NOT NULL,
                sar_no          INTEGER NOT NULL,
                status          TEXT NOT NULL DEFAULT 'SYNCED' CHECK (status IN ('PENDING_KRA', 'SYNCED')),
                kra_reported_at TEXT,
                UNIQUE (merchant_id, branch_id, sar_no)
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_mpesa_transactions (
                payment_id          TEXT PRIMARY KEY,
                merchant_id         TEXT NOT NULL,
                branch_id           TEXT NOT NULL,
                device_id           TEXT NOT NULL,
                sale_id             TEXT NOT NULL,
                checkout_request_id TEXT UNIQUE,
                merchant_request_id TEXT,
                mpesa_reference     TEXT,
                phone_number        TEXT,
                amount_cents        INTEGER NOT NULL,
                verification_status TEXT NOT NULL,
                result_desc         TEXT,
                created_at          TEXT NOT NULL,
                updated_at          TEXT NOT NULL
            );
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_mpesa_ref ON backend_mpesa_transactions(mpesa_reference);",
            "CREATE INDEX IF NOT EXISTS idx_mpesa_merchant_ref ON backend_mpesa_transactions(merchant_id, mpesa_reference);",
            """
            CREATE TABLE IF NOT EXISTS backend_onboarding_steps (
                merchant_id TEXT NOT NULL,
                step_key    TEXT NOT NULL,
                title       TEXT NOT NULL,
                description TEXT NOT NULL,
                status      TEXT NOT NULL,
                notes       TEXT,
                updated_at  TEXT NOT NULL,
                PRIMARY KEY (merchant_id, step_key)
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_telemetry_events (
                event_id     TEXT PRIMARY KEY,
                merchant_id  TEXT NOT NULL,
                branch_id    TEXT NOT NULL,
                device_id    TEXT NOT NULL,
                event_type   TEXT NOT NULL,
                severity     TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                created_at   TEXT NOT NULL,
                received_at  TEXT NOT NULL
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_registered_items (
                merchant_id         TEXT NOT NULL,
                branch_id           TEXT NOT NULL,
                item_id             TEXT NOT NULL,
                sku                 TEXT NOT NULL,
                name                TEXT NOT NULL,
                kra_item_code       TEXT NOT NULL,
                item_type_code      TEXT NOT NULL,
                item_class_code     TEXT NOT NULL,
                origin_country_code TEXT NOT NULL,
                packaging_unit_code TEXT NOT NULL,
                quantity_unit_code  TEXT NOT NULL,
                tax_type_code       TEXT NOT NULL,
                unit_price_cents    INTEGER NOT NULL,
                barcode             TEXT,
                registered          INTEGER NOT NULL CHECK (registered IN (0, 1)),
                updated_at          TEXT NOT NULL,
                PRIMARY KEY (merchant_id, branch_id, item_id)
            );
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS backend_kra_codes (
                code_group  TEXT NOT NULL,
                code        TEXT NOT NULL,
                name        TEXT NOT NULL,
                description TEXT,
                sort_order  INTEGER NOT NULL DEFAULT 0,
                synced_at   TEXT NOT NULL,
                PRIMARY KEY (code_group, code)
            );
            """.trimIndent(),
        )

        conn.autoCommit = false
        try {
            conn.createStatement().use { stmt ->
                statements.forEach { sql -> stmt.execute(sql) }
            }
            conn.commit()
        } catch (t: Throwable) {
            conn.rollback()
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    private suspend fun <T> writeTransaction(block: (Connection) -> T): T =
        withContext(writerDispatcher) {
            writeConnection.createStatement().use { it.execute("BEGIN IMMEDIATE;") }
            try {
                val result = block(writeConnection)
                writeConnection.createStatement().use { it.execute("COMMIT;") }
                result
            } catch (t: Throwable) {
                runCatching { writeConnection.createStatement().use { it.execute("ROLLBACK;") } }
                throw t
            }
        }

    private suspend fun <T> readQuery(block: (Connection) -> T): T {
        val dispatcher: CoroutineDispatcher = readerDispatcher ?: writerDispatcher
        return withContext(dispatcher) {
            block(readConnection)
        }
    }

    private fun nowUtc(): String = Instant.now(clock).toString()

    // -------------------------------------------------------------------------
    // Bootstrap & Tenant/Device Registry
    // -------------------------------------------------------------------------

    suspend fun bootstrapDefaults(
        bootstrap: BootstrapMerchantDeviceConfig,
        integratorName: String,
    ) {
        seedDefaultKraCodesIfEmpty()
        if (!bootstrap.enabled) return
        registerMerchantAndDevice(
            merchant = BackendMerchantRow(
                merchantId = bootstrap.merchantId,
                branchId = bootstrap.branchId,
                kraPin = bootstrap.kraPin,
                businessName = bootstrap.businessName,
                branchName = bootstrap.branchName,
                vscuBaseUrl = bootstrap.vscuBaseUrl,
                integratorName = integratorName,
            ),
            device = BackendDeviceRow(
                deviceId = bootstrap.deviceId,
                merchantId = bootstrap.merchantId,
                branchId = bootstrap.branchId,
                deviceToken = bootstrap.deviceToken,
                deviceSerial = bootstrap.deviceSerial,
                hmacSecret = bootstrap.hmacSecret,
                active = true,
            ),
        )
    }

    suspend fun registerMerchantAndDevice(
        merchant: BackendMerchantRow,
        device: BackendDeviceRow,
    ) {
        val now = nowUtc()
        writeTransaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO backend_merchants (merchant_id, branch_id, kra_pin, business_name, branch_name, vscu_base_url, integrator_name, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (merchant_id, branch_id) DO UPDATE SET
                    kra_pin = excluded.kra_pin,
                    business_name = excluded.business_name,
                    branch_name = excluded.branch_name,
                    vscu_base_url = COALESCE(excluded.vscu_base_url, backend_merchants.vscu_base_url),
                    integrator_name = excluded.integrator_name
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, merchant.merchantId)
                ps.setString(2, merchant.branchId)
                ps.setString(3, merchant.kraPin)
                ps.setString(4, merchant.businessName)
                ps.setString(5, merchant.branchName)
                ps.setNullableString(6, merchant.vscuBaseUrl)
                ps.setString(7, merchant.integratorName)
                ps.setString(8, now)
                ps.executeUpdate()
            }

            conn.prepareStatement(
                """
                INSERT INTO branch_invoice_counters (merchant_id, branch_id, next_invc_no, next_sar_no)
                VALUES (?, ?, 1, 1)
                ON CONFLICT (merchant_id, branch_id) DO NOTHING
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, merchant.merchantId)
                ps.setString(2, merchant.branchId)
                ps.executeUpdate()
            }

            conn.prepareStatement(
                """
                INSERT INTO backend_devices (device_id, merchant_id, branch_id, device_token, device_serial, hmac_secret, active, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (device_id) DO UPDATE SET
                    merchant_id = excluded.merchant_id,
                    branch_id = excluded.branch_id,
                    device_token = excluded.device_token,
                    device_serial = excluded.device_serial,
                    hmac_secret = COALESCE(excluded.hmac_secret, backend_devices.hmac_secret),
                    active = excluded.active
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, device.deviceId)
                ps.setString(2, device.merchantId)
                ps.setString(3, device.branchId)
                ps.setString(4, device.deviceToken)
                ps.setString(5, device.deviceSerial)
                ps.setNullableString(6, device.hmacSecret)
                ps.setInt(7, if (device.active) 1 else 0)
                ps.setString(8, now)
                ps.executeUpdate()
            }
        }
    }

    suspend fun findDeviceByToken(token: String): BackendDeviceRow? = readQuery { conn ->
        conn.prepareStatement(
            """
            SELECT device_id, merchant_id, branch_id, device_token, device_serial, hmac_secret, active
            FROM backend_devices
            WHERE device_token = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, token)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    BackendDeviceRow(
                        deviceId = rs.getString("device_id"),
                        merchantId = rs.getString("merchant_id"),
                        branchId = rs.getString("branch_id"),
                        deviceToken = rs.getString("device_token"),
                        deviceSerial = rs.getString("device_serial"),
                        hmacSecret = rs.getString("hmac_secret"),
                        active = rs.getInt("active") == 1,
                    )
                } else {
                    null
                }
            }
        }
    }

    suspend fun findDeviceById(deviceId: String): BackendDeviceRow? = readQuery { conn ->
        conn.prepareStatement(
            """
            SELECT device_id, merchant_id, branch_id, device_token, device_serial, hmac_secret, active
            FROM backend_devices
            WHERE device_id = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, deviceId)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    BackendDeviceRow(
                        deviceId = rs.getString("device_id"),
                        merchantId = rs.getString("merchant_id"),
                        branchId = rs.getString("branch_id"),
                        deviceToken = rs.getString("device_token"),
                        deviceSerial = rs.getString("device_serial"),
                        hmacSecret = rs.getString("hmac_secret"),
                        active = rs.getInt("active") == 1,
                    )
                } else {
                    null
                }
            }
        }
    }

    suspend fun findMerchant(merchantId: String, branchId: String): BackendMerchantRow? = readQuery { conn ->
        conn.prepareStatement(
            """
            SELECT merchant_id, branch_id, kra_pin, business_name, branch_name, vscu_base_url, integrator_name
            FROM backend_merchants
            WHERE merchant_id = ? AND branch_id = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.setString(2, branchId)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    BackendMerchantRow(
                        merchantId = rs.getString("merchant_id"),
                        branchId = rs.getString("branch_id"),
                        kraPin = rs.getString("kra_pin"),
                        businessName = rs.getString("business_name"),
                        branchName = rs.getString("branch_name"),
                        vscuBaseUrl = rs.getString("vscu_base_url"),
                        integratorName = rs.getString("integrator_name"),
                    )
                } else {
                    null
                }
            }
        }
    }

    suspend fun findIntegratorNameForMerchant(merchantId: String): String? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT integrator_name FROM backend_merchants WHERE merchant_id = ? LIMIT 1",
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getString("integrator_name") else null
            }
        }
    }

    // -------------------------------------------------------------------------
    // KRA Code Lists
    // -------------------------------------------------------------------------

    suspend fun seedDefaultKraCodesIfEmpty() {
        val count = readQuery { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM backend_kra_codes").use { rs ->
                    rs.next(); rs.getLong(1)
                }
            }
        }
        if (count == 0L) {
            upsertKraCodes(KraDefaultCodeLists.ALL_DEFAULTS)
        }
    }

    suspend fun upsertKraCodes(codes: List<KraCodeItem>) {
        if (codes.isEmpty()) return
        val now = nowUtc()
        writeTransaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO backend_kra_codes (code_group, code, name, description, sort_order, synced_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (code_group, code) DO UPDATE SET
                    name = excluded.name,
                    description = excluded.description,
                    sort_order = excluded.sort_order,
                    synced_at = excluded.synced_at
                """.trimIndent(),
            ).use { ps ->
                for (item in codes) {
                    ps.setString(1, item.codeGroup)
                    ps.setString(2, item.code)
                    ps.setString(3, item.name)
                    ps.setNullableString(4, item.description)
                    ps.setInt(5, item.sortOrder)
                    ps.setString(6, now)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    suspend fun getKraCodes(group: String?): List<KraCodeItem> = readQuery { conn ->
        val sql = if (group.isNullOrBlank()) {
            "SELECT code_group, code, name, description, sort_order FROM backend_kra_codes ORDER BY code_group ASC, sort_order ASC, code ASC"
        } else {
            "SELECT code_group, code, name, description, sort_order FROM backend_kra_codes WHERE code_group = ? ORDER BY sort_order ASC, code ASC"
        }
        conn.prepareStatement(sql).use { ps ->
            if (!group.isNullOrBlank()) {
                ps.setString(1, group.trim().uppercase())
            }
            ps.executeQuery().use { rs ->
                val list = mutableListOf<KraCodeItem>()
                while (rs.next()) {
                    list += KraCodeItem(
                        codeGroup = rs.getString("code_group"),
                        code = rs.getString("code"),
                        name = rs.getString("name"),
                        description = rs.getString("description"),
                        sortOrder = rs.getInt("sort_order"),
                    )
                }
                list
            }
        }
    }

    // -------------------------------------------------------------------------
    // Device Chain Log & Heads
    // -------------------------------------------------------------------------

    suspend fun <T> withDeviceChainAuditTransaction(
        deviceId: String,
        block: (
            head: DeviceChainHeadRow?,
            hmacSecret: String?,
            loadLogEntries: (List<Long>) -> Map<Long, DeviceChainLogRow>,
            commitEntries: (List<DeviceChainLogRow>, Long, String) -> Unit,
        ) -> T,
    ): T = writeTransaction { conn ->
        val head = conn.prepareStatement(
            "SELECT device_id, last_verified_sequence, last_verified_head_hash, updated_at FROM device_chain_heads WHERE device_id = ?",
        ).use { ps ->
            ps.setString(1, deviceId)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    DeviceChainHeadRow(
                        deviceId = rs.getString("device_id"),
                        lastVerifiedSequence = rs.getLong("last_verified_sequence"),
                        lastVerifiedHeadHash = rs.getString("last_verified_head_hash"),
                        updatedAt = rs.getString("updated_at"),
                    )
                } else {
                    null
                }
            }
        }

        val hmacSecret = conn.prepareStatement(
            "SELECT hmac_secret FROM backend_devices WHERE device_id = ?",
        ).use { ps ->
            ps.setString(1, deviceId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getString("hmac_secret") else null
            }
        }

        val loadLogs: (List<Long>) -> Map<Long, DeviceChainLogRow> = { sequences ->
            if (sequences.isEmpty()) {
                emptyMap()
            } else {
                val placeholders = sequences.joinToString(",") { "?" }
                conn.prepareStatement(
                    """
                    SELECT device_id, receipt_sequence, sale_id, prev_hash, entry_hash, recorded_at
                    FROM backend_device_chain_log
                    WHERE device_id = ? AND receipt_sequence IN ($placeholders)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, deviceId)
                    sequences.forEachIndexed { idx, seq -> ps.setLong(idx + 2, seq) }
                    ps.executeQuery().use { rs ->
                        val map = mutableMapOf<Long, DeviceChainLogRow>()
                        while (rs.next()) {
                            val row = DeviceChainLogRow(
                                deviceId = rs.getString("device_id"),
                                receiptSequence = rs.getLong("receipt_sequence"),
                                saleId = rs.getString("sale_id"),
                                prevHash = rs.getString("prev_hash"),
                                entryHash = rs.getString("entry_hash"),
                                recordedAt = rs.getString("recorded_at"),
                            )
                            map[row.receiptSequence] = row
                        }
                        map
                    }
                }
            }
        }

        val commitEntries: (List<DeviceChainLogRow>, Long, String) -> Unit = { newEntries, newHeadSeq, newHeadHash ->
            if (newEntries.isNotEmpty()) {
                val now = nowUtc()
                conn.prepareStatement(
                    """
                    INSERT INTO backend_device_chain_log (device_id, receipt_sequence, sale_id, prev_hash, entry_hash, recorded_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { ps ->
                    for (entry in newEntries) {
                        ps.setString(1, entry.deviceId)
                        ps.setLong(2, entry.receiptSequence)
                        ps.setString(3, entry.saleId)
                        ps.setString(4, entry.prevHash)
                        ps.setString(5, entry.entryHash)
                        ps.setString(6, now)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }

                conn.prepareStatement(
                    """
                    INSERT INTO device_chain_heads (device_id, last_verified_sequence, last_verified_head_hash, updated_at)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (device_id) DO UPDATE SET
                        last_verified_sequence = excluded.last_verified_sequence,
                        last_verified_head_hash = excluded.last_verified_head_hash,
                        updated_at = excluded.updated_at
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, deviceId)
                    ps.setLong(2, newHeadSeq)
                    ps.setString(3, newHeadHash)
                    ps.setString(4, now)
                    ps.executeUpdate()
                }
            }
        }

        block(head, hmacSecret, loadLogs, commitEntries)
    }

    suspend fun getDeviceChainHead(deviceId: String): DeviceChainHeadRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT device_id, last_verified_sequence, last_verified_head_hash, updated_at FROM device_chain_heads WHERE device_id = ?",
        ).use { ps ->
            ps.setString(1, deviceId)
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    DeviceChainHeadRow(
                        deviceId = rs.getString("device_id"),
                        lastVerifiedSequence = rs.getLong("last_verified_sequence"),
                        lastVerifiedHeadHash = rs.getString("last_verified_head_hash"),
                        updatedAt = rs.getString("updated_at"),
                    )
                } else {
                    null
                }
            }
        }
    }

    suspend fun getDeviceChainLogEntries(
        deviceId: String,
        sequences: List<Long>,
    ): Map<Long, DeviceChainLogRow> {
        if (sequences.isEmpty()) return emptyMap()
        return readQuery { conn ->
            val placeholders = sequences.joinToString(",") { "?" }
            conn.prepareStatement(
                """
                SELECT device_id, receipt_sequence, sale_id, prev_hash, entry_hash, recorded_at
                FROM backend_device_chain_log
                WHERE device_id = ? AND receipt_sequence IN ($placeholders)
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, deviceId)
                sequences.forEachIndexed { idx, seq -> ps.setLong(idx + 2, seq) }
                ps.executeQuery().use { rs ->
                    val map = mutableMapOf<Long, DeviceChainLogRow>()
                    while (rs.next()) {
                        val row = DeviceChainLogRow(
                            deviceId = rs.getString("device_id"),
                            receiptSequence = rs.getLong("receipt_sequence"),
                            saleId = rs.getString("sale_id"),
                            prevHash = rs.getString("prev_hash"),
                            entryHash = rs.getString("entry_hash"),
                            recordedAt = rs.getString("recorded_at"),
                        )
                        map[row.receiptSequence] = row
                    }
                    map
                }
            }
        }
    }

    suspend fun commitChainEntriesAndAdvanceHead(
        deviceId: String,
        newEntries: List<DeviceChainLogRow>,
        newHeadSequence: Long,
        newHeadHash: String,
    ) {
        if (newEntries.isEmpty()) return
        val now = nowUtc()
        writeTransaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO backend_device_chain_log (device_id, receipt_sequence, sale_id, prev_hash, entry_hash, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { ps ->
                for (entry in newEntries) {
                    ps.setString(1, entry.deviceId)
                    ps.setLong(2, entry.receiptSequence)
                    ps.setString(3, entry.saleId)
                    ps.setString(4, entry.prevHash)
                    ps.setString(5, entry.entryHash)
                    ps.setString(6, now)
                    ps.addBatch()
                }
                ps.executeBatch()
            }

            conn.prepareStatement(
                """
                INSERT INTO device_chain_heads (device_id, last_verified_sequence, last_verified_head_hash, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (device_id) DO UPDATE SET
                    last_verified_sequence = excluded.last_verified_sequence,
                    last_verified_head_hash = excluded.last_verified_head_hash,
                    updated_at = excluded.updated_at
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, deviceId)
                ps.setLong(2, newHeadSequence)
                ps.setString(3, newHeadHash)
                ps.setString(4, now)
                ps.executeUpdate()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Fiscal Invoices & Branch Sequence Allocation
    // -------------------------------------------------------------------------

    suspend fun findFiscalInvoice(saleId: String): BackendFiscalInvoiceRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?",
        ).use { ps ->
            ps.setString(1, saleId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toFiscalInvoiceRow() else null
            }
        }
    }

    suspend fun findFiscalInvoicesForBranch(merchantId: String, branchId: String): List<BackendFiscalInvoiceRow> =
        readQuery { conn ->
            conn.prepareStatement(
                "SELECT * FROM backend_fiscal_invoices WHERE merchant_id = ? AND branch_id = ? ORDER BY kra_invc_no ASC, created_at ASC",
            ).use { ps ->
                ps.setString(1, merchantId)
                ps.setString(2, branchId)
                ps.executeQuery().use { rs ->
                    val list = mutableListOf<BackendFiscalInvoiceRow>()
                    while (rs.next()) {
                        list += rs.toFiscalInvoiceRow()
                    }
                    list
                }
            }
        }

    /**
     * Atomically checks for an existing row for [sale.saleId] or allocates the next sequential
     * `kra_invc_no` for `(merchantId, branchId)` and inserts a durable `PENDING_KRA` binding
     * inside a single `BEGIN IMMEDIATE` transaction before any KRA call occurs.
     */
    suspend fun getOrBindPendingKraInvoice(
        merchantId: String,
        branchId: String,
        sale: SyncSaleDto,
    ): BackendFiscalInvoiceRow = writeTransaction { conn ->
        val existing = conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
            ps.setString(1, sale.saleId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toFiscalInvoiceRow() else null
            }
        }
        if (existing != null) {
            require(existing.merchantId == merchantId && existing.branchId == branchId) {
                "Sale ${sale.saleId} belongs to a different merchant/branch"
            }
            return@writeTransaction existing
        }

        conn.prepareStatement(
            """
            INSERT INTO branch_invoice_counters (merchant_id, branch_id, next_invc_no, next_sar_no)
            VALUES (?, ?, 1, 1)
            ON CONFLICT (merchant_id, branch_id) DO NOTHING
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.setString(2, branchId)
            ps.executeUpdate()
        }

        val allocatedInvcNo = conn.prepareStatement(
            "SELECT next_invc_no FROM branch_invoice_counters WHERE merchant_id = ? AND branch_id = ?",
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.setString(2, branchId)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "Missing branch_invoice_counters row for $merchantId/$branchId" }
                rs.getLong("next_invc_no")
            }
        }

        conn.prepareStatement(
            "UPDATE branch_invoice_counters SET next_invc_no = ? WHERE merchant_id = ? AND branch_id = ?",
        ).use { ps ->
            ps.setLong(1, allocatedInvcNo + 1L)
            ps.setString(2, merchantId)
            ps.setString(3, branchId)
            ps.executeUpdate()
        }

        val now = nowUtc()
        conn.prepareStatement(
            """
            INSERT INTO backend_fiscal_invoices (
                sale_id, merchant_id, branch_id, device_id, receipt_sequence,
                sale_type_code, receipt_type_code, original_sale_id, total_gross_cents,
                kra_invc_no, status, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_KRA', ?, ?)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, sale.saleId)
            ps.setString(2, merchantId)
            ps.setString(3, branchId)
            ps.setString(4, sale.deviceId)
            ps.setLong(5, sale.receiptSequence)
            ps.setString(6, sale.saleTypeCode.code)
            ps.setString(7, sale.receiptTypeCode.code)
            ps.setNullableString(8, sale.originalSaleId)
            ps.setLong(9, sale.totalGrossCents)
            ps.setLong(10, allocatedInvcNo)
            ps.setString(11, now)
            ps.setString(12, now)
            ps.executeUpdate()
        }

        insertInvoiceItems(conn, sale)

        conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
            ps.setString(1, sale.saleId)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.toFiscalInvoiceRow()
            }
        }
    }

    suspend fun recordPreKraRejectedInvoice(
        merchantId: String,
        branchId: String,
        sale: SyncSaleDto,
        errorCode: String,
        errorMessage: String,
    ): BackendFiscalInvoiceRow = writeTransaction { conn ->
        val existing = conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
            ps.setString(1, sale.saleId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toFiscalInvoiceRow() else null
            }
        }

        if (existing != null) {
            if (existing.status != BackendInvoiceStatus.PENDING_KRA) {
                return@writeTransaction existing
            }
            conn.prepareStatement(
                """
                UPDATE backend_fiscal_invoices
                SET status = 'REJECTED_DEAD_LETTER', error_code = ?, error_message = ?, updated_at = ?
                WHERE sale_id = ?
                """.trimIndent(),
            ).use { upd ->
                upd.setString(1, errorCode)
                upd.setString(2, errorMessage)
                upd.setString(3, nowUtc())
                upd.setString(4, sale.saleId)
                upd.executeUpdate()
            }
        } else {
            val now = nowUtc()
            conn.prepareStatement(
                """
                INSERT INTO backend_fiscal_invoices (
                    sale_id, merchant_id, branch_id, device_id, receipt_sequence,
                    sale_type_code, receipt_type_code, original_sale_id, total_gross_cents,
                    kra_invc_no, status, error_code, error_message, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 'REJECTED_DEAD_LETTER', ?, ?, ?, ?)
                """.trimIndent(),
            ).use { ins ->
                ins.setString(1, sale.saleId)
                ins.setString(2, merchantId)
                ins.setString(3, branchId)
                ins.setString(4, sale.deviceId)
                ins.setLong(5, sale.receiptSequence)
                ins.setString(6, sale.saleTypeCode.code)
                ins.setString(7, sale.receiptTypeCode.code)
                ins.setNullableString(8, sale.originalSaleId)
                ins.setLong(9, sale.totalGrossCents)
                ins.setString(10, errorCode)
                ins.setString(11, errorMessage)
                ins.setString(12, now)
                ins.setString(13, now)
                ins.executeUpdate()
            }
            insertInvoiceItems(conn, sale)
        }

        conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
            ps.setString(1, sale.saleId)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.toFiscalInvoiceRow()
            }
        }
    }

    suspend fun markInvoiceSynced(
        saleId: String,
        etimsRcptNo: Long,
        etimsInvcNo: Long,
        etimsCuSerial: String,
        etimsIntrlData: String,
        etimsReceiptSign: String,
        etimsQrCodeUrl: String?,
        fiscalMode: FiscalMode,
    ): BackendFiscalInvoiceRow {
        val now = nowUtc()
        return writeTransaction { conn ->
            conn.prepareStatement(
                """
                UPDATE backend_fiscal_invoices
                SET status = 'SYNCED',
                    etims_rcpt_no = ?,
                    etims_invc_no = ?,
                    etims_cu_serial = ?,
                    etims_intrl_data = ?,
                    etims_receipt_sign = ?,
                    etims_qr_code_url = ?,
                    fiscal_mode = ?,
                    error_code = NULL,
                    error_message = NULL,
                    updated_at = ?
                WHERE sale_id = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setLong(1, etimsRcptNo)
                ps.setLong(2, etimsInvcNo)
                ps.setString(3, etimsCuSerial)
                ps.setString(4, etimsIntrlData)
                ps.setString(5, etimsReceiptSign)
                ps.setNullableString(6, etimsQrCodeUrl)
                ps.setString(7, fiscalMode.name)
                ps.setString(8, now)
                ps.setString(9, saleId)
                ps.executeUpdate()
            }

            conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
                ps.setString(1, saleId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.toFiscalInvoiceRow()
                }
            }
        }
    }

    suspend fun updateInvoicePendingError(
        saleId: String,
        errorCode: String,
        errorMessage: String,
    ): BackendFiscalInvoiceRow {
        val now = nowUtc()
        return writeTransaction { conn ->
            conn.prepareStatement(
                """
                UPDATE backend_fiscal_invoices
                SET error_code = ?, error_message = ?, updated_at = ?
                WHERE sale_id = ? AND status = 'PENDING_KRA'
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, errorCode)
                ps.setString(2, errorMessage)
                ps.setString(3, now)
                ps.setString(4, saleId)
                ps.executeUpdate()
            }
            conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
                ps.setString(1, saleId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.toFiscalInvoiceRow()
                }
            }
        }
    }

    suspend fun markInvoiceDeadLetter(
        saleId: String,
        errorCode: String,
        errorMessage: String,
    ): BackendFiscalInvoiceRow {
        val now = nowUtc()
        return writeTransaction { conn ->
            conn.prepareStatement(
                """
                UPDATE backend_fiscal_invoices
                SET status = 'REJECTED_DEAD_LETTER', error_code = ?, error_message = ?, updated_at = ?
                WHERE sale_id = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, errorCode)
                ps.setString(2, errorMessage)
                ps.setString(3, now)
                ps.setString(4, saleId)
                ps.executeUpdate()
            }
            conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
                ps.setString(1, saleId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    rs.toFiscalInvoiceRow()
                }
            }
        }
    }

    data class OriginalSaleRefundState(
        val originalInvoice: BackendFiscalInvoiceRow,
        val originalItemQtyByItemId: Map<String, Long>,
        val alreadyRefundedGrossCents: Long,
        val alreadyRefundedQtyByItemId: Map<String, Long>,
    )

    suspend fun loadOriginalSaleRefundState(
        merchantId: String,
        branchId: String,
        originalSaleId: String,
        excludeRefundSaleId: String,
    ): OriginalSaleRefundState? = readQuery { conn ->
        val orig = conn.prepareStatement("SELECT * FROM backend_fiscal_invoices WHERE sale_id = ?").use { ps ->
            ps.setString(1, originalSaleId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toFiscalInvoiceRow() else null
            }
        } ?: return@readQuery null

        val origItems = mutableMapOf<String, Long>()
        conn.prepareStatement(
            "SELECT item_id, SUM(quantity_milli) AS total_qty FROM backend_fiscal_invoice_items WHERE sale_id = ? GROUP BY item_id",
        ).use { ps ->
            ps.setString(1, originalSaleId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    origItems[rs.getString("item_id")] = rs.getLong("total_qty")
                }
            }
        }

        val refundedGross = conn.prepareStatement(
            """
            SELECT COALESCE(SUM(total_gross_cents), 0) AS refunded_gross
            FROM backend_fiscal_invoices
            WHERE original_sale_id = ?
              AND merchant_id = ?
              AND branch_id = ?
              AND receipt_type_code = 'R'
              AND status IN ('SYNCED', 'PENDING_KRA')
              AND sale_id != ?
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, originalSaleId)
            ps.setString(2, merchantId)
            ps.setString(3, branchId)
            ps.setString(4, excludeRefundSaleId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getLong("refunded_gross") else 0L
            }
        }

        val refundedItems = mutableMapOf<String, Long>()
        conn.prepareStatement(
            """
            SELECT i.item_id, COALESCE(SUM(i.quantity_milli), 0) AS refunded_qty
            FROM backend_fiscal_invoice_items i
            JOIN backend_fiscal_invoices inv ON inv.sale_id = i.sale_id
            WHERE inv.original_sale_id = ?
              AND inv.merchant_id = ?
              AND inv.branch_id = ?
              AND inv.receipt_type_code = 'R'
              AND inv.status IN ('SYNCED', 'PENDING_KRA')
              AND inv.sale_id != ?
            GROUP BY i.item_id
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, originalSaleId)
            ps.setString(2, merchantId)
            ps.setString(3, branchId)
            ps.setString(4, excludeRefundSaleId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    refundedItems[rs.getString("item_id")] = rs.getLong("refunded_qty")
                }
            }
        }

        OriginalSaleRefundState(
            originalInvoice = orig,
            originalItemQtyByItemId = origItems,
            alreadyRefundedGrossCents = refundedGross,
            alreadyRefundedQtyByItemId = refundedItems,
        )
    }

    private fun insertInvoiceItems(conn: Connection, sale: SyncSaleDto) {
        conn.prepareStatement(
            """
            INSERT INTO backend_fiscal_invoice_items (sale_id, line_number, item_id, quantity_milli, gross_amount_cents)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (sale_id, line_number) DO NOTHING
            """.trimIndent(),
        ).use { ps ->
            for (item in sale.items) {
                ps.setString(1, sale.saleId)
                ps.setInt(2, item.lineNumber)
                ps.setString(3, item.itemId)
                ps.setLong(4, item.quantityMilli)
                ps.setLong(5, item.grossAmountCents)
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    // -------------------------------------------------------------------------
    // Stock Movements
    // -------------------------------------------------------------------------

    suspend fun findStockReport(movementId: String): BackendStockReportRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT * FROM backend_stock_reports WHERE movement_id = ?",
        ).use { ps ->
            ps.setString(1, movementId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toStockReportRow() else null
            }
        }
    }

    /**
     * Atomically returns an existing stock report row or allocates and binds a sequential `sar_no`
     * with `status = 'PENDING_KRA'` inside a single `BEGIN IMMEDIATE` transaction before calling KRA.
     */
    suspend fun getOrBindPendingStockReport(
        merchantId: String,
        branchId: String,
        deviceId: String,
        dto: StockMovementSyncDto,
    ): BackendStockReportRow = writeTransaction { conn ->
        val existing = conn.prepareStatement("SELECT * FROM backend_stock_reports WHERE movement_id = ?").use { ps ->
            ps.setString(1, dto.movementId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toStockReportRow() else null
            }
        }
        if (existing != null) {
            return@writeTransaction existing
        }

        conn.prepareStatement(
            """
            INSERT INTO branch_invoice_counters (merchant_id, branch_id, next_invc_no, next_sar_no)
            VALUES (?, ?, 1, 1)
            ON CONFLICT (merchant_id, branch_id) DO NOTHING
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.setString(2, branchId)
            ps.executeUpdate()
        }

        val sarNo = conn.prepareStatement(
            "SELECT next_sar_no FROM branch_invoice_counters WHERE merchant_id = ? AND branch_id = ?",
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.setString(2, branchId)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.getLong("next_sar_no")
            }
        }

        conn.prepareStatement(
            "UPDATE branch_invoice_counters SET next_sar_no = ? WHERE merchant_id = ? AND branch_id = ?",
        ).use { ps ->
            ps.setLong(1, sarNo + 1L)
            ps.setString(2, merchantId)
            ps.setString(3, branchId)
            ps.executeUpdate()
        }

        conn.prepareStatement(
            """
            INSERT INTO backend_stock_reports (
                movement_id, merchant_id, branch_id, device_id, item_id,
                movement_type, quantity_milli, sar_no, status, kra_reported_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_KRA', NULL)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, dto.movementId)
            ps.setString(2, merchantId)
            ps.setString(3, branchId)
            ps.setString(4, deviceId)
            ps.setString(5, dto.itemId)
            ps.setString(6, dto.movementType.name)
            ps.setLong(7, dto.quantityMilli)
            ps.setLong(8, sarNo)
            ps.executeUpdate()
        }

        conn.prepareStatement("SELECT * FROM backend_stock_reports WHERE movement_id = ?").use { ps ->
            ps.setString(1, dto.movementId)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.toStockReportRow()
            }
        }
    }

    suspend fun markStockReportSynced(movementId: String, kraReportedAt: String) {
        writeTransaction { conn ->
            conn.prepareStatement(
                "UPDATE backend_stock_reports SET status = 'SYNCED', kra_reported_at = ? WHERE movement_id = ?",
            ).use { ps ->
                ps.setString(1, kraReportedAt)
                ps.setString(2, movementId)
                ps.executeUpdate()
            }
        }
    }

    private fun ResultSet.toStockReportRow(): BackendStockReportRow = BackendStockReportRow(
        movementId = getString("movement_id"),
        merchantId = getString("merchant_id"),
        branchId = getString("branch_id"),
        deviceId = getString("device_id"),
        itemId = getString("item_id"),
        movementType = getString("movement_type"),
        quantityMilli = getLong("quantity_milli"),
        sarNo = getLong("sar_no"),
        status = BackendStockReportStatus.valueOf(getString("status")),
        kraReportedAt = getString("kra_reported_at"),
    )

    // -------------------------------------------------------------------------
    // Registered Items
    // -------------------------------------------------------------------------

    suspend fun saveRegisteredItem(request: RegisterItemRequest, registered: Boolean) {
        val now = nowUtc()
        writeTransaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO backend_registered_items (
                    merchant_id, branch_id, item_id, sku, name, kra_item_code,
                    item_type_code, item_class_code, origin_country_code, packaging_unit_code,
                    quantity_unit_code, tax_type_code, unit_price_cents, barcode, registered, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (merchant_id, branch_id, item_id) DO UPDATE SET
                    sku = excluded.sku,
                    name = excluded.name,
                    kra_item_code = excluded.kra_item_code,
                    item_type_code = excluded.item_type_code,
                    item_class_code = excluded.item_class_code,
                    origin_country_code = excluded.origin_country_code,
                    packaging_unit_code = excluded.packaging_unit_code,
                    quantity_unit_code = excluded.quantity_unit_code,
                    tax_type_code = excluded.tax_type_code,
                    unit_price_cents = excluded.unit_price_cents,
                    barcode = excluded.barcode,
                    registered = excluded.registered,
                    updated_at = excluded.updated_at
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, request.merchantId)
                ps.setString(2, request.branchId)
                ps.setString(3, request.itemId)
                ps.setString(4, request.sku)
                ps.setString(5, request.name)
                ps.setString(6, request.kraItemCode)
                ps.setString(7, request.itemTypeCode)
                ps.setString(8, request.itemClassCode)
                ps.setString(9, request.originCountryCode)
                ps.setString(10, request.packagingUnitCode)
                ps.setString(11, request.quantityUnitCode)
                ps.setString(12, request.taxTypeCode.code)
                ps.setLong(13, request.unitPriceCents)
                ps.setNullableString(14, request.barcode)
                ps.setInt(15, if (registered) 1 else 0)
                ps.setString(16, now)
                ps.executeUpdate()
            }
        }
    }

    // -------------------------------------------------------------------------
    // M-Pesa Transactions
    // -------------------------------------------------------------------------

    suspend fun upsertMpesaTransaction(row: BackendMpesaTxRow) {
        writeTransaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO backend_mpesa_transactions (
                    payment_id, merchant_id, branch_id, device_id, sale_id,
                    checkout_request_id, merchant_request_id, mpesa_reference,
                    phone_number, amount_cents, verification_status, result_desc,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (payment_id) DO UPDATE SET
                    checkout_request_id = COALESCE(excluded.checkout_request_id, backend_mpesa_transactions.checkout_request_id),
                    merchant_request_id = COALESCE(excluded.merchant_request_id, backend_mpesa_transactions.merchant_request_id),
                    mpesa_reference = COALESCE(excluded.mpesa_reference, backend_mpesa_transactions.mpesa_reference),
                    phone_number = COALESCE(excluded.phone_number, backend_mpesa_transactions.phone_number),
                    verification_status = excluded.verification_status,
                    result_desc = excluded.result_desc,
                    updated_at = excluded.updated_at
                WHERE backend_mpesa_transactions.merchant_id = excluded.merchant_id
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, row.paymentId)
                ps.setString(2, row.merchantId)
                ps.setString(3, row.branchId)
                ps.setString(4, row.deviceId)
                ps.setString(5, row.saleId)
                ps.setNullableString(6, row.checkoutRequestId)
                ps.setNullableString(7, row.merchantRequestId)
                ps.setNullableString(8, row.mpesaReference)
                ps.setNullableString(9, row.phoneNumber)
                ps.setLong(10, row.amountCents)
                ps.setString(11, row.verificationStatus.name)
                ps.setNullableString(12, row.resultDesc)
                ps.setString(13, row.createdAt)
                ps.setString(14, row.updatedAt)
                ps.executeUpdate()
            }
        }
    }

    suspend fun findMpesaByCheckoutRequestId(checkoutRequestId: String): BackendMpesaTxRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT * FROM backend_mpesa_transactions WHERE checkout_request_id = ?",
        ).use { ps ->
            ps.setString(1, checkoutRequestId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toMpesaTxRow() else null
            }
        }
    }

    suspend fun findMpesaByPaymentId(merchantId: String, paymentId: String): BackendMpesaTxRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT * FROM backend_mpesa_transactions WHERE merchant_id = ? AND payment_id = ?",
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.setString(2, paymentId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toMpesaTxRow() else null
            }
        }
    }

    suspend fun findMpesaByPaymentIdAny(paymentId: String): BackendMpesaTxRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT * FROM backend_mpesa_transactions WHERE payment_id = ?",
        ).use { ps ->
            ps.setString(1, paymentId)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toMpesaTxRow() else null
            }
        }
    }

    suspend fun findMpesaByReference(merchantId: String, mpesaReference: String): BackendMpesaTxRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT * FROM backend_mpesa_transactions WHERE merchant_id = ? AND mpesa_reference = ?",
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.setString(2, mpesaReference)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toMpesaTxRow() else null
            }
        }
    }

    suspend fun findMpesaByReferenceAny(mpesaReference: String): BackendMpesaTxRow? = readQuery { conn ->
        conn.prepareStatement(
            "SELECT * FROM backend_mpesa_transactions WHERE mpesa_reference = ?",
        ).use { ps ->
            ps.setString(1, mpesaReference)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.toMpesaTxRow() else null
            }
        }
    }

    // -------------------------------------------------------------------------
    // Onboarding Steps
    // -------------------------------------------------------------------------

    suspend fun getOnboardingSteps(merchantId: String): List<OnboardingStepDto> = readQuery { conn ->
        conn.prepareStatement(
            "SELECT step_key, title, description, status, notes, updated_at FROM backend_onboarding_steps WHERE merchant_id = ? ORDER BY rowid ASC",
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<OnboardingStepDto>()
                while (rs.next()) {
                    list += OnboardingStepDto(
                        stepKey = rs.getString("step_key"),
                        title = rs.getString("title"),
                        description = rs.getString("description"),
                        status = OnboardingStepStatus.valueOf(rs.getString("status")),
                        notes = rs.getString("notes"),
                        updatedAt = rs.getString("updated_at"),
                    )
                }
                list
            }
        }
    }

    suspend fun seedOnboardingStepsIfAbsent(merchantId: String, defaults: List<OnboardingStepDto>) {
        val now = nowUtc()
        writeTransaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO backend_onboarding_steps (merchant_id, step_key, title, description, status, notes, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (merchant_id, step_key) DO NOTHING
                """.trimIndent(),
            ).use { ps ->
                for (step in defaults) {
                    ps.setString(1, merchantId)
                    ps.setString(2, step.stepKey)
                    ps.setString(3, step.title)
                    ps.setString(4, step.description)
                    ps.setString(5, step.status.name)
                    ps.setNullableString(6, step.notes)
                    ps.setString(7, step.updatedAt ?: now)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    suspend fun updateOnboardingStep(
        merchantId: String,
        stepKey: String,
        status: OnboardingStepStatus,
        notes: String?,
    ): Boolean {
        val now = nowUtc()
        val updated = writeTransaction { conn ->
            conn.prepareStatement(
                """
                UPDATE backend_onboarding_steps
                SET status = ?, notes = COALESCE(?, notes), updated_at = ?
                WHERE merchant_id = ? AND step_key = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, status.name)
                ps.setNullableString(2, notes)
                ps.setString(3, now)
                ps.setString(4, merchantId)
                ps.setString(5, stepKey)
                ps.executeUpdate()
            }
        }
        return updated > 0
    }

    // -------------------------------------------------------------------------
    // Telemetry Events
    // -------------------------------------------------------------------------

    suspend fun insertTelemetryEvents(
        merchantId: String,
        branchId: String,
        deviceId: String,
        events: List<TelemetryEventDto>,
    ): Int {
        if (events.isEmpty()) return 0
        val now = nowUtc()
        return writeTransaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO backend_telemetry_events (
                    event_id, merchant_id, branch_id, device_id,
                    event_type, severity, payload_json, created_at, received_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (event_id) DO NOTHING
                """.trimIndent(),
            ).use { ps ->
                for (event in events) {
                    ps.setString(1, event.eventId)
                    ps.setString(2, merchantId)
                    ps.setString(3, branchId)
                    ps.setString(4, deviceId)
                    ps.setString(5, event.eventType)
                    ps.setString(6, event.severity.name)
                    ps.setString(7, event.payloadJson)
                    ps.setString(8, event.createdAt)
                    ps.setString(9, now)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
            events.size
        }
    }

    suspend fun getTelemetryEventsForMerchant(merchantId: String): List<TelemetryEventDto> = readQuery { conn ->
        conn.prepareStatement(
            "SELECT event_id, event_type, severity, payload_json, created_at FROM backend_telemetry_events WHERE merchant_id = ? ORDER BY received_at ASC",
        ).use { ps ->
            ps.setString(1, merchantId)
            ps.executeQuery().use { rs ->
                val list = mutableListOf<TelemetryEventDto>()
                while (rs.next()) {
                    list += TelemetryEventDto(
                        eventId = rs.getString("event_id"),
                        eventType = rs.getString("event_type"),
                        severity = TelemetrySeverity.valueOf(rs.getString("severity")),
                        payloadJson = rs.getString("payload_json"),
                        createdAt = rs.getString("created_at"),
                    )
                }
                list
            }
        }
    }

    override fun close() {
        runCatching {
            if (!isMemoryDb && readConnection !== writeConnection) {
                readConnection.close()
            }
        }
        runCatching { writeConnection.close() }
        runCatching { readerDispatcher?.close() }
        runCatching { writerDispatcher.close() }
    }

    private fun PreparedStatement.setNullableString(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private fun ResultSet.toFiscalInvoiceRow(): BackendFiscalInvoiceRow = BackendFiscalInvoiceRow(
        saleId = getString("sale_id"),
        merchantId = getString("merchant_id"),
        branchId = getString("branch_id"),
        deviceId = getString("device_id"),
        receiptSequence = getLong("receipt_sequence"),
        saleTypeCode = getString("sale_type_code"),
        receiptTypeCode = getString("receipt_type_code"),
        originalSaleId = getString("original_sale_id"),
        totalGrossCents = getLong("total_gross_cents"),
        kraInvcNo = getObject("kra_invc_no")?.let { (it as Number).toLong() },
        status = BackendInvoiceStatus.valueOf(getString("status")),
        etimsRcptNo = getObject("etims_rcpt_no")?.let { (it as Number).toLong() },
        etimsInvcNo = getObject("etims_invc_no")?.let { (it as Number).toLong() },
        etimsCuSerial = getString("etims_cu_serial"),
        etimsIntrlData = getString("etims_intrl_data"),
        etimsReceiptSign = getString("etims_receipt_sign"),
        etimsQrCodeUrl = getString("etims_qr_code_url"),
        fiscalMode = getString("fiscal_mode")?.let { FiscalMode.valueOf(it) },
        errorCode = getString("error_code"),
        errorMessage = getString("error_message"),
        createdAt = getString("created_at"),
        updatedAt = getString("updated_at"),
    )

    private fun ResultSet.toMpesaTxRow(): BackendMpesaTxRow = BackendMpesaTxRow(
        paymentId = getString("payment_id"),
        merchantId = getString("merchant_id"),
        branchId = getString("branch_id"),
        deviceId = getString("device_id"),
        saleId = getString("sale_id"),
        checkoutRequestId = getString("checkout_request_id"),
        merchantRequestId = getString("merchant_request_id"),
        mpesaReference = getString("mpesa_reference"),
        phoneNumber = getString("phone_number"),
        amountCents = getLong("amount_cents"),
        verificationStatus = PaymentVerificationStatus.valueOf(getString("verification_status")),
        resultDesc = getString("result_desc"),
        createdAt = getString("created_at"),
        updatedAt = getString("updated_at"),
    )
}
