package com.kipos.app.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.kipos.app.data.dao.DeviceDao
import com.kipos.app.data.dao.ItemBarcodeDao
import com.kipos.app.data.dao.ItemDao
import com.kipos.app.data.dao.KraCodeListDao
import com.kipos.app.data.dao.MerchantConfigDao
import com.kipos.app.data.dao.PaymentDao
import com.kipos.app.data.dao.SaleDao
import com.kipos.app.data.dao.StockMovementDao
import com.kipos.app.data.dao.TelemetryDao
import com.kipos.app.data.dao.UserDao
import com.kipos.app.data.entity.DeviceEntity
import com.kipos.app.data.entity.EtimsSyncQueueEntity
import com.kipos.app.data.entity.ItemBarcodeEntity
import com.kipos.app.data.entity.ItemEntity
import com.kipos.app.data.entity.KraCodeListEntity
import com.kipos.app.data.entity.MerchantConfigEntity
import com.kipos.app.data.entity.PaymentEntity
import com.kipos.app.data.entity.SaleEntity
import com.kipos.app.data.entity.SaleFiscalResultEntity
import com.kipos.app.data.entity.SaleItemEntity
import com.kipos.app.data.entity.SalesWithSyncStatusView
import com.kipos.app.data.entity.StockMovementEntity
import com.kipos.app.data.entity.SyncTelemetryEntity
import com.kipos.app.data.entity.UserEntity
import com.kipos.shared.kra.KraDefaultCodeLists
import com.kipos.shared.time.KraDateFormatter
import java.time.Instant

@Database(
    entities = [
        UserEntity::class,
        DeviceEntity::class,
        KraCodeListEntity::class,
        ItemEntity::class,
        ItemBarcodeEntity::class,
        SaleEntity::class,
        SaleItemEntity::class,
        PaymentEntity::class,
        SaleFiscalResultEntity::class,
        StockMovementEntity::class,
        EtimsSyncQueueEntity::class,
        SyncTelemetryEntity::class,
        MerchantConfigEntity::class,
    ],
    views = [
        SalesWithSyncStatusView::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class KiposDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun deviceDao(): DeviceDao
    abstract fun kraCodeListDao(): KraCodeListDao
    abstract fun itemDao(): ItemDao
    abstract fun itemBarcodeDao(): ItemBarcodeDao
    abstract fun saleDao(): SaleDao
    abstract fun paymentDao(): PaymentDao
    abstract fun stockMovementDao(): StockMovementDao
    abstract fun telemetryDao(): TelemetryDao
    abstract fun merchantConfigDao(): MerchantConfigDao

    class KiposDatabaseCallback : Callback() {
        override fun onCreate(db: SupportSQLiteDatabase) {
            super.onCreate(db)
            db.execSQL("PRAGMA foreign_keys = ON;")
            installPartialIndexesAndTriggers(db)
            seedDefaultKraCodeLists(db)
        }

        override fun onOpen(db: SupportSQLiteDatabase) {
            super.onOpen(db)
            db.execSQL("PRAGMA foreign_keys = ON;")
            installPartialIndexesAndTriggers(db)
        }

        companion object {
            fun installPartialIndexesAndTriggers(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS payments_mpesa_ref_unique
                    ON payments(mpesa_reference) WHERE mpesa_reference IS NOT NULL;
                    """.trimIndent(),
                )

                // Sales immutability
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS sales_no_update
                    BEFORE UPDATE ON sales
                    BEGIN
                        SELECT RAISE(ABORT, 'fiscal record is immutable');
                    END;
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS sales_no_delete
                    BEFORE DELETE ON sales
                    BEGIN
                        SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
                    END;
                    """.trimIndent(),
                )

                // Sale items immutability
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS sale_items_no_update
                    BEFORE UPDATE ON sale_items
                    BEGIN
                        SELECT RAISE(ABORT, 'fiscal record is immutable');
                    END;
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS sale_items_no_delete
                    BEFORE DELETE ON sale_items
                    BEGIN
                        SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
                    END;
                    """.trimIndent(),
                )

                // Payments core immutability (allows M-Pesa reconciliation while PENDING_STK/UNVERIFIED_OFFLINE)
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS payments_immutable_core
                    BEFORE UPDATE ON payments
                    FOR EACH ROW
                    WHEN (
                        NEW.payment_id IS NOT OLD.payment_id
                        OR NEW.sale_id IS NOT OLD.sale_id
                        OR NEW.method IS NOT OLD.method
                        OR NEW.amount_cents IS NOT OLD.amount_cents
                        OR NEW.created_at IS NOT OLD.created_at
                        OR OLD.verification_status NOT IN ('PENDING_STK', 'UNVERIFIED_OFFLINE')
                    )
                    BEGIN
                        SELECT RAISE(ABORT, 'payment core fields are immutable; only pending/unverified M-Pesa reconciliation fields may update');
                    END;
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS payments_no_delete
                    BEFORE DELETE ON payments
                    BEGIN
                        SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
                    END;
                    """.trimIndent(),
                )

                // Sale fiscal results immutability
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS sale_fiscal_results_no_update
                    BEFORE UPDATE ON sale_fiscal_results
                    BEGIN
                        SELECT RAISE(ABORT, 'fiscal record is immutable');
                    END;
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS sale_fiscal_results_no_delete
                    BEFORE DELETE ON sale_fiscal_results
                    BEGIN
                        SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
                    END;
                    """.trimIndent(),
                )

                // Stock movements core immutability (only kra_reported_at may be set once)
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS stock_movements_immutable_core
                    BEFORE UPDATE ON stock_movements
                    FOR EACH ROW
                    WHEN (
                        NEW.movement_id IS NOT OLD.movement_id
                        OR NEW.item_id IS NOT OLD.item_id
                        OR NEW.movement_type IS NOT OLD.movement_type
                        OR NEW.quantity_milli IS NOT OLD.quantity_milli
                        OR NEW.reference_sale_id IS NOT OLD.reference_sale_id
                        OR NEW.note IS NOT OLD.note
                        OR NEW.cashier_id IS NOT OLD.cashier_id
                        OR NEW.created_at IS NOT OLD.created_at
                        OR NOT (OLD.kra_reported_at IS NULL AND NEW.kra_reported_at IS NOT NULL)
                    )
                    BEGIN
                        SELECT RAISE(ABORT, 'stock movement core fields are immutable; only kra_reported_at may be set once');
                    END;
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS stock_movements_no_delete
                    BEFORE DELETE ON stock_movements
                    BEGIN
                        SELECT RAISE(ABORT, 'stock movement record cannot be deleted');
                    END;
                    """.trimIndent(),
                )
            }

            fun seedDefaultKraCodeLists(db: SupportSQLiteDatabase) {
                val nowIso = KraDateFormatter.formatUtcIso(Instant.now())
                val stmt = db.compileStatement(
                    """
                    INSERT OR IGNORE INTO kra_code_lists
                    (code_group, code, name, description, sort_order, synced_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                )
                try {
                    for (item in KraDefaultCodeLists.ALL_DEFAULTS) {
                        stmt.clearBindings()
                        stmt.bindString(1, item.codeGroup)
                        stmt.bindString(2, item.code)
                        stmt.bindString(3, item.name)
                        val desc = item.description
                        if (desc != null) {
                            stmt.bindString(4, desc)
                        } else {
                            stmt.bindNull(4)
                        }
                        stmt.bindLong(5, item.sortOrder.toLong())
                        stmt.bindString(6, nowIso)
                        stmt.executeInsert()
                    }
                } finally {
                    stmt.close()
                }
            }
        }
    }
}
