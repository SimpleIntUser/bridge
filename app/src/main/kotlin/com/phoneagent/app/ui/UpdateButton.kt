package com.phoneagent.app.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler
import com.phoneagent.app.BuildConfig
import com.phoneagent.app.bridge.ReleaseCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun UpdateButton() {
    val scope = rememberCoroutineScope()
    val browser = LocalUriHandler.current
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var release by remember { mutableStateOf<ReleaseCheck.Release?>(null) }
    val version = BuildConfig.VERSION_NAME
    TextButton(enabled = !checking, onClick = {
        checking = true
        scope.launch {
            try {
                val found = ReleaseCheck.latest(version)
                release = found
                message = if (found == null) "Установлена актуальная версия $version." else
                    "Доступна версия " + found.version + ". Скачайте APK с GitHub и подтвердите обновление в Android."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = "Не удалось проверить обновления. Проверьте соединение или откройте релизы на GitHub."
            } finally {
                checking = false
            }
        }
    }) {
        Text(if (checking) "Проверка…" else "Обновления · $version")
    }
    message?.let { text ->
        AlertDialog(
            onDismissRequest = { message = null },
            title = { Text("Обновления bridge") },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        browser.openUri(release?.url ?: ReleaseCheck.RELEASES)
                        message = null
                    } catch (_: IllegalArgumentException) {
                        message = "Откройте в браузере " + (release?.url ?: ReleaseCheck.RELEASES)
                    }
                }) { Text(if (release != null) "Скачать APK" else "Релизы на GitHub") }
            },
            dismissButton = { TextButton(onClick = { message = null }) { Text("Закрыть") } }
        )
    }
}
