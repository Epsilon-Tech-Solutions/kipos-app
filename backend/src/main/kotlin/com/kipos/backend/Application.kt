package com.kipos.backend

import com.kipos.backend.config.BackendConfig
import com.kipos.backend.db.BackendDatabase
import com.kipos.backend.fiscal.KraFiscalGateway
import com.kipos.backend.fiscal.KraSandboxSimulator
import com.kipos.backend.fiscal.OscuGatewayAdapter
import com.kipos.backend.fiscal.VscuGatewayAdapter
import com.kipos.backend.mpesa.DarajaClient
import com.kipos.backend.mpesa.DarajaHttpClient
import com.kipos.backend.mpesa.DarajaSandboxSimulator
import com.kipos.backend.mpesa.InvalidCallbackSecretException
import com.kipos.backend.mpesa.MpesaNotFoundException
import com.kipos.backend.mpesa.MpesaReconciliationService
import com.kipos.backend.onboarding.MerchantOnboardingService
import com.kipos.backend.routes.ForbiddenTenantException
import com.kipos.backend.routes.UnauthorizedException
import com.kipos.backend.routes.registerApiRoutes
import com.kipos.backend.stock.KraStockSyncService
import com.kipos.backend.sync.BranchInvoiceSerializer
import com.kipos.backend.sync.ChainAuditService
import com.kipos.backend.sync.IdempotentSyncService
import com.kipos.backend.telemetry.TelemetryService
import com.kipos.shared.model.FiscalMode
import com.kipos.shared.protocol.ApiErrorResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.JsonConvertException
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.netty.EngineMain
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.event.Level
import java.time.Clock

val KiposJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

data class BackendContainer(
    val config: BackendConfig,
    val db: BackendDatabase,
    val kraGateway: KraFiscalGateway,
    val darajaClient: DarajaClient,
    val branchInvoiceSerializer: BranchInvoiceSerializer,
    val chainAuditService: ChainAuditService,
    val idempotentSyncService: IdempotentSyncService,
    val stockSyncService: KraStockSyncService,
    val mpesaService: MpesaReconciliationService,
    val onboardingService: MerchantOnboardingService,
    val telemetryService: TelemetryService,
    val httpClient: HttpClient? = null,
) : AutoCloseable {
    override fun close() {
        runCatching { branchInvoiceSerializer.close() }
        runCatching { db.close() }
        runCatching { httpClient?.close() }
    }
}

fun main(args: Array<String>) {
    EngineMain.main(args)
}

fun Application.module() {
    val config = BackendConfig.fromApplicationConfig(environment.config)
    configureKiposBackend(config = config)
}

