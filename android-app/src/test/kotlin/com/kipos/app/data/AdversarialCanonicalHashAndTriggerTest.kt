package com.kipos.app.data

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import com.kipos.app.security.InMemoryHmacSigner
import com.kipos.shared.hash.CanonicalPaymentInput
import com.kipos.shared.hash.CanonicalSaleInput
import com.kipos.shared.hash.CanonicalSaleItemInput
import com.kipos.shared.hash.CanonicalSaleSerializer
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleType
import com.kipos.shared.model.TaxType
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
class AdversarialCanonicalHashAndTriggerTest {

    private lateinit var roomDb: KiposDatabase
    private lateinit var refDb: SQLiteDatabase
    private val signer = InMemoryHmacSigner()

    @Before
    fun setUp() {
        roomDb = KiposDatabaseFactory.createInMemoryTestDatabase(
            context = ApplicationProvider.getApplicationContext(),
            allowMainThreadQueries = true,
        )
        roomDb.openHelper.writableDatabase

        refDb = SQLiteDatabase.create(null)
        refDb.setForeignKeyConstraintsEnabled(true)
        executeSqlScript(refDb, locateSchemaSql().readText())
    }

    @After
    fun tearDown() {
        roomDb.close()
        refDb.close()
    }

    @Test
    fun `canonical serializer resists delimiter injection, newlines, and multibyte UTF-8 Kenyan Shilling strings`() {
        val baseItem = CanonicalSaleItemInput(
            saleItemId = "si-1",
            lineNumber = 1,
            itemId = "item-1",
            itemNameSnapshot = "Chai ya Tangawizi 250ml — KSh 50",
            kraItemCodeSnapshot = "KE2NT0001",
            quantityUnitCodeSnapshot = "U",
            quantityMilli = 1_000L,
            unitPriceCents = 5_000L,
            taxTypeCode = TaxType.B_VAT_16,
            taxRateBps = 1600,
            netAmountCents = 4_310L,
            taxAmountCents = 690L,
            grossAmountCents = 5_000L,
        )

        fun buildInput(
            customerPin: String? = null,
            customerName: String? = null,
            itemName: String = baseItem.itemNameSnapshot,
            kraItemCode: String? = baseItem.kraItemCodeSnapshot,
        ): CanonicalSaleInput = CanonicalSaleInput(
            saleId = "sale-adv-1",
            deviceId = "dev-1",
            cashierId = "cashier-1",
            receiptSequence = 1L,
            saleTypeCode = SaleType.NORMAL,
            receiptTypeCode = ReceiptType.SALE,
            originalSaleId = null,
            customerPin = customerPin,
            customerName = customerName,
            subtotalNetCents = 4_310L,
            totalTaxCents = 690L,
            totalGrossCents = 5_000L,
            deviceTimestamp = "2026-12-04T12:00:00.000Z",
            prevHash = HmacChainVerifier.GENESIS_HASH,
            items = listOf(
                baseItem.copy(
                    itemNameSnapshot = itemName,
                    kraItemCodeSnapshot = kraItemCode,
                ),
            ),
            payments = listOf(
                CanonicalPaymentInput("pay-1", PaymentMethod.CASH, 5_000L),
            ),
        )

        val adversarialInputs = listOf(
            buildInput(customerName = null, itemName = "Sugar"),
            buildInput(customerName = "", itemName = "Sugar"),
            buildInput(customerName = "-1:", itemName = "Sugar"),
            buildInput(customerName = "0:", itemName = "Sugar"),
            buildInput(customerName = "5:Sugar\n0:", itemName = "Sugar"),
            buildInput(customerName = "Amina\r\n3:-1:\n", itemName = "Maziwa 🇰🇪 — Shilingi 100"),
            buildInput(customerPin = "A001", customerName = "B", itemName = "C"),
            buildInput(customerPin = "A00", customerName = "1B", itemName = "C"),
            buildInput(customerPin = null, customerName = "-1:", itemName = "KSh 180 — Sukari ya Muwa (Kiswahili)"),
            buildInput(customerName = "KSh 180 — Sukari", itemName = "ya Muwa (Kiswahili)", kraItemCode = null),
            buildInput(customerName = "KSh 180 — Sukari", itemName = "ya Muwa (Kiswahili)", kraItemCode = ""),
        )

        val serializedHexes = adversarialInputs.map { input ->
            CanonicalSaleSerializer.serialize(input).joinToString("") { "%02x".format(it) }
        }
        val hmacHashes = adversarialInputs.map { input ->
            HmacChainVerifier.computeEntryHash(input, signer)
        }

        assertEqualsUnique(serializedHexes, "Canonical serialized byte streams must never collide")
        assertEqualsUnique(hmacHashes, "HMAC entry hashes must never collide")

        // Verify exact UTF-8 byte length prefix for multibyte Swahili/emoji text
        val swahiliName = "Chai ya Maziwa 🇰🇪 — KSh"
        val utf8Bytes = swahiliName.toByteArray(Charsets.UTF_8)
        assertTrue(utf8Bytes.size > swahiliName.length)
        val rawBytes = CanonicalSaleSerializer.serialize(buildInput(customerName = swahiliName))
        val rawAsIso8859 = String(rawBytes, Charsets.ISO_8859_1)
        assertTrue(rawAsIso8859.contains("${utf8Bytes.size}:"))
        assertFalse(rawAsIso8859.contains("${swahiliName.length}:Chai ya Maziwa"))
    }

