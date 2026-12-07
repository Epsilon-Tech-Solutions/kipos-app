package com.kipos.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.kipos.app.data.entity.ItemBarcodeEntity
import com.kipos.app.data.entity.ItemEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ItemDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertItem(item: ItemEntity)

    @Update
    suspend fun updateItem(item: ItemEntity)

    @Query("SELECT * FROM items WHERE item_id = :itemId LIMIT 1")
    suspend fun getById(itemId: String): ItemEntity?

    @Query("SELECT * FROM items WHERE sku = :sku LIMIT 1")
    suspend fun getBySku(sku: String): ItemEntity?

    @Query("SELECT * FROM items WHERE active = 1 ORDER BY name ASC")
    suspend fun getActiveItems(): List<ItemEntity>

    @Query("SELECT * FROM items WHERE active = 1 ORDER BY name ASC")
    fun observeActiveItems(): Flow<List<ItemEntity>>

    @Query("SELECT * FROM items WHERE active = 1 AND is_quick_add = 1 ORDER BY quick_add_order ASC, name ASC")
    suspend fun getQuickAddItems(): List<ItemEntity>

    @Query("SELECT * FROM items WHERE active = 1 AND is_quick_add = 1 ORDER BY quick_add_order ASC, name ASC")
    fun observeQuickAddItems(): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT * FROM items
        WHERE active = 1 AND (name LIKE '%' || :query || '%' OR sku LIKE '%' || :query || '%')
        ORDER BY name ASC
        """,
    )
    suspend fun searchActiveItems(query: String): List<ItemEntity>

    @Query(
        """
        UPDATE items
        SET kra_item_code = :kraItemCode,
            kra_registered = 1,
            updated_at = :updatedAt
        WHERE item_id = :itemId
        """,
    )
    suspend fun markKraRegistered(itemId: String, kraItemCode: String, updatedAt: String)
}

@Dao
interface ItemBarcodeDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertBarcode(barcode: ItemBarcodeEntity)

    @Query("DELETE FROM item_barcodes WHERE barcode_id = :barcodeId")
    suspend fun deleteBarcode(barcodeId: String)

    @Query("SELECT * FROM item_barcodes WHERE item_id = :itemId ORDER BY is_primary DESC, created_at ASC")
    suspend fun getBarcodesForItem(itemId: String): List<ItemBarcodeEntity>

    @Query("SELECT * FROM item_barcodes WHERE item_id = :itemId ORDER BY is_primary DESC, created_at ASC")
    fun observeBarcodesForItem(itemId: String): Flow<List<ItemBarcodeEntity>>

    @Query("SELECT * FROM item_barcodes WHERE barcode IN (:candidates) LIMIT 1")
    suspend fun findByCandidates(candidates: List<String>): ItemBarcodeEntity?

    @Query(
        """
        SELECT i.* FROM items i
        INNER JOIN item_barcodes b ON b.item_id = i.item_id
        WHERE b.barcode IN (:candidates) AND i.active = 1
        LIMIT 1
        """,
    )
    suspend fun findActiveItemByBarcodes(candidates: List<String>): ItemEntity?
}
