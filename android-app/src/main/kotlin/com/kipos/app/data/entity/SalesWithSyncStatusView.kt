package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.DatabaseView

@DatabaseView(
    viewName = "sales_with_sync_status",
    value = """
        SELECT
            s.sale_id,
            s.device_id,
            s.cashier_id,
            s.receipt_sequence,
            s.sale_type_code,
            s.receipt_type_code,
            s.original_sale_id,
            s.customer_pin,
            s.customer_name,
            s.subtotal_net_cents,
            s.total_tax_cents,
            s.total_gross_cents,
            s.cash_tendered_cents,
            s.change_cents,
            s.device_timestamp,
            s.created_at,
            s.prev_hash,
            s.entry_hash,
            q.queue_status,
            q.attempt_count,
            q.next_retry_at,
            q.synced_at,
            q.last_error_code,
            q.last_error_message,
            f.etims_rcpt_no,
            f.etims_invc_no,
            f.etims_cu_serial,
            f.etims_intrl_data,
            f.etims_receipt_sign,
            f.etims_qr_code_url,
            f.fiscal_mode,
            f.received_at AS fiscal_received_at
        FROM sales s
        LEFT JOIN etims_sync_queue q ON q.sale_id = s.sale_id
        LEFT JOIN sale_fiscal_results f ON f.sale_id = s.sale_id
    """,
)
data class SalesWithSyncStatusView(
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
    val originalSaleId: String?,
    @ColumnInfo(name = "customer_pin")
    val customerPin: String?,
    @ColumnInfo(name = "customer_name")
    val customerName: String?,
    @ColumnInfo(name = "subtotal_net_cents")
    val subtotalNetCents: Long,
    @ColumnInfo(name = "total_tax_cents")
    val totalTaxCents: Long,
    @ColumnInfo(name = "total_gross_cents")
    val totalGrossCents: Long,
    @ColumnInfo(name = "cash_tendered_cents")
    val cashTenderedCents: Long?,
    @ColumnInfo(name = "change_cents")
    val changeCents: Long?,
    @ColumnInfo(name = "device_timestamp")
    val deviceTimestamp: String,
    @ColumnInfo(name = "created_at")
    val createdAt: String,
    @ColumnInfo(name = "prev_hash")
    val prevHash: String,
    @ColumnInfo(name = "entry_hash")
    val entryHash: String,
    @ColumnInfo(name = "queue_status")
    val queueStatus: String?,
    @ColumnInfo(name = "attempt_count")
    val attemptCount: Int?,
    @ColumnInfo(name = "next_retry_at")
    val nextRetryAt: String?,
    @ColumnInfo(name = "synced_at")
    val syncedAt: String?,
    @ColumnInfo(name = "last_error_code")
    val lastErrorCode: String?,
    @ColumnInfo(name = "last_error_message")
    val lastErrorMessage: String?,
    @ColumnInfo(name = "etims_rcpt_no")
    val etimsRcptNo: Long?,
    @ColumnInfo(name = "etims_invc_no")
    val etimsInvcNo: Long?,
    @ColumnInfo(name = "etims_cu_serial")
    val etimsCuSerial: String?,
    @ColumnInfo(name = "etims_intrl_data")
    val etimsIntrlData: String?,
    @ColumnInfo(name = "etims_receipt_sign")
    val etimsReceiptSign: String?,
    @ColumnInfo(name = "etims_qr_code_url")
    val etimsQrCodeUrl: String?,
    @ColumnInfo(name = "fiscal_mode")
    val fiscalMode: String?,
    @ColumnInfo(name = "fiscal_received_at")
    val fiscalReceivedAt: String?,
)
