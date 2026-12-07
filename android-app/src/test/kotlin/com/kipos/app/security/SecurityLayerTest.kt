package com.kipos.app.security

import com.kipos.shared.model.DeviceIntegrityStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SecurityLayerTest {

    @Test
    fun `PinHasher derives PBKDF2WithHmacSHA256 with unique salts and constant-time verification`() {
        val r1 = PinHasher.hashPin("4829")
        val r2 = PinHasher.hashPin("4829")

        assertNotEquals(r1.saltBase64, r2.saltBase64)
        assertNotEquals(r1.hashBase64, r2.hashBase64)
        assertTrue(PinHasher.verifyPin("4829", r1.hashBase64, r1.saltBase64))
        assertTrue(PinHasher.verifyPin("4829", r2.hashBase64, r2.saltBase64))
        assertFalse(PinHasher.verifyPin("9999", r1.hashBase64, r1.saltBase64))
        assertFalse(PinHasher.verifyPin("", r1.hashBase64, r1.saltBase64))
    }

    @Test
    fun `PinLockoutTracker enforces progressive lockout after 5 consecutive failures`() {
        var now = 1_000_000L
        val tracker = PinLockoutTracker(
            maxAttemptsBeforeLockout = 5,
            baseLockoutMs = 30_000L,
            maxLockoutMs = 900_000L,
            clockMs = { now },
        )

        repeat(4) {
            val state = tracker.recordFailure("user-1")
            assertFalse(state.isLockedOut)
        }

        // 5th failure triggers 30s lockout
        val fifth = tracker.recordFailure("user-1")
        assertTrue(fifth.isLockedOut)
        assertEquals(30_000L, fifth.remainingLockoutMs)

        // 6th failure after cooldown triggers 60s lockout
        now += 31_000L
        assertFalse(tracker.isLockedOut("user-1"))
        val sixth = tracker.recordFailure("user-1")
        assertTrue(sixth.isLockedOut)
        assertEquals(60_000L, sixth.remainingLockoutMs)

        // Successful login clears state
        tracker.recordSuccess("user-1")
        assertFalse(tracker.isLockedOut("user-1"))
        assertEquals(0, tracker.getState("user-1").failedAttempts)
    }

    @Test
    fun `CertificatePinningConfig pins Kipos backend with backup pin and refuses KRA endpoints`() {
        val pin1 = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val pin2 = "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="

        val pinner = CertificatePinningConfig.buildCertificatePinner(
            backendHostOrUrl = "https://api.kipos.co.ke:8443/api/v1",
            pins = listOf(pin1, pin2),
        )
        CertificatePinningConfig.assertPinnerExcludesKraHosts(pinner)
        assertEquals(2, pinner.pins.size)

        // Single pin rejected when backup is required
        assertThrows(IllegalArgumentException::class.java) {
            CertificatePinningConfig.buildCertificatePinner("api.kipos.co.ke", listOf(pin1))
        }

        // Any KRA endpoint must be rejected
        for (kraHost in listOf(
            "kra.go.ke",
            "etims.kra.go.ke",
            "https://etims-sbx.kra.go.ke/vscu",
            "itax.kra.go.ke",
        )) {
            assertTrue(CertificatePinningConfig.isKraHost(kraHost))
            assertThrows(IllegalArgumentException::class.java) {
                CertificatePinningConfig.buildCertificatePinner(kraHost, listOf(pin1, pin2))
            }
        }
    }

    @Test
    fun `LocalTamperDetector flags test-keys and su binaries`() {
        val detector = LocalTamperDetector(
            context = null,
            fileExists = { it == "/system/bin/su" },
            buildTagsProvider = { "test-keys" },
        )
        val signals = detector.detectSignals()
        assertTrue(signals.contains("BUILD_TEST_KEYS"))
        assertTrue(signals.contains("ROOT_BINARY:/system/bin/su"))
    }

    @Test
    fun `InMemoryHmacSigner and InMemoryMasterKeyProvider provide deterministic test seams`() {
        val keyProvider = InMemoryMasterKeyProvider()
        assertEquals(32, keyProvider.getOrCreateDatabasePassphrase().size)

        val signer = InMemoryHmacSigner()
        val payload = "kipos-canonical-payload".toByteArray(Charsets.UTF_8)
        val sig = signer.signHex(payload)
        assertEquals(64, sig.length)
        assertTrue(signer.verifyHex(payload, sig))
        assertFalse(signer.verifyHex("tampered".toByteArray(Charsets.UTF_8), sig))
    }

    @Test
    fun `FakeDeviceIntegrityChecker returns configured status`() {
        val checker = FakeDeviceIntegrityChecker()
        assertEquals(DeviceIntegrityStatus.MEETS_DEVICE_INTEGRITY, checker.fixedResult.status)
    }
}
