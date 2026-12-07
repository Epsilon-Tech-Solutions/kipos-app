package com.kipos.app.sync

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

enum class OemBatteryFamily(
    val displayName: String,
    val aggressiveBackgroundKill: Boolean,
) {
    TRANSSION("Tecno / Infinix / itel (Transsion)", true),
    XIAOMI("Xiaomi / Redmi / POCO (MIUI/HyperOS)", true),
    OPPO_REALME("OPPO / realme (ColorOS)", true),
    VIVO("vivo (FuntouchOS)", true),
    HUAWEI_HONOR("Huawei / Honor (EMUI/MagicOS)", true),
    ONEPLUS("OnePlus (OxygenOS)", true),
    SAMSUNG("Samsung (One UI)", false),
    GENERIC("Standard Android", false),
}

data class BatteryOptimizationGuidance(
    val oemFamily: OemBatteryFamily,
    val isIgnoringBatteryOptimizations: Boolean,
    val requiresOemAutoStartGuidance: Boolean,
    val headline: String,
    val steps: List<String>,
    val requestIgnoreBatteryOptimizationIntent: Intent?,
    val oemAutoStartIntent: Intent?,
    val appSettingsIntent: Intent,
)

/**
 * Detects Transsion (`TECNO`, `INFINIX`, `ITEL`) and other OEMs with aggressive background-kill
 * policies, checks `PowerManager.isIgnoringBatteryOptimizations`, and constructs safe Intents for
 * battery exemption & OEM auto-start screens.
 */
object BatteryOptimizationHelper {

    private val TRANSSION_TOKENS = setOf("TECNO", "INFINIX", "ITEL", "TRANSSION")
    private val XIAOMI_TOKENS = setOf("XIAOMI", "REDMI", "POCO", "BLACKSHARK")
    private val OPPO_TOKENS = setOf("OPPO", "REALME")
    private val VIVO_TOKENS = setOf("VIVO", "IQOO")
    private val HUAWEI_TOKENS = setOf("HUAWEI", "HONOR")
    private val ONEPLUS_TOKENS = setOf("ONEPLUS")
    private val SAMSUNG_TOKENS = setOf("SAMSUNG")

    fun classifyOem(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): OemBatteryFamily {
        val combined = listOf(manufacturer, brand)
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }

