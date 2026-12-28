package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.worker.DetectLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 설정 > 도움말 > 녹음 감지 진단: when the last recordings were made, when they were found and how. No titles or names. */
@Composable
internal fun DetectLogScreen(back: () -> Unit) {
    val log = LocalContext.current.graph.detectLog
    var entries by remember { mutableStateOf<List<DetectLog.Entry>?>(null) }
    LaunchedEffect(Unit) { entries = withContext(Dispatchers.IO) { log.recent() } }
    SettingsPage("녹음 감지 진단", back) {
        val list = entries ?: return@SettingsPage
        if (list.isEmpty()) SettingsFooter("아직 자동으로 찾은 녹음이 없습니다.")
        else SettingsGroup(footer = "최근에 자동으로 찾은 녹음 ${DetectLog.SHOWN}개까지 보여 줍니다. 신호는 새 파일이 생겼다는 알림, 주기는 15분마다 하는 확인입니다.") {
            list.forEach { e -> SettingsRow(DetectLogText.title(e), subtitle = DetectLogText.times(e)) }
        }
    }
}

/** Pure: unit tested. */
internal object DetectLogText {
    private val TIME = DateTimeFormatter.ofPattern("M월 d일 HH:mm:ss")

    fun title(e: DetectLog.Entry): String = "${e.via.labelKo} · ${delay(e.foundMs - e.fileMs)}"

    fun times(e: DetectLog.Entry, zone: ZoneId = ZoneId.systemDefault()): String {
        fun at(ms: Long) = TIME.format(Instant.ofEpochMilli(ms).atZone(zone))
        return "생긴 시각 ${at(e.fileMs)}\n잡힌 시각 ${at(e.foundMs)}"
    }

    fun delay(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}초 뒤"
            s < 3600 -> "${s / 60}분 ${s % 60}초 뒤"
            else -> "${s / 3600}시간 ${s % 3600 / 60}분 뒤"
        }
    }
}
