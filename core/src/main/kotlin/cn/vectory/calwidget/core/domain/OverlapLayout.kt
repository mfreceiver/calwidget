package cn.vectory.calwidget.core.domain

import java.time.Instant

/** 时间轴重叠排布的单个结果：所在列、所属簇总列数，以及向右可扩展的跨度（列数）。 */
data class LayoutSlot(val index: Int, val column: Int, val columns: Int, val span: Int)

/**
 * 经典列分配算法（docs/DESIGN.md §7.1）：有交集的事件聚成连通簇，簇内贪心分列（同一列内无交集），并尽量向右扩展跨度宽度。
 * 输入为任意顺序的 [start, end) 区间；输出与输入顺序一一对应。
 */
object OverlapLayout {
    fun assign(intervals: List<Pair<Instant, Instant>>): List<LayoutSlot> {
        if (intervals.isEmpty()) return emptyList()
        val order = intervals.withIndex()
            .sortedWith(compareBy({ it.value.first }, { it.value.second }))
            .map { Ordered(it.index, it.value.first, it.value.second) }
        val result = arrayOfNulls<LayoutSlot>(intervals.size)
        var cluster: MutableList<Ordered> = ArrayList()
        var clusterEnd = order[0].end
        for (o in order) {
            val s = o.start
            val e = o.end
            if (cluster.isNotEmpty() && s >= clusterEnd) {
                layoutCluster(cluster, result)
                cluster = ArrayList()
                clusterEnd = e
            } else {
                if (e > clusterEnd) clusterEnd = e
            }
            cluster.add(o)
        }
        if (cluster.isNotEmpty()) layoutCluster(cluster, result)
        @Suppress("UNCHECKED_CAST")
        return (result as Array<LayoutSlot?>).map { it!! }
    }

    private data class Ordered(val index: Int, val start: Instant, val end: Instant)

    private fun layoutCluster(cluster: List<Ordered>, result: Array<LayoutSlot?>) {
        // 列分配：放入第一个「最后结束时间 <= 本区间开始」的列，否则新开一列
        val columnLastEnd = ArrayList<Instant>()
        val columns = IntArray(cluster.size)
        for ((i, o) in cluster.withIndex()) {
            var col = columnLastEnd.indexOfFirst { !it.isAfter(o.start) }
            if (col < 0) {
                col = columnLastEnd.size
                columnLastEnd += o.end
            } else {
                columnLastEnd[col] = o.end
            }
            columns[i] = col
        }
        val total = columnLastEnd.size
        // 跨度：向右扩展到下一个「会在该列中本事件结束之前开始的事件」所在列之前
        for (i in cluster.indices) {
            val o = cluster[i]
            var span = 1
            while (columns[i] + span < total) {
                val nextCol = columns[i] + span
                val blocked = cluster.indices.any { j -> columns[j] == nextCol && cluster[j].start < o.end }
                if (blocked) break
                span++
            }
            result[o.index] = LayoutSlot(o.index, columns[i], total, span)
        }
    }
}
