package com.kipos.backend.onboarding

import com.kipos.backend.db.BackendDatabase
import com.kipos.shared.model.OnboardingStepStatus
import com.kipos.shared.protocol.OnboardingStatusResponse
import com.kipos.shared.protocol.OnboardingStepDto
import com.kipos.shared.protocol.UpdateOnboardingStepRequest

class MerchantOnboardingService(
    private val db: BackendDatabase,
    private val defaultIntegratorName: String,
) {
    suspend fun getStatus(merchantId: String): OnboardingStatusResponse {
        db.seedOnboardingStepsIfAbsent(merchantId, defaultChecklist())
        val steps = db.getOnboardingSteps(merchantId)
        val integrator = db.findIntegratorNameForMerchant(merchantId) ?: defaultIntegratorName
        return OnboardingStatusResponse(
            merchantId = merchantId,
            overallStatus = computeOverallStatus(steps),
            integratorName = integrator,
            steps = steps,
        )
    }

    suspend fun updateStep(
        merchantId: String,
        request: UpdateOnboardingStepRequest,
    ): OnboardingStatusResponse {
        db.seedOnboardingStepsIfAbsent(merchantId, defaultChecklist())
        val found = db.updateOnboardingStep(
            merchantId = merchantId,
            stepKey = request.stepKey,
            status = request.status,
            notes = request.notes,
        )
        if (!found) {
            throw IllegalArgumentException("Unknown onboarding stepKey '${request.stepKey}' for merchant $merchantId")
        }
        return getStatus(merchantId)
    }

    private fun computeOverallStatus(steps: List<OnboardingStepDto>): OnboardingStepStatus = when {
        steps.isNotEmpty() && steps.all { it.status == OnboardingStepStatus.COMPLETED } ->
            OnboardingStepStatus.COMPLETED
        steps.any { it.status != OnboardingStepStatus.NOT_STARTED } ->
            OnboardingStepStatus.IN_PROGRESS
        else -> OnboardingStepStatus.NOT_STARTED
    }

    companion object {
        fun defaultChecklist(): List<OnboardingStepDto> = listOf(
            OnboardingStepDto(
                stepKey = "KRA_SANDBOX_REGISTRATION",
                title = "1. KRA eTIMS Sandbox Account & Integrator Application",
                description = "Register taxpayer/integrator account on KRA eTIMS Sandbox portal and submit service request.",
                status = OnboardingStepStatus.NOT_STARTED,
            ),
            OnboardingStepDto(
                stepKey = "INTEGRATOR_NAMING_DECLARATION",
                title = "2. Merchant Integrator Naming Declaration",
                description = "Merchant logs into eTIMS portal and nominates integrator (Kipos Systems Ltd) for VSCU/OSCU.",
                status = OnboardingStepStatus.NOT_STARTED,
            ),
            OnboardingStepDto(
                stepKey = "VSCU_OSCU_DEVICE_INIT",
                title = "3. Device Initialization (selectInitOsdcInfo)",
                description = "Initialize branch device serial and verify CMC key / VSCU sidecar endpoint.",
                status = OnboardingStepStatus.NOT_STARTED,
            ),
            OnboardingStepDto(
                stepKey = "CODE_LIST_AND_ITEMS_SYNC",
                title = "4. KRA Code List & Item Classification Sync",
                description = "Sync UNIT, PACKAGING, TAX_TYPE, ITEM_CLASS codes and register initial SKU catalog via saveItem.",
                status = OnboardingStepStatus.NOT_STARTED,
            ),
            OnboardingStepDto(
                stepKey = "TEST_SALES_AND_CREDIT_NOTES",
                title = "5. Test Normal Sales & Credit Note Refunds",
                description = "Verify NS/NR payloads, HALF_UP VAT rounding, and orgInvcNo credit-note linkage on sandbox.",
                status = OnboardingStepStatus.NOT_STARTED,
            ),
            OnboardingStepDto(
                stepKey = "KRA_UAT_INTERIM_APPROVAL",
                title = "6. KRA UAT & Interim Certification Approval",
                description = "Complete KRA UAT sign-off and obtain interim/full certification letter.",
                status = OnboardingStepStatus.NOT_STARTED,
            ),
            OnboardingStepDto(
                stepKey = "PRODUCTION_CMC_ISSUANCE",
                title = "7. Production CMC Key & Live Go-Live",
                description = "Activate production CMC credentials and confirm live receipt QR verification.",
                status = OnboardingStepStatus.NOT_STARTED,
            ),
        )
    }
}
