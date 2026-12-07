# Mobile POS Kiosk App (Kenya, eTIMS) - Project README and Change Tracker

Android offline-first point-of-sale for micro-merchants and kiosks, with KRA eTIMS fiscal invoicing.

**Status:** MVP implemented & verified locally against KRA/Daraja sandbox simulators (`98/98` automated tests passing, debug APK assembled); KRA eTIMS live certification & field pilot pending.
**Last updated:** 2026-12-04

### Project Structure & Build/Verification Quickstart

- **Modules:**
  - `shared/` — Pure Kotlin JVM domain models, integer-cent `TaxCalculator`, `CanonicalSaleSerializer` + `HmacChainVerifier`, `KraDateFormatter` + `ClockPolicy`, `BarcodeNormalizer`, KRA mappers, and REST DTOs.
  - `backend/` — Ktor JVM server (`Application.kt`), SQLite WAL single-writer store, `BranchInvoiceSerializer`, `ChainAuditService`, `IdempotentSyncService`, `KraFiscalGateway` (`VscuGatewayAdapter` / `OscuGatewayAdapter` / `KraSandboxSimulator`), Safaricom Daraja (`DarajaHttpClient` / `DarajaSandboxSimulator`), onboarding checklist, and telemetry.
  - `android-app/` — Kotlin + Jetpack Compose POS (`minSdk 26`, `targetSdk 35`), Room + SQLCipher + Android Keystore (StrongBox->TEE), `ClockIntegrityGuard`, WorkManager + foreground sync, Transsion battery helper, CameraX/ML Kit + BT/USB HID scanner, Bluetooth ESC/POS & digital receipt sharing.
  - `schema/schema.sql` — Authoritative SQLite/SQLCipher v3 reference DDL & immutability triggers.
- **Guides:**
  - [`docs/ANDROID_TOOLCHAIN_SETUP.md`](docs/ANDROID_TOOLCHAIN_SETUP.md) — JDK 17, Android SDK 35, Gradle wrapper, Robolectric JVM seams, and Transsion/ESC-POS testing checklists.
  - [`docs/KRA_CERTIFICATION_GUIDE.md`](docs/KRA_CERTIFICATION_GUIDE.md) — KRA eTIMS sandbox signup, Pattern A/B hosting, certification & integrator-naming SOP, and `SIMULATOR` -> `VSCU`/`OSCU`/Daraja cutover.
- **Verify locally:**
  ```bash
  sqlite3 :memory: < schema/schema.sql
  ./gradlew check :android-app:assembleDebug
  ```

---

## 1. Stack

| Layer | Choice |
|---|---|
| App | Kotlin, Jetpack Compose |
| Scanning | CameraX + ML Kit Barcode Scanning (all formats, restricted list for speed) |
| Local storage | Room + SQLCipher (AES-256), key wrapped by Android Keystore (StrongBox if present, else TEE) |
| Sync | WorkManager with exponential backoff, plus sync on app foreground |
| Backend | Ktor or Spring Boot (JVM, needed anyway for the VSCU JAR) on a Linux VM |
| Fiscal | KRA eTIMS via OSCU or VSCU (see section 2) |

---

## 2. Architecture decisions

### Pattern A - Phone -> your backend (hosts KRA VSCU JAR) -> KRA
- Phone queues sales offline. Server signs and submits when the phone syncs.
- Offline sales get fiscal numbers only after sync.
- **Open risk:** the phone may print a receipt with no KRA signature or QR. Whether KRA accepts this is unconfirmed. See Open Questions.

### Pattern B - Phone -> KRA OSCU directly
- OSCU is hosted by KRA, so the app calls its API.
- Needs internet for every invoice. No offline selling.

### Pattern C - Shop-local VSCU (option, not yet in spec)
- A small box in the shop (mini PC or ARM Linux board) hosts the VSCU JAR. Phones talk to it over shop Wi-Fi.
- Preserves real offline fiscal signing.
- Cost: extra hardware, which weakens the "just a phone" pitch.

