@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.detail.mindmap

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.model.*
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.theme.*
import java.io.ByteArrayOutputStream
import kotlin.math.*

/** Both the viewport and the full-resolution export use the same dp coordinate system. */
private class Tree(private val colors: GtColors, root: MindNode, collapsed: Set<String>) {
    val placement = MindmapLayout.compute(root, collapsed, { _, _ -> NodeSize(220f, 58f) })
    private val nodes = placement.nodes.associateBy { it.id }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labels = placement.nodes.associate { n ->
        val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 15f
            color = (if (n.depth == 0) colors.onAccent else colors.textPrimary).toArgb()
        }
        val label = n.node.label
        val width = if (n.hasChildren) 160 else 192
        n.id to StaticLayout.Builder.obtain(label, 0, label.length, text, width)
            .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).build()
    }

    fun draw(canvas: Canvas) {
        for (n in placement.nodes) {
            val branch = colors.speaker(n.branch)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f
            paint.color = branch.toArgb()
            nodes[n.parentId]?.let { parent ->
                val mid = (parent.right + n.x) / 2
                canvas.drawPath(Path().apply {
                    moveTo(parent.right, parent.centerY)
                    cubicTo(mid, parent.centerY, mid, n.centerY, n.x, n.centerY)
                }, paint)
            }
            val radius = if (n.depth == 0) 29f else 14f
            paint.color = colors.border.toArgb()
            if (n.depth > 1) canvas.drawRoundRect(n.x, n.y, n.right, n.bottom, radius, radius, paint)
            paint.style = Paint.Style.FILL
            paint.color = when (n.depth) {
                0 -> colors.accent
                1 -> branch.copy(alpha = .17f).compositeOver(colors.bgBody)
                else -> colors.bgCard
            }.toArgb()
            canvas.drawRoundRect(n.x, n.y, n.right, n.bottom, radius, radius, paint)
            val label = labels.getValue(n.id)
            canvas.save()
            canvas.translate(n.x + 14, n.centerY - label.height / 2f)
            label.draw(canvas)
            canvas.restore()
            if (n.hasChildren) {
                paint.textSize = 13f
                paint.color = if (n.depth == 0) colors.onAccent.toArgb() else colors.textPrimary.toArgb()
                canvas.drawText((if (n.collapsed) "+" else "−") + n.childCount, n.right - 36, n.centerY + 5, paint)
            }
        }
    }
}

fun mindmapPng(root: MindNode, colors: GtColors): ByteArray {
    val tree = Tree(colors, root, emptySet())
    val w = tree.placement.width + 32
    val h = tree.placement.height + 32
    // Bound bitmap memory for unusually large local summaries.
    val scale = minOf(2f, sqrt(8_000_000f / (w * h)), 16384f / max(w, h))
    val bitmap = Bitmap.createBitmap(ceil(w * scale).toInt(), ceil(h * scale).toInt(), Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        canvas.drawColor(colors.bgBody.toArgb())
        canvas.scale(scale, scale)
        canvas.translate(16f, 16f)
        tree.draw(canvas)
        return ByteArrayOutputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        }
    } finally { bitmap.recycle() }
}

@Composable
fun MindmapView(root: MindNode, export: () -> Unit, ask: (String) -> Unit, copy: (String) -> Unit, jump: (Long) -> Unit) {
    var collapsed by remember(root) { mutableStateOf(MindmapLayout.collapsedBeyond(root, 2)) }
    var list by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<MindNode?>(null) }
    val colors = Gt.colors
    val tree = remember(root, collapsed, colors) { Tree(colors, root, collapsed) }
    val p = tree.placement
    fun tap(n: PlacedNode) {
        if (n.hasChildren) collapsed = if (n.collapsed) collapsed - n.id else collapsed + n.id
        else selected = n.node
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current.density
        val fit = MindmapLayout.fit(p, maxWidth.value, maxHeight.value - 48)
        var zoom by remember(root, maxWidth, maxHeight) { mutableFloatStateOf(fit.first) }
        var offset by remember(root, maxWidth, maxHeight) { mutableStateOf(Offset(fit.second, fit.third)) }
        fun reset() { zoom = fit.first; offset = Offset(fit.second, fit.third) }
        fun hit(point: Offset): PlacedNode? {
            val pos = (point / density - offset) / zoom
            return p.nodes.find { pos.x in it.x..it.right && pos.y in it.y..it.bottom }
        }
        Column {
            if (list) Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                p.nodes.forEach { n ->
                    Text("  ".repeat(n.depth) + (if (n.collapsed) "▶ " else "• ") + n.node.label,
                        Modifier.fillMaxWidth().clickable { tap(n) }.padding(12.dp))
                }
            } else {
                val transition = remember { androidx.compose.animation.core.Animatable(1f) }
                LaunchedEffect(tree) {
                    transition.snapTo(.55f)
                    transition.animateTo(1f, androidx.compose.animation.core.tween(300))
                }
                Canvas(Modifier.weight(1f).fillMaxWidth().background(colors.bgBody)
                    .pointerInput(tree, fit) {
                        detectTapGestures(onTap = { hit(it)?.let(::tap) }, onDoubleTap = { reset() },
                            onLongPress = { selected = hit(it)?.node })
                    }.pointerInput(root) {
                        detectTransformGestures { center, pan, factor, _ ->
                            val next = (zoom * factor).coerceIn(.4f, 2.5f)
                            val pivot = center / density
                            offset = pivot + (offset - pivot) * (next / zoom) + pan / density
                            zoom = next
                        }
                    }) {
                    val canvas = drawContext.canvas.nativeCanvas
                    canvas.save()
                    canvas.clipRect(0f, 0f, size.width, size.height)
                    canvas.scale(density, density)
                    canvas.translate(offset.x, offset.y)
                    canvas.scale(zoom, zoom)
                    tree.draw(canvas)
                    canvas.restore()
                    drawRect(colors.bgBody, alpha = 1 - transition.value)
                }
            }
            GtFloatingPill(Modifier.align(androidx.compose.ui.Alignment.CenterHorizontally)) {
                GtIconButton(if (list) GtIcons.accountTree else GtIcons.list, if (list) "트리 보기" else "목록으로 보기", { list = !list })
                GtIconButton(GtIcons.fitScreen, "화면 맞춤", { reset() })
                GtIconButton(if (collapsed.isEmpty()) GtIcons.unfoldLess else GtIcons.unfoldMore,
                    if (collapsed.isEmpty()) "모두 접기" else "모두 펼치기", {
                        collapsed = if (collapsed.isEmpty()) MindmapLayout.allParents(root) else emptySet()
                    })
                GtIconButton(GtIcons.download, "내보내기", export)
            }
        }
    }
    selected?.let { n ->
        GtBottomSheet({ selected = null }, "마인드맵") {
            Text(n.label)
            TextButton({ copy(n.label); selected = null }) { Text("복사") }
            TextButton({ ask(n.label); selected = null }) { Text("이 내용 AI에게 질문") }
            Timestamps.parseMs(n.t)?.let { ms -> TextButton({ jump(ms); selected = null }) { Text("${n.t}부터 재생") } }
        }
    }
}
