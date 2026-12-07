package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.kipos.shared.model.ItemRecord
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.TaxType

@Entity(
    tableName = "items",
    indices = [
        Index(value = ["sku"], unique = true, name = "idx_items_sku"),
        Index(value = ["is_quick_add", "quick_add_order"], name = "idx_items_quick_add"),
        Index(value = ["active", "name"], name = "idx_items_active_name"),
    ],
)
data class ItemEntity(
    @PrimaryKey
    @ColumnInfo(name = "item_id")
    val itemId: String,
    @ColumnInfo(name = "sku")
    val sku: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "kra_item_code")
    val kraItemCode: String? = null,
    @ColumnInfo(name = "item_type_code")
    val itemTypeCode: String,
    @ColumnInfo(name = "item_class_code")
    val itemClassCode: String,
    @ColumnInfo(name = "origin_country_code")
    val originCountryCode: String = "KE",
    @ColumnInfo(name = "packaging_unit_code")
    val packagingUnitCode: String = "NT",
    @ColumnInfo(name = "quantity_unit_code")
    val quantityUnitCode: String = "U",
    @ColumnInfo(name = "tax_type_code")
    val taxTypeCode: String,
    @ColumnInfo(name = "tax_rate_bps")
    val taxRateBps: Int,
    @ColumnInfo(name = "unit_price_cents")
    val unitPriceCents: Long,
    @ColumnInfo(name = "tax_inclusive")
    val taxInclusive: Boolean = true,
    @ColumnInfo(name = "is_quick_add")
    val isQuickAdd: Boolean = false,
    @ColumnInfo(name = "quick_add_order")
    val quickAddOrder: Int = 0,
    @ColumnInfo(name = "active")
    val active: Boolean = true,
    @ColumnInfo(name = "kra_registered")
    val kraRegistered: Boolean = false,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
    @ColumnInfo(name = "updated_at")
    val updatedAt: String,
) {
    fun toDomain(): ItemRecord = ItemRecord(
        itemId = itemId,
        sku = sku,
        name = name,
        kraItemCode = kraItemCode,
        itemTypeCode = ItemType.fromCode(itemTypeCode),
        itemClassCode = itemClassCode,
        originCountryCode = originCountryCode,
        packagingUnitCode = packagingUnitCode,
        quantityUnitCode = quantityUnitCode,
        taxTypeCode = TaxType.fromCode(taxTypeCode),
        taxRateBps = taxRateBps,
        unitPriceCents = unitPriceCents,
        taxInclusive = taxInclusive,
        isQuickAdd = isQuickAdd,
        quickAddOrder = quickAddOrder,
        active = active,
        kraRegistered = kraRegistered,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    companion object {
        fun fromDomain(record: ItemRecord): ItemEntity = ItemEntity(
            itemId = record.itemId,
            sku = record.sku,
            name = record.name,
            kraItemCode = record.kraItemCode,
            itemTypeCode = record.itemTypeCode.code,
            itemClassCode = record.itemClassCode,
            originCountryCode = record.originCountryCode,
            packagingUnitCode = record.packagingUnitCode,
            quantityUnitCode = record.quantityUnitCode,
            taxTypeCode = record.taxTypeCode.code,
            taxRateBps = record.taxRateBps,
            unitPriceCents = record.unitPriceCents,
            taxInclusive = record.taxInclusive,
            isQuickAdd = record.isQuickAdd,
            quickAddOrder = record.quickAddOrder,
            active = record.active,
            kraRegistered = record.kraRegistered,
            createdAt = record.createdAt,
            updatedAt = record.updatedAt,
        )
    }
}
