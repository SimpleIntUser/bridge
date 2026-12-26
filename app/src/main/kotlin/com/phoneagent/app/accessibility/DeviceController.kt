package com.phoneagent.app.accessibility

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings

data class InstalledApp(
    val label: String,
    val packageName: String
)

class DeviceController(private val context: Context) {

    fun listLaunchableApps(): List<InstalledApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val activities = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        return activities
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm).toString().trim()
                if (label.isEmpty()) null else InstalledApp(label = label, packageName = pkg)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    fun launchApp(query: String): Result<String> {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) {
            return Result.failure(IllegalArgumentException("Не указано имя приложения"))
        }

        // System settings quick shortcuts
        if (normalized in setOf("настройки", "settings", "параметры")) {
            return startActivitySafe(Intent(Settings.ACTION_SETTINGS), "Настройки")
        }
        if (normalized in setOf("wi-fi", "wifi", "вайфай", "вай-фай", "настройки wi-fi", "настройки wifi")) {
            return startActivitySafe(Intent(Settings.ACTION_WIFI_SETTINGS), "Настройки Wi-Fi")
        }
        if (normalized in setOf("bluetooth", "блютуз", "настройки bluetooth")) {
            return startActivitySafe(Intent(Settings.ACTION_BLUETOOTH_SETTINGS), "Настройки Bluetooth")
        }

        val apps = listLaunchableApps()
        val expandedAliases = expandAliases(normalized)

        val match = apps.firstOrNull { it.packageName.equals(normalized, ignoreCase = true) }
            ?: apps.firstOrNull { app -> expandedAliases.any { alias -> app.label.equals(alias, ignoreCase = true) } }
            ?: apps.firstOrNull { app ->
                expandedAliases.any { alias ->
                    app.label.lowercase().contains(alias) || app.packageName.lowercase().contains(alias)
                }
            }

        if (match == null) {
            return Result.failure(IllegalStateException("Приложение «$query» не найдено на устройстве"))
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(match.packageName)
            ?: return Result.failure(IllegalStateException("Не удалось получить Intent запуска для ${match.label}"))

        return startActivitySafe(launchIntent, match.label)
    }

    fun openUrl(rawUrl: String): Result<String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Пустой URL"))
        }
        val fullUrl = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(fullUrl))
        return startActivitySafe(intent, fullUrl)
    }

    fun setVolume(streamName: String?, percent: Int): Result<String> {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return Result.failure(IllegalStateException("AudioManager недоступен"))

        val stream = when (streamName?.lowercase()) {
            "ring", "звонок", "ringtone" -> AudioManager.STREAM_RING
            "alarm", "будильник" -> AudioManager.STREAM_ALARM
            "notification", "уведомления" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice", "разговор" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }

        val clamped = percent.coerceIn(0, 100)
        val maxVol = audioManager.getStreamMaxVolume(stream)
        val target = (maxVol * clamped / 100.0).toInt().coerceIn(0, maxVol)
        return try {
            audioManager.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
            val label = when (stream) {
                AudioManager.STREAM_RING -> "звонка"
                AudioManager.STREAM_ALARM -> "будильника"
                AudioManager.STREAM_NOTIFICATION -> "уведомлений"
                AudioManager.STREAM_VOICE_CALL -> "разговора"
                else -> "медиа"
            }
            Result.success("Громкость $label установлена на $clamped%")
        } catch (e: SecurityException) {
            Result.failure(IllegalStateException("Нет разрешения на изменение громкости (режим «Не беспокоить»): ${e.message}"))
        }
    }

    fun setFlashlight(enabled: Boolean): Result<String> {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return Result.failure(IllegalStateException("CameraManager недоступен"))

        return try {
            val torchCameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return Result.failure(IllegalStateException("Вспышка не найдена на устройстве"))

            cameraManager.setTorchMode(torchCameraId, enabled)
            Result.success(if (enabled) "Фонарик включён" else "Фонарик выключен")
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Не удалось переключить фонарик: ${e.message}"))
        }
    }

    private fun startActivitySafe(intent: Intent, label: String): Result<String> {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            Result.success("Открыто: $label")
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Ошибка при открытии «$label»: ${e.message}"))
        }
    }

    private fun expandAliases(query: String): List<String> {
        val result = mutableListOf(query)
        val aliasGroups = listOf(
            listOf("браузер", "chrome", "хром", "browser"),
            listOf("телефон", "звонилка", "phone", "dialer", "контакты"),
            listOf("сообщения", "смс", "sms", "messages"),
            listOf("камера", "camera"),
            listOf("галерея", "фото", "photos", "gallery"),
            listOf("часы", "будильник", "clock", "alarm", "таймер"),
            listOf("калькулятор", "calculator"),
            listOf("календарь", "calendar"),
            listOf("карты", "maps", "яндекс карты", "google maps"),
            listOf("телеграм", "telegram", "тг"),
            listOf("ватсап", "whatsapp", "вацап"),
            listOf("ютуб", "youtube"),
            listOf("почта", "gmail", "mail"),
            listOf("заметки", "notes", "keep"),
            listOf("настройки", "settings")
        )
        for (group in aliasGroups) {
            if (group.any { query == it || query.contains(it) }) {
                result.addAll(group)
            }
        }
        return result.distinct()
    }
}
