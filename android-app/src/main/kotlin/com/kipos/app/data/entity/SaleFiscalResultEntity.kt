package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.model.FiscalResultRecord

@Entity(
    tableName = "sale_fiscal_results",
    foreignKeys = [
        ForeignKey(
            entity = SaleEntity::class,
            parentColumns = ["sale_id"],
            childColumns = ["sale_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
)
data class SaleFiscalResultEntity(
    @PrimaryKey
    @ColumnInfo(name = "sale_id")
    val saleId: String,
    @ColumnInfo(name = "etims_rcpt_no")
    val etimsRcptNo: Long? = null,
    @ColumnInfo(name = "etims_invc_no")
    val etimsInvcNo: Long? = null,
    @ColumnInfo(name = "etims_cu_serial")
    val etimsCuSerial: String? = null,
    @ColumnInfo(name = "etims_intrl_data")
    val etimsIntrlData: String? = null,
    @ColumnInfo(name = "etims_receipt_sign")
    val etimsReceiptSign: String? = null,
    @ColumnInfo(name = "etims_qr_code_url")
    val etimsQrCodeUrl: String? = null,
    @ColumnInfo(name = "fiscal_mode")
    val fiscalMode: String,
    @ColumnInfo(name = "received_at")
    val receivedAt: String,
) {
    fun toDomain(): FiscalResultRecord = FiscalResultRecord(
        saleId = saleId,
        etimsRcptNo = etimsRcptNo,
        etimsInvcNo = etimsInvcNo,
        etimsCuSerial = etimsCuSerial,
        etimsIntrlData = etimsIntrlData,
        etimsReceiptSign = etimsReceiptSign,
        etimsQrCodeUrl = etimsQrCodeUrl,
        fiscalMode = FiscalMode.valueOf(fiscalMode),
        receivedAt = receivedAt,
    )

    companion object {
        fun fromDomain(record: FiscalResultRecord): SaleFiscalResultEntity = SaleFiscalResultEntity(
            saleId = record.saleId,
            etimsRcptNo = record.etimsRcptNo,
            etimsInvcNo = record.etimsInvcNo,
            etimsCuSerial = record.etimsCuSerial,
            etimsIntrlData = record.etimsIntrlData,
            etimsReceiptSign = record.etimsReceiptSign,
            etimsQrCodeUrl = record.etimsQrCodeUrl,
            fiscalMode = record.fiscalMode.name,
            receivedAt = record.receivedAt,
        )
    }
}
