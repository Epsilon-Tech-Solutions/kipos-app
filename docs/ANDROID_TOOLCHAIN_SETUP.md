# Android & Backend Toolchain Setup, JVM Test Seams, and OEM Testing Guide

**Applies to:** `:shared`, `:backend`, `:android-app`, and `schema/schema.sql`  
**Workspace note:** The project folder is named `kipos app` (contains a space). Always quote paths in shell commands: `"/path/to/kipos app"`.

---

## 1. Prerequisites & Reproducible Setup (macOS / Linux)

### 1.1 JDK 17 (Required by AGP 8.7.3, Kotlin 2.0.21, and KRA VSCU JAR)

Both `:android-app` (`compileSdk = 35`, `jvmToolchain(17)`) and `:backend` (`jvmToolchain(17)`) target **JDK 17** (which also satisfies KRA VSCU JAR's Java 16+ requirement).

- **macOS (Homebrew or Temurin pkg):**
  ```bash
  # Option A: Homebrew
  brew install --cask temurin@17
  export JAVA_HOME=$(/usr/libexec/java_home -v 17)

  # Option B: Verify installed JDK
  java -version   # Should report openjdk 17.x
  ```
- **Linux (Debian/Ubuntu):**
  ```bash
  sudo apt-get update && sudo apt-get install -y openjdk-17-jdk sqlite3
  export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
  ```
- Persist `JAVA_HOME` in `~/.zshrc` (macOS) or `~/.bashrc` (Linux).

### 1.2 Android SDK Platform 35 & Build Tools

`android-app/build.gradle.kts` requires:
- `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`
- `platforms;android-35`
- `build-tools;35.0.0`
- `platform-tools` (`adb`)

Setup via Android Command-Line Tools (headless/CLI or Android Studio SDK Manager):

- **macOS default SDK path:** `$HOME/Library/Android/sdk`
- **Linux default SDK path:** `$HOME/Android/Sdk`

```bash
# Example macOS headless setup
export ANDROID_HOME="$HOME/Library/Android/sdk"
mkdir -p "$ANDROID_HOME/cmdline-tools"

# After extracting Android cmdline-tools into $ANDROID_HOME/cmdline-tools/latest:
yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  "platform-tools" \
  "platforms;android-35" \
  "build-tools;35.0.0"

export PATH="$ANDROID_HOME/platform-tools:$PATH"
```

Create `local.properties` in the repository root (gitignored):

```properties
# macOS:
sdk.dir=/Users/<your-user>/Library/Android/sdk
# Linux:
# sdk.dir=/home/<your-user>/Android/Sdk
```

### 1.3 Gradle Wrapper (Gradle 8.10.2)

The repository includes `gradlew`, `gradlew.bat`, and `gradle/wrapper/gradle-wrapper.properties` pinned to `gradle-8.10.2-bin.zip`, plus centralized dependency versions in `gradle/libs.versions.toml` (AGP `8.7.3`, Kotlin `2.0.21`, KSP `2.0.21-1.0.28`, Compose BOM `2024.10.01`, Room `2.6.1`, SQLCipher `4.6.1`, Ktor `3.0.1`, Robolectric `4.13`, JUnit `5.11.3`).

Always invoke `./gradlew` rather than a globally installed Gradle binary.

---

## 2. Canonical Build & Verification Commands

Run all commands from the quoted workspace root:

```bash
cd "/Users/lycht/Documents/Epsilon/projects/kipos app"

# 1. Validate authoritative SQLite reference schema DDL & immutability triggers
sqlite3 :memory: < schema/schema.sql

# 2. Pure Kotlin domain, tax rounding, HMAC chain, barcode, and KRA mapper tests
./gradlew :shared:test

# 3. Ktor backend unit, concurrency (BranchInvoiceSerializer), E2E, KRA & Daraja simulator tests
./gradlew :backend:test

# 4. Android Room schema-parity, triggers, Keystore/clock/sync/scanner/printer/UI Robolectric tests
./gradlew :android-app:testDebugUnitTest

# 5. Build Android Debug APK (verifies Compose compiler, Room KSP, SQLCipher packaging, Manifest merge)
./gradlew :android-app:assembleDebug

# 6. Full aggregate verification
./gradlew check :android-app:assembleDebug
```

> **Room schema export:** KSP writes exported Room schemas into `android-app/schemas/` (`arg("room.schemaLocation", "$projectDir/schemas")`).

---

## 3. Robolectric & JVM Unit-Test Seams (`android-app`)

`:android-app` runs JUnit 5 + JUnit 4 (via `junit-vintage-engine`) + Robolectric 4.13 unit tests on the host JVM (`testOptions.unitTests.isIncludeAndroidResources = true`). Production Android hardware/native components are abstracted behind clean interfaces so tests run deterministically without native `.so` failures or hardware Keystore errors:

1. **Database Helper Seam (`KiposDatabaseFactory`):**
   - **Production:** `KiposDatabaseFactory.createEncryptedDatabase(...)` loads `System.loadLibrary("sqlcipher")` and uses `net.zetetic.database.sqlcipher.SupportOpenHelperFactory` with a 32-byte passphrase from `MasterKeyProvider`.
   - **JVM / Robolectric tests:** `KiposDatabaseFactory.createInMemoryTestDatabase(context)` injects `androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory` so Room creates all tables, triggers (`sales_no_update`, `sales_no_delete`, `payments_immutable_core`, `stock_movements_immutable_core`, etc.), `CHECK` constraints, and partial unique indexes (`payments_mpesa_ref_unique`) directly on JVM SQLite without SQLCipher native libraries.
   - `RoomSchemaParityAndTriggerTest` verifies 1:1 parity between `schema/schema.sql` and Room's runtime DDL (`PRAGMA table_info`, `foreign_key_list`, `index_list`, triggers, and views).

2. **Cryptography & Keystore Seams (`HmacSigner` & `MasterKeyProvider`):**
   - **Production:** `KeystoreKeyManager` implements both `MasterKeyProvider` (AES-256-GCM wrapping key in `AndroidKeyStore`, attempting StrongBox on API 28+ with automatic TEE fallback) and `HmacSigner` (non-exportable `HmacSHA256` key with `KeyProperties.PURPOSE_SIGN`).
   - **JVM / Robolectric tests:** `InMemoryMasterKeyProvider` and `InMemoryHmacSigner` (delegating to `JvmHmacSigner` in `:shared`) provide deterministic in-memory keys without requiring hardware Keystore daemons.

3. **Networking & Pinning Seam (`BackendApiClient` & `CertificatePinningConfig`):**
   - HTTP integration tests use OkHttp `MockWebServer` against `BackendApiClient`.
   - `CertificatePinningConfig` validates hostnames, enforces primary + backup SHA-256 pins, and rejects `*.kra.go.ke` pinning.

---

## 4. Transsion (Tecno / Infinix / itel) Battery-Optimization & Background Sync Checklist

Transsion devices (HiOS, XOS, itel OS) aggressively kill background `WorkManager` workers and restrict auto-start unless explicitly exempted (`README.md` §5). Kipos mitigates this via foreground sync (`ProcessLifecycleOwner` on app resume), `SyncWorker` foreground service (`SystemForegroundService` with `foregroundServiceType="dataSync"`), a persistent `"N sales pending"` UI banner, and `BatteryOptimizationHelper`.

Verify the following on a physical Tecno, Infinix, or itel test handset (API 26–35):

- [ ] **OEM Detection:** Confirm `BatteryOptimizationHelper.classifyOem()` returns `OemBatteryFamily.TRANSSION` and `isTranssionDevice()` returns `true` on the target device (`Build.MANUFACTURER` / `Build.BRAND`).
- [ ] **Standard Android Battery Exemption:** Trigger `BatteryOptimizationHelper.buildRequestIgnoreBatteryOptimizationIntent(context)` (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) from Settings/Sync banner; accept **"Allow"**, and confirm `PowerManager.isIgnoringBatteryOptimizations(packageName)` flips to `true`.
- [ ] **Transsion Phone Master Auto-Start:** Test `BatteryOptimizationHelper.buildOemAutoStartIntent(context)` (resolving `com.transsion.phonemaster` / `com.itel.phonemaster` / `com.transsion.powercenter`) and enable **Auto-Start** + **Unrestricted** battery mode for Kipos POS.
- [ ] **Kill & Resume Resilience:**
  1. Turn off Wi-Fi/mobile data, complete 2 POS sales, and verify the persistent pending-sync banner shows `2 sales pending`.
  2. Force-swipe Kipos POS from Recents, wait 2 minutes, re-enable connectivity, and reopen the app.
  3. Confirm `KiposApplication` foreground lifecycle hook + `SyncWorker` crash recovery resets any stale `IN_FLIGHT` queue entries and syncs both sales sequentially without duplicates.
- [ ] **Clock Integrity & 24h Offline Lock:** Advance device time backward > 60s or exceed `maxOfflineWindowHours` (24h) and verify `ClockIntegrityGuard` blocks new checkout until `GET /api/v1/time` re-anchors the clock.

---

## 5. Bluetooth ESC/POS Printer & HID Barcode Scanner Testing Checklist

### 5.1 Bluetooth Permissions & ESC/POS Thermal Printing

`AndroidManifest.xml` splits Bluetooth permissions cleanly by SDK level:
- **API <= 30:** `BLUETOOTH` and `BLUETOOTH_ADMIN` (`android:maxSdkVersion="30"`).
- **API 31+ (Android 12+):** `BLUETOOTH_CONNECT` and `BLUETOOTH_SCAN` (`android:usesPermissionFlags="neverForLocation"` — no `ACCESS_FINE_LOCATION` prompt needed).

Test checklist on physical 58mm (`PrinterPaperWidth.MM_58`, 32 cols) and 80mm (`PrinterPaperWidth.MM_80`, 48 cols) thermal printers:

- [ ] Pair printer in Android Bluetooth settings, then verify `BluetoothPrinterManager.listPairedPrinters()` grants/checks `BLUETOOTH_CONNECT` on Android 12+ without requesting Location permission.
- [ ] Print an **unsynced Pattern A offline sale** via `BluetoothPrinterManager.printBytes(...)` (RFCOMM SPP UUID `00001101-0000-1000-8000-00805F9B34FB`): verify receipt prints `"PROVISIONAL RECEIPT — PENDING KRA eTIMS SYNC"` and omits any QR code or CU serial.
- [ ] Sync the sale, then reprint: verify `"*** COPY RECEIPT ***"` appears at **both top and bottom**, and the KRA CU serial, internal data, receipt signature, and QR URL/QR payload are present.
- [ ] Print a **Training (`T`)** or **Proforma (`P`)** receipt: verify `"TRAINING RECEIPT"` / `"PROFORMA INVOICE"` banner and `"NOT A FISCAL TAX INVOICE"` text.
- [ ] Share a digital receipt via `DigitalReceiptSharer` (`FileProvider` authority `${applicationId}.fileprovider`, `res/xml/file_paths.xml`) to WhatsApp/SMS and verify QR bitmap attachment works.

### 5.2 Bluetooth / USB HID Scanner & CameraX ML Kit

- [ ] **HID Keyboard-Wedge Scanner:** Connect a USB OTG or Bluetooth SPP/HID handheld scanner. Verify rapid key bursts (`<= 50ms` inter-key interval ending in `KEYCODE_ENTER`) add items to the cart via `HardwareScannerHandler`, while typing slowly into a focused search/customer `TextField` (`manualTextInputFocused = true`) is never intercepted.
- [ ] **UPC-A / EAN-13 Normalization:** Scan a 12-digit UPC-A barcode and confirm `BarcodeNormalizer` matches both the 12-digit UPC-A and 13-digit leading-zero EAN-13 representation in `item_barcodes`.
- [ ] **CameraX + ML Kit Stabilization:** Verify `CameraBarcodeAnalyzer` requires 2–3 consecutive identical frames (`BarcodeFrameStabilizer`) before emitting a scan so shelf glare or moving hands do not trigger false item adds.
