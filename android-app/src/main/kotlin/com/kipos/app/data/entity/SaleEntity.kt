package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.kipos.shared.model.ReceiptType
import com.kipos.shared.model.SaleRecord
import com.kipos.shared.model.SaleType

@Entity(
    tableName = "sales",
    foreignKeys = [
        ForeignKey(
            entity = DeviceEntity::class,
            parentColumns = ["device_id"],
            childColumns = ["device_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = UserEntity::class,
            parentColumns = ["user_id"],
            childColumns = ["cashier_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
        ForeignKey(
            entity = SaleEntity::class,
            parentColumns = ["sale_id"],
            childColumns = ["original_sale_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["device_id", "receipt_sequence"], unique = true, name = "idx_sales_device_sequence"),
        Index(value = ["cashier_id"], name = "idx_sales_cashier_id"),
        Index(value = ["original_sale_id"], name = "idx_sales_original_sale_id"),
        Index(value = ["device_timestamp"], name = "idx_sales_device_timestamp"),
    ],
)
data class SaleEntity(
    @PrimaryKey
    @ColumnInfo(name = "sale_id")
    val saleId: String,
    @ColumnInfo(name = "device_id")
    val deviceId: String,
    @ColumnInfo(name = "cashier_id")
    val cashierId: String,
    @ColumnInfo(name = "receipt_sequence")
    val receiptSequence: Long,
    @ColumnInfo(name = "sale_type_code")
    val saleTypeCode: String,
    @ColumnInfo(name = "receipt_type_code")
    val receiptTypeCode: String,
    @ColumnInfo(name = "original_sale_id")
    val originalSaleId: String? = null,
    @ColumnInfo(name = "customer_pin")
    val customerPin: String? = null,
    @ColumnInfo(name = "customer_name")
    val customerName: String? = null,
    @ColumnInfo(name = "subtotal_net_cents")
    val subtotalNetCents: Long,
    @ColumnInfo(name = "total_tax_cents")
    val totalTaxCents: Long,
    @ColumnInfo(name = "total_gross_cents")
    val totalGrossCents: Long,
    @ColumnInfo(name = "cash_tendered_cents")
    val cashTenderedCents: Long? = null,
    @ColumnInfo(name = "change_cents")
    val changeCents: Long? = null,
    @ColumnInfo(name = "device_timestamp")
    val deviceTimestamp: String,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
    @ColumnInfo(name = "prev_hash")
    val prevHash: String,
    @ColumnInfo(name = "entry_hash")
    val entryHash: String,
) {
    fun toDomain(): SaleRecord = SaleRecord(
        saleId = saleId,
        deviceId = deviceId,
        cashierId = cashierId,
        receiptSequence = receiptSequence,
        saleTypeCode = SaleType.fromCode(saleTypeCode),
        receiptTypeCode = ReceiptType.fromCode(receiptTypeCode),
        originalSaleId = originalSaleId,
        customerPin = customerPin,
        customerName = customerName,
        subtotalNetCents = subtotalNetCents,
        totalTaxCents = totalTaxCents,
        totalGrossCents = totalGrossCents,
        cashTenderedCents = cashTenderedCents,
        changeCents = changeCents,
        deviceTimestamp = deviceTimestamp,
        createdAt = createdAt,
        prevHash = prevHash,
        entryHash = entryHash,
    )

    companion object {
        fun fromDomain(record: SaleRecord): SaleEntity = SaleEntity(
            saleId = record.saleId,
            deviceId = record.deviceId,
            cashierId = record.cashierId,
            receiptSequence = record.receiptSequence,
            saleTypeCode = record.saleTypeCode.code,
            receiptTypeCode = record.receiptTypeCode.code,
            originalSaleId = record.originalSaleId,
            customerPin = record.customerPin,
            customerName = record.customerName,
            subtotalNetCents = record.subtotalNetCents,
            totalTaxCents = record.totalTaxCents,
            totalGrossCents = record.totalGrossCents,
            cashTenderedCents = record.cashTenderedCents,
            changeCents = record.changeCents,
            deviceTimestamp = record.deviceTimestamp,
            createdAt = record.createdAt,
            prevHash = record.prevHash,
            entryHash = record.entryHash,
        )
    }
}
