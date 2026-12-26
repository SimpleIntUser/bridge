package com.phoneagent.app.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.phoneagent.app.data.UiNodeInfo

object UiTreeExtractor {

    private const val MAX_NODES = 120
    private const val MAX_TEXT_LENGTH = 90

    fun extract(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int
    ): Pair<List<UiNodeInfo>, String> {
        if (root == null) {
            return emptyList<UiNodeInfo>() to "(UI-дерево недоступно)"
        }

        val collected = mutableListOf<UiNodeInfo>()
        traverse(
            node = root,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            out = collected,
            depth = 0
        )

        val formatted = formatNodes(collected, screenWidth, screenHeight)
        return collected to formatted
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int,
        out: MutableList<UiNodeInfo>,
        depth: Int
    ) {
        if (out.size >= MAX_NODES || depth > 35) return
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)

        val isOnScreen = rect.width() > 2 &&
            rect.height() > 2 &&
            rect.right > 0 &&
            rect.bottom > 0 &&
            (screenWidth <= 0 || rect.left < screenWidth) &&
            (screenHeight <= 0 || rect.top < screenHeight)

        val rawText = if (node.isPassword) "" else node.text?.toString()?.trim().orEmpty()
        val rawDesc = if (node.isPassword) "" else node.contentDescription?.toString()?.trim().orEmpty()
        val viewId = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
        val shortClass = node.className?.toString()?.substringAfterLast('.').orEmpty()

        val isInteractive = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable
        val hasLabel = rawText.isNotEmpty() || rawDesc.isNotEmpty()

        if (isOnScreen && (isInteractive || hasLabel)) {
            val cleanText = rawText.replace("\n", " ").take(MAX_TEXT_LENGTH)
            val cleanDesc = rawDesc.replace("\n", " ").take(MAX_TEXT_LENGTH)

            val shouldAdd = hasLabel || node.isEditable || (node.isClickable && viewId.isNotEmpty())
            if (shouldAdd) {
                out.add(
                    UiNodeInfo(
                        index = out.size,
                        className = shortClass,
                        text = cleanText,
                        contentDescription = cleanDesc,
                        viewId = viewId,
                        left = rect.left.coerceAtLeast(0),
                        top = rect.top.coerceAtLeast(0),
                        right = if (screenWidth > 0) rect.right.coerceAtMost(screenWidth) else rect.right,
                        bottom = if (screenHeight > 0) rect.bottom.coerceAtMost(screenHeight) else rect.bottom,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        checked = if (node.isCheckable) node.isChecked else null,
                        focused = node.isFocused
                    )
                )
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= MAX_NODES) break
            val child = node.getChild(i) ?: continue
            try {
                traverse(child, screenWidth, screenHeight, out, depth + 1)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
    }

    fun formatNodes(
        nodes: List<UiNodeInfo>,
        screenWidth: Int,
        screenHeight: Int
    ): String {
        if (nodes.isEmpty()) return "(На экране не найдено интерактивных или текстовых элементов)"

        return buildString {
            nodes.forEach { n ->
                val flags = buildList {
                    if (n.clickable) add("click")
                    if (n.editable) add("edit")
                    if (n.scrollable) add("scroll")
                    if (n.focused) add("focused")
                    if (n.checked != null) add(if (n.checked) "checked" else "unchecked")
                }.joinToString(",")

                val xNorm = if (screenWidth > 0) (n.centerX * 1000 / screenWidth) else 0
                val yNorm = if (screenHeight > 0) (n.centerY * 1000 / screenHeight) else 0

                append("[${n.index}] ")
                append(n.className.ifEmpty { "View" })
                if (n.text.isNotEmpty()) append(" text=\"${n.text}\"")
                if (n.contentDescription.isNotEmpty() && n.contentDescription != n.text) {
                    append(" desc=\"${n.contentDescription}\"")
                }
                if (n.viewId.isNotEmpty()) append(" id=${n.viewId}")
                if (flags.isNotEmpty()) append(" ($flags)")
                append(" center=($xNorm,$yNorm)")
                append('\n')
            }
        }.trimEnd()
    }
}
