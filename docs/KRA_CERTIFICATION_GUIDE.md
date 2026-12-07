# KRA eTIMS Certification & Production Cutover Guide

**Applies to:** Kipos Offline-First POS (`:shared`, `:backend`, `:android-app`)  
**Source of Truth:** `README.md` (§§2, 6, 7, 8) and `backend/src/main/kotlin/com/kipos/backend/`

> **Important:** All automated builds and tests in this repository currently run against in-process deterministic simulators (`KraSandboxSimulator` and `DarajaSandboxSimulator`). Nothing in this codebase claims KRA certification or production fiscal validity until you complete KRA sandbox integration, UAT, and receive KRA's interim/full approval certificate.

---

## 1. KRA eTIMS Reality & Non-Negotiable Constraints (`README.md` §2)

1. **No client-side fiscal signing:** KRA's Virtual Sales Control Unit (**VSCU**) is distributed strictly as a proprietary **Java 16+ JAR** deployed on a server after KRA approval. Android devices cannot run the VSCU JAR, and app-level cryptographic signatures (including Kipos's Android Keystore HMAC-SHA256 audit chain) have **zero fiscal validity**—the HMAC chain exists purely for local tamper detection.
2. **Fiscal data originates from KRA:** Official receipt numbers (`curRcptNo`), invoice numbers (`invcNo`), Control Unit / MRC serials (`mrcNo`), internal data (`intrlData`), receipt signatures (`rcptSign`), and QR verification URLs (`qrCodeUrl`) originate exclusively from KRA's VSCU JAR or OSCU API.
3. **Offline-first reduces downtime; it does not eliminate fiscal dependency:**
   - **Pattern A (`PATTERN_A_VSCU`, primary):** Android POS records sales offline into encrypted SQLCipher storage and queues them in `etims_sync_queue`. When connectivity returns, `:android-app` syncs to `:backend`, which calls the hosted VSCU JAR and returns fiscal metadata. Provisional receipts printed before sync **must** display `"PROVISIONAL RECEIPT — PENDING KRA eTIMS SYNC"` and must never render fake QR codes or CU serials (`EscPosReceiptBuilder`).
   - **Pattern B (`PATTERN_B_OSCU`, online-only):** `:backend` (or direct integration) proxies directly to KRA's cloud-hosted OSCU API (`OscuGatewayAdapter`). Every invoice requires live internet connectivity; offline checkout is blocked when configured for online-only OSCU.
   - **Pattern C (Shop-local VSCU — future option, not in current spec):** A mini PC / ARM Linux box inside the shop hosts the VSCU JAR over local Wi-Fi, preserving offline fiscal signing at the cost of extra shop hardware.

---

## 2. Pattern A (VSCU) vs Pattern B (OSCU) Hosting & Cost Model

