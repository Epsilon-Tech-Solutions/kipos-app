package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.kipos.shared.model.SaleItemRecord
import com.kipos.shared.model.TaxType

@Entity(
    tableName = "sale_items",
    foreignKeys = [
        ForeignKey(
            entity = SaleEntity::class,
            parentColumns = ["sale_id"],
            childColumns = ["sale_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = ItemEntity::class,
            parentColumns = ["item_id"],
            childColumns = ["item_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["sale_id", "line_number"], unique = true, name = "idx_sale_items_sale_line"),
        Index(value = ["sale_id"], name = "idx_sale_items_sale_id"),
        Index(value = ["item_id"], name = "idx_sale_items_item_id"),
    ],
)
data class SaleItemEntity(
    @PrimaryKey
    @ColumnInfo(name = "sale_item_id")
    val saleItemId: String,
    @ColumnInfo(name = "sale_id")
    val saleId: String,
    @ColumnInfo(name = "line_number")
    val lineNumber: Int,
    @ColumnInfo(name = "item_id")
    val itemId: String,
    @ColumnInfo(name = "item_name_snapshot")
    val itemNameSnapshot: String,
    @ColumnInfo(name = "kra_item_code_snapshot")
    val kraItemCodeSnapshot: String? = null,
    @ColumnInfo(name = "quantity_unit_code_snapshot")
    val quantityUnitCodeSnapshot: String,
    @ColumnInfo(name = "quantity_milli")
    val quantityMilli: Long,
    @ColumnInfo(name = "unit_price_cents")
    val unitPriceCents: Long,
    @ColumnInfo(name = "tax_type_code")
    val taxTypeCode: String,
    @ColumnInfo(name = "tax_rate_bps")
    val taxRateBps: Int,
    @ColumnInfo(name = "net_amount_cents")
    val netAmountCents: Long,
    @ColumnInfo(name = "tax_amount_cents")
    val taxAmountCents: Long,
    @ColumnInfo(name = "gross_amount_cents")
    val grossAmountCents: Long,
) {
    fun toDomain(): SaleItemRecord = SaleItemRecord(
        saleItemId = saleItemId,
        saleId = saleId,
        lineNumber = lineNumber,
        itemId = itemId,
        itemNameSnapshot = itemNameSnapshot,
        kraItemCodeSnapshot = kraItemCodeSnapshot,
        quantityUnitCodeSnapshot = quantityUnitCodeSnapshot,
        quantityMilli = quantityMilli,
        unitPriceCents = unitPriceCents,
        taxTypeCode = TaxType.fromCode(taxTypeCode),
        taxRateBps = taxRateBps,
        netAmountCents = netAmountCents,
        taxAmountCents = taxAmountCents,
        grossAmountCents = grossAmountCents,
    )

    companion object {
        fun fromDomain(record: SaleItemRecord): SaleItemEntity = SaleItemEntity(
            saleItemId = record.saleItemId,
            saleId = record.saleId,
            lineNumber = record.lineNumber,
            itemId = record.itemId,
            itemNameSnapshot = record.itemNameSnapshot,
            kraItemCodeSnapshot = record.kraItemCodeSnapshot,
            quantityUnitCodeSnapshot = record.quantityUnitCodeSnapshot,
            quantityMilli = record.quantityMilli,
            unitPriceCents = record.unitPriceCents,
            taxTypeCode = record.taxTypeCode.code,
            taxRateBps = record.taxRateBps,
            netAmountCents = record.netAmountCents,
            taxAmountCents = record.taxAmountCents,
            grossAmountCents = record.grossAmountCents,
        )
    }
}
