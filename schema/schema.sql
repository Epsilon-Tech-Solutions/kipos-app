-- =============================================================================
-- Kipos POS - Authoritative SQLite / SQLCipher Schema v3
-- =============================================================================
-- Notes:
-- - All monetary values are integer cents (KES * 100), never REAL/FLOAT.
-- - All stock/sale quantities are integer milli-units (1.500 kg = 1500).
-- - All timestamps are UTC ISO-8601 (strftime('%Y-%m-%dT%H:%M:%fZ','now')).
-- - Fiscal immutability is enforced via BEFORE UPDATE / BEFORE DELETE triggers
--   paired with an application-layer HMAC-SHA256 hash chain (prev_hash -> entry_hash).
-- =============================================================================

PRAGMA foreign_keys = ON;

-- -----------------------------------------------------------------------------
-- 1. Users & Cashier Roles
-- -----------------------------------------------------------------------------
CREATE TABLE users (
    user_id    TEXT PRIMARY KEY NOT NULL,
    merchant_id TEXT NOT NULL,
    branch_id  TEXT NOT NULL,
    full_name  TEXT NOT NULL,
    pin_hash   TEXT NOT NULL,
    pin_salt   TEXT NOT NULL,
    role       TEXT NOT NULL CHECK (role IN ('OWNER', 'MANAGER', 'CASHIER')),
    active     INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1)),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_users_merchant_branch ON users(merchant_id, branch_id);

-- -----------------------------------------------------------------------------
-- 2. Registered POS Devices & Clock / Chain State
-- -----------------------------------------------------------------------------
CREATE TABLE devices (
    device_id               TEXT PRIMARY KEY NOT NULL,
    merchant_id             TEXT NOT NULL,
    branch_id               TEXT NOT NULL,
    device_serial           TEXT NOT NULL,
    cmc_registered          INTEGER NOT NULL DEFAULT 0 CHECK (cmc_registered IN (0, 1)),
    last_receipt_sequence   INTEGER NOT NULL DEFAULT 0 CHECK (last_receipt_sequence >= 0),
    last_chain_hash         TEXT NOT NULL,
    last_server_synced_at   TEXT,
    last_server_monotonic_ms INTEGER,
    last_device_timestamp   TEXT,
    clock_tamper_flagged    INTEGER NOT NULL DEFAULT 0 CHECK (clock_tamper_flagged IN (0, 1)),
    play_integrity_status   TEXT NOT NULL DEFAULT 'UNKNOWN',
    created_at              TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_devices_merchant_branch ON devices(merchant_id, branch_id);

-- -----------------------------------------------------------------------------
-- 3. KRA eTIMS Code Lists (seeded locally & refreshed via GET /api/v1/codes)
-- -----------------------------------------------------------------------------
CREATE TABLE kra_code_lists (
    code_group  TEXT NOT NULL CHECK (code_group IN ('UNIT', 'PACKAGING', 'TAX_TYPE', 'ITEM_TYPE', 'ORIGIN_COUNTRY', 'ITEM_CLASS')),
    code        TEXT NOT NULL,
    name        TEXT NOT NULL,
    description TEXT,
    sort_order  INTEGER NOT NULL DEFAULT 0,
    synced_at   TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    PRIMARY KEY (code_group, code)
);

-- -----------------------------------------------------------------------------
-- 4. Product Catalog (KRA Item Classification & Pricing)
-- -----------------------------------------------------------------------------
CREATE TABLE items (
    item_id             TEXT PRIMARY KEY NOT NULL,
    sku                 TEXT NOT NULL UNIQUE,
    name                TEXT NOT NULL,
    kra_item_code       TEXT,
    item_type_code      TEXT NOT NULL CHECK (item_type_code IN ('1', '2', '3')),
    item_class_code     TEXT NOT NULL CHECK (length(item_class_code) BETWEEN 8 AND 10 AND item_class_code NOT GLOB '*[^0-9]*'),
    origin_country_code TEXT NOT NULL DEFAULT 'KE',
    packaging_unit_code TEXT NOT NULL DEFAULT 'NT',
    quantity_unit_code  TEXT NOT NULL DEFAULT 'U',
    tax_type_code       TEXT NOT NULL CHECK (tax_type_code IN ('A', 'B', 'C', 'D', 'E')),
    tax_rate_bps        INTEGER NOT NULL CHECK (tax_rate_bps >= 0),
    unit_price_cents    INTEGER NOT NULL CHECK (unit_price_cents >= 0),
    tax_inclusive       INTEGER NOT NULL DEFAULT 1 CHECK (tax_inclusive IN (0, 1)),
    is_quick_add        INTEGER NOT NULL DEFAULT 0 CHECK (is_quick_add IN (0, 1)),
    quick_add_order     INTEGER NOT NULL DEFAULT 0,
    active              INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0, 1)),
    kra_registered      INTEGER NOT NULL DEFAULT 0 CHECK (kra_registered IN (0, 1)),
    created_at          TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    updated_at          TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_items_quick_add ON items(is_quick_add, quick_add_order);
