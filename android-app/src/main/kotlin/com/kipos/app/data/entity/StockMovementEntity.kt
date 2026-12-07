package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.StockMovementRecord

@Entity(
    tableName = "stock_movements",
    foreignKeys = [
        ForeignKey(
            entity = ItemEntity::class,
            parentColumns = ["item_id"],
            childColumns = ["item_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = SaleEntity::class,
            parentColumns = ["sale_id"],
            childColumns = ["reference_sale_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["user_id"],
            childColumns = ["cashier_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["item_id"], name = "idx_stock_movements_item_id"),
        Index(value = ["reference_sale_id"], name = "idx_stock_movements_reference_sale_id"),
        Index(value = ["kra_reported_at"], name = "idx_stock_movements_kra_reported"),
    ],
)
data class StockMovementEntity(
    @PrimaryKey
    @ColumnInfo(name = "movement_id")
    val movementId: String,
    @ColumnInfo(name = "item_id")
    val itemId: String,
    @ColumnInfo(name = "movement_type")
    val movementType: String,
    @ColumnInfo(name = "quantity_milli")
    val quantityMilli: Long,
    @ColumnInfo(name = "reference_sale_id")
    val referenceSaleId: String? = null,
    @ColumnInfo(name = "note")
    val note: String? = null,
    @ColumnInfo(name = "cashier_id")
    val cashierId: String,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
    @ColumnInfo(name = "kra_reported_at")
    val kraReportedAt: String? = null,
) {
    fun toDomain(): StockMovementRecord = StockMovementRecord(
        movementId = movementId,
        itemId = itemId,
        movementType = MovementType.valueOf(movementType),
        quantityMilli = quantityMilli,
        referenceSaleId = referenceSaleId,
        note = note,
        cashierId = cashierId,
        createdAt = createdAt,
        kraReportedAt = kraReportedAt,
    )

    companion object {
        fun fromDomain(record: StockMovementRecord): StockMovementEntity = StockMovementEntity(
            movementId = record.movementId,
            itemId = record.itemId,
            movementType = record.movementType.name,
            quantityMilli = record.quantityMilli,
            referenceSaleId = record.referenceSaleId,
            note = record.note,
            cashierId = record.cashierId,
            createdAt = record.createdAt,
            kraReportedAt = record.kraReportedAt,
        )
    }
}
