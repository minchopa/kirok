@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.home

import io.github.stopthinkingman.kirok.ui.common.BridgeConnectSection
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import io.github.stopthinkingman.kirok.util.BatteryState
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.stopthinkingman.kirok.R
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.ui.common.SpeakerModelRow
import io.github.stopthinkingman.kirok.ui.common.SpeakerModelText
import io.github.stopthinkingman.kirok.ui.components.ButtonSize
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.GtListRow
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.ui.voice.VoiceConsentButton
import io.github.stopthinkingman.kirok.ui.voice.VoiceConsentText
import io.github.stopthinkingman.kirok.worker.WorkScheduler
import kotlinx.coroutines.launch

private fun audioGranted(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun openAppDetails(context: Context) = runCatching {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** Stays on the home while the battery limits are on, also with the checklist hidden. */
@Composable
private fun BatteryLine(onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = GtSpace.touch).clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GtSpace.sm),
    ) {
        Text(stringResource(R.string.battery_line), Modifier.weight(1f), style = Gt.type.supporting, color = Gt.colors.textSecondary)
        Text(stringResource(R.string.battery_line_action), style = Gt.type.label, color = Gt.colors.textAccent)
    }
}

/**
 * Home "시작 체크리스트" card (RELEASE_PLAN §2.2): items skipped during onboarding. Each row opens its setting or guide,
 * auto-checks when the device reports it done, and the whole card can be hidden (설정 > 도움말 brings it back).
 */
