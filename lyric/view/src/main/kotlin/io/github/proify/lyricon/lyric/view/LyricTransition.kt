/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.lyric.view

/** 行切换的目标槽位。 */
internal sealed interface LyricSlot {

    /** 歌名标题行。 */
    data object Title : LyricSlot

    /** 一条歌词行。 */
    data class Line(val timed: TimedLine) : LyricSlot
}

/**
 * 一次行切换事务。
 *
 * [source] 是当前可见的视图，同时承载旧内容的 out 与新内容的 in；切换期间它与容器的
 * 冻结状态由 [LyricPlayerView] 管理。世代号用于丢弃被取消或被重定向的旧动画回调。
 */
internal class LyricTransition(
    val generation: Int,
    val source: RichLyricLineView,
    val target: LyricSlot,
    val targetPosition: Long,
    val seekDriven: Boolean,
) {

    /** 事务阶段。 */
    enum class Phase {
        /** 旧内容 out；子视图位置与进度冻结。 */
        OUT,

        /** 新内容与槽位已提交，等待 in。 */
        COMMITTED,

        /** 新内容 in。 */
        IN,
    }

    var phase: Phase = Phase.OUT
}
