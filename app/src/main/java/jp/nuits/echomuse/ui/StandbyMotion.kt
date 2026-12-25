package jp.nuits.echomuse.ui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import kotlin.random.Random

/**
 * Prevents burn-in: nudges everything by a few pixels every 30 seconds, and every 5 to 10 minutes
 * fades out and swaps the sides of the clock column and the agenda panel.
 */
internal class StandbyMotion(
    private val panel: View,
    private val lake: View,
    private val shade: View,
    private val main: View,
    private val agenda: View,
    private val mainShift: Float,
    private val agendaShift: Float,
) {
    private var swapped = false
    private var held = false
    private var nextSwap = 0L
    private var nextShift = 0L
    private var drift = 0
    private val shifts = listOf(4f to -3f, -3f to 4f, 3f to 3f, -4f to -4f)
    private val animator = ValueAnimator.ofFloat(0f, 1f)

    fun touch(down: Boolean) {
        held = down
        if (down) animator.pause() else animator.resume()
    }

    fun stop() {
        panel.animate().cancel()
        if (animator.isStarted) animator.end()
        held = false
        nextSwap = 0L
    }

    fun tick(active: Boolean, night: Boolean) {
        if (!active) {
            stop()
            return
        }
        if (held || animator.isStarted) return
        val now = SystemClock.uptimeMillis()
        if (nextSwap == 0L) {
            nextSwap = now + Random.nextLong(300_000, 600_001)
            nextShift = now + 30_000
        }
        if (now >= nextSwap) {
            nextSwap = now + Random.nextLong(300_000, 600_001)
            swap(night)
        } else if (now >= nextShift) {
            val (x, y) = shifts[drift]
            drift = (drift + 1) % shifts.size
            panel.animate().translationX(x).translationY(y).setDuration(2000).start()
            nextShift = now + 30_000
        }
    }

    private fun swap(night: Boolean) {
        swapped = !swapped
        animator.duration = if (night) 3200 else 1800
        animator.removeAllUpdateListeners()
        animator.addUpdateListener {
            val t = it.animatedFraction
            val x = if (swapped) t else 1f - t
            lake.translationX = 55 - 110 * x
            shade.alpha = x
            val alpha = kotlin.math.abs(1f - 2f * t)
            main.alpha = alpha
            agenda.alpha = alpha
            // Move only while invisible, so the two halves never cross each other.
            if (t >= .5f) {
                main.translationX = if (swapped) mainShift else 0f
                agenda.translationX = if (swapped) agendaShift else 0f
            }
        }
        animator.start()
    }
}
