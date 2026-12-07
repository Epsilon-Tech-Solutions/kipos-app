package com.kipos.backend.routes

import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.fiscal.KraFiscalGateway
import com.kipos.backend.mpesa.MpesaReconciliationService
import com.kipos.backend.onboarding.MerchantOnboardingService
import com.kipos.backend.stock.KraStockSyncService
import com.kipos.backend.sync.IdempotentSyncService
import com.kipos.backend.telemetry.TelemetryService
import com.kipos.shared.kra.KraPayloadConversions
import com.kipos.shared.kra.KraSaveItemReq
import com.kipos.shared.protocol.ApiErrorResponse
import com.kipos.shared.protocol.CodeListsResponse
import com.kipos.shared.protocol.HealthResponse
import com.kipos.shared.protocol.MpesaCallbackRequest
import com.kipos.shared.protocol.MpesaReconcileRequest
import com.kipos.shared.protocol.MpesaStkPushRequest
import com.kipos.shared.protocol.RegisterItemRequest
import com.kipos.shared.protocol.ServerTimeResponse
import com.kipos.shared.protocol.SyncSalesBatchRequest
import com.kipos.shared.protocol.SyncStockMovementsRequest
import com.kipos.shared.protocol.TelemetryBatchRequest
import com.kipos.shared.protocol.UpdateOnboardingStepRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import java.time.Clock
import java.time.Instant

