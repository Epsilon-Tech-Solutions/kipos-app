package com.kipos.app.ui.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.data.repository.AuthRepository
import com.kipos.app.data.repository.PinAuthResult
import com.kipos.app.security.PinLockoutTracker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PinLoginUiState(
    val users: List<UserEntity> = emptyList(),
    val selectedUserId: String? = null,
    val enteredPin: String = "",
    val isAuthenticating: Boolean = false,
    val failedAttempts: Int = 0,
    val remainingAttemptsBeforeLockout: Int = PinLockoutTracker.DEFAULT_MAX_ATTEMPTS,
    val isLockedOut: Boolean = false,
    val remainingLockoutSeconds: Long = 0L,
    val errorMessage: String? = null,
) {
    val selectedUser: UserEntity?
        get() = users.firstOrNull { it.userId == selectedUserId } ?: users.firstOrNull()
}

class PinLoginViewModel(
    private val authRepository: AuthRepository,
    private val lockoutTracker: PinLockoutTracker,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(PinLoginUiState())
    val uiState: StateFlow<PinLoginUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            authRepository.observeActiveUsers().collect { activeUsers ->
                _uiState.update { current ->
                    val resolvedSelected = current.selectedUserId
                        ?.takeIf { id -> activeUsers.any { it.userId == id } }
                        ?: activeUsers.firstOrNull()?.userId
                    val lockState = resolvedSelected?.let { lockoutTracker.getState(it) }
                    current.copy(
                        users = activeUsers,
                        selectedUserId = resolvedSelected,
                        failedAttempts = lockState?.failedAttempts ?: 0,
                        remainingAttemptsBeforeLockout = ((lockoutTracker.maxAttemptsBeforeLockout - (lockState?.failedAttempts ?: 0)).coerceAtLeast(0)),
                        isLockedOut = lockState?.isLockedOut ?: false,
                        remainingLockoutSeconds = ((lockState?.remainingLockoutMs ?: 0L) + 999L) / 1000L,
                    )
                }
            }
        }
    }

    fun selectUser(userId: String) {
        val lockState = lockoutTracker.getState(userId)
        _uiState.update {
            it.copy(
                selectedUserId = userId,
                enteredPin = "",
                errorMessage = null,
                failedAttempts = lockState.failedAttempts,
                remainingAttemptsBeforeLockout = (lockoutTracker.maxAttemptsBeforeLockout - lockState.failedAttempts).coerceAtLeast(0),
                isLockedOut = lockState.isLockedOut,
                remainingLockoutSeconds = (lockState.remainingLockoutMs + 999L) / 1000L,
            )
        }
    }

    fun appendDigit(digit: Char) {
        if (!digit.isDigit()) return
        _uiState.update { state ->
            if (state.enteredPin.length >= MAX_PIN_LENGTH || state.isAuthenticating) {
                state
            } else {
                state.copy(enteredPin = state.enteredPin + digit, errorMessage = null)
            }
        }
    }

    fun backspace() {
        _uiState.update { state ->
            if (state.enteredPin.isEmpty()) state
            else state.copy(enteredPin = state.enteredPin.dropLast(1), errorMessage = null)
        }
    }

    fun clearPin() {
        _uiState.update { it.copy(enteredPin = "", errorMessage = null) }
    }

    fun refreshLockoutStatus() {
        val userId = _uiState.value.selectedUser?.userId ?: return
        val lockState = lockoutTracker.getState(userId)
        _uiState.update {
            it.copy(
                failedAttempts = lockState.failedAttempts,
                remainingAttemptsBeforeLockout = (lockoutTracker.maxAttemptsBeforeLockout - lockState.failedAttempts).coerceAtLeast(0),
                isLockedOut = lockState.isLockedOut,
                remainingLockoutSeconds = (lockState.remainingLockoutMs + 999L) / 1000L,
            )
        }
    }

    fun submitPin(onAuthenticated: (UserEntity) -> Unit) {
        val state = _uiState.value
        val targetUser = state.selectedUser
        if (targetUser == null) {
            _uiState.update { it.copy(errorMessage = "No active cashier account found") }
            return
        }
        if (state.enteredPin.length < 4) {
            _uiState.update { it.copy(errorMessage = "Enter at least 4 PIN digits") }
            return
        }

        _uiState.update { it.copy(isAuthenticating = true, errorMessage = null) }

        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                authRepository.authenticateWithPin(targetUser.userId, state.enteredPin)
            }
            when (result) {
                is PinAuthResult.Success -> {
                    _uiState.update {
                        it.copy(
                            enteredPin = "",
                            isAuthenticating = false,
                            failedAttempts = 0,
                            remainingAttemptsBeforeLockout = lockoutTracker.maxAttemptsBeforeLockout,
                            isLockedOut = false,
                            remainingLockoutSeconds = 0L,
                            errorMessage = null,
                        )
                    }
                    onAuthenticated(result.user)
                }

                is PinAuthResult.InvalidPin -> {
                    val remaining = (lockoutTracker.maxAttemptsBeforeLockout - result.lockoutState.failedAttempts)
                        .coerceAtLeast(0)
                    _uiState.update {
                        it.copy(
                            enteredPin = "",
                            isAuthenticating = false,
                            failedAttempts = result.lockoutState.failedAttempts,
                            remainingAttemptsBeforeLockout = remaining,
                            isLockedOut = false,
                            remainingLockoutSeconds = 0L,
                            errorMessage = "Incorrect PIN. $remaining attempt(s) remaining before temporary lockout.",
                        )
                    }
                }

                is PinAuthResult.LockedOut -> {
                    val secs = ((result.lockoutState.remainingLockoutMs + 999L) / 1000L).coerceAtLeast(1L)
                    _uiState.update {
                        it.copy(
                            enteredPin = "",
                            isAuthenticating = false,
                            failedAttempts = result.lockoutState.failedAttempts,
                            remainingAttemptsBeforeLockout = 0,
                            isLockedOut = true,
                            remainingLockoutSeconds = secs,
                            errorMessage = "Too many failed attempts. Try again in ${secs}s.",
                        )
                    }
                }

                PinAuthResult.UserNotFoundOrInactive -> {
                    _uiState.update {
                        it.copy(
                            enteredPin = "",
                            isAuthenticating = false,
                            errorMessage = "Selected user is inactive or missing",
                        )
                    }
                }
            }
        }
    }

    companion object {
        const val MAX_PIN_LENGTH = 8
    }
}
