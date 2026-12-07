package com.kipos.shared.kra

import com.kipos.shared.model.ItemRecord
import com.kipos.shared.model.MovementType
import com.kipos.shared.model.StockMovementRecord
import com.kipos.shared.time.KraDateFormatter
import kotlin.math.abs

/**
 * Maps internal milli-unit [StockMovementRecord]s to KRA eTIMS `insertStockIO` payloads.
 *
 * Sign conventions:
 * - Inbound (`OPENING`, `PURCHASE`, `RETURN_IN`, `ADJUSTMENT_IN`): `quantityMilli > 0`
 * - Outbound (`SALE`, `RETURN_OUT`, `ADJUSTMENT_OUT`, `DAMAGE_LOSS`): `quantityMilli < 0`
 *
 * KRA `insertStockIO` encodes direction via `sarTyCd` (`01/02/03/06` incoming vs `11/12/15/16` outgoing)
 * and positive `qty` magnitude per item, or signed net `signedQuantityMilli` in internal aggregation.
 */
object StockMovementMapper {
    fun validateSign(movementType: MovementType, quantityMilli: Long) {
        require(movementType.isValidQuantity(quantityMilli)) {
            val expectedSign = if (movementType.isInbound) "> 0" else "< 0"
            "Movement $movementType requires quantityMilli $expectedSign, got $quantityMilli"
        }
    }

    fun toKraStockIoRequest(
        tin: String,
        bhfId: String,
        sarNo: Long,
        movement: StockMovementRecord,
        item: ItemRecord,
        operatorName: String,
    ): KraInsertStockIoReq {
        validateSign(movement.movementType, movement.quantityMilli)
        val absQtyMilli = abs(movement.quantityMilli)
        val qtyDouble = KraPayloadConversions.milliToQtyDouble(absQtyMilli)
        val priceDouble = KraPayloadConversions.centsToKesDouble(item.unitPriceCents)
        val kraItemCode = item.kraItemCode ?: item.sku
        val ocrnDt = KraDateFormatter.formatKraDate(movement.createdAt)

        val line = KraStockIoItem(
            itemSeq = 1,
            itemCd = kraItemCode,
            itemClsCd = item.itemClassCode,
            itemNm = item.name,
            pkgUnitCd = item.packagingUnitCode,
            pkg = 1.0,
            qtyUnitCd = item.quantityUnitCode,
            qty = qtyDouble,
            prc = priceDouble,
            splyAmt = 0.0,
            taxTyCd = item.taxTypeCode.code,
            taxblAmt = 0.0,
            taxAmt = 0.0,
            totAmt = 0.0,
        )

        return KraInsertStockIoReq(
            tin = tin,
            bhfId = bhfId,
            sarNo = sarNo,
            orgSarNo = 0L,
            regTyCd = "A",
            sarTyCd = movement.movementType.kraSarTyCd,
            ocrnDt = ocrnDt,
            totItemCnt = 1,
            remark = movement.note,
            regrId = movement.cashierId,
            regrNm = operatorName,
            modrId = movement.cashierId,
            modrNm = operatorName,
            itemList = listOf(line),
        )
    }
}
