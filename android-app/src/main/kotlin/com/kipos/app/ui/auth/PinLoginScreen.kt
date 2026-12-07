package com.kipos.app.ui.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kipos.app.data.entity.UserEntity
import com.kipos.app.ui.theme.LocalKiposStatusColors
import com.kipos.app.ui.theme.StatusBadge
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PinLoginScreen(
    viewModel: PinLoginViewModel,
    businessName: String?,
    onAuthenticated: (UserEntity) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val statusColors = LocalKiposStatusColors.current

    LaunchedEffect(state.isLockedOut) {
        while (state.isLockedOut) {
            delay(1000L)
            viewModel.refreshLockoutStatus()
        }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = businessName?.takeIf { it.isNotBlank() } ?: "Kipos POS",
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = "Select Cashier & Enter PIN",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // User selector with role badges
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                state.users.forEach { user ->
                    val selected = user.userId == state.selectedUser?.userId
                    FilterChip(
                        selected = selected,
                        onClick = { viewModel.selectUser(user.userId) },
                        label = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(user.fullName)
                                StatusBadge(
                                    label = user.role,
                                    backgroundColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        },
                    )
                }
            }

            state.selectedUser?.let { user ->
                StatusBadge(
                    label = "Signing in as ${user.fullName} (${user.role})",
                    backgroundColor = statusColors.infoBg,
                    contentColor = statusColors.infoFg,
                )
            }

            // Masked PIN dots display
            Surface(
                tonalElevation = 2.dp,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val masked = if (state.enteredPin.isEmpty()) {
                        "• • • •"
                    } else {
                        "● ".repeat(state.enteredPin.length).trim()
                    }
                    Text(
                        text = masked,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (state.enteredPin.isEmpty()) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            }

            state.errorMessage?.let { msg ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = msg,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (state.isLockedOut) {
                StatusBadge(
                    label = "Account locked for ${state.remainingLockoutSeconds}s",
                    backgroundColor = statusColors.deadLetterBg,
                    contentColor = statusColors.deadLetterFg,
                )
            }

            // Numeric PIN Keypad
            val rows = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("CLR", "0", "DEL"),
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rows.forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        row.forEach { key ->
                            OutlinedButton(
                                onClick = {
                                    when (key) {
                                        "CLR" -> viewModel.clearPin()
                                        "DEL" -> viewModel.backspace()
                                        else -> viewModel.appendDigit(key.first())
                                    }
                                },
                                enabled = !state.isAuthenticating && !state.isLockedOut,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(56.dp),
                            ) {
                                Text(
                                    text = key,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            Button(
                onClick = { viewModel.submitPin(onAuthenticated) },
                enabled = !state.isAuthenticating && !state.isLockedOut && state.enteredPin.length >= 4,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text(
                    text = if (state.isAuthenticating) "Verifying..." else "Unlock POS",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}
