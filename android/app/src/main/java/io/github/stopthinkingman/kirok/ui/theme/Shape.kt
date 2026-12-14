package io.github.stopthinkingman.kirok.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** Radii: inner 6 · element 10 · container 14 · sheet 28 (top only) · full. */
object GtShapes {
    val inner = RoundedCornerShape(6.dp)
    val element = RoundedCornerShape(10.dp)
    val container = RoundedCornerShape(14.dp)
    val sheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val full = CircleShape

    internal val material = Shapes(
        extraSmall = inner,
        small = element,
        medium = container,
        large = container,
        extraLarge = RoundedCornerShape(28.dp),
    )
}