CREATE INDEX idx_items_active_name ON items(active, name);

-- -----------------------------------------------------------------------------
-- 5. Item Barcodes (multi-barcode per item)
-- -----------------------------------------------------------------------------
CREATE TABLE item_barcodes (
    barcode_id     TEXT PRIMARY KEY NOT NULL,
    item_id        TEXT NOT NULL REFERENCES items(item_id) ON DELETE RESTRICT,
    barcode        TEXT NOT NULL UNIQUE,
    barcode_format TEXT NOT NULL,
    is_primary     INTEGER NOT NULL DEFAULT 0 CHECK (is_primary IN (0, 1)),
    created_at     TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_item_barcodes_item_id ON item_barcodes(item_id);

-- -----------------------------------------------------------------------------
-- 6. Sales (Immutable Fiscal Header; NO sync_status column)
-- -----------------------------------------------------------------------------
CREATE TABLE sales (
    sale_id             TEXT PRIMARY KEY NOT NULL,
    device_id           TEXT NOT NULL REFERENCES devices(device_id) ON DELETE RESTRICT,
    cashier_id          TEXT NOT NULL REFERENCES users(user_id) ON DELETE RESTRICT,
    receipt_sequence    INTEGER NOT NULL CHECK (receipt_sequence > 0),
    sale_type_code      TEXT NOT NULL CHECK (sale_type_code IN ('N', 'C', 'T', 'P')),
    receipt_type_code   TEXT NOT NULL CHECK (receipt_type_code IN ('S', 'R')),
    original_sale_id    TEXT REFERENCES sales(sale_id) ON DELETE RESTRICT,
    customer_pin        TEXT,
    customer_name       TEXT,
    subtotal_net_cents  INTEGER NOT NULL CHECK (subtotal_net_cents >= 0),
    total_tax_cents     INTEGER NOT NULL CHECK (total_tax_cents >= 0),
    total_gross_cents   INTEGER NOT NULL CHECK (total_gross_cents >= 0),
    cash_tendered_cents INTEGER CHECK (cash_tendered_cents IS NULL OR cash_tendered_cents >= 0),
    change_cents        INTEGER CHECK (change_cents IS NULL OR change_cents >= 0),
    device_timestamp    TEXT NOT NULL,
    created_at          TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    prev_hash           TEXT NOT NULL,
    entry_hash          TEXT NOT NULL,
    UNIQUE (device_id, receipt_sequence),
    CHECK (receipt_type_code != 'R' OR original_sale_id IS NOT NULL)
);

CREATE INDEX idx_sales_cashier_id ON sales(cashier_id);
CREATE INDEX idx_sales_original_sale_id ON sales(original_sale_id);
CREATE INDEX idx_sales_device_timestamp ON sales(device_timestamp);

CREATE TRIGGER sales_no_update
BEFORE UPDATE ON sales
BEGIN
    SELECT RAISE(ABORT, 'fiscal record is immutable');
END;

CREATE TRIGGER sales_no_delete
BEFORE DELETE ON sales
BEGIN
    SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
END;

-- -----------------------------------------------------------------------------
-- 7. Sale Items (Immutable Line Items with Snapshotted Tax & Item Metadata)
-- -----------------------------------------------------------------------------
CREATE TABLE sale_items (
    sale_item_id                TEXT PRIMARY KEY NOT NULL,
    sale_id                     TEXT NOT NULL REFERENCES sales(sale_id) ON DELETE RESTRICT,
    line_number                 INTEGER NOT NULL CHECK (line_number > 0),
    item_id                     TEXT NOT NULL REFERENCES items(item_id) ON DELETE RESTRICT,
    item_name_snapshot          TEXT NOT NULL,
    kra_item_code_snapshot      TEXT,
    quantity_unit_code_snapshot TEXT NOT NULL,
    quantity_milli              INTEGER NOT NULL CHECK (quantity_milli > 0),
    unit_price_cents            INTEGER NOT NULL CHECK (unit_price_cents >= 0),
    tax_type_code               TEXT NOT NULL CHECK (tax_type_code IN ('A', 'B', 'C', 'D', 'E')),
    tax_rate_bps                INTEGER NOT NULL CHECK (tax_rate_bps >= 0),
    net_amount_cents            INTEGER NOT NULL CHECK (net_amount_cents >= 0),
    tax_amount_cents            INTEGER NOT NULL CHECK (tax_amount_cents >= 0),
    gross_amount_cents          INTEGER NOT NULL CHECK (gross_amount_cents >= 0),
    UNIQUE (sale_id, line_number)
);

CREATE INDEX idx_sale_items_sale_id ON sale_items(sale_id);
CREATE INDEX idx_sale_items_item_id ON sale_items(item_id);

CREATE TRIGGER sale_items_no_update
BEFORE UPDATE ON sale_items
BEGIN
    SELECT RAISE(ABORT, 'fiscal record is immutable');
END;

CREATE TRIGGER sale_items_no_delete
BEFORE DELETE ON sale_items
BEGIN
    SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
END;

-- -----------------------------------------------------------------------------
-- 8. Payments (Multi-payment per sale; core fields immutable, M-Pesa reconcilable)
-- -----------------------------------------------------------------------------
CREATE TABLE payments (
    payment_id          TEXT PRIMARY KEY NOT NULL,
    sale_id             TEXT NOT NULL REFERENCES sales(sale_id) ON DELETE RESTRICT,
    method              TEXT NOT NULL CHECK (method IN ('CASH', 'MPESA', 'CREDIT')),
    amount_cents        INTEGER NOT NULL CHECK (amount_cents >= 0),
    mpesa_reference     TEXT CHECK (mpesa_reference IS NULL OR length(trim(mpesa_reference)) > 0),
    mpesa_phone         TEXT,
    verification_status TEXT NOT NULL DEFAULT 'NOT_APPLICABLE' CHECK (
        verification_status IN ('NOT_APPLICABLE', 'PENDING_STK', 'UNVERIFIED_OFFLINE', 'VERIFIED', 'FAILED')
    ),
    checkout_request_id TEXT,
    created_at          TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_payments_sale_id ON payments(sale_id);
CREATE UNIQUE INDEX payments_mpesa_ref_unique ON payments(mpesa_reference) WHERE mpesa_reference IS NOT NULL;

CREATE TRIGGER payments_immutable_core
BEFORE UPDATE ON payments
FOR EACH ROW
WHEN (
    NEW.payment_id IS NOT OLD.payment_id
    OR NEW.sale_id IS NOT OLD.sale_id
    OR NEW.method IS NOT OLD.method
    OR NEW.amount_cents IS NOT OLD.amount_cents
    OR NEW.created_at IS NOT OLD.created_at
    OR OLD.verification_status NOT IN ('PENDING_STK', 'UNVERIFIED_OFFLINE')
)
BEGIN
    SELECT RAISE(ABORT, 'payment core fields are immutable; only pending/unverified M-Pesa reconciliation fields may update');
END;

CREATE TRIGGER payments_no_delete
BEFORE DELETE ON payments
BEGIN
    SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
END;

-- -----------------------------------------------------------------------------
-- 9. Sale Fiscal Results (Insert-Once KRA Response Metadata)
-- -----------------------------------------------------------------------------
CREATE TABLE sale_fiscal_results (
    sale_id            TEXT PRIMARY KEY NOT NULL REFERENCES sales(sale_id) ON DELETE RESTRICT,
    etims_rcpt_no      INTEGER,
    etims_invc_no      INTEGER,
    etims_cu_serial    TEXT,
    etims_intrl_data   TEXT,
    etims_receipt_sign TEXT,
    etims_qr_code_url  TEXT,
    fiscal_mode        TEXT NOT NULL CHECK (fiscal_mode IN ('VSCU', 'OSCU', 'SIMULATOR')),
    received_at        TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE TRIGGER sale_fiscal_results_no_update
BEFORE UPDATE ON sale_fiscal_results
BEGIN
    SELECT RAISE(ABORT, 'fiscal record is immutable');
END;

CREATE TRIGGER sale_fiscal_results_no_delete
BEFORE DELETE ON sale_fiscal_results
BEGIN
    SELECT RAISE(ABORT, 'fiscal record cannot be deleted');
END;

-- -----------------------------------------------------------------------------
-- 10. Stock Movements (Append-Only Ledger in Milli-Units)
-- -----------------------------------------------------------------------------
CREATE TABLE stock_movements (
    movement_id       TEXT PRIMARY KEY NOT NULL,
    item_id           TEXT NOT NULL REFERENCES items(item_id) ON DELETE RESTRICT,
    movement_type     TEXT NOT NULL CHECK (
        movement_type IN ('OPENING', 'PURCHASE', 'SALE', 'RETURN_IN', 'RETURN_OUT', 'ADJUSTMENT_IN', 'ADJUSTMENT_OUT', 'DAMAGE_LOSS')
    ),
    quantity_milli    INTEGER NOT NULL CHECK (
        quantity_milli != 0 AND (
            (movement_type IN ('OPENING', 'PURCHASE', 'RETURN_IN', 'ADJUSTMENT_IN') AND quantity_milli > 0)
            OR
            (movement_type IN ('SALE', 'RETURN_OUT', 'ADJUSTMENT_OUT', 'DAMAGE_LOSS') AND quantity_milli < 0)
        )
    ),
    reference_sale_id TEXT REFERENCES sales(sale_id) ON DELETE RESTRICT,
    note              TEXT,
    cashier_id        TEXT NOT NULL REFERENCES users(user_id) ON DELETE RESTRICT,
    created_at        TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    kra_reported_at   TEXT
);

CREATE INDEX idx_stock_movements_item_id ON stock_movements(item_id);
CREATE INDEX idx_stock_movements_reference_sale_id ON stock_movements(reference_sale_id);
CREATE INDEX idx_stock_movements_kra_reported ON stock_movements(kra_reported_at);

CREATE TRIGGER stock_movements_immutable_core
BEFORE UPDATE ON stock_movements
FOR EACH ROW
WHEN (
    NEW.movement_id IS NOT OLD.movement_id
    OR NEW.item_id IS NOT OLD.item_id
    OR NEW.movement_type IS NOT OLD.movement_type
    OR NEW.quantity_milli IS NOT OLD.quantity_milli
    OR NEW.reference_sale_id IS NOT OLD.reference_sale_id
    OR NEW.note IS NOT OLD.note
    OR NEW.cashier_id IS NOT OLD.cashier_id
    OR NEW.created_at IS NOT OLD.created_at
    OR NOT (OLD.kra_reported_at IS NULL AND NEW.kra_reported_at IS NOT NULL)
)
BEGIN
    SELECT RAISE(ABORT, 'stock movement core fields are immutable; only kra_reported_at may be set once');
END;

CREATE TRIGGER stock_movements_no_delete
BEFORE DELETE ON stock_movements
BEGIN
    SELECT RAISE(ABORT, 'stock movement record cannot be deleted');
END;

-- -----------------------------------------------------------------------------
-- 11. eTIMS Sync Queue (Single Source of Truth for Sync Status)
-- -----------------------------------------------------------------------------
CREATE TABLE etims_sync_queue (
    queue_id           TEXT PRIMARY KEY NOT NULL,
    sale_id            TEXT NOT NULL UNIQUE REFERENCES sales(sale_id) ON DELETE RESTRICT,
    queue_status       TEXT NOT NULL DEFAULT 'PENDING' CHECK (
        queue_status IN ('PENDING', 'IN_FLIGHT', 'SYNCED', 'FAILED_RETRYABLE', 'DEAD_LETTER')
    ),
    attempt_count      INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at      TEXT,
    synced_at          TEXT,
    last_error_code    TEXT,
    last_error_message TEXT,
    created_at         TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    updated_at         TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX idx_sync_queue_status_retry ON etims_sync_queue(queue_status, next_retry_at);

-- -----------------------------------------------------------------------------
-- 12. Privacy-Safe Sync & Crash Telemetry
-- -----------------------------------------------------------------------------
CREATE TABLE sync_telemetry (
    event_id     TEXT PRIMARY KEY NOT NULL,
    event_type   TEXT NOT NULL,
    severity     TEXT NOT NULL CHECK (severity IN ('INFO', 'WARN', 'ERROR', 'CRITICAL')),
    payload_json TEXT NOT NULL,
    created_at   TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    uploaded_at  TEXT
);

CREATE INDEX idx_sync_telemetry_uploaded ON sync_telemetry(uploaded_at, created_at);

-- -----------------------------------------------------------------------------
-- 13. Merchant Configuration (Singleton Row config_id = 1)
-- -----------------------------------------------------------------------------
CREATE TABLE merchant_config (
    config_id                INTEGER PRIMARY KEY NOT NULL CHECK (config_id = 1),
    merchant_id              TEXT NOT NULL,
    branch_id                TEXT NOT NULL,
    kra_pin                  TEXT NOT NULL,
    business_name            TEXT NOT NULL,
    branch_name              TEXT NOT NULL,
    fiscal_pattern           TEXT NOT NULL DEFAULT 'PATTERN_A_VSCU' CHECK (
        fiscal_pattern IN ('PATTERN_A_VSCU', 'PATTERN_B_OSCU')
    ),
    max_offline_window_hours INTEGER NOT NULL DEFAULT 24 CHECK (max_offline_window_hours > 0),
    tax_rounding_mode        TEXT NOT NULL DEFAULT 'PER_LINE_HALF_UP' CHECK (
        tax_rounding_mode IN ('PER_LINE_HALF_UP', 'PER_INVOICE_HALF_UP')
    ),
    onboarding_status        TEXT NOT NULL DEFAULT 'NOT_STARTED' CHECK (
        onboarding_status IN ('NOT_STARTED', 'IN_PROGRESS', 'COMPLETED')
    ),
    updated_at               TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

-- -----------------------------------------------------------------------------
-- 14. View: Sales Joined with Sync Queue & Fiscal Results
-- -----------------------------------------------------------------------------
CREATE VIEW sales_with_sync_status AS
SELECT
    s.sale_id,
    s.device_id,
    s.cashier_id,
    s.receipt_sequence,
    s.sale_type_code,
    s.receipt_type_code,
    s.original_sale_id,
    s.customer_pin,
    s.customer_name,
    s.subtotal_net_cents,
    s.total_tax_cents,
    s.total_gross_cents,
    s.cash_tendered_cents,
    s.change_cents,
    s.device_timestamp,
    s.created_at,
    s.prev_hash,
    s.entry_hash,
    q.queue_status,
    q.attempt_count,
    q.next_retry_at,
    q.synced_at,
    q.last_error_code,
    q.last_error_message,
    f.etims_rcpt_no,
    f.etims_invc_no,
    f.etims_cu_serial,
    f.etims_intrl_data,
    f.etims_receipt_sign,
    f.etims_qr_code_url,
    f.fiscal_mode,
    f.received_at AS fiscal_received_at
FROM sales s
LEFT JOIN etims_sync_queue q ON q.sale_id = s.sale_id
LEFT JOIN sale_fiscal_results f ON f.sale_id = s.sale_id;
