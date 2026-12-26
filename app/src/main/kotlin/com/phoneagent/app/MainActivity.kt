package com.phoneagent.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.phoneagent.app.bridge.PcBridgeManager
import com.phoneagent.app.bridge.PairingTokenPayload
import com.phoneagent.app.accessibility.PhoneAgentAccessibilityService
import com.phoneagent.app.service.BridgeService
import com.phoneagent.app.ui.BridgeScreen
import com.phoneagent.app.ui.theme.BridgeTheme

class MainActivity : ComponentActivity() {

    private var pairingRequest by mutableStateOf<Result<PairingTokenPayload>?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Optional permission for Android 13+ foreground status notification
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        PcBridgeManager.init(applicationContext)
        requestNotificationPermissionIfNeeded()
        handleDeepLinkIntent(intent)

        enableEdgeToEdge()
        setContent {
            BridgeTheme {
                pairingRequest?.let { request ->
                    val token = request.getOrNull()
                    AlertDialog(
                        onDismissRequest = { pairingRequest = null },
                        title = { Text(if (token == null) "Некорректный QR-код" else "Связать смартфон с ПК?") },
                        text = {
                            Text(if (token == null) "Проверьте QR-код на панели bridge." else
                                "Сверьте адрес с панелью на вашем ПК. Компьютер сможет управлять смартфоном.\n\n${token.ws}")
                        },
                        confirmButton = {
                            if (token != null) TextButton(onClick = {
                                pairingRequest = null
                                connect { PcBridgeManager.startPairing(token) }
                            }) { Text("Связать") }
                        },
                        dismissButton = {
                            TextButton(onClick = { pairingRequest = null }) { Text("Закрыть") }
                        }
                    )
                }
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val state by PcBridgeManager.state.collectAsState()
                    val accessibility by PhoneAgentAccessibilityService.isConnected.collectAsState()
                    BridgeScreen(
                        bridgeState = state,
                        accessibilityEnabled = accessibility,
                        onOpenAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        onPairWithToken = { token -> connect { PcBridgeManager.pairWithTokenString(token) } },
                        onPairManually = { host, code -> connect { PcBridgeManager.pairManually(host, code) } },
                        onConnectSaved = { connect { PcBridgeManager.connectToPairedPc() } },
                        onDisconnect = PcBridgeManager::disconnect,
                        onUnpair = PcBridgeManager::unpairAndResetKeys
                    )
                }
            }
        }
    }

    private fun connect(action: () -> Unit) {
        action()
        if (PcBridgeManager.state.value.status in BridgeService.activeStates) {
            ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme.equals("pa1", ignoreCase = true) && data.host.equals("pair", ignoreCase = true)) {
            pairingRequest = PcBridgeManager.parsePairingUri(data.toString())
            intent.data = null
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
