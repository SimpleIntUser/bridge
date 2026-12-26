package com.phoneagent.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.phoneagent.app.bridge.BridgeConnectionStatus
import com.phoneagent.app.bridge.BridgeUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BridgeScreen(
    bridgeState: BridgeUiState,
    onPairWithToken: (String) -> Unit,
    onPairManually: (hostPort: String, code: String) -> Unit,
    onConnectSaved: () -> Unit,
    onDisconnect: () -> Unit,
    onUnpair: () -> Unit,
    accessibilityEnabled: Boolean,
    onOpenAccessibility: () -> Unit
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var tokenInput by rememberSaveable { mutableStateOf("") }
    var hostInput by rememberSaveable { mutableStateOf("192.168.1.") }
    var codeInput by rememberSaveable { mutableStateOf("") }

    val busy = bridgeState.status == BridgeConnectionStatus.CONNECTING ||
        bridgeState.status == BridgeConnectionStatus.PAIRING
    val connected = bridgeState.status == BridgeConnectionStatus.CONNECTED
    var showPairing by rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(connected) {
        if (connected) {
            showPairing = false
            tokenInput = ""
            codeInput = ""
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 24.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "bridge",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.weight(1f))
            UpdateButton()
        }

        Text(
            text = "Подключите телефон к ПК. Команды поступают от MCP-клиента на компьютере по зашифрованному каналу.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Current status card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = when (bridgeState.status) {
                BridgeConnectionStatus.CONNECTED -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                BridgeConnectionStatus.ERROR -> MaterialTheme.colorScheme.errorContainer
                else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (bridgeState.status == BridgeConnectionStatus.CONNECTING ||
                        bridgeState.status == BridgeConnectionStatus.PAIRING
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = if (bridgeState.status == BridgeConnectionStatus.CONNECTED) {
                                Icons.Rounded.VerifiedUser
                            } else {
                                Icons.Rounded.Computer
                            },
                            contentDescription = null,
                            tint = if (bridgeState.status == BridgeConnectionStatus.CONNECTED) {
                                Color(0xFF16A34A)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = when (bridgeState.status) {
                            BridgeConnectionStatus.CONNECTED -> "Подключено (E2EE): ${bridgeState.pcName}"
                            BridgeConnectionStatus.CONNECTING -> "Подключаюсь к ${bridgeState.pcName}..."
                            BridgeConnectionStatus.PAIRING -> "Обмен ключами ECDH с ПК..."
                            BridgeConnectionStatus.ERROR -> "Ошибка соединения"
                            BridgeConnectionStatus.DISCONNECTED -> if (bridgeState.isPaired) {
                                "Привязан ПК: ${bridgeState.pcName} (отключён)"
                            } else {
                                "ПК ещё не привязан"
                            }
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (bridgeState.fingerprint.isNotBlank()) {
                    Text(
                        text = "Отпечаток ключа (сверьте на ПК): ${bridgeState.fingerprint}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (bridgeState.wsUrl.isNotBlank()) {
                    Text(
                        text = bridgeState.wsUrl,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (!bridgeState.errorMessage.isNullOrBlank()) {
                    Text(
                        text = bridgeState.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        // Paired controls
        if (busy) {
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) { Text("Отменить") }
        } else if (bridgeState.isPaired) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (bridgeState.status == BridgeConnectionStatus.CONNECTED) {
                    OutlinedButton(
                        onClick = onDisconnect,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Отключить")
                    }
                } else {
                    Button(
                        onClick = onConnectSaved,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Подключиться")
                    }
                }

                OutlinedButton(
                    onClick = onUnpair,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Забыть ПК")
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Управление экраном", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (accessibilityEnabled) "Спецвозможности включены. Подключённый ПК может читать экран и выполнять жесты."
                    else "Чтобы ПК мог читать экран, нажимать и вводить текст, включите службу bridge в настройках Android.",
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(onClick = onOpenAccessibility) {
                    Text(if (accessibilityEnabled) "Настройки спецвозможностей" else "Включить спецвозможности")
                }
            }
        }

        if (busy) return@Column
        if (bridgeState.isPaired) {
            Text("В MCP-клиенте на ПК вызовите phone_status для проверки связи. Чтобы прекратить доступ, отключите ПК.",
                style = MaterialTheme.typography.bodySmall)
            if (connected) return@Column
            TextButton(onClick = { showPairing = !showPairing }) {
                Text(if (showPairing) "Скрыть сопряжение" else "Связать с другим ПК")
            }
            if (!showPairing) return@Column
        }

        HorizontalDivider()

        Text(
            text = "Новое сопряжение с ПК",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium
        )

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.QrCodeScanner,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "Отсканируйте QR-код из панели bridge камерой телефона или введите адрес и код ниже. Подключайте только свой ПК.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }

        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { selectedTab = 0 },
                text = { Text("IP + Код") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { selectedTab = 1 },
                text = { Text("Токен pa1://") }
            )
        }

        if (selectedTab == 0) {
            OutlinedTextField(
                value = hostInput,
                onValueChange = { hostInput = it },
                label = { Text("IP-адрес и порт ПК") },
                placeholder = { Text("192.168.1.42:8765") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            )
            OutlinedTextField(
                value = codeInput,
                onValueChange = { codeInput = it.uppercase() },
                label = { Text("Одноразовый код сопряжения с ПК") },
                placeholder = { Text("A7K-9M2") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            )
            Button(
                onClick = { onPairManually(hostInput, codeInput) },
                enabled = hostInput.isNotBlank() && codeInput.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Связать по E2EE-ключу")
            }
        } else {
            OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it },
                label = { Text("Одноразовый токен сопряжения (pa1://...)") },
                placeholder = { Text("pa1://pair?d=...") },
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            )
            Button(
                onClick = { onPairWithToken(tokenInput) },
                enabled = tokenInput.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Связать по токену")
            }
        }
    }
}
