package com.harness.subtitlelite

/** 主线程一次更新窗口所用的只读结果；它来自一个不可变的实时快照与一个列表版本。 */
internal data class OverlayReadState(
    val mainVisible: Boolean,
    val expanded: Boolean,
    val onlyExpandButton: Boolean,
    val showLivePartial: Boolean,
    val livePartial: String,
    val displayedEntry: CaptionEntry?,
    val anchorSeq: Long?,
    val following: Boolean,
    val unreadFinals: Int,
    val notice: String?,
    val historyVersion: Long,
    val size: Int,
    val oldestSeq: Long?,
    val newestSeq: Long?,
    val liveDraft: CaptionDraft? = null,
    /** 无当前可见文字时仍保留自适应底板：近透明、2085×100 目标并按安全区限幅。 */
    val idleVisible: Boolean = false,
    /** 当前识别会话实际是否启用翻译；纯原文会话不保留译文行与等待状态。 */
    val translationEnabled: Boolean = true,
    /** 会话级“显示译文”热切换；只影响展示，翻译仍按原授权继续。 */
    val showTranslation: Boolean = true
) {
    val controlsVisible: Boolean get() = mainVisible || onlyExpandButton
}

/**
 * 只属于本次识别会话的阅读状态：跟随/回看、锚点、未读计数和实时过期计时。
 * 不调用网络，不写历史；新句、精修和译文只通过同一份不可变快照进入这里。
 */