    @Test
    fun `adversarial update and delete probes fail on both KiposDatabase and schema sql`() {
        runAdversarialDbProbes(roomDb.openHelper.writableDatabase, verifySqlChecks = false)
        runAdversarialDbProbes(
            object : androidx.sqlite.db.SupportSQLiteDatabase by roomDb.openHelper.writableDatabase {
                override fun execSQL(sql: String) {
                    refDb.execSQL(sql)
                }
            },
            verifySqlChecks = true,
        )
    }

    private fun runAdversarialDbProbes(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        verifySqlChecks: Boolean,
    ) {
        db.execSQL(
            """
            INSERT INTO users (user_id, merchant_id, branch_id, full_name, pin_hash, pin_salt, role, active, created_at)
            VALUES ('u1', 'm1', 'b1', 'Cashier', 'h', 's', 'CASHIER', 1, '2026-12-04T10:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO devices (device_id, merchant_id, branch_id, device_serial, cmc_registered, last_receipt_sequence, last_chain_hash, clock_tamper_flagged, play_integrity_status, created_at)
            VALUES ('d1', 'm1', 'b1', 'SER-1', 0, 1, '${HmacChainVerifier.GENESIS_HASH}', 0, 'UNKNOWN', '2026-12-04T10:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO items (item_id, sku, name, kra_item_code, item_type_code, item_class_code, origin_country_code, packaging_unit_code, quantity_unit_code, tax_type_code, tax_rate_bps, unit_price_cents, tax_inclusive, is_quick_add, quick_add_order, active, kra_registered, created_at, updated_at)
            VALUES ('i1', 'SKU-1', 'Sugar', NULL, '2', '50161509', 'KE', 'NT', 'KG', 'B', 1600, 18000, 1, 0, 0, 1, 0, '2026-12-04T10:00:00Z', '2026-12-04T10:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO sales (sale_id, device_id, cashier_id, receipt_sequence, sale_type_code, receipt_type_code, original_sale_id, customer_pin, customer_name, subtotal_net_cents, total_tax_cents, total_gross_cents, device_timestamp, created_at, prev_hash, entry_hash)
            VALUES ('s1', 'd1', 'u1', 1, 'N', 'S', NULL, NULL, 'Wanjiku', 15517, 2483, 18000, '2026-12-04T10:00:00Z', '2026-12-04T10:00:00Z', '${HmacChainVerifier.GENESIS_HASH}', 'eh1')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO sale_items (sale_item_id, sale_id, line_number, item_id, item_name_snapshot, kra_item_code_snapshot, quantity_unit_code_snapshot, quantity_milli, unit_price_cents, tax_type_code, tax_rate_bps, net_amount_cents, tax_amount_cents, gross_amount_cents)
            VALUES ('si1', 's1', 1, 'i1', 'Sugar', NULL, 'KG', 1000, 18000, 'B', 1600, 15517, 2483, 18000)
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO sale_fiscal_results (sale_id, etims_rcpt_no, etims_invc_no, etims_cu_serial, etims_intrl_data, etims_receipt_sign, etims_qr_code_url, fiscal_mode, received_at)
            VALUES ('s1', 1, 1, 'CU-1', 'INT-1', 'SIGN-1', 'https://etims.example/qr/1', 'SIMULATOR', '2026-12-04T10:01:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO payments (payment_id, sale_id, method, amount_cents, mpesa_reference, verification_status, created_at)
            VALUES ('p_mpesa', 's1', 'MPESA', 18000, 'MPESA_ORIG', 'UNVERIFIED_OFFLINE', '2026-12-04T10:00:00Z')
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO stock_movements (movement_id, item_id, movement_type, quantity_milli, reference_sale_id, note, cashier_id, created_at, kra_reported_at)
            VALUES ('sm1', 'i1', 'SALE', -1000, 's1', 'sale', 'u1', '2026-12-04T10:00:00Z', NULL)
            """.trimIndent(),
        )

        // Transition M-Pesa payment from UNVERIFIED_OFFLINE -> VERIFIED (permitted once)
        db.execSQL("UPDATE payments SET verification_status = 'VERIFIED', mpesa_reference = 'MPESA_VERIFIED' WHERE payment_id = 'p_mpesa'")

        // Probe 1: payments_immutable_core rejects overwriting mpesa_reference (or status/amount) after VERIFIED
        assertAborted { db.execSQL("UPDATE payments SET mpesa_reference = 'HIJACK_999' WHERE payment_id = 'p_mpesa'") }
        assertAborted { db.execSQL("UPDATE payments SET verification_status = 'UNVERIFIED_OFFLINE' WHERE payment_id = 'p_mpesa'") }
        assertAborted { db.execSQL("UPDATE payments SET amount_cents = 1 WHERE payment_id = 'p_mpesa'") }
        assertAborted { db.execSQL("DELETE FROM payments WHERE payment_id = 'p_mpesa'") }

        // Probe 2: stock_movements_immutable_core permits setting kra_reported_at once, rejects overwrite/clear/core edits
        assertAborted { db.execSQL("UPDATE stock_movements SET note = 'tamper', kra_reported_at = '2026-12-04T10:02:00Z' WHERE movement_id = 'sm1'") }
        db.execSQL("UPDATE stock_movements SET kra_reported_at = '2026-12-04T10:02:00Z' WHERE movement_id = 'sm1'")
        assertAborted { db.execSQL("UPDATE stock_movements SET kra_reported_at = '2026-12-04T10:05:00Z' WHERE movement_id = 'sm1'") }
        assertAborted { db.execSQL("UPDATE stock_movements SET kra_reported_at = NULL WHERE movement_id = 'sm1'") }
        assertAborted { db.execSQL("DELETE FROM stock_movements WHERE movement_id = 'sm1'") }

        // Probe 3: sales_no_delete / sales_no_update / sale_fiscal_results_no_update / sale_fiscal_results_no_delete
        assertAborted { db.execSQL("DELETE FROM sales WHERE sale_id = 's1'") }
        assertAborted { db.execSQL("UPDATE sales SET customer_name = 'Evil' WHERE sale_id = 's1'") }
        assertAborted { db.execSQL("UPDATE sale_fiscal_results SET etims_receipt_sign = 'FORGED' WHERE sale_id = 's1'") }
        assertAborted { db.execSQL("DELETE FROM sale_fiscal_results WHERE sale_id = 's1'") }
        assertAborted { db.execSQL("UPDATE sale_items SET net_amount_cents = 0 WHERE sale_item_id = 'si1'") }
        assertAborted { db.execSQL("DELETE FROM sale_items WHERE sale_item_id = 'si1'") }

        if (verifySqlChecks) {
            // Probe 4: schema.sql CHECK constraints on wrong-sign stock movements, refund missing original_sale_id, and item_class_code
            assertAborted {
                db.execSQL(
                    """
                    INSERT INTO stock_movements (movement_id, item_id, movement_type, quantity_milli, reference_sale_id, cashier_id, created_at)
                    VALUES ('sm_bad_sign', 'i1', 'SALE', 500, 's1', 'u1', '2026-12-04T10:00:00Z')
                    """.trimIndent(),
                )
            }
            assertAborted {
                db.execSQL(
                    """
                    INSERT INTO stock_movements (movement_id, item_id, movement_type, quantity_milli, reference_sale_id, cashier_id, created_at)
                    VALUES ('sm_bad_ret', 'i1', 'RETURN_IN', -500, 's1', 'u1', '2026-12-04T10:00:00Z')
                    """.trimIndent(),
                )
            }
            assertAborted {
                db.execSQL(
                    """
                    INSERT INTO sales (sale_id, device_id, cashier_id, receipt_sequence, sale_type_code, receipt_type_code, original_sale_id, subtotal_net_cents, total_tax_cents, total_gross_cents, device_timestamp, created_at, prev_hash, entry_hash)
                    VALUES ('s_bad_refund', 'd1', 'u1', 2, 'N', 'R', NULL, 0, 0, 0, '2026-12-04T10:00:00Z', '2026-12-04T10:00:00Z', 'eh1', 'eh2')
                    """.trimIndent(),
                )
            }
            assertAborted {
                db.execSQL(
                    """
                    INSERT INTO items (item_id, sku, name, item_type_code, item_class_code, tax_type_code, tax_rate_bps, unit_price_cents)
                    VALUES ('i_bad', 'SKU-BAD', 'Bad Class', '2', '1234567', 'B', 1600, 100)
                    """.trimIndent(),
                )
            }
        }
    }

