package io.github.stopthinkingman.kirok.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import io.github.stopthinkingman.kirok.ui.components.GtIconButton
import io.github.stopthinkingman.kirok.ui.components.GtSwitch
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.LocalGtColors
import io.github.stopthinkingman.kirok.ui.theme.LocalSwitchOnColor
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.github.stopthinkingman.kirok.ui.theme.grouped

/*
 * Building blocks of the settings screens: light gray page, white (dark: #1C1C1E) cards with large round corners, thin
 * inset separators, round colored icons, value under the title and the switch at the right end. Text is never cut:
 * every row grows with the font size. Shared by the category list, every detail pane and the voice screens.
 */

private val GroupShape = RoundedCornerShape(22.dp)
private val BadgeSize = 32.dp
private val RowPadding = 18.dp
private val RowMinHeight = 56.dp

/** Type scale: page title 24sp, row title 17sp, secondary/value 14sp, footer 14sp, section header 13sp. */
internal object SettingsType {
    val title = TextStyle(fontSize = 17.sp, lineHeight = 23.sp, letterSpacing = (-0.2).sp)
    val secondary = TextStyle(fontSize = 14.sp, lineHeight = 19.sp)
    val header = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
    val footer = TextStyle(fontSize = 14.sp, lineHeight = 19.sp)
    val pageTitle = TextStyle(fontSize = 24.sp, lineHeight = 31.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp)
}

/**
 * Settings-family theme scope: body = grouped background, cards = grouped card, borders = separator. Screens that
 * still use [io.github.stopthinkingman.kirok.ui.components.GtListGroup] inherit the look.
 */
@Composable
fun SettingsTheme(content: @Composable () -> Unit) {
    val base = Gt.colors
    val g = base.grouped
    val colors = remember(base) {
        base.copy(bgBody = g.background, bgCard = g.card, bgSurface = if (base.isDark) g.card else base.bgSurface, border = g.separator)
    }
    CompositionLocalProvider(LocalGtColors provides colors, LocalSwitchOnColor provides g.switchOn, content = content)
}

/** Short secondary header above a group. */
@Composable
fun SettingsSectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = SettingsType.header, color = Gt.colors.grouped.header,
        modifier = modifier.semantics { heading() }.padding(start = RowPadding, end = RowPadding, top = 20.dp, bottom = GtSpace.sm),
    )
}

/** Short explanation under a group. */
@Composable
fun SettingsFooter(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = SettingsType.footer, color = Gt.colors.grouped.header,
        modifier = modifier.padding(start = RowPadding, end = RowPadding, top = GtSpace.sm),
    )
}

/**
 * One rounded card of rows with thin separators inset on both sides. Children that emit nothing are skipped, so
 * conditional rows never leave a stray separator. [header] also names the group for search results.
 */
@Composable
fun SettingsGroup(
    modifier: Modifier = Modifier,
    header: String? = null,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    val g = Gt.colors.grouped
    val dividers = remember { mutableListOf<Int>() }
    CompositionLocalProvider(LocalSettingsGroupName provides header) {
        Column(modifier.fillMaxWidth().settingsAnchor(null)) {
            header?.let { SettingsSectionHeader(it) } ?: Spacer(Modifier.height(14.dp))
            Layout(
                content,
                Modifier.fillMaxWidth().clip(GroupShape).background(g.card)
                    .drawWithContent {
                        drawContent()
                        val inset = RowPadding.toPx()
                        dividers.forEach { y ->
                            drawLine(g.separator, Offset(inset, y.toFloat()), Offset(size.width - inset, y.toFloat()), strokeWidth = 1.dp.toPx())
                        }
                    },
            ) { measurables, constraints ->
                val placeables = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
                val h = placeables.sumOf { it.height }
                layout(constraints.maxWidth, h) {
                    dividers.clear()
                    var y = 0
                    var placedAny = false
                    placeables.forEach { p ->
                        if (placedAny && p.height > 0) dividers += y
                        if (p.height > 0) placedAny = true
                        p.placeRelative(0, y)
                        y += p.height
                    }
                }
            }
            footer?.let { SettingsFooter(it) }
        }
    }
}

