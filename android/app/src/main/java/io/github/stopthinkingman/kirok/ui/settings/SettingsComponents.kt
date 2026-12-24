package io.github.stopthinkingman.kirok.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.GtType
import io.github.stopthinkingman.kirok.ui.theme.LocalGtColors
import io.github.stopthinkingman.kirok.ui.theme.LocalSwitchOnColor
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.ui.input.nestedscroll.nestedScroll
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.components.largeTopBarBehavior
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.github.stopthinkingman.kirok.ui.theme.grouped

/*
 * iOS Settings style building blocks ("Inset Grouped"): grouped background, 14dp rounded white/#1C1C1E cards, short
 * secondary section headers, 0.5dp separators inset to the text start, 29dp colored icon badges, one-line titles,
 * trailing value + chevron or switch. Shared by the main settings screen and every settings sub-screen.
 */

private val GroupShape = RoundedCornerShape(14.dp)
private val BadgeShape = RoundedCornerShape(7.dp)
private val BadgeSize = 28.dp
private val RowPadding = 16.dp
private val BadgeGap = 12.dp
private val RowMinHeight = 52.dp

/** iOS Settings style type scale: row title 17sp, secondary/value 15sp, section header & footer 13sp. */
internal object SettingsType {
    val title = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = (-0.4).sp)
    val secondary = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = (-0.2).sp)
    val header = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    val footer = TextStyle(fontSize = 13.sp, lineHeight = 20.sp)
    val largeTitle = TextStyle(fontSize = 33.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1.0).sp)
    val navTitle = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
}

/** Separator inset for groups whose rows carry an icon badge: line starts where the title text starts. */
val SettingsIconInset: Dp = RowPadding + BadgeSize + BadgeGap

/**
 * Settings-family theme scope: body = grouped background, cards = grouped card, borders = separator. Screens that
 * still use [io.github.stopthinkingman.kirok.ui.components.GtListGroup] (e.g. the backup screen) inherit the look.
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

/** Short secondary header above a group (iOS caption tone). */
@Composable
fun SettingsSectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = SettingsType.header, color = Gt.colors.grouped.header,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(start = RowPadding, end = RowPadding, top = 21.dp, bottom = GtSpace.s6),
    )
}

/** Short explanation under a group. */
@Composable
fun SettingsFooter(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = SettingsType.footer, color = Gt.colors.grouped.header,
        modifier = modifier.padding(start = RowPadding, end = RowPadding, top = 7.dp),
    )
}

/**
 * One rounded card of rows with 0.5dp separators from [dividerInset] to the right edge. Children that emit nothing
 * are skipped, so conditional rows never leave a stray separator.
 */
