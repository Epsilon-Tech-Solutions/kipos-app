package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.kipos.shared.model.PaymentMethod
import com.kipos.shared.model.PaymentRecord
import com.kipos.shared.model.PaymentVerificationStatus

@Entity(
    tableName = "payments",
    foreignKeys = [
        ForeignKey(
            entity = SaleEntity::class,
            parentColumns = ["sale_id"],
            childColumns = ["sale_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["sale_id"], name = "idx_payments_sale_id"),
    ],
)
data class PaymentEntity(
    @PrimaryKey
    @ColumnInfo(name = "payment_id")
    val paymentId: String,
    @ColumnInfo(name = "sale_id")
    val saleId: String,
    @ColumnInfo(name = "method")
    val method: String,
    @ColumnInfo(name = "amount_cents")
    val amountCents: Long,
    @ColumnInfo(name = "mpesa_reference")
    val mpesaReference: String? = null,
    @ColumnInfo(name = "mpesa_phone")
    val mpesaPhone: String? = null,
    @ColumnInfo(name = "verification_status")
    val verificationStatus: String = PaymentVerificationStatus.NOT_APPLICABLE.name,
    @ColumnInfo(name = "checkout_request_id")
    val checkoutRequestId: String? = null,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
) {
    fun toDomain(): PaymentRecord = PaymentRecord(
        paymentId = paymentId,
        saleId = saleId,
        method = PaymentMethod.valueOf(method),
        amountCents = amountCents,
        mpesaReference = mpesaReference,
        mpesaPhone = mpesaPhone,
        verificationStatus = PaymentVerificationStatus.valueOf(verificationStatus),
        checkoutRequestId = checkoutRequestId,
        createdAt = createdAt,
    )

    companion object {
        fun fromDomain(record: PaymentRecord): PaymentEntity = PaymentEntity(
            paymentId = record.paymentId,
            saleId = record.saleId,
            method = record.method.name,
            amountCents = record.amountCents,
            mpesaReference = record.mpesaReference,
            mpesaPhone = record.mpesaPhone,
            verificationStatus = record.verificationStatus.name,
            checkoutRequestId = record.checkoutRequestId,
            createdAt = record.createdAt,
        )
    }
}
