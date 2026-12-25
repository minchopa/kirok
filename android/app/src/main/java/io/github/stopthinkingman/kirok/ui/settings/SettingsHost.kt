package io.github.stopthinkingman.kirok.ui.settings

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.stopthinkingman.kirok.BuildConfig
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.report.ReportSending
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.components.GtIconButton
import io.github.stopthinkingman.kirok.ui.components.gtContentWidth
import io.github.stopthinkingman.kirok.ui.folders.FoldersScreen
import io.github.stopthinkingman.kirok.ui.glossary.GlossaryScreen
import io.github.stopthinkingman.kirok.ui.organize.TagsScreen
import io.github.stopthinkingman.kirok.ui.templates.TemplatesScreen
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.theme.LocalGtColors
import io.github.stopthinkingman.kirok.ui.theme.LocalSwitchOnColor
import io.github.stopthinkingman.kirok.ui.theme.grouped
import io.github.stopthinkingman.kirok.ui.voice.VoiceAddOtherScreen
import io.github.stopthinkingman.kirok.ui.voice.VoiceProfilesScreen
import kotlinx.coroutines.CancellationException

/** The screens open below a category, the last one on top. Pure: unit tested. Kept as text in the saved state. */
internal object SettingsStack {
    fun read(saved: String): List<SettingsSub> = saved.split(',').mapNotNull(SettingsSub::of)
    /** A screen that is open already is not opened twice (two quick taps). */
    fun push(saved: String, sub: SettingsSub): String = (read(saved) - sub + sub).joinToString(",") { it.route }
    fun pop(saved: String): String = read(saved).dropLast(1).joinToString(",") { it.route }
}

/**
 * 설정: the category list and the open category, side by side when [SettingsPanes] finds room for both, otherwise one after
 * the other. One screen holds both layouts, so folding or turning the device keeps the category, the scroll positions and
 * what is being typed. The screens below a category ([SettingsSub]) take its place. [initial] opens a category directly.
 * [open] leads to screens outside the settings.
 */
