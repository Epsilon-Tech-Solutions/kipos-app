package com.kipos.app.data.repository

import androidx.room.withTransaction
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.entity.ItemBarcodeEntity
import com.kipos.app.data.entity.ItemEntity
import com.kipos.app.data.entity.KraCodeListEntity
import com.kipos.shared.barcode.BarcodeFormat
import com.kipos.shared.barcode.BarcodeNormalizer
import com.kipos.shared.model.ItemType
import com.kipos.shared.model.KraCodeItem
import com.kipos.shared.model.MoneyAndQuantity
import com.kipos.shared.model.TaxType
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.util.UUID

data class CreateItemParams(
    val itemId: String = UUID.randomUUID().toString(),
    val sku: String,
    val name: String,
    val kraItemCode: String? = null,
    val itemType: ItemType = ItemType.FINISHED_PRODUCT,
    val itemClassCode: String,
    val originCountryCode: String = "KE",
    val packagingUnitCode: String = "NT",
    val quantityUnitCode: String = "U",
    val taxType: TaxType = TaxType.B_VAT_16,
    val taxRateBps: Int = taxType.defaultRateBps,
    val unitPriceCents: Long,
    val taxInclusive: Boolean = true,
    val isQuickAdd: Boolean = false,
    val quickAddOrder: Int = 0,
    val primaryBarcode: String? = null,
    val primaryBarcodeFormat: BarcodeFormat? = null,
)

/**
 * Product catalog, multi-barcode lookup, loose-goods quick-add, and KRA code-list repository.
 */