@Composable
fun StartChecklistCard(
    settings: AppSettings,
    hasTranscribedRecording: Boolean,
    openRecorder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = context.graph.settings
    var audio by remember { mutableStateOf(audioGranted(context)) }
    var battery by remember { mutableStateOf(BatteryState.exempt(context)) }
    LifecycleResumeEffect(Unit) {
        audio = audioGranted(context)
        battery = BatteryState.exempt(context)
        onPauseOrDispose { }
    }
    // A first transcript is remembered, so deleting that recording later does not un-check the item.
    LaunchedEffect(hasTranscribedRecording) {
        if (hasTranscribedRecording && ChecklistItem.FIRST_RECORDING.wire !in settings.checklistAcked) repo.ackChecklist(ChecklistItem.FIRST_RECORDING.wire)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        audio = ok
        if (ok) {
            WorkScheduler.scheduleBackground(context)
            WorkScheduler.scanNow(context)
        } else {
            // Permanently denied: the system dialog no longer appears, so send the user to the app's settings page.
            val activity = context as? android.app.Activity
            if (activity != null && !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.READ_MEDIA_AUDIO)) {
                openAppDetails(context)
            }
        }
    }
    var sheet by remember { mutableStateOf<ChecklistItem?>(null) }

    val models = context.graph.sttModels
    val modelStates by models.states.collectAsState()
    val speakerModel = remember(modelStates) { models.diarizeState(modelStates) }
    val rows = ChecklistRules.rows(
        ChecklistFacts(audio, battery, settings.bridgeConfigured, hasTranscribedRecording, if (models.canDiarize) speakerModel == ModelState.Ready else null, settings.voiceIdEnabled),
        settings.checklistAcked,
    )
    if (ChecklistRules.batteryLine(rows, settings.checklistHidden, battery)) BatteryLine { BatteryRequest.open(context) }
    if (!ChecklistRules.visible(rows, settings.checklistHidden) && sheet == null) return
    val (done, total) = ChecklistRules.progress(rows)

    GtCard(modifier.padding(top = GtSpace.md), contentPadding = PaddingValues(vertical = GtSpace.sm)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = GtSpace.md), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.cl_title), style = Gt.type.label, color = Gt.colors.textPrimary)
                Text(stringResource(R.string.cl_progress, done, total), style = Gt.type.supporting, color = Gt.colors.textSecondary)
            }
            GtButton(stringResource(R.string.cl_hide), { scope.launch { repo.setChecklistHidden(true) } }, variant = ButtonVariant.Ghost, size = ButtonSize.Sm)
        }
        rows.forEach { row ->
            val (title, sub) = when (row.item) {
                ChecklistItem.AUDIO_PERMISSION -> R.string.cl_audio to R.string.cl_audio_sub
                ChecklistItem.BATTERY -> R.string.cl_battery to R.string.cl_battery_sub
                ChecklistItem.CALL_RECORDING -> R.string.cl_call to R.string.cl_call_sub
                ChecklistItem.BRIDGE -> R.string.cl_bridge to R.string.cl_bridge_sub
                ChecklistItem.FIRST_RECORDING -> R.string.cl_first to R.string.cl_first_sub
                ChecklistItem.SPEAKER_MODEL -> R.string.cl_speaker_model to R.string.cl_speaker_model_sub
                ChecklistItem.VOICE_NAMES -> R.string.cl_voice to R.string.cl_voice_sub
            }
            GtListRow(
                if (row.item == ChecklistItem.SPEAKER_MODEL) SpeakerModelText.line(speakerModel) else stringResource(title), subtitle = stringResource(sub),
                icon = if (row.done) GtIcons.checkCircle else GtIcons.radioUnchecked,
                iconTint = if (row.done) Gt.colors.accent else Gt.colors.textSecondary,
                chevron = !row.done, enabled = !row.done,
                onClick = {
                    when (row.item) {
                        ChecklistItem.AUDIO_PERMISSION -> permission.launch(Manifest.permission.READ_MEDIA_AUDIO)
                        ChecklistItem.BATTERY -> if (BatteryRequest.DIRECT) BatteryRequest.open(context) else sheet = row.item
                        ChecklistItem.CALL_RECORDING -> sheet = row.item
                        ChecklistItem.BRIDGE, ChecklistItem.SPEAKER_MODEL, ChecklistItem.VOICE_NAMES -> sheet = row.item
                        ChecklistItem.FIRST_RECORDING -> openRecorder()
                    }
                },
            )
        }
    }

    sheet?.let { item ->
        val ack = { scope.launch { repo.ackChecklist(item.wire) }; sheet = null }
        when (item) {
            ChecklistItem.BRIDGE -> GtBottomSheet(
                { sheet = null }, stringResource(R.string.cl_bridge),
                actions = {
                    if (settings.bridgeConfigured) {
                        GtButton("닫기", { sheet = null }, Modifier.fillMaxWidth())
                    } else {
                        GtButton(stringResource(R.string.bridge_skip), { ack() }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
                    }
                },
            ) {
                BridgeConnectSection(settings.bridgeUrl, settings.bridgeToken) {
                    WorkScheduler.enqueueSummarizePending(context)
                }
            }
            ChecklistItem.BATTERY -> GtBottomSheet({ sheet = null }, stringResource(R.string.cl_battery)) {
                Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
                    Text(stringResource(R.string.cl_battery_body))
                    // Manufacturer-specific detail only where those menus exist.
                    if (Build.MANUFACTURER.equals("samsung", ignoreCase = true)) Text(stringResource(R.string.cl_battery_samsung), style = Gt.type.supporting)
                    GtButton(stringResource(R.string.cl_open_battery_list), { BatteryRequest.open(context) }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
                    GtButton(stringResource(R.string.cl_done_ack), { ack() }, Modifier.fillMaxWidth())
                }
            }
            ChecklistItem.CALL_RECORDING -> GtBottomSheet({ sheet = null }, stringResource(R.string.cl_call)) {
                Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
                    Text(stringResource(R.string.cl_call_body))
                    GtButton(stringResource(R.string.cl_open_dialer), {
                        runCatching { context.startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
                    GtButton(stringResource(R.string.cl_done_ack), { ack() }, Modifier.fillMaxWidth())
                }
            }
            ChecklistItem.SPEAKER_MODEL -> GtBottomSheet({ sheet = null }, stringResource(R.string.cl_speaker_model)) {
                Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
                    Text(stringResource(R.string.cl_speaker_model_body))
                    SpeakerModelRow()
                    if (speakerModel == ModelState.Ready) GtButton("닫기", { sheet = null }, Modifier.fillMaxWidth())
                    else GtButton(stringResource(R.string.cl_speaker_model_skip), { ack() }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
                }
            }
            ChecklistItem.VOICE_NAMES -> GtBottomSheet({ sheet = null }, stringResource(R.string.cl_voice), actions = {
                VoiceConsentButton { sheet = null }
                GtButton(stringResource(R.string.cl_voice_skip), { ack() }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
            }) {
                Text(stringResource(R.string.ob_voice_body))
                VoiceConsentText()
            }
            else -> sheet = null
        }
    }
}
