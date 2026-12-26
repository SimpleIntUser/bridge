package com.phoneagent.app.bridge

import android.os.Build
import com.phoneagent.app.accessibility.DeviceController
import com.phoneagent.app.accessibility.PhoneAgentAccessibilityService
import com.phoneagent.app.data.ScreenSnapshot
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun resolveCoordinates(snapshot: ScreenSnapshot, nodeId: Int?, xNorm: Int?, yNorm: Int?): Pair<Float, Float>? {
    if (nodeId != null) {
        val node = snapshot.nodes.getOrNull(nodeId) ?: return null
        return node.centerX.toFloat() to node.centerY.toFloat()
    }
    if (xNorm == null || yNorm == null || xNorm !in 0..1000 || yNorm !in 0..1000) return null
    if (snapshot.screenWidth <= 0 || snapshot.screenHeight <= 0) return null
    fun pixel(value: Int, size: Int) = (value / 1000f * size).coerceAtMost(size - 1f)
    return pixel(xNorm, snapshot.screenWidth) to pixel(yNorm, snapshot.screenHeight)
}

/** A fresh instance is created for each paired connection. */
internal class PhoneRpcController(private val deviceController: DeviceController) {
    private var lastMcpSnapshot: ScreenSnapshot? = null

    private suspend fun snapshotForInput(
        service: PhoneAgentAccessibilityService, params: JsonObject
    ): ScreenSnapshot {
        val current = service.captureScreenSnapshot(includeScreenshot = false)
        val index = params["node_id"] ?: return current
        val nodeId = requireNotNull(index.jsonPrimitive.intOrNull) { "Некорректный node_id" }
        val prev = lastMcpSnapshot
        val node = current.nodes.getOrNull(nodeId)
        require(prev != null && node != null && current.packageName == prev.packageName &&
            prev.nodes.getOrNull(nodeId) == node) { "Обновите экран через phone_get_screen и проверьте node_id" }
        return current
    }

    suspend fun execute(method: String, params: JsonObject): JsonObject {
        val service = PhoneAgentAccessibilityService.instance

        return when (method.lowercase()) {
            "status" -> {
                val dims = service?.getScreenDimensions() ?: (0 to 0)
                buildJsonObject {
                    put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                    put("android_sdk", Build.VERSION.SDK_INT)
                    put("battery_percent", PcBridgeManager.readBatteryPercent())
                    put("accessibility_enabled", service != null)
                    put("screen_width", dims.first)
                    put("screen_height", dims.second)
                }
            }

            "get_screen" -> {
                val svc = service ?: throw IllegalStateException(
                    "Accessibility Service не включён на смартфоне. Включите bridge в настройках спецвозможностей Android."
                )
                val includeScreenshot = params["include_screenshot"]?.jsonPrimitive?.booleanOrNull ?: true
                val snapshot = svc.captureScreenSnapshot(includeScreenshot = includeScreenshot)
                lastMcpSnapshot = snapshot.copy(screenshotBase64 = null)
                buildJsonObject {
                    put("package_name", snapshot.packageName)
                    put("screen_width", snapshot.screenWidth)
                    put("screen_height", snapshot.screenHeight)
                    put("node_count", snapshot.nodes.size)
                    put("ui_tree", snapshot.formattedTree)
                    if (!snapshot.screenshotBase64.isNullOrBlank()) {
                        put("screenshot_base64", snapshot.screenshotBase64)
                        put("screenshot_mime_type", "image/jpeg")
                    }
                }
            }

            "list_apps" -> {
                val apps = deviceController.listLaunchableApps()
                buildJsonObject {
                    put("count", apps.size)
                    put(
                        "apps",
                        buildJsonArray {
                            apps.forEach { app ->
                                add(
                                    buildJsonObject {
                                        put("label", app.label)
                                        put("package_name", app.packageName)
                                    }
                                )
                            }
                        }
                    )
                }
            }

            "tap", "long_press" -> {
                val svc = service ?: throw IllegalStateException("Accessibility Service не включён на смартфоне")
                val snap = snapshotForInput(svc, params)
                val (x, y) = resolveCoordinates(
                    snap, params["node_id"]?.jsonPrimitive?.intOrNull,
                    params["x_norm"]?.jsonPrimitive?.intOrNull, params["y_norm"]?.jsonPrimitive?.intOrNull
                )
                    ?: throw IllegalArgumentException("Укажите node_id или координаты x_norm и y_norm (0..1000)")
                val ok = if (method.equals("long_press", ignoreCase = true)) {
                    svc.performLongPress(x, y)
                } else {
                    svc.performTap(x, y)
                }
                if (!ok) throw IllegalStateException("Жест $method отменён системой")
                val msg = "${if (method == "long_press") "Долгое нажатие" else "Нажатие"} (${x.toInt()}, ${y.toInt()})"
                buildJsonObject {
                    put("message", msg)
                    put("x", x.toInt())
                    put("y", y.toInt())
                }
            }

            "type_text" -> {
                val svc = service ?: throw IllegalStateException("Accessibility Service не включён на смартфоне")
                val snap = snapshotForInput(svc, params)
                val text = params["text"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("Параметр text обязателен")
                val nodeId = params["node_id"]?.jsonPrimitive?.intOrNull
                val pressEnter = params["press_enter"]?.jsonPrimitive?.booleanOrNull ?: false
                val msg = svc.performTypeText(nodeId, snap, text, pressEnter).getOrThrow()
                buildJsonObject { put("message", msg) }
            }

            "swipe" -> {
                val svc = service ?: throw IllegalStateException("Accessibility Service не включён на смартфоне")
                val dir = params["direction"]?.jsonPrimitive?.contentOrNull
                require(dir != null && dir in setOf("up", "down", "left", "right")) { "Укажите направление свайпа" }
                val ok = svc.performSwipeDirection(dir)
                if (!ok) throw IllegalStateException("Свайп $dir отменён системой")
                val msg = "Свайп: $dir"
                buildJsonObject { put("message", msg) }
            }

            "global_action" -> {
                val svc = service ?: throw IllegalStateException("Accessibility Service не включён на смартфоне")
                val act = params["action"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("Укажите системное действие")
                val msg = svc.performSystemGlobalAction(act).getOrThrow()
                buildJsonObject { put("message", msg) }
            }

            "open_app" -> {
                val appName = params["app_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val msg = deviceController.launchApp(appName).getOrThrow()
                buildJsonObject { put("message", msg) }
            }

            "open_url" -> {
                val url = params["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val msg = deviceController.openUrl(url).getOrThrow()
                buildJsonObject { put("message", msg) }
            }

            "set_volume" -> {
                val stream = params["stream"]?.jsonPrimitive?.contentOrNull ?: "media"
                val percent = params["percent"]?.jsonPrimitive?.intOrNull?.takeIf { it in 0..100 }
                    ?: throw IllegalArgumentException("Укажите громкость от 0 до 100")
                val msg = deviceController.setVolume(stream, percent).getOrThrow()
                buildJsonObject { put("message", msg) }
            }

            "set_flashlight" -> {
                val enabled = params["enabled"]?.jsonPrimitive?.booleanOrNull
                    ?: throw IllegalArgumentException("Укажите enabled")
                val msg = deviceController.setFlashlight(enabled).getOrThrow()
                buildJsonObject { put("message", msg) }
            }

            else -> throw IllegalArgumentException("Неизвестный метод MCP")
        }
    }
}
