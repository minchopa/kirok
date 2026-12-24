package io.github.stopthinkingman.kirok.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.GtSpace

enum class Tone { NEUTRAL, INFO, SUCCESS, WARNING, ERROR }

data class ToneColors(val bg: Color, val fg: Color, val strong: Color)

@Composable
fun toneColors(t: Tone): ToneColors {
    val c = Gt.colors
    return when (t) {
        Tone.NEUTRAL -> ToneColors(c.bgMuted, c.textSecondary, c.textSecondary)
        Tone.INFO -> ToneColors(c.infoMuted, c.textBlue, c.accent)
        Tone.SUCCESS -> ToneColors(c.successMuted, c.textGreen, c.success)
        Tone.WARNING -> ToneColors(c.warningMuted, c.textYellow, c.warning)
        Tone.ERROR -> ToneColors(c.errorMuted, c.textRed, c.error)
    }
}

@Composable
fun GtIcon(@DrawableRes res: Int, contentDescription: String?, modifier: Modifier = Modifier, tint: Color = Gt.colors.textPrimary, size: Dp = 24.dp) {
    Icon(painterResource(res), contentDescription, modifier.size(size), tint = tint)
}

/** Centers content and caps it at 640dp (Fold inner screen / tablets). */
fun Modifier.gtContentWidth(max: Dp = GtSpace.maxContentWidth): Modifier =
    this.fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = max)

/** bgCard, 14dp radius, 1dp border, 16dp padding. Selected: accent 1.5dp border + accentMuted fill. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GtCard(
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(GtSpace.cardPadding),
    shape: Shape = GtShapes.container,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Gt.colors
    val clickable = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(onClick = { onClick?.invoke() }, onLongClick = onLongClick)
    } else Modifier
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) c.accentMuted else c.bgCard)
            .border(if (selected) 1.5.dp else GtSpace.border, if (selected) c.accent else c.border, shape)
            .then(clickable)
            .padding(contentPadding),
        content = content,
    )
}

/** Pill badge: muted tone background + strong text. [pulsing] animates a dot for in-progress states. */
@Composable
fun GtBadge(text: String, tone: Tone = Tone.NEUTRAL, modifier: Modifier = Modifier, pulsing: Boolean = false, @DrawableRes icon: Int? = null) {
    val tc = toneColors(tone)
    Row(
        modifier.heightIn(min = 22.dp).clip(GtShapes.inner).background(tc.bg).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (pulsing) {
            val a by rememberInfiniteTransition(label = "badge").animateFloat(
                0.3f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "dot",
            )
            Box(Modifier.size(6.dp).alpha(a).clip(GtShapes.full).background(tc.fg))
        }
        icon?.let { GtIcon(it, null, tint = tc.fg, size = 14.dp) }
        Text(text, style = Gt.type.caption, color = tc.fg, maxLines = 1)
    }
}

/** Card-shaped notice: 4dp tone bar + icon + text + one action. */
@Composable
fun GtBanner(
    title: String,
    body: String? = null,
    tone: Tone = Tone.WARNING,
    @DrawableRes icon: Int = io.github.stopthinkingman.kirok.ui.theme.GtIcons.warning,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = Gt.colors
    val tc = toneColors(tone)
    Row(
        modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(GtShapes.container).background(c.bgCard)
            .border(GtSpace.border, c.border, GtShapes.container),
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(tc.strong))
        Row(Modifier.weight(1f).padding(GtSpace.md), horizontalArrangement = Arrangement.spacedBy(GtSpace.md)) {
            GtIcon(icon, null, tint = tc.strong, size = 22.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = Gt.type.label, color = c.textPrimary)
                body?.let { Text(it, style = Gt.type.supporting, color = c.textSecondary) }
                if (actionText != null && onAction != null) {
                    GtButton(actionText, onAction, variant = ButtonVariant.Ghost, size = ButtonSize.Sm, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
    }
}

@Composable
fun GtEmptyState(
    @DrawableRes icon: Int,
    title: String,
    body: String? = null,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = Gt.colors
    Column(
        modifier.fillMaxWidth().padding(horizontal = GtSpace.xxl, vertical = GtSpace.x4),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(GtSpace.md),
    ) {
        Box(Modifier.size(64.dp).clip(GtShapes.full).background(c.bgMuted), contentAlignment = Alignment.Center) {
            GtIcon(icon, null, tint = c.textSecondary, size = 32.dp)
        }
        Text(title, style = Gt.type.h3, color = c.textPrimary, textAlign = TextAlign.Center)
        body?.let { Text(it, style = Gt.type.supporting, color = c.textSecondary, textAlign = TextAlign.Center) }
        if (actionText != null && onAction != null) {
            Spacer(Modifier.height(GtSpace.xs))
            GtButton(actionText, onAction)
        }
    }
}

/** Shimmering placeholder block. */
@Composable
fun GtSkeleton(modifier: Modifier = Modifier, height: Dp = 16.dp, shape: Shape = GtShapes.inner) {
    val c = Gt.colors
    val a by rememberInfiniteTransition(label = "skeleton").animateFloat(
        0.45f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "shimmer",
    )
    Box(modifier.height(height).clip(shape).alpha(a).background(c.skeleton))
}

@Composable
fun GtSectionHeader(text: String, modifier: Modifier = Modifier, count: Int? = null, trailing: @Composable (() -> Unit)? = null) {
    val c = Gt.colors
    Row(modifier.fillMaxWidth().padding(top = GtSpace.lg, bottom = GtSpace.sm), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = Gt.type.supporting.copy(fontWeight = io.github.stopthinkingman.kirok.ui.theme.GtType.W600), color = c.textSecondary)
        count?.let { Text("  $it", style = Gt.type.supporting, color = c.textDisabled) }
        Spacer(Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
fun GtText(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    Text(text, modifier, style = Gt.type.body, color = Gt.colors.textPrimary, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
