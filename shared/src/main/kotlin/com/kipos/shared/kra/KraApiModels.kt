package com.kipos.shared.kra

import kotlinx.serialization.Serializable
import java.math.BigDecimal

/**
 * KRA eTIMS VSCU / OSCU API payload models (matching KRA JSON schemas).
 * Monetary fields convert deterministically from integer cents (`KES * 100`)
 * and quantities from integer milli-units (`1 unit = 1000`).
 */
object KraPayloadConversions {
    fun centsToKesDouble(cents: Long): Double = BigDecimal.valueOf(cents, 2).toDouble()

    fun milliToQtyDouble(milli: Long): Double = BigDecimal.valueOf(milli, 3).toDouble()
}

@Serializable
data class KraTrnsSalesSaveReq(
    val tin: String,
    val bhfId: String,
    val invcNo: Long,
    val orgInvcNo: Long = 0L,
    val custTin: String? = null,
    val custNm: String? = null,
    val salesTyCd: String,
    val rcptTyCd: String,
    val pmtTyCd: String,
    val salesSttsCd: String = "02",
    val cfmDt: String,
    val salesDt: String,
    val stockRlsDt: String? = null,
    val totItemCnt: Int,
    val taxblAmtA: Double = 0.0,
    val taxblAmtB: Double = 0.0,
    val taxblAmtC: Double = 0.0,
    val taxblAmtD: Double = 0.0,
    val taxblAmtE: Double = 0.0,
    val taxRtA: Double = 0.0,
    val taxRtB: Double = 16.0,
    val taxRtC: Double = 0.0,
    val taxRtD: Double = 0.0,
    val taxRtE: Double = 8.0,
    val taxAmtA: Double = 0.0,
    val taxAmtB: Double = 0.0,
    val taxAmtC: Double = 0.0,
    val taxAmtD: Double = 0.0,
    val taxAmtE: Double = 0.0,
    val totTaxblAmt: Double,
    val totTaxAmt: Double,
    val totAmt: Double,
    val prchrAcptcYn: String = "Y",
    val regrId: String,
    val regrNm: String,
    val modrId: String,
    val modrNm: String,
    val itemList: List<KraTrnsSalesItem>,
)

@Serializable
data class KraTrnsSalesItem(
    val itemSeq: Int,
    val itemCd: String,
    val itemClsCd: String,
    val itemNm: String,
    val bcd: String? = null,
    val pkgUnitCd: String,
    val pkg: Double = 1.0,
    val qtyUnitCd: String,
    val qty: Double,
    val prc: Double,
    val splyAmt: Double,
    val dcRt: Double = 0.0,
    val dcAmt: Double = 0.0,
    val taxTyCd: String,
    val taxblAmt: Double,
    val taxAmt: Double,
    val totAmt: Double,
)

@Serializable
data class KraTrnsSalesSaveResp(
    val resultCd: String,
    val resultMsg: String,
    val resultDt: String,
    val data: KraTrnsSalesSaveData? = null,
)

@Serializable
data class KraTrnsSalesSaveData(
    val curRcptNo: Long,
    val totRcptNo: Long,
    val intrlData: String,
    val rcptSign: String,
    val sdcDateTime: String,
    val mrcNo: String,
    val qrCodeUrl: String? = null,
)

@Serializable
data class KraSaveItemReq(
    val tin: String,
    val bhfId: String,
    val itemCd: String,
    val itemClsCd: String,
    val itemTyCd: String,
    val itemNm: String,
    val orgnNatCd: String,
    val pkgUnitCd: String,
    val qtyUnitCd: String,
    val taxTyCd: String,
    val bcd: String? = null,
    val dftPrc: Double,
    val useYn: String = "Y",
    val regrId: String,
    val regrNm: String,
    val modrId: String,
    val modrNm: String,
)

@Serializable
data class KraApiResultResp(
    val resultCd: String,
    val resultMsg: String,
    val resultDt: String,
)

@Serializable
data class KraInsertStockIoReq(
    val tin: String,
    val bhfId: String,
    val sarNo: Long,
    val orgSarNo: Long = 0L,
    val regTyCd: String = "A",
    val sarTyCd: String,
    val ocrnDt: String,
    val totItemCnt: Int,
    val totTaxblAmt: Double = 0.0,
    val totTaxAmt: Double = 0.0,
    val totAmt: Double = 0.0,
    val remark: String? = null,
    val regrId: String,
    val regrNm: String,
    val modrId: String,
    val modrNm: String,
    val itemList: List<KraStockIoItem>,
)

@Serializable
data class KraStockIoItem(
    val itemSeq: Int,
    val itemCd: String,
    val itemClsCd: String,
    val itemNm: String,
    val pkgUnitCd: String,
    val pkg: Double = 1.0,
    val qtyUnitCd: String,
    val qty: Double,
    val itemExprDt: String? = null,
    val prc: Double,
    val splyAmt: Double,
    val taxTyCd: String,
    val taxblAmt: Double,
    val taxAmt: Double,
    val totAmt: Double,
)
