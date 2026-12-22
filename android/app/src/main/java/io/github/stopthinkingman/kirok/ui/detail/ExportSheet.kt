@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.detail

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.data.export.*
import io.github.stopthinkingman.kirok.data.model.SummaryResult
import io.github.stopthinkingman.kirok.ui.components.*
import io.github.stopthinkingman.kirok.ui.detail.mindmap.mindmapPng
import io.github.stopthinkingman.kirok.ui.theme.Gt
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One summary chip offered in "어느 요약". */
data class ExportSummaryChoice(val name: String, val result: SummaryResult)

/**
 * Export sheet (§6.10): what (요약/전사문/전체/마인드맵) · which summary (or 모두) · format (텍스트/Markdown/SRT/PDF/PNG) ·
 * options · 클린 복사 / 복사 / 공유 / 파일로 저장. Files go to cacheDir/exports (24 h) — photos are copied into a ZIP
 * there, the FileProvider path is never widened to attachments/.
 */
@Composable
fun ExportSheet(
    input: ExportInput, initial: ExportScope, copy: (String) -> Unit, close: () -> Unit,
    choices: List<ExportSummaryChoice> = emptyList(), selectedChoice: Int = 0, photoFile: (String) -> File? = { null },
) {
    val context = LocalContext.current
    val colors = Gt.colors
    val jobScope = rememberCoroutineScope()
    var options by remember { mutableStateOf(ExportOptions(initial)) }
    var format by remember { mutableStateOf(ExportFormat.TEXT) }
    // -1 = 모두
    var choice by remember { mutableIntStateOf(selectedChoice.coerceIn(0, (choices.size - 1).coerceAtLeast(0))) }
    val map = options.scope == ExportScope.MINDMAP
    val transcriptScope = options.scope == ExportScope.TRANSCRIPT || options.scope == ExportScope.ALL
    val srtOk = transcriptScope && input.transcript?.words?.isNotEmpty() == true && input.utterances.isNotEmpty()
    val formats = ExportFormat.entries.filter {
        when (it) {
            ExportFormat.PNG -> map
            ExportFormat.SRT -> srtOk
            ExportFormat.PDF -> !map
            else -> true
        }
    }
    if (format !in formats) format = ExportFormat.TEXT
    val chosen = remember(input, choice, choices) {
        when {
            choices.isEmpty() -> input
            choice < 0 -> input.copy(summaries = choices.map { it.name to it.result })
            else -> input.copy(summary = choices[choice].result.copy(title = input.title), summaries = emptyList())
        }
    }
    val photos = input.moments.mapNotNull { it.photoName }
    val zip = format == ExportFormat.MARKDOWN && options.includeMoments && photos.isNotEmpty()
    val (mime, ext) = when {
        zip -> "application/zip" to "zip"
        format == ExportFormat.MARKDOWN -> "text/markdown" to "md"
        format == ExportFormat.PNG -> "image/png" to "png"
        format == ExportFormat.SRT -> "application/x-subrip" to "srt"
        format == ExportFormat.PDF -> "application/pdf" to "pdf"
        else -> "text/plain" to "txt"
    }
    val name = ExportFormatter.fileName(input.title, ext)
    var busy by remember { mutableStateOf(false) }
    fun build(): ByteArray = when (format) {
        ExportFormat.PNG -> mindmapPng(requireNotNull(ExportFormatter.mindmapOf(chosen)), colors)
        ExportFormat.MARKDOWN -> {
            val md = ExportFormatter.markdown(chosen, options).toByteArray()
            if (!zip) md else ByteArrayOutputStream().also { bos ->
                ZipOutputStream(bos).use { z ->
                    z.putNextEntry(ZipEntry(ExportFormatter.fileName(input.title, "md"))); z.write(md); z.closeEntry()
                    photos.distinct().forEach { p -> photoFile(p)?.takeIf { it.isFile }?.let { f -> z.putNextEntry(ZipEntry(p)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() } }
                }
            }.toByteArray()
        }
        ExportFormat.SRT -> requireNotNull(SrtFormatter.build(requireNotNull(input.transcript), input.utterances, input.aliases, options.speakerNames)).toByteArray()
        ExportFormat.PDF -> PdfExporter.render(chosen, options, photoFile).also {
            if (it.truncated) jobScope.launch(Dispatchers.Main) { Toast.makeText(context, "200쪽까지만 담았습니다", Toast.LENGTH_SHORT).show() }
        }.bytes
        else -> ExportFormatter.plainText(chosen, options).toByteArray()
    }
    fun runExport(action: suspend (ByteArray) -> Boolean, bytes: (() -> ByteArray)? = null) {
        busy = true
        jobScope.launch {
            try {
                val b = withContext(Dispatchers.Default) { (bytes ?: ::build)() }
                if (action(b)) close()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(context, "내보내지 못했습니다", Toast.LENGTH_SHORT).show() }
            finally { busy = false }
        }
    }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) runExport({ bytes ->
            withContext(Dispatchers.IO) { requireNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(bytes) } }
            true
        })
    }
    GtBottomSheet(close, "무엇을 공유할까요?") {
        GtSegmented(ExportScope.entries.map { it.labelKo }, options.scope.ordinal, { options = options.copy(scope = ExportScope.entries[it]) })
        if (choices.size > 1 && options.scope != ExportScope.TRANSCRIPT) {
            Text("어느 요약", style = MaterialTheme.typography.labelMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp())) {
                choices.forEachIndexed { i, c -> FilterChip(choice == i, { choice = i }, { Text(c.name) }) }
                if (!map) FilterChip(choice == -1, { choice = -1 }, { Text("모두") })
            }
        }
        GtSegmented(formats.map { it.labelKo }, formats.indexOf(format).coerceAtLeast(0), { format = formats[it] })
        if (transcriptScope && format != ExportFormat.PNG) {
            if (format != ExportFormat.SRT) GtListRow("타임스탬프 포함") { GtSwitch(options.timestamps, { options = options.copy(timestamps = it) }) }
            GtListRow("화자 이름") { GtSwitch(options.speakerNames, { options = options.copy(speakerNames = it) }) }
            if (input.polished.isNotEmpty() && format != ExportFormat.SRT) GtListRow("정리본으로 내보내기", subtitle = "정리된 발화만 바뀝니다") {
                GtSwitch(options.polished, { options = options.copy(polished = it) })
            }
        }
        if (format !in setOf(ExportFormat.PNG, ExportFormat.SRT)) {
            GtListRow("내 메모 포함") { GtSwitch(options.includeNote, { options = options.copy(includeNote = it) }) }
            if (input.moments.isNotEmpty()) GtListRow("표시·사진 포함", subtitle = if (format == ExportFormat.MARKDOWN && photos.isNotEmpty()) "사진과 함께 ZIP으로 묶습니다" else null) {
                GtSwitch(options.includeMoments, { options = options.copy(includeMoments = it) })
            }
        }
        val enabled = !busy && when (options.scope) {
            ExportScope.TRANSCRIPT -> input.transcript != null
            ExportScope.ALL -> true
            else -> chosen.chosenSummaries.isNotEmpty()
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            if (format != ExportFormat.PNG) TextButton({ runExport({ copy(it.decodeToString()); true }) { ExportFormatter.clean(chosen, options).toByteArray() } }, enabled = enabled) { Text("클린 복사") }
            if (format in setOf(ExportFormat.TEXT, ExportFormat.MARKDOWN, ExportFormat.SRT) && !zip) TextButton({ runExport({ copy(it.decodeToString()); true }) }, enabled = enabled) { Text("복사") }
            TextButton({ runExport({ bytes ->
                if (format == ExportFormat.TEXT) {
                    when (val plan = ExportShareRules.planTextShare(bytes.decodeToString(), input.title, name)) {
                        ExportShareRules.TextSharePlan.Empty -> {
                            Toast.makeText(context, "공유할 내용이 없어요", Toast.LENGTH_SHORT).show()
                            false
                        }
                        is ExportShareRules.TextSharePlan.InlineText -> {
                            val ok = ExportFiles.shareText(context, plan.text, plan.subject)
                            if (!ok) Toast.makeText(context, "공유할 수 있는 앱이 없어요", Toast.LENGTH_SHORT).show()
                            ok
                        }
                        is ExportShareRules.TextSharePlan.FileFallback -> {
                            val file = withContext(Dispatchers.IO) { ExportFiles.writeUnique(context, plan.fileName, plan.bytes) }
                            Toast.makeText(context, "내용이 길어 파일로 공유합니다", Toast.LENGTH_SHORT).show()
                            val ok = ExportFiles.shareFile(context, file, plan.shareMime, plan.subject)
                            if (!ok) Toast.makeText(context, "공유할 수 있는 앱이 없어요", Toast.LENGTH_SHORT).show()
                            ok
                        }
                    }
                } else {
                    if (bytes.isEmpty()) {
                        Toast.makeText(context, "공유할 내용이 없어요", Toast.LENGTH_SHORT).show()
                        false
                    } else {
                        val file = withContext(Dispatchers.IO) { ExportFiles.writeUnique(context, name, bytes) }
                        val ok = ExportFiles.shareFile(context, file, mime, input.title)
                        if (!ok) Toast.makeText(context, "공유할 수 있는 앱이 없어요", Toast.LENGTH_SHORT).show()
                        ok
                    }
                }
            }) }, enabled = enabled) { Text("공유") }
            Button({ saver.launch(name) }, enabled = enabled) { Text("파일로 저장") }
        }
    }
}

private fun Int.dp() = androidx.compose.ui.unit.Dp(this.toFloat())