### Facts that constrain the design (verified against KRA documents)
- VSCU is a KRA-issued Java JAR (Java 16+) deployed on a local web server after KRA approval. It cannot be reimplemented, and Android cannot run it.
- Fiscal signature, CU number and QR content come from KRA's side. App-level signing has no fiscal value.
- Self-integrators and third-party vendors must pass KRA certification: sandbox development, application, technical and administrative review, interim approval certificate.
- Each merchant names the certified integrator in their own eTIMS application.
- KRA's free mobile app targets small taxpayers under KES 5M turnover, so the product's edge must be inventory, barcode scanning, M-Pesa reconciliation and offline handling, not "we do eTIMS."

---

## 3. Change log

### v0 -> v1 (initial spec review)
Removed or corrected:
- [x] Claim that the app can implement VSCU locally and generate fiscal signatures. Replaced with Pattern A and B.
- [x] Claim of "completely eliminating downtime". Offline-first reduces downtime; it does not remove it.
- [x] Camera scanning as a full hardware scanner replacement. Add Bluetooth/USB scanner support.
- [x] Hashing described as conflict resolution. Hashing detects tampering; conflicts need a defined strategy.
- [x] Missing KRA certification step. Added.

### v1 -> v2 (schema rewrite, already applied)
- [x] Money as integer cents instead of `REAL`
- [x] Quantities as decimals instead of `INTEGER`
- [x] Immutable `stock_movements` ledger instead of mutable `stock_quantity`
- [x] Removed `ON DELETE CASCADE` on fiscal rows
- [x] Added `devices` table and `device_id` on sales
- [x] Added KRA item classification and unit codes
- [x] Added credit note and refund receipt types
- [x] Added `prev_hash` audit chain
- [x] Added dead-letter state to the queue
- [x] Deployment patterns A and B documented
- [x] Roadmap added

### v2 -> v3 (implemented locally & simulator-verified; KRA spec/live certification pending)
- **2026-12-04:** Implemented full multi-module MVP across `shared/`, `backend/`, `android-app/`, `schema/schema.sql`, and `docs/`. Verified locally (`98/98` unit & Ktor E2E simulator tests passing: `:shared` 21/21, `:backend` 24/24, `:android-app` 53/53; `:android-app:lintDebug` 0 errors; `:android-app:assembleDebug` APK built; `sqlite3 :memory: < schema/schema.sql` passed). Note: `sale_type_code`/`receipt_type_code` separation, `tax_rate_basis` removal + `TaxCalculator` (`PER_LINE_HALF_UP`/`PER_INVOICE_HALF_UP`), `items` KRA metadata + `GET /api/v1/codes`, `KraStockSyncService`, and `VscuGatewayAdapter` per-merchant URL overrides are implemented and simulator-tested, while `(verify)` items, live KRA sandbox E2E, and merchant interviews remain unchecked until confirmed against official KRA credentials/spec and field research.
See section 4 for the full checklist.

---

## 4. Schema v3 - outstanding fixes

Items marked **(verify)** depend on KRA's OSCU/VSCU spec. Check the spec before implementing.