@Composable
fun SettingsScreen(settings: AppSettings, onBack: () -> Unit, open: (String) -> Unit, initial: SettingsSection? = null) {
    // Two values: a wide screen always shows a category, but folding it leads to the list unless one was really opened.
    var route by rememberSaveable { mutableStateOf((initial ?: SettingsSection.STT).route) }
    var detailOpen by rememberSaveable { mutableStateOf(initial != null) }
    var query by rememberSaveable { mutableStateOf("") }
    var stack by rememberSaveable { mutableStateOf("") }
    val sub = SettingsStack.read(stack).lastOrNull()
    val section = SettingsSection.of(route) ?: SettingsSection.STT
    val focus = remember { SettingsFocus() }
    val panes = rememberSaveableStateHolder()
    val keyboard = LocalFocusManager.current

    fun show(target: SettingsSection, to: SettingsFocus.Target? = target.group?.let { SettingsFocus.Target(it, null, false) }) {
        keyboard.clearFocus()
        SettingsStack.read(stack).forEach { panes.removeState(it.route) }
        stack = ""
        route = target.route
        detailOpen = true
        focus.target = to
    }
    val closeDetail = remember { { detailOpen = false } }
    val go: (String) -> Unit = { path ->
        SettingsSection.entries.firstOrNull { it.path == path }?.let { show(it) }
            ?: SettingsSub.of(path)?.let { stack = SettingsStack.push(stack, it); detailOpen = true }
            ?: open(path)
    }
    // A screen that was left starts anew the next time, as it did when each was a destination of its own.
    val closeSub = remember { { SettingsStack.read(stack).lastOrNull()?.let { panes.removeState(it.route) }; stack = SettingsStack.pop(stack) } }
    // One pane looks like the screens always did; beside the list they take the colors of the settings.
    val plainColors = Gt.colors
    val plainSwitch = LocalSwitchOnColor.current

    // Opened directly at a category that starts further down: once, not again after folding.
    var opened by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!opened) initial?.group?.let { focus.target = SettingsFocus.Target(it, null, false) }
        opened = true
    }

    CompositionLocalProvider(LocalSecretDrafts provides viewModel<SecretDrafts>()) {
        SettingsTheme {
            BoxWithConstraints(Modifier.fillMaxSize().background(Gt.colors.grouped.background)) {
                val listWidth = SettingsPanes.listWidth(rememberSettingsWindow(maxWidth.value))
                val two = listWidth != null
                BackHandler(enabled = !two && detailOpen, onBack = closeDetail)
                BackHandler(enabled = query.isNotEmpty() && (two || !detailOpen)) { query = "" }
                BackHandler(enabled = sub != null && (two || detailOpen), onBack = closeSub)
                // Both boxes are always there: saved state is found by its place, which must not depend on the layout.
                Row(Modifier.fillMaxSize()) {
                    val gap = (SettingsPanes.HINGE_GAP / 2).dp
                    // A screen reader goes through the whole list, then through the whole category, not line by line across both.
                    val aloud = Modifier.semantics { isTraversalGroup = true }
                    Box(when {
                        listWidth != null -> Modifier.width(listWidth.dp).fillMaxHeight().padding(end = gap)
                        !detailOpen -> Modifier.weight(1f).fillMaxHeight()
                        else -> Modifier.size(0.dp)
                    }.then(aloud)) {
                        if (two || !detailOpen) panes.SaveableStateProvider("list") {
                            CategoryPane(settings, onBack, query, { query = it }, if (two) section else null, { show(it) }) { e ->
                                show(e.section, SettingsFocus.Target(e.group, e.row, true))
                            }
                        }
                    }
                    val room = if (two || detailOpen) Modifier.weight(1f).fillMaxHeight() else Modifier.size(0.dp)
                    // Touching the right pane opens its category too: folding the device then stays with it.
                    val touched = Modifier.pointerInput(Unit) { awaitEachGesture { awaitFirstDown(false, PointerEventPass.Initial); detailOpen = true } }
                    Box(room.then(touched).then(aloud).padding(start = if (two) gap else 0.dp)) {
                        // key: without it the next category reuses the Scaffold of the one before, whose content then saves its
                        // state under the old category's place and does not find it again after folding.
                        val pane = sub?.route ?: section.pane
                        if (two || detailOpen) key(pane) {
                            panes.SaveableStateProvider(pane) {
                                if (sub != null) CompositionLocalProvider(
                                    LocalGtColors provides if (two) Gt.colors else plainColors,
                                    LocalSwitchOnColor provides if (two) LocalSwitchOnColor.current else plainSwitch,
                                ) { SubScreen(sub, settings, closeSub, go) }
                                else CompositionLocalProvider(LocalSettingsFocus provides focus) {
                                    SettingsDetail(section, settings, closeDetail.takeUnless { two }, go)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsDetail(section: SettingsSection, settings: AppSettings, onBack: (() -> Unit)?, open: (String) -> Unit) {
    if (section.pane == SettingsSection.BACKUP_PANE) {
        io.github.stopthinkingman.kirok.ui.backup.BackupScreen(settings, onBack)
        return
    }
    val messages = remember(section) { SnackbarHostState() }
    SettingsPage(section.title, onBack, messages) { SettingsSectionContent(section, settings, messages, open) }
}

@Composable
private fun SubScreen(sub: SettingsSub, settings: AppSettings, back: () -> Unit, open: (String) -> Unit) {
    when (sub) {
        SettingsSub.FOLDERS -> FoldersScreen(settings, back, openIndex = { open("index") })
        SettingsSub.GLOSSARY -> GlossaryScreen(back)
        SettingsSub.TAGS -> TagsScreen(back)
        SettingsSub.TEMPLATES -> TemplatesScreen(settings, back)
        SettingsSub.VOICES -> SettingsTheme { VoiceProfilesScreen(back, onAddOther = { open(SettingsSub.VOICE_ADD.route) }) }
        SettingsSub.VOICE_ADD -> SettingsTheme { VoiceAddOtherScreen(settings, back) }
    }
}

private class Category(val section: SettingsSection, @DrawableRes val icon: Int, val color: Color, val value: String? = null)

@Composable
private fun CategoryPane(
    settings: AppSettings, onBack: () -> Unit, query: String, onQuery: (String) -> Unit, selected: SettingsSection?,
    choose: (SettingsSection) -> Unit, found: (SettingsEntry) -> Unit,
) {
    val g = LocalContext.current.graph
    val p = Gt.colors.grouped
    var probe by remember { mutableStateOf<SettingsSummary.Probe?>(null) }
    LaunchedEffect(settings.bridgeUrl, settings.bridgeToken) {
        probe = null
        if (!settings.bridgeConfigured) return@LaunchedEffect
        probe = try {
            val h = g.bridgeProbe(settings.bridgeUrl, settings.bridgeToken).health()
            if (h.capabilities != settings.bridgeCapabilities) g.settings.setBridgeCapabilities(settings, h.capabilities)
            SettingsSummary.Probe.OK
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SettingsSummary.Probe.FAILED
        }
    }
    val modelLabel = remember(settings.sttOnDeviceModel) {
        runCatching { g.sttCatalog.resolveModel(settings.sttOnDeviceModel, BuildConfig.FLAVOR)?.label }.getOrNull()
    }
    val voices by g.voiceStore.observeProfiles().collectAsState(initial = emptyList())
    val groups = listOf(
        listOf(
            Category(SettingsSection.STT, GtIcons.graphicEq, p.blue, SettingsSummary.engine(settings, modelLabel)),
            Category(SettingsSection.BRIDGE, GtIcons.autoAwesome, p.purple, SettingsSummary.bridge(settings, probe)),
            Category(SettingsSection.VOICE, GtIcons.recordVoiceOver, p.orange, SettingsSummary.voice(settings.voiceIdEnabled, voices.size)),
            Category(SettingsSection.SUMMARY, GtIcons.description, p.indigo, settings.defaultTemplate.labelKo),
            Category(SettingsSection.RECORDING, GtIcons.bolt, p.slateBlue, SettingsSummary.autoProcess(settings)),
        ),
        listOf(
            Category(SettingsSection.DRIVE, GtIcons.sync, p.green, SettingsSummary.drive(settings)),
            Category(SettingsSection.PC_FILES, GtIcons.computer, p.gray, SettingsSummary.pcAndFileBackup(settings)),
            Category(SettingsSection.DATA, GtIcons.folder, p.teal),
        ),
        listOf(
            Category(SettingsSection.DISPLAY, GtIcons.darkMode, p.indigo, settings.themeMode.labelKo),
            Category(SettingsSection.NETWORK, GtIcons.wifi, p.blue, SettingsSummary.network(settings)),
            Category(SettingsSection.HELP, GtIcons.info, p.green),
            Category(SettingsSection.PRIVACY, GtIcons.shield, p.slate),
        ),
        listOf(
            Category(SettingsSection.ABOUT, GtIcons.info, p.gray, "v" + BuildConfig.VERSION_NAME),
            Category(SettingsSection.LICENSES, GtIcons.list, p.slate),
        ),
    )
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            SettingsTitleBar("설정", onBack)
            Column(
                Modifier.weight(1f).gtContentWidth(SettingsPanes.MAX_DETAIL.dp).fillMaxWidth().then(if (query.isBlank()) Modifier.verticalScroll(scroll) else Modifier.verticalScroll(rememberScrollState()))
                    .padding(horizontal = 12.dp).windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)).padding(bottom = 104.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (query.isBlank()) {
                    SettingsSummaryCard(
                        GtIcons.graphicEq, SettingsSummary.headline(settings),
                        listOf(
                            SummaryLine(GtIcons.mic, SettingsSummary.transcriptionLine(settings, modelLabel), SettingsSummary.isFree(settings)),
                            SummaryLine(GtIcons.computer, SettingsSummary.bridgeLine(settings, probe), probe == SettingsSummary.Probe.OK),
                            SummaryLine(GtIcons.sync, SettingsSummary.backupLine(settings), SettingsSummary.backupOk(settings)),
                        ),
                        onClick = { choose(SettingsSection.STT) },
                    )
                    groups.forEachIndexed { i, group ->
                        if (i == 0) Spacer(Modifier.height(GtSpace.md))
                        else HorizontalDivider(Modifier.padding(horizontal = 14.dp, vertical = GtSpace.s6), color = p.separator)
                        group.forEach { SettingsCategoryRow(it.section.title, it.icon, it.color, it.value, selected?.let { s -> s == it.section }) { choose(it.section) } }
                    }
                } else {
                    val results = remember(query) { SettingsIndex.find(query, BuildConfig.ENABLE_SELF_UPDATE, g.sttModels.canDiarize, ReportSending.offered) }
                    val icons = groups.flatten().associateBy { it.section }
                    Text(
                        if (results.isEmpty()) "찾는 설정이 없어요" else "검색 결과 ${results.size}개",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 14.dp, vertical = GtSpace.sm),
                        style = SettingsType.header, color = p.header,
                    )
                    results.forEach { e ->
                        val c = icons.getValue(e.section)
                        SettingsCategoryRow(e.row, c.icon, c.color, e.section.title + " · " + e.about, null) { found(e) }
                    }
                }
            }
        }
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, p.background)))
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)).padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = GtSpace.md),
            contentAlignment = Alignment.Center,
        ) { SearchField(query, onQuery) }
    }
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit) {
    val c = Gt.colors
    val keyboard = LocalFocusManager.current
    Row(
        Modifier.gtContentWidth(480.dp).fillMaxWidth().shadow(6.dp, CircleShape).clip(CircleShape).background(c.grouped.floating)
            .heightIn(min = 56.dp).padding(start = 20.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GtIcon(GtIcons.search, null, tint = c.textSecondary, size = 24.dp)
        Spacer(Modifier.width(GtSpace.md))
        BasicTextField(
            query, onQuery, Modifier.weight(1f).semantics { contentDescription = "설정 검색" }, singleLine = true,
            textStyle = SettingsType.title.copy(color = c.textPrimary), cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { keyboard.clearFocus() }),
            decorationBox = { field ->
                Box(Modifier.heightIn(min = GtSpace.touch), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text("검색", style = SettingsType.title, color = c.grouped.header)
                    field()
                }
            },
        )
        if (query.isNotEmpty()) GtIconButton(GtIcons.close, "검색어 지우기", { onQuery("") }, tint = c.textSecondary, iconSize = 20.dp)
    }
}
