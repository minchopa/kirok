package io.github.stopthinkingman.kirok.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.ui.theme.GtSpace

/**
 * Screen frame: bgBody, large title app bar that collapses on scroll, snackbar host. Content should apply
 * [gtContentWidth] so it never stretches beyond 640dp.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GtScaffold(
    title: String,
    modifier: Modifier = Modifier,
    large: Boolean = true,
    navigationIcon: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    topBar: (@Composable () -> Unit)? = null,
    floatingActionButton: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    snackbarHostState: SnackbarHostState? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val c = Gt.colors
    val behavior = if (large) largeTopBarBehavior() else TopAppBarDefaults.pinnedScrollBehavior()
    val colors = TopAppBarDefaults.topAppBarColors(
        containerColor = c.bgBody, scrolledContainerColor = c.bgSurface,
        titleContentColor = c.textPrimary, navigationIconContentColor = c.textPrimary, actionIconContentColor = c.textPrimary,
    )
    Scaffold(
        modifier = modifier.nestedScroll(behavior.nestedScrollConnection),
        containerColor = c.bgBody,
        contentColor = c.textPrimary,
        topBar = topBar ?: {
            if (large) LargeTopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { navigationIcon?.invoke() },
                actions = actions, colors = colors, scrollBehavior = behavior,
            ) else TopAppBar(
                title = { BarTitle(title) },
                navigationIcon = { navigationIcon?.invoke() },
                actions = actions, colors = colors, scrollBehavior = behavior,
            )
        },
        floatingActionButton = floatingActionButton,
        bottomBar = bottomBar,
        snackbarHost = { snackbarHostState?.let { SnackbarHost(it) } },
        content = content,
    )
}

/** One line as always; where that would be cut off (a narrow window, a large font) two lines of a size that fits. */
@Composable
private fun BarTitle(title: String) = BoxWithConstraints {
    val base = Gt.type.h3
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val width = constraints.maxWidth
    val (style, lines) = remember(title, base, density, width) {
        val high = with(density) { 60.dp.roundToPx() }
        fun fits(s: TextStyle, lines: Int) = measurer.measure(title, s, maxLines = lines, constraints = Constraints(maxWidth = width))
            .let { !it.hasVisualOverflow && it.size.height <= high }
        if (fits(base, 1)) base to 1
        else generateSequence(1f) { it - 0.05f }.takeWhile { it >= 0.4f }
            .map { base.copy(fontSize = base.fontSize * it, lineHeight = base.fontSize * it * 1.2f) }
            .firstOrNull { fits(it, 2) }?.let { it to 2 } ?: (base to 1)
    }
    Text(title, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable
fun GtBackButton(onBack: () -> Unit) = GtIconButton(GtIcons.arrowBack, "뒤로", onBack)

/**
 * Bottom sheet for every choice/edit UI (replaces AlertDialog pickers): 28dp top radius, 36×4 handle, h2 title +
 * close, scrolling body, fixed bottom action area, keyboard aware.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GtBottomSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    scrollable: Boolean = true,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
    headerTrailing: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = Gt.colors
    // Too low for a title, buttons and a readable text at once (a split window, a phone on its side, a large font):
    // all of it scrolls together. Only the modifiers differ, so an open sheet keeps its state when the window changes.
    val low = scrollable && LocalConfiguration.current.let { it.screenHeightDp / it.fontScale } < LOW_WINDOW_DP
    val scroll = rememberScrollState()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = GtShapes.sheet,
        containerColor = c.bgPopover,
        contentColor = c.textPrimary,
        scrimColor = c.scrim,
        tonalElevation = 0.dp,
        sheetMaxWidth = GtSpace.maxContentWidth,
        dragHandle = {
            Box(Modifier.padding(top = 10.dp, bottom = 6.dp).size(36.dp, 4.dp).clip(GtShapes.full).background(c.borderEmphasized))
        },
        contentWindowInsets = { WindowInsets(0) },
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().then(if (low) Modifier.verticalScroll(scroll) else Modifier)) {
            if (title != null) {
                Row(
                    Modifier.fillMaxWidth().padding(start = GtSpace.xl, end = GtSpace.sm, top = GtSpace.xs, bottom = GtSpace.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(title, style = Gt.type.h2, color = c.textPrimary, modifier = Modifier.weight(1f))
                    headerTrailing?.invoke(this)
                    GtIconButton(GtIcons.close, "닫기", onDismiss, tint = c.textSecondary)
                }
            }
            Column(
                // Without a limit of height a weight means no height at all, so there is none while the whole sheet scrolls.
                (if (low) Modifier else Modifier.weight(1f, fill = false))
                    .then(if (scrollable && !low) Modifier.verticalScroll(scroll) else Modifier)
                    .padding(horizontal = GtSpace.xl),
                verticalArrangement = Arrangement.spacedBy(GtSpace.md),
                content = content,
            )
            if (actions != null) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = GtSpace.xl, vertical = GtSpace.md),
                    verticalArrangement = Arrangement.spacedBy(GtSpace.sm),
                    content = actions,
                )
            } else Spacer(Modifier.height(GtSpace.xl))
        }
    }
}

private const val LOW_WINDOW_DP = 480

/** Destructive confirmation: icon + title + body + two stacked buttons (primary on top). */
@Composable
fun GtConfirmDialog(
    title: String,
    body: String,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    @DrawableRes icon: Int = GtIcons.delete,
    destructive: Boolean = true,
    dismissText: String = "취소",
) {
    val c = Gt.colors
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 400.dp).fillMaxWidth().clip(GtShapes.container).background(c.bgPopover).verticalScroll(rememberScrollState()).padding(GtSpace.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(GtSpace.md),
        ) {
            val tone = if (destructive) toneColors(Tone.ERROR) else toneColors(Tone.INFO)
            Box(Modifier.size(52.dp).clip(GtShapes.full).background(tone.bg), contentAlignment = Alignment.Center) {
                GtIcon(icon, null, tint = tone.strong, size = 28.dp)
            }
            Text(title, style = Gt.type.h3, color = c.textPrimary, textAlign = TextAlign.Center)
            Text(body, style = Gt.type.supporting, color = c.textSecondary, textAlign = TextAlign.Center)
            Spacer(Modifier.height(GtSpace.xs))
            GtButton(
                confirmText, onConfirm, Modifier.fillMaxWidth(),
                variant = if (destructive) ButtonVariant.Destructive else ButtonVariant.Primary, size = ButtonSize.Lg,
            )
            GtButton(dismissText, onDismiss, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary, size = ButtonSize.Lg)
        }
    }
}

/** Floating "pill" holding a few compact actions (mind map controls). */
@Composable
fun GtFloatingPill(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val c = Gt.colors
    Row(
        modifier
            .shadow(4.dp, GtShapes.full)
            .clip(GtShapes.full).background(c.bgPopover).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun GtSpacerW(w: androidx.compose.ui.unit.Dp) = Spacer(Modifier.width(w))
