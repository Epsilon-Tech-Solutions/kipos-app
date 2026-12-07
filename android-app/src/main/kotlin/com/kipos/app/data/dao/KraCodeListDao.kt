package com.kipos.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.kipos.app.data.entity.KraCodeListEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface KraCodeListDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<KraCodeListEntity>)

    @Query("SELECT * FROM kra_code_lists WHERE code_group = :codeGroup ORDER BY sort_order ASC, code ASC")
    suspend fun getByGroup(codeGroup: String): List<KraCodeListEntity>

    @Query("SELECT * FROM kra_code_lists WHERE code_group = :codeGroup ORDER BY sort_order ASC, code ASC")
    fun observeByGroup(codeGroup: String): Flow<List<KraCodeListEntity>>

    @Query("SELECT * FROM kra_code_lists WHERE code_group = :codeGroup AND code = :code LIMIT 1")
    suspend fun getCode(codeGroup: String, code: String): KraCodeListEntity?

    @Query("SELECT COUNT(*) FROM kra_code_lists")
    suspend fun countAll(): Int
}
