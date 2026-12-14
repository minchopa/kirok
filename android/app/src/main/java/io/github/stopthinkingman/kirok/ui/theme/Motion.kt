package io.github.stopthinkingman.kirok.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween

/** Astryx neutral motion: fast 125 ms (press/toggle), medium 300 ms (sheets/tabs), `--ease-standard`. */
object GtMotion {
    const val FAST = 125
    const val MEDIUM = 300
    val easeStandard = CubicBezierEasing(0.24f, 1f, 0.4f, 1f)

    fun <T> fast() = tween<T>(FAST, easing = easeStandard)
    fun <T> medium() = tween<T>(MEDIUM, easing = easeStandard)
}
