package io.github.stopthinkingman.kirok

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import io.github.stopthinkingman.kirok.recorder.RecorderRecovery
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.data.repo.DeleteCoordinator
import androidx.compose.ui.platform.LocalConfiguration
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.folders.FoldersScreen
import io.github.stopthinkingman.kirok.ui.components.GtEmptyState
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.data.prefs.ThemeMode
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.navArgument
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.ui.detail.DetailScreen
import io.github.stopthinkingman.kirok.ui.home.HomeScreen
import io.github.stopthinkingman.kirok.ui.home.RecordingPanes
import io.github.stopthinkingman.kirok.ui.home.RecordingPanesLayout
import io.github.stopthinkingman.kirok.ui.home.widened
import io.github.stopthinkingman.kirok.recorder.RecorderService
import io.github.stopthinkingman.kirok.ui.recorder.RecorderUiRules
import io.github.stopthinkingman.kirok.ui.recorder.RecordingBar
import io.github.stopthinkingman.kirok.ui.settings.SettingsPanes
import io.github.stopthinkingman.kirok.ui.settings.rememberSettingsWindow
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.onboarding.OnboardingScreen
import io.github.stopthinkingman.kirok.ui.settings.SettingsScreen
import io.github.stopthinkingman.kirok.ui.theme.KirokTheme
import io.github.stopthinkingman.kirok.worker.Notifications
import kotlinx.coroutines.flow.MutableStateFlow

/** Sentinel for the recorder notification's tap target. */
internal const val OPEN_RECORDER = -100L

