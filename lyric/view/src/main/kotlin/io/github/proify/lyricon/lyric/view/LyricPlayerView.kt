/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.lyric.view

import android.animation.LayoutTransition
import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import androidx.annotation.CallSuper
import androidx.core.view.contains
import androidx.core.view.forEach
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.lyric.model.extensions.TimingNavigator
import io.github.proify.lyricon.lyric.model.interfaces.IRichLyricLine
import io.github.proify.lyricon.lyric.view.line.LyricLineView
import io.github.proify.lyricon.lyric.view.yoyo.AnimConfig
import io.github.proify.lyricon.lyric.view.yoyo.AnimSpeed
import io.github.proify.lyricon.lyric.view.yoyo.YoYoAnimation
import io.github.proify.lyricon.lyric.view.yoyo.YoYoPresets
import io.github.proify.lyricon.lyric.view.yoyo.animateUpdate
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 歌词播放视图。
 *
 * 标题行与歌词行共用同一个切换事务：当前可见视图作为切换载体，out 阶段保留旧内容，
 * 内容提交后播放 in。切换期间冻结位置、可见性、帧推进与布局过渡，避免跳字与布局抖动。
 */
open class LyricPlayerView(
    context: Context,
    attributes: AttributeSet? = null,
) : LinearLayout(context, attributes), UpdatableColor {

    companion object {
        private const val MIN_GAP_DURATION: Long = 8 * 1000
        //private const val TAG = "LyricPlayerView"
    }

    private var isTextMode = false
    private var style = LyricViewStyle()

    private var lineList: List<TimedLine>? = null
    private var timingNavigator: TimingNavigator<TimedLine> = emptyNavigator()
    private var interludeTracker = InterludeTracker(MIN_GAP_DURATION)
    private var currentInterlude: InterludeTracker.Interlude? = null
    private var isInInterlude = false

    private val activeLines = mutableListOf<TimedLine>()
    private var titleLine: RichLyricLine? = null
    private var titleView: RichLyricLineView? = null

    /** 是否暂停所有行视图的帧推进。 */
    var animationsPaused: Boolean = false
        private set
    private val textRecycleView by lazy { RichLyricLineView(context) }
    private val defaultLp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

    private val tempMatches = mutableListOf<TimedLine>()

    private var layoutTransitionHandler: LayoutTransitionX? = null

    /** 当前切换事务；非 null 时所有位置/可见性/布局状态由事务独占。 */
    private var transition: LyricTransition? = null

    /** 切换世代，用于丢弃被取消的旧动画回调。 */
    private var switchGeneration = 0

    /** 切换期间收到的最新位置，事务结束后应用。 */
    private var pendingPosition: Long? = null

    /** 切换期间是否收到过 seek，事务结束后按 seek 语义应用。 */
    private var pendingSeek = false

    /** 切换期间发生样式变化，事务结束后统一应用。 */
    private var styleDirty = false

    /** 切换期间发生译文/罗马音开关变化，事务结束后统一应用。 */
    private var displayDirty = false

    /** 切换期间收到的最新配色，事务结束后统一应用，避免动画中改色。 */
    private var pendingColor: Triple<IntArray, IntArray, IntArray>? = null

    /** 切换开始时容器的 minimumHeight，结束后恢复。 */
    private var savedMinHeight = 0

    /** 切换开始时容器的 layoutTransition，结束后恢复。 */
    private var savedLayoutTransition: LayoutTransition? = null

    /** 当前是否处于行切换动画中。 */
    val isTransitioning: Boolean get() = transition != null

    /** 最近一次外部播放位置。 */
    private var lastPosition: Long? = null

    /** 最近一次完成视图同步的位置。 */
    private var lastSyncedPosition: Long? = null

    /** 下一次设置歌曲时使用的进场位置；仅重放同一首歌时由调用方指定。 */
    private var nextSongPosition: Long? = null

    val lyricCountChangeListeners = CopyOnWriteArraySet<LyricCountChangeListener>()

    private val mainPlayListener = object : LyricPlayListener {
        override fun onPlayStarted(view: LyricLineView) = updateViewsVisibility()
        override fun onPlayEnded(view: LyricLineView) = updateViewsVisibility()
        override fun onPlayProgress(view: LyricLineView, total: Float, progress: Float) {}
    }

    private val secondaryPlayListener = object : LyricPlayListener {
        override fun onPlayStarted(view: LyricLineView) {
            view.visibleIfChanged = true; updateViewsVisibility()
        }

        override fun onPlayEnded(view: LyricLineView) = updateViewsVisibility()
        override fun onPlayProgress(view: LyricLineView, total: Float, progress: Float) {}
    }

    private val globalLayoutListener =
        ViewTreeObserver.OnGlobalLayoutListener { updateViewsVisibility() }

    init {
        orientation = VERTICAL
        updateLayoutTransitionHandler()
        gravity = Gravity.CENTER_VERTICAL
    }

    var isDisplayTranslation = true
        private set

    var isDisplayRoma = true
        private set

    var song: Song? = null
        set(value) {
            if (value == null) {
                cancelTransition()
                reset()
                lineList = null
                timingNavigator = emptyNavigator()
                field = value
                return
            }

            if (isTextMode) {
                reset()
                isTextMode = false
            }

            val prepared = SongPreprocessor(style.placeholder).prepare(value)
            titleLine = prepared.title
            lineList = prepared.lines
            timingNavigator = TimingNavigator(prepared.lines.toTypedArray())
            field = value
            lastSyncedPosition = null

            // 切歌落在切换中途：结束旧事务，以当前可见视图为新事务起点。
            if (transition != null) cancelTransition()

            // 默认从开头进场，由 syncViews 播放「当前行 → 标题行」的切换；
            // 重放同一首歌时由 replaySong 指定复用位置。
            val position = nextSongPosition ?: 0L
            nextSongPosition = null
            lastPosition = position
            updatePosition(position)
        }

    var text: String? = null
        set(value) {
            cancelTransition()
            field = value
            if (!isTextMode) {
                reset(); isTextMode = true
            }
            if (value.isNullOrBlank()) {
                removeAllViews(); return
            }

            if (!contains(textRecycleView)) {
                addView(textRecycleView, defaultLp)
                textRecycleView.setAnimationsPaused(animationsPaused)
                updateTextLineViewStyle(style)
            }
            val old = textRecycleView.line
            val speed = AnimSpeed.fromPref(style.animation.speed)
            val preset = YoYoPresets.getById(style.animation.presetId, speed)

            val line = RichLyricLine(
                text = value.lines().first(),
                translation = value.lines().getOrNull(1),
            )

            if (style.animation.enabled && preset != null) {
                animateUpdate(preset, onCompleted = { cancelled ->
                    if (!cancelled) {
                        lyricCountChangeListeners.forEach {
                            it.onLyricTextChanged(old?.text ?: "", value)
                        }
                    }
                }) {
                    textRecycleView.line = line
                    textRecycleView.requestStartMarquee()
                }
            } else {
                textRecycleView.line = line
                textRecycleView.requestStartMarquee()
                lyricCountChangeListeners.forEach { it.onLyricTextChanged(old?.text ?: "", value) }
            }
        }

    /** 暂停或恢复所有行视图的帧推进。 */
    fun setAnimationsPaused(paused: Boolean) {
        if (animationsPaused == paused) return
        animationsPaused = paused
        forEach {
            if (it is RichLyricLineView) it.setAnimationsPaused(paused)
        }
    }

    /** 暂停动画但保留当前内容，供播放暂停时使用。 */
    fun pauseAnimations() {
        cancelTransition()
        setAnimationsPaused(true)
    }

    /** 重放同一首歌（暂停恢复等场景），沿用当前播放位置而不是回到开头。 */
    fun replaySong(song: Song) {
        nextSongPosition = lastPosition ?: 0L
        this.song = song
    }

    fun setStyle(style: LyricViewStyle) {
        this.style = style
        interludeTracker = InterludeTracker(MIN_GAP_DURATION)
        updateTextLineViewStyle(style)
        if (transition != null) {
            styleDirty = true
            return
        }
        applyStyleToViews()
        updateViewsVisibility()
    }

    fun getStyle() = style

    fun setTransitionConfig(config: String?) {
        if (_transitionConfig == config) return
        _transitionConfig = config
        updateLayoutTransitionHandler(config)
        if (transition == null) {
            forEach { if (it is RichLyricLineView) it.setTransitionConfig(config) }
        }
    }

    private var _transitionConfig: String? = null

    fun updateDisplayTranslation(
        displayTranslation: Boolean = isDisplayTranslation,
        displayRoma: Boolean = isDisplayRoma
    ) {
        isDisplayTranslation = displayTranslation
        isDisplayRoma = displayRoma
        if (transition != null) {
            displayDirty = true
            return
        }
        applyDisplayToViews()
        updateViewsVisibility()
    }

    fun seekTo(position: Long) = updatePosition(position, true)

    fun setPosition(position: Long) = updatePosition(position)

    fun reset() {
        cancelTransition()
        switchGeneration++
        lastPosition = null
        lastSyncedPosition = null
        nextSongPosition = null
        titleLine = null
        titleView = null
        removeAllViews()
        activeLines.clear()
        currentInterlude = null
        if (isInInterlude) exitInterludeMode()
        isInInterlude = false
    }

    override fun removeAllViews() {
        layoutTransition = null
        lastVisibilityKey = null
        super.removeAllViews()
    }

    override fun updateColor(primary: IntArray, background: IntArray, highlight: IntArray) {
        style = style.copy(
            primary = style.primary.copy(color = primary),
            secondary = style.secondary.copy(color = primary),
            highlight = Highlight(background, highlight)
        )
        if (transition != null) {
            // 颜色冻结：动画期间不刷新子视图，结束后一次性换成最新配色。
            pendingColor = Triple(primary.copyOf(), background.copyOf(), highlight.copyOf())
            return
        }
        applyColorToViews(primary, background, highlight)
    }

    fun updateViewsVisibility() {
        applyVisibility()
    }

    // --- 位置与切换 ---

    private fun updatePosition(position: Long, seekTo: Boolean = false) {
        if (isTextMode) return
        lastPosition = position

        if (transition != null) {
            // 冻结：只记录位置，等事务结束后一次性应用。
            pendingPosition = position
            if (seekTo) pendingSeek = true
            lastSyncedPosition = position
            return
        }

        if (!seekTo && position == lastSyncedPosition) return
        lastSyncedPosition = position
        navigate(position, seekTo)
    }

    private fun navigate(position: Long, seekTo: Boolean) {
        if (isTextMode) return

        tempMatches.clear()
        timingNavigator.forEachAtOrPrevious(position) { tempMatches.add(it) }
        val targets = tempMatches.toList()

        val firstBegin = lineList?.firstOrNull()?.begin
        val inTitleZone = targets.isEmpty() && titleLine != null &&
                (firstBegin == null || position < firstBegin)

        // 稳定态内容未变：只推进位置，避免每帧重建行内容与进度。
        if (targets.size == activeLines.size &&
            targets.indices.all { activeLines[it].line == targets[it].line }
        ) {
            if (targets.isNotEmpty()) {
                applyPositions(targets, position, seekTo)
                checkInterlude(position, targets)
                return
            }
            val liveTitle = titleView
            if (inTitleZone && liveTitle != null && liveTitle.timedLine == null &&
                liveTitle.isVisible && liveTitle.line?.text == titleLine?.text
            ) {
                checkInterlude(position, emptyList())
                return
            }
        }

        // 多行槽位无法用一个视图承载 out/in，直接同步到稳定态。
        if (targets.size > 1 || activeLines.size > 1) {
            hardSync(targets, position, seekTo)
            return
        }
        val target: LyricSlot? = when {
            targets.size == 1 -> LyricSlot.Line(targets[0])
            inTitleZone -> LyricSlot.Title
            else -> null
        }

        if (target == null) {
            hardSync(emptyList(), position, seekTo)
            return
        }

        val source = currentVisibleView()
        val preset = animationPreset()
        if (source == null || preset == null) {
            hardSync(targets, position, seekTo)
            return
        }

        // 同一内容重新分发（暂停恢复、同一首歌重放）：只接续引用，不重复播动画。
        when (target) {
            is LyricSlot.Line -> if (!source.isTitleLine &&
                source.timedLine?.line?.text == target.timed.line.text
            ) {
                adoptLine(source, target.timed, position, seekTo)
                return
            }

            is LyricSlot.Title -> if (source.isTitleLine &&
                source.line?.text == titleLine?.text
            ) {
                adoptTitle(source, position)
                return
            }
        }

        startTransition(source, target, position, seekTo)
    }

    private fun startTransition(
        source: RichLyricLineView,
        target: LyricSlot,
        position: Long,
        seekTo: Boolean,
    ) {
        val preset = animationPreset() ?: return
        val generation = ++switchGeneration
        val running = LyricTransition(generation, source, target, position, seekTo)
        transition = running
        freezeTransition(source)

        // 只保留参与切换的视图；其它槽位直接移除，避免动画期间残影。
        val others = mutableListOf<RichLyricLineView>()
        forEach { child ->
            if (child is RichLyricLineView && child !== source) others.add(child)
        }
        others.forEach { removeView(it); it.timedLine = null }

        YoYoAnimation.switchContent(
            // 动画载体是整个播放视图：绘制发生在父容器里，滑出文字区可覆盖封面。
            target = this,
            outConfig = preset.first,
            inConfig = preset.second,
            action = {
                val current = transition
                if (current != null && current.generation == generation) {
                    commitTransition(current)
                }
            },
            onCompleted = { _, cancelled ->
                val current = transition
                if (current != null && current.generation == generation) {
                    finishTransition(current, cancelled)
                }
            },
            deferIn = true,
        )
    }

    /** out 结束、in 之前的一次性内容提交；此时视图已完成测量再启动 in。 */
    private fun commitTransition(t: LyricTransition) {
        val view = t.source
        val old = activeLines.toList()

        when (val target = t.target) {
            is LyricSlot.Title -> {
                activeLines.clear()
                titleView = view
                view.timedLine = null
                view.applySlot(titleLine, isTitle = true)
                prepareTitleView(view)
            }

            is LyricSlot.Line -> {
                if (view === titleView) titleView = null
                activeLines.clear()
                activeLines.add(target.timed)
                view.timedLine = target.timed
                view.applySlot(target.timed.line, isTitle = false)
            }
        }

        t.phase = LyricTransition.Phase.IN
        view.visibilityIfChanged = View.VISIBLE
        view.setAnimationsPaused(animationsPaused)
        view.requestStartMarquee()
        if (t.seekDriven) view.seekTo(t.targetPosition) else view.setPosition(t.targetPosition)

        val added = (t.target as? LyricSlot.Line)?.let { listOf(it.timed) }.orEmpty()
        val removed = old.filter { own -> added.none { it.line == own.line } }
        notifyLyricChanged(added, removed)

        // 内容已提交：新行 in 阶段直接使用最新配色，旧行 out 期间保持原色。
        pendingColor?.let { (primary, background, highlight) ->
            applyColorToViews(primary, background, highlight)
        }
        pendingColor = null

        // 内容、字号与次行可见性都已变化，in 开始前强制刷新一次策略。
        invalidateVisibility()
    }

    private fun finishTransition(t: LyricTransition, cancelled: Boolean) {
        transition = null
        resetSelfTransform()
        unfreezeTransition()

        if (styleDirty) {
            styleDirty = false
            applyStyleToViews()
        }
        if (displayDirty) {
            displayDirty = false
            applyDisplayToViews()
        }
        pendingColor?.let { (primary, background, highlight) ->
            applyColorToViews(primary, background, highlight)
        }
        pendingColor = null
        invalidateVisibility()

        lastSyncedPosition = null
        val pending = pendingPosition
        val seek = pendingSeek
        pendingPosition = null
        pendingSeek = false

        if (pending != null) {
            updatePosition(pending, seek)
        } else {
            lastPosition?.let { updatePosition(it, false) }
        }

        if (cancelled) {
            // 取消时内容可能停在旧槽位，按当前稳定状态重建一次，保证一致性。
            hardSync(activeLines.toList(), lastPosition ?: 0L, false)
        }
    }

    /** 取消事务并恢复被冻结的容器状态；不重建内容。 */
    private fun cancelTransition() {
        val running = transition ?: return
        transition = null
        switchGeneration++
        YoYoAnimation.cancelAnimation(this)
        resetSelfTransform()
        restoreFrozenState()

        pendingPosition = null
        pendingSeek = false

        if (styleDirty) {
            styleDirty = false
            applyStyleToViews()
        }
        if (displayDirty) {
            displayDirty = false
            applyDisplayToViews()
        }
        pendingColor?.let { (primary, background, highlight) ->
            applyColorToViews(primary, background, highlight)
        }
        pendingColor = null
        invalidateVisibility()

        forEach { if (it is RichLyricLineView) it.setAnimationsPaused(animationsPaused) }
    }

    /**
     * 标题槽位不参与可见性策略，进入稳定态前把行视图残留的字号、缩放与位移复位。
     */
    private fun prepareTitleView(view: RichLyricLineView) {
        view.main.setTextSize(style.primary.size)
        view.secondary.setTextSize(style.secondary.size)
        view.setRenderScale(1f)
        view.translationY = 0f
        view.main.visibilityIfChanged = View.VISIBLE
        view.visibilityIfChanged = View.VISIBLE
        view.requestStartMarquee()
    }

    /** 复位视图自身被动画库修改过的变换属性。 */
    private fun resetSelfTransform() {
        alpha = 1f
        translationX = 0f
        translationY = 0f
        scaleX = 1f
        scaleY = 1f
        rotation = 0f
        rotationX = 0f
        rotationY = 0f
    }

    private fun freezeTransition(source: RichLyricLineView) {
        savedLayoutTransition = layoutTransition
        layoutTransition = null
        savedMinHeight = minimumHeight
        minimumHeight = maxOf(height, source.measuredHeight)
        forEach { if (it is RichLyricLineView) it.setAnimationsPaused(true) }
    }

    private fun restoreFrozenState() {
        layoutTransition = savedLayoutTransition
        savedLayoutTransition = null
        minimumHeight = savedMinHeight
        savedMinHeight = 0
    }

    private fun unfreezeTransition() {
        restoreFrozenState()
        forEach {
            if (it is RichLyricLineView) {
                it.setTransitionConfig(_transitionConfig)
                it.setAnimationsPaused(animationsPaused)
            }
        }
    }

    /** 直接同步到稳定态（无动画）：用于多行、首次显示与强制重建。 */
    private fun hardSync(targets: List<TimedLine>, position: Long, seekTo: Boolean) {
        val oldLines = activeLines.toList()
        val firstBegin = lineList?.firstOrNull()?.begin
        val showTitle = targets.isEmpty() && titleLine != null &&
                (firstBegin == null || position < firstBegin)

        val desiredTitle = if (showTitle) {
            titleView?.takeIf { it.timedLine == null }?.also { it.setLine(titleLine, true) }
                ?: createTitleView()
        } else {
            null
        }
        val desiredLines = targets.map { timed -> findLineView(timed) ?: createLineView(timed) }

        val keep = mutableSetOf<RichLyricLineView>()
        desiredTitle?.let { keep.add(it) }
        keep.addAll(desiredLines)

        val removedViews = mutableListOf<RichLyricLineView>()
        forEach { child ->
            if (child is RichLyricLineView && child !in keep) removedViews.add(child)
        }
        removedViews.forEach { removeView(it); it.timedLine = null }

        desiredTitle?.let { view ->
            if (view.parent == null) autoAddView(view)
            prepareTitleView(view)
        }

        desiredLines.forEachIndexed { index, view ->
            val timed = targets[index]
            view.timedLine = timed
            view.applySlot(timed.line, isTitle = false)
            if (view.parent == null) autoAddView(view)
            view.visibilityIfChanged = View.VISIBLE
            view.requestStartMarquee()
        }

        titleView = desiredTitle
        activeLines.clear()
        activeLines.addAll(targets)

        val added = targets.filter { timed -> oldLines.none { it.line == timed.line } }
        val removed = oldLines.filter { own -> targets.none { it.line == own.line } }
        notifyLyricChanged(added, removed)

        applyPositions(targets, position, seekTo)
        // 位置会改变 started/finished，刷新放在其后，字号与多行缩放才按新状态计算。
        invalidateVisibility()
        checkInterlude(position, targets)
    }

    /** 同一行的引用接续：内容未变，只更新槽位引用与位置。 */
    private fun adoptLine(
        view: RichLyricLineView,
        timed: TimedLine,
        position: Long,
        seekTo: Boolean,
    ) {
        val old = activeLines.toList()
        view.timedLine = timed
        activeLines.clear()
        activeLines.add(timed)
        if (view === titleView) titleView = null
        view.setLine(timed.line, false)
        if (seekTo) view.seekTo(position) else view.setPosition(position)
        notifyLyricChanged(listOf(timed), old)
        invalidateVisibility()
        checkInterlude(position, listOf(timed))
    }

    private fun adoptTitle(view: RichLyricLineView, position: Long) {
        activeLines.clear()
        titleView = view
        view.timedLine = null
        view.setLine(titleLine, true)
        prepareTitleView(view)
        invalidateVisibility()
    }

    private fun applyPositions(targets: List<TimedLine>, position: Long, seekTo: Boolean) {
        forEach { child ->
            if (child is RichLyricLineView && child.timedLine != null) {
                if (seekTo) child.seekTo(position) else child.setPosition(position)
            }
        }
    }

    private fun currentVisibleView(): RichLyricLineView? {
        titleView?.let { view ->
            if (view.timedLine == null && view.visibility == View.VISIBLE) return view
        }
        activeLines.forEach { timed ->
            findLineView(timed)?.let { view ->
                if (view.visibility == View.VISIBLE) return view
            }
        }
        return null
    }

    private fun findLineView(timed: TimedLine): RichLyricLineView? {
        for (index in 0 until childCount) {
            val view = getChildAtOrNull(index) as? RichLyricLineView ?: continue
            if (view.timedLine?.line == timed.line) return view
        }
        return null
    }

    private fun animationPreset(): Pair<AnimConfig, AnimConfig>? {
        if (!style.animation.enabled) return null
        return YoYoPresets.getById(style.animation.presetId, AnimSpeed.fromPref(style.animation.speed))
    }

    private fun applyStyleToViews() {
        forEach { if (it is RichLyricLineView) it.setStyle(style) }
    }

    private fun applyColorToViews(
        primary: IntArray = style.primary.color,
        background: IntArray = style.highlight.background,
        highlight: IntArray = style.highlight.foreground,
    ) {
        forEach { if (it is UpdatableColor) it.updateColor(primary, background, highlight) }
    }

    private fun applyDisplayToViews() {
        forEach {
            if (it is RichLyricLineView) {
                it.displayTranslation = isDisplayTranslation
                it.displayRoma = isDisplayRoma
            }
        }
    }

    private fun notifyLyricChanged(added: List<TimedLine>, removed: List<TimedLine>) {
        val addedLyrics = added.map { it.line }
        val removedLyrics = removed.map { it.line }
        if (addedLyrics.isEmpty() && removedLyrics.isEmpty()) return
        lyricCountChangeListeners.forEach { it.onLyricChanged(addedLyrics, removedLyrics) }
    }

    private data class VisibilityKey(
        val views: List<RichLyricLineView>,
        val finished: List<Boolean>,
        val secondaryStarted: List<Boolean>,
        val alwaysShowSecondary: List<Boolean>,
        val visible: List<Boolean>,
        val style: LyricViewStyle,
        val isTextMode: Boolean,
        val width: Int,
        val height: Int,
    )

    private var lastVisibilityKey: VisibilityKey? = null

    /** 丢弃可见性缓存后重算；内容或槽位数量变化时必须走这里。 */
    private fun invalidateVisibility() {
        lastVisibilityKey = null
        applyVisibility()
    }

    private fun applyVisibility() {
        // out 阶段由事务独占，避免布局策略覆盖正在 out 的载体；
        // 内容提交之后允许正常刷新，保证新行一开始就有正确的字号/可见性。
        if (transition?.phase == LyricTransition.Phase.OUT) return

        val children = slotViews()
        if (children.isEmpty()) return

        val key = VisibilityKey(
            views = children,
            finished = children.map { it.main.isFinished },
            secondaryStarted = children.map { it.secondary.isStarted },
            alwaysShowSecondary = children.map { it.alwaysShowSecondary },
            visible = children.map { it.visibility == View.VISIBLE },
            style = style,
            isTextMode = isTextMode,
            width = width,
            height = height,
        )
        if (key == lastVisibilityKey) return
        lastVisibilityKey = key

        ViewVisibilityPolicy.apply(ViewVisibilityPolicy.Input(children, style))
        invalidate()
    }

    /** 稳定态下交给可见性策略的行视图，按开始时间排序。 */
    private fun slotViews(): List<RichLyricLineView> {
        if (isTextMode) {
            return if (contains(textRecycleView)) listOf(textRecycleView) else emptyList()
        }
        return (0 until childCount)
            .mapNotNull { getChildAtOrNull(it) as? RichLyricLineView }
            .filter { it.timedLine != null }
            .sortedBy { it.timedLine?.line?.begin ?: Long.MAX_VALUE }
    }

    private fun checkInterlude(position: Long, matches: List<TimedLine>) {
        val resolved = interludeTracker.evaluate(position, matches, currentInterlude)
        if (resolved == currentInterlude) return

        if (currentInterlude != null && resolved == null) {
            currentInterlude = null
            isInInterlude = false
            exitInterludeMode()
        } else if (resolved != null) {
            currentInterlude = resolved
            isInInterlude = true
            enteringInterludeMode(resolved.duration)
        }
    }

    @CallSuper
    protected open fun enteringInterludeMode(duration: Long) {
    }

    @CallSuper
    protected open fun exitInterludeMode() {
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateViewsVisibility()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        viewTreeObserver.removeOnGlobalLayoutListener(globalLayoutListener)
        reset()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnGlobalLayoutListener(globalLayoutListener)
    }

    // --- helpers ---

    private fun createLineView(timed: TimedLine) = RichLyricLineView(
        context,
        displayTranslation = isDisplayTranslation,
        displayRoma = isDisplayRoma,
        enableRelativeProgress = style.primary.relativeProgress,
        enableRelativeProgressHighlight = style.primary.relativeHighlight,
    ).apply {
        timedLine = timed
        setLine(timed.line, false)
        setAnimationsPaused(this@LyricPlayerView.animationsPaused)
        setStyle(style)
        setMainLyricPlayListener(mainPlayListener)
        setSecondaryLyricPlayListener(secondaryPlayListener)
        setTransitionConfig(_transitionConfig)
    }

    private fun createTitleView() = RichLyricLineView(
        context,
        displayTranslation = isDisplayTranslation,
        displayRoma = isDisplayRoma,
        enableRelativeProgress = style.primary.relativeProgress,
        enableRelativeProgressHighlight = style.primary.relativeHighlight,
    ).apply {
        setLine(titleLine, true)
        setAnimationsPaused(this@LyricPlayerView.animationsPaused)
        setStyle(style)
        setMainLyricPlayListener(mainPlayListener)
        setSecondaryLyricPlayListener(secondaryPlayListener)
        setTransitionConfig(_transitionConfig)
    }

    private fun autoAddView(view: RichLyricLineView) {
        if (layoutTransition == null && isNotEmpty()) layoutTransition = layoutTransitionHandler
        addView(view, defaultLp)
    }

    private fun updateTextLineViewStyle(style: LyricViewStyle) {
        textRecycleView.setStyle(style)
    }

    private fun updateLayoutTransitionHandler(config: String? = LayoutTransitionX.TRANSITION_CONFIG_SMOOTH) {
        layoutTransitionHandler =
            LayoutTransitionX(config).apply { setAnimateParentHierarchy(true) }
        layoutTransition = null
    }

    private fun emptyNavigator() = TimingNavigator<TimedLine>(emptyArray())

    interface LyricCountChangeListener {
        fun onLyricTextChanged(old: String, new: String)
        fun onLyricChanged(news: List<IRichLyricLine>, removes: List<IRichLyricLine>)
    }
}
