package com.kipos.app.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import com.kipos.shared.model.KraCodeItem

@Entity(
    tableName = "kra_code_lists",
    primaryKeys = ["code_group", "code"],
)
data class KraCodeListEntity(
    @ColumnInfo(name = "code_group")
    val codeGroup: String,
    @ColumnInfo(name = "code")
    val code: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "description")
    val description: String? = null,
    @ColumnInfo(name = "sort_order")
    val sortOrder: Int = 0,
    @ColumnInfo(name = "synced_at")
    val syncedAt: String,
) {
    fun toDomain(): KraCodeItem = KraCodeItem(
        codeGroup = codeGroup,
        code = code,
        name = name,
        description = description,
        sortOrder = sortOrder,
    )

    companion object {
        fun fromDomain(item: KraCodeItem, syncedAt: String): KraCodeListEntity = KraCodeListEntity(
            codeGroup = item.codeGroup,
            code = item.code,
            name = item.name,
            description = item.description,
            sortOrder = item.sortOrder,
            syncedAt = syncedAt,
        )
    }
}