class MainActivity : ComponentActivity() {
    private val openRecording = MutableStateFlow<Long?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A recreated activity (rotation, dark mode) must not reopen the launch intent's recording again.
        if (savedInstanceState == null) handleIntent(intent)
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { graph.library.whileVisible() } }
        setContent {
            if (BuildConfig.ENABLE_SELF_UPDATE) io.github.stopthinkingman.kirok.ui.StartUpdates()
            val settings by graph.settings.settings.collectAsState(initial = null)
            KirokTheme(settings?.themeMode ?: ThemeMode.SYSTEM) {
                val pending by openRecording.collectAsState()
                when (val s = settings) {
                    null -> Unit
                    else -> if (!s.onboardingDone || !s.consentGiven) OnboardingScreen(s) else AppNav(s, pending) { openRecording.value = null }
                }
            }
        }
    }

    /** A separation of speakers that could not get its service in the background starts now. */
    override fun onStart() {
        super.onStart()
        val g = graph
        val app = applicationContext
        (application as KirokApp).appScope.launch {
            // §5.3: a recording that could not be saved while this process lived on.
            runCatching { if (!g.settings.current().restoreInProgress) RecorderRecovery.run(app) }
        }
        (application as KirokApp).appScope.launch {
            // What has been in the trash for 30 days, once a day.
            runCatching { if (!g.settings.current().restoreInProgress && (application as KirokApp).trashSweep.due()) g.deletes.purgeExpired() }
        }
        (application as KirokApp).appScope.launch { runCatching { g.separation.appOpened() } }
    }

    /** §6.1 트리거: edits made in this visit (notes, tags, highlights) go to the PC backup, debounced. */
    override fun onStop() {
        super.onStop()
        val g = graph
        (application as KirokApp).appScope.launch {
            runCatching {
                val s = g.settings.current()
                if (s.pcBackupActive && !s.restoreInProgress && g.backup.dirtyCount() > 0) WorkScheduler.enqueueBackup(applicationContext)
                if (s.gdriveBackupActive && !s.restoreInProgress && g.backup.driveDirty(s)) WorkScheduler.enqueueDriveBackup(applicationContext)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val id = intent?.getLongExtra(Notifications.EXTRA_RECORDING_ID, -1L) ?: -1L
        if (id > 0) openRecording.value = id
        if (intent?.getBooleanExtra(io.github.stopthinkingman.kirok.recorder.RecorderService.EXTRA_OPEN_RECORDER, false) == true) openRecording.value = OPEN_RECORDER
    }
}

@Composable
private fun AppNav(settings: AppSettings, pendingRecording: Long?, consumed: () -> Unit) {
    val nav = rememberNavController()
    // The recorder stays below a recording that is opened from the list beside it while it records: back leads to it again.
    fun recorderBelow() = RecorderUiRules.returnsToRecorder(RecorderService.state.value.status, runCatching { nav.getBackStackEntry("recorder") }.isSuccess)
    fun below(): String = if (recorderBelow()) "recorder" else "home"
    fun openRecorder() {
        if (!recorderBelow() || !nav.popBackStack("recorder", inclusive = false)) nav.navigate("recorder") { launchSingleTop = true }
    }
    val openFolders: () -> Unit = { nav.navigate("folders") }
    val openIndex: () -> Unit = { nav.navigate("index") { launchSingleTop = true } }
    fun select(id: Long) {
        nav.navigate("detail/$id") { popUpTo(below()) }
    }
    LaunchedEffect(pendingRecording) {
        if (pendingRecording == OPEN_RECORDER) {
            openRecorder()
            consumed()
        } else if (pendingRecording != null) {
            nav.navigate("detail/$pendingRecording") { launchSingleTop = true }
            consumed()
        }
    }
    fun openSearchResult(id: Long, tMs: Long?, query: String) {
        val params = buildList {
            if (tMs != null) add("t=$tMs")
            if (query.isNotBlank()) add("q=${Uri.encode(query)}")
            add("play=0")
        }.joinToString("&")
        nav.navigate("detail/$id?$params") { popUpTo(below()) }
    }
    val openSettings: () -> Unit = { nav.navigate("settings") }
    val back: () -> Unit = { nav.popBackStack() }
    val deletes = LocalContext.current.graph.deletes
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(deletes) {
        deletes.events.collectLatest { batch ->
            val excluded = if (batch.blockedInProgress > 0) " · 처리 중 ${batch.blockedInProgress}개 제외" else ""
            val result = withTimeoutOrNull(DeleteCoordinator.UNDO_WINDOW_MS) {
                snackbar.showSnackbar("${batch.ids.size}개를 휴지통으로 옮겼어요 · 30일 동안 복원할 수 있어요$excluded",
                    actionLabel = "실행 취소", duration = SnackbarDuration.Indefinite)
            }
            if (result == SnackbarResult.ActionPerformed) deletes.undo(batch)
        }
    }
    // Zero-friction voice learning reports "○○ 목소리를 기억했어요", or why not, from any screen.
    val learner = LocalContext.current.graph.voiceLearner
    var voiceConsent by rememberSaveable { mutableStateOf(false) }
    if (voiceConsent) io.github.stopthinkingman.kirok.ui.voice.VoiceConsentSheet { voiceConsent = false }
    LaunchedEffect(learner) {
        learner.events.collect { m ->
            val tapped = snackbar.showSnackbar(m.text, actionLabel = m.action?.label, duration = SnackbarDuration.Short)
            if (tapped == SnackbarResult.ActionPerformed) when (m.action) {
                io.github.stopthinkingman.kirok.voice.VoiceMessage.Action.TURN_ON -> voiceConsent = true
                io.github.stopthinkingman.kirok.voice.VoiceMessage.Action.DOWNLOAD -> learner.installModel()
                null -> Unit
            }
        }
    }
    // Deleting the recording that is playing ends its playback (the undo window does not resume it).
    val playback = LocalContext.current.graph.playback
    LaunchedEffect(deletes) { deletes.events.collect { batch -> playback.closeIf(batch.ids) } }
    val now by playback.state.collectAsState()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val detailId = entry?.arguments?.getLong("id")?.takeIf { route?.startsWith("detail") == true }
    val mini = now?.takeIf { io.github.stopthinkingman.kirok.playback.PlaybackRules.showMiniPlayer(it.recordingId, route, detailId) }
    // Beside another recording, a bar tells that the recorder is running and leads back to it.
    val recording by remember { RecorderService.state.map { RecorderUiRules.busy(it.status) }.distinctUntilChanged() }.collectAsState(initial = false)
    val twoPanes = RecordingPanes.of(rememberSettingsWindow(LocalConfiguration.current.screenWidthDp.toFloat()))?.shared == true
    val recordingBar = recording && twoPanes && RecorderUiRules.besideRecorder(route)
    Column(Modifier.fillMaxSize()) {
    // The bar sits above the navigation bar; screens above it must not pad for that inset again.
    Box(Modifier.weight(1f).fillMaxWidth().then(if (mini != null || recordingBar) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier)) {
        NavHost(nav, startDestination = "home") {
            composable("home") {
                RecordingPanesLayout(listFirst = true, list = { panes ->
                    HomeScreen(
                        settings, ::select, openSettings, Modifier.fillMaxSize(), narrow = panes != null, cardsEnd = panes?.end?.dp,
                        openRecorder = ::openRecorder,
                        openFolders = openFolders,
                        openAsk = { ids -> nav.navigate("ask?ids=" + ids.joinToString(",")) },
                        openIndex = openIndex,
                        openSearchResult = ::openSearchResult,
                    )
                }) { GtEmptyState(GtIcons.mic, "녹음을 선택하세요", modifier = Modifier.fillMaxSize()) }
            }
            composable(
                "detail/{id}?t={t}&q={q}&play={play}",
                arguments = listOf(
                    navArgument("id") { type = NavType.LongType },
                    navArgument("t") { type = NavType.LongType; defaultValue = -1L },
                    navArgument("q") { type = NavType.StringType; defaultValue = "" },
                    navArgument("play") { type = NavType.IntType; defaultValue = 1 },
                ),
            ) { entry ->
                val id = entry.arguments?.getLong("id") ?: return@composable
                val jumpMs = entry.arguments?.getLong("t")?.takeIf { it >= 0 }
                val queryArg = entry.arguments?.getString("q")?.takeIf { it.isNotBlank() }
                val playArg = entry.arguments?.getInt("play") ?: 1
                var map by rememberSaveable(id) { mutableStateOf(false) }
                // The mind map takes the whole window.
                RecordingPanesLayout(use = { !map }, list = { panes ->
                    HomeScreen(
                        settings, ::select, openSettings, Modifier.fillMaxSize(), selectedId = id, narrow = true, cardsEnd = panes?.end?.dp,
                        openRecorder = ::openRecorder, openFolders = openFolders, openIndex = openIndex, homeCards = false,
                        openSearchResult = ::openSearchResult,
                    )
                }) { panes ->
                    Box(Modifier.widened((panes?.widen ?: 0f).dp)) {
                        // singleTop keeps this screen when it goes on to another recording: what was typed or opened there must not come along.
                        key(id) {
                            DetailScreen(
                                id, settings, back, openSettings, initialJumpMs = jumpMs,
                                initialQuery = queryArg, initialJumpPlay = playArg != 0,
                                contentMax = if (panes?.shared == true) (SettingsPanes.MAX_DETAIL + 2 * panes.widen).dp else GtSpace.maxContentWidth,
                            ) { map = it }
                        }
                    }
                }
            }
            composable("settings") { SettingsScreen(settings, back, { nav.navigate(it) }) }
            composable("settings/{section}") { entry ->
                val section = entry.arguments?.getString("section")
                if (io.github.stopthinkingman.kirok.ui.settings.SettingsSection.of(section) == null) return@composable
                SettingsScreen(settings, back, { nav.navigate(it) }, initial = section)
            }
            composable("backup") { SettingsScreen(settings, back, { nav.navigate(it) }, initial = io.github.stopthinkingman.kirok.ui.settings.SettingsSection.BACKUP.route) }
            composable("ask?ids={ids}", arguments = listOf(navArgument("ids") { type = NavType.StringType; defaultValue = "" })) { entry ->
                val ids = entry.arguments?.getString("ids").orEmpty().split(',').mapNotNull { it.toLongOrNull() }
                io.github.stopthinkingman.kirok.ui.ask.CrossAskScreen(ids, back, openRecording = { rid, ms -> nav.navigate("detail/$rid" + (ms?.let { "?t=$it" } ?: "")) })
            }
            composable("tags") { io.github.stopthinkingman.kirok.ui.organize.TagsScreen(back) }
            composable("trash") { io.github.stopthinkingman.kirok.ui.trash.TrashScreen(back) }
            composable("glossary") { io.github.stopthinkingman.kirok.ui.glossary.GlossaryScreen(back) }
            composable("voices") { io.github.stopthinkingman.kirok.ui.settings.SettingsTheme { io.github.stopthinkingman.kirok.ui.voice.VoiceProfilesScreen(back, onAddOther = { nav.navigate("voices/add") }) } }
            composable("voices/add") { io.github.stopthinkingman.kirok.ui.settings.SettingsTheme { io.github.stopthinkingman.kirok.ui.voice.VoiceAddOtherScreen(settings, back) } }
            composable("templates") { io.github.stopthinkingman.kirok.ui.templates.TemplatesScreen(settings, back) }
            composable("folders") { FoldersScreen(settings, back, openIndex = openIndex) }
            // v3.1 §2: device audio index (live MediaStore listing, nothing stored).
            composable("index") { io.github.stopthinkingman.kirok.ui.index.IndexScreen(back, openRecording = { id -> nav.navigate("detail/$id") }) }
            composable("recorder") {
                RecordingPanesLayout(use = { it.shared }, list = { panes ->
                    HomeScreen(
                        settings, ::select, openSettings, Modifier.fillMaxSize(), narrow = true, cardsEnd = panes?.end?.dp,
                        // The recorder is open already: its menu has no "녹음 시작".
                        openFolders = openFolders, openIndex = openIndex, homeCards = false,
                        openSearchResult = ::openSearchResult,
                    )
                }) {
                    io.github.stopthinkingman.kirok.ui.recorder.RecorderScreen(back, openDetail = { id -> nav.navigate("detail/$id") { popUpTo("home") } })
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp))
    }
    if (recordingBar) RecordingBar(::openRecorder, if (mini == null) Modifier.navigationBarsPadding() else Modifier)
    mini?.let { m ->
        io.github.stopthinkingman.kirok.ui.components.NowPlayingBar(
            m,
            onOpen = { nav.navigate("detail/${m.recordingId}") { launchSingleTop = true } },
            onToggle = { playback.toggle() },
            onClose = { playback.close() },
            modifier = Modifier.navigationBarsPadding(),
        )
    }
    }
}
