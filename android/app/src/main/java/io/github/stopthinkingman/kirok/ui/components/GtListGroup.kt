package io.github.stopthinkingman.kirok.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.GtType

/**
 * Rows grouped in one card with 1dp separators (inset 16dp) between them. Rows that emit nothing are skipped,
 * so conditional rows never leave a stray divider.
 */
@Composable
fun GtListGroup(
    modifier: Modifier = Modifier,
    title: String? = null,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    val c = Gt.colors
    val dividers = remember { mutableListOf<Int>() }
    Column(modifier.fillMaxWidth()) {
        title?.let {
            Text(
                it, style = Gt.type.supporting.copy(fontWeight = GtType.W600), color = c.textSecondary,
                modifier = Modifier.padding(start = GtSpace.xs, top = GtSpace.lg, bottom = GtSpace.sm),
            )
        }
        Layout(
            content,
            Modifier.fillMaxWidth().clip(GtShapes.container).background(c.bgCard)
                .border(GtSpace.border, c.border, GtShapes.container)
                .drawWithContent {
                    drawContent()
                    val inset = 16.dp.toPx()
                    dividers.forEach { y ->
                        drawLine(c.border, Offset(inset, y.toFloat()), Offset(size.width, y.toFloat()), strokeWidth = 1.dp.toPx())
                    }
                },
        ) { measurables, constraints ->
            val placeables = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
            val h = placeables.sumOf { it.height }
            layout(constraints.maxWidth, h) {
                dividers.clear()
                var y = 0
                placeables.forEachIndexed { i, p ->
                    if (i > 0 && p.height > 0) dividers += y
                    p.placeRelative(0, y)
                    y += p.height
                }
            }
        }
        footer?.let {
            Text(it, style = Gt.type.caption.copy(fontWeight = GtType.W400), color = c.textSecondary, modifier = Modifier.padding(start = GtSpace.xs, top = GtSpace.sm, end = GtSpace.xs))
        }
    }
}

/** Tells [content] whether less than [enough] is left at a font of normal size: things beside each other go below each other then. */
@Composable
fun GtFit(enough: Dp, content: @Composable (tight: Boolean) -> Unit) =
    BoxWithConstraints { content(maxWidth / LocalDensity.current.fontScale < enough) }

/** Leading 40dp muted circle icon + title + supporting text + trailing (switch / value / chevron). Min 56dp. */
@Composable
fun GtListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    @DrawableRes icon: Int? = null,
    iconTint: Color? = null,
    titleColor: Color? = null,
    value: String? = null,
    chevron: Boolean = false,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = Gt.colors
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = GtSpace.lg, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GtSpace.md),
    ) {
        icon?.let {
            Box(Modifier.size(40.dp).clip(GtShapes.full).background(c.bgMuted), contentAlignment = Alignment.Center) {
                GtIcon(it, null, tint = iconTint ?: c.textSecondary, size = 22.dp)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Gt.type.body, color = if (!enabled) c.textDisabled else titleColor ?: c.textPrimary)
            subtitle?.let { Text(it, style = Gt.type.supporting, color = if (enabled) c.textSecondary else c.textDisabled) }
        }
        value?.let { Text(it, style = Gt.type.supporting, color = c.textSecondary) }
        trailing?.let { CompositionLocalProvider(LocalRowTitle provides title, content = it) }
        if (chevron) GtIcon(GtIcons.chevronRight, null, tint = c.textDisabled, size = 22.dp)
    }
}