        return when {
            combined.any { token -> TRANSSION_TOKENS.any { token.contains(it) } } ->
                OemBatteryFamily.TRANSSION
            combined.any { token -> XIAOMI_TOKENS.any { token.contains(it) } } ->
                OemBatteryFamily.XIAOMI
            combined.any { token -> OPPO_TOKENS.any { token.contains(it) } } ->
                OemBatteryFamily.OPPO_REALME
            combined.any { token -> VIVO_TOKENS.any { token.contains(it) } } ->
                OemBatteryFamily.VIVO
            combined.any { token -> HUAWEI_TOKENS.any { token.contains(it) } } ->
                OemBatteryFamily.HUAWEI_HONOR
            combined.any { token -> ONEPLUS_TOKENS.any { token.contains(it) } } ->
                OemBatteryFamily.ONEPLUS
            combined.any { token -> SAMSUNG_TOKENS.any { token.contains(it) } } ->
                OemBatteryFamily.SAMSUNG
            else -> OemBatteryFamily.GENERIC
        }
    }

    fun isTranssionDevice(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): Boolean = classifyOem(manufacturer, brand) == OemBatteryFamily.TRANSSION

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return runCatching {
            powerManager.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
    }

    fun buildRequestIgnoreBatteryOptimizationIntent(context: Context): Intent? {
        val packageUri = Uri.parse("package:${context.packageName}")
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (canResolve(context.packageManager, directIntent)) {
            return directIntent
        }

        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (canResolve(context.packageManager, listIntent)) listIntent else null
    }

    fun buildAppDetailsSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun buildOemAutoStartIntent(
        context: Context,
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): Intent? {
        val family = classifyOem(manufacturer, brand)
        val candidates = oemAutoStartComponents(family)
        for (component in candidates) {
            val intent = Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (canResolve(context.packageManager, intent)) {
                return intent
            }
        }
        return null
    }

    fun getGuidance(
        context: Context,
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): BatteryOptimizationGuidance {
        val family = classifyOem(manufacturer, brand)
        val exempted = isIgnoringBatteryOptimizations(context)
        val autoStartIntent = buildOemAutoStartIntent(context, manufacturer, brand)
        val batteryIntent = buildRequestIgnoreBatteryOptimizationIntent(context)
        val appSettingsIntent = buildAppDetailsSettingsIntent(context)

        val steps = buildSteps(family, exempted)
        val headline = when {
            exempted && !family.aggressiveBackgroundKill ->
                "Background sync is unrestricted"
            family == OemBatteryFamily.TRANSSION ->
                "Allow Kipos POS background sync on ${family.displayName}"
            family.aggressiveBackgroundKill ->
                "Disable aggressive battery restrictions on ${family.displayName}"
            else ->
                "Allow unrestricted battery usage for reliable eTIMS sync"
        }

        return BatteryOptimizationGuidance(
            oemFamily = family,
            isIgnoringBatteryOptimizations = exempted,
            requiresOemAutoStartGuidance = family.aggressiveBackgroundKill,
            headline = headline,
            steps = steps,
            requestIgnoreBatteryOptimizationIntent = batteryIntent,
            oemAutoStartIntent = autoStartIntent,
            appSettingsIntent = appSettingsIntent,
        )
    }

    private fun buildSteps(family: OemBatteryFamily, exempted: Boolean): List<String> {
        val list = mutableListOf<String>()
        if (!exempted) {
            list += "Tap 'Allow Background Sync' and choose Allow / Don't optimize for Kipos POS."
        }
        when (family) {
            OemBatteryFamily.TRANSSION -> {
                list += "Open Phone Master (HiOS / XOS / itel) -> App Management / Auto-Start Management and enable Auto-Start for Kipos POS."
                list += "In Settings -> Battery -> App Power Consumption Management, set Kipos POS to 'Not restricted' / 'Unrestricted'."
            }
            OemBatteryFamily.XIAOMI -> {
                list += "Open Security -> Permissions -> Autostart and enable Kipos POS."
                list += "In App Info -> Battery Saver, select 'No restrictions'."
            }
            OemBatteryFamily.OPPO_REALME, OemBatteryFamily.ONEPLUS -> {
                list += "In App Info -> Battery Usage, enable 'Allow background activity' and 'Allow auto-launch'."
            }
            OemBatteryFamily.VIVO -> {
                list += "In iManager / Settings -> Battery -> High background power consumption, allow Kipos POS."
            }
            OemBatteryFamily.HUAWEI_HONOR -> {
                list += "In Phone Manager -> App launch, switch Kipos POS to Manual and enable Auto-launch, Secondary launch, and Run in background."
            }
            OemBatteryFamily.SAMSUNG -> {
                list += "In App Info -> Battery, select 'Unrestricted' so offline receipts sync promptly."
            }
            OemBatteryFamily.GENERIC -> {
                list += "Keep battery optimization set to Unrestricted so offline eTIMS receipts upload promptly."
            }
        }
        return list
    }

    private fun oemAutoStartComponents(family: OemBatteryFamily): List<ComponentName> = when (family) {
        OemBatteryFamily.TRANSSION -> listOf(
            ComponentName(
                "com.transsion.phonemaster",
                "com.cyin.himgr.autostart.AutoStartActivity",
            ),
            ComponentName(
                "com.transsion.phonemaster",
                "com.transsion.phonemaster.MainActivity",
            ),
            ComponentName(
                "com.itel.phonemaster",
                "com.cyin.himgr.autostart.AutoStartActivity",
            ),
            ComponentName(
                "com.transsion.powercenter",
                "com.transsion.powercenter.MainActivity",
            ),
        )
        OemBatteryFamily.XIAOMI -> listOf(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            ),
        )
        OemBatteryFamily.OPPO_REALME, OemBatteryFamily.ONEPLUS -> listOf(
            ComponentName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            ),
            ComponentName(
                "com.oppo.safe",
                "com.oppo.safe.permission.startup.StartupAppListActivity",
            ),
        )
        OemBatteryFamily.VIVO -> listOf(
            ComponentName(
                "com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
            ),
            ComponentName(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            ),
        )
        OemBatteryFamily.HUAWEI_HONOR -> listOf(
            ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            ),
            ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.optimize.process.ProtectActivity",
            ),
        )
        OemBatteryFamily.SAMSUNG, OemBatteryFamily.GENERIC -> emptyList()
    }

    @Suppress("DEPRECATION")
    private fun canResolve(packageManager: PackageManager, intent: Intent): Boolean =
        runCatching {
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
        }.getOrDefault(false)
}
