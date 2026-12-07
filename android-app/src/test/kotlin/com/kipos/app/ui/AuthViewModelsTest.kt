package com.kipos.app.ui

import androidx.test.core.app.ApplicationProvider
import com.kipos.app.data.KiposDatabase
import com.kipos.app.data.repository.AuthRepository
import com.kipos.app.data.repository.BootstrapRepository
import com.kipos.app.security.PinLockoutTracker
import com.kipos.app.ui.auth.BootstrapViewModel
import com.kipos.app.ui.auth.PinLoginViewModel
import com.kipos.shared.model.FiscalPattern
import com.kipos.shared.model.UserRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuthViewModelsTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var db: KiposDatabase
    private lateinit var bootstrapRepo: BootstrapRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        db = UiTestFixtures.createTestDb(ApplicationProvider.getApplicationContext())
        bootstrapRepo = BootstrapRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `bootstrap gates fresh install, rejects KRA URL, and persists merchant config device and owner`() = runTest {
        assertFalse(bootstrapRepo.isBootstrapped())
        val settingsStore = UiTestFixtures.createSettingsStore(ApplicationProvider.getApplicationContext())
        val vm = BootstrapViewModel(bootstrapRepo, settingsStore, ioDispatcher = testDispatcher)

        vm.updateMerchantId("m-kiosk-1")
        vm.updateBranchId("00")
        vm.updateKraPin("P051234567A")
        vm.updateBusinessName("Mama Njeri Kiosk")
        vm.updateBranchName("Main")
        vm.updateDeviceSerial("POS-100")
        vm.updateOwnerFullName("Njeri Mwangi")
        vm.updateOwnerPin("1234")
        vm.updateConfirmPin("1234")
        vm.updateFiscalPattern(FiscalPattern.PATTERN_A_VSCU)

        // KRA URL must be rejected
        vm.updateBackendBaseUrl("https://etims-sbx.kra.go.ke")
        vm.submit()
        assertFalse(vm.uiState.value.isCompleted)
        assertTrue(vm.uiState.value.errorMessage?.contains("KRA", ignoreCase = true) == true)

        // Valid backend URL succeeds
        vm.updateBackendBaseUrl("https://api.kipos.co.ke")
        vm.updateDeviceToken("tok-123")
        var completedCallback = false
        vm.submit { completedCallback = true }
        UiTestFixtures.awaitCondition { completedCallback && vm.uiState.value.isCompleted }
        advanceUntilIdle()

        assertTrue(completedCallback)
        assertTrue(vm.uiState.value.isCompleted)
        assertTrue(bootstrapRepo.isBootstrapped())
        assertEquals("https://api.kipos.co.ke", settingsStore.current.baseUrl)
        assertEquals("tok-123", settingsStore.current.deviceToken)
        assertEquals(UserRole.OWNER.name, db.userDao().getActiveUsers().single().role)
    }

    @Test
    fun `pin login authenticates valid PIN and locks out after 5 failed attempts`() = runTest {
        val settingsStore = UiTestFixtures.createSettingsStore(ApplicationProvider.getApplicationContext())
        val bootVm = BootstrapViewModel(bootstrapRepo, settingsStore, ioDispatcher = testDispatcher)
        bootVm.updateMerchantId("m-1")
        bootVm.updateKraPin("P051234567A")
        bootVm.updateBusinessName("Kipos Test")
        bootVm.updateOwnerFullName("Amina Owner")
        bootVm.updateOwnerPin("2580")
        bootVm.updateConfirmPin("2580")
        bootVm.submit()
        UiTestFixtures.awaitCondition { bootVm.uiState.value.isCompleted }
        advanceUntilIdle()

        var nowMs = 10_000L
        val lockoutTracker = PinLockoutTracker(
            maxAttemptsBeforeLockout = 5,
            baseLockoutMs = 30_000L,
            clockMs = { nowMs },
        )
        val authRepo = AuthRepository(db.userDao(), lockoutTracker)
        val loginVm = PinLoginViewModel(authRepo, lockoutTracker, ioDispatcher = testDispatcher)

        UiTestFixtures.awaitCondition { loginVm.uiState.value.users.isNotEmpty() }
        assertEquals("Amina Owner", loginVm.uiState.value.selectedUser?.fullName)

        // 4 wrong attempts -> remaining drops from 5 to 1
        repeat(4) { idx ->
            "9999".forEach(loginVm::appendDigit)
            loginVm.submitPin {}
            UiTestFixtures.awaitCondition { !loginVm.uiState.value.isAuthenticating }
            advanceUntilIdle()
            assertFalse(loginVm.uiState.value.isLockedOut)
            assertEquals(4 - idx, loginVm.uiState.value.remainingAttemptsBeforeLockout)
        }

        // 5th wrong attempt -> triggers 30s lockout
        "9999".forEach(loginVm::appendDigit)
        loginVm.submitPin {}
        UiTestFixtures.awaitCondition { !loginVm.uiState.value.isAuthenticating }
        advanceUntilIdle()
        assertTrue(loginVm.uiState.value.isLockedOut)
        assertEquals(30L, loginVm.uiState.value.remainingLockoutSeconds)

        // Advance past 30s and authenticate with correct PIN
        nowMs += 31_000L
        loginVm.refreshLockoutStatus()
        assertFalse(loginVm.uiState.value.isLockedOut)

        "2580".forEach(loginVm::appendDigit)
        var loggedInUser: com.kipos.app.data.entity.UserEntity? = null
        loginVm.submitPin { loggedInUser = it }
        UiTestFixtures.awaitCondition { !loginVm.uiState.value.isAuthenticating && loggedInUser != null }
        advanceUntilIdle()
        assertNotNull(loggedInUser)
        assertEquals("Amina Owner", loggedInUser!!.fullName)
        assertEquals(0, loginVm.uiState.value.failedAttempts)
    }
}
