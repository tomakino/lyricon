/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.lyric.view.yoyo

import android.animation.Animator
import android.view.View
import com.daimajia.androidanimations.library.YoYo

object YoYoAnimation {

    private const val KEY_ANIM_LOCK = 0x7F_114514
    private const val KEY_ANIM_HANDLE = 0x7F_191981

    fun <T : View> switchContent(
        target: T,
        outConfig: AnimConfig,
        inConfig: AnimConfig,
        action: (T) -> Unit,
        onCompleted: (T, Boolean) -> Unit = { _, _ -> },
        deferIn: Boolean = false,
    ) {
        cancelAnimation(target)
        target.setTag(KEY_ANIM_LOCK, true)

        val outHandle = YoYo.with(outConfig.technique)
            .duration(outConfig.duration)
            .interpolate(outConfig.interpolator)
            .withListener(object : Animator.AnimatorListener {
                override fun onAnimationStart(p0: Animator) {}
                override fun onAnimationRepeat(p0: Animator) {}
                override fun onAnimationCancel(p0: Animator) {
                    target.setTag(KEY_ANIM_LOCK, false)
                }

                override fun onAnimationEnd(p0: Animator) {
                    if (target.getTag(KEY_ANIM_LOCK) != true) return

                    // 执行内容更新
                    action(target)

                    if (!deferIn) {
                        playIn(target, inConfig, onCompleted)
                    } else {
                        // 内容提交后等一帧，让测量/布局先完成再启动 in。
                        target.post {
                            if (target.getTag(KEY_ANIM_LOCK) == true) {
                                playIn(target, inConfig, onCompleted)
                            }
                        }
                    }
                }
            })
            .playOn(target)

        target.setTag(KEY_ANIM_HANDLE, outHandle)
    }

    private fun <T : View> playIn(
        target: T,
        inConfig: AnimConfig,
        onCompleted: (T, Boolean) -> Unit,
    ) {
        val inHandle = YoYo.with(inConfig.technique)
            .duration(inConfig.duration)
            .interpolate(inConfig.interpolator)
            .withListener(object : Animator.AnimatorListener {
                override fun onAnimationStart(p0: Animator) {}
                override fun onAnimationRepeat(p0: Animator) {}
                override fun onAnimationCancel(p0: Animator) {
                    target.setTag(KEY_ANIM_LOCK, false)
                    target.setTag(KEY_ANIM_HANDLE, null)
                    onCompleted(target, true)
                }

                override fun onAnimationEnd(p0: Animator) {
                    target.setTag(KEY_ANIM_LOCK, false)
                    target.setTag(KEY_ANIM_HANDLE, null)
                    onCompleted(target, false)
                }
            })
            .playOn(target)

        target.setTag(KEY_ANIM_HANDLE, inHandle)
    }

    fun cancelAnimation(target: View) {
        val handle = target.getTag(KEY_ANIM_HANDLE) as? YoYo.YoYoString
        handle?.stop(true)
        target.setTag(KEY_ANIM_HANDLE, null)
        target.setTag(KEY_ANIM_LOCK, false)
    }
}

/**
 * 歌词行更新扩展
 * @param preset 使用 [YoYoPresets] 中的预设组合
 */
fun <T : View> T.animateUpdate(
    preset: Pair<AnimConfig, AnimConfig>,
    onCompleted: (cancelled: Boolean) -> Unit = {},
    block: T.() -> Unit
) {
    YoYoAnimation.switchContent(
        target = this,
        outConfig = preset.first,
        inConfig = preset.second,
        action = { it.block() },
        onCompleted = { _, cancelled -> onCompleted(cancelled) },
    )
}