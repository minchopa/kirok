package io.github.stopthinkingman.kirok.ui.detail.mindmap

import io.github.stopthinkingman.kirok.data.model.MindNode

/** Width/height in dp (layout is density independent; the view multiplies by density). */
data class NodeSize(val width: Float, val height: Float)

data class PlacedNode(
    /** Path id: "0" = root, "0/2" = third child of the root, … (stable across collapse/expand). */
    val id: String,
    val node: MindNode,
    val depth: Int,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val parentId: String?,
    /** Index of the level-1 branch this node belongs to (-1 for the root): picks the branch color. */
    val branch: Int,
    val collapsed: Boolean,
) {
    val hasChildren: Boolean get() = node.children.isNotEmpty()
    val childCount: Int get() = node.children.size
    val centerY: Float get() = y + height / 2
    val right: Float get() = x + width
    val bottom: Float get() = y + height
}

data class MindmapPlacement(val nodes: List<PlacedNode>, val width: Float, val height: Float) {
    fun byId(id: String): PlacedNode? = nodes.firstOrNull { it.id == id }
}

/**
 * Horizontal tree layout (root on the left, children to the right). Pure, so it is unit-tested.
 *
 * - Columns: every depth gets the width of its widest visible node, plus [levelGap] between columns.
 * - Rows: leaves are stacked top to bottom with [siblingGap]; a parent is centered on the span of its
 *   children (or occupies its own height when collapsed / a leaf).
 */
object MindmapLayout {
    const val LEVEL_GAP = 48f
    const val SIBLING_GAP = 12f

    fun compute(
        root: MindNode,
        collapsed: Set<String>,
        measure: (MindNode, Int) -> NodeSize,
        levelGap: Float = LEVEL_GAP,
        siblingGap: Float = SIBLING_GAP,
    ): MindmapPlacement {
        // 1) measure visible nodes and the widest node per depth
        data class Visit(val id: String, val node: MindNode, val depth: Int, val parent: String?, val branch: Int, val size: NodeSize)
        val visits = mutableListOf<Visit>()
        val kids = mutableMapOf<String, List<String>>()
        fun walk(n: MindNode, id: String, depth: Int, parent: String?, branch: Int) {
            visits += Visit(id, n, depth, parent, branch, measure(n, depth))
            if (id in collapsed) { kids[id] = emptyList(); return }
            kids[id] = n.children.mapIndexed { i, c ->
                val cid = "$id/$i"
                walk(c, cid, depth + 1, id, if (depth == 0) i else branch)
                cid
            }
        }
        walk(root, "0", 0, null, -1)
        val byId = visits.associateBy { it.id }
        val colWidth = visits.groupBy { it.depth }.mapValues { (_, v) -> v.maxOf { it.size.width } }
        val maxDepth = colWidth.keys.maxOrNull() ?: 0
        val colX = FloatArray(maxDepth + 1)
        for (d in 1..maxDepth) colX[d] = colX[d - 1] + (colWidth[d - 1] ?: 0f) + levelGap

        // 2) vertical placement: post-order, leaves consume rows
        val y = mutableMapOf<String, Float>()
        var cursor = 0f
        fun place(id: String): Pair<Float, Float> { // returns (top, bottom) of the subtree
            val v = byId.getValue(id)
            val children = kids[id].orEmpty()
            if (children.isEmpty()) {
                val top = cursor
                y[id] = top
                cursor = top + v.size.height + siblingGap
                return top to top + v.size.height
            }
            var top = Float.MAX_VALUE
            var bottom = -Float.MAX_VALUE
            val centers = mutableListOf<Float>()
            for (c in children) {
                val (t, b) = place(c)
                top = minOf(top, t); bottom = maxOf(bottom, b)
                centers += y.getValue(c) + byId.getValue(c).size.height / 2
            }
            val center = (centers.first() + centers.last()) / 2
            var nodeTop = center - v.size.height / 2
            if (nodeTop < top) {
                // A parent taller than its children's span: push the whole subtree down.
                val shift = top - nodeTop
                shiftSubtree(id, shift, kids, y)
                nodeTop += shift
                bottom += shift
                top += shift
                cursor = maxOf(cursor, bottom + siblingGap)
            }
            y[id] = nodeTop
            cursor = maxOf(cursor, nodeTop + v.size.height + siblingGap)
            return minOf(top, nodeTop) to maxOf(bottom, nodeTop + v.size.height)
        }
        place("0")

        val nodes = visits.map { v ->
            PlacedNode(
                id = v.id, node = v.node, depth = v.depth,
                x = colX[v.depth], y = y.getValue(v.id),
                width = v.size.width, height = v.size.height,
                parentId = v.parent, branch = v.branch,
                collapsed = v.id in collapsed && v.node.children.isNotEmpty(),
            )
        }
        val minY = nodes.minOf { it.y }
        val shifted = if (minY != 0f) nodes.map { it.copy(y = it.y - minY) } else nodes
        return MindmapPlacement(
            nodes = shifted,
            width = shifted.maxOf { it.right },
            height = shifted.maxOf { it.bottom },
        )
    }

    private fun shiftSubtree(id: String, dy: Float, kids: Map<String, List<String>>, y: MutableMap<String, Float>) {
        kids[id].orEmpty().forEach { c ->
            y[c] = y.getValue(c) + dy
            shiftSubtree(c, dy, kids, y)
        }
    }

    /** Initial state: expanded down to [levels] (root = level 0), deeper parents collapsed. */
    fun collapsedBeyond(root: MindNode, levels: Int): Set<String> {
        val out = mutableSetOf<String>()
        fun walk(n: MindNode, id: String, depth: Int) {
            if (n.children.isEmpty()) return
            if (depth >= levels) { out += id; return }
            n.children.forEachIndexed { i, c -> walk(c, "$id/$i", depth + 1) }
        }
        walk(root, "0", 0)
        return out
    }

    /** All parent ids (for "모두 접기"); the root stays open. */
    fun allParents(root: MindNode): Set<String> = collapsedBeyond(root, 1)

    /** Scale + offset that fits the placement into a viewport (clamped to the zoom range). */
    fun fit(p: MindmapPlacement, viewportW: Float, viewportH: Float, padding: Float = 24f, minScale: Float = 0.4f, maxScale: Float = 2.5f): Triple<Float, Float, Float> {
        if (p.width <= 0 || p.height <= 0 || viewportW <= 0 || viewportH <= 0) return Triple(1f, padding, padding)
        val s = minOf((viewportW - 2 * padding) / p.width, (viewportH - 2 * padding) / p.height, 1.25f).coerceIn(minScale, maxScale)
        val ox = (viewportW - p.width * s) / 2
        val oy = (viewportH - p.height * s) / 2
        return Triple(s, ox, oy)
    }
}
