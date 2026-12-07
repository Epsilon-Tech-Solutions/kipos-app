package com.kipos.backend.routes

import com.kipos.backend.db.BackendDatabase
import com.kipos.shared.protocol.ApiErrorResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.util.AttributeKey

data class DevicePrincipal(
    val deviceId: String,
    val merchantId: String,
    val branchId: String,
)

class UnauthorizedException(message: String) : RuntimeException(message)

class ForbiddenTenantException(message: String) : RuntimeException(message)

private val DevicePrincipalKey = AttributeKey<DevicePrincipal>("DevicePrincipal")

fun ApplicationCall.devicePrincipal(): DevicePrincipal =
    attributes.getOrNull(DevicePrincipalKey)
        ?: throw UnauthorizedException("Missing authenticated device principal")

fun DevicePrincipal.assertMatchesTenant(
    merchantId: String,
    branchId: String? = null,
    deviceId: String? = null,
) {
    if (this.merchantId != merchantId) {
        throw ForbiddenTenantException("Token merchantId '${this.merchantId}' does not match '$merchantId'")
    }
    if (branchId != null && this.branchId != branchId) {
        throw ForbiddenTenantException("Token branchId '${this.branchId}' does not match '$branchId'")
    }
    if (deviceId != null && this.deviceId != deviceId) {
        throw ForbiddenTenantException("Token deviceId '${this.deviceId}' does not match '$deviceId'")
    }
}

class DeviceBearerAuthConfig {
    lateinit var db: BackendDatabase
}

val DeviceBearerAuthPlugin = createRouteScopedPlugin(
    name = "DeviceBearerAuth",
    createConfiguration = ::DeviceBearerAuthConfig,
) {
    val database = pluginConfig.db
    onCall { call ->
        val authHeader = call.request.headers[HttpHeaders.Authorization]
        val token = authHeader
            ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (token == null) {
            call.respond(
                HttpStatusCode.Unauthorized,
                ApiErrorResponse(
                    code = "UNAUTHORIZED",
                    message = "Missing or malformed Authorization: Bearer token",
                ),
            )
            return@onCall
        }

        val device = database.findDeviceByToken(token)
        if (device == null || !device.active) {
            call.respond(
                HttpStatusCode.Unauthorized,
                ApiErrorResponse(
                    code = "UNAUTHORIZED",
                    message = "Invalid or inactive device bearer token",
                ),
            )
            return@onCall
        }

        call.attributes.put(
            DevicePrincipalKey,
            DevicePrincipal(
                deviceId = device.deviceId,
                merchantId = device.merchantId,
                branchId = device.branchId,
            ),
        )
    }
}

fun Route.authenticatedDevice(
    db: BackendDatabase,
    build: Route.() -> Unit,
): Route {
    val authRoute = createChild(object : RouteSelector() {
        override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) =
            RouteSelectorEvaluation.Transparent
    })
    authRoute.install(DeviceBearerAuthPlugin) {
        this.db = db
    }
    authRoute.build()
    return authRoute
}
