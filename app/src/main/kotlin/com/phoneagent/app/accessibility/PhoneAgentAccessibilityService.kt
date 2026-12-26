package com.phoneagent.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.phoneagent.app.data.ScreenSnapshot
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

class PhoneAgentAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            lastPackageName = pkg
        }
    }

    override fun onInterrupt() {
        // Nothing to interrupt
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    suspend fun captureScreenSnapshot(includeScreenshot: Boolean): ScreenSnapshot {
        val (width, height) = getScreenDimensions()
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: lastPackageName

        val (nodes, formattedTree) = try {
            UiTreeExtractor.extract(root, width, height)
        } finally {
            @Suppress("DEPRECATION")
            root?.recycle()
        }

        val screenshotB64 = if (includeScreenshot) {
            captureScreenshotBase64()
        } else {
            null
        }

        return ScreenSnapshot(
            packageName = pkg,
            screenWidth = width,
            screenHeight = height,
            nodes = nodes,
            formattedTree = formattedTree,
            screenshotBase64 = screenshotB64
        )
    }

    private suspend fun captureScreenshotBase64(): String? {
        return withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine { cont ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                try {
                                    val hwBitmap = Bitmap.wrapHardwareBuffer(
                                        screenshot.hardwareBuffer,
                                        screenshot.colorSpace
                                    )
                                    screenshot.hardwareBuffer.close()
                                    if (hwBitmap == null) {
                                        cont.resumeIfActive(null)
                                        return
                                    }
                                    val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap.recycle()

                                    val maxDim = 720
                                    val scale = minOf(
                                        1f,
                                        maxDim.toFloat() / maxOf(softBitmap.width, softBitmap.height)
                                    )
                                    val scaled = if (scale < 1f) {
                                        Bitmap.createScaledBitmap(
                                            softBitmap,
                                            (softBitmap.width * scale).toInt().coerceAtLeast(1),
                                            (softBitmap.height * scale).toInt().coerceAtLeast(1),
                                            true
                                        ).also { softBitmap.recycle() }
                                    } else {
                                        softBitmap
                                    }

                                    val out = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 65, out)
                                    scaled.recycle()

                                    val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                    cont.resumeIfActive(b64)
                                } catch (_: Exception) {
                                    cont.resumeIfActive(null)
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                cont.resumeIfActive(null)
                            }
                        }
                    )
                } catch (_: Exception) {
                    cont.resumeIfActive(null)
                }
            }
        }
    }

    suspend fun performTap(x: Float, y: Float, durationMs: Long = 80L): Boolean {
        val (w, h) = getScreenDimensions()
        val safeX = x.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val safeY = y.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun performLongPress(x: Float, y: Float): Boolean =
        performTap(x, y, durationMs = 700L)

    suspend fun performSwipeDirection(direction: String): Boolean {
        val (w, h) = getScreenDimensions()
        val cx = w / 2f
        val cy = h / 2f
        val (sx, sy, ex, ey) = when (direction.lowercase()) {
            "up", "вверх" -> listOf(cx, h * 0.78f, cx, h * 0.25f)
            "down", "вниз" -> listOf(cx, h * 0.25f, cx, h * 0.78f)
            "left", "влево" -> listOf(w * 0.85f, cy, w * 0.15f, cy)
            "right", "вправо" -> listOf(w * 0.15f, cy, w * 0.85f, cy)
            else -> listOf(cx, h * 0.75f, cx, h * 0.25f)
        }
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 380L)
        return dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun performTypeText(
        targetNodeIndex: Int?,
        snapshot: ScreenSnapshot,
        text: String,
        pressEnter: Boolean
    ): Result<String> {
        if (targetNodeIndex != null) {
            val targetInfo = snapshot.nodes.getOrNull(targetNodeIndex)
            if (targetInfo != null) {
                performTap(targetInfo.centerX.toFloat(), targetInfo.centerY.toFloat())
                delay(350L)
            }
        }

        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("Не удалось получить активное окно для ввода текста"))

        try {
            val editableNode = findBestEditableNode(root, targetNodeIndex, snapshot)
                ?: return Result.failure(IllegalStateException("На экране не найдено поле ввода текста"))

            try {
                editableNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                var typed = editableNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

                if (!typed) {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("bridge", text))
                    typed = editableNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }

                if (!typed) {
                    return Result.failure(IllegalStateException("Поле не приняло ввод текста"))
                }

                if (pressEnter) {
                    delay(200L)
                    editableNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }
                return Result.success("Текст введён")
            } finally {
                @Suppress("DEPRECATION")
                editableNode.recycle()
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    fun performSystemGlobalAction(actionName: String): Result<String> {
        val code = when (actionName.lowercase()) {
            "back", "назад" -> GLOBAL_ACTION_BACK
            "home", "домой" -> GLOBAL_ACTION_HOME
            "recents", "недавние" -> GLOBAL_ACTION_RECENTS
            "notifications", "уведомления" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings", "шторка", "быстрые_настройки" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock_screen", "заблокировать" -> GLOBAL_ACTION_LOCK_SCREEN
            else -> return Result.failure(IllegalArgumentException("Неизвестное системное действие: $actionName"))
        }
        val ok = performGlobalAction(code)
        return if (ok) {
            Result.success("Выполнено системное действие: $actionName")
        } else {
            Result.failure(IllegalStateException("Не удалось выполнить системное действие: $actionName"))
        }
    }

    private fun findBestEditableNode(
        root: AccessibilityNodeInfo,
        targetNodeIndex: Int?,
        snapshot: ScreenSnapshot
    ): AccessibilityNodeInfo? {
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { focused ->
            if (focused.isEditable) return focused
            @Suppress("DEPRECATION")
            focused.recycle()
        }

        val targetInfo = targetNodeIndex?.let { snapshot.nodes.getOrNull(it) }
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectEditableNodes(root, candidates)

        if (candidates.isEmpty()) return null

        if (targetInfo != null) {
            val best = candidates.minByOrNull { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                val dx = r.centerX() - targetInfo.centerX
                val dy = r.centerY() - targetInfo.centerY
                dx * dx + dy * dy
            }
            candidates.forEach { if (it !== best) @Suppress("DEPRECATION") it.recycle() }
            return best
        }

        val first = candidates.first()
        candidates.drop(1).forEach { @Suppress("DEPRECATION") it.recycle() }
        return first
    }

    private fun collectEditableNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (!node.isVisibleToUser) return
        if (node.isEditable) {
            out.add(AccessibilityNodeInfo.obtain(node))
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectEditableNodes(child, out)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        return withTimeoutOrNull(2_500L) {
            suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            cont.resumeIfActive(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            cont.resumeIfActive(false)
                        }
                    },
                    null
                )
                if (!dispatched) {
                    cont.resumeIfActive(false)
                }
            }
        } ?: false
    }

    fun getScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val dm: DisplayMetrics = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun <T> CancellableContinuation<T>.resumeIfActive(value: T) {
        if (isActive) {
            resume(value)
        }
    }

    companion object {
        @Volatile
        var instance: PhoneAgentAccessibilityService? = null
            private set

        @Volatile
        private var lastPackageName: String = ""

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