- [x] **Timestamps:** `datetime('now','utc')` is wrong. `'now'` is already UTC, and the extra modifier can shift values by 3 hours. Write ISO-8601 UTC from Kotlin, or use `strftime('%Y-%m-%dT%H:%M:%fZ','now')`. Convert to EAT only when building the KRA payload. Avoid `'localtime'` in SQLite on Android.
- [x] **Single source of truth for sync state:** drop `sales.sync_status`, derive it from `etims_sync_queue.queue_status`.
- [ ] **Receipt type codes (verify):** sale type (normal, training, proforma, copy) and receipt type (sale, refund) are separate fields in the spec as I recall. `CS`/`CR` would mean "copy", not "credit note".
- [x] **Refund linkage:** add `original_sale_id` to refunds and credit notes.
- [x] **Real immutability:** move KRA response fields into a separate insert-once `sale_fiscal_results` table. Add `BEFORE UPDATE` and `BEFORE DELETE` triggers that abort on finalized rows. Triggers can be bypassed by a rooted attacker, so the hash chain is the detection layer.
- [x] **Stock quantities:** store integer milli-units (1.500 kg = 1500) so SQL `SUM()` works with no float casts. Define sign convention per `movement_type`.
- [ ] **Tax fields:** remove `tax_rate_basis` redundancy with `tax_type_code`. Snapshot the rate on `sale_items`. Define one rounding rule (per line or per invoice) that matches KRA validation (verify).
- [x] **M-Pesa:** partial unique index on non-null `mpesa_reference`. Add a `payments` table for `MULTIPLE` payment sales.
- [ ] **Item registration (verify):** items need KRA item code, item type and origin country. Pull code lists (units, packaging, classification) from KRA's API instead of hardcoding `'EA'` and `'BA'`. Confirm the "8-digit" classification claim.
- [x] **Audit chain:** add an `entry_hash` column so the next row can chain to it. Keep the HMAC key in Keystore. Send the chain head hash to the server on every sync so a local rewrite is detectable.
- [x] **Constraint:** `UNIQUE(device_id, receipt_sequence)`.
- [x] **Room note:** Room generates its own DDL from entities, so treat `schema.sql` as a design reference, not an executable file.

### Reference snippets for the fixes above

```sql
-- UTC ISO-8601 default (replaces datetime('now','utc'))
created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))

-- Fiscal records cannot be edited or deleted once written
CREATE TRIGGER sales_no_update BEFORE UPDATE ON sales
BEGIN SELECT RAISE(ABORT, 'fiscal record is immutable'); END;

CREATE TRIGGER sales_no_delete BEFORE DELETE ON sales
BEGIN SELECT RAISE(ABORT, 'fiscal record cannot be deleted'); END;

-- KRA response stored once, separately from the sale
CREATE TABLE sale_fiscal_results (
  sale_id          TEXT PRIMARY KEY REFERENCES sales(sale_id),
  etims_rcpt_no    INTEGER,
  etims_cu_serial  TEXT,
  etims_intrl_data TEXT,
  etims_receipt_sign TEXT,
  etims_qr_code_url  TEXT,
  received_at      TEXT NOT NULL
);

-- Multi-payment support
CREATE TABLE payments (
  payment_id TEXT PRIMARY KEY,
  sale_id    TEXT NOT NULL REFERENCES sales(sale_id),
  method     TEXT NOT NULL CHECK (method IN ('CASH','MPESA','CREDIT')),
  amount_cents INTEGER NOT NULL CHECK (amount_cents >= 0),
  mpesa_reference TEXT
);
CREATE UNIQUE INDEX payments_mpesa_ref_unique
  ON payments(mpesa_reference) WHERE mpesa_reference IS NOT NULL;

-- Stock in integer milli-units
-- quantity_milli INTEGER NOT NULL   (1.500 kg => 1500)
```

---

## 5. Improvements beyond the schema

### Fiscal and backend
- [x] **Idempotent submission:** dedupe on `sale_id` server-side. A phone timeout after the server already submitted must not create a duplicate fiscal invoice.
- [x] **Single writer per branch:** serialize each branch's invoices through one queue so invoice numbers stay sequential with no gaps when several phones sync at once.
- [ ] **VSCU hosting model (verify):** check whether one JAR can serve several PINs. VSCU initialization is per PIN and branch, so hosting cost may scale per merchant. This affects pricing.
- [x] **Merchant onboarding flow:** each merchant needs their own KRA approval naming you as certified integrator. Build a checklist and tracker for it.
- [ ] **Stock reporting to KRA (verify):** eTIMS has stock movement and purchase APIs. Plan the mapping from `stock_movements`.
- [x] **Clock integrity:** anchor to server time on every sync, store `device_timestamp` and `server_synced_at`, flag backward clock jumps, and block sales when the offline window is exceeded.

