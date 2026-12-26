package com.gososmed.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Menghasilkan screenshot dengan Set-of-Marks numbered bounding boxes (Ember 2048 theme)
 * agar AI Vision dapat membaca elemen interaktif dengan akurasi 100%.
 */
object AnnotatedScreenshotHelper {

    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    data class NodeInput(
        val packageName: String,
        val className: String,
        val resourceId: String,
        val text: String,
        val contentDesc: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val focused: Boolean,
        val isPassword: Boolean,
        val children: List<NodeInput> = emptyList(),
        val focusable: Boolean = false
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    data class AnnotatedElement(
        val id: Int,
        val packageName: String,
        val className: String,
        val resourceId: String,
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val focused: Boolean
    ) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("package", packageName)
            put("class", className)
            put("resource_id", resourceId)
            put("text", text)
            put("bounds", JSONArray(listOf(left, top, right, bottom)))
            put("center", JSONObject().apply {
                put("x", centerX)
                put("y", centerY)
            })
            put("clickable", clickable)
            put("editable", editable)
            put("focused", focused)
        }
    }

    data class AnnotationResult(
        val imageBase64: String,
        val elements: JSONArray,
        val systemNavTop: Int
    )

    fun annotate(
        bitmap: Bitmap,
        rootNode: AccessibilityNodeInfo?,
        scale: Float = 0.6f,
        quality: Int = 75,
        roi: Rect? = null,
        displayWidth: Int = 0,
        displayHeight: Int = 0
    ): Pair<String, JSONArray> {
        val res = annotateRootsWithMeta(
            bitmap = bitmap,
            rootNodes = if (rootNode != null) listOf(rootNode) else emptyList(),
            scale = scale,
            quality = quality,
            roi = roi,
            displayWidth = displayWidth,
            displayHeight = displayHeight
        )
        return res.imageBase64 to res.elements
    }

    fun annotateRoots(
        bitmap: Bitmap,
        rootNodes: List<AccessibilityNodeInfo>,
        scale: Float = 0.6f,
        quality: Int = 75,
        roi: Rect? = null,
        displayWidth: Int = 0,
        displayHeight: Int = 0
    ): Pair<String, JSONArray> {
        val res = annotateRootsWithMeta(
            bitmap = bitmap,
            rootNodes = rootNodes,
            scale = scale,
            quality = quality,
            roi = roi,
            displayWidth = displayWidth,
            displayHeight = displayHeight
        )
        return res.imageBase64 to res.elements
    }

    fun annotateRootsWithMeta(
        bitmap: Bitmap,
        rootNodes: List<AccessibilityNodeInfo>,
        scale: Float = 0.6f,
        quality: Int = 75,
        roi: Rect? = null,
        displayWidth: Int = 0,
        displayHeight: Int = 0
    ): AnnotationResult {
        val inputs = rootNodes.map { toNodeInput(it, 0) }
        val elements = collectElementsFromInputs(inputs)
        val systemNavTop = detectSystemNavTop(
            roots = inputs,
            displayWidth = if (displayWidth > 0) displayWidth else bitmap.width,
            displayHeight = if (displayHeight > 0) displayHeight else bitmap.height
        )

        val validRoi = if (roi != null && roi.width() > 10 && roi.height() > 10) {
            Rect(
                roi.left.coerceIn(0, bitmap.width - 1),
                roi.top.coerceIn(0, bitmap.height - 1),
                roi.right.coerceIn(1, bitmap.width),
                roi.bottom.coerceIn(1, bitmap.height)
            )
        } else null

        val refScreenWidth = if (displayWidth > 0) displayWidth else (elements.maxOfOrNull { it.right } ?: 0)
        val refScreenHeight = if (displayHeight > 0) displayHeight else (elements.maxOfOrNull { it.bottom } ?: 0)
        val coordScaleX = if (refScreenWidth > bitmap.width) bitmap.width.toFloat() / refScreenWidth.toFloat() else 1f
        val coordScaleY = if (refScreenHeight > bitmap.height) bitmap.height.toFloat() / refScreenHeight.toFloat() else 1f
        val coordScale = minOf(coordScaleX, coordScaleY).takeIf { it in 0.05f..1f } ?: 1f
        val mismatch = coordScale < 0.99f

        fun scaleRect(e: AnnotatedElement): Rect =
            if (!mismatch) Rect(e.left, e.top, e.right, e.bottom) else Rect(
                (e.left * coordScale).toInt(),
                (e.top * coordScale).toInt(),
                (e.right * coordScale).toInt(),
                (e.bottom * coordScale).toInt()
            )

        val targetElements = if (validRoi != null) {
            elements.filter {
                val r = Rect(it.left, it.top, it.right, it.bottom)
                validRoi.contains(it.centerX, it.centerY) || Rect.intersects(r, validRoi)
            }
        } else {
            elements
        }

        val mutableBitmap = if (bitmap.isMutable) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)
                ?: throw IllegalStateException("Failed to create mutable bitmap copy (possible OOM)")
        }
        val isCloned = (mutableBitmap != bitmap)
        var processedBitmap: Bitmap? = null
        var finalBitmap: Bitmap? = null
        try {
            val canvas = Canvas(mutableBitmap)

            val boxPaint = Paint().apply {
                color = Color.parseColor("#FF7A2F")
                style = Paint.Style.STROKE
                strokeWidth = 3f
                isAntiAlias = true
            }

            val badgeBgPaint = Paint().apply {
                color = Color.parseColor("#E6130A1B")
                style = Paint.Style.FILL
                isAntiAlias = true
            }

            val badgeBorderPaint = Paint().apply {
                color = Color.parseColor("#FF7A2F")
                style = Paint.Style.STROKE
                strokeWidth = 2f
                isAntiAlias = true
            }

            val textPaint = Paint().apply {
                color = Color.parseColor("#FFF7F2")
                textSize = 22f
                isFakeBoldText = true
                isAntiAlias = true
            }

            val elementsJson = JSONArray()

            for (elem in targetElements) {
                val drawBounds = scaleRect(elem)
                canvas.drawRect(drawBounds, boxPaint)

                val badgeText = elem.id.toString()
                val textWidth = textPaint.measureText(badgeText)
                val badgeWidth = (textWidth + 14f).coerceAtLeast(26f)
                val badgeHeight = 26f

                val badgeLeft = drawBounds.left.toFloat().coerceAtLeast(0f)
                val badgeTop = (drawBounds.top.toFloat() - badgeHeight).coerceAtLeast(0f)
                val badgeRect = RectF(badgeLeft, badgeTop, badgeLeft + badgeWidth, badgeTop + badgeHeight)

                canvas.drawRoundRect(badgeRect, 4f, 4f, badgeBgPaint)
                canvas.drawRoundRect(badgeRect, 4f, 4f, badgeBorderPaint)
                canvas.drawText(badgeText, badgeLeft + 7f, badgeTop + 20f, textPaint)

                elementsJson.put(elem.toJson())
            }

            processedBitmap = if (validRoi != null) {
                val cropped = Bitmap.createBitmap(
                    mutableBitmap,
                    validRoi.left,
                    validRoi.top,
                    validRoi.width(),
                    validRoi.height()
                )
                if (cropped != mutableBitmap && !mutableBitmap.isRecycled) {
                    mutableBitmap.recycle()
                }
                cropped
            } else {
                mutableBitmap
            }

            finalBitmap = if (validRoi == null && scale in 0.2f..0.99f) {
                val scaledW = (processedBitmap.width * scale).toInt().coerceAtLeast(100)
                val scaledH = (processedBitmap.height * scale).toInt().coerceAtLeast(100)
                val scaled = Bitmap.createScaledBitmap(processedBitmap, scaledW, scaledH, true)
                if (scaled != processedBitmap && !processedBitmap.isRecycled) {
                    processedBitmap.recycle()
                }
                scaled
            } else {
                processedBitmap
            }

            val baos = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 95), baos)
            val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

            return AnnotationResult(
                imageBase64 = base64,
                elements = elementsJson,
                systemNavTop = systemNavTop
            )
        } finally {
            if (isCloned && !mutableBitmap.isRecycled) mutableBitmap.recycle()
            if (processedBitmap != null && !processedBitmap.isRecycled && processedBitmap != bitmap) processedBitmap.recycle()
            if (finalBitmap != null && !finalBitmap.isRecycled && finalBitmap != processedBitmap && finalBitmap != bitmap) finalBitmap.recycle()
        }
    }

    internal fun collectElementsFromInputs(roots: List<NodeInput>): List<AnnotatedElement> {
        val elements = mutableListOf<AnnotatedElement>()
        var nextMarkId = 1
        for (root in roots) {
            nextMarkId = collectNodeInputs(root, elements, nextMarkId, depth = 0, suppressedLabels = emptySet())
        }
        return elements
    }

    internal fun detectSystemNavTop(
        roots: List<NodeInput>,
        displayWidth: Int,
        displayHeight: Int
    ): Int {
        if (displayHeight <= 0) return 0
        var navTop = Int.MAX_VALUE
        for (root in roots) {
            if (root.packageName != SYSTEM_UI_PACKAGE) continue
            val candidate = findNavBarTopInSystemUi(root, displayWidth, displayHeight, depth = 0)
            if (candidate in 1 until navTop) {
                navTop = candidate
            }
        }
        return if (navTop == Int.MAX_VALUE) 0 else navTop
    }

    private fun findNavBarTopInSystemUi(
        node: NodeInput,
        displayWidth: Int,
        displayHeight: Int,
        depth: Int
    ): Int {
        if (depth > 10) return 0
        val inBottomHalf = node.top > displayHeight / 2
        val reasonableNavHeight = node.height > 0 && node.height <= displayHeight / 3
        val looksLikeNavBar = node.resourceId.contains("navigation_bar", ignoreCase = true) ||
            node.resourceId.contains("nav_bar", ignoreCase = true) ||
            ((displayWidth <= 0 || node.width >= displayWidth / 2) && node.bottom >= displayHeight - 40)
        if (inBottomHalf && reasonableNavHeight && looksLikeNavBar) {
            return node.top
        }
        var best = Int.MAX_VALUE
        for (child in node.children) {
            val childTop = findNavBarTopInSystemUi(child, displayWidth, displayHeight, depth + 1)
            if (childTop in 1 until best) best = childTop
        }
        return if (best == Int.MAX_VALUE) 0 else best
    }

    private fun collectNodeInputs(
        node: NodeInput,
        list: MutableList<AnnotatedElement>,
        nextId: Int,
        depth: Int,
        suppressedLabels: Set<String>
    ): Int {
        if (depth > WindowRootCollector.MAX_DEPTH || list.size >= 150) return nextId
        var currentId = nextId

        val isPwd = node.isPassword
        val txt = if (isPwd) "[REDACTED]" else node.text.trim()
        val desc = if (isPwd) "[REDACTED]" else node.contentDesc.trim()
        val directLabel = if (txt.isNotEmpty()) txt else desc
        val absorbedLabel = if (directLabel.isEmpty() && !isPwd) {
            extractDescendantLabel(node, 0, nonInteractiveOnly = true)
                .ifEmpty { extractDescendantLabel(node, 0, nonInteractiveOnly = false) }
        } else {
            ""
        }
        var label = if (directLabel.isNotEmpty()) directLabel else absorbedLabel

        val hasSemanticDesc = desc.isNotEmpty() && !desc.equals("null", ignoreCase = true)
        val hasLabel = label.isNotEmpty()

        val isFocusableNamedControl = !hasLabel &&
            node.focusable &&
            node.resourceId.isNotEmpty() &&
            node.width in 48..480 &&
            node.height in 48..320 &&
            (node.resourceId.contains("tab", ignoreCase = true) ||
                node.resourceId.contains("button", ignoreCase = true) ||
                node.resourceId.contains("btn", ignoreCase = true))

        if (label.isEmpty() && isFocusableNamedControl) {
            label = node.resourceId.substringAfterLast("/").ifEmpty { node.resourceId }
        }

        val isMediaTileCandidate = !hasLabel && !isFocusableNamedControl && node.clickable &&
            node.width >= 60 && node.height >= 60 &&
            (node.className.contains("FrameLayout") ||
                node.className.contains("ImageView") ||
                node.className.endsWith(".View") ||
                node.className.contains("Media"))

        if (label.isEmpty() && isMediaTileCandidate) {
            label = "[Media Tile]"
        }

        val isActionableClass = node.className.contains("Button") ||
            node.className.contains("EditText") ||
            (node.className.contains("ImageView") && hasSemanticDesc)

        val isHugeEmptyLayout = (node.className.contains("Layout") || node.className.contains("ViewGroup")) &&
            !hasLabel && !isMediaTileCandidate && node.width > 1000 && node.height > 1800

        val isCollapsedNonInteractiveChild = suppressedLabels.isNotEmpty() &&
            !node.clickable &&
            !node.editable &&
            !node.focused &&
            !isActionableClass &&
            directLabel.isNotEmpty() &&
            directLabel.lowercase() in suppressedLabels

        val isInteractive = !isCollapsedNonInteractiveChild &&
            (node.clickable || isActionableClass || hasSemanticDesc || isMediaTileCandidate || isFocusableNamedControl ||
                (hasLabel && node.className.contains("TextView"))) &&
            !isHugeEmptyLayout &&
            node.width > 15 && node.height > 15

        val isDuplicateBounds = list.any {
            it.left == node.left && it.top == node.top && it.right == node.right && it.bottom == node.bottom
        }

        var nextSuppressed = suppressedLabels
        if (isInteractive && !isDuplicateBounds && node.left >= 0 && node.top >= 0) {
            val simpleClassName = node.className.substringAfterLast(".").ifEmpty { "View" }
            list.add(
                AnnotatedElement(
                    id = currentId++,
                    packageName = node.packageName,
                    className = simpleClassName,
                    resourceId = node.resourceId,
                    text = label,
                    left = node.left,
                    top = node.top,
                    right = node.right,
                    bottom = node.bottom,
                    clickable = node.clickable,
                    editable = node.editable,
                    focused = node.focused
                )
            )
            // Collapse non-interactive descendant labels absorbed into a clickable container without direct text.
            if (node.clickable && directLabel.isEmpty() && absorbedLabel.isNotEmpty()) {
                nextSuppressed = suppressedLabels + absorbedLabel.lowercase()
            }
        }

        for (child in node.children) {
            currentId = collectNodeInputs(child, list, currentId, depth + 1, nextSuppressed)
        }
        return currentId
    }

    private fun extractDescendantLabel(
        node: NodeInput,
        depth: Int,
        nonInteractiveOnly: Boolean
    ): String {
        if (depth > 8) return ""
        for (child in node.children) {
            if (nonInteractiveOnly && (child.clickable || child.editable)) continue
            if (child.isPassword) return "[REDACTED]"
            val cTxt = child.text.trim()
            if (cTxt.isNotEmpty()) return cTxt
            val cDesc = child.contentDesc.trim()
            if (cDesc.isNotEmpty()) return cDesc
            val nested = extractDescendantLabel(child, depth + 1, nonInteractiveOnly)
            if (nested.isNotEmpty()) return nested
        }
        return ""
    }

    private fun toNodeInput(node: AccessibilityNodeInfo, depth: Int): NodeInput {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val children = if (depth < WindowRootCollector.MAX_DEPTH) {
            val count = try { node.childCount } catch (_: Throwable) { 0 }
            buildList(count) {
                for (i in 0 until count) {
                    val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                    add(toNodeInput(child, depth + 1))
                }
            }
        } else {
            emptyList()
        }
        return NodeInput(
            packageName = node.packageName?.toString().orEmpty(),
            className = node.className?.toString().orEmpty(),
            resourceId = node.viewIdResourceName.orEmpty(),
            text = node.text?.toString().orEmpty(),
            contentDesc = node.contentDescription?.toString().orEmpty(),
            left = rect.left,
            top = rect.top,
            right = rect.right,
            bottom = rect.bottom,
            clickable = node.isClickable,
            editable = node.isEditable,
            focused = node.isFocused,
            isPassword = node.isPassword,
            children = children,
            focusable = node.isFocusable
        )
    }
}
