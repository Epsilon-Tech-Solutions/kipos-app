package com.kipos.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.kipos.app.data.entity.PaymentEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PaymentDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPayments(payments: List<PaymentEntity>)

    @Query("SELECT * FROM payments WHERE sale_id = :saleId ORDER BY created_at ASC, payment_id ASC")
    suspend fun getPaymentsForSale(saleId: String): List<PaymentEntity>

    @Query("SELECT * FROM payments WHERE sale_id IN (:saleIds) ORDER BY sale_id ASC, created_at ASC, payment_id ASC")
    suspend fun getPaymentsForSales(saleIds: List<String>): List<PaymentEntity>

    @Query("SELECT * FROM payments WHERE payment_id = :paymentId LIMIT 1")
    suspend fun getPaymentById(paymentId: String): PaymentEntity?

    @Query(
        """
        SELECT * FROM payments
        WHERE method = 'MPESA'
          AND verification_status IN ('PENDING_STK', 'UNVERIFIED_OFFLINE')
        ORDER BY created_at ASC
        """,
    )
    suspend fun getPaymentsPendingReconciliation(): List<PaymentEntity>

    @Query(
        """
        SELECT * FROM payments
        WHERE method = 'MPESA'
          AND verification_status IN ('PENDING_STK', 'UNVERIFIED_OFFLINE')
        ORDER BY created_at DESC
        """,
    )
    fun observePaymentsPendingReconciliation(): Flow<List<PaymentEntity>>

    @Query(
        """
        UPDATE payments
        SET verification_status = :verificationStatus,
            mpesa_reference = :mpesaReference
        WHERE payment_id = :paymentId
        """,
    )
    suspend fun updateMpesaReconciliation(
        paymentId: String,
        verificationStatus: String,
        mpesaReference: String?,
    )

    @Query(
        """
        UPDATE payments
        SET checkout_request_id = :checkoutRequestId,
            verification_status = :verificationStatus
        WHERE payment_id = :paymentId
        """,
    )
    suspend fun updateMpesaStkInitiated(
        paymentId: String,
        checkoutRequestId: String,
        verificationStatus: String,
    )
}