fun Application.configureKiposBackend(
    config: BackendConfig,
    kraGatewayOverride: KraFiscalGateway? = null,
    darajaClientOverride: DarajaClient? = null,
    clock: Clock = Clock.systemUTC(),
): BackendContainer {
    val db = BackendDatabase(config.databasePath, clock)
    runBlocking {
        db.bootstrapDefaults(config.bootstrap, config.integratorName)
    }

    val needsHttpClient = (kraGatewayOverride == null && config.fiscalMode != FiscalMode.SIMULATOR) ||
        (darajaClientOverride == null && config.fiscalMode != FiscalMode.SIMULATOR)
    val httpClient = if (needsHttpClient) {
        HttpClient(CIO) {
            install(ClientContentNegotiation) {
                json(KiposJson)
            }
        }
    } else {
        null
    }

    val kraGateway: KraFiscalGateway = kraGatewayOverride ?: when (config.fiscalMode) {
        FiscalMode.SIMULATOR -> KraSandboxSimulator(clock)
        FiscalMode.VSCU -> VscuGatewayAdapter(requireNotNull(httpClient), config.vscuBaseUrl)
        FiscalMode.OSCU -> OscuGatewayAdapter(requireNotNull(httpClient), config.oscuBaseUrl, config.oscuCmcKey)
    }

    val darajaClient: DarajaClient = darajaClientOverride ?: when (config.fiscalMode) {
        FiscalMode.SIMULATOR -> DarajaSandboxSimulator()
        FiscalMode.VSCU, FiscalMode.OSCU -> DarajaHttpClient(
            httpClient = requireNotNull(httpClient),
            baseUrl = config.darajaBaseUrl,
            consumerKey = config.darajaConsumerKey,
            consumerSecret = config.darajaConsumerSecret,
            shortcode = config.darajaShortcode,
            passkey = config.darajaPasskey,
            clock = clock,
        )
    }

    val branchInvoiceSerializer = BranchInvoiceSerializer(db, kraGateway)
    val chainAuditService = ChainAuditService(db)
    val idempotentSyncService = IdempotentSyncService(db, chainAuditService, branchInvoiceSerializer, clock)
    val stockSyncService = KraStockSyncService(db, kraGateway, clock)
    val mpesaService = MpesaReconciliationService(
        db = db,
        darajaClient = darajaClient,
        callbackSecret = config.darajaCallbackSecret,
        defaultCallbackUrl = config.darajaCallbackUrl,
        clock = clock,
    )
    val onboardingService = MerchantOnboardingService(db, config.integratorName)
    val telemetryService = TelemetryService(db, clock)

    val container = BackendContainer(
        config = config,
        db = db,
        kraGateway = kraGateway,
        darajaClient = darajaClient,
        branchInvoiceSerializer = branchInvoiceSerializer,
        chainAuditService = chainAuditService,
        idempotentSyncService = idempotentSyncService,
        stockSyncService = stockSyncService,
        mpesaService = mpesaService,
        onboardingService = onboardingService,
        telemetryService = telemetryService,
        httpClient = httpClient,
    )

    install(ContentNegotiation) {
        json(KiposJson)
    }

    install(CallLogging) {
        level = Level.INFO
    }

    install(StatusPages) {
        exception<UnauthorizedException> { call, cause ->
            call.respond(
                HttpStatusCode.Unauthorized,
                ApiErrorResponse("UNAUTHORIZED", cause.message ?: "Unauthorized"),
            )
        }
        exception<InvalidCallbackSecretException> { call, cause ->
            call.respond(
                HttpStatusCode.Unauthorized,
                ApiErrorResponse("INVALID_CALLBACK_SECRET", cause.message ?: "Invalid callback secret"),
            )
        }
        exception<ForbiddenTenantException> { call, cause ->
            call.respond(
                HttpStatusCode.Forbidden,
                ApiErrorResponse("FORBIDDEN_TENANT_MISMATCH", cause.message ?: "Forbidden"),
            )
        }
        exception<MpesaNotFoundException> { call, cause ->
            call.respond(
                HttpStatusCode.NotFound,
                ApiErrorResponse("NOT_FOUND", cause.message ?: "Resource not found"),
            )
        }
        exception<IllegalArgumentException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiErrorResponse("BAD_REQUEST", cause.message ?: "Invalid request"),
            )
        }
        exception<BadRequestException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiErrorResponse("INVALID_JSON", cause.cause?.message ?: cause.message ?: "Malformed JSON payload"),
            )
        }
        exception<JsonConvertException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiErrorResponse("INVALID_JSON", cause.message ?: "Malformed JSON payload"),
            )
        }
        exception<SerializationException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiErrorResponse("INVALID_JSON", cause.message ?: "Malformed JSON payload"),
            )
        }
        exception<Throwable> { call, cause ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ApiErrorResponse("INTERNAL_ERROR", cause.message ?: "Internal server error"),
            )
        }
    }

    routing {
        registerApiRoutes(
            db = db,
            kraGateway = kraGateway,
            idempotentSyncService = idempotentSyncService,
            stockSyncService = stockSyncService,
            mpesaService = mpesaService,
            onboardingService = onboardingService,
            telemetryService = telemetryService,
            clock = clock,
        )
    }

    monitor.subscribe(ApplicationStopped) {
        container.close()
    }

    return container
}
