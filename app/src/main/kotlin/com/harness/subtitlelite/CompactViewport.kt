package com.harness.subtitlelite

import kotlin.math.max

/** 一行实际测量宽度；key 在 P→F 之间保持稳定，宽度由字体的真实测量得到。 */
internal data class CompactBlock(
    val key: String,
    val sourceWidth: Float,
    val targetWidth: Float
)

/** 当前视口内的绘制位置；x 是文本绘制原点，负值表示已经从左侧裁去。 */
internal data class CompactPlacement(
    val index: Int,
    val sourceX: Float,
    val targetX: Float,
    val inCrossGap: Boolean
)

internal data class CompactViewportSnapshot(
    val offset: Float,
    val maximum: Float,
    val following: Boolean,
    val placements: List<CompactPlacement>,
    val anchorKey: String?,
    val anchorFraction: Float
)

/**
 * 收起态双行横向阅读的纯几何。横坐标连续、非循环；段内原文/译文按各自溢出量比例联动，
 * 段间只走共同平移区。宽度由实际字体测量后传入，不用字符数估宽。
 */
internal class CompactViewportState(
    var width: Float,
    var gap: Float = 12f
) {
    private var blocks: List<CompactBlock> = emptyList()
    private var starts = FloatArray(0)
    private var travels = FloatArray(0)
    private var sourceOverflow = FloatArray(0)
    private var targetOverflow = FloatArray(0)
    private var anchorKey: String? = null
    private var anchorFraction = 0f
    private var anchorIndex = 0
    private var livePull = false

    var offset: Float = 0f
        private set
    var following: Boolean = true
        private set
    var maximum: Float = 0f
        private set

    fun blocks(): List<CompactBlock> = blocks

    /** 新事件只在 following 时尾随；手动阅读以段 key+段内比例保存位置，不被更新抢走。 */
    fun update(next: List<CompactBlock>) {
        val oldFollowing = following
        val oldKey = anchorKey
        val oldFraction = anchorFraction
        val oldIndex = anchorIndex
        blocks = next
        recalculate()
        if (oldFollowing) {
            offset = maximum
            anchorKey = blocks.lastOrNull()?.key
            anchorFraction = 1f
            anchorIndex = (blocks.size - 1).coerceAtLeast(0)
            return
        }
        val found = if (oldKey != null) blocks.indexOfFirst { it.key == oldKey } else -1
        // 锚点被淘汰时移到当前剩余的最旧段，而不是静默跟随最新或越界。
        val index = if (found >= 0) found else 0
        val fraction = if (found >= 0) oldFraction else 0f
        anchorKey = blocks.getOrNull(index)?.key
        anchorFraction = fraction
        anchorIndex = index
        offset = if (blocks.isEmpty()) 0f else starts[index] + travels[index] * fraction
        // 若宽度压缩导致位置越界，按当前窗口重新限位；仍不自动恢复 following。
        offset = offset.coerceIn(0f, maximum)
    }

    fun resize(value: Float) {
        val next = value.coerceAtLeast(1f)
        if (next == width) return
        if (!following) saveAnchor(offset)
        width = next
        recalculate()
        if (following) offset = maximum else restoreAnchor()
    }

    /** 横滑一经认领立即锁定；即使当前没有历史、只有临时段也有效。 */
    fun beginUserScroll() {
        if (following) {
            saveAnchor(offset)
            following = false
        }
        livePull = false
    }

    /** 传入手指水平位移。右划 delta>0 更早；负值向更新方向。返回位置是否改变。 */
    fun scrollBy(delta: Float): Boolean {
        if (blocks.isEmpty()) return false
        val before = offset
        val proposed = offset - delta
        // 刚好抵达末端不算“向更新方向主动继续滑”；必须真的有越过末端的位移。
        if (proposed > maximum && delta < 0f) livePull = true
        offset = proposed.coerceIn(0f, maximum)
        if (delta > 0f) livePull = false
        saveAnchor(offset)
        return offset != before
    }

    /** 只在更新方向到末端后仍继续滑，才在抬手时恢复实时。 */
    fun endUserScroll() {
        if (livePull && offset >= maximum && following.not()) {
            following = true
            livePull = false
        }
    }

    fun cancelUserScroll() {
        livePull = false
    }

    /** 展开列表选中了某句，收起时对齐该段开头；后续更新继续按 key 保存位置。 */
    fun readFrom(key: String): Boolean {
        val index = blocks.indexOfFirst { it.key == key }
        if (index < 0) return false
        following = false
        livePull = false
        anchorKey = key
        anchorIndex = index
        anchorFraction = 0f
        offset = starts[index]
        return true
    }

    fun returnLive() {
        following = true
        livePull = false
        offset = maximum
        anchorKey = blocks.lastOrNull()?.key
        anchorFraction = 1f
        anchorIndex = (blocks.size - 1).coerceAtLeast(0)
    }

    /** 轻点只平滑移动到下一段的字素起点，仍在段内时不会跳过当前内容。 */
    fun nextSegmentStart(): Float? {
        if (blocks.isEmpty()) return null
        val index = blocks.indices.firstOrNull { starts[it] > offset + 0.5f } ?: return null
        return starts[index]
    }

    fun snapshot(): CompactViewportSnapshot = CompactViewportSnapshot(
        offset, maximum, following, placements(), anchorKey, anchorFraction
    )

    /**
     * 只给出当前可见及紧邻的块，最多两个；不会拼接全部历史为一张长位图。
     * 在同一段内原文偏移 f/L、译文偏移 f/L，短行不会提前丢出窗口。
     */
    fun placements(): List<CompactPlacement> {
        if (blocks.isEmpty()) return emptyList()
        val at = offset.coerceIn(0f, maximum)
        val result = ArrayList<CompactPlacement>(2)
        for (i in blocks.indices) {
            val start = starts[i]
            val travel = travels[i]
            val end = start + travel
            val gapEnd = end + if (i < blocks.lastIndex) gap else 0f
            if (at < start || at > gapEnd) continue
            if (i < blocks.lastIndex && at >= gapEnd) continue
            if (at <= end) {
                val fraction = if (travel > 0f) ((at - start) / travel).coerceIn(0f, 1f) else 0f
                result += CompactPlacement(
                    i,
                    -fraction * sourceOverflow[i],
                    -fraction * targetOverflow[i],
                    false
                )
            } else {
                val crossed = (at - end).coerceAtMost(gap)
                result += CompactPlacement(
                    i, -sourceOverflow[i] - crossed, -targetOverflow[i] - crossed, true
                )
                if (i + 1 < blocks.size && at < gapEnd) {
                    val entering = width + gap - crossed
                    result += CompactPlacement(i + 1, entering, entering, true)
                }
            }
        }
        if (result.isEmpty() && at >= maximum) {
            val i = blocks.lastIndex
            result += CompactPlacement(i, -sourceOverflow[i], -targetOverflow[i], false)
        }
        return result
    }

    private fun recalculate() {
        val n = blocks.size
        starts = FloatArray(n)
        travels = FloatArray(n)
        sourceOverflow = FloatArray(n)
        targetOverflow = FloatArray(n)
        var cursor = 0f
        for (i in 0 until n) {
            starts[i] = cursor
            val block = blocks[i]
            sourceOverflow[i] = max(0f, block.sourceWidth - width)
            targetOverflow[i] = max(0f, block.targetWidth - width)
            travels[i] = max(sourceOverflow[i], targetOverflow[i])
            cursor += travels[i] + if (i < n - 1) gap else 0f
        }
        maximum = if (n == 0) 0f else max(0f, cursor)
    }

    private fun saveAnchor(value: Float) {
        if (blocks.isEmpty()) {
            anchorKey = null
            anchorIndex = 0
            anchorFraction = 0f
            return
        }
        val at = value.coerceIn(0f, maximum)
        var index = blocks.lastIndex
        for (i in blocks.indices) {
            val start = starts[i]
            val end = start + travels[i] + if (i < blocks.lastIndex) gap else 0f
            if (at < end || i == blocks.lastIndex) {
                index = i
                break
            }
        }
        anchorKey = blocks[index].key
        anchorIndex = index
        anchorFraction = if (travels[index] > 0f) {
            ((at - starts[index]) / travels[index]).coerceIn(0f, 1f)
        } else 0f
    }

    private fun restoreAnchor() {
        if (blocks.isEmpty()) {
            offset = 0f
            return
        }
        val found = anchorKey?.let { key -> blocks.indexOfFirst { it.key == key } } ?: -1
        val index = if (found >= 0) found else anchorIndex.coerceIn(0, blocks.lastIndex)
        offset = (starts[index] + travels[index] * anchorFraction).coerceIn(0f, maximum)
        anchorIndex = index
        anchorKey = blocks[index].key
    }
}
