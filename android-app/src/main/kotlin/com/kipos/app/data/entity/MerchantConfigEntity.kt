package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.TaxRoundingMode

@Entity(tableName = "merchant_config")
data class MerchantConfigEntity(
    @PrimaryKey
    @ColumnInfo(name = "config_id")
    val configId: Int = SINGLETON_ID,
    @ColumnInfo(name = "merchant_id")
    val merchantId: String,
    @ColumnInfo(name = "branch_id")
    val branchId: String,
    @ColumnInfo(name = "kra_pin")
    val kraPin: String,
    @ColumnInfo(name = "business_name")
    val businessName: String,
    @ColumnInfo(name = "branch_name")
    val branchName: String,
    @ColumnInfo(name = "fiscal_pattern")
    val fiscalPattern: String = FiscalPattern.PATTERN_A_VSCU.name,
    @ColumnInfo(name = "max_offline_window_hours")
    val maxOfflineWindowHours: Int = 24,
    @ColumnInfo(name = "tax_rounding_mode")
    val taxRoundingMode: String = TaxRoundingMode.PER_LINE_HALF_UP.name,
    @ColumnInfo(name = "onboarding_status")
    val onboardingStatus: String = OnboardingStepStatus.NOT_STARTED.name,
    @ColumnInfo(name = "updated_at")
    val updatedAt: String,
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
