package com.kipos.app.ui.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kipos.app.data.dao.PaymentDao
import com.kipos.app.data.dao.SaleDao
import com.kipos.app.data.dao.StockMovementDao
import com.kipos.app.data.entity.PaymentEntity
import com.kipos.app.data.entity.SalesWithSyncStatusView
import com.kipos.app.sync.SyncManager
import com.kipos.app.sync.SyncStatusSummary
import com.kipos.shared.model.QueueStatus
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

enum class QueueFilter {
    ALL,
    PENDING,
    FAILED_RETRYABLE,
    DEAD_LETTER,
    SYNCED,
}

data class SyncDashboardUiState(
    val summary: SyncStatusSummary = SyncStatusSummary(),
    val queueSales: List<SalesWithSyncStatusView> = emptyList(),
    val pendingMpesaPayments: List<PaymentEntity> = emptyList(),
    val unreportedStockMovementsCount: Int = 0,
    val selectedFilter: QueueFilter = QueueFilter.ALL,
    val isBusy: Boolean = false,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null,
) {
    val filteredQueueSales: List<SalesWithSyncStatusView>
        get() = when (selectedFilter) {
            QueueFilter.ALL -> queueSales
            QueueFilter.PENDING -> queueSales.filter {
                it.queueStatus == QueueStatus.PENDING.name || it.queueStatus == QueueStatus.IN_FLIGHT.name
            }
            QueueFilter.FAILED_RETRYABLE -> queueSales.filter { it.queueStatus == QueueStatus.FAILED_RETRYABLE.name }
            QueueFilter.DEAD_LETTER -> queueSales.filter { it.queueStatus == QueueStatus.DEAD_LETTER.name }
            QueueFilter.SYNCED -> queueSales.filter { it.queueStatus == QueueStatus.SYNCED.name }
        }
}

class SyncDashboardViewModel(
    private val syncManager: SyncManager,
    private val saleDao: SaleDao,
    private val paymentDao: PaymentDao,
    private val stockMovementDao: StockMovementDao,
    private val utcClock: () -> Instant = { Instant.now() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SyncDashboardUiState())
    val uiState: StateFlow<SyncDashboardUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            syncManager.statusSummary.collect { summary ->
                _uiState.update { it.copy(summary = summary) }
            }
        }
        viewModelScope.launch {
            saleDao.observeSalesWithSyncStatus(limit = 200).collect { sales ->
                _uiState.update { it.copy(queueSales = sales) }
            }
        }
        viewModelScope.launch {
            paymentDao.observePaymentsPendingReconciliation().collect { payments ->
                _uiState.update { it.copy(pendingMpesaPayments = payments) }
            }
        }
        refreshStockMovementCount()
    }

    fun setFilter(filter: QueueFilter) {
        _uiState.update { it.copy(selectedFilter = filter) }
    }

    fun refreshStockMovementCount() {
        viewModelScope.launch {
            val count = withContext(ioDispatcher) {
                stockMovementDao.getUnreportedMovements(limit = 500).size
            }
            _uiState.update { it.copy(unreportedStockMovementsCount = count) }
        }
    }

    fun syncAllNow() {
        runAction("Full sync") {
            val outcome = syncManager.syncAll(refreshKraCodes = false)
            "Synced ${outcome.salesOutcome.syncedCount} sales, ${outcome.stockMovementsReported} stock movements, ${outcome.mpesaReconciledCount} M-Pesa"
        }
    }

    fun reconcilePendingMpesa() {
        runAction("M-Pesa reconciliation") {
            val count = syncManager.reconcilePendingMpesa()
            "Reconciled $count M-Pesa payment(s)"
        }
    }

    fun syncStockMovementsNow() {
        runAction("KRA stock movement reporting") {
            val count = syncManager.syncStockMovements()
            "Reported $count stock movement(s) to KRA"
        }
    }

    fun refreshKraCodeLists() {
        runAction("KRA code list refresh") {
            val count = syncManager.refreshKraCodeLists(forceRefreshFromKra = true)
            "Updated $count KRA code list entries"
        }
    }

    fun retryDeadLetterSale(saleId: String) {
        runAction("Dead-letter retry") {
            saleDao.retryDeadLetter(saleId, KraDateFormatter.formatUtcIso(utcClock()))
            val outcome = syncManager.syncPendingSales()
            "Retried dead-letter sale (synced: ${outcome.syncedCount}, retryable: ${outcome.retryableCount}, dead-letter: ${outcome.deadLetterCount})"
        }
    }

    private fun runAction(label: String, block: suspend () -> String) {
        _uiState.update { it.copy(isBusy = true, feedbackMessage = null, errorMessage = null) }
        viewModelScope.launch {
            try {
                val msg = withContext(ioDispatcher) { block() }
                val unreportedCount = withContext(ioDispatcher) {
                    stockMovementDao.getUnreportedMovements(limit = 500).size
                }
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        unreportedStockMovementsCount = unreportedCount,
                        feedbackMessage = msg,
                        errorMessage = null,
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessage = "$label failed: ${e.message}",
                    )
                }
            }
        }
    }
}