| Dimension | Pattern A — VSCU (`VscuGatewayAdapter`) | Pattern B — OSCU (`OscuGatewayAdapter`) |
|---|---|---|
| **Runtime requirement** | KRA proprietary Java 16+ VSCU JAR running as a sidecar HTTP service alongside `:backend` | Cloud HTTP REST API hosted by KRA (`etims-api-sbx.kra.go.ke` / prod) |
| **Offline POS selling** | Supported up to configurable `maxOfflineWindowHours` (default `24h`, enforced by `ClockPolicy`); fiscalized on sync | Not supported for real-time fiscal receipts; requires internet per invoice |
| **Auth / Headers** | `tin`, `bhfId` sent to local/sidecar VSCU URL (`vscuBaseUrl`) | `tin`, `bhfId`, `cmcKey` (`oscuCmcKey`) sent to KRA OSCU endpoint |
| **Hosting & Per-PIN scaling (`README.md` §5, §7 #3)** | VSCU initialization (`selectInitOsdcInfo`) is bound per taxpayer PIN and branch (`bhfId`). Confirm with KRA whether a single JAR instance can serve multiple PINs or requires isolated processes/containers per PIN/branch. `BackendDatabase` supports **per-merchant/branch `vscu_base_url` overrides** (`backend_merchants.vscu_base_url`) with fallback to `kipos.vscuBaseUrl` so multi-tenant or per-PIN sidecars work without code changes. | Centrally hosted by KRA; `:backend` stores per-merchant credentials (`kraPin`, `branchId`, `cmcKey`) without per-merchant JVM sidecars. |

---

## 3. Sandbox Signup & KRA Certification SOP (`README.md` §§6, 8)

Follow this sequence **before** onboarding live merchants (KRA review timelines are external):

1. **Create a KRA eTIMS Sandbox Account:**
   - Register at the KRA eTIMS Sandbox portal: **`https://etims-sbx.kra.go.ke`**
   - Review the official KRA documentation (`README.md` §8):
     - *VSCU Specification v2.0:* `https://www.kra.go.ke/images/publications/VSCU_Specification_Document_v2.0.pdf`
     - *OSCU/VSCU Step-by-Step Sign-Up Guide:* `https://www.kra.go.ke/images/publications/OSCU_VSCU_Step-by-Step_Guide-on-how-to-sign-up.pdf`
     - *eTIMS Certification Requirements:* `https://etims.kra.go.ke/main/signup/indexLearnMore`
     - *eTIMS Confirmation Document:* `https://www.kra.go.ke/images/publications/eTIMS-confirmation-document.pdf`
     - *KRA eTIMS FAQ:* `https://www.kra.go.ke/helping-tax-payers/faqs/learn-about-etims`
2. **Submit Integrator / Self-Integrator Application:**
   - Decide whether Kipos is certifying as a **Third-Party Software Vendor (Integrator)** or **Self-Integrator**.
   - Obtain sandbox taxpayer credentials (`TIN` / `kraPin`, `bhfId`, sandbox `cmcKey` for OSCU or sandbox VSCU JAR + initialization credentials).
   - Send KRA eTIMS Operations the formal clarification questions listed in Section 5 below (especially **Open Question #1** on unsigned provisional till receipts during offline periods).
3. **Sandbox Integration & UAT Verification:**
   - Initialize the branch device (`selectInitOsdcInfo`) and pull live code lists (`selectCodeList`, `selectItemClsList`) via `GET /api/v1/codes?refresh=true`.
   - Register test items (`POST /api/v1/items/register` -> `saveItem` / `saveItems`).
   - Verify normal sales (`salesTyCd="N"`, `rcptTyCd="S"`), credit notes/refunds (`rcptTyCd="R"` with valid `orgInvcNo`), stock movements (`POST /api/v1/sync/stock-movements` -> `insertStockIO`), and VAT rounding (`PER_LINE_HALF_UP` vs `PER_INVOICE_HALF_UP` in `TaxCalculator`).
   - Print physical receipts and scan the generated KRA QR URL to confirm it resolves cleanly on `etims-sbx.kra.go.ke`.
4. **KRA Technical & Administrative Review -> Interim Approval Certificate:**
   - Submit test evidence, architecture diagrams, and UAT logs to KRA for technical and administrative review.
   - Upon passing review, KRA issues an **Interim Approval Certificate** (and subsequently full vendor/integrator listing on the eTIMS portal).
5. **Production Rollout & Merchant Integrator-Naming Flow:**
   - Each merchant taxpayer logs into their own **production KRA eTIMS portal**, submits an eTIMS application, and **explicitly nominates the certified integrator** (configured in `kipos.integratorName`, default `"Kipos Systems Ltd"`).
   - Once KRA approves that merchant's integrator nomination, KRA issues the merchant's production `bhfId` / `cmcKey` (OSCU) or authorizes VSCU JAR initialization for that merchant's PIN and branch.

---

## 4. Merchant Onboarding Checklist Tracker (Implemented in `:backend`)

`MerchantOnboardingService` exposes a 7-step per-merchant compliance tracker via:
- `GET /api/v1/onboarding/{merchantId}`
- `PUT /api/v1/onboarding/{merchantId}/step`

| Step Key (`stepKey`) | Description |
|---|---|
| `KRA_SANDBOX_REGISTRATION` | Register taxpayer/integrator account on `etims-sbx.kra.go.ke` and submit service request. |
| `INTEGRATOR_NAMING_DECLARATION` | Merchant logs into KRA eTIMS portal and nominates the certified integrator (`integratorName`). |
| `VSCU_OSCU_DEVICE_INIT` | Initialize branch device serial (`selectInitOsdcInfo`) and verify `cmcKey` or VSCU sidecar URL. |
| `CODE_LIST_AND_ITEMS_SYNC` | Refresh `UNIT`, `PACKAGING`, `TAX_TYPE`, `ITEM_TYPE`, `ORIGIN_COUNTRY`, `ITEM_CLASS` and register SKUs (`saveItem`). |
| `TEST_SALES_AND_CREDIT_NOTES` | Verify `NS`/`NR` payloads, `HALF_UP` VAT rounding, and `orgInvcNo` credit-note linkage. |
| `KRA_UAT_INTERIM_APPROVAL` | Complete KRA UAT sign-off and record interim/full certification certificate details. |
| `PRODUCTION_CMC_ISSUANCE` | Activate production credentials and verify live QR receipt scanning. |

Each step transitions across `NOT_STARTED -> IN_PROGRESS -> COMPLETED`, and `overallStatus` automatically computes `COMPLETED` only when all 7 steps are marked `COMPLETED`.

---

## 5. Open Questions Requiring Official KRA Confirmation (`README.md` §7)

Keep these tracked until KRA eTIMS Operations or the official VSCU/OSCU specification confirms them in writing:

| # | Question | Who Answers | Blocks | Current Implementation Behavior |
|---|---|---|---|---|
| 1 | Does KRA accept an unsigned provisional receipt at the till when offline? | KRA eTIMS operations | Pattern A vs C | `EscPosReceiptBuilder` prints `"PROVISIONAL RECEIPT — PENDING KRA eTIMS SYNC"` with no fake QR/CU serial until synced. |
| 2 | What is the maximum offline window? (A third-party vendor advertises 24h; not a KRA figure.) | VSCU spec / KRA | Offline-block logic | `ClockPolicy` enforces configurable `maxOfflineWindowHours` (default `24h` in `merchant_config`). |
| 3 | Can one VSCU JAR serve several PINs or branches? | VSCU spec / KRA | Hosting cost, pricing | `BackendDatabase` supports per-merchant/branch `vscu_base_url` overrides alongside global `kipos.vscuBaseUrl`. |
| 4 | Exact receipt type and sale type codes | OSCU/VSCU spec | Schema v3 | `SaleType` (`N, C, T, P`) and `ReceiptType` (`S, R`) stored separately and mapped via `toKraCombinedReceiptCode()`. |
| 5 | Required item registration fields and code lists | OSCU/VSCU spec | Item table | `items` stores `kra_item_code`, `item_type_code`, `item_class_code` (`^[0-9]{8,10}$`), `origin_country_code`, `packaging_unit_code`, `quantity_unit_code`; `GET /api/v1/codes?refresh=true` pulls from gateway. |
| 6 | Rounding rule KRA validates against | OSCU/VSCU spec | Tax calculation | `TaxCalculator` defaults to `PER_LINE_HALF_UP` and supports `PER_INVOICE_HALF_UP` via `merchant_config.tax_rounding_mode`. |
| 7 | Which merchants actually need this vs KRA's free mobile app (under KES 5M turnover)? | Customer interviews | Product positioning | Requires field interviews with 5–10 real kiosk owners. |

---

## 6. Switching `:backend` from `SIMULATOR` to `VSCU` or `OSCU`

`Application.kt` wires `KraFiscalGateway` and `DarajaClient` from `BackendConfig` (`backend/src/main/resources/application.conf`), which reads environment variable overrides:

### 6.1 Fiscal Mode Configuration

```properties
# Choices: SIMULATOR (default), VSCU (Pattern A), OSCU (Pattern B)
export KIPOS_FISCAL_MODE=VSCU

# Pattern A (VSCU sidecar Java 16+ JAR HTTP endpoint)
export KIPOS_VSCU_BASE_URL="http://127.0.0.1:8088/vscu"

# Pattern B (KRA OSCU Sandbox -> Production)
# Sandbox:    https://etims-api-sbx.kra.go.ke/etims-api
# Production: https://etims-api.kra.go.ke/etims-api   (verify exact KRA prod base URL in portal)
export KIPOS_OSCU_BASE_URL="https://etims-api-sbx.kra.go.ke/etims-api"
export KIPOS_OSCU_CMC_KEY="<issued-cmc-key>"

# Integrator name shown in onboarding responses
export KIPOS_INTEGRATOR_NAME="Kipos Systems Ltd"

# Production SQLite DB path (do NOT use :memory: in production)
export KIPOS_DB_PATH="/var/lib/kipos/kipos-backend.db"
export KIPOS_BOOTSTRAP_ENABLED=false
```

- When `KIPOS_FISCAL_MODE=VSCU`, `Application.kt` instantiates `VscuGatewayAdapter` (calling `/trnsSales/saveSales`, `/items/saveItems`, `/stock/saveStockItems`, `/code/selectCodes` on the merchant's `vscu_base_url` or `KIPOS_VSCU_BASE_URL`).
- When `KIPOS_FISCAL_MODE=OSCU`, `Application.kt` instantiates `OscuGatewayAdapter` (calling `/saveTrnsSalesOsdc`, `/saveItem`, `/insertStockIO`, `/selectCodeList` with `tin`, `bhfId`, and `cmcKey` headers).
- **Important:** When `KIPOS_FISCAL_MODE` is `VSCU` or `OSCU`, `Application.kt` also switches `DarajaClient` from `DarajaSandboxSimulator` to `DarajaHttpClient`. Ensure all Daraja variables below are set before switching out of `SIMULATOR`.

### 6.2 Safaricom Daraja (M-Pesa) Sandbox & Production Configuration

`DarajaHttpClient` uses OAuth2 (`GET /oauth/v1/generate?grant_type=client_credentials`), Lipa Na M-Pesa Online STK Push (`POST /mpesa/stkpush/v1/processrequest`), and STK Query (`POST /mpesa/stkpushquery/v1/query`), with Eat (`Africa/Nairobi`) `yyyyMMddHHmmss` timestamps.

```properties
# Sandbox:    https://sandbox.safaricom.co.ke
# Production: https://api.safaricom.co.ke
export KIPOS_DARAJA_BASE_URL="https://sandbox.safaricom.co.ke"
export KIPOS_DARAJA_CONSUMER_KEY="<daraja-consumer-key>"
export KIPOS_DARAJA_CONSUMER_SECRET="<daraja-consumer-secret>"
export KIPOS_DARAJA_SHORTCODE="<paybill-or-till-shortcode>"
export KIPOS_DARAJA_PASSKEY="<lipa-na-mpesa-passkey>"

# Must be a publicly reachable HTTPS URL routed to POST /api/v1/mpesa/callback
# Include your shared secret header / query enforcement via reverse proxy or Daraja config
export KIPOS_DARAJA_CALLBACK_URL="https://api.yourdomain.co.ke/api/v1/mpesa/callback"
export KIPOS_DARAJA_CALLBACK_SECRET="<strong-random-32byte-secret>"
```

**Callback Security Check:** `MpesaReconciliationService.handleCallback` validates `X-Daraja-Callback-Secret` using constant-time `MessageDigest.isEqual` and matches `checkoutRequestId` against an existing `PENDING_STK` row before setting `VERIFIED` or `FAILED`.

### 6.3 TLS Certificate Pinning Policy (`CertificatePinningConfig`)

- `:android-app` pins **only** your Kipos backend hostname via `CertificatePinningConfig.buildCertificatePinner`, requiring **at least two pins** (primary + backup SHA-256 SPKI pins) so cert rotation never locks out POS devices.
- `CertificatePinningConfig` explicitly rejects any `kra.go.ke` or `*.kra.go.ke` hostname—**never** pin KRA or Safaricom domains.
