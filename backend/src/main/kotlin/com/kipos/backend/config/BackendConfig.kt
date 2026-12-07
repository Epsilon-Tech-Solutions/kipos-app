package com.kipos.backend.config

import com.kipos.shared.model.FiscalMode
import io.ktor.server.config.ApplicationConfig

data class BootstrapMerchantDeviceConfig(
    val enabled: Boolean = true,
    val merchantId: String = "merchant-demo-001",
    val branchId: String = "00",
    val kraPin: String = "P051234567X",
    val businessName: String = "Mama Mboga Kiosk Ltd",
    val branchName: String = "Main Kiosk",
    val deviceId: String = "device-demo-001",
    val deviceToken: String = "kipos-dev-token-001",
    val deviceSerial: String = "POS-DEMO-001",
    val vscuBaseUrl: String? = null,
    val hmacSecret: String? = null,
)

data class BackendConfig(
    val databasePath: String = "kipos-backend.db",
    val fiscalMode: FiscalMode = FiscalMode.SIMULATOR,
    val vscuBaseUrl: String = "http://localhost:8088/vscu",
    val oscuBaseUrl: String = "https://etims-api-sbx.kra.go.ke/etims-api",
    val oscuCmcKey: String = "sandbox-cmc-key",
    val darajaBaseUrl: String = "https://sandbox.safaricom.co.ke",
    val darajaCallbackSecret: String = "kipos-daraja-dev-secret",
    val darajaConsumerKey: String = "sandbox-consumer-key",
    val darajaConsumerSecret: String = "sandbox-consumer-secret",
    val darajaShortcode: String = "174379",
    val darajaPasskey: String = "sandbox-passkey",
    val darajaCallbackUrl: String = "https://localhost:8080/api/v1/mpesa/callback",
    val integratorName: String = "Kipos Systems Ltd",
    val bootstrap: BootstrapMerchantDeviceConfig = BootstrapMerchantDeviceConfig(),
) {
    companion object {
        fun fromApplicationConfig(config: ApplicationConfig): BackendConfig {
            val kipos = config.config("kipos")
            val bootstrapCfg = kipos.config("bootstrap")
            val fiscalModeRaw = kipos.propertyOrNull("fiscalMode")?.getString()?.uppercase() ?: "SIMULATOR"
            val fiscalMode = FiscalMode.valueOf(fiscalModeRaw)

            return BackendConfig(
                databasePath = kipos.propertyOrNull("databasePath")?.getString() ?: "kipos-backend.db",
                fiscalMode = fiscalMode,
                vscuBaseUrl = kipos.propertyOrNull("vscuBaseUrl")?.getString() ?: "http://localhost:8088/vscu",
                oscuBaseUrl = kipos.propertyOrNull("oscuBaseUrl")?.getString() ?: "https://etims-api-sbx.kra.go.ke/etims-api",
                oscuCmcKey = kipos.propertyOrNull("oscuCmcKey")?.getString() ?: "sandbox-cmc-key",
                darajaBaseUrl = kipos.propertyOrNull("darajaBaseUrl")?.getString() ?: "https://sandbox.safaricom.co.ke",
                darajaCallbackSecret = kipos.propertyOrNull("darajaCallbackSecret")?.getString() ?: "kipos-daraja-dev-secret",
                darajaConsumerKey = kipos.propertyOrNull("darajaConsumerKey")?.getString() ?: "sandbox-consumer-key",
                darajaConsumerSecret = kipos.propertyOrNull("darajaConsumerSecret")?.getString() ?: "sandbox-consumer-secret",
                darajaShortcode = kipos.propertyOrNull("darajaShortcode")?.getString() ?: "174379",
                darajaPasskey = kipos.propertyOrNull("darajaPasskey")?.getString() ?: "sandbox-passkey",
                darajaCallbackUrl = kipos.propertyOrNull("darajaCallbackUrl")?.getString() ?: "https://localhost:8080/api/v1/mpesa/callback",
                integratorName = kipos.propertyOrNull("integratorName")?.getString() ?: "Kipos Systems Ltd",
                bootstrap = BootstrapMerchantDeviceConfig(
                    enabled = bootstrapCfg.propertyOrNull("enabled")?.getString()?.toBooleanStrictOrNull() ?: true,
                    merchantId = bootstrapCfg.propertyOrNull("merchantId")?.getString() ?: "merchant-demo-001",
                    branchId = bootstrapCfg.propertyOrNull("branchId")?.getString() ?: "00",
                    kraPin = bootstrapCfg.propertyOrNull("kraPin")?.getString() ?: "P051234567X",
                    businessName = bootstrapCfg.propertyOrNull("businessName")?.getString() ?: "Mama Mboga Kiosk Ltd",
                    branchName = bootstrapCfg.propertyOrNull("branchName")?.getString() ?: "Main Kiosk",
                    deviceId = bootstrapCfg.propertyOrNull("deviceId")?.getString() ?: "device-demo-001",
                    deviceToken = bootstrapCfg.propertyOrNull("deviceToken")?.getString() ?: "kipos-dev-token-001",
                    deviceSerial = bootstrapCfg.propertyOrNull("deviceSerial")?.getString() ?: "POS-DEMO-001",
                    vscuBaseUrl = bootstrapCfg.propertyOrNull("vscuBaseUrl")?.getString(),
                    hmacSecret = bootstrapCfg.propertyOrNull("hmacSecret")?.getString(),
                ),
            )
        }

        fun forInMemoryTest(
            fiscalMode: FiscalMode = FiscalMode.SIMULATOR,
            darajaCallbackSecret: String = "test-daraja-secret",
            bootstrap: BootstrapMerchantDeviceConfig = BootstrapMerchantDeviceConfig(),
        ): BackendConfig = BackendConfig(
            databasePath = ":memory:",
            fiscalMode = fiscalMode,
            darajaCallbackSecret = darajaCallbackSecret,
            bootstrap = bootstrap,
        )
    }
}