class CatalogRepository(
    private val db: KiposDatabase,
    private val utcClock: () -> Instant = { Instant.now() },
) {
    private val itemDao = db.itemDao()
    private val itemBarcodeDao = db.itemBarcodeDao()
    private val kraCodeListDao = db.kraCodeListDao()

    fun observeActiveItems(): Flow<List<ItemEntity>> = itemDao.observeActiveItems()

    fun observeQuickAddItems(): Flow<List<ItemEntity>> = itemDao.observeQuickAddItems()

    suspend fun getActiveItems(): List<ItemEntity> = itemDao.getActiveItems()

    suspend fun getQuickAddItems(): List<ItemEntity> = itemDao.getQuickAddItems()

    suspend fun searchActiveItems(query: String): List<ItemEntity> =
        if (query.isBlank()) itemDao.getActiveItems() else itemDao.searchActiveItems(query.trim())

    suspend fun getItemById(itemId: String): ItemEntity? = itemDao.getById(itemId)

    suspend fun getBarcodesForItem(itemId: String): List<ItemBarcodeEntity> =
        itemBarcodeDao.getBarcodesForItem(itemId)

    fun observeBarcodesForItem(itemId: String): Flow<List<ItemBarcodeEntity>> =
        itemBarcodeDao.observeBarcodesForItem(itemId)

    suspend fun createItem(params: CreateItemParams): ItemEntity {
        require(params.sku.isNotBlank()) { "SKU must not be blank" }
        require(params.name.isNotBlank()) { "Item name must not be blank" }
        require(MoneyAndQuantity.isValidItemClassCode(params.itemClassCode)) {
            "itemClassCode must be 8-10 numeric digits, got '${params.itemClassCode}'"
        }
        require(params.unitPriceCents >= 0L) { "unitPriceCents must be >= 0" }
        require(params.taxRateBps >= 0) { "taxRateBps must be >= 0" }

        val nowIso = KraDateFormatter.formatUtcIso(utcClock())
        val item = ItemEntity(
            itemId = params.itemId,
            sku = params.sku.trim(),
            name = params.name.trim(),
            kraItemCode = params.kraItemCode?.trim()?.ifEmpty { null },
            itemTypeCode = params.itemType.code,
            itemClassCode = params.itemClassCode.trim(),
            originCountryCode = params.originCountryCode.trim().uppercase(),
            packagingUnitCode = params.packagingUnitCode.trim().uppercase(),
            quantityUnitCode = params.quantityUnitCode.trim().uppercase(),
            taxTypeCode = params.taxType.code,
            taxRateBps = params.taxRateBps,
            unitPriceCents = params.unitPriceCents,
            taxInclusive = params.taxInclusive,
            isQuickAdd = params.isQuickAdd,
            quickAddOrder = params.quickAddOrder,
            active = true,
            kraRegistered = !params.kraItemCode.isNullOrBlank(),
            createdAt = nowIso,
            updatedAt = nowIso,
        )

        db.withTransaction {
            itemDao.insertItem(item)
            if (!params.primaryBarcode.isNullOrBlank()) {
                val normalized = requireNotNull(
                    BarcodeNormalizer.normalize(params.primaryBarcode, params.primaryBarcodeFormat),
                ) { "Invalid barcode: '${params.primaryBarcode}'" }
                itemBarcodeDao.insertBarcode(
                    ItemBarcodeEntity(
                        barcodeId = UUID.randomUUID().toString(),
                        itemId = item.itemId,
                        barcode = normalized.canonicalValue,
                        barcodeFormat = normalized.format.name,
                        isPrimary = true,
                        createdAt = nowIso,
                    ),
                )
            }
        }
        return item
    }

    suspend fun updateItem(item: ItemEntity): ItemEntity {
        require(MoneyAndQuantity.isValidItemClassCode(item.itemClassCode)) {
            "itemClassCode must be 8-10 numeric digits, got '${item.itemClassCode}'"
        }
        require(item.unitPriceCents >= 0L) { "unitPriceCents must be >= 0" }
        require(item.taxRateBps >= 0) { "taxRateBps must be >= 0" }
        val updated = item.copy(updatedAt = KraDateFormatter.formatUtcIso(utcClock()))
        itemDao.updateItem(updated)
        return updated
    }

    suspend fun addBarcodeToItem(
        itemId: String,
        rawBarcode: String,
        hintedFormat: BarcodeFormat? = null,
        isPrimary: Boolean = false,
    ): ItemBarcodeEntity {
        requireNotNull(itemDao.getById(itemId)) { "Item not found: $itemId" }
        val normalized = requireNotNull(BarcodeNormalizer.normalize(rawBarcode, hintedFormat)) {
            "Barcode must not be blank"
        }
        val entity = ItemBarcodeEntity(
            barcodeId = UUID.randomUUID().toString(),
            itemId = itemId,
            barcode = normalized.canonicalValue,
            barcodeFormat = normalized.format.name,
            isPrimary = isPrimary,
            createdAt = KraDateFormatter.formatUtcIso(utcClock()),
        )
        itemBarcodeDao.insertBarcode(entity)
        return entity
    }

    suspend fun removeBarcode(barcodeId: String) {
        itemBarcodeDao.deleteBarcode(barcodeId)
    }

    suspend fun findItemByBarcode(
        rawBarcode: String,
        hintedFormat: BarcodeFormat? = null,
    ): ItemEntity? {
        val normalized = BarcodeNormalizer.normalize(rawBarcode, hintedFormat) ?: return null
        return itemBarcodeDao.findActiveItemByBarcodes(normalized.lookupCandidates)
    }

    suspend fun markKraRegistered(itemId: String, kraItemCode: String) {
        itemDao.markKraRegistered(
            itemId = itemId,
            kraItemCode = kraItemCode,
            updatedAt = KraDateFormatter.formatUtcIso(utcClock()),
        )
    }

    suspend fun getKraCodeList(codeGroup: String): List<KraCodeListEntity> =
        kraCodeListDao.getByGroup(codeGroup)

    fun observeKraCodeList(codeGroup: String): Flow<List<KraCodeListEntity>> =
        kraCodeListDao.observeByGroup(codeGroup)

    suspend fun refreshKraCodeLists(items: List<KraCodeItem>, syncedAt: String) {
        if (items.isEmpty()) return
        kraCodeListDao.upsertAll(items.map { KraCodeListEntity.fromDomain(it, syncedAt) })
    }
}
