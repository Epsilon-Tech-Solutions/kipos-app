package com.kipos.app.data.repository

import com.kipos.app.data.dao.UserDao
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.security.PinHasher
import com.kipos.app.security.PinLockoutState
import com.kipos.app.security.PinLockoutTracker
import com.kipos.shared.model.UserRole
import com.kipos.shared.time.KraDateFormatter
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.util.UUID

sealed class PinAuthResult {
    data class Success(val user: UserEntity) : PinAuthResult()
    data class InvalidPin(val lockoutState: PinLockoutState) : PinAuthResult()
    data class LockedOut(val lockoutState: PinLockoutState) : PinAuthResult()
    data object UserNotFoundOrInactive : PinAuthResult()
}

/**
 * Cashier / Manager / Owner PIN authentication & user management repository.
 */
class AuthRepository(
    private val userDao: UserDao,
    private val lockoutTracker: PinLockoutTracker = PinLockoutTracker(),
    private val utcClock: () -> Instant = { Instant.now() },
) {
    fun observeActiveUsers(): Flow<List<UserEntity>> = userDao.observeActiveUsers()

    suspend fun getActiveUsers(): List<UserEntity> = userDao.getActiveUsers()

    suspend fun getUserById(userId: String): UserEntity? = userDao.getById(userId)

    suspend fun createUser(
        merchantId: String,
        branchId: String,
        fullName: String,
        pin: String,
        role: UserRole,
        userId: String = UUID.randomUUID().toString(),
    ): UserEntity {
        require(fullName.isNotBlank()) { "fullName must not be blank" }
        require(pin.length >= 4) { "PIN must be at least 4 characters" }

        val hashed = PinHasher.hashPin(pin)
        val user = UserEntity(
            userId = userId,
            merchantId = merchantId,
            branchId = branchId,
            fullName = fullName.trim(),
            pinHash = hashed.hashBase64,
            pinSalt = hashed.saltBase64,
            role = role.name,
            active = true,
            createdAt = KraDateFormatter.formatUtcIso(utcClock()),
        )
        userDao.insert(user)
        return user
    }

    suspend fun authenticateWithPin(userId: String, pin: String): PinAuthResult {
        val currentState = lockoutTracker.getState(userId)
        if (currentState.isLockedOut) {
            return PinAuthResult.LockedOut(currentState)
        }

        val user = userDao.getById(userId)
        if (user == null || !user.active) {
            return PinAuthResult.UserNotFoundOrInactive
        }

        val matches = PinHasher.verifyPin(pin, user.pinHash, user.pinSalt)
        return if (matches) {
            lockoutTracker.recordSuccess(userId)
            PinAuthResult.Success(user)
        } else {
            val updatedState = lockoutTracker.recordFailure(userId)
            if (updatedState.isLockedOut) {
                PinAuthResult.LockedOut(updatedState)
            } else {
                PinAuthResult.InvalidPin(updatedState)
            }
        }
    }

    suspend fun setUserActive(userId: String, active: Boolean) {
        val user = requireNotNull(userDao.getById(userId)) { "User not found: $userId" }
        userDao.update(user.copy(active = active))
    }

    suspend fun resetUserPin(userId: String, newPin: String) {
        require(newPin.length >= 4) { "PIN must be at least 4 characters" }
        val user = requireNotNull(userDao.getById(userId)) { "User not found: $userId" }
        val hashed = PinHasher.hashPin(newPin)
        userDao.update(user.copy(pinHash = hashed.hashBase64, pinSalt = hashed.saltBase64))
        lockoutTracker.recordSuccess(userId)
    }
}
