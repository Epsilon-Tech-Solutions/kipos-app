package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "item_barcodes",
    foreignKeys = [
        ForeignKey(
            entity = ItemEntity::class,
            parentColumns = ["item_id"],
            childColumns = ["item_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["barcode"], unique = true, name = "idx_item_barcodes_barcode"),
        Index(value = ["item_id"], name = "idx_item_barcodes_item_id"),
    ],
)
data class ItemBarcodeEntity(
    @PrimaryKey
    @ColumnInfo(name = "barcode_id")
    val barcodeId: String,
    @ColumnInfo(name = "item_id")
    val itemId: String,
    @ColumnInfo(name = "barcode")
    val barcode: String,
    @ColumnInfo(name = "barcode_format")
    val barcodeFormat: String,
    @ColumnInfo(name = "is_primary")
    val isPrimary: Boolean = false,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
)