fun Route.registerApiRoutes(
    db: BackendDatabase,
    kraGateway: KraFiscalGateway,
    idempotentSyncService: IdempotentSyncService,
    stockSyncService: KraStockSyncService,
    mpesaService: MpesaReconciliationService,
    onboardingService: MerchantOnboardingService,
    telemetryService: TelemetryService,
    clock: Clock = Clock.systemUTC(),
) {
    route("/api/v1") {
        // Public endpoints
        get("/health") {
            call.respond(
                HttpStatusCode.OK,
                HealthResponse(
                    status = "OK",
                    fiscalMode = kraGateway.mode,
                    serverUtc = Instant.now(clock).toString(),
                ),
            )
        }

        get("/time") {
            call.respond(
                HttpStatusCode.OK,
                ServerTimeResponse(serverUtc = Instant.now(clock).toString()),
            )
        }

        // Daraja webhook callback (authenticated via X-Daraja-Callback-Secret header)
        post("/mpesa/callback") {
            val secret = call.request.headers["X-Daraja-Callback-Secret"]
            val req = call.receive<MpesaCallbackRequest>()
            val resp = mpesaService.handleCallback(secret, req)
            call.respond(HttpStatusCode.OK, resp)
        }

        // Device-authenticated endpoints
        authenticatedDevice(db) {
            get("/codes") {
                val principal = call.devicePrincipal()
                val group = call.request.queryParameters["group"]
                val refresh = call.request.queryParameters["refresh"]?.toBooleanStrictOrNull() ?: false
                if (refresh) {
                    val merchant = db.findMerchant(principal.merchantId, principal.branchId)
                    if (merchant != null) {
                        val fetched = kraGateway.fetchCodeLists(
                            merchantTin = merchant.kraPin,
                            branchId = merchant.branchId,
                            vscuBaseUrlOverride = merchant.vscuBaseUrl,
                        )
                        db.upsertKraCodes(fetched)
                    }
                }
                val items = db.getKraCodes(group)
                call.respond(
                    HttpStatusCode.OK,
                    CodeListsResponse(
                        serverUtc = Instant.now(clock).toString(),
                        items = items,
                    ),
                )
            }

            post("/sync/sales") {
                val principal = call.devicePrincipal()
                val req = call.receive<SyncSalesBatchRequest>()
                principal.assertMatchesTenant(req.merchantId, req.branchId, req.deviceId)
                val resp = idempotentSyncService.syncSalesBatch(req)
                call.respond(HttpStatusCode.OK, resp)
            }

            post("/sync/stock-movements") {
                val principal = call.devicePrincipal()
                val req = call.receive<SyncStockMovementsRequest>()
                principal.assertMatchesTenant(req.merchantId, req.branchId, req.deviceId)
                val resp = stockSyncService.syncStockMovements(req)
                call.respond(HttpStatusCode.OK, resp)
            }

            post("/items/register") {
                val principal = call.devicePrincipal()
                val req = call.receive<RegisterItemRequest>()
                principal.assertMatchesTenant(req.merchantId, req.branchId, req.deviceId)

                val merchant = db.findMerchant(req.merchantId, req.branchId)
                    ?: throw IllegalArgumentException("Unknown merchant/branch: ${req.merchantId}/${req.branchId}")

                val kraReq = KraSaveItemReq(
                    tin = merchant.kraPin,
                    bhfId = merchant.branchId,
                    itemCd = req.kraItemCode,
                    itemClsCd = req.itemClassCode,
                    itemTyCd = req.itemTypeCode,
                    itemNm = req.name,
                    orgnNatCd = req.originCountryCode,
                    pkgUnitCd = req.packagingUnitCode,
                    qtyUnitCd = req.quantityUnitCode,
                    taxTyCd = req.taxTypeCode.code,
                    bcd = req.barcode,
                    dftPrc = KraPayloadConversions.centsToKesDouble(req.unitPriceCents),
                    regrId = req.operatorId,
                    regrNm = req.operatorName,
                    modrId = req.operatorId,
                    modrNm = req.operatorName,
                )

                val kraResp = kraGateway.registerItem(
                    merchantTin = merchant.kraPin,
                    branchId = merchant.branchId,
                    vscuBaseUrlOverride = merchant.vscuBaseUrl,
                    req = kraReq,
                )
                val registered = kraResp.resultCd == "000"
                db.saveRegisteredItem(req, registered)

                call.respond(
                    HttpStatusCode.OK,
                    com.kipos.shared.protocol.RegisterItemResponse(
                        itemId = req.itemId,
                        kraItemCode = req.kraItemCode,
                        registered = registered,
                        resultCode = kraResp.resultCd,
                        resultMessage = kraResp.resultMsg,
                        serverUtc = Instant.now(clock).toString(),
                    ),
                )
            }

            post("/mpesa/stk-push") {
                val principal = call.devicePrincipal()
                val req = call.receive<MpesaStkPushRequest>()
                principal.assertMatchesTenant(req.merchantId, req.branchId, req.deviceId)
                val resp = mpesaService.initiateStkPush(req)
                call.respond(HttpStatusCode.OK, resp)
            }

            post("/mpesa/reconcile") {
                val principal = call.devicePrincipal()
                val req = call.receive<MpesaReconcileRequest>()
                principal.assertMatchesTenant(req.merchantId, req.branchId, req.deviceId)
                val resp = mpesaService.reconcile(req)
                call.respond(HttpStatusCode.OK, resp)
            }

            get("/onboarding/{merchantId}") {
                val principal = call.devicePrincipal()
                val merchantId = call.parameters["merchantId"]
                    ?: return@get call.respond(
                        HttpStatusCode.BadRequest,
                        ApiErrorResponse("BAD_REQUEST", "merchantId path parameter is required"),
                    )
                principal.assertMatchesTenant(merchantId = merchantId)
                call.respond(HttpStatusCode.OK, onboardingService.getStatus(merchantId))
            }

            put("/onboarding/{merchantId}/step") {
                val principal = call.devicePrincipal()
                val merchantId = call.parameters["merchantId"]
                    ?: return@put call.respond(
                        HttpStatusCode.BadRequest,
                        ApiErrorResponse("BAD_REQUEST", "merchantId path parameter is required"),
                    )
                principal.assertMatchesTenant(merchantId = merchantId)
                val req = call.receive<UpdateOnboardingStepRequest>()
                call.respond(HttpStatusCode.OK, onboardingService.updateStep(merchantId, req))
            }

            post("/telemetry") {
                val principal = call.devicePrincipal()
                val req = call.receive<TelemetryBatchRequest>()
                principal.assertMatchesTenant(req.merchantId, req.branchId, req.deviceId)
                call.respond(HttpStatusCode.OK, telemetryService.recordBatch(req))
            }
        }
    }
}
