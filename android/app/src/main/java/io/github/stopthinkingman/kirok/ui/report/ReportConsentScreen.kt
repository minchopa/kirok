package io.github.stopthinkingman.kirok.ui.report

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import io.github.stopthinkingman.kirok.KirokApp
import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.report.ErrorReporter
import io.github.stopthinkingman.kirok.report.Report
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.settings.SettingsGroup
import io.github.stopthinkingman.kirok.ui.settings.SettingsRow
import io.github.stopthinkingman.kirok.ui.settings.SettingsSwitchRow
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * The consent to error reports. Every way to turn them on shows [ReportConsentDetails] and ends in [agreeToReports]
 * (ReportSourceTest reads the sources for it).
 */

/** Not in the scope of the screen: leaving it must not stop half way. Where the phone does not save it, reports are off. */
private fun agreeToReports(context: Context) = context.app.appScope.launch { runCatching { context.graph.reportConsent.enable() } }

private val Context.app get() = applicationContext as KirokApp

/** What is sent, what is not, and where it goes; the five items of the transfer abroad unfold below. */
@Composable
fun ReportConsentDetails() {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
        Text(ReportConsentText.WHY, style = Gt.type.supporting, color = Gt.colors.textSecondary)
        ReportConsentText.SUMMARY.forEach { (heading, text) -> Part(heading, text) }
        GtButton(if (open) ReportConsentText.DETAILS_CLOSE else ReportConsentText.DETAILS_OPEN, { open = !open }, variant = ButtonVariant.Ghost)
        if (open) ReportConsentText.DETAILS.forEach { (heading, text) -> Part(heading, text) }
        Text(ReportConsentText.FREE, style = Gt.type.supporting, color = Gt.colors.textSecondary)
    }
}

@Composable
private fun Part(heading: String, text: String) = Column(verticalArrangement = Arrangement.spacedBy(GtSpace.xs)) {
    Text(heading, style = Gt.type.label, color = Gt.colors.textPrimary)
    Text(text, style = Gt.type.supporting, color = Gt.colors.textSecondary)
}

/** "켜기" under visible [ReportConsentDetails], and right above it what pressing it means. */
@Composable
fun ReportConsentButton(variant: ButtonVariant, onAgreed: () -> Unit) {
    val context = LocalContext.current
    Text(ReportConsentText.AGREE, style = Gt.type.supporting, color = Gt.colors.textPrimary)
    GtButton(ReportConsentText.TURN_ON, { agreeToReports(context); onAgreed() }, Modifier.fillMaxWidth(), variant = variant)
}

/** Settings > 개인정보. Only shown where reports can be sent at all. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportSettings(settings: AppSettings) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    var show by remember { mutableStateOf(false) }
    if (ask) GtBottomSheet({ ask = false }, ReportConsentText.TITLE, actions = {
        ReportConsentButton(ButtonVariant.Primary) { ask = false }
        GtButton(ReportConsentText.CANCEL, { ask = false }, Modifier.fillMaxWidth(), variant = ButtonVariant.Secondary)
    }) { ReportConsentDetails() }
    if (show) GtBottomSheet({ show = false }, ReportConsentText.ROW_WAITING) { Waiting() }
    SettingsGroup(footer = ReportConsentText.FOOTER) {
        SettingsSwitchRow(ReportConsentText.ROW, settings.errorReportEnabled, { on ->
            if (on) ask = true else context.app.appScope.launch { runCatching { context.graph.reportConsent.disable() } }
        })
        if (settings.errorReportEnabled) {
            SettingsRow(ReportConsentText.ROW_WAITING, chevron = true, onClick = { show = true })
            SettingsRow(ReportConsentText.ROW_CLEAR, onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { ErrorReporter.reports?.clear() } }
                        .onSuccess { Toast.makeText(context, ReportConsentText.CLEARED, Toast.LENGTH_SHORT).show() }
                }
            })
        }
    }
}

/** The waiting reports, letter for letter as they are sent. */
@Composable
private fun Waiting() {
    val texts by produceState<List<String>?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { ErrorReporter.reports?.waiting() }.getOrNull().orEmpty().map(Report::encode) }
    }
    val all = texts ?: return
    Text(if (all.isEmpty()) ReportConsentText.WAITING_NONE else ReportConsentText.WAITING_NOTE, style = Gt.type.supporting, color = Gt.colors.textSecondary)
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
            all.forEach { Text(it, style = Gt.type.caption.copy(fontFamily = FontFamily.Monospace), color = Gt.colors.textPrimary) }
        }
    }
}
