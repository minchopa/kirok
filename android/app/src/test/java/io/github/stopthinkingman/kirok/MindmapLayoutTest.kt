package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.model.MindNode
import io.github.stopthinkingman.kirok.ui.detail.mindmap.MindmapLayout
import io.github.stopthinkingman.kirok.ui.detail.mindmap.NodeSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MindmapLayoutTest {
    private val measure: (MindNode, Int) -> NodeSize = { n, _ -> NodeSize(width = 10f * n.label.length, height = 20f) }

    private val tree = MindNode(
        "root",
        listOf(
            MindNode("a", listOf(MindNode("a1"), MindNode("a2"))),
            MindNode("bb", listOf(MindNode("b1", listOf(MindNode("deep"))))),
            MindNode("c"),
        ),
    )

    @Test
    fun columnsUseWidestNodePerDepthPlusGap() {
        val p = MindmapLayout.compute(tree, emptySet(), measure)
        val root = p.byId("0")!!
        assertEquals(0f, root.x)
        // depth 1 starts after root width (40) + 48
        assertEquals(88f, p.byId("0/0")!!.x)
        assertEquals(88f, p.byId("0/2")!!.x)
        // depth 2: 88 + widest depth-1 node (bb = 20) + 48
        assertEquals(156f, p.byId("0/0/1")!!.x)
        assertEquals(3, p.nodes.maxOf { it.depth })
    }

    @Test
    fun leavesStackWithSiblingGapAndParentsAreCentered() {
        val p = MindmapLayout.compute(tree, emptySet(), measure)
        val leaves = p.nodes.filter { !it.hasChildren }.sortedBy { it.y }
        assertEquals(listOf("a1", "a2", "deep", "c"), leaves.map { it.node.label })
        leaves.zipWithNext().forEach { (u, v) -> assertEquals(32f, v.y - u.y) } // 20 high + 12 gap
        val a = p.byId("0/0")!!
        assertEquals((p.byId("0/0/0")!!.centerY + p.byId("0/0/1")!!.centerY) / 2, a.centerY)
        val root = p.byId("0")!!
        assertEquals((a.centerY + p.byId("0/2")!!.centerY) / 2, root.centerY)
        assertEquals(0f, p.nodes.minOf { it.y })
        assertEquals(p.nodes.maxOf { it.bottom }, p.height)
        // no two nodes of the same column overlap
        p.nodes.groupBy { it.depth }.values.forEach { col ->
            col.sortedBy { it.y }.zipWithNext().forEach { (u, v) -> assertTrue(v.y >= u.bottom) }
        }
    }

    @Test
    fun branchIndexFollowsLevelOneAncestor() {
        val p = MindmapLayout.compute(tree, emptySet(), measure)
        assertEquals(-1, p.byId("0")!!.branch)
        assertEquals(1, p.byId("0/1/0/0")!!.branch)
        assertEquals("0/1/0", p.byId("0/1/0/0")!!.parentId)
    }

    @Test
    fun collapsedNodesHideTheirSubtree() {
        val p = MindmapLayout.compute(tree, setOf("0/0", "0/1"), measure)
        assertEquals(setOf("0", "0/0", "0/1", "0/2"), p.nodes.map { it.id }.toSet())
        assertTrue(p.byId("0/0")!!.collapsed)
        assertEquals(2, p.byId("0/0")!!.childCount)
        assertFalse(p.byId("0/2")!!.collapsed) // a leaf is never "collapsed"
    }

    @Test
    fun initialStateExpandsTwoLevels() {
        assertEquals(setOf("0/1/0"), MindmapLayout.collapsedBeyond(tree, 2))
        assertEquals(setOf("0/0", "0/1"), MindmapLayout.allParents(tree))
    }

    @Test
    fun fitClampsZoom() {
        val p = MindmapLayout.compute(tree, emptySet(), measure)
        val (s, ox, oy) = MindmapLayout.fit(p, 2000f, 2000f)
        assertEquals(1.25f, s)
        assertEquals((2000f - p.width * s) / 2, ox)
        assertEquals((2000f - p.height * s) / 2, oy)
        assertEquals(0.4f, MindmapLayout.fit(p, 50f, 50f).first)
    }

    @Test
    fun hundredNodesLayOutWithoutOverlap() {
        val big = MindNode("r", (0 until 9).map { i -> MindNode("b$i", (0 until 10).map { j -> MindNode("n$i-$j") }) })
        val p = MindmapLayout.compute(big, emptySet(), measure)
        assertEquals(100, p.nodes.size)
        p.nodes.groupBy { it.depth }.values.forEach { col ->
            col.sortedBy { it.y }.zipWithNext().forEach { (u, v) -> assertTrue(v.y >= u.bottom) }
        }
    }
}
