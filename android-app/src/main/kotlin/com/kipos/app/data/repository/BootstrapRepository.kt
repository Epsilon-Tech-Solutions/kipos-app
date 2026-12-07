package com.kipos.app.data.repository

import androidx.room.withTransaction
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.DeviceEntity
import com.kipos.app.data.entity.MerchantConfigEntity
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.security.PinHasher
import com.kipos.shared.hash.HmacChainVerifier
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.model.TaxRoundingMode
import com.kipos.shared.model.UserRole
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.time.Instant
import java.util.UUID

data class BootstrapParams(
    val merchantId: String,
    val branchId: String,
    val kraPin: String,
    val businessName: String,
    val branchName: String,
    val deviceId: String = UUID.randomUUID().toString(),
    val deviceSerial: String,
    val ownerUserId: String = UUID.randomUUID().toString(),
    val ownerFullName: String,
    val ownerPin: String,
    val fiscalPattern: FiscalPattern = FiscalPattern.PATTERN_A_VSCU,
    val maxOfflineWindowHours: Int = 24,
    val taxRoundingMode: TaxRoundingMode = TaxRoundingMode.PER_LINE_HALF_UP,
)

data class BootstrapResult(
    val merchantConfig: MerchantConfigEntity,
    val device: DeviceEntity,
    val ownerUser: UserEntity,
)

/**
 * First-run bootstrap repository creating the singleton `merchant_config` (id=1),
 * the local `devices` row, and the initial `OWNER` user so FK constraints on sales are always satisfied.
 */
class BootstrapRepository(
    private val db: KiposDatabase,
    private val utcClock: () -> Instant = { Instant.now() },
) {
    private val merchantConfigDao = db.merchantConfigDao()
    private val deviceDao = db.deviceDao()
    private val userDao = db.userDao()

    suspend fun isBootstrapped(): Boolean =
        merchantConfigDao.getConfig() != null &&
            deviceDao.getPrimaryDevice() != null &&
            userDao.countUsers() > 0

    fun observeIsBootstrapped(): Flow<Boolean> =
        combine(
            merchantConfigDao.observeConfig(),
            deviceDao.observePrimaryDevice(),
            userDao.observeActiveUsers(),
        ) { config, device, users ->
            config != null && device != null && users.isNotEmpty()
        }

    suspend fun getMerchantConfig(): MerchantConfigEntity? = merchantConfigDao.getConfig()

    fun observeMerchantConfig(): Flow<MerchantConfigEntity?> = merchantConfigDao.observeConfig()

    suspend fun getPrimaryDevice(): DeviceEntity? = deviceDao.getPrimaryDevice()

    fun observePrimaryDevice(): Flow<DeviceEntity?> = deviceDao.observePrimaryDevice()

    suspend fun bootstrap(params: BootstrapParams): BootstrapResult {
        require(params.merchantId.isNotBlank()) { "merchantId must not be blank" }
        require(params.branchId.isNotBlank()) { "branchId must not be blank" }
        require(MoneyAndQuantity.isValidKraPin(params.kraPin)) {
            "Invalid KRA PIN format: '${params.kraPin}'"
        }
        require(params.businessName.isNotBlank()) { "businessName must not be blank" }
        require(params.branchName.isNotBlank()) { "branchName must not be blank" }
        require(params.deviceSerial.isNotBlank()) { "deviceSerial must not be blank" }
        require(params.ownerFullName.isNotBlank()) { "ownerFullName must not be blank" }
        require(params.ownerPin.length >= 4) { "Owner PIN must be at least 4 characters" }
        require(params.maxOfflineWindowHours > 0) { "maxOfflineWindowHours must be > 0" }

        val nowIso = KraDateFormatter.formatUtcIso(utcClock())
        val pinHashResult = PinHasher.hashPin(params.ownerPin)

        val config = MerchantConfigEntity(
            configId = MerchantConfigEntity.SINGLETON_ID,
            merchantId = params.merchantId.trim(),
            branchId = params.branchId.trim(),
            kraPin = params.kraPin.trim().uppercase(),
            businessName = params.businessName.trim(),
            branchName = params.branchName.trim(),
            fiscalPattern = params.fiscalPattern.name,
            maxOfflineWindowHours = params.maxOfflineWindowHours,
            taxRoundingMode = params.taxRoundingMode.name,
            onboardingStatus = OnboardingStepStatus.NOT_STARTED.name,
            updatedAt = nowIso,
        )

        val device = DeviceEntity(
            deviceId = params.deviceId,
            merchantId = config.merchantId,
            branchId = config.branchId,
            deviceSerial = params.deviceSerial.trim(),
            cmcRegistered = false,
            lastReceiptSequence = 0L,
            lastChainHash = HmacChainVerifier.GENESIS_HASH,
            lastServerSyncedAt = nowIso,
            lastServerMonotonicMs = null,
            lastDeviceTimestamp = nowIso,
            clockTamperFlagged = false,
            playIntegrityStatus = "UNKNOWN",
            createdAt = nowIso,
        )

        val ownerUser = UserEntity(
            userId = params.ownerUserId,
            merchantId = config.merchantId,
            branchId = config.branchId,
            fullName = params.ownerFullName.trim(),
            pinHash = pinHashResult.hashBase64,
            pinSalt = pinHashResult.saltBase64,
            role = UserRole.OWNER.name,
            active = true,
            createdAt = nowIso,
        )

        db.withTransaction {
            check(!isBootstrapped()) { "Device is already bootstrapped" }
            merchantConfigDao.upsert(config)
            deviceDao.insert(device)
            userDao.insert(ownerUser)
        }

        return BootstrapResult(config, device, ownerUser)
    }

    suspend fun updateFiscalSettings(
        fiscalPattern: FiscalPattern,
        maxOfflineWindowHours: Int,
        taxRoundingMode: TaxRoundingMode,
    ) {
        require(maxOfflineWindowHours > 0) { "maxOfflineWindowHours must be > 0" }
        val existing = checkNotNull(merchantConfigDao.getConfig()) { "Merchant config not initialized" }
        merchantConfigDao.upsert(
            existing.copy(
                fiscalPattern = fiscalPattern.name,
                maxOfflineWindowHours = maxOfflineWindowHours,
                taxRoundingMode = taxRoundingMode.name,
                updatedAt = KraDateFormatter.formatUtcIso(utcClock()),
            ),
        )
    }

    suspend fun updateOnboardingStatus(status: OnboardingStepStatus) {
        merchantConfigDao.updateOnboardingStatus(
            status = status.name,
            updatedAt = KraDateFormatter.formatUtcIso(utcClock()),
        )
    }
}
