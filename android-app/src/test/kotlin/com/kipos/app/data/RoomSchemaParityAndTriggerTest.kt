package com.kipos.app.data

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.kra.KraDefaultCodeLists
import com.kipos.shared.model.MoneyAndQuantity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomSchemaParityAndTriggerTest {

    private lateinit var roomDb: KiposDatabase
    private lateinit var refDb: SQLiteDatabase

    private data class ColumnDef(
        val name: String,
        val type: String,
        val notNull: Boolean,
        val pkIndex: Int,
    )

    private data class ForeignKeyDef(
        val fromCol: String,
        val targetTable: String,
        val toCol: String,
        val onDelete: String,
    )

    private data class IndexDef(
        val isUnique: Boolean,
        val isPartial: Boolean,
        val columns: List<String>,
    )

    @Before
    fun setUp() {
        roomDb = KiposDatabaseFactory.createInMemoryTestDatabase(
            context = ApplicationProvider.getApplicationContext(),
            allowMainThreadQueries = true,
        )
        // Trigger Room onCreate / onOpen
        roomDb.openHelper.writableDatabase

        refDb = SQLiteDatabase.create(null)
        refDb.setForeignKeyConstraintsEnabled(true)
        val schemaFile = locateSchemaSql()
        executeSqlScript(refDb, schemaFile.readText())
    }

    @After
    fun tearDown() {
        roomDb.close()
        refDb.close()
    }

    @Test
    fun `room schema matches schema sql tables columns foreign keys indexes triggers and views`() {
        val roomSupportDb = roomDb.openHelper.writableDatabase

        val expectedTables = setOf(
            "users",
            "devices",
            "kra_code_lists",
            "items",
            "item_barcodes",
            "sales",
            "sale_items",
            "payments",
            "sale_fiscal_results",
            "stock_movements",
            "etims_sync_queue",
            "sync_telemetry",
            "merchant_config",
        )

        val refTables = queryNames(refDb, "table")
            .filterNot { it.startsWith("sqlite_") || it == "android_metadata" }
            .toSet()
        val roomTables = queryNames(roomSupportDb, "table")
            .filterNot { it.startsWith("sqlite_") || it == "room_master_table" || it == "android_metadata" }
            .toSet()

        assertEquals("Reference tables mismatch", expectedTables, refTables)
        assertEquals("Room tables mismatch", expectedTables, roomTables)

        for (table in expectedTables) {
            val refCols = queryTableInfo(refDb, table)
            val roomCols = queryTableInfo(roomSupportDb, table)
            assertEquals("Column parity mismatch for table '$table'", refCols, roomCols)

            val refFks = queryForeignKeys(refDb, table)
            val roomFks = queryForeignKeys(roomSupportDb, table)
            assertEquals("Foreign key parity mismatch for table '$table'", refFks, roomFks)

            val refIndexes = queryIndexes(refDb, table)
            val roomIndexes = queryIndexes(roomSupportDb, table)
            assertEquals("Index parity mismatch for table '$table'", refIndexes, roomIndexes)
        }

        // Partial unique index name parity on payments
        val roomPaymentIndexNames = queryRawIndexNames(roomSupportDb, "payments")
        assertTrue(
            "payments_mpesa_ref_unique must exist in Room DB",
            "payments_mpesa_ref_unique" in roomPaymentIndexNames,
        )

        // Trigger parity (exact 10 triggers)
        val refTriggers = queryNames(refDb, "trigger").toSet()
        val roomTriggers = queryNames(roomSupportDb, "trigger").toSet()
        assertEquals("Trigger parity mismatch", refTriggers, roomTriggers)
        assertEquals(10, roomTriggers.size)

        // View parity
        val refViews = queryNames(refDb, "view").toSet()
        val roomViews = queryNames(roomSupportDb, "view").toSet()
        assertEquals("View parity mismatch", setOf("sales_with_sync_status"), refViews)
        assertEquals("Room view parity mismatch", refViews, roomViews)

        val refViewCols = queryTableInfo(refDb, "sales_with_sync_status").map { it.name }
        val roomViewCols = queryTableInfo(roomSupportDb, "sales_with_sync_status").map { it.name }
        assertEquals("View column parity mismatch", refViewCols, roomViewCols)
    }

    @Test
    fun `default KRA code lists are seeded on database creation`() {
        val count = roomDb.openHelper.writableDatabase.query("SELECT COUNT(*) FROM kra_code_lists").use { c ->
            c.moveToFirst()
            c.getInt(0)
        }
        assertEquals(KraDefaultCodeLists.ALL_DEFAULTS.size, count)
    }

    @Test
    fun `immutability triggers and partial unique index behave identically on Room and schema sql`() {
        verifyBehavioralInvariants(roomDb.openHelper.writableDatabase, checkSqlCheckConstraints = false)
        verifyBehavioralInvariants(refDb, checkSqlCheckConstraints = true)
    }

    private fun verifyBehavioralInvariants(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        checkSqlCheckConstraints: Boolean,
    ) {
        // Seed parent fixtures via raw SQL
        db.execSQL(
            """
            INSERT INTO users (user_id, merchant_id, branch_id, full_name, pin_hash, pin_salt, role, active, created_at)
            VALUES ('u1', 'm1', 'b1', 'Cashier One', 'hash', 'salt', 'CASHIER', 1, '2026-01-01T00:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO devices (device_id, merchant_id, branch_id, device_serial, cmc_registered, last_receipt_sequence, last_chain_hash, clock_tamper_flagged, play_integrity_status, created_at)
            VALUES ('d1', 'm1', 'b1', 'SER-001', 0, 1, '${HmacChainVerifier.GENESIS_HASH}', 0, 'UNKNOWN', '2026-01-01T00:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO items (item_id, sku, name, kra_item_code, item_type_code, item_class_code, origin_country_code, packaging_unit_code, quantity_unit_code, tax_type_code, tax_rate_bps, unit_price_cents, tax_inclusive, is_quick_add, quick_add_order, active, kra_registered, created_at, updated_at)
            VALUES ('i1', 'SKU-1', 'Sugar 1kg', NULL, '2', '50161509', 'KE', 'NT', 'KG', 'B', 1600, 15000, 1, 0, 0, 1, 0, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO sales (sale_id, device_id, cashier_id, receipt_sequence, sale_type_code, receipt_type_code, original_sale_id, customer_pin, customer_name, subtotal_net_cents, total_tax_cents, total_gross_cents, cash_tendered_cents, change_cents, device_timestamp, created_at, prev_hash, entry_hash)
            VALUES ('s1', 'd1', 'u1', 1, 'N', 'S', NULL, NULL, NULL, 12931, 2069, 15000, 15000, 0, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', '${HmacChainVerifier.GENESIS_HASH}', 'entryhash1')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO sale_items (sale_item_id, sale_id, line_number, item_id, item_name_snapshot, kra_item_code_snapshot, quantity_unit_code_snapshot, quantity_milli, unit_price_cents, tax_type_code, tax_rate_bps, net_amount_cents, tax_amount_cents, gross_amount_cents)
            VALUES ('si1', 's1', 1, 'i1', 'Sugar 1kg', NULL, 'KG', 1000, 15000, 'B', 1600, 12931, 2069, 15000)
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO sale_fiscal_results (sale_id, etims_rcpt_no, etims_invc_no, etims_cu_serial, etims_intrl_data, etims_receipt_sign, etims_qr_code_url, fiscal_mode, received_at)
            VALUES ('s1', 10, 10, 'CU-1', 'INT', 'SIGN', 'https://etims.example/qr', 'SIMULATOR', '2026-01-01T00:01:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO stock_movements (movement_id, item_id, movement_type, quantity_milli, reference_sale_id, note, cashier_id, created_at, kra_reported_at)
            VALUES ('m1', 'i1', 'SALE', -1000, 's1', 'sale', 'u1', '2026-01-01T00:00:00Z', NULL)
            """.trimIndent(),
        )

        // 1. UNIQUE(device_id, receipt_sequence) rejects duplicate
        assertThrowsConstraintOrTrigger {
            db.execSQL(
                """
                INSERT INTO sales (sale_id, device_id, cashier_id, receipt_sequence, sale_type_code, receipt_type_code, original_sale_id, subtotal_net_cents, total_tax_cents, total_gross_cents, device_timestamp, created_at, prev_hash, entry_hash)
                VALUES ('s_dup', 'd1', 'u1', 1, 'N', 'S', NULL, 0, 0, 0, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', 'h', 'h2')
                """.trimIndent(),
            )
        }

        // 2. sales, sale_items, sale_fiscal_results immutability triggers
        assertThrowsConstraintOrTrigger { db.execSQL("UPDATE sales SET total_gross_cents = 999 WHERE sale_id = 's1'") }
        assertThrowsConstraintOrTrigger { db.execSQL("DELETE FROM sales WHERE sale_id = 's1'") }
        assertThrowsConstraintOrTrigger { db.execSQL("UPDATE sale_items SET quantity_milli = 2000 WHERE sale_item_id = 'si1'") }
        assertThrowsConstraintOrTrigger { db.execSQL("DELETE FROM sale_items WHERE sale_item_id = 'si1'") }
        assertThrowsConstraintOrTrigger { db.execSQL("UPDATE sale_fiscal_results SET etims_rcpt_no = 99 WHERE sale_id = 's1'") }
        assertThrowsConstraintOrTrigger { db.execSQL("DELETE FROM sale_fiscal_results WHERE sale_id = 's1'") }

        // 3. stock_movements_immutable_core: cannot change core fields, can set kra_reported_at ONCE
        assertThrowsConstraintOrTrigger { db.execSQL("UPDATE stock_movements SET quantity_milli = -2000 WHERE movement_id = 'm1'") }
        db.execSQL("UPDATE stock_movements SET kra_reported_at = '2026-01-01T00:02:00Z' WHERE movement_id = 'm1'")
        assertThrowsConstraintOrTrigger { db.execSQL("UPDATE stock_movements SET kra_reported_at = '2026-01-01T00:03:00Z' WHERE movement_id = 'm1'") }
        assertThrowsConstraintOrTrigger { db.execSQL("DELETE FROM stock_movements WHERE movement_id = 'm1'") }

        // 4. payments_mpesa_ref_unique partial index: multiple NULLs allowed
        val normalizedBlank = MoneyAndQuantity.normalizeMpesaReference("   ")
        assertNull(normalizedBlank)
        db.execSQL(
            """
            INSERT INTO payments (payment_id, sale_id, method, amount_cents, mpesa_reference, verification_status, created_at)
            VALUES ('p_cash1', 's1', 'CASH', 5000, NULL, 'NOT_APPLICABLE', '2026-01-01T00:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO payments (payment_id, sale_id, method, amount_cents, mpesa_reference, verification_status, created_at)
            VALUES ('p_cash2', 's1', 'CASH', 5000, NULL, 'NOT_APPLICABLE', '2026-01-01T00:00:00Z')
            """.trimIndent(),
        )

        // Non-null M-Pesa reference uniqueness
        db.execSQL(
            """
            INSERT INTO payments (payment_id, sale_id, method, amount_cents, mpesa_reference, verification_status, created_at)
            VALUES ('p_mpesa1', 's1', 'MPESA', 5000, 'MPESA123XYZ', 'UNVERIFIED_OFFLINE', '2026-01-01T00:00:00Z')
            """.trimIndent(),
        )
        assertThrowsConstraintOrTrigger {
            db.execSQL(
                """
                INSERT INTO payments (payment_id, sale_id, method, amount_cents, mpesa_reference, verification_status, created_at)
                VALUES ('p_mpesa_dup', 's1', 'MPESA', 5000, 'MPESA123XYZ', 'UNVERIFIED_OFFLINE', '2026-01-01T00:00:00Z')
                """.trimIndent(),
            )
        }

        // 5. payments_immutable_core: core fields immutable, reconciliation allowed once while UNVERIFIED_OFFLINE
        assertThrowsConstraintOrTrigger {
            db.execSQL("UPDATE payments SET amount_cents = 1000 WHERE payment_id = 'p_mpesa1'")
        }
        assertThrowsConstraintOrTrigger {
            db.execSQL("UPDATE payments SET verification_status = 'VERIFIED' WHERE payment_id = 'p_cash1'")
        }
        db.execSQL("UPDATE payments SET verification_status = 'VERIFIED', mpesa_reference = 'MPESA123XYZ' WHERE payment_id = 'p_mpesa1'")
        assertThrowsConstraintOrTrigger {
            db.execSQL("UPDATE payments SET verification_status = 'FAILED' WHERE payment_id = 'p_mpesa1'")
        }
        assertThrowsConstraintOrTrigger {
            db.execSQL("DELETE FROM payments WHERE payment_id = 'p_mpesa1'")
        }

        if (checkSqlCheckConstraints) {
            // Blank mpesa_reference rejected by schema.sql CHECK
            assertThrowsConstraintOrTrigger {
                db.execSQL(
                    """
                    INSERT INTO payments (payment_id, sale_id, method, amount_cents, mpesa_reference, verification_status, created_at)
                    VALUES ('p_blank', 's1', 'MPESA', 100, '   ', 'UNVERIFIED_OFFLINE', '2026-01-01T00:00:00Z')
                    """.trimIndent(),
                )
            }
            // Refund without original_sale_id rejected by schema.sql CHECK
            assertThrowsConstraintOrTrigger {
                db.execSQL(
                    """
                    INSERT INTO sales (sale_id, device_id, cashier_id, receipt_sequence, sale_type_code, receipt_type_code, original_sale_id, subtotal_net_cents, total_tax_cents, total_gross_cents, device_timestamp, created_at, prev_hash, entry_hash)
                    VALUES ('s_bad_ref', 'd1', 'u1', 2, 'N', 'R', NULL, 0, 0, 0, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z', 'h', 'h2')
                    """.trimIndent(),
                )
            }
        }
    }

    private fun verifyBehavioralInvariants(db: SQLiteDatabase, checkSqlCheckConstraints: Boolean) {
        val wrapper = object : androidx.sqlite.db.SupportSQLiteDatabase by roomDb.openHelper.writableDatabase {
            override fun execSQL(sql: String) {
                db.execSQL(sql)
            }
        }
        verifyBehavioralInvariants(wrapper, checkSqlCheckConstraints)
    }

    private fun assertThrowsConstraintOrTrigger(block: () -> Unit) {
        try {
            block()
            fail("Expected SQLiteConstraintException or SQLiteException to be thrown")
        } catch (_: SQLiteConstraintException) {
            // Expected
        } catch (_: SQLiteException) {
            // Expected (RAISE(ABORT) surfaces as SQLiteConstraintException or SQLiteException depending on SQLite binding)
        }
    }

    private fun queryNames(db: androidx.sqlite.db.SupportSQLiteDatabase, type: String): List<String> {
        val names = mutableListOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type = ? ORDER BY name", arrayOf(type)).use { c ->
            while (c.moveToNext()) names += c.getString(0)
        }
        return names
    }

    private fun queryNames(db: SQLiteDatabase, type: String): List<String> {
        val names = mutableListOf<String>()
        db.rawQuery("SELECT name FROM sqlite_master WHERE type = ? ORDER BY name", arrayOf(type)).use { c ->
            while (c.moveToNext()) names += c.getString(0)
        }
        return names
    }

    private fun queryTableInfo(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): List<ColumnDef> {
        val cols = mutableListOf<ColumnDef>()
        db.query("PRAGMA table_info($table)").use { c ->
            while (c.moveToNext()) {
                cols += ColumnDef(
                    name = c.getString(c.getColumnIndexOrThrow("name")),
                    type = c.getString(c.getColumnIndexOrThrow("type")).uppercase(),
                    notNull = c.getInt(c.getColumnIndexOrThrow("notnull")) == 1,
                    pkIndex = c.getInt(c.getColumnIndexOrThrow("pk")),
                )
            }
        }
        return cols
    }

    private fun queryTableInfo(db: SQLiteDatabase, table: String): List<ColumnDef> {
        val cols = mutableListOf<ColumnDef>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) {
                cols += ColumnDef(
                    name = c.getString(c.getColumnIndexOrThrow("name")),
                    type = c.getString(c.getColumnIndexOrThrow("type")).uppercase(),
                    notNull = c.getInt(c.getColumnIndexOrThrow("notnull")) == 1,
                    pkIndex = c.getInt(c.getColumnIndexOrThrow("pk")),
                )
            }
        }
        return cols
    }

    private fun queryForeignKeys(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): Set<ForeignKeyDef> {
        val fks = mutableSetOf<ForeignKeyDef>()
        db.query("PRAGMA foreign_key_list($table)").use { c ->
            while (c.moveToNext()) {
                fks += ForeignKeyDef(
                    fromCol = c.getString(c.getColumnIndexOrThrow("from")),
                    targetTable = c.getString(c.getColumnIndexOrThrow("table")),
                    toCol = c.getString(c.getColumnIndexOrThrow("to")),
                    onDelete = c.getString(c.getColumnIndexOrThrow("on_delete")).uppercase(),
                )
            }
        }
        return fks
    }

    private fun queryForeignKeys(db: SQLiteDatabase, table: String): Set<ForeignKeyDef> {
        val fks = mutableSetOf<ForeignKeyDef>()
        db.rawQuery("PRAGMA foreign_key_list($table)", null).use { c ->
            while (c.moveToNext()) {
                fks += ForeignKeyDef(
                    fromCol = c.getString(c.getColumnIndexOrThrow("from")),
                    targetTable = c.getString(c.getColumnIndexOrThrow("table")),
                    toCol = c.getString(c.getColumnIndexOrThrow("to")),
                    onDelete = c.getString(c.getColumnIndexOrThrow("on_delete")).uppercase(),
                )
            }
        }
        return fks
    }

    private fun queryRawIndexNames(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): Set<String> {
        val names = mutableSetOf<String>()
        db.query("PRAGMA index_list($table)").use { c ->
            while (c.moveToNext()) {
                names += c.getString(c.getColumnIndexOrThrow("name"))
            }
        }
        return names
    }

    private fun queryIndexes(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): Set<IndexDef> {
        val result = mutableSetOf<IndexDef>()
        db.query("PRAGMA index_list($table)").use { c ->
            while (c.moveToNext()) {
                val idxName = c.getString(c.getColumnIndexOrThrow("name"))
                val unique = c.getInt(c.getColumnIndexOrThrow("unique")) == 1
                val partial = c.getInt(c.getColumnIndexOrThrow("partial")) == 1
                val cols = mutableListOf<String>()
                db.query("PRAGMA index_info($idxName)").use { ic ->
                    while (ic.moveToNext()) {
                        cols += ic.getString(ic.getColumnIndexOrThrow("name"))
                    }
                }
                result += IndexDef(isUnique = unique, isPartial = partial, columns = cols)
            }
        }
        return result
    }

    private fun queryIndexes(db: SQLiteDatabase, table: String): Set<IndexDef> {
        val result = mutableSetOf<IndexDef>()
        db.rawQuery("PRAGMA index_list($table)", null).use { c ->
            while (c.moveToNext()) {
                val idxName = c.getString(c.getColumnIndexOrThrow("name"))
                val unique = c.getInt(c.getColumnIndexOrThrow("unique")) == 1
                val partial = c.getInt(c.getColumnIndexOrThrow("partial")) == 1
                val cols = mutableListOf<String>()
                db.rawQuery("PRAGMA index_info($idxName)", null).use { ic ->
                    while (ic.moveToNext()) {
                        cols += ic.getString(ic.getColumnIndexOrThrow("name"))
                    }
                }
                result += IndexDef(isUnique = unique, isPartial = partial, columns = cols)
            }
        }
        return result
    }

    private fun locateSchemaSql(): File {
        val candidates = listOf(
            File("schema/schema.sql"),
            File("../schema/schema.sql"),
            File("../../schema/schema.sql"),
        )
        val found = candidates.firstOrNull { it.exists() }
        assertNotNull("Could not locate schema/schema.sql from ${File(".").absolutePath}", found)
        return found!!
    }

    private fun executeSqlScript(db: SQLiteDatabase, sql: String) {
        val statements = splitSqlStatements(sql)
        for (stmt in statements) {
            val trimmed = stmt.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("PRAGMA", ignoreCase = true)) {
                db.rawQuery(trimmed, null).use { /* consume PRAGMA */ }
            } else {
                db.execSQL(trimmed)
            }
        }
    }

    private fun splitSqlStatements(sql: String): List<String> {
        val statements = mutableListOf<String>()
        val current = StringBuilder()
        var inTriggerBody = false
        var inSingleQuote = false

        val lines = sql.lines()
        for (rawLine in lines) {
            val trimmedLine = rawLine.trim()
            if (trimmedLine.startsWith("--") || trimmedLine.isEmpty()) {
                continue
            }
            var i = 0
            while (i < rawLine.length) {
                val ch = rawLine[i]
                if (ch == '\'') {
                    inSingleQuote = !inSingleQuote
                }
                current.append(ch)
                if (!inSingleQuote && ch == ';') {
                    val textSoFar = current.toString().trim()
                    if (!inTriggerBody && textSoFar.contains("CREATE TRIGGER", ignoreCase = true)) {
                        inTriggerBody = true
                    }
                    if (inTriggerBody) {
                        val upper = textSoFar.uppercase()
                        if (upper.endsWith("END;")) {
                            statements += textSoFar
                            current.clear()
                            inTriggerBody = false
                        }
                    } else {
                        statements += textSoFar
                        current.clear()
                    }
                }
                i++
            }
            current.append('\n')
        }
        if (current.toString().isNotBlank()) {
            statements += current.toString().trim()
        }
        return statements
    }
}