internal class OverlayReader(
    private val history: CaptionHistory,
    private val liveTimeoutMs: Long = 7_000L
) {
    companion object {
        const val EVICTION_NOTICE = "更早字幕已移出缓存"
        const val OVERFLOW_NOTICE = "字幕事件积压，部分内容可能缺失"
    }

    var following: Boolean = true
        private set
    var anchorSeq: Long? = null
        private set
    var unreadFinals: Int = 0
        private set
    var expanded: Boolean = false
        private set
    var dragging: Boolean = false
        private set
    var transientNotice: String? = null
        private set

    private var lastRead: CaptionHistoryRead? = null
    private var timersActive = false
    private var seenPartialRevision = -1L
    private var seenFinalSeq = 0L
    private var seenFinalRevision = -1L
    private var seenFinalCount = 0L
    private var partialUntil = 0L
    private var finalUntil = 0L

    fun entries(): List<CaptionEntry> = lastRead?.view?.entries ?: history.view().entries

    fun live(): CaptionLiveSnapshot = lastRead?.live ?: history.snapshot()

    fun listVersion(): Long = lastRead?.view?.version ?: history.view().version

    /** 与最近一次 observe 同一帧的不可变读写结果；展示层不得再单独调用 history.snapshot()。 */
    fun frameRead(): CaptionHistoryRead = lastRead ?: history.read()

    fun observe(now: Long): OverlayReadState {
        lastNow = now
        val read = history.read()
        lastRead = read
        updateUnread(read.live)
        if (!following && !read.live.closed && !read.live.engineStopped) {
            val anchor = anchorSeq
            if (anchor == null || read.view.entries.none { it.seq == anchor }) {
                val oldest = read.view.oldestSeq
                if (oldest != null) {
                    anchorSeq = oldest
                    transientNotice = EVICTION_NOTICE
                } else if (read.live.liveDraft == null) {
                    anchorSeq = null
                    following = true
                    unreadFinals = 0
                    seenFinalCount = read.live.finalCount
                }
            }
        }
        if (liveTimersAllowed() && !read.live.closed && !read.live.engineStopped) {
            updateTimers(read.live, now)
        } else {
            timersActive = false
        }
        return buildState(read.live).copy(
            liveDraft = read.live.liveDraft,
            translationEnabled = read.live.translationEnabled,
            showTranslation = read.live.showTranslation
        )
    }

    fun tapAdvance(): Boolean {
        if (expanded) return false
        val read = freshRead()
        val entries = read.view.entries
        if (entries.isEmpty()) return false
        if (following) {
            enterReading(entries.last().seq, read.live)
            return true
        }
        val index = entries.indexOfFirst { it.seq == anchorSeq }
        if (index >= 0 && index + 1 < entries.size) {
            anchorSeq = entries[index + 1].seq
            transientNotice = null
            return true
        }
        return false
    }

    fun swipeOlder(): Boolean {
        if (expanded) return false
        val read = freshRead()
        val entries = read.view.entries
        if (entries.isEmpty()) return false
        if (following) {
            enterReading(entries.last().seq, read.live)
            return true
        }
        val index = entries.indexOfFirst { it.seq == anchorSeq }
        if (index > 0) {
            anchorSeq = entries[index - 1].seq
            transientNotice = null
            return true
        }
        return false
    }

    fun swipeNewer(): Boolean {
        if (expanded || following) return false
        val read = freshRead()
        val entries = read.view.entries
        val index = entries.indexOfFirst { it.seq == anchorSeq }
        if (index >= 0 && index + 1 < entries.size) {
            anchorSeq = entries[index + 1].seq
            transientNotice = null
            return true
        }
        return returnLive()
    }

    fun returnLive(): Boolean {
        val changed = !following || anchorSeq != null || unreadFinals != 0
        following = true
        anchorSeq = null
        unreadFinals = 0
        transientNotice = null
        timersActive = false
        lastRead?.live?.let { seenFinalCount = it.finalCount }
        return changed
    }

    fun anchorAt(seq: Long): Boolean {
        val read = freshRead()
        if (read.view.entries.none { it.seq == seq }) return false
        if (following) {
            following = false
            unreadFinals = 0
            seenFinalCount = read.live.finalCount
        }
        anchorSeq = seq
        transientNotice = null
        timersActive = false
        return true
    }

    /** 用户主动上翻后锁定首行，不让后续新句把列表强制拉回末尾。 */
    fun lockUserScroll(firstVisibleSeq: Long) {
        val read = freshRead()
        if (read.view.entries.none { it.seq == firstVisibleSeq }) return
        following = false
        anchorSeq = firstVisibleSeq
        if (unreadFinals == 0) seenFinalCount = read.live.finalCount
        timersActive = false
    }

    fun setExpanded(value: Boolean) {
        if (expanded == value) return
        expanded = value
        timersActive = false
    }

    fun beginDrag() {
        dragging = true
        timersActive = false
    }

    /** 收起态连续横滚认领后停止实时过期与新 F 自动跟随；草稿本身也能停在任意位置。 */
    fun lockCompactReading() {
        val read = freshRead()
        if (following) {
            following = false
            anchorSeq = read.view.entries.lastOrNull()?.seq
            unreadFinals = 0
            seenFinalCount = read.live.finalCount
        }
        transientNotice = null
        timersActive = false
    }

    fun endDrag() {
        dragging = false
        timersActive = false
    }

    /** 重新显示（打开悬浮开关或取回权限）后，从当前内容重新计 7 秒，不延长旧截止。 */
    fun onShown() {
        timersActive = false
    }

    /** 暂时移除全部窗口时暂停到期；历史、锚点和阅读状态不改。 */
    fun onHidden() {
        timersActive = false
    }

    private fun freshRead(): CaptionHistoryRead {
        val read = history.read()
        lastRead = read
        updateUnread(read.live)
        return read
    }

    private fun enterReading(seq: Long, live: CaptionLiveSnapshot) {
        following = false
        anchorSeq = seq
        unreadFinals = 0
        seenFinalCount = live.finalCount
        transientNotice = null
        timersActive = false
    }

    private fun updateUnread(live: CaptionLiveSnapshot) {
        if (following) {
            seenFinalCount = live.finalCount
            unreadFinals = 0
        } else if (live.finalCount > seenFinalCount) {
            val delta = live.finalCount - seenFinalCount
            unreadFinals = (unreadFinals.toLong() + delta).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            seenFinalCount = live.finalCount
        }
    }

    private fun liveTimersAllowed(): Boolean = following && !expanded && !dragging

    private fun updateTimers(live: CaptionLiveSnapshot, now: Long) {
        if (!timersActive) {
            timersActive = true
            seenPartialRevision = live.partialRevision
            seenFinalSeq = live.finalEntry?.seq ?: 0L
            seenFinalRevision = live.finalEntry?.revision ?: -1L
            partialUntil = if (live.partial.isNotEmpty()) now + liveTimeoutMs else 0L
            finalUntil = if (live.finalEntry != null) now + liveTimeoutMs else 0L
            return
        }
        if (live.partialRevision != seenPartialRevision) {
            seenPartialRevision = live.partialRevision
            partialUntil = if (live.partial.isNotEmpty()) now + liveTimeoutMs else 0L
        }
        val entry = live.finalEntry
        val seq = entry?.seq ?: 0L
        val revision = entry?.revision ?: -1L
        if (seq != seenFinalSeq || (entry != null && revision != seenFinalRevision)) {
            seenFinalSeq = seq
            seenFinalRevision = revision
            finalUntil = if (entry != null) now + liveTimeoutMs else 0L
        }
    }

    private fun buildState(live: CaptionLiveSnapshot): OverlayReadState {
        val entries = lastRead?.view?.entries.orEmpty()
        val notice = buildNotice(live)
        if (live.closed || live.engineStopped) {
            return OverlayReadState(false, expanded, false, false, "", null, anchorSeq, following, unreadFinals,
                notice, listVersion(), entries.size, lastRead?.view?.oldestSeq, lastRead?.view?.newestSeq)
        }
        if (!following) {
            val entry = entries.firstOrNull { it.seq == anchorSeq }
            return OverlayReadState(entry != null || live.liveDraft != null, expanded, false, false, "", entry, anchorSeq, false,
                unreadFinals, notice, listVersion(), entries.size,
                lastRead?.view?.oldestSeq, lastRead?.view?.newestSeq)
        }
        if (expanded) {
            return OverlayReadState(true, true, false, false, "", null, null, true, 0, notice,
                listVersion(), entries.size, lastRead?.view?.oldestSeq, lastRead?.view?.newestSeq)
        }
        if (dragging) {
            return liveState(live, partialVisible = live.partial.isNotEmpty(),
                finalVisible = live.finalEntry != null, notice = notice)
        }
        if (timersActive) {
            val now = lastNow
            val partialVisible = now < partialUntil && live.partial.isNotEmpty()
            val finalVisible = now < finalUntil && live.finalEntry != null
            if (partialVisible || finalVisible) {
                return liveState(live, partialVisible, finalVisible, notice)
            }
        }
        return if (live.size > 0) {
            OverlayReadState(false, false, true, false, "", null, null, true, 0, notice,
                listVersion(), entries.size, lastRead?.view?.oldestSeq, lastRead?.view?.newestSeq)
                .copy(idleVisible = true)
        } else OverlayReadState(false, false, false, false, "", null, null, true, 0, notice,
            listVersion(), entries.size, lastRead?.view?.oldestSeq, lastRead?.view?.newestSeq)
            .copy(idleVisible = true)
    }

    private fun liveState(live: CaptionLiveSnapshot, partialVisible: Boolean, finalVisible: Boolean, notice: String?): OverlayReadState {
        val shown = live.finalEntry?.takeIf { finalVisible }
        return OverlayReadState(
            mainVisible = true, expanded = false, onlyExpandButton = false,
            showLivePartial = partialVisible, livePartial = if (partialVisible) live.partial else "",
            displayedEntry = shown, anchorSeq = null, following = true, unreadFinals = 0, notice = notice,
            historyVersion = listVersion(), size = live.size, oldestSeq = lastRead?.view?.oldestSeq,
            newestSeq = lastRead?.view?.newestSeq
        )
    }

    private fun buildNotice(live: CaptionLiveSnapshot): String? {
        val parts = mutableListOf<String>()
        transientNotice?.let { parts += it }
        if (live.overflowDropped > 0) parts += OVERFLOW_NOTICE
        return parts.takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    private var lastNow: Long = 0L
}