/** Free-form content (existing panels, forms) inside a grouped card. */
@Composable
fun SettingsCard(modifier: Modifier = Modifier, header: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    SettingsGroup(modifier, header, footer) {
        Column(Modifier.fillMaxWidth().padding(RowPadding), verticalArrangement = Arrangement.spacedBy(GtSpace.sm), content = content)
    }
}

/** Round colored badge with a white glyph. */
@Composable
fun SettingsIconBadge(@DrawableRes icon: Int, color: Color, modifier: Modifier = Modifier, size: Dp = BadgeSize) {
    Box(modifier.size(size).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
        GtIcon(icon, null, tint = Color.White, size = size * 0.625f)
    }
}

@Composable
private fun RowTexts(title: String, subtitle: String?, value: String?, enabled: Boolean, titleColor: Color?, modifier: Modifier) {
    val c = Gt.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(title, style = SettingsType.title, color = if (!enabled) c.textDisabled else titleColor ?: c.textPrimary)
        value?.let { Text(it, style = SettingsType.secondary, color = if (enabled) c.grouped.link else c.textDisabled) }
        subtitle?.let { Text(it, style = SettingsType.secondary, color = if (enabled) c.grouped.header else c.textDisabled) }
    }
}

/**
 * Settings row: title, current [value] and [subtitle] below it, custom trailing (button, check) and/or chevron. For a
 * switch use [SettingsSwitchRow].
 */
@Composable
fun SettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    chevron: Boolean = false,
    enabled: Boolean = true,
    titleColor: Color? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().settingsAnchor(title).heightIn(min = RowMinHeight)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier.semantics(mergeDescendants = trailing == null) {})
            .padding(start = RowPadding, end = if (chevron) 12.dp else RowPadding, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowTexts(title, subtitle, value, enabled, titleColor, Modifier.weight(1f))
        trailing?.let {
            Spacer(Modifier.size(GtSpace.sm))
            it()
        }
        if (chevron) GtIcon(GtIcons.chevronRight, null, tint = Gt.colors.grouped.chevron, size = 22.dp)
    }
}

/** Row with a switch: the whole row toggles, so a screen reader reads title and state as one item. */
@Composable
fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier.fillMaxWidth().settingsAnchor(title).heightIn(min = RowMinHeight)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = RowPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowTexts(title, subtitle, null, enabled, null, Modifier.weight(1f))
        Spacer(Modifier.size(GtSpace.md))
        GtSwitch(checked, null, enabled = enabled)
    }
}

/** One choice of a list where exactly one is on. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun SettingsChoiceRow(title: String, selected: Boolean, modifier: Modifier = Modifier, badge: String? = null, subtitle: String? = null, onSelect: () -> Unit) {
    Row(
        modifier.fillMaxWidth().settingsAnchor(title).heightIn(min = RowMinHeight)
            .selectable(selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = RowPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            // The badge goes below the title where the two do not fit on one line.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
                Text(title, style = SettingsType.title, color = Gt.colors.textPrimary)
                badge?.let { Text(it, Modifier.align(Alignment.CenterVertically), style = SettingsType.secondary.copy(fontWeight = FontWeight.SemiBold), color = Gt.colors.grouped.link) }
            }
            subtitle?.let { Text(it, style = SettingsType.secondary, color = Gt.colors.grouped.header) }
        }
    }
}

/** Entry of the category list. [selected] is null in the one-pane layout, where no category is open beside the list. Beside an open
 * category the list has smaller icons and closer rows, with [inset] around their contents. */