### App
- [x] **External scanner support:** Bluetooth and USB scanners (they act as a keyboard). Camera scanning is slower and conflicts with the queue-speed goal.
- [x] **Scanner tuning:** restrict formats to what the merchant needs, require the same value on 2-3 consecutive frames, and normalize UPC-A vs EAN-13.
- [x] **Items without barcodes:** quick-add buttons and search for loose goods, plus multiple barcodes per item (separate `item_barcodes` table).
- [x] **Receipt delivery:** Bluetooth thermal printer plus digital receipt (SMS or WhatsApp) with the eTIMS QR. Reprint must be marked as a copy.
- [x] **Background sync reliability:** Tecno, Infinix and itel battery managers kill WorkManager jobs. Sync on app open, show a "N sales pending" banner, and guide users to exempt the app from battery optimization.
- [x] **Cashier roles:** `users` table with PIN login, and a cashier ID on every sale.

### Payments
- [x] **M-Pesa (Daraja):** STK push needs internet and a server to receive callbacks. Offline, the cashier can only enter the code manually. Mark such payments "unverified" and reconcile when online.

### Security
- [x] **Pin only your own backend,** with backup pins. Never pin KRA endpoints; their cert rotation would lock users out.
- [x] **Play Integrity API** for rooted or tampered devices. Treat the hash chain as detection, not prevention.
- [x] **StrongBox fallback:** many budget phones lack it. Fall back to TEE-backed keys.

### Quality
- [ ] Test against the KRA sandbox end to end, including rejected invoices and rounding mismatches. *(Note: automated E2E tests pass against in-process `KraSandboxSimulator`; live KRA sandbox verification pending `etims-sbx.kra.go.ke` credentials.)*
- [ ] Interview 5-10 real kiosk owners before building. The "market findings" in the original spec are unsourced.
- [x] Add crash and sync-failure telemetry (privacy-safe) so dead-letter queue growth is visible.

---

## 6. Roadmap (reordered: certification first)

1. **Now:** register on the eTIMS sandbox (`etims-sbx.kra.go.ke`), read the OSCU and VSCU specs, and send KRA the offline-receipt question. KRA review time is outside your control, so start it first.
2. Decide Pattern A, B or C based on KRA's answer.
3. Build the POS core with no fiscal claims: scanning, inventory ledger, offline queue, receipts.
4. Build the backend and integrate with the sandbox VSCU or OSCU.
5. Apply schema v3 fixes (section 4) before any data is stored in production.
6. Submit for KRA certification (interim approval certificate).
7. Pilot with 3-5 merchants, then onboard each merchant with KRA.

---

## 7. Open questions

| # | Question | Who answers | Blocks |
|---|---|---|---|
| 1 | Does KRA accept an unsigned provisional receipt at the till when offline? | KRA eTIMS operations | Pattern A vs C |
| 2 | What is the maximum offline window? (A third-party vendor advertises 24h; not a KRA figure.) | VSCU spec / KRA | Offline-block logic |
| 3 | Can one VSCU JAR serve several PINs or branches? | VSCU spec / KRA | Hosting cost, pricing |
| 4 | Exact receipt type and sale type codes | OSCU/VSCU spec | Schema v3 |
| 5 | Required item registration fields and code lists | OSCU/VSCU spec | Item table |
| 6 | Rounding rule KRA validates against | OSCU/VSCU spec | Tax calculation |
| 7 | Which merchants actually need this vs KRA's free mobile app (under KES 5M turnover)? | Customer interviews | Product positioning |

---

## 8. References

- KRA VSCU Specification v2.0: https://www.kra.go.ke/images/publications/VSCU_Specification_Document_v2.0.pdf
- KRA OSCU/VSCU step-by-step guide: https://www.kra.go.ke/images/publications/OSCU_VSCU_Step-by-Step_Guide-on-how-to-sign-up.pdf
- eTIMS certification requirements: https://etims.kra.go.ke/main/signup/indexLearnMore
- eTIMS confirmation document: https://www.kra.go.ke/images/publications/eTIMS-confirmation-document.pdf
- KRA eTIMS FAQ (free software): https://www.kra.go.ke/helping-tax-payers/faqs/learn-about-etims

---

## 9. How to use this file

Tick items as they are done and add a dated line under section 3 for each change. Keep open questions in section 7 until KRA or the spec answers them, then move the answer into section 2.