    private fun assertEqualsUnique(values: List<String>, message: String) {
        val seen = mutableSetOf<String>()
        for (idx in values.indices) {
            val v = values[idx]
            if (!seen.add(v)) {
                fail("$message (collision at index $idx: $v)")
            }
        }
        assertNotEquals(0, seen.size)
    }

    private fun assertAborted(block: () -> Unit) {
        try {
            block()
            fail("Expected SQLiteConstraintException or SQLiteException abort")
        } catch (_: SQLiteConstraintException) {
            // Expected
        } catch (_: SQLiteException) {
            // Expected
        }
    }

    private fun locateSchemaSql(): File {
        val candidates = listOf(
            File("schema/schema.sql"),
            File("../schema/schema.sql"),
            File("../../schema/schema.sql"),
        )
        val found = candidates.firstOrNull { it.exists() }
        assertNotNull("Could not locate schema/schema.sql", found)
        return found!!
    }

    private fun executeSqlScript(db: SQLiteDatabase, sql: String) {
        val statements = mutableListOf<String>()
        val current = StringBuilder()
        var inTriggerBody = false
        var inSingleQuote = false

        for (rawLine in sql.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("--") || trimmed.isEmpty()) continue
            for (ch in rawLine) {
                if (ch == '\'') inSingleQuote = !inSingleQuote
                current.append(ch)
                if (!inSingleQuote && ch == ';') {
                    val textSoFar = current.toString().trim()
                    if (!inTriggerBody && textSoFar.contains("CREATE TRIGGER", ignoreCase = true)) {
                        inTriggerBody = true
                    }
                    if (inTriggerBody) {
                        if (textSoFar.uppercase().endsWith("END;")) {
                            statements += textSoFar
                            current.clear()
                            inTriggerBody = false
                        }
                    } else {
                        statements += textSoFar
                        current.clear()
                    }
                }
            }
            current.append('\n')
        }
        if (current.toString().isNotBlank()) statements += current.toString().trim()

        for (stmt in statements) {
            val t = stmt.trim()
            if (t.isEmpty()) continue
            if (t.startsWith("PRAGMA", ignoreCase = true)) {
                db.rawQuery(t, null).use { }
            } else {
                db.execSQL(t)
            }
        }
    }
}