@Composable
fun SettingsCategoryRow(title: String, @DrawableRes icon: Int, color: Color, value: String?, selected: Boolean?, inset: Dp? = null, onClick: () -> Unit) {
    val beside = inset != null
    val c = Gt.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(if (selected == true) c.grouped.selected else Color.Transparent)
            .then(if (selected != null) Modifier.selectable(selected, role = Role.Tab, onClick = onClick) else Modifier.clickable(role = Role.Button, onClick = onClick))
            .heightIn(min = if (beside) 50.dp else 60.dp).padding(horizontal = inset ?: 14.dp, vertical = if (beside) GtSpace.xxs else GtSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsIconBadge(icon, color, size = if (beside) 26.dp else BadgeSize)
        Spacer(Modifier.size(if (beside) 14.5.dp else 16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = SettingsType.title.copy(fontWeight = if (selected == true) FontWeight.Bold else FontWeight.Normal), color = c.textPrimary)
            value?.let { Text(it, style = SettingsType.secondary, color = c.grouped.header) }
        }
    }
}

/** One line of [SettingsSummaryCard]: small glyph (green when [ok]) + secondary text. */
data class SummaryLine(@DrawableRes val icon: Int, val text: String, val ok: Boolean)

/** Status card: glyph + bold one-line state ("키록 0원 모드"), then short lines with small glyphs. */
@Composable
fun SettingsSummaryCard(@DrawableRes icon: Int, title: String, lines: List<SummaryLine>, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val g = Gt.colors.grouped
    Column(
        modifier.padding(top = GtSpace.xs).fillMaxWidth().clip(GroupShape).background(g.card)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier.semantics(mergeDescendants = true) {})
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GtIcon(icon, null, tint = g.blue, size = 24.dp)
            Spacer(Modifier.size(10.dp))
            Text(title, style = SettingsType.title.copy(fontWeight = FontWeight.Bold), color = Gt.colors.textPrimary)
        }
        lines.forEach { line ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                GtIcon(line.icon, null, tint = if (line.ok) g.green else g.gray, size = 20.dp, modifier = Modifier.padding(horizontal = 2.dp))
                Spacer(Modifier.size(10.dp))
                Text(line.text, style = SettingsType.secondary, color = g.header)
            }
        }
    }
}

/** Title line of a page or pane. [onBack] is null for the right pane, which has nowhere to go back to. [start]: space before the bar's content. */
@Composable
internal fun SettingsTitleBar(title: String, onBack: (() -> Unit)?, start: Dp? = null) {
    Row(
        Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).heightIn(min = 64.dp)
            .padding(start = start ?: if (onBack == null) 30.dp else 6.dp, end = GtSpace.lg, top = GtSpace.s6, bottom = GtSpace.s6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        onBack?.let { GtIconButton(GtIcons.arrowBack, "뒤로", it) }
        Text(title, Modifier.weight(1f).semantics { heading() }, style = SettingsType.pageTitle, color = Gt.colors.textPrimary)
    }
}

/** Page frame: title line and one scrolling column of cards. Used as a full page and as the right pane. */
@Composable
internal fun SettingsPage(
    title: String, onBack: (() -> Unit)?, messages: SnackbarHostState? = null, content: @Composable ColumnScope.() -> Unit,
) {
    SettingsTheme {
        Scaffold(
            containerColor = Gt.colors.grouped.background,
            contentColor = Gt.colors.textPrimary,
            snackbarHost = { messages?.let { SnackbarHost(it) } },
            topBar = { SettingsTitleBar(title, onBack) },
        ) { padding ->
            Column(
                Modifier.padding(padding).consumeWindowInsets(padding).imePadding().gtContentWidth(SettingsPanes.MAX_DETAIL.dp).verticalScroll(rememberScrollState())
                    .padding(start = SettingsPanes.DETAIL_MARGIN.dp, end = SettingsPanes.DETAIL_MARGIN.dp, bottom = GtSpace.x3),
                content = content,
            )
        }
    }
}