@Composable
fun SettingsGroup(
    modifier: Modifier = Modifier,
    header: String? = null,
    footer: String? = null,
    dividerInset: Dp = RowPadding,
    content: @Composable () -> Unit,
) {
    val g = Gt.colors.grouped
    val dividers = remember { mutableListOf<Int>() }
    Column(modifier.fillMaxWidth()) {
        header?.let { SettingsSectionHeader(it) } ?: Spacer(Modifier.height(21.dp))
        Layout(
            content,
            Modifier.fillMaxWidth().clip(GroupShape).background(g.card)
                .drawWithContent {
                    drawContent()
                    val inset = dividerInset.toPx()
                    val stroke = 0.5.dp.toPx()
                    dividers.forEach { y ->
                        drawLine(g.separator, Offset(inset, y.toFloat()), Offset(size.width, y.toFloat()), strokeWidth = stroke)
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

/** Free-form content (existing panels, forms) inside a grouped card. */
@Composable
fun SettingsCard(modifier: Modifier = Modifier, header: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    SettingsGroup(modifier, header, footer) {
        Column(Modifier.fillMaxWidth().padding(RowPadding), verticalArrangement = Arrangement.spacedBy(GtSpace.sm), content = content)
    }
}

/** 28dp (7dp radius) rounded-square system-tint badge with a white glyph. */
@Composable
fun SettingsIconBadge(@DrawableRes icon: Int, color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(BadgeSize).clip(BadgeShape).background(color), contentAlignment = Alignment.Center) {
        GtIcon(icon, null, tint = Color.White, size = 20.dp)
    }
}

/**
 * Settings row: optional badge, one-line title (optional short subtitle for live status in sub-screens), trailing
 * value, custom trailing (switch/button) and/or chevron. Minimum 48dp touch height. Superset of `GtListRow`.
 */
@Composable
fun SettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    badgeColor: Color? = null,
    subtitle: String? = null,
    value: String? = null,
    chevron: Boolean = false,
    enabled: Boolean = true,
    titleColor: Color? = null,
    onClick: (() -> Unit)? = null,
    titleLines: Int = 1,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = Gt.colors
    Row(
        modifier.fillMaxWidth().heightIn(min = RowMinHeight)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = RowPadding, end = if (chevron) 10.dp else RowPadding, top = GtSpace.s6, bottom = GtSpace.s6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let {
            SettingsIconBadge(it, badgeColor ?: c.grouped.gray)
            Spacer(Modifier.size(BadgeGap))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = SettingsType.title, maxLines = titleLines, overflow = TextOverflow.Ellipsis,
                color = if (!enabled) c.textDisabled else titleColor ?: c.textPrimary)
            subtitle?.let { Text(it, style = SettingsType.secondary, color = if (enabled) c.grouped.header else c.textDisabled) }
        }
        value?.let {
            Text(it, style = SettingsType.secondary, color = c.grouped.header, maxLines = 1, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End, modifier = Modifier.padding(start = GtSpace.sm).widthIn(max = 180.dp))
        }
        trailing?.let {
            Spacer(Modifier.size(GtSpace.sm))
            it()
        }
        if (chevron) GtIcon(GtIcons.chevronRight, null, tint = c.grouped.chevron, size = 22.dp)
    }
}

/** One line of [SettingsSummaryCard]: small glyph (green when [ok]) + secondary text. */
data class SummaryLine(@DrawableRes val icon: Int, val text: String, val ok: Boolean)

/**
 * Top status card (iOS Settings style summary header): tinted glyph + bold one-line state ("키록 0원 모드"), then short
 * lines with small glyphs for transcription, PC bridge and backup. Tapping it opens [onClick].
 */
@Composable
fun SettingsSummaryCard(
    @DrawableRes icon: Int, title: String, lines: List<SummaryLine>, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, titleLines: Int = 1,
) {
    val g = Gt.colors.grouped
    Column(
        modifier.padding(top = GtSpace.sm).fillMaxWidth().clip(GroupShape).background(g.card)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GtIcon(icon, null, tint = g.blue, size = 24.dp)
            Spacer(Modifier.size(10.dp))
            Text(title, style = SettingsType.title.copy(fontWeight = FontWeight.Bold), color = Gt.colors.textPrimary,
                maxLines = titleLines, overflow = TextOverflow.Ellipsis)
        }
        lines.forEach { line ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                GtIcon(line.icon, null, tint = if (line.ok) g.green else g.gray, size = 20.dp, modifier = Modifier.padding(horizontal = 2.dp))
                Spacer(Modifier.size(10.dp))
                Text(line.text, style = SettingsType.secondary, color = g.header, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * Settings page frame: grouped background, large 33sp title on the home screen; sub-screens get an iOS-style bar
 * with a "‹ [backLabel]" link-tinted back button and a centered title.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPage(
    title: String, onBack: () -> Unit, large: Boolean = false, backLabel: String = "설정",
    messages: SnackbarHostState? = null, content: @Composable ColumnScope.() -> Unit,
) {
    SettingsTheme {
        val g = Gt.colors.grouped
        val barColors = TopAppBarDefaults.topAppBarColors(
            containerColor = g.background, scrolledContainerColor = g.background, titleContentColor = Gt.colors.textPrimary,
        )
        val back: @Composable () -> Unit = {
            Row(
                Modifier.heightIn(min = GtSpace.touch).clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClickLabel = "뒤로", onClick = onBack).padding(start = 4.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GtIcon(GtIcons.chevronLeft, null, tint = g.link, size = 30.dp)
                if (!large) Text(backLabel, style = SettingsType.title, color = g.link)
            }
        }
        val behavior = if (large) largeTopBarBehavior() else TopAppBarDefaults.pinnedScrollBehavior()
        Scaffold(
            modifier = Modifier.nestedScroll(behavior.nestedScrollConnection),
            containerColor = g.background,
            contentColor = Gt.colors.textPrimary,
            snackbarHost = { messages?.let { SnackbarHost(it) } },
            topBar = {
                if (large) LargeTopAppBar(
                    title = { Text(title, style = SettingsType.largeTitle, maxLines = 1) },
                    navigationIcon = back, colors = barColors, scrollBehavior = behavior,
                ) else CenterAlignedTopAppBar(
                    title = { Text(title, style = SettingsType.navTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = back, colors = barColors, scrollBehavior = behavior,
                )
            },
        ) { padding ->
            Column(
                Modifier.padding(padding).gtContentWidth().verticalScroll(rememberScrollState())
                    .padding(start = GtSpace.lg, end = GtSpace.lg, bottom = GtSpace.x3),
            ) {
                content()
            }
        }
    }
}
